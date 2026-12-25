package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Files without a reliable version over several connections. The
 * connections prove with overlapping parts that the file is the same.
 */
class FluxSeveralConnectionsTest {

    private val directory =
        Files.createTempDirectory("flux-several").toFile()

    private val store = FluxPartialStore(directory)
    private val server = MockWebServer()

    private val client = OkHttpClient.Builder()
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private var size = 12L * 1024 * 1024 + 11

    /** Byte at a position in a version of the file. */
    private var byte: (Long, Int) -> Byte = { at, version ->
        (1 + (at * 23 + at / 503 + version * 7) % 250).toByte()
    }

    /** The version that a request gets, by its start and number. */
    @Volatile
    private var version: (Long, Int) -> Int = { _, _ -> 0 }

    @Volatile
    private var tag: (Long) -> String? = { null }

    @Volatile
    private var stopAfter = Int.MAX_VALUE

    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val answered = AtomicInteger(0)
    private val key = "https://example.com/f.bin"
    private var opened: RandomAccessFile? = null

    private fun start(request: RecordedRequest) =
        request.getHeader("Range")!!
            .substringAfter('=').substringBefore('-').toLong()

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                requests.add(request)

                val number = answered.incrementAndGet()

                val range = request.getHeader("Range")
                    ?.substringAfter('=')?.split('-')

                val start = range?.get(0)?.toLong() ?: 0L

                val last = range?.get(1)?.toLongOrNull() ?: (size - 1)

                if (number > stopAfter) {
                    return MockResponse().setResponseCode(404)
                }

                val kind = version(start, number)

                val body = ByteArray((last - start + 1).toInt()) {
                    byte(start + it, kind)
                }

