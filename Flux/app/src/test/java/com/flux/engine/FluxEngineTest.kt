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
import org.junit.Assert.fail
import org.junit.Test

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FluxEngineTest {

    private val data = ByteArray(
        6 * 1024 * 1024 + 123
    ) { index ->
        ((index * 31 + index / 997) % 251).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
    }

    @Test
    fun segmentBoundariesAreExact() {

        val sizes = listOf(
            1L,
            2L,
            17L,
            1024L,
            1000003L,
            4294967296L,
            8589934593L,
            100000000000L
        )

        for (size in sizes) {

            for (workers in listOf(1, 2, 4, 8, 16)) {

                val start = 263L
                val end = start + size

                val parts = FluxSplitter.split(
                    start,
                    end,
                    workers
                )

                assertEquals(start, parts.first().start)

                assertEquals(
                    end,
                    parts.last().endExclusive
                )

                assertEquals(
                    size,
                    parts.sumOf { it.length }
                )

                parts.forEach {
                    assertTrue(it.length > 0)
                }

                parts.zipWithNext().forEach { pair ->

                    assertEquals(
                        pair.first.endExclusive,
                        pair.second.start
                    )
                }
            }
        }
    }

    private fun exercise(
        requested: Int,
        ignoreRange: Boolean = false,
        includeETag: Boolean = true,
        wrongWorkerRange: Boolean = false,
        changedWorkerETag: Boolean = false
    ): FluxResult {

        val server = MockWebServer()

        val segmentRequests = AtomicInteger(0)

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

                val start =
                    match.groupValues[1].toInt()

                val end = minOf(
                    match.groupValues[2].toInt(),
                    data.lastIndex
                )

                if (start !in data.indices || start > end) {
                    return MockResponse()
                        .setResponseCode(416)
                }

                if (start > 0) {

                    segmentRequests.incrementAndGet()

                    if (
                        request.getHeader("If-Range") !=
                        "\"fixture-v1\""
                    ) {
                        return MockResponse()
                            .setResponseCode(412)
                    }
                }

                val reportedStart = if (
                    wrongWorkerRange && start > 0
                ) {
                    start + 1
                } else {
                    start
                }

                val response = MockResponse()
                    .setResponseCode(206)
                    .setHeader(
                        "Content-Type",
                        "application/octet-stream"
                    )
                    .setHeader(
                        "Content-Range",
                        "bytes $reportedStart-$end/${data.size}"
                    )
                    .setBody(
                        Buffer().write(
                            data,
                            start,
                            end - start + 1
                        )
                    )

                if (includeETag) {

                    val tag = if (
                        changedWorkerETag && start > 0
                    ) {
                        "\"fixture-v2\""
                    } else {
                        "\"fixture-v1\""
                    }

                    response.setHeader(
                        "ETag",
                        tag
                    )
                }

                return response
            }
        }

        server.start()

        val file = File.createTempFile(
            "flux-engine-test",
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

                engine.download(
                    request,
                    requested
                ) { _, _ ->

                    destination.setLength(0)

                    destination.channel
                }
            }

            val actual = file.readBytes()

            assertEquals(
                data.size.toLong(),
                result.bytes
            )

            assertEquals(
                data.size.toLong(),
                file.length()
            )

            assertEquals(
                result.bytes,
                engine.downloaded.get()
            )

            assertEquals(
                0,
                engine.activeWorkers.get()
            )

            assertArrayEquals(
                sha256(data),
                sha256(actual)
            )

            assertArrayEquals(
                data,
                actual
            )

            if (result.workers > 1) {

                assertTrue(
                    segmentRequests.get() >= result.workers
                )
            }

            return result

        } finally {

            file.delete()

            client.connectionPool.evictAll()

            server.shutdown()
        }
    }

    @Test
    fun singleStreamMatchesOriginal() {

        val result = exercise(
            requested = 1
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun twoWorkersMatchOriginal() {

        val result = exercise(
            requested = 2
        )

        assertEquals(2, result.workers)
    }

    @Test
    fun fourWorkersMatchOriginal() {

        val result = exercise(
            requested = 4
        )

        assertEquals(4, result.workers)
    }

    @Test
    fun autoModeMatchesOriginal() {

        val result = exercise(
            requested = 0
        )

        assertEquals(4, result.workers)
    }

    @Test
    fun workerCountRespectsFileSize() {

        val result = exercise(
            requested = 16
        )

        assertEquals(5, result.workers)
    }

    @Test
    fun serverIgnoringRangeFallsBack() {

        val result = exercise(
            requested = 8,
            ignoreRange = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun missingETagFallsBack() {

        val result = exercise(
            requested = 4,
            includeETag = false
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun incorrectRangeCannotCorruptFile() {

        val result = exercise(
            requested = 4,
            wrongWorkerRange = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun changedETagCannotMixVersions() {

        val result = exercise(
            requested = 4,
            changedWorkerETag = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun cancellationPreventsTransfer() {

        val engine = FluxEngine(
            OkHttpClient()
        )

        engine.cancel()

        val request = Request.Builder()
            .url("https://example.com/fixture.bin")
            .build()

        try {

            engine.download(request, 4) { _, _ ->
                error("Destination must not open")
            }

            fail("Cancelled transfer unexpectedly started")

        } catch (_: CancellationException) {

            assertEquals(
                0L,
                engine.downloaded.get()
            )

            assertEquals(
                0,
                engine.activeWorkers.get()
            )
        }
    }
}
