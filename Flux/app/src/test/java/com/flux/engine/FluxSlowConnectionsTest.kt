package com.flux.engine

import com.flux.engine.FluxSlowConnections.Sample
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class FluxSlowConnectionsTest {

    private val mib = 1024L * 1024L

    /** Feeds [speeds] in MiB per second, twice a second. */
    private class Feed(
        private val speeds: MutableList<Long>,
        private val remaining: Long = 500L * 1024 * 1024
    ) {
        val monitor = FluxSlowConnections()
        val replaced = mutableListOf<Pair<Long, Int>>()
        var now = 0L
        val written = LongArray(speeds.size)

        fun run(
            seconds: Int,
            limited: Boolean = false,
            onReplaced: (Int) -> Unit = {}
        ) = repeat(seconds * 2) {

            now += 500L

            for (i in speeds.indices) {
                written[i] += speeds[i] * 1024 * 1024 / 2
            }

            monitor.inspect(
                now,
                speeds.indices.map {
                    Sample(it, written[it], remaining)
                },
                limited
            )?.let {
                replaced.add(now to it)
                onReplaced(it)
            }
        }
    }

    @Test
    fun aLastingSlowConnectionIsReplacedOnce() {

        val speeds = mutableListOf(10L, 10L, 1L, 10L)
        val feed = Feed(speeds)

        feed.run(10)
        assertTrue(feed.replaced.isEmpty())

        feed.run(300) { speeds[it] = 10L }

        assertEquals(listOf(2), feed.replaced.map { it.second })
        assertTrue(feed.replaced[0].first in 15_000L..25_000L)
    }

    @Test
    fun ordinaryDifferencesAreAccepted() {

        val feed = Feed(mutableListOf(10L, 4L, 8L, 3L))

        feed.run(600)

        assertTrue(feed.replaced.isEmpty())
    }

    @Test
    fun aShortDipIsAccepted() {

        val speeds = mutableListOf(10L, 10L, 10L, 10L)
        val feed = Feed(speeds)

        repeat(10) {
            speeds[1] = 0L
            feed.run(8)
            speeds[1] = 10L
            feed.run(20)
        }

        assertTrue(feed.replaced.isEmpty())
    }

    @Test
    fun itStopsWhenReplacingDoesNotHelp() {

        val feed = Feed(mutableListOf(10L, 10L, 1L, 10L))

        feed.run(3600)

        assertTrue(feed.replaced.size in 1..2)
    }

    @Test
    fun nothingIsReplacedWhileTheServerLimits() {

        val feed = Feed(mutableListOf(10L, 10L, 1L, 10L))

        feed.run(600, limited = true)

        assertTrue(feed.replaced.isEmpty())
    }

    @Test
    fun almostFinishedRangesAreLeftAlone() {

        val feed = Feed(mutableListOf(10L, 10L, 1L, 10L), 1L * mib)

        feed.run(600)

        assertTrue(feed.replaced.isEmpty())
    }

    @Test
    fun twoConnectionsAreNotEnoughToCompare() {

        val feed = Feed(mutableListOf(10L, 1L))

        feed.run(600)

        assertTrue(feed.replaced.isEmpty())
    }

    @Test
    fun aPauseDoesNotCountAsSlow() {

        val monitor = FluxSlowConnections()

        fun samples(at: Long) = listOf(10L, 10L, 2L, 10L)
            .mapIndexed { i, speed ->
                Sample(i, speed * mib * at, 500 * mib)
            }

        // Slow for 12 s, then an hour of sleep, then 12 s again.
        for (start in listOf(0L, 3600L)) {
            for (second in 0L..12L) {
                assertNull(
                    monitor.inspect(
                        (start + second) * 1000L,
                        samples(start + second),
                        false
                    )
                )
            }
        }
    }

    /**
     * A real server where one connection is slow until it is closed.
     * Checks the whole file.
     */
    @Test
    fun theEngineReplacesASlowConnectionWithoutLosingData() {

        val connections = AtomicInteger()
        val server = ServerSocket(
            0, 50, InetAddress.getByName("127.0.0.1")
        )

        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                val number = connections.incrementAndGet()
                thread(isDaemon = true) {
                    try {
                        serve(
                            socket,
                            if (number == 3) 100_000L else 1_250_000L
                        )
                    } catch (_: Exception) {
                        // The client closed the connection.
                    }
                }
            }
        }

        val file = Files.createTempFile("flux", ".partial").toFile()

        try {

            RandomAccessFile(file, "rw").use { opened ->

                val engine = FluxEngine(OkHttpClient(), 4)

                engine.download(
                    Request.Builder()
                        .url("http://127.0.0.1:${server.localPort}/f")
                        .build(),
                    4
                ) { _: Response, _: Long -> opened.channel }

                assertEquals(1, engine.metrics.rescued.get())

                // Replacing is not a failure.
                assertEquals(0, engine.retries.get())
            }

            assertEquals(size.toLong(), file.length())

            file.inputStream().buffered().use { input ->
                for (at in 0 until size step pattern.size) {
                    val count = minOf(pattern.size, size - at)
                    assertArrayEquals(
                        pattern.copyOf(count), input.readNBytes(count)
                    )
                }
            }

        } finally {
            server.close()
            file.delete()
        }
    }

    // Its odd length reveals data that was written in a wrong place.
    private val pattern = ByteArray(1_048_573) {
        (1 + (it * 17L + it / 997) % 250).toByte()
    }

    private val size = 96 * 1024 * 1024

    private fun serve(socket: Socket, rate: Long) {

        val input = socket.getInputStream().bufferedReader()
        val output = socket.getOutputStream()

        while (true) {

            input.readLine() ?: return

            var start = 0
            var last = size - 1

            while (true) {

                val line = input.readLine() ?: return

                if (line.isEmpty()) break

                if (line.startsWith("Range:", true)) {
                    val (a, b) = line.substringAfter("=").split("-")
                    start = a.toInt()
                    last = b.toInt()
                }
            }

            output.write(
                (
                    "HTTP/1.1 206 Partial Content\r\n" +
                        "ETag: \"v1\"\r\n" +
                        "Content-Range: bytes $start-$last/" +
                        "$size\r\n" +
                        "Content-Length: ${last - start + 1}\r\n\r\n"
                    ).toByteArray()
            )

            val began = System.nanoTime()
            var at = start

            while (at <= last) {

                val offset = at % pattern.size
                val count = minOf(
                    16_384, last - at + 1, pattern.size - offset
                )

                output.write(pattern, offset, count)
                at += count

                val due = (at - start) * 1000L / rate -
                    (System.nanoTime() - began) / 1_000_000L

                if (due > 0L) Thread.sleep(due)
            }

            output.flush()
        }
    }
}
