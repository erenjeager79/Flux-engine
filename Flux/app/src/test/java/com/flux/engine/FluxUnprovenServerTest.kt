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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Servers without a strong identity, and answers that never end. */
class FluxUnprovenServerTest {

    private val data = ByteArray(6 * 1024 * 1024 + 11) {
        (1 + (it * 23L + it / 503) % 250).toByte()
    }

    private val directory =
        Files.createTempDirectory("flux-unproven").toFile()

    private val store = FluxPartialStore(directory)
    private val server = MockWebServer()

    private val client = OkHttpClient.Builder()
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var content = data

    // The connection breaks after this position in the file.
    @Volatile
    private var breaksAt = Int.MAX_VALUE

    private val requests = AtomicInteger(0)
    private var url = ""

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                requests.incrementAndGet()

                val range = Regex("""bytes=(\d+)-(\d*)""")
                    .matchEntire(request.getHeader("Range") ?: "")

                val start = range?.groupValues?.get(1)?.toInt() ?: 0

                val last = range?.groupValues?.get(2)
                    ?.toIntOrNull() ?: content.lastIndex

                val response = MockResponse()
                    .setHeader("ETag", "W/\"v1\"")

                if (range != null) {
                    response.setResponseCode(206).setHeader(
                        "Content-Range",
                        "bytes $start-$last/${content.size}"
                    )
                }

                val stop = minOf(last + 1, breaksAt)

                if (stop <= start) {
                    return response
                        .setHeader("Content-Length", last - start + 1)
                        .setSocketPolicy(
                            SocketPolicy.DISCONNECT_AFTER_REQUEST
                        )
                }

                return response.setBody(
                    Buffer().write(content, start, stop - start)
                ).apply {
                    if (stop <= last) {
                        setHeader("Content-Length", last - start + 1)
                        setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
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

    private fun download(outageLimitMs: Long): FluxEngine {

        val engine = FluxEngine(
            client,
            4,
            recovery = object : FluxRecovery {
                override fun load() = store.load(url)
                override fun reopen(response: Response, size: Long) =
                    open(false)
                override fun save(snapshot: FluxSnapshot) =
                    store.save(url, snapshot)
                override fun clear() = store.forget(url)
            },
            outageLimitMs = outageLimitMs,
            checkpointMs = 20L
        )

        try {
            engine.download(
                Request.Builder().url(url).build(), 4
            ) { _, _ -> open(true) }
        } finally {
            opened?.close()
        }

        return engine
    }

    private var opened: RandomAccessFile? = null

    private fun open(fresh: Boolean): FileChannel {
        opened?.close()
        return RandomAccessFile(store.dataFile(url), "rw").also {
            opened = it
            if (fresh) it.setLength(0L)
        }.channel
    }

    private fun interrupt(): FluxSnapshot {

        breaksAt = 4 * 1024 * 1024

        try {
            download(1_000L)
            fail("Finished without its last part")
        } catch (_: IOException) {
            // Expected.
        }

        breaksAt = Int.MAX_VALUE

        val saved = store.load(url)

        assertNotNull(saved)
        assertTrue(saved!!.completed > 1024 * 1024)

        return saved
    }

    @Test
    fun aWeaklyIdentifiedFileContinues() {

        serve()

        val saved = interrupt()
        val engine = download(5_000L)

        assertEquals(saved.completed, engine.resumedBytes)
        assertArrayEquals(data, store.dataFile(url).readBytes())
    }

    @Test
    fun aChangedFileWithTheSameWeakIdentityIsNotMixed() {

        serve()

        val saved = interrupt()

        // Same size and tag, but another file.
        content = data.reversedArray()

        try {
            download(5_000L)
            // Starting again is safe too.
            assertArrayEquals(content, store.dataFile(url).readBytes())
        } catch (e: IOException) {
            assertTrue("$e", "progress kept" in e.message.orEmpty())
            assertEquals(
                saved.completed, store.load(url)!!.completed
            )
        }
    }

    @Test
    fun aConnectionClosedInTheMiddleContinues() {

        serve()

        breaksAt = 4 * 1024 * 1024

        // The server closes the first connections, then recovers.
        val repair = Thread {
            while (requests.get() < 2) Thread.sleep(5L)
            Thread.sleep(200L)
            breaksAt = Int.MAX_VALUE
        }.apply { start() }

        download(30_000L)

        repair.join()

        assertArrayEquals(data, store.dataFile(url).readBytes())
    }

    @Test
    fun aServerThatNeverGetsFurtherEndsAtTheLimitWithProgress() {

        serve()

        breaksAt = 4 * 1024 * 1024

        val started = System.nanoTime()

        try {
            download(3_000L)
            fail("Finished without its last part")
        } catch (_: IOException) {
            // Expected.
        }

        val seconds = (System.nanoTime() - started) / 1_000_000_000L

        assertTrue("$seconds s", seconds < 30L)
        assertTrue("$requests requests", requests.get() < 40)
        assertTrue(store.load(url)!!.completed > 1024 * 1024)
    }
}
