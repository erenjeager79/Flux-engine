package com.flux.engine

import com.flux.engine.lab.FluxLimitedServer
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Changes the number of connections of a real local download. */
class FluxChooseWorkersTest {

    private val directory =
        Files.createTempDirectory("flux-choose").toFile()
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
        size: Long,
        requested: Int,
        from: Long = 1L,
        before: (FluxEngine) -> Unit = {}
    ) {

        if (!::server.isInitialized) {
            server = FluxLimitedServer(size, 2_000_000L)
        }

        engine = FluxEngine(
            client,
            4,
            recovery = object : FluxRecovery {
                override fun load() = saved
                override fun reopen(response: Response, size: Long) =
                    open()
                override fun save(snapshot: FluxSnapshot) {
                    saved = snapshot
                }
                override fun clear() = Unit
            },
            checkpointMs = 500L,
            maximumAuto = 32,
            adjustableFrom = from
        )

        before(engine)

        thread = Thread {
            try {
                engine.download(
                    Request.Builder().url(server.url).build(), requested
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

    private fun waitFor(what: String, condition: () -> Boolean) {

        val end = System.nanoTime() + 20_000_000_000L

        while (!condition()) {
            problem.get()?.let { throw AssertionError(it) }
            assertTrue(
                "$what: serving ${server.serving.get()}, " +
                    "target ${engine.workerLimit}",
                System.nanoTime() < end
            )
            Thread.sleep(20L)
        }
    }

    private fun complete(size: Long) {
        thread.join(90_000L)
        problem.get()?.let { throw AssertionError(it) }
        assertEquals(-1L, FluxLimitedServer.firstError(file, size))
    }

    @Test
    fun theNumberChangesWhileTheFileStaysCorrect() {

        val size = 300_000_000L

        begin(size, 4)
        waitFor("start") { server.serving.get() == 4 }
        Thread.sleep(1_500L)
        assertEquals(4, engine.workerLimit)
        assertTrue(engine.mode, engine.mode.startsWith("Chosen"))

        assertTrue(engine.chooseWorkers(24))
        waitFor("more") { server.serving.get() >= 22 }

        assertTrue(engine.chooseWorkers(2))
        waitFor("fewer") { server.serving.get() <= 3 }

        assertTrue(engine.chooseWorkers(0))
        assertEquals(0, engine.choice)
        waitFor("Auto") { engine.workerLimit > 2 }

        assertTrue(engine.chooseWorkers(32))
        assertTrue(engine.changedByHand)
        complete(size)
    }

    @Test
    fun aLimitOfTheServerStillApplies() {

        val size = 150_000_000L

        begin(size, 0) { it.chooseWorkers(16) }
        server.allowed = 6

        waitFor("limit") {
            server.refused.get() > 0 && engine.workerLimit in 4..7
        }
        assertTrue(engine.serverRefusals > 0)
        assertEquals(16, engine.choice)

        server.allowed = Int.MAX_VALUE
        complete(size)
    }

    @Test
    fun smallFilesKeepTheirNumber() {

        val size = 60_000_000L

        begin(size, 4, from = 256L * 1024 * 1024)
        waitFor("start") { server.serving.get() == 4 }

        assertFalse(engine.chooseWorkers(16))
        Thread.sleep(500L)
        assertEquals(4, engine.workerLimit)
        complete(size)
    }

    @Test
    fun aContinuedDownloadCanBeChangedToo() {

        val size = 300_000_000L

        for (requested in listOf(0, 8)) {

            saved = null
            begin(size, requested)
            waitFor("saved") { (saved?.completed ?: 0L) > 30_000_000L }

            engine.cancel()
            thread.join(10_000L)
            problem.set(null)

            begin(size, requested)
            waitFor("continued") {
                engine.resumedBytes > 0L && engine.workerLimit > 0 &&
                    server.serving.get() in 4..8
            }
            assertEquals(requested, engine.choice)
            if (requested > 0) assertEquals(8, engine.workerLimit)

            assertTrue(engine.chooseWorkers(24))
            waitFor("more") { server.serving.get() >= 20 }
            complete(size)
        }
    }
}
