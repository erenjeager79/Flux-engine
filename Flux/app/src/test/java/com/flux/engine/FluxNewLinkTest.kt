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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Continuing a file from a newly pasted link, and network holds. */
class FluxNewLinkTest {

    private class Served(
        val content: ByteArray,
        val etag: String? = null,
        val modified: String? = null
    )

    private class Harness : Closeable {

        val data = ByteArray(20 * 1024 * 1024 + 313) {
            (1 + (it * 13L + it / 613) % 250).toByte()
        }

        val files = HashMap<String, Served>()

        val directory = Files.createTempDirectory("flux-link").toFile()
        val store = FluxPartialStore(directory)
        val server = MockWebServer()
        val client = OkHttpClient()
        val key = "https://example.com/original"

        val ranges = AtomicInteger(0)

        /** Drops connections for later ranges once this is reached. */
        @Volatile
        var dropAfter = Int.MAX_VALUE

        @Volatile
        var onRange: () -> Unit = {}

        init {
            server.dispatcher = object : Dispatcher() {

                override fun dispatch(
                    request: RecordedRequest
                ): MockResponse {

                    val served = files.getValue(request.path!!)

                    val range = request.getHeader("Range")
                        ?: return MockResponse().setBody(
                            Buffer().write(served.content)
                        )

                    val (start, asked) = Regex("""bytes=(\d+)-(\d+)""")
                        .matchEntire(range)!!
                        .destructured
                        .let { (a, b) -> a.toInt() to b.toInt() }

                    val last = minOf(asked, served.content.lastIndex)

                    if (start > 0) {
                        onRange()
                        if (ranges.incrementAndGet() > dropAfter) {
                            return MockResponse().setSocketPolicy(
                                SocketPolicy.DISCONNECT_AFTER_REQUEST
                            )
                        }
                    }

                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader(
                            "Content-Range",
                            "bytes $start-$last/${served.content.size}"
                        )
                        .setBody(
                            Buffer().write(
                                served.content,
                                start,
                                last - start + 1
                            )
                        )
                        .apply {
                            served.etag?.let { setHeader("ETag", it) }
                            served.modified?.let {
                                setHeader("Last-Modified", it)
                                setHeader(
                                    "Date",
                                    "Tue, 22 Dec 2026 10:00:00 GMT"
                                )
                            }
                        }
                }
            }
            server.start()
        }

        fun engine(
            relinked: Boolean,
            outageLimitMs: Long = 60_000L
        ) = FluxEngine(
            client,
            4,
            recovery = object : FluxRecovery {
                override val relinked = relinked
                override fun load() = store.load(key)
                override fun reopen(response: Response, size: Long) =
                    RandomAccessFile(store.dataFile(key), "rw").channel
                override fun save(snapshot: FluxSnapshot) =
                    store.save(key, snapshot)
                override fun clear() = store.forget(key)
            },
            outageLimitMs = outageLimitMs,
            checkpointMs = 20L
        )

        fun run(path: String, engine: FluxEngine) = engine.download(
            Request.Builder().url(server.url(path)).build(), 4
        ) { _, _ ->
            RandomAccessFile(store.dataFile(key), "rw")
                .apply { setLength(0L) }
                .channel
        }

        /** Leaves an unfinished file behind. */
        fun interrupt(etag: String? = "\"v1\""): FluxSnapshot {

            files["/old"] = Served(data, etag, MODIFIED)

            dropAfter = 2

            try {
                run("/old", engine(false, 800L))
                fail("The download was not interrupted")
            } catch (_: IOException) {
                // Expected.
            }

            dropAfter = Int.MAX_VALUE

            return store.load(key)!!
        }

        fun refuses(path: String, before: FluxSnapshot): String {

            val saved = store.dataFile(key).readBytes()

            val message = try {
                run(path, engine(true))
                fail("A different file was accepted")
                ""
            } catch (e: IOException) {
                e.message.orEmpty()
            }

            // Nothing was lost by trying.
            assertEquals(before, store.load(key))
            assertArrayEquals(saved, store.dataFile(key).readBytes())
            assertTrue(message, message.contains("progress kept"))

            return message
        }

        override fun close() {
            client.connectionPool.evictAll()
            server.shutdown()
            directory.deleteRecursively()
        }
    }

    private companion object {
        const val MODIFIED = "Tue, 01 Dec 2026 10:00:00 GMT"
    }

