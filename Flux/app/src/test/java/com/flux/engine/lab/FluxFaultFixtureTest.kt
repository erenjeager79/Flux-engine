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
    ): Pair<File, FluxEngine> {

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

            RandomAccessFile(file, "rw").use { dest ->

                engine.download(request, workers) { _, _ ->

                    dest.setLength(0)

                    dest.channel
                }
            }

            return file to engine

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

        val (file, _) = download(fixture, workers = 2)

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
    fun midTransferETagChangeAborts() {

        val data = pattern(4 * 1024 * 1024 + 321)
        val fixture = FluxFaultFixture(
            data,
            changeETagAfterSegments = 0
        )

        val file = File.createTempFile(
            "flux-identity-change-test",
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

                    engine.download(request, 2) { _, _ ->

                        dest.setLength(0)

                        dest.channel
                    }
                }

                fail("identity change must abort the transfer")

            } catch (expected: IOException) {

                assertTrue(fixture.segmentRequests.get() >= 1)
            }

        } finally {

            server.shutdown()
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

        val (file, _) = download(fixture, workers = 1)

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
