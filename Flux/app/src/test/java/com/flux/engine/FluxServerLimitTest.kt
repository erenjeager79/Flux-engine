package com.flux.engine

import com.flux.engine.lab.FluxLimitedServer
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The real engine against a local server that limits or breaks. */
class FluxServerLimitTest {

    private val directory =
        Files.createTempDirectory("flux-limit").toFile()
    private val file = File(directory, "f.bin")
    private val client = OkHttpClient.Builder()
        .readTimeout(25, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(32, 1, TimeUnit.MINUTES))
        .build()

    private lateinit var server: FluxLimitedServer
    private lateinit var engine: FluxEngine
    private lateinit var thread: Thread
    private val problem = AtomicReference<Throwable?>()
    private var opened: RandomAccessFile? = null

    @Volatile
    private var saved: FluxSnapshot? = null

    @After
    fun tearDown() {
        engine.cancel()
        server.close()
        thread.join(10_000L)
        opened?.close()
        directory.deleteRecursively()
    }

    private fun begin(
        started: FluxLimitedServer,
        workers: Int,
        requested: Int = 0,
        maximum: Int = 16
    ) {

        server = started

        engine = FluxEngine(
            client,
            workers,
            recovery = object : FluxRecovery {
                override fun load() = saved
                override fun reopen(response: Response, size: Long) =
                    open()
                override fun save(snapshot: FluxSnapshot) {
                    saved = snapshot
                }
                override fun clear() {
                    saved = null
                }
            },
            checkpointMs = 500L,
            maximumAuto = maximum
        )

        thread = Thread {
            try {
                engine.download(
                    Request.Builder().url(started.url).build(), requested
                ) { _, _ -> open() }
            } catch (e: Throwable) {
                problem.set(e)
            }
        }.apply { start() }
    }

    private fun open(): FileChannel {
        opened?.close()
        return RandomAccessFile(file, "rw").also { opened = it }.channel
    }