    @Test
    fun newLinkForTheSameFileContinues() = Harness().use { h ->

        val saved = h.interrupt()

        h.files["/new"] = Served(h.data, "\"v1\"")

        val engine = h.engine(true)

        h.run("/new", engine)

        assertEquals(saved.completed, engine.resumedBytes)
        assertArrayEquals(h.data, h.store.dataFile(h.key).readBytes())

        // Only the missing part, the start and a few samples.
        assertTrue(
            engine.metrics.payloadBytes.get() <
                h.data.size - saved.completed + 1024 * 1024
        )
    }

    @Test
    fun serverWithoutTheOldTagIsComparedByContent() =
        Harness().use { h ->

            h.interrupt()

            // Another host may only offer a date.
            h.files["/new"] = Served(
                h.data, null, "Wed, 02 Dec 2026 10:00:00 GMT"
            )

            h.run("/new", h.engine(true))

            assertArrayEquals(
                h.data, h.store.dataFile(h.key).readBytes()
            )
        }

    @Test
    fun conflictingTagIsRefused() = Harness().use { h ->

        val saved = h.interrupt()

        h.files["/new"] = Served(h.data, "\"v2\"")

        h.refuses("/new", saved)
    }

    @Test
    fun differentSizeIsRefused() = Harness().use { h ->

        val saved = h.interrupt()

        h.files["/new"] = Served(h.data.copyOf(h.data.size + 5), "\"v1\"")

        h.refuses("/new", saved)
    }

    @Test
    fun tinyFileIsRefused() = Harness().use { h ->

        val saved = h.interrupt()

        h.files["/new"] = Served(ByteArray(900) { 7 }, "\"v1\"")

        h.refuses("/new", saved)
    }

    @Test
    fun otherSizeWithoutTagIsRefused() = Harness().use { h ->

        val saved = h.interrupt()

        h.files["/new"] = Served(h.data.copyOf(h.data.size / 2))

        h.refuses("/new", saved)
    }

    @Test
    fun differentContentBehindTheSameStartIsRefused() =
        Harness().use { h ->

            val saved = h.interrupt()

            // Same size and first megabyte, no comparable tag.
            val other = h.data.copyOf().also {
                for (at in 1024 * 1024 until it.size) {
                    it[at] = (it[at] + 1).toByte()
                }
            }

            h.files["/new"] = Served(other, null, MODIFIED)

            h.refuses("/new", saved)
        }

    @Test
    fun missingValidatorOnTheNewServerIsRefused() =
        Harness().use { h ->

            val saved = h.interrupt()

            h.files["/new"] = Served(h.data)

            h.refuses("/new", saved)
        }

    @Test
    fun phoneWithoutNetworkWaitsLongerThanTheOutageLimit() =
        Harness().use { h ->

            h.files["/f"] = Served(h.data, "\"v1\"")

            val engine = h.engine(false, outageLimitMs = 700L)

            val started = AtomicLong(0L)

            // From the third range on, nothing is answered.
            h.dropAfter = 2

            h.onRange = {
                if (h.ranges.get() >= 2 &&
                    started.compareAndSet(0L, System.nanoTime())
                ) {
                    engine.holdForNetwork(true)

                    Thread {
                        Thread.sleep(3_000L)
                        h.dropAfter = Int.MAX_VALUE
                        engine.holdForNetwork(false)
                    }.start()
                }
            }

            h.run("/f", engine)

            assertTrue(
                System.nanoTime() - started.get() > 2_900_000_000L
            )
            assertTrue(engine.interrupted)
            assertArrayEquals(
                h.data, h.store.dataFile(h.key).readBytes()
            )
        }

    @Test
    fun pauseSavesProgressWithoutWaitingForTheTimer() =
        Harness().use { h ->

            h.files["/f"] = Served(h.data, "\"v1\"")

            val engine = FluxEngine(
                h.client,
                4,
                recovery = object : FluxRecovery {
                    override fun load() = h.store.load(h.key)
                    override fun reopen(
                        response: Response, size: Long
                    ) = error("Nothing saved")
                    override fun save(snapshot: FluxSnapshot) =
                        h.store.save(h.key, snapshot)
                    override fun clear() = h.store.forget(h.key)
                },
                checkpointMs = 600_000L
            )

            var saved: FluxSnapshot? = null

            h.onRange = {
                if (h.ranges.get() == 3) {
                    engine.pause()
                    Thread {
                        Thread.sleep(2_000L)
                        saved = h.store.load(h.key)
                        engine.resume()
                    }.start()
                }
            }

            h.run("/f", engine)

            assertTrue(checkNotNull(saved).completed > 0L)
            assertArrayEquals(
                h.data, h.store.dataFile(h.key).readBytes()
            )
        }
}