                return MockResponse()
                    .setBody(Buffer().write(body))
                    // Several requests must overlap in time.
                    .throttleBody(
                        256 * 1024L, 10, TimeUnit.MILLISECONDS
                    )
                    .apply {
                        tag(start)?.let { setHeader("ETag", it) }
                        if (range != null) {
                            setResponseCode(206).setHeader(
                                "Content-Range",
                                "bytes $start-$last/$size"
                            )
                        }
                    }
            }
        }

        server.start()
    }

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        server.shutdown()
        directory.deleteRecursively()
    }

    private fun open(fresh: Boolean): FileChannel {
        opened?.close()
        return RandomAccessFile(store.dataFile(key), "rw").also {
            opened = it
            if (fresh) it.setLength(0L)
        }.channel
    }

    private fun engine(
        from: Long = 1024 * 1024L,
        recoverable: Boolean = true
    ) = FluxEngine(
        client,
        4,
        recovery = if (!recoverable) null else object : FluxRecovery {
            override fun load() = store.load(key)
            override fun reopen(response: Response, size: Long) =
                open(false)
            override fun save(snapshot: FluxSnapshot) =
                store.save(key, snapshot)
            override fun clear() = store.forget(key)
        },
        outageLimitMs = 3_000L,
        checkpointMs = 20L,
        unprovenFrom = from
    )

    private fun run(engine: FluxEngine, workers: Int = 4) = try {
        engine.download(
            Request.Builder().url(server.url("/f.bin")).build(), workers
        ) { _, _ -> open(true) }
    } finally {
        opened?.close()
    }

    private fun refusal(engine: FluxEngine): String = try {
        run(engine)
        fail("A wrong file was accepted")
        ""
    } catch (e: IOException) {
        e.message.orEmpty()
    }

    private fun assertComplete(kind: Int = 0) {

        val stored = store.dataFile(key).readBytes()

        assertEquals(size, stored.size.toLong())
        assertEquals(
            -1,
            stored.indices.indexOfFirst {
                stored[it] != byte(it.toLong(), kind)
            }
        )
    }

    /** Stops a download that has several unfinished parts. */
    private fun interrupt(): FluxSnapshot {

        stopAfter = 4

        try {
            run(engine())
            fail("Finished without its last part")
        } catch (_: IOException) {
            // Expected.
        }

        stopAfter = Int.MAX_VALUE
        requests.clear()

        return store.load(key)!!
    }

    @Test
    fun severalConnectionsBuildOneCorrectFile() {

        serve()

        val engine = engine()
        val result = run(engine)

        assertComplete()
        assertEquals(4, result.workers)
        assertTrue(engine.comparedPlaces >= 3)
        assertTrue(requests.none { it.getHeader("If-Range") != null })
        assertTrue(
            engine.metrics.payloadBytes.get() -
                engine.copiedEndBytes.get() < size + 512 * 1024
        )
    }

    @Test
    fun aWeakTagIsNoObstacle() {

        tag = { "W/\"5\"" }
        serve()

        assertEquals(4, run(engine()).workers)
        assertComplete()
        assertTrue(requests.none { it.getHeader("If-Range") != null })
    }

    @Test
    fun oneConnectionIsKeptWhereTheProofIsNotPossibleOrNotWorthIt() {

        serve()

        assertEquals(1, run(engine(from = size + 1)).workers)
        assertComplete()
        assertEquals(1, run(engine(recoverable = false)).workers)
        assertComplete()
        assertEquals(1, run(engine(), workers = 1).workers)
        assertComplete()
    }

    @Test
    fun differentContentForEachRequestIsNeverMixed() {

        version = { _, number -> number % 3 }
        serve()

        val result = run(engine())

        assertEquals(1, result.workers)

        val stored = store.dataFile(key).readBytes()

        assertTrue(
            (0..2).any { kind ->
                stored.indices.all { stored[it] == byte(it.toLong(), kind) }
            }
        )
    }

    @Test
    fun aDifferentTagIsNotAccepted() {

        tag = { start -> if (start == 0L) "W/\"1\"" else "W/\"2\"" }
        version = { start, _ -> if (start == 0L) 0 else 1 }
        serve()

        assertEquals(1, run(engine()).workers)
        assertComplete()
    }

    @Test
    fun aDownloadWithSeveralGapsContinues() {

        serve()

        val saved = interrupt()

        assertTrue(saved.completed > 0L)

        val engine = engine()

        run(engine)

        assertComplete()
        assertEquals(saved.completed, engine.resumedBytes)
        assertTrue(
            engine.metrics.payloadBytes.get() -
                engine.copiedEndBytes.get() <
                size - saved.completed + 2 * 1024 * 1024
        )
    }

    @Test
    fun anotherFileAtTheSameAddressKeepsTheProgress() {

        serve()

        val saved = interrupt()

        version = { _, _ -> 1 }

        assertTrue(refusal(engine()).endsWith("progress kept"))
        assertEquals(saved.completed, store.load(key)!!.completed)
    }

    @Test
    fun anotherSizeKeepsTheProgress() {

        serve()

        val saved = interrupt()

        size -= 5

        assertTrue(refusal(engine()).endsWith("progress kept"))
        assertEquals(saved.completed, store.load(key)!!.completed)
    }

    @Test
    fun progressOfOneConnectionContinuesOverSeveral() {

        serve()

        val half = 5L * 1024 * 1024

        store.dataFile(key).writeBytes(
            ByteArray(half.toInt()) { byte(it.toLong(), 0) }
        )
        store.save(
            key,
            FluxSnapshot(size, "weak -\t-", listOf(Segment(half, size)))
        )

        assertEquals(4, run(engine()).workers)
        assertComplete()
    }

    /** 80 MiB, of which the first 70 are saved and only zeros. */
    private fun largeFile() {

        size = 80L * 1024 * 1024

        val saved = 70L * 1024 * 1024
        val content = byte

        byte = { at, kind -> if (at < saved) 0 else content(at, kind) }

        RandomAccessFile(store.dataFile(key), "rw").use {
            it.setLength(saved)
        }
        store.save(
            key,
            FluxSnapshot(size, "weak -\t-", listOf(Segment(saved, size)))
        )
    }

    @Test
    fun aMixedLargeFileIsStoppedAndNeverContinued() {

        largeFile()

        // Every connection behind this place has another version.
        version = { start, _ ->
            if (start > 72L * 1024 * 1024) 1 else 0
        }
        serve()

        assertTrue(
            refusal(engine()).startsWith(
                "The server sent different versions"
            )
        )
        assertTrue(store.dataFile(key).length() > 0L)

        version = { _, _ -> 0 }

        val before = requests.size

        assertTrue(
            refusal(engine()).startsWith(
                "The server sent different versions"
            )
        )
        assertEquals(before, requests.size)
    }

    @Test
    fun aCorrectLargeFileIsFinished() {

        largeFile()
        serve()

        run(engine())

        assertNull(
            RandomAccessFile(store.dataFile(key), "r").use { file ->
                file.seek(70L * 1024 * 1024)
                val rest = ByteArray(10 * 1024 * 1024)
                file.readFully(rest)
                rest.indices.firstOrNull {
                    rest[it] != byte(70L * 1024 * 1024 + it, 0)
                }
            }
        )
    }

    /**
     * The first request only confirms the file. Over a slow connection
     * the others must not wait until 256 KB have arrived.
     */
    @Test
    fun allConnectionsStartAfterAShortFirstRequest() {

        serve()
        run(engine())
        assertComplete()

        assertEquals("bytes=0-8191", requests[0].getHeader("Range"))
        assertTrue(
            "${requests.map { it.getHeader("Range") }}",
            requests.drop(1).any { start(it) <= 8_192L }
        )
    }

    /** Stopped at once: the saved start is shorter than usual. */
    @Test
    fun aVeryShortStartIsComparedAndContinued() {

        serve()

        val saved = 40_000L

        store.dataFile(key).writeBytes(
            ByteArray(saved.toInt()) { byte(it.toLong(), 0) }
        )
        store.save(
            key,
            FluxSnapshot(size, "weak -\t-", listOf(Segment(saved, size)))
        )

        run(engine())
        assertComplete()

        // Never over the network again.
        assertTrue(
            requests.drop(1).none { start(it) in 8_192L until saved - 16_384L }
        )
    }
}
