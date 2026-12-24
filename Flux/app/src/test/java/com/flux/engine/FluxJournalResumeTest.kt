package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real engine and local files against a local HTTP server. */
class FluxJournalResumeTest {

    private companion object {

        const val PROBE = 262144

        val DATA = ByteArray(24 * 1024 * 1024 + 517) { index ->
            ((index * 29 + index / 509) % 251).toByte()
        }
    }

    private class Harness : Closeable {

        val directory =
            Files.createTempDirectory("flux-resume").toFile()

        val store = FluxPartialStore(directory)

        val server = MockWebServer()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        val ranges = AtomicInteger(0)

        @Volatile
        var content = DATA

        @Volatile
        var tag: String? = "\"v1\""

        @Volatile
        var modified: String? = null

        @Volatile
        var date: String? = null

        /** Returns a replacement for a normal range response. */
        @Volatile
        var intercept: (RecordedRequest, Long) -> MockResponse? =
            { _, _ -> null }

        init {

            server.dispatcher = object : Dispatcher() {

                override fun dispatch(
                    request: RecordedRequest
                ): MockResponse = respond(request)
            }

            server.start()
        }

        val url = server.url("/file.bin").toString()

        fun respond(request: RecordedRequest): MockResponse {

            val match = Regex("""bytes=(\d+)-(\d+)""")
                .matchEntire(request.getHeader("Range") ?: "")

            val start = match?.groupValues?.get(1)?.toInt() ?: 0

            val end = minOf(
                match?.groupValues?.get(2)?.toInt()
                    ?: content.lastIndex,
                content.lastIndex
            )

            intercept(request, start.toLong())?.let { return it }

            if (start > 0) ranges.incrementAndGet()

            return MockResponse().apply {

                setHeader(
                    "Content-Type",
                    "application/octet-stream"
                )

                tag?.let { setHeader("ETag", it) }
                modified?.let { setHeader("Last-Modified", it) }
                date?.let { setHeader("Date", it) }

                if (match != null) {

                    setResponseCode(206)

                    setHeader(
                        "Content-Range",
                        "bytes $start-$end/${content.size}"
                    )
                }

                setBody(
                    Buffer().write(
                        content, start, end - start + 1
                    )
                )
            }
        }

        fun run(
            workers: Int = 4,
            outageLimitMs: Long = 60_000L,
            checkpointMs: Long = 50L,
            onSave: (FluxSnapshot) -> Unit = {}
        ): Pair<FluxEngine, FluxResult> {

            var file: RandomAccessFile? = null

            fun open(fresh: Boolean): FileChannel {

                file?.close()

                val opened =
                    RandomAccessFile(store.dataFile(url), "rw")

                file = opened

                if (fresh) opened.setLength(0L)

                return opened.channel
            }

            val engine = FluxEngine(
                client,
                4,
                recovery = object : FluxRecovery {

                    override fun load() = store.load(url)

                    override fun reopen(
                        response: Response,
                        size: Long
                    ) = open(false)

                    override fun save(snapshot: FluxSnapshot) {
                        store.save(url, snapshot)
                        onSave(snapshot)
                    }

                    override fun clear() = store.forget(url)
                },
                outageLimitMs = outageLimitMs,
                checkpointMs = checkpointMs
            )

            try {

                return engine to engine.download(
                    Request.Builder().url(url).build(),
                    workers
                ) { _, _ -> open(true) }

            } finally {

                file?.close()

                assertEquals(0, engine.activeWorkers.get())
            }
        }

        fun assertContent() {
            assertArrayEquals(
                content,
                store.dataFile(url).readBytes()
            )
        }

        /** Runs until the server has gone away for good. */
        fun interruptAfter(rangeCount: Int): FluxSnapshot {

            intercept = { _, start ->
                if (start > 0 && ranges.get() >= rangeCount) {
                    dropped()
                } else null
            }

            try {
                run(outageLimitMs = 1_000L)
                fail("Transfer unexpectedly finished")
            } catch (_: IOException) {
                // Expected: the network never returned.
            }

            intercept = { _, _ -> null }

            ranges.set(0)

            return store.load(url)!!
        }

        override fun close() {
            client.connectionPool.evictAll()
            server.shutdown()
            directory.deleteRecursively()
        }
    }

    @Test
    fun longOutageIsSurvived() = Harness().use { h ->

        // Every range fails for longer than the old allowance of
        // three attempts and about three seconds.
        val downUntil = AtomicLong(0L)

        h.intercept = { _, start ->

            if (start > 0) {

                downUntil.compareAndSet(
                    0L,
                    if (h.ranges.get() >= 2) {
                        System.nanoTime() + 7_000_000_000L
                    } else 0L
                )

                if (System.nanoTime() < downUntil.get()) {
                    dropped()
                } else null

            } else null
        }

        val (engine, result) = h.run()

        assertEquals(DATA.size.toLong(), result.bytes)
        assertTrue(engine.interrupted)
        assertTrue(engine.retries.get() > 3)

        h.assertContent()
    }

