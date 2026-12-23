package com.flux.engine.lab

import com.flux.engine.FluxEngine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockWebServer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * F2.2 fault-fixture scenarios (L2). Each test drives the real
 * engine against one scripted fault and asserts the contract:
 * fall back byte-exact, or abort — never a corrupt completion.
 */
class FluxFaultFixtureTest {

    private fun pattern(size: Int): ByteArray =
        ByteArray(size) { index ->
            ((index * 31 + index / 997) % 251).toByte()
        }

    private fun download(
        fixture: FluxFaultFixture,
        workers: Int,
        path: String = "/fixture.bin"
    ): Triple<File, FluxEngine, com.flux.engine.FluxResult> {

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val file = File.createTempFile(
            "flux-fault-test",
            ".bin"
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        val engine = FluxEngine(client)

        try {

            val request = Request.Builder()
                .url(server.url(path))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { dest ->

                engine.download(request, workers) { _, _ ->

                    dest.setLength(0)

                    dest.channel
                }
            }

            return Triple(file, engine, result)

        } finally {

            server.shutdown()
        }
    }

    private fun assertExact(
        file: File,
        data: ByteArray
    ) {

        assertEquals(data.size.toLong(), file.length())
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun malformedContentRangeFallsBackAndCompletesExact() {

        val data = pattern(400_000)
        val fixture = FluxFaultFixture(
            data,
            malformedContentRange = true
        )

        val (file, _, _) = download(fixture, workers = 2)

        try {
            assertExact(file, data)
        } finally {
            file.delete()
        }
    }

    @Test
    fun truncatedBodyNeverCompletes() {

        val data = pattern(100_000)
        val fixture = FluxFaultFixture(
            data,
            truncateBodies = true
        )

        val file = File.createTempFile(
            "flux-truncated-test",
            ".bin"
        )

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {

            val engine = FluxEngine(client)

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            try {

                RandomAccessFile(file, "rw").use { dest ->

                    engine.download(request, 1) { _, _ ->

                        dest.setLength(0)

                        dest.channel
                    }
                }

                fail("truncated body must abort, not complete")

            } catch (expected: IOException) {

                assertTrue(
                    file.length() < data.size.toLong()
                )
            }

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun midTransferETagChangeFallsBackSingleStreamExact() {

        // Engine contract (pinned by FluxEngineTest
        // .changedETagCannotMixVersions): a worker that sees a
        // changed validator raises RangeRejected; the parallel
        // transfer aborts and restarts as a single stream of
        // the new version — artifacts are never mixed-version.
        val data = pattern(4 * 1024 * 1024 + 321)
        val fixture = FluxFaultFixture(
            data,
            changeETagAfterSegments = 0
        )

        val (file, _, result) =
            download(fixture, workers = 2)

        try {

            assertTrue(fixture.segmentRequests.get() >= 1)
            assertEquals(1, result.workers)
            assertExact(file, data)

        } finally {

            file.delete()
        }
    }

    @Test
    fun startupTraceOrderedOnParallelDownload() {

        // 16 MiB leaves >=8 segments above the 1 MiB minimum;
        // throttling keeps all 8 workers concurrently active
        // so the 8-workers milestone is reached deterministically.
        val data = pattern(16 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            throttleBytesPerSecond = 8_000_000L
        )

        val (file, _, result) =
            download(fixture, workers = 8)

        try {

            assertExact(file, data)

            assertTrue(
                "probe milestone missing",
                result.startupProbeMs >= 0L
            )
            assertTrue(
                "first-productive milestone missing",
                result.startupFirstWorkerMs >=
                    result.startupProbeMs
            )
            // The 8th worker may enter execute() before the
            // 1st commits bytes; only probe <= eighth is a
            // guaranteed ordering.
            assertTrue(
                "8-workers milestone missing or unordered",
                result.startupEightWorkersMs >=
                    result.startupProbeMs
            )

        } finally {

            file.delete()
        }
    }

    @Test
    fun startupTraceUnavailableOnSingleStream() {

        val data = pattern(300_000)
        val fixture = FluxFaultFixture(data)

        val (file, _, result) =
            download(fixture, workers = 1)

        try {

            assertExact(file, data)
            assertEquals(-1L, result.startupProbeMs)
            assertEquals(-1L, result.startupFirstWorkerMs)
            assertEquals(-1L, result.startupEightWorkersMs)

        } finally {

            file.delete()
        }
    }

    @Test
    fun throttledTransferCompletesExact() {

        val data = pattern(300_000)
        val fixture = FluxFaultFixture(
            data,
            throttleBytesPerSecond = 1_000_000L
        )

        val started = System.nanoTime()

        val (file, _, _) = download(fixture, workers = 1)

        val elapsedMs =
            (System.nanoTime() - started) / 1_000_000L

        try {

            assertExact(file, data)

            // 300_000 bytes at 1 MB/s throttling cannot finish
            // instantly; generous lower bound avoids flakes.
            assertTrue(
                "throttle not applied (elapsed=${elapsedMs}ms)",
                elapsedMs >= 100L
            )

        } finally {

            file.delete()
        }
    }
}
