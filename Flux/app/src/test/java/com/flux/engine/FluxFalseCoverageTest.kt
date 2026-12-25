package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A parallel download that fails has holes. The progress it reports
 * must describe them, or a later run skips data that never arrived
 * and publishes a damaged file of the correct size.
 */
class FluxFalseCoverageTest {

    @Test
    fun failedDownloadNeverClaimsAHole() {

        // Never zero, so an unwritten byte is always visible.
        val data = ByteArray(48 * 1024 * 1024) {
            (1 + (it * 31L + it / 511) % 250).toByte()
        }

        val file = Files.createTempFile("flux", ".partial").toFile()

        val server = MockWebServer()
        val client = OkHttpClient()

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val (start, last) = Regex("""bytes=(\d+)-(\d+)""")
                    .matchEntire(request.getHeader("Range")!!)!!
                    .destructured
                    .let { (a, b) -> a.toInt() to b.toInt() }

                // The first range stays slow while others finish.
                val slow = start in 1..1_000_000

                // Refuse later work, as an expired link would.
                if (start > 24 * 1024 * 1024) {
                    return MockResponse()
                        .setResponseCode(403)
                        .setBodyDelay(300, TimeUnit.MILLISECONDS)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
                    .setHeader(
                        "Content-Range",
                        "bytes $start-$last/${data.size}"
                    )
                    .setBody(
                        Buffer().write(data, start, last - start + 1)
                    )
                    .apply {
                        if (slow) {
                            throttleBody(
                                65536, 100, TimeUnit.MILLISECONDS
                            )
                        }
                    }
            }
        }

        server.start()

        try {

            RandomAccessFile(file, "rw").use { opened ->

                val engine = FluxEngine(client, 8)

                try {
                    engine.download(
                        Request.Builder()
                            .url(server.url("/f.bin"))
                            .build(),
                        8
                    ) { _, _ -> opened.channel }

                    error("The server refused half of the file")

                } catch (_: IOException) {
                    // Expected.
                }

                val claimed = engine.snapshotCoverage()

                assertTrue(claimed.sumOf { it.length } > 0L)

                val stored = file.readBytes()

                val wrong = claimed.sumOf { part ->
                    (part.start until part.endExclusive).count {
                        val at = it.toInt()
                        at >= stored.size || stored[at] != data[at]
                    }.toLong()
                }

                assertEquals(
                    "bytes claimed as stored but wrong",
                    0L,
                    wrong
                )
            }

        } finally {
            client.connectionPool.evictAll()
            server.shutdown()
            file.delete()
        }
    }
}
