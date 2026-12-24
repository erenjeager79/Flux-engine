package com.flux.engine

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Silent connections, pauses and changes of the network. */
class FluxHealthyConnectionsTest {

    // The file repeats this block, so that it needs no memory: all
    // tests of the project share one small heap.
    private val block = ByteArray(1_000_003) {
        (1 + (it * 37L + it / 811) % 250).toByte()
    }
    private val shared = Buffer().write(block)
    private val size = 96 * 1024 * 1024 + 5

    private val file = Files.createTempFile("flux-healthy", ".bin").toFile()
    private val server = MockWebServer()
    private val requests = AtomicInteger(0)
    private val open = AtomicInteger(0)

    @Volatile
    private var special: (Int) -> MockResponse? = { null }

    @Volatile
    private var bytesPer20Ms = 32 * 1024L

    private val client = OkHttpClient.Builder()
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        server.shutdown()
        file.delete()
    }

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                special(requests.incrementAndGet())?.let { return it }

                val (from, to) = request.getHeader("Range")!!
                    .substringAfter('=').split('-').map { it.toInt() }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"one\"")
                    .setHeader(
                        "Content-Range", "bytes $from-$to/$size"
                    )
                    .setBody(part(from, to))
                    .throttleBody(bytesPer20Ms, 20, TimeUnit.MILLISECONDS)
            }
        }

        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    /** Uses the memory of [shared] and copies nothing. */
    private fun part(from: Int, to: Int): Buffer {

        val body = Buffer()
        var position = from

        while (position <= to) {

            val start = position % block.size
            val count = minOf(block.size - start, to - position + 1)

            synchronized(shared) {
                shared.copyTo(body, start.toLong(), count.toLong())
            }

            position += count
        }

        return body
    }

    private fun checkFile() {

        assertEquals(size.toLong(), file.length())

        val found = ByteArray(block.size)

        file.inputStream().buffered().use { input ->

            var position = 0

            while (position < size) {

                val count = minOf(block.size, size - position)

                assertEquals(count, input.readNBytes(found, 0, count))
                assertEquals(
                    "after $position", -1,
                    java.util.Arrays.mismatch(
                        block, 0, count, found, 0, count
                    )
                )

                position += count
            }
        }
    }

    private fun run(engine: FluxEngine, workers: Int): Double {

        val started = System.nanoTime()

        RandomAccessFile(file, "rw").use { target ->
            engine.download(
                Request.Builder().url(server.url("/f")).build(), workers
            ) { _, _ -> target.channel }
        }

        checkFile()
        assertEquals(size.toLong(), engine.downloaded.get())

        return (System.nanoTime() - started) / 1e9
    }

    private fun at(engine: FluxEngine, share: Double, action: () -> Unit) =
        Thread {
            while (engine.downloaded.get() < size * share) {
                Thread.sleep(2L)
            }
            action()
        }.also { it.start() }

    @Test
    fun oneSilentConnectionBlocksItsRangeForTenSeconds() {

        serve()

        special = { number ->
            if (number == 5) {
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            } else {
                null
            }
        }

        val engine = FluxEngine(client, 4)
        val seconds = run(engine, 8)

        // 25 s before.
        assertTrue("$seconds s", seconds < 21.0)

        // Flux ended it itself: neither an error nor a retry.
        assertEquals(0, engine.retries.get())
    }

    @Test
    fun aPauseStartsWithTwoRequestsAndLosesNothing() {

        serve()

        val engine = FluxEngine(client, 4)
        val early = AtomicInteger(-1)

        val helper = at(engine, 0.3) {

            engine.pause()
            Thread.sleep(1_500L)

            val before = requests.get()

            engine.resume()
            Thread.sleep(5L)
            early.set(requests.get() - before)
        }

        run(engine, 8)
        helper.join()

        assertTrue("$early", early.get() <= 3)
        assertEquals(0, engine.retries.get())
    }

    @Test
    fun aChangeOfTheNetworkLosesNothing() {

        serve()

        val engine = FluxEngine(client, 4)

        val helper = at(engine, 0.4) {
            engine.networkChanged(2)
            Thread.sleep(400L)
            engine.networkChanged()
        }

        run(engine, 0)
        helper.join()

        assertEquals(0, engine.retries.get())
    }

    /** Four addresses of one computer, one of them very slow. */
    @Test
    fun aSlowAddressAmongFourIsLeft() {

        val slow = InetAddress.getByName("127.0.0.1")
        val addresses = (1..4).map { InetAddress.getByName("127.0.0.$it") }
        val port: Int

        serve()
        port = server.port
        bytesPer20Ms = 2 * 1024L

        val others = addresses.drop(1).map { address ->
            MockWebServer().also { other ->
                other.dispatcher = object : Dispatcher() {
                    override fun dispatch(
                        request: RecordedRequest
                    ): MockResponse = server.dispatcher.dispatch(request)
                        .throttleBody(
                            24 * 1024L, 20, TimeUnit.MILLISECONDS
                        )
                }
                other.start(address, port)
            }
        }

        val choice = FluxAddressChoice(
            "four.example", port,
            object : Dns {
                override fun lookup(hostname: String) = addresses
            }
        )

        val chosen = OkHttpClient.Builder()
            .dns(choice)
            .addNetworkInterceptor(choice)
            .build()

        try {
            val engine = FluxEngine(chosen, 4, routes = choice.routes)

            RandomAccessFile(file, "rw").use { target ->
                engine.download(
                    Request.Builder()
                        .url("http://four.example:$port/f").build(),
                    8
                ) { _, _ -> target.channel }
            }

            checkFile()

            val first = choice.lookup("four.example").first()

            assertTrue(choice.report(), first != slow)

            assertEquals(0, engine.retries.get())
        } finally {
            chosen.connectionPool.evictAll()
            others.forEach { it.shutdown() }
        }
    }
}
