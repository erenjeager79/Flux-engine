package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Two networks that load one file together. */
class FluxSecondNetworkTest {

    private val data = ByteArray(24 * 1024 * 1024 + 77) {
        (1 + (it * 29L + it / 701) % 250).toByte()
    }

    private val file = Files.createTempFile("flux-two", ".bin").toFile()
    private val server = MockWebServer()

    /** Answers a request of the second network, or null. */
    @Volatile
    private var special: (Int) -> MockResponse? = { null }

    @Volatile
    private var mainIsDown = false

    private val secondRequests = AtomicInteger(0)

    // One of them is ended by the test of a lost network.
    private val main = OkHttpClient.Builder()
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor {
            if (mainIsDown) throw java.net.UnknownHostException("down")
            it.proceed(it.request())
        }
        .addNetworkInterceptor {
            val response = it.proceed(it.request())
            if (mainIsDown) {
                response.close()
                throw java.net.UnknownHostException("down")
            }
            response
        }
        .build()

    private fun other() = OkHttpClient.Builder()
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor {
            it.proceed(
                it.request().newBuilder().header("X-Path", "2").build()
            )
        }
        .build()

    private fun serve() {

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                if (request.getHeader("X-Path") != null) {
                    special(secondRequests.incrementAndGet())
                        ?.let { return it }
                }

                return part(request)
            }
        }

        server.start()
    }

    private fun part(request: RecordedRequest): MockResponse {

        val (from, to) = request.getHeader("Range")!!
            .substringAfter('=').split('-').map { it.toInt() }

        return MockResponse()
            .setResponseCode(206)
            .setHeader("ETag", "\"one\"")
            .setHeader("Content-Range", "bytes $from-$to/${data.size}")
            .setBody(Buffer().write(data, from, to - from + 1))
            .throttleBody(128 * 1024L, 20, TimeUnit.MILLISECONDS)
    }

    @After
    fun tearDown() {
        main.connectionPool.evictAll()
        server.shutdown()
        file.delete()
    }

    private fun engine() = FluxEngine(
        main,
        4,
        patientOutageMs = 15_000L,
        outageLimitMs = 15_000L,
        secondConnections = 4,
        secondFrom = 0L
    )

    private fun run(engine: FluxEngine, workers: Int = 0): FluxResult =
        RandomAccessFile(file, "rw").use { target ->
            target.setLength(0L)
            engine.download(
                Request.Builder().url(server.url("/f")).build(), workers
            ) { _, _ -> target.channel }
        }

    private fun assertComplete(engine: FluxEngine) {
        assertArrayEquals(data, file.readBytes())
        assertEquals(data.size.toLong(), engine.downloaded.get())
    }

    /** Runs [action] once [share] of the file has arrived. */
    private fun at(
        engine: FluxEngine,
        share: Double,
        action: () -> Unit
    ) = Thread {
        while (engine.downloaded.get() < data.size * share) {
            Thread.sleep(2L)
        }
        action()
    }.also { it.start() }

    @Test
    fun bothNetworksDeliverOneCorrectFile() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        run(engine)

        assertComplete(engine)
        assertTrue(engine.secondBytes > 2L * 1024 * 1024)
        assertNull(engine.secondProblem)
        assertTrue(
            engine.metrics.payloadBytes.get() < data.size + 4_000_000L
        )
    }

    @Test
    fun aFixedNumberOfConnectionsWorksToo() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        run(engine, 4)

        assertComplete(engine)
        assertTrue(engine.secondBytes > 0L)
    }

    @Test
    fun nothingChangesWithoutASecondNetwork() {

        serve()

        val engine = engine()

        run(engine)

        assertComplete(engine)
        assertEquals(0L, engine.secondBytes)
        assertEquals(0, secondRequests.get())
    }

    @Test
    fun aRefusingSecondNetworkIsNotAProblem() {

        serve()

        special = { MockResponse().setResponseCode(403) }

        val engine = engine().also { it.useSecondNetwork(other()) }

        run(engine)

        assertComplete(engine)
        assertEquals(0L, engine.secondBytes)
        assertEquals(0, engine.retries.get())
        assertEquals(0, engine.refusals)
    }

    @Test
    fun anotherFileOnTheSecondNetworkIsNeverStored() {

        serve()

        special = {
            MockResponse().setResponseCode(206)
                .setHeader("ETag", "\"two\"")
                .setHeader("Content-Range", "bytes 0-9/${data.size}")
                .setBody("0123456789")
        }

        val engine = engine().also { it.useSecondNetwork(other()) }

        run(engine)

        assertComplete(engine)
        assertEquals(0L, engine.secondBytes)
    }

    @Test
    fun brokenConnectionsOfTheSecondNetworkLoseNothing() {

        serve()

        special = { number ->
            if (number % 2 == 0) null else {
                MockResponse()
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }

        val engine = engine().also { it.useSecondNetwork(other()) }

        run(engine)

        assertComplete(engine)
    }

    @Test
    fun theSecondNetworkMayDisappearAndComeBack() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        val helper = at(engine, 0.3) {
            engine.useSecondNetwork(null)
            Thread.sleep(200L)
            engine.useSecondNetwork(other())
        }

        run(engine)
        helper.join()

        assertComplete(engine)
        assertTrue(engine.secondBytes > 0L)
    }

    @Test
    fun theSecondNetworkFinishesWhatTheFirstCannot() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        val helper = at(engine, 0.3) { mainIsDown = true }

        run(engine)
        helper.join()

        assertComplete(engine)
        assertTrue(engine.secondBytes > data.size / 4)
        assertNotNull(engine.retryReasons)
    }

    @Test
    fun aChangeOfTheMainNetworkLeavesTheSecondAlone() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        val helper = at(engine, 0.4) { engine.networkChanged() }

        run(engine)
        helper.join()

        assertComplete(engine)
    }

    @Test
    fun pauseAndResumeWorkWithBoth() {

        serve()

        val engine = engine().also { it.useSecondNetwork(other()) }

        val helper = at(engine, 0.3) {
            engine.pause()
            Thread.sleep(500L)
            val before = engine.downloaded.get()
            Thread.sleep(300L)
            assertEquals(before, engine.downloaded.get())
            engine.resume()
        }

        run(engine)
        helper.join()

        assertComplete(engine)
    }
}
