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
import org.junit.Assert.assertTrue
import org.junit.Test

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * F1.7 retry/error classification tests (P07, gates N-07/N-19).
 *
 * Worker responses route through the central classifier:
 * 401/403 are typed non-retryable aborts (zero retry budget
 * consumed); 429 is retryable, honours Retry-After centrally,
 * and the transfer completes byte-exact after recovery.
 */
class FluxEngineRetryTest {

    private val data = ByteArray(
        3 * 1024 * 1024 + 77
    ) { index ->
        ((index * 31 + index / 997) % 251).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private enum class SegmentFailure {
        CODE_401,
        CODE_403,
        CODE_429_ONCE
    }

    private fun exercise(
        failure: SegmentFailure
    ): Pair<FluxResult?, FluxEngine> {

        val server = MockWebServer()
        val failOnce = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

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

                if (start > 0) {

                    when (failure) {

                        SegmentFailure.CODE_401 ->
                            return MockResponse()
                                .setResponseCode(401)

                        SegmentFailure.CODE_403 ->
                            return MockResponse()
                                .setResponseCode(403)

                        SegmentFailure.CODE_429_ONCE ->
                            if (
                                failOnce
                                    .getAndIncrement() == 0
                            ) {

                                return MockResponse()
                                    .setResponseCode(429)
                                    .setHeader(
                                        "Retry-After",
                                        "0"
                                    )
                            }
                    }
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
                    .setHeader("ETag", "\"retry-v1\"")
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
            "flux-retry-test",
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

            var failureError: IOException? = null

            val result = try {

                RandomAccessFile(file, "rw").use { dest ->

                    engine.download(request, 2) { _, _ ->

                        dest.setLength(0)

                        dest.channel
                    }
                }

            } catch (e: IOException) {

                failureError = e
                null
            }

            if (result != null) {

                val actual = file.readBytes()

                assertEquals(data.size.toLong(), result.bytes)
                assertArrayEquals(data, actual)
                assertArrayEquals(sha256(data), sha256(actual))
            } else {

                val message = failureError?.message ?: ""

                // Central classifier reasons (httpError), not
                // bare status wrappers.
                val expected = when (failure) {
                    SegmentFailure.CODE_401 ->
                        "Authentication required"
                    SegmentFailure.CODE_403 ->
                        "Server denied access"
                    SegmentFailure.CODE_429_ONCE ->
                        "rate limit"
                }

                assertTrue(
                    "message '$message' lacks '$expected'",
                    message.contains(expected)
                )
            }

            return result to engine

        } finally {

            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun worker403AbortsWithoutConsumingRetryBudget() {

        val (result, engine) = exercise(
            SegmentFailure.CODE_403
        )

        assertEquals(null, result)
        assertEquals(0, engine.retries.get())
    }

    @Test
    fun worker401AbortsWithoutConsumingRetryBudget() {

        val (result, engine) = exercise(
            SegmentFailure.CODE_401
        )

        assertEquals(null, result)
        assertEquals(0, engine.retries.get())
    }

    @Test
    fun worker429RetriesAndCompletesExact() {

        val (result, engine) = exercise(
            SegmentFailure.CODE_429_ONCE
        )

        assertTrue(result != null)
        assertTrue(engine.retries.get() >= 1)
    }

}