    private fun waitFor(seconds: Int, condition: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            problem.get()?.let { throw AssertionError(it) }
            assertTrue("Timeout", System.nanoTime() < end)
            Thread.sleep(20L)
        }
    }

    private fun complete(size: Long) {
        thread.join(90_000L)
        problem.get()?.let { throw AssertionError(it) }
        assertEquals(-1L, FluxLimitedServer.firstError(file, size))
    }

    @Test
    fun threeRefusalsAtOnceDoNotCollapseAuto() {

        val size = 1_100_000_000L
        begin(FluxLimitedServer(size, 5_000_000L), 8)

        waitFor(20) { server.serving.get() >= 8 }
        server.refuseNext.set(3)
        waitFor(30) { server.refused.get() >= 3 }
        Thread.sleep(1_000L)

        assertTrue(
            "target ${engine.workerLimit}", engine.workerLimit >= 6
        )
    }

    @Test
    fun serverLimitIsFoundWithoutLosingAllowedConnections() {

        val size = 1_100_000_000L
        val limited = FluxLimitedServer(size, 5_000_000L)
        limited.allowed = 6
        begin(limited, 8)

        waitFor(20) { server.refused.get() > 0 }
        Thread.sleep(6_000L)

        val before = server.sent.get()
        val from = System.nanoTime()
        Thread.sleep(4_000L)
        val rate = (server.sent.get() - before) * 1e9 /
            (System.nanoTime() - from)

        // Six connections with 5 MB/s each are possible.
        assertTrue("rate $rate", rate > 22_000_000.0)
        assertTrue("refused ${server.refused.get()}",
            server.refused.get() < 15)
    }

    @Test
    fun limitWithStatus403DoesNotEndTheDownload() {

        val size = 300_000_000L
        val limited = FluxLimitedServer(size, 5_000_000L)
        limited.allowed = 3
        limited.refusal = 403
        begin(limited, 8)

        complete(size)
    }

    @Test
    fun brokenConnectionsDoNotReduceAuto() {

        val size = 1_100_000_000L
        val broken = FluxLimitedServer(size, 5_000_000L)
        begin(broken, 8)

        waitFor(20) { server.serving.get() >= 8 }
        broken.breakEvery = 60_000_000L
        Thread.sleep(10_000L)

        assertTrue(
            "target ${engine.workerLimit}", engine.workerLimit >= 8
        )
    }

    @Test
    fun retryAfterIsObeyedWhileOthersDownload() {

        val size = 1_100_000_000L
        val limited = FluxLimitedServer(size, 5_000_000L)
        limited.retryAfter = "3"
        limited.allowed = 6
        begin(limited, 8)

        waitFor(20) { server.refused.get() > 0 }
        Thread.sleep(500L)

        val refusedAt = server.times.size
        Thread.sleep(2_000L)

        assertEquals(refusedAt, server.times.size)
    }

    @Test
    fun anotherNetworkReplacesSilentConnectionsAtOnce() {

        val size = 200_000_000L
        begin(FluxLimitedServer(size, 5_000_000L), 8)

        waitFor(20) { engine.downloaded.get() > 40_000_000L }
        server.silent = true
        Thread.sleep(500L)

        val stuck = engine.downloaded.get()

        // Old answers stay silent, new ones work.
        val old = server
        server = FluxLimitedServer(1L)
        val from = System.nanoTime()
        engine.networkChanged()
        old.silent = false
        waitFor(3) { engine.downloaded.get() > stuck + 10_000_000L }
        assertTrue(System.nanoTime() - from < 3_000_000_000L)
        server.close()
        server = old

        complete(size)
        assertEquals(0, engine.retries.get())
        assertTrue(engine.interrupted)
    }

    @Test
    fun heldDownloadSendsNoRequestAndContinues() {

        val size = 200_000_000L
        begin(FluxLimitedServer(size, 5_000_000L), 8)

        waitFor(20) { engine.downloaded.get() > 40_000_000L }
        engine.holdForNetwork(true)
        waitFor(5) { server.serving.get() == 0 }

        val requests = server.requests.get()
        val bytes = engine.downloaded.get()
        Thread.sleep(2_000L)

        assertEquals(requests, server.requests.get())
        assertEquals(bytes, engine.downloaded.get())

        engine.holdForNetwork(false)
        complete(size)
    }

    @Test
    fun downloadThatStartsHeldSendsNothing() {

        server = FluxLimitedServer(80_000_000L)
        begin(server, 8)
        engine.cancel()
        thread.join(10_000L)
        problem.set(null)

        val fresh = FluxLimitedServer(80_000_000L)
        server.close()
        server = fresh

        engine = FluxEngine(client, 8)
        engine.holdForNetwork(true)
        thread = Thread {
            try {
                engine.download(
                    Request.Builder().url(fresh.url).build(), 0
                ) { _, _ -> open() }
            } catch (e: Throwable) {
                problem.set(e)
            }
        }.apply { start() }

        Thread.sleep(1_000L)
        assertEquals(0, fresh.requests.get())

        engine.holdForNetwork(false)
        complete(80_000_000L)
    }

    @Test
    fun autoUsesMoreThanSixteenWhenEachConnectionIsSlow() {

        val size = 1_100_000_000L
        begin(FluxLimitedServer(size, 1_500_000L), 8, maximum = 32)
        waitFor(40) { server.serving.get() >= 30 }

        complete(size)
    }

    @Test
    fun moreThanSixteenAreNotKeptWithoutAClearGain() {

        // Every connection above 16 is closed at once, unanswered.
        val size = 1_100_000_000L
        val limited = FluxLimitedServer(size, 1_500_000L)
        limited.allowed = 16
        limited.refusal = 0
        begin(limited, 8, maximum = 32)

        waitFor(40) { server.refused.get() > 0 }
        waitFor(20) { engine.workerLimit <= 16 }
        waitFor(20) { server.serving.get() >= 14 }

        complete(size)
    }

    @Test
    fun limitWithStatus403FromTheFirstMomentIsNotAnExpiredLink() {

        val size = 1_100_000_000L
        val limited = FluxLimitedServer(size, 40_000_000L)
        limited.allowed = 3
        limited.refusal = 403
        begin(limited, 8, requested = 8)

        complete(size)
        assertTrue(server.refused.get() > 0)
    }
}
