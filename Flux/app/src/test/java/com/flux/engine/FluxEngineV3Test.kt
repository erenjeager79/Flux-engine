package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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

class FluxEngineV3Test {

    private val largeData = ByteArray(
        18 * 1024 * 1024 + 517
    ) { index ->
        ((index * 29 + index / 509) % 251).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
    }

    @Test
    fun chunkRetryRecoversPartialProgressWithoutCorruption() {

        val server = MockWebServer()
        val droppedOnce = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val header = request.getHeader("Range")
                    ?: return MockResponse().setResponseCode(400)

                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(header)
                    ?: return MockResponse().setResponseCode(400)

                val start = match.groupValues[1].toInt()
                val end = minOf(match.groupValues[2].toInt(), largeData.lastIndex)

                if (start > 262144 && droppedOnce.compareAndSet(0, 1)) {
                    val half = maxOf(1024, (end - start + 1) / 2)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", "application/octet-stream")
                        .setHeader("ETag", "\"v3-fixture\"")
                        .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                        .setBody(Buffer().write(largeData, start, half))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setHeader("ETag", "\"v3-fixture\"")
                    .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                    .setBody(Buffer().write(largeData, start, end - start + 1))
            }
        }

        server.start()

        val file = File.createTempFile("flux-v3-retry", ".bin")
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            val engine = FluxEngine(client)
            val request = Request.Builder()
                .url(server.url("/large.bin"))
                .build()

            val result = RandomAccessFile(file, "rw").use { dest ->
                engine.download(request, 0) { _, _ ->
                    dest.setLength(0)
                    dest.channel
                }
            }

            val actual = file.readBytes()

            assertEquals(largeData.size.toLong(), result.bytes)
            assertEquals(largeData.size.toLong(), engine.downloaded.get())
            assertTrue(engine.retries.get() >= 1)
            assertArrayEquals(sha256(largeData), sha256(actual))
        } finally {
            file.delete()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test(expected = IOException::class)
    fun repeatedChunkFailuresAbortCleanly() {

        val server = MockWebServer()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val header = request.getHeader("Range") ?: ""
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(header)
                    ?: return MockResponse().setResponseCode(400)

                val start = match.groupValues[1].toInt()
                val end = minOf(match.groupValues[2].toInt(), largeData.lastIndex)

                if (start > 0) {
                    return MockResponse().setResponseCode(503)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setHeader("ETag", "\"v3-fail\"")
                    .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                    .setBody(Buffer().write(largeData, start, end - start + 1))
            }
        }

        server.start()

        val file = File.createTempFile("flux-v3-fail", ".bin")
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            val engine = FluxEngine(client)
            val request = Request.Builder()
                .url(server.url("/fail.bin"))
                .build()

            RandomAccessFile(file, "rw").use { dest ->
                engine.download(request, 4) { _, _ ->
                    dest.setLength(0)
                    dest.channel
                }
            }
        } finally {
            file.delete()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
