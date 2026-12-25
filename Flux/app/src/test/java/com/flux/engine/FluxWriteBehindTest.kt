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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Receiving goes on while the storage is busy. */
class FluxWriteBehindTest {

    /** Storage whose writes wait for a running flush, as on phones. */
    private class SlowStorage(
        private val real: FileChannel,
        private val flushMs: Long
    ) : FileChannel() {

        private val inode = Any()
        val flushes = AtomicInteger(0)

        @Volatile
        var failAfter = Long.MAX_VALUE

        // Slower than the server, so that blocks always wait.
        @Volatile
        var writeMs = 0L

        override fun write(src: ByteBuffer, position: Long): Int =
            synchronized(inode) {
                if (position >= failAfter) {
                    throw IOException("No space left on device")
                }
                if (writeMs > 0L) Thread.sleep(writeMs)
                real.write(src, position)
            }

        override fun force(metaData: Boolean) = synchronized(inode) {
            flushes.incrementAndGet()
            Thread.sleep(flushMs)
        }

        override fun read(dst: ByteBuffer, position: Long) =
            real.read(dst, position)

        override fun size() = real.size()
        override fun implCloseChannel() = real.close()
        override fun read(dst: ByteBuffer): Int = error("unused")
        override fun read(d: Array<ByteBuffer>, o: Int, l: Int): Long =
            error("unused")
        override fun write(src: ByteBuffer): Int = error("unused")
        override fun write(s: Array<ByteBuffer>, o: Int, l: Int): Long =
            error("unused")
        override fun position(): Long = error("unused")
        override fun position(newPosition: Long) = error("unused")
        override fun truncate(size: Long) = error("unused")
        override fun transferTo(
            p: Long, c: Long, t: WritableByteChannel
        ): Long = error("unused")
        override fun transferFrom(
            s: ReadableByteChannel, p: Long, c: Long
        ): Long = error("unused")
        override fun map(m: MapMode, p: Long, s: Long): MappedByteBuffer =
            error("unused")
        override fun lock(p: Long, s: Long, x: Boolean): FileLock =
            error("unused")
        override fun tryLock(p: Long, s: Long, x: Boolean): FileLock =
            error("unused")
    }

    private val data = ByteArray(24 * 1024 * 1024 + 9) {
        (1 + (it * 37L + it / 911) % 250).toByte()
    }

    private val file = Files.createTempFile("flux-late", ".bin").toFile()
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder()
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var breaks = 0

    private var bytesPer10Ms = 64 * 1024L

