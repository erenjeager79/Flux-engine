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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * F4.11 durable resume across engine instances — the JVM
 * stand-in for process death (clearing recents): engine 1
 * is paused, its coverage snapshot taken, then cancelled;
 * a brand-new engine 2 resumes onto the same stage file
 * transferring ONLY the missing intervals. Identity drift
 * must raise ResumeMismatchException, never corrupt.
 */
class FluxResumeTest {

    private val data: ByteArray =
        ByteArray(6 * 1024 * 1024) { i ->
            ((i * 17 + 3) % 241).toByte()
        }

    private inner class FixtureServer(
        val ignoreRange: AtomicBoolean = AtomicBoolean(false),
        val etag: AtomicReference<String> =
            AtomicReference("\"fixture-v1\""),
        val servedBytes: AtomicLong = AtomicLong(0L)
    ) {

        val server: MockWebServer = MockWebServer()

        init {

            server.dispatcher = object : Dispatcher() {

                override fun dispatch(
                    request: RecordedRequest
                ): MockResponse {

                    val header = request.getHeader("Range")
                    val tag = etag.get()

                    if (header == null || ignoreRange.get()) {

                        servedBytes.addAndGet(
                            data.size.toLong()
                        )

                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader(
                                "Content-Type",
                                "application/octet-stream"
                            )
                            .setHeader("ETag", tag)
                            .setBody(Buffer().write(data))
                            .throttleBody(
                                128L * 1024L,
                                50L,
                                TimeUnit.MILLISECONDS
                            )
                    }

                    val match = Regex(
                        """bytes=(\d+)-(\d*)"""
                    ).matchEntire(header)
                        ?: return MockResponse()
                            .setResponseCode(400)

                    val start = match.groupValues[1].toInt()
                    val requestedEnd =
                        match.groupValues[2].toIntOrNull()

                    val end = if (requestedEnd == null) {

                        data.lastIndex

                    } else {

                        minOf(requestedEnd, data.lastIndex)
                    }

                    if (start !in data.indices ||
                        start > end
                    ) {
                        return MockResponse()
                            .setResponseCode(416)
                    }

                    if (start > 0 &&
                        request.getHeader("If-Range") != null &&
                        request.getHeader("If-Range") != tag
                    ) {
                        return MockResponse()
                            .setResponseCode(412)
                    }

                    val length = end - start + 1
                    servedBytes.addAndGet(length.toLong())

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
                        .setHeader("ETag", tag)
                        .setBody(
                            Buffer().write(data, start, length)
                        )
                        .throttleBody(
                            128L * 1024L,
                            50L,
                            TimeUnit.MILLISECONDS
                        )
                }
            }

            server.start()
        }
    }

    private fun newClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

