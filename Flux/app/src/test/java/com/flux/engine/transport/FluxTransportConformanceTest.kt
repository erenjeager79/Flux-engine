package com.flux.engine.transport

import com.flux.engine.FluxHttpRequest
import com.flux.engine.FluxHttpTransport
import java.io.IOException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F6.1 shared transport conformance suite (P07 SS05):
 * any future transport (Cronet/HTTP-3, F6.2) must pass
 * these same tests unchanged — streaming to EOF with -1
 * only at end, honest Range translation, header access,
 * request validation/redaction, and safe cancel/close.
 */
abstract class FluxTransportConformanceTest {

    protected abstract fun createTransport():
        FluxHttpTransport

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String): String =
        server.url(path).toString()

    private fun readAll(
        read: (ByteArray, Int, Int) -> Int
    ): ByteArray {

        val out = mutableListOf<Byte>()
        val buffer = ByteArray(64)
        while (true) {
            val n = read(buffer, 0, buffer.size)
            if (n == -1) break
            for (i in 0 until n) {
                out.add(buffer[i])
            }
        }
        return out.toByteArray()
    }

    @Test
    fun getStreamsExactBodyUntilEof() {

        val body = "hello flux transport".toByteArray()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(body.decodeToString())
        )

        val call = createTransport().createCall(
            FluxHttpRequest(
                url = url("/file.bin"),
                headers = emptyList(),
                rangeStart = null,
                rangeEndExclusive = null
            )
        )

        call.use {

            val response = it.execute()
            response.use { resp ->

                assertEquals(200, resp.statusCode)
                assertEquals(
                    "http/1.1",
                    resp.negotiatedProtocol
                )

                val received = readAll(resp::read)
                assertTrue(
                    body.contentEquals(received)
                )
            }
        }
    }

    @Test
    fun rangeRequestSendsInclusiveRange() {

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setBody("cde")
                .setHeader(
                    "Content-Range", "bytes 2-4/10"
                )
        )

        val call = createTransport().createCall(
            FluxHttpRequest(
                url = url("/file.bin"),
                headers = listOf("X-Test" to "1"),
                rangeStart = 2L,
                rangeEndExclusive = 5L
            )
        )

        call.use {

            val response = it.execute()
            response.use { resp ->

                assertEquals(206, resp.statusCode)
                assertEquals(
                    listOf("bytes 2-4/10"),
                    resp.headers("Content-Range")
                )

                val received = readAll(resp::read)
                assertEquals(
                    "cde",
                    received.decodeToString()
                )
            }
        }

        val recorded = server.takeRequest()
        assertEquals(
            "bytes=2-4",
            recorded.getHeader("Range")
        )
        assertEquals(
            "1",
            recorded.getHeader("X-Test")
        )
    }

    @Test
    fun responseHeadersAreExposed() {

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("x")
                .setHeader("ETag", "\"v1\"")
        )

        val call = createTransport().createCall(
            FluxHttpRequest(
                url = url("/file.bin"),
                headers = emptyList(),
                rangeStart = null,
                rangeEndExclusive = null
            )
        )

        call.use {
            it.execute().use { resp ->
                assertEquals(
                    listOf("\"v1\""),
                    resp.headers("ETag")
                )
                assertTrue(
                    resp.effectiveUrl
                        .startsWith("http://")
                )
            }
        }
    }

    @Test
    fun requestValidationAndRedaction() {

        assertThrows(
            IllegalArgumentException::class.java
        ) {
            FluxHttpRequest(
                url = "https://example.com/f",
                headers = emptyList(),
                rangeStart = 5L,
                rangeEndExclusive = null
            )
        }

        assertThrows(
            IllegalArgumentException::class.java
        ) {
            FluxHttpRequest(
                url = "https://example.com/f",
                headers = emptyList(),
                rangeStart = 5L,
                rangeEndExclusive = 5L
            )
        }

        val request = FluxHttpRequest(
            url = "https://secret.example/f",
            headers = listOf(
                "Authorization" to "Bearer xyz"
            ),
            rangeStart = null,
            rangeEndExclusive = null
        )
        assertEquals(
            "FluxHttpRequest(redacted)",
            request.toString()
        )
        assertTrue(
            !request.toString().contains("secret")
        )
        assertTrue(
            !request.toString().contains("xyz")
        )
    }

    @Test
    fun cancelAndDoubleCloseAreSafe() {

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("payload")
        )

        val call = createTransport().createCall(
            FluxHttpRequest(
                url = url("/file.bin"),
                headers = emptyList(),
                rangeStart = null,
                rangeEndExclusive = null
            )
        )

        call.cancel() // before execute: must not throw

        var executed = false
        try {
            call.execute().use { resp ->
                executed = true
                readAll(resp::read)
            }
        } catch (e: IOException) {
            // Canceled before/during execution is a valid
            // contract outcome; cleanup must still be safe.
        }

        // Double close at both levels: no throw.
        call.close()
        call.close()
        assertTrue(true)
    }
}
