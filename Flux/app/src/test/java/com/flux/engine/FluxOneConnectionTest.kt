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
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servers that send neither a tag nor a date. A phone lost 16.9 GB
 * because nothing was saved for such a file.
 */
class FluxOneConnectionTest {

    private val data = ByteArray(6 * 1024 * 1024 + 11) {
        (1 + (it * 23L + it / 503) % 250).toByte()
    }

    private val directory =
        Files.createTempDirectory("flux-one").toFile()

    private val store = FluxPartialStore(directory)
    private val server = MockWebServer()

    private val client = OkHttpClient.Builder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var content = data

    @Volatile
    private var tag: String? = null

    @Volatile
    private var ranges = true

    // How many long answers stop at [STOP], and in which way.
    private val stops = AtomicInteger(0)

    @Volatile
    private var silent = false

    // The start of every answer that was not a small sample.
    private val long = CopyOnWriteArrayList<Int>()

    private val falseClaims = CopyOnWriteArrayList<Long>()

    private var url = ""

    private companion object {
        const val STOP = 4 * 1024 * 1024
        const val PROBE = 262144
        const val LARGE = 80L * 1024 * 1024
        const val SAVED = 70L * 1024 * 1024
    }

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val range = Regex("""bytes=(\d+)-(\d*)""")
                    .matchEntire(request.getHeader("Range") ?: "")
                    .takeIf { ranges }

                val start = range?.groupValues?.get(1)?.toInt() ?: 0

                val last = range?.groupValues?.get(2)
                    ?.toIntOrNull() ?: content.lastIndex

                val response = MockResponse()

                tag?.let { response.setHeader("ETag", it) }

                if (range != null) {
                    response.setResponseCode(206).setHeader(
                        "Content-Range",
                        "bytes $start-$last/${content.size}"
                    )
                }

                val isLong = last - start >= PROBE

                if (isLong) long.add(start)

                val stop = if (
                    isLong && start < STOP &&
                    stops.getAndUpdate { maxOf(it - 1, 0) } > 0
                ) STOP else last + 1

