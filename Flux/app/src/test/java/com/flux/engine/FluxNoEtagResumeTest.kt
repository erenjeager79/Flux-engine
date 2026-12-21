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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 10 (owner: large-file servers often send no
 * strong ETag; background kill then silently restarted
 * from zero because durable resume demanded a strong
 * validator). Validator-free resume must continue a
 * sequential prefix single-stream when total size and
 * Last-Modified still match and the server honors the
 * range — and must refuse (mismatch) when the size
 * changed. JVM stand-in for process death, mirroring
 * FluxResumeTest's fixture discipline.
 */
class FluxNoEtagResumeTest {

    private val lastModified =
        "Wed, 21 Oct 2026 07:28:00 GMT"

    private fun sampleData(size: Int): ByteArray =
        ByteArray(size) { i ->
            ((i * 17 + 3) % 241).toByte()
        }

    private inner class NoEtagServer(
        initial: ByteArray
    ) {

        val dataRef = AtomicReference(initial)
        val servedBytes = AtomicLong(0L)
        val server: MockWebServer = MockWebServer()

        init {

            server.dispatcher = object : Dispatcher() {

                override fun dispatch(
                    request: RecordedRequest
                ): MockResponse {

                    val data = dataRef.get()
                    val header =
                        request.getHeader("Range")

                    fun full(): MockResponse {

                        servedBytes.addAndGet(
                            data.size.toLong()
                        )
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader(
                                "Content-Type",
                                "application/octet-stream"
                            )
                            .setHeader(
                                "Last-Modified",
                                lastModified
                            )
                            .setBody(Buffer().write(data))
                            .throttleBody(
                                128L * 1024L,
                                50L,
                                TimeUnit.MILLISECONDS
                            )
                    }

                    // Deliberately NO ETag header anywhere.
                    if (header == null) return full()

                    val match = Regex(
                        """bytes=(\d+)-(\d*)"""
                    ).matchEntire(header)
                        ?: return MockResponse()
                            .setResponseCode(400)

                    val start =
                        match.groupValues[1].toInt()
                    val requestedEnd =
                        match.groupValues[2].toIntOrNull()
                    val end = if (requestedEnd == null) {

                        data.lastIndex

                    } else {

                        minOf(
                            requestedEnd, data.lastIndex
                        )
                    }

                    if (start !in data.indices ||
                        start > end
                    ) {
                        return MockResponse()
                            .setResponseCode(416)
                    }

                    val ifRange =
                        request.getHeader("If-Range")

                    if (start > 0 && ifRange != null &&
                        ifRange != lastModified
                    ) {
                        return MockResponse()
                            .setResponseCode(412)
                    }

                    val length = end - start + 1
                    servedBytes.addAndGet(
                        length.toLong()
                    )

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
                        .setHeader(
                            "Last-Modified",
                            lastModified
                        )
                        .setBody(
                            Buffer().write(
                                data, start, length
                            )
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

        val deadline =
            System.currentTimeMillis() + 20_000L

        while (engine.downloaded.get() < minimum) {

            if (System.currentTimeMillis() > deadline) {

                fail(
                    "Timed out waiting for $minimum;" +
                    " stuck at ${engine.downloaded.get()}"
                )
            }

            Thread.sleep(25L)
        }
    }

    private data class KilledRun(
        val coverage: List<FluxCoverageInterval>
    )

    private fun startPauseAndKill(

        fixture: NoEtagServer,
        file: File

    ): KilledRun {

        val engine = FluxEngine(newClient())
        val destination = RandomAccessFile(file, "rw")
        val error =
            AtomicReference<Throwable?>(null)

        val thread = Thread {
            try {

                engine.download(

                    Request.Builder()
                        .url(
                            fixture.server.url(
                                "/fixture.bin"
                            )
                        )
                        .build(),

                    1

                ) { _, _ ->

                    destination.setLength(0L)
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
        waitForBytes(engine, 2048L * 1024L)

        engine.pause()
        Thread.sleep(800L)

        val coverage = engine.snapshotCoverage()

        engine.cancel()
        thread.join(10_000L)

        assertFalse(thread.isAlive)

        return KilledRun(coverage)
    }

    @Test
    fun noEtagPrefixResumeCompletesByteExact() {

        val data = sampleData(6 * 1024 * 1024)
        val fixture = NoEtagServer(data)
        val file = File.createTempFile("flux-noetag", ".bin")

        try {

            val killed = startPauseAndKill(fixture, file)
            val covered = killed.coverage
                .sumOf { it.length }

            assertTrue(
                "coverage=$covered must prove progress",
                covered >= 512L * 1024L
            )

            fixture.servedBytes.set(0L)

            val second = FluxEngine(newClient())
            val result = RandomAccessFile(file, "rw").use {
                destination ->

                second.download(

                    Request.Builder()
                        .url(fixture.server.url("/fixture.bin"))
                        .build(),

                    1,

                    ResumeState(
                        coverage = killed.coverage,
                        etag = null,
                        totalBytes = data.size.toLong(),
                        lastModified = lastModified
                    )

                ) { _, _ -> destination.channel }
            }

            assertEquals(data.size.toLong(), result.bytes)
            assertTrue(
                file.readBytes().contentEquals(data)
            )

            val servedOnResume = fixture.servedBytes.get()
            assertTrue(
                "resume must not re-download all:" +
                    " served=$servedOnResume",
                servedOnResume < data.size.toLong()
            )

        } finally {
            fixture.server.shutdown()
            file.delete()
        }
    }

    @Test
    fun noEtagResumeSizeChangeRaisesMismatch() {

        val data = sampleData(6 * 1024 * 1024)
        val fixture = NoEtagServer(data)
        val file = File.createTempFile("flux-noetag2", ".bin")

        try {

            val killed = startPauseAndKill(fixture, file)

            // Server file replaced by a different size:
            // size-only identity must refuse the stitch.
            fixture.dataRef.set(
                sampleData(3 * 1024 * 1024)
            )

            val second = FluxEngine(newClient())

            try {

                RandomAccessFile(file, "rw").use {
                    destination ->

                    second.download(

                        Request.Builder()
                            .url(
                                fixture.server.url(
                                    "/fixture.bin"
                                )
                            )
                            .build(),

                        1,

                        ResumeState(
                            coverage = killed.coverage,
                            etag = null,
                            totalBytes = data.size.toLong(),
                            lastModified = lastModified
                        )

                    ) { _, _ -> destination.channel }
                }

                fail("expected ResumeMismatchException")

            } catch (expected: ResumeMismatchException) {
                // Correct refusal: caller discards and
                // restarts fresh — never corrupt stitch.
            }

        } finally {
            fixture.server.shutdown()
            file.delete()
        }
    }
}