    private fun waitForBytes(
        engine: FluxEngine,
        minimum: Long
    ) {

        val deadline = System.currentTimeMillis() + 20_000L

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

    private class Running(
        val engine: FluxEngine,
        val thread: Thread,
        val error: AtomicReference<Throwable?>
    )

    private fun startEngine(
        fixture: FixtureServer,
        workers: Int,
        file: File,
        truncate: Boolean
    ): Running {

        val engine = FluxEngine(newClient())
        val error = AtomicReference<Throwable?>(null)
        val destination = RandomAccessFile(file, "rw")

        val thread = Thread {
            try {
                engine.download(
                    Request.Builder()
                        .url(fixture.server.url("/fixture.bin"))
                        .build(),
                    workers
                ) { _, _ ->
                    if (truncate) {
                        destination.setLength(0L)
                    }
                    destination.channel
                }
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
        return Running(engine, thread, error)
    }

    private fun pauseSnapshotAndKill(
        running: Running
    ): List<FluxCoverageInterval> {

        running.engine.pause()
        Thread.sleep(800L)

        val coverage = running.engine.snapshotCoverage()

        running.engine.cancel()
        running.thread.join(10_000L)

        assertFalse(running.thread.isAlive)

        return coverage
    }

    @Test
    fun parallelResumeAcrossInstancesByteExact() {

        val fixture = FixtureServer()
        val file = File.createTempFile("flux-resume", ".bin")

        try {

            val first = startEngine(fixture, 4, file, true)

            waitForBytes(first.engine, 2048L * 1024L)
            val coverage = pauseSnapshotAndKill(first)

            val covered = coverage.sumOf { it.length }
            assertTrue(
                "coverage=$covered must prove resume progress",
                covered >= 512L * 1024L
            )

            // Process-death simulation: fresh engine, same
            // stage file opened WITHOUT truncation.
            fixture.servedBytes.set(0L)

            val second = FluxEngine(newClient())
            val result = RandomAccessFile(file, "rw").use {
                destination ->

                second.download(
                    Request.Builder()
                        .url(fixture.server.url("/fixture.bin"))
                        .build(),
                    4,
                    ResumeState(
                        coverage = coverage,
                        etag = "\"fixture-v1\"",
                        totalBytes = data.size.toLong()
                    )
                ) { _, _ ->

                    destination.channel
                }
            }

            assertEquals(data.size.toLong(), result.bytes)
            assertTrue(file.readBytes().contentEquals(data))

            val servedOnResume = fixture.servedBytes.get()
            assertTrue(
                "resume must not re-download everything:" +
                    " served=$servedOnResume",
                servedOnResume < data.size.toLong()
            )

        } finally {
            fixture.server.shutdown()
            file.delete()
        }
    }

    @Test
    fun resumeEtagChangeRaisesMismatch() {

        val fixture = FixtureServer()
        val file = File.createTempFile("flux-resume-x", ".bin")

        try {

            val first = startEngine(fixture, 4, file, true)
            waitForBytes(first.engine, 512L * 1024L)
            val coverage = pauseSnapshotAndKill(first)

            // Resource changed on the server while "dead".
            fixture.etag.set("\"fixture-v2\"")

            val second = FluxEngine(newClient())

            try {

                RandomAccessFile(file, "rw").use { destination ->

                    second.download(
                        Request.Builder()
                            .url(
                                fixture.server.url("/fixture.bin")
                            )
                            .build(),
                        4,
                        ResumeState(
                            coverage = coverage,
                            etag = "\"fixture-v1\"",
                            totalBytes = data.size.toLong()
                        )
                    ) { _, _ ->
                        destination.channel
                    }
                }

                fail("expected ResumeMismatchException")

            } catch (e: ResumeMismatchException) {

                assertNotNull(e.message)
            }

        } finally {
            fixture.server.shutdown()
            file.delete()
        }
    }

    @Test
    fun singleStreamResumeAcrossInstancesByteExact() {

        val fixture = FixtureServer()
        fixture.ignoreRange.set(true)
        val file = File.createTempFile("flux-resume-s", ".bin")

        try {

            val first = startEngine(fixture, 1, file, true)

            waitForBytes(first.engine, 512L * 1024L)
            val coverage = pauseSnapshotAndKill(first)

            assertEquals(1, coverage.size)
            assertEquals(0L, coverage[0].start)
            assertTrue(
                coverage[0].endExclusive >= 256L * 1024L
            )

            // Server now honors ranges (stable resource).
            fixture.ignoreRange.set(false)

            val second = FluxEngine(newClient())
            val result = RandomAccessFile(file, "rw").use {
                destination ->

                second.download(
                    Request.Builder()
                        .url(fixture.server.url("/fixture.bin"))
                        .build(),
                    1,
                    ResumeState(
                        coverage = coverage,
                        etag = "\"fixture-v1\"",
                        totalBytes = data.size.toLong()
                    )
                ) { _, _ ->

                    destination.channel
                }
            }

            assertEquals(data.size.toLong(), result.bytes)
            assertTrue(file.readBytes().contentEquals(data))

        } finally {
            fixture.server.shutdown()
            file.delete()
        }
    }
}