    @Test
    fun failedTransferContinuesWhereItStopped() =
        Harness().use { h ->

            val saved = h.interruptAfter(2)

            assertTrue(saved.completed >= PROBE)
            assertTrue(saved.completed < DATA.size)

            val (engine, result) = h.run()

            assertEquals(DATA.size.toLong(), result.bytes)
            assertEquals(saved.completed, engine.resumedBytes)
            assertEquals(
                DATA.size.toLong(),
                engine.downloaded.get()
            )

            // Nothing that was already stored is read again.
            assertRead(engine, DATA.size - saved.completed)

            h.assertContent()
        }

    @Test
    fun cancelledTransferCanContinue() = Harness().use { h ->

        lateinit var stop: () -> Unit

        val saved = run {

            val engines = AtomicInteger(0)

            h.intercept = { _, start ->
                if (
                    start > 0 && h.ranges.get() >= 2 &&
                    engines.getAndIncrement() == 0
                ) stop()
                null
            }

            var file: RandomAccessFile? = null

            val engine = FluxEngine(
                h.client,
                4,
                recovery = object : FluxRecovery {
                    override fun load() = h.store.load(h.url)
                    override fun reopen(
                        response: Response,
                        size: Long
                    ) = error("Nothing to reopen")
                    override fun save(snapshot: FluxSnapshot) =
                        h.store.save(h.url, snapshot)
                    override fun clear() = h.store.forget(h.url)
                }
            )

            stop = { engine.cancel() }

            try {
                engine.download(
                    Request.Builder().url(h.url).build(), 4
                ) { _, _ ->
                    RandomAccessFile(
                        h.store.dataFile(h.url), "rw"
                    ).also { file = it }.channel
                }
                fail("Cancelled transfer finished")
            } catch (_: Exception) {
                assertTrue(engine.isCancelled())
            } finally {
                file?.close()
            }

            h.store.load(h.url)
        }

        assertNotNull(saved)

        h.intercept = { _, _ -> null }

        assertEquals(
            saved!!.completed,
            h.run().first.resumedBytes
        )

        h.assertContent()
    }

    @Test
    fun journalNeverClaimsBytesThatAreNotStored() =
        Harness().use { h ->

            h.intercept = { request, start ->

                if (start > 0) {

                    // Slow enough for many checkpoints.
                    val normal = Regex("""bytes=(\d+)-(\d+)""")
                        .matchEntire(
                            request.getHeader("Range")!!
                        )!!

                    val end = normal.groupValues[2].toInt()

                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("ETag", "\"v1\"")
                        .setHeader(
                            "Content-Range",
                            "bytes $start-$end/${DATA.size}"
                        )
                        .setBody(
                            Buffer().write(
                                DATA,
                                start.toInt(),
                                end - start.toInt() + 1
                            )
                        )
                        // Slow enough for several saves, even if
                        // the disk needs time for each flush.
                        .throttleBody(
                            30_000L, 50, TimeUnit.MILLISECONDS
                        )

                } else null
            }

            var partial = 0

            h.run(checkpointMs = 20L) { snapshot ->

                val stored = h.store.dataFile(h.url).readBytes()

                var position = 0L

                fun check(end: Long) {
                    for (i in position until end) {
                        if (
                            stored[i.toInt()] != DATA[i.toInt()]
                        ) fail("Byte $i was claimed too early")
                    }
                }

                for (range in snapshot.missing) {
                    check(range.start)
                    position = range.endExclusive
                }

                check(snapshot.size)

                if (snapshot.missing.isNotEmpty()) partial++
            }

            assertTrue("checkpoints=$partial", partial >= 5)

            h.assertContent()
        }

    @Test
    fun finishedDataIsNotDownloadedAgain() =
        Harness().use { h ->

            h.run()

            // Publication failed, so the journal still exists.
            assertEquals(
                emptyList<Segment>(),
                h.store.load(h.url)!!.missing
            )

            h.ranges.set(0)

            val (engine, result) = h.run()

            assertEquals(0, h.ranges.get())
            assertEquals(DATA.size.toLong(), result.bytes)
            assertEquals(
                DATA.size.toLong(),
                engine.resumedBytes
            )

            h.assertContent()
        }

    @Test
    fun differentSizeRestartsFromTheBeginning() =
        Harness().use { h ->

            h.interruptAfter(2)

            h.content = ByteArray(DATA.size - 1000) {
                (it % 13).toByte()
            }
            h.tag = "\"v2\""

            val (engine, _) = h.run()

            assertEquals(0L, engine.resumedBytes)

            h.assertContent()
        }

    @Test
    fun differentIdentityNeverMixesOrDestroysData() =
        Harness().use { h ->

            val saved = h.interruptAfter(2)

            h.tag = "\"v2\""

            try {
                h.run()
                fail("Versions were mixed")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("progress kept"))
            }

            assertEquals(saved, h.store.load(h.url))

            // The original version is available again.
            h.tag = "\"v1\""

            assertEquals(
                saved.completed,
                h.run().first.resumedBytes
            )

