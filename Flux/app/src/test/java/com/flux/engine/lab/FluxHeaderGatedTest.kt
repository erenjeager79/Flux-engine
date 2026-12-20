package com.flux.engine.lab

import com.flux.engine.FluxEngine
import com.flux.engine.FluxResult

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.Dispatcher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F3.2 header-gated parallel activation scenarios (P03 SS04,
 * gates N-01/N-02/N-07). Flag ON must overlap prefix transfer
 * with worker ranges without ever mixing ownership; flag OFF
 * keeps the sequential startup invariant. Faults that prevent
 * header validation must never activate workers.
 */
class FluxHeaderGatedTest {

    private fun pattern(size: Int): ByteArray =
        ByteArray(size) { index ->
            ((index * 31 + index / 997) % 251).toByte()
        }

    private fun client(): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

    private fun download(
        fixture: FluxFaultFixture,
        workers: Int,
        gated: Boolean,
        configure: (FluxEngine) -> Unit = {},
        openOverride: ((Response, Long) -> FileChannel)? = null
    ): Triple<File, FluxEngine, FluxResult> {

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val file = File.createTempFile(
            "flux-gated-test",
            ".bin"
        )

        val engine = FluxEngine(
            client(),
            headerGatedActivation = gated
        )

        configure(engine)

        try {

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { dest ->

                engine.download(request, workers) { response, size ->

                    if (openOverride != null) {
                        openOverride(response, size)
                    } else {
                        dest.setLength(0)
                        dest.channel
                    }
                }
            }

            return Triple(file, engine, result)

        } finally {

            server.shutdown()
        }
    }

    private fun assertExact(file: File, data: ByteArray) {
        assertEquals(data.size.toLong(), file.length())
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun overlapProvenByStartupTrace() {

        val data = pattern(8 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            probeThrottleBytesPerSecond = 262_144L
        )

        val (file, _, result) =
            download(fixture, workers = 4, gated = true)

        try {

            assertExact(file, data)
            assertTrue(
                "probe milestone missing",
                result.startupProbeMs >= 0L
            )
            assertTrue(
                "workers must commit before prefix completes " +
                    "(first=${result.startupFirstWorkerMs} " +
                    "probe=${result.startupProbeMs})",
                result.startupFirstWorkerMs >= 0L &&
                    result.startupFirstWorkerMs <
                    result.startupProbeMs
            )

        } finally {
            file.delete()
        }
    }

    @Test
    fun flagOffKeepsSequentialInvariant() {

        val data = pattern(8 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            probeThrottleBytesPerSecond = 262_144L
        )

        val (file, _, result) =
            download(fixture, workers = 4, gated = false)

        try {

            assertExact(file, data)
            assertTrue(
                "sequential order violated: first=" +
                    "${result.startupFirstWorkerMs} " +
                    "probe=${result.startupProbeMs}",
                result.startupFirstWorkerMs >=
                    result.startupProbeMs
            )

        } finally {
            file.delete()
        }
    }

    @Test
    fun malformedContentRangeNeverActivates() {

        val data = pattern(2 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            malformedContentRange = true
        )

        val (file, _, _) =
            download(fixture, workers = 2, gated = true)

        try {

            assertExact(file, data)
            assertEquals(0, fixture.segmentRequests.get())

        } finally {
            file.delete()
        }
    }

    @Test
    fun weakETagNeverActivates() {

        val data = pattern(2 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            weakETag = true
        )

        val (file, _, _) =
            download(fixture, workers = 2, gated = true)

        try {

            assertExact(file, data)
            assertEquals(0, fixture.segmentRequests.get())

        } finally {
            file.delete()
        }
    }

    @Test
    fun prefixFailureAbortsWithoutCompleteArtifact() {

        val data = pattern(2 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            truncateBodies = true
        )

        val file = File.createTempFile(
            "flux-gated-prefix-fail",
            ".bin"
        )

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val engine = FluxEngine(
            client(),
            headerGatedActivation = true
        )

        try {

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            assertThrows(IOException::class.java) {

                RandomAccessFile(file, "rw").use { dest ->

                    engine.download(request, 2) { _, _ ->

                        dest.setLength(0)
                        dest.channel
                    }
                }
            }

            val exact = file.length() == data.size.toLong() &&
                file.readBytes().contentEquals(data)

            assertTrue(
                "failed prefix must never yield a complete artifact",
                !exact
            )

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun cancelDuringGatedPrefixStopsTransfer() {

        val data = pattern(8 * 1024 * 1024)
        val fixture = FluxFaultFixture(
            data,
            probeThrottleBytesPerSecond = 131_072L
        )

        val engineRef = AtomicReference<FluxEngine>()

        val canceller = Thread {

            val deadline = System.nanoTime() +
                TimeUnit.SECONDS.toNanos(10)

            while (
                fixture.segmentRequests.get() < 1 &&
                System.nanoTime() < deadline
            ) {
                Thread.sleep(5)
            }

            engineRef.get()?.cancel()
        }

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val file = File.createTempFile(
            "flux-gated-cancel",
            ".bin"
        )

        val engine = FluxEngine(
            client(),
            headerGatedActivation = true
        )

        engineRef.set(engine)
        canceller.start()

        try {

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            assertThrows(CancellationException::class.java) {

                RandomAccessFile(file, "rw").use { dest ->

                    engine.download(request, 4) { _, _ ->

                        dest.setLength(0)
                        dest.channel
                    }
                }
            }

        } finally {

            canceller.join(5_000)
            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun storageOpenFailureNeverActivatesWorkers() {

        val data = pattern(2 * 1024 * 1024)
        val fixture = FluxFaultFixture(data)

        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val engine = FluxEngine(
            client(),
            headerGatedActivation = true
        )

        try {

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            assertThrows(IOException::class.java) {

                engine.download(request, 2) { _, _ ->
                    throw IOException("no space")
                }
            }

            assertEquals(0, fixture.segmentRequests.get())

        } finally {

            server.shutdown()
        }
    }

    @Test
    fun tinyRemainderCompletesExactWithoutActivation() {

        val data = pattern(262_144 + 1_000)
        val fixture = FluxFaultFixture(data)

        val (file, _, _) =
            download(fixture, workers = 8, gated = true)

        try {

            assertExact(file, data)
            assertEquals(0, fixture.segmentRequests.get())

        } finally {
            file.delete()
        }
    }

    @Test
    fun etagChangeFallsBackExactWhileGated() {

        for (seed in 1..3) {

            val data = pattern(4 * 1024 * 1024 + seed * 321)
            val fixture = FluxFaultFixture(
                data,
                changeETagAfterSegments = 0
            )

            val (file, _, result) =
                download(fixture, workers = 2, gated = true)

            try {

                assertExact(file, data)
                assertEquals(1, result.workers)

            } finally {
                file.delete()
            }
        }
    }
}