                return response.setBody(
                    Buffer().write(content, start, stop - start)
                ).apply {
                    if (stop <= last) {
                        setHeader("Content-Length", last - start + 1)
                        if (!silent) {
                            setSocketPolicy(
                                SocketPolicy.DISCONNECT_AT_END
                            )
                        }
                    }
                }
            }
        }

        server.start()
        url = server.url("/f.bin").toString()
    }

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        server.shutdown()
        directory.deleteRecursively()
    }

    private var opened: RandomAccessFile? = null

    private fun open(fresh: Boolean): FileChannel {
        opened?.close()
        return RandomAccessFile(store.dataFile(KEY), "rw").also {
            opened = it
            if (fresh) it.setLength(0L)
        }.channel
    }

    private val KEY = "https://example.com/f.bin"

    private fun engine(
        relinked: Boolean = false,
        outageLimitMs: Long = 20_000L
    ) = FluxEngine(
        client,
        4,
        recovery = object : FluxRecovery {
            override val relinked = relinked
            override fun load() = store.load(KEY)
            override fun reopen(response: Response, size: Long) =
                open(false)
            override fun save(snapshot: FluxSnapshot) {
                if (snapshot.size != data.size.toLong()) {
                    store.save(KEY, snapshot)
                    return
                }
                val stored = store.dataFile(KEY).readBytes()
                val end = snapshot.missing.firstOrNull()?.start?.toInt()
                    ?: snapshot.size.toInt()
                if (
                    stored.size < end || content === data &&
                    (0 until end).any { stored[it] != data[it] }
                ) {
                    falseClaims.add(end.toLong())
                }
                store.save(KEY, snapshot)
            }
            override fun clear() = store.forget(KEY)
        },
        outageLimitMs = outageLimitMs,
        checkpointMs = 20L
    )

    private fun run(engine: FluxEngine): FluxResult = try {
        engine.download(
            Request.Builder().url(url).build(), 0
        ) { _, _ -> open(true) }
    } finally {
        opened?.close()
    }

    private fun refusal(engine: FluxEngine): String = try {
        run(engine)
        fail("The saved part was not protected")
        ""
    } catch (e: IOException) {
        e.message.orEmpty()
    }

    private fun assertComplete() {
        assertArrayEquals(content, store.dataFile(KEY).readBytes())
        assertEquals(emptyList<Long>(), falseClaims.toList())
    }

    /** Ends a session at [STOP] with saved progress. */
    private fun interrupt(): FluxSnapshot {

        stops.set(Int.MAX_VALUE)

        try {
            run(engine(outageLimitMs = 0L))
            fail("Finished without its last part")
        } catch (_: IOException) {
            // Expected.
        }

        stops.set(0)
        long.clear()

        return store.load(KEY)!!.also {
            assertEquals(STOP.toLong(), it.completed)
        }
    }

    /** A large unfinished file, without downloading one. */
    private fun largeProgress(validator: String): FluxSnapshot {

        RandomAccessFile(store.dataFile(KEY), "rw").use {
            it.setLength(SAVED)
        }

        return FluxSnapshot(
            LARGE, validator, listOf(Segment(SAVED, LARGE))
        ).also { store.save(KEY, it) }
    }

    @Test
    fun aBrokenConnectionContinuesInsteadOfStartingAgain() {

        serve()
        stops.set(1)

        val engine = engine()

        run(engine)

        assertComplete()

        // One start at zero and one at the place of the break.
        assertEquals(listOf(0, STOP), long.toList())

        assertTrue(
            engine.metrics.payloadBytes.get() < data.size + PROBE
        )

        // The average speed must still cover the whole download.
        assertEquals(0L, engine.resumedBytes)

        assertEquals(1, engine.retries.get())
        assertEquals(1, engine.retryReasons["connection broke"])
    }

    @Test
    fun aSilentConnectionIsReplacedSoon() {

        serve()
        silent = true
        stops.set(1)

        val engine = engine()
        val started = System.nanoTime()

        run(engine)

        val seconds = (System.nanoTime() - started) / 1_000_000_000L

        assertComplete()
        assertEquals(listOf(0, STOP), long.toList())
        assertTrue("$seconds s", seconds in 9L..25L)
        assertEquals(1, engine.retryReasons["no data in time"])
    }

    @Test
    fun aNewSessionContinuesAndSurvivesAnotherBreak() {

        serve()

        val saved = interrupt()

        content = data
        val engine = engine()

        // The first answer of the new session breaks at once.
        silent = false
        breakNext = true

        run(engine)

        assertEquals(saved.completed, engine.resumedBytes)
        assertComplete()
        assertTrue(long.all { it >= STOP })
    }

    @Volatile
    private var breakNext = false
        set(value) {
            field = value
            if (!value) return

            val usual = server.dispatcher

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(
                    request: RecordedRequest
                ): MockResponse {
                    if (
                        breakNext && request.getHeader("Range") ==
                        "bytes=$STOP-"
                    ) {
                        breakNext = false
                        return MockResponse().setSocketPolicy(
                            SocketPolicy.DISCONNECT_AFTER_REQUEST
                        )
                    }
                    return usual.dispatch(request)
                }
            }
        }

    @Test
    fun anotherFileWithTheSameSizeAndStartIsRefused() {

        serve()

        val saved = interrupt()
        val before = store.dataFile(KEY).readBytes()

        content = data.copyOf().also {
            for (at in PROBE until it.size) {
                it[at] = (it[at] + 1).toByte()
            }
        }

        val message = refusal(engine())

        assertTrue(message, "progress kept" in message)
        assertEquals(saved, store.load(KEY))
        assertArrayEquals(before, store.dataFile(KEY).readBytes())
    }

    @Test
    fun aNewLinkContinuesAfterTheContentWasCompared() {

        serve()

        val saved = interrupt()
        val engine = engine(relinked = true)

        run(engine)

        assertEquals(saved.completed, engine.resumedBytes)
        assertComplete()
    }

    @Test
    fun aNewLinkToAnotherFileIsRefused() {

        serve()

        val saved = interrupt()

        content = data.copyOf().also {
            for (at in PROBE until it.size) {
                it[at] = (it[at] + 1).toByte()
            }
        }

        val message = refusal(engine(relinked = true))

        assertTrue(message, "progress kept" in message)
        assertEquals(saved, store.load(KEY))
    }

    @Test
    fun aSmallFileStartsAgainIfTheServerCannotContinue() {

        ranges = false
        serve()
        stops.set(1)

        run(engine())

        assertEquals(listOf(0, 0), long.toList())
        assertComplete()
    }

    @Test
    fun aLargeFileIsNotStartedAgainWithoutAQuestion() {

        ranges = false
        serve()

        val saved = largeProgress("weak -\t-")
        val message = refusal(engine())

        assertTrue(message, "delete the unfinished file" in message)
        assertTrue(message, "progress kept" in message)
        assertEquals(saved, store.load(KEY))
        assertEquals(SAVED, store.dataFile(KEY).length())
    }

    @Test
    fun aLargeFileIsKeptIfItBreaksOnAServerWithoutRanges() {

        val answers = AtomicInteger(0)

        // Ignores ranges and always stops after 70 MiB.
        val plain = ServerSocket(0)

        val sender = Thread {
            try {
                while (true) plain.accept().use { socket ->

                    val lines = socket.getInputStream().bufferedReader()
                    while (!lines.readLine().isNullOrEmpty()) Unit

                    answers.incrementAndGet()

                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Length: $LARGE\r\n\r\n")
                            .toByteArray()
                    )

                    val block = ByteArray(1024 * 1024)
                    repeat((SAVED / block.size).toInt()) {
                        out.write(block)
                    }
                    out.flush()
                }
            } catch (_: IOException) {
                // Closed at the end of the test.
            }
        }.apply { isDaemon = true; start() }

        url = "http://127.0.0.1:${plain.localPort}/f.bin"

        try {

            val message = refusal(engine())

            assertTrue(message, "delete the unfinished file" in message)
            assertEquals(2, answers.get())
            assertEquals(SAVED, store.load(KEY)!!.completed)
            assertEquals(SAVED, store.dataFile(KEY).length())

        } finally {
            plain.close()
            sender.join(5_000L)
        }
    }

    @Test
    fun aLargeFileIsKeptIfTheServerHasAnotherSizeNow() {

        tag = "\"v2\""
        serve()

        val saved = largeProgress("\"v1\"")
        val message = refusal(engine())

        assertTrue(message, "delete the unfinished file" in message)
        assertEquals(saved, store.load(KEY))
        assertEquals(SAVED, store.dataFile(KEY).length())

        // Deleting is the answer to the question.
        store.discard(KEY)
        assertNull(store.load(KEY))

        run(engine())

        assertComplete()
    }
}
