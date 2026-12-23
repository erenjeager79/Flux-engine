package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * F1.9 zero-byte and tiny-remainder handling (P03/P05, gate N-20).
 *
 * A legitimate empty resource must complete; tiny files must
 * complete byte-exact; the tail beyond a probe prefix must never
 * be dropped by minimum-segment policy (fallback re-downloads
 * the whole resource single-stream instead of losing bytes).
 */
class FluxEngineMinimalTest {

    private fun pattern(size: Int): ByteArray =
        ByteArray(size) { index ->
            ((index * 31 + index / 997) % 251).toByte()
        }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun exercise(
        data: ByteArray,
        ignoreRange: Boolean = false
    ): Pair<FluxResult, ByteArray> {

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
                    .setHeader("ETag", "\"minimal-v1\"")
                    .setBody(
                        Buffer().write(
                            data,
                            start,
                            end - start + 1
                        )
                    )
            }
        }

        server.start()

        val file = File.createTempFile(
            "flux-minimal-test",
            ".bin"
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {

            val engine = FluxEngine(client)

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { destination ->

                engine.download(request, 4) { _, _ ->

                    destination.setLength(0)

                    destination.channel
                }
            }

            val actual = file.readBytes()

            assertEquals(data.size.toLong(), result.bytes)
            assertEquals(data.size.toLong(), file.length())
            assertEquals(result.bytes, engine.downloaded.get())
            assertEquals(0, engine.activeWorkers.get())
            assertArrayEquals(sha256(data), sha256(actual))
            assertArrayEquals(data, actual)

            return result to actual

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun zeroByteViaRangeRejectionCompletes() {

        // Probe range on an empty resource draws 416; the engine
        // must fall back and complete the legitimate empty file.
        val (result, actual) = exercise(pattern(0))

        assertEquals(0L, result.bytes)
        assertEquals(0, actual.size)
    }

    @Test
    fun zeroByteViaPlain200Completes() {

        val (result, actual) = exercise(
            pattern(0),
            ignoreRange = true
        )

        assertEquals(0L, result.bytes)
        assertEquals(0, actual.size)
    }

    @Test
    fun singleByteCompletesExact() {

        val data = pattern(1)
        val (result, _) = exercise(data)

        assertEquals(1L, result.bytes)
    }

    @Test
    fun tinyFileCompletesExact() {

        val data = pattern(100)
        val (result, _) = exercise(data)

        assertEquals(100L, result.bytes)
    }

    @Test
    fun oversizedContentRangeFallsBackAndCompletes() {

        // F1.11: Content-Range values beyond Long range must be
        // rejected as unparseable (null), never overflow-throw;
        // the probe falls back to a plain single-stream GET.
        val data = pattern(100_000)

        val server = MockWebServer()

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                if (request.getHeader("Range") == null) {

                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader(
                            "Content-Type",
                            "application/octet-stream"
                        )
                        .setBody(Buffer().write(data))
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader(
                        "Content-Type",
                        "application/octet-stream"
                    )
                    .setHeader(
                        "Content-Range",
                        "bytes 0-262143/99999999999999999999999"
                    )
                    .setHeader("ETag", "\"overflow-v1\"")
                    .setBody(Buffer().write(data))
            }
        }

        server.start()

        val file = File.createTempFile(
            "flux-overflow-test",
            ".bin"
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {

            val engine = FluxEngine(client)

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { destination ->

                engine.download(request, 4) { _, _ ->

                    destination.setLength(0)

                    destination.channel
                }
            }

            assertEquals(data.size.toLong(), result.bytes)
            assertArrayEquals(data, file.readBytes())

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    private fun rangeDispatcher(
        data: ByteArray,
        etag: String,
        redirectFrom: String? = null
    ): Dispatcher = object : Dispatcher() {

        override fun dispatch(
            request: RecordedRequest
        ): MockResponse {

            if (
                redirectFrom != null &&
                request.path == redirectFrom &&
                request.getHeader("Range") != null
            ) {

                return MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/real.bin")
            }

            val header = request.getHeader("Range")

            if (header == null) {

                return MockResponse()
                    .setResponseCode(200)
                    .setHeader(
                        "Content-Type",
                        "application/octet-stream"
                    )
                    .setBody(Buffer().write(data))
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
                .setHeader("ETag", etag)
                .setBody(
                    Buffer().write(
                        data,
                        start,
                        end - start + 1
                    )
                )
        }
    }

    private fun exerciseWith(
        data: ByteArray,
        dispatcher: Dispatcher,
        path: String = "/fixture.bin"
    ) {

        val server = MockWebServer()
        server.dispatcher = dispatcher
        server.start()

        val file = File.createTempFile(
            "flux-identity-test",
            ".bin"
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {

            val engine = FluxEngine(client)

            val request = Request.Builder()
                .url(server.url(path))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { destination ->

                engine.download(request, 2) { _, _ ->

                    destination.setLength(0)

                    destination.channel
                }
            }

            assertEquals(data.size.toLong(), result.bytes)
            assertArrayEquals(data, file.readBytes())

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun weakETagFallsBackToSingleAndCompletesExact() {

        // F1.10: only strong validators may authorize parallel
        // continuation. A weak ETag (W/"...") must never combine
        // ranges under an assumed identity: single-stream only.
        val data = pattern(200_000)

        exerciseWith(
            data,
            rangeDispatcher(data, "W/\"weak-v1\"")
        )
    }

    @Test
    fun redirectProbeIdentityCompletesExact() {

        // F1.10: probe follows the redirect; workers must use
        // the resolved final URL + its strong ETag, completing
        // byte-exact across the redirect boundary.
        val data = pattern(3 * 1024 * 1024 + 123)

        exerciseWith(
            data,
            rangeDispatcher(
                data,
                "\"redir-v1\"",
                redirectFrom = "/redir.bin"
            ),
            path = "/redir.bin"
        )
    }

    @Test
    fun justAboveProbeSizeCompletesExact() {

        // 300_000 > PROBE (262_144) but below one minimum segment
        // of remainder: parallel unavailable, so the fallback must
        // deliver the whole resource — tail bytes never dropped.
        val data = pattern(300_000)
        val (result, _) = exercise(data)

        assertEquals(300_000L, result.bytes)
    }
}
