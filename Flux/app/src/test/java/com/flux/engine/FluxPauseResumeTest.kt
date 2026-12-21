package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F4.11 owner-device feedback: live pause/resume button
 * support in [FluxEngine]. Parallel workers abort the
 * in-flight lease transfer on pause (lease remainder is
 * re-requested on resume); single-stream copies park in
 * place. Cancellation while paused must terminate promptly.
 */
class FluxPauseResumeTest {

    private val data: ByteArray =
        ByteArray(6 * 1024 * 1024) { i ->
            ((i * 31 + 7) % 251).toByte()
        }

    private fun newServer(
        ignoreRange: Boolean,
        throttleBytes: Long,
        throttleMs: Long
    ): MockWebServer {

        val server = MockWebServer()

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val header = request.getHeader("Range")

                if (header == null || ignoreRange) {

                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader(
                            "Content-Type",
                            "application/octet-stream"
                        )
                        .setBody(Buffer().write(data))
                        .throttleBody(
                            throttleBytes,
                            throttleMs,
                            TimeUnit.MILLISECONDS
                        )
                }

                val match = Regex(
                    """bytes=(\d+)-(\d+)"""
                ).matchEntire(header)
                    ?: return MockResponse()
                        .setResponseCode(400)

                val start = match.groupValues[1].toInt()
                val end = minOf(
                    match.groupValues[2].toInt(),
                    data.lastIndex
                )

                if (start !in data.indices || start > end) {
                    return MockResponse()
                        .setResponseCode(416)
                }

                if (start > 0 &&
                    request.getHeader("If-Range") !=
                    "\"fixture-v1\""
                ) {
                    return MockResponse()
                        .setResponseCode(412)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader(
                        "Content-Type",
                        "application/octet-stream"
                    )
                    .setHeader(
                        "Content-Range",
                        "bytes $start-$end/${data.size}"
                    )
                    .setHeader("ETag", "\"fixture-v1\"")
                    .setBody(
                        Buffer().write(
                            data,
                            start,
                            end - start + 1
                        )
                    )
                    .throttleBody(
                        throttleBytes,
                        throttleMs,
                        TimeUnit.MILLISECONDS
                    )
            }
        }

        server.start()
        return server
    }

    private fun newClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

    private class RunningDownload(
        val engine: FluxEngine,
        val thread: Thread,
        val result: AtomicReference<FluxResult?>,
        val error: AtomicReference<Throwable?>
    )

    private fun startDownload(
        server: MockWebServer,
        requestedWorkers: Int,
        file: File
    ): RunningDownload {

        val engine = FluxEngine(newClient())
        val result = AtomicReference<FluxResult?>(null)
        val error = AtomicReference<Throwable?>(null)
        val destination = RandomAccessFile(file, "rw")

        val thread = Thread {
            try {
                result.set(
                    engine.download(
                        Request.Builder()
                            .url(server.url("/fixture.bin"))
                            .build(),
                        requestedWorkers
                    ) { _, _ ->
                        destination.setLength(0)
                        destination.channel
                    }
                )
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                try {
                    destination.close()
                } catch (_: Exception) {
                }
            }
        }

        thread.start()
        return RunningDownload(engine, thread, result, error)
    }

    private fun waitForBytes(
        engine: FluxEngine,
        minimum: Long
    ) {

        val deadline = System.currentTimeMillis() + 15_000L

        while (engine.downloaded.get() < minimum) {

            if (System.currentTimeMillis() > deadline) {
                fail(
                    "Timed out waiting for $minimum bytes;" +
                        " stuck at ${engine.downloaded.get()}"
                )
            }

            Thread.sleep(25L)
        }
    }

    private fun assertPausedStalls(engine: FluxEngine) {

        engine.pause()
        assertTrue(engine.isPaused())

        // Let in-flight buffer writes settle, then prove
        // the byte counter is completely stationary.
        Thread.sleep(700L)
        val first = engine.downloaded.get()
        Thread.sleep(600L)
        val second = engine.downloaded.get()

        assertEquals(first, second)
        assertTrue(first < data.size.toLong())
    }

    @Test
    fun parallelPauseResumeCompletesByteExact() {

        val server = newServer(
            ignoreRange = false,
            throttleBytes = 128L * 1024L,
            throttleMs = 50L
        )
        val file = File.createTempFile("flux-pause", ".bin")

        try {
            val running = startDownload(server, 4, file)

            waitForBytes(running.engine, 512L * 1024L)
            assertPausedStalls(running.engine)

            running.engine.resume()
            assertFalse(running.engine.isPaused())

            running.thread.join(30_000L)
            assertFalse(running.thread.isAlive)
            assertNull(running.error.get())

            val result = running.result.get()
            assertNotNull(result)
            assertEquals(data.size.toLong(), result!!.bytes)
            assertTrue(file.readBytes().contentEquals(data))

        } finally {
            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun singleStreamPauseResumeCompletesByteExact() {

        val server = newServer(
            ignoreRange = true,
            throttleBytes = 128L * 1024L,
            throttleMs = 50L
        )
        val file = File.createTempFile("flux-pause-single", ".bin")

        try {
            val running = startDownload(server, 1, file)

            waitForBytes(running.engine, 512L * 1024L)
            assertPausedStalls(running.engine)

            running.engine.resume()

            running.thread.join(30_000L)
            assertFalse(running.thread.isAlive)
            assertNull(running.error.get())

            val result = running.result.get()
            assertNotNull(result)
            assertEquals(data.size.toLong(), result!!.bytes)
            assertTrue(file.readBytes().contentEquals(data))

        } finally {
            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun pauseThenCancelTerminatesPromptly() {

        val server = newServer(
            ignoreRange = false,
            throttleBytes = 64L * 1024L,
            throttleMs = 100L
        )
        val file = File.createTempFile("flux-pause-cancel", ".bin")

        try {
            val running = startDownload(server, 4, file)

            waitForBytes(running.engine, 512L * 1024L)

            running.engine.pause()
            Thread.sleep(400L)

            running.engine.cancel()

            running.thread.join(10_000L)
            assertFalse(
                "download thread must exit after cancel while paused",
                running.thread.isAlive
            )
            assertTrue(running.engine.isCancelled())
            assertNull(running.result.get())
            assertNotNull(running.error.get())

        } finally {
            server.shutdown()
            file.delete()
        }
    }
}