    private fun serve() {

        val number = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val (from, to) = request.getHeader("Range")!!
                    .substringAfter('=').split('-').map { it.toInt() }

                val broken = to - from > 600_000 &&
                    number.incrementAndGet() <= breaks

                val end = if (broken) from + 500_000 else to + 1

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"one\"")
                    .setHeader(
                        "Content-Range", "bytes $from-$to/${data.size}"
                    )
                    .setBody(Buffer().write(data, from, end - from))
                    .throttleBody(bytesPer10Ms, 10, TimeUnit.MILLISECONDS)
                    .apply {
                        if (broken) {
                            setHeader("Content-Length", to - from + 1)
                            setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                        }
                    }
            }
        }

        server.start()
    }

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        server.shutdown()
        file.delete()
    }

    private val saved = CopyOnWriteArrayList<FluxSnapshot>()
    private val falseClaims = AtomicInteger(0)

    private lateinit var storage: SlowStorage
    private lateinit var engine: FluxEngine

    private fun run(
        behind: Long,
        flushMs: Long,
        failAfter: Long = Long.MAX_VALUE,
        checkpointMs: Long = 50L,
        writeMs: Long = 0L
    ) {
        RandomAccessFile(file, "rw").use { target ->

            target.setLength(0L)

            storage = SlowStorage(target.channel, flushMs)
            storage.failAfter = failAfter
            storage.writeMs = writeMs

            engine = FluxEngine(
                client,
                4,
                recovery = object : FluxRecovery {
                    override fun load(): FluxSnapshot? = null
                    override fun reopen(response: Response, size: Long) =
                        error("Nothing is saved")
                    override fun clear() = Unit
                    override fun save(snapshot: FluxSnapshot) {
                        check(snapshot)
                        saved.add(snapshot)
                    }
                },
                checkpointMs = checkpointMs,
                writeBehind = behind
            )

            engine.download(
                Request.Builder().url(server.url("/f")).build(), 4
            ) { _, _ -> storage }
        }
    }

    /** Everything that is not listed as missing must be in the file. */
    private fun check(snapshot: FluxSnapshot) {

        val stored = file.readBytes()

        var at = 0

        for (gap in snapshot.missing + Segment(
            data.size.toLong(), data.size + 1L
        )) {
            val until = gap.start.toInt()

            if (
                at < until && (stored.size < until ||
                    (at until until).any { stored[it] != data[it] })
            ) {
                falseClaims.incrementAndGet()
                return
            }
            at = gap.endExclusive.toInt()
        }
    }

    private fun assertComplete() {
        assertArrayEquals(data, file.readBytes())
        assertEquals(data.size.toLong(), engine.downloaded.get())
        assertEquals(0, falseClaims.get())
    }

    private val memory = 16L * 1024 * 1024

    @Test
    fun savingNoLongerStopsReceiving() {

        serve()

        fun seconds(behind: Long): Double {
            val started = System.nanoTime()
            run(behind, 400L, checkpointMs = 50L)
            assertComplete()
            return (System.nanoTime() - started) / 1e9
        }

        val before = seconds(0L)
        val waits = engine.writeNanos.get()
        val after = seconds(memory)

        assertTrue(storage.flushes.get() >= 1)
        assertTrue("$before then $after", after < before + 0.3)
        assertTrue(engine.writeNanos.get() < waits / 2)
    }

    @Test
    fun theJournalNeverClaimsBytesThatOnlyWaitInMemory() {

        serve()
        run(memory, 0L, checkpointMs = 10L, writeMs = 8L)

        assertComplete()
        assertTrue(saved.size >= 2)
    }

    @Test
    fun brokenConnectionsCountNoByteTwice() {

        breaks = 6
        serve()
        run(memory, 0L, checkpointMs = 10L, writeMs = 8L)

        assertComplete()
        assertTrue(engine.retries.get() > 0)
    }

    @Test
    fun aStorageErrorEndsTheDownload() {

        serve()

        try {
            run(memory, 5L, failAfter = 12L * 1024 * 1024)
            fail("The error was not noticed")
        } catch (e: IOException) {
            assertTrue(e is FluxStorageException)
        }

        assertTrue(engine.downloaded.get() < data.size)
        assertEquals(0, falseClaims.get())
        assertTrue(saved.last().missing.isNotEmpty())
    }

    @Test
    fun cancelAndPauseWork() {

        bytesPer10Ms = 16 * 1024L
        serve()

        val helper = thread {
            while (!this::engine.isInitialized) Thread.sleep(1L)
            while (engine.downloaded.get() < 6_000_000L) Thread.sleep(1L)
            engine.pause()
            Thread.sleep(700L)
            val before = engine.downloaded.get()
            Thread.sleep(300L)
            assertEquals(before, engine.downloaded.get())
            engine.resume()
            while (engine.downloaded.get() < 14_000_000L) Thread.sleep(1L)
            engine.cancel()
        }

        try {
            run(memory, 20L)
            fail("Not cancelled")
        } catch (_: java.util.concurrent.CancellationException) {
            // Expected.
        }

        helper.join()

        assertEquals(0, falseClaims.get())

        // No writer is left behind.
        assertFalse(
            Thread.getAllStackTraces().keys.any {
                it.name == "flux-writer" && it.isAlive
            }
        )
    }

    // ---- The queue alone ----

    private fun lease(owner: Int) = FluxLease(1L, owner, 0L, 1L shl 40)

    @Test
    fun memoryIsLimitedAndNothingIsLost() {

        val written = CopyOnWriteArrayList<Long>()
        val stop = AtomicBoolean(true)

        val queue = FluxWriteBehind(3L * FluxWriteBehind.BLOCK) {
            _, position, block, _ ->
            while (stop.get()) Thread.sleep(1L)
            assertEquals(position.toByte(), block[0])
            written.add(position)
        }

        val range = lease(0)
        val block = ByteArray(10)
        val sent = AtomicInteger(0)

        val sender = thread {
            for (i in 0 until 50) {
                block[0] = i.toByte()
                queue.put(range, i.toLong(), block, 10)
                sent.incrementAndGet()
            }
        }

        Thread.sleep(200L)

        assertEquals(3, sent.get())

        stop.set(false)
        sender.join()
        queue.await(range)

        assertEquals((0L until 50L).toList(), written.toList())
        assertEquals(3L * FluxWriteBehind.BLOCK, queue.usedBytes)

        queue.close()
    }

    @Test
    fun oneErrorStopsEveryLaterWrite() {

        val written = AtomicInteger(0)

        val queue = FluxWriteBehind(1L shl 20) { _, position, _, _ ->
            if (position == 1L) throw IOException("full")
            written.incrementAndGet()
        }

        val first = lease(0)
        val second = lease(1)

        try {
            for (i in 0 until 5) queue.put(first, i.toLong(), ByteArray(1), 1)
        } catch (_: IOException) {
            // The error may be known already.
        }

        for (range in listOf(first, second)) {
            try {
                queue.await(range)
                fail("No error")
            } catch (e: IOException) {
                assertEquals("full", e.message)
            }
        }

        assertEquals(1, written.get())

        queue.close()
    }
}