            h.assertContent()
        }

    @Test
    fun differentContentWithTheSameIdentityRestarts() =
        Harness().use { h ->

            h.interruptAfter(2)

            h.content = DATA.copyOf().also { it[100] = 77 }

            assertEquals(0L, h.run().first.resumedBytes)

            h.assertContent()
        }

    @Test
    fun serverThatStopsSupportingRangesKeepsProgress() =
        Harness().use { h ->

            val saved = h.interruptAfter(2)

            h.intercept = { _, _ ->
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(DATA))
            }

            try {
                h.run()
                fail("Saved progress was overwritten")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("progress kept"))
            }

            assertEquals(saved, h.store.load(h.url))
        }

    @Test
    fun expiredRedirectIsRenewedWithoutRestarting() =
        Harness().use { h ->

            val signature = AtomicInteger(1)
            val renewals = AtomicInteger(0)

            h.intercept = { request, start ->

                val path = request.path!!

                when {

                    path == "/file.bin" -> {

                        if (start > 0) renewals.incrementAndGet()

                        MockResponse()
                            .setResponseCode(302)
                            .setHeader(
                                "Location",
                                "/signed-${signature.get()}"
                            )
                    }

                    // The first signature expires mid-transfer.
                    path == "/signed-1" && start > 0 &&
                        h.ranges.get() >= 2 -> {

                        signature.set(2)

                        MockResponse().setResponseCode(403)
                    }

                    else -> null
                }
            }

            val (engine, result) = h.run()

            assertEquals("Parallel", result.mode)
            assertTrue(renewals.get() >= 1)
            assertEquals(0, engine.generation)

            // A restart would read the file twice.
            assertRead(engine, DATA.size.toLong())

            h.assertContent()
        }

    @Test
    fun redirectThatExpiresBeforeTheFirstBlockIsRenewed() =
        Harness().use { h ->

            val signature = AtomicInteger(1)

            h.intercept = { request, start ->

                when {

                    request.path == "/file.bin" ->
                        MockResponse()
                            .setResponseCode(302)
                            .setHeader(
                                "Location",
                                "/signed-${signature.get()}"
                            )

                    // Only the first request was allowed.
                    request.path == "/signed-1" && start > 0 -> {
                        signature.set(2)
                        MockResponse().setResponseCode(403)
                    }

                    else -> null
                }
            }

            val (engine, result) = h.run()

            assertEquals("Parallel", result.mode)
            assertEquals(0, engine.generation)

            h.assertContent()
        }

    @Test
    fun oldLastModifiedAllowsParallelDownload() =
        Harness().use { h ->

            h.tag = null
            h.modified = "Mon, 01 Jan 2024 00:00:00 GMT"
            h.date = "Tue, 22 Dec 2026 10:00:00 GMT"

            assertEquals("Parallel", h.run().second.mode)

            h.assertContent()
        }

    @Test
    fun uncertainValidatorsStayOnOneConnection() {

        val old = "Mon, 01 Jan 2024 00:00:00 GMT"
        val now = "Tue, 22 Dec 2026 10:00:00 GMT"

        for (
            (tag, modified, date) in listOf(
                Triple(null, old, null),
                Triple(null, now, now),
                Triple(null, null, now),
                Triple("W/\"v1\"", old, now)
            )
        ) {

            Harness().use { h ->

                h.tag = tag
                h.modified = modified
                h.date = date

                assertEquals(1, h.run().second.workers)

                h.assertContent()

                // Changed in 0.8.2. Old expectation: nothing is saved
                // without a tag and a date. Then a broken connection
                // cost the whole file. It is continued as one unbroken
                // prefix, after the content was compared.
                val saved = h.store.load(h.url)

                assertTrue(saved!!.missing.isEmpty())
            }
        }
    }

    @Test
    fun changedLastModifiedCannotMixVersions() =
        Harness().use { h ->

            h.tag = null
            h.modified = "Mon, 01 Jan 2024 00:00:00 GMT"
            h.date = "Tue, 22 Dec 2026 10:00:00 GMT"

            h.intercept = { _, start ->
                if (start > 0) {
                    h.modified = "Tue, 02 Jan 2024 00:00:00 GMT"
                }
                null
            }

            assertEquals(1, h.run().second.workers)

            h.assertContent()
        }
}

/**
 * A split range may waste at most one buffer. Changed in 0.9.0: the end
 * of a slow range may be requested twice, and that data is counted.
 */
private fun assertRead(engine: FluxEngine, useful: Long) {

    val excess = engine.metrics.payloadBytes.get() - useful

    assertTrue(
        "excess=$excess, splits=${engine.tailSplits.get()}, " +
            "copied=${engine.copiedEndBytes.get()}",
        excess in 0L..engine.tailSplits.get() * 131072L +
            engine.copiedEndBytes.get()
    )
}

private fun dropped(): MockResponse =
    MockResponse().setSocketPolicy(
        SocketPolicy.DISCONNECT_AFTER_REQUEST
    )
