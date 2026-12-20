package com.flux.engine

import com.flux.engine.lab.FluxFaultFixture

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockWebServer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import kotlin.random.Random

/**
 * F3.1 positional write-loop semantics (P08 SS05/SS10, N-01).
 *
 * Drives the real engine single-stream path against a
 * scripted FileChannel: one-byte and random partial writes
 * complete exact; zero-progress writes are tolerated twice
 * then fail closed; a storage error after partial progress
 * aborts without completing; cancellation between writes
 * stops the loop. Committed progress is never optimistic:
 * bytes count only after the channel actually accepts them.
 */
class FluxWriteLoopTest {

    private class StubChannel(
        private val script: (
            call: Int,
            src: ByteBuffer,
            position: Long
        ) -> Int
    ) : FileChannel() {

        val store = mutableMapOf<Long, Byte>()

        @Volatile
        var maxEnd = 0L

        private val calls = AtomicInteger(0)

        override fun write(
            src: ByteBuffer,
            position: Long
        ): Int {

            val requested = script(
                calls.getAndIncrement(),
                src,
                position
            )

            val n = requested
                .coerceIn(0, src.remaining())

            for (i in 0 until n) {
                store[position + i] =
                    src.get(src.position() + i)
            }

            src.position(src.position() + n)

            if (position + n > maxEnd) {
                maxEnd = position + n
            }

            return n
        }

        override fun write(src: ByteBuffer): Int =
            throw UnsupportedOperationException()

        override fun write(
            srcs: Array<ByteBuffer>,
            offset: Int,
            length: Int
        ): Long = throw UnsupportedOperationException()

        override fun write(
            srcs: Array<ByteBuffer>,
            offset: Int,
            length: Int,
            position: Long
        ): Long = throw UnsupportedOperationException()

        override fun read(dst: ByteBuffer): Int =
            throw UnsupportedOperationException()

        override fun read(
            dst: ByteBuffer,
            position: Long
        ): Int = throw UnsupportedOperationException()

        override fun read(
            dsts: Array<ByteBuffer>,
            offset: Int,
            length: Int
        ): Long = throw UnsupportedOperationException()

        override fun read(
            dsts: Array<ByteBuffer>,
            offset: Int,
            length: Int,
            position: Long
        ): Long = throw UnsupportedOperationException()

        override fun position(): Long = 0L

        override fun position(
            newPosition: Long
        ): FileChannel = this

        override fun size(): Long = maxEnd

        override fun truncate(
            size: Long
        ): FileChannel {

            if (size == 0L) {
                store.clear()
                maxEnd = 0L
            }

            return this
        }

        override fun force(metaData: Boolean) = Unit

        override fun transferFrom(
            src: ReadableByteChannel,
            position: Long,
            count: Long
        ): Long = throw UnsupportedOperationException()

        override fun transferTo(
            position: Long,
            count: Long,
            target: WritableByteChannel
        ): Long = throw UnsupportedOperationException()

        override fun tryLock(
            position: Long,
            size: Long,
            shared: Boolean
        ): FileLock? = throw UnsupportedOperationException()

        override fun lock(
            position: Long,
            size: Long,
            shared: Boolean
        ): FileLock = throw UnsupportedOperationException()

        override fun map(
            mode: FileChannel.MapMode,
            position: Long,
            size: Long
        ): MappedByteBuffer =
            throw UnsupportedOperationException()

        override fun implCloseChannel() = Unit
    }

    private fun pattern(size: Int): ByteArray =
        ByteArray(size) { index ->
            ((index * 31 + index / 997) % 251).toByte()
        }

    private fun downloadWith(
        data: ByteArray,
        channel: StubChannel,
        configure: (FluxEngine) -> Unit = {}
    ): FluxEngine {

        val fixture = FluxFaultFixture(data)
        val server = MockWebServer()
        server.dispatcher = fixture.dispatcher()
        server.start()

        val engine = FluxEngine(
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
        )

        configure(engine)

        try {

            val request = Request.Builder()
                .url(server.url("/write.bin"))
                .build()

            engine.download(request, 1) { _, _ -> channel }

            return engine

        } finally {

            server.shutdown()
        }
    }

    private fun assertExact(
        channel: StubChannel,
        data: ByteArray
    ) {

        assertEquals(data.size.toLong(), channel.maxEnd)

        for (i in data.indices) {
            assertEquals(
                "byte $i",
                data[i],
                channel.store[i.toLong()]
            )
        }
    }

    @Test
    fun oneBytePartialWritesCompleteExact() {

        val data = pattern(64_000)
        val channel = StubChannel { _, _, _ -> 1 }

        downloadWith(data, channel)

        assertExact(channel, data)
    }

    @Test
    fun randomPartialWritesCompleteExact() {

        val data = pattern(200_000)
        val random = Random(42)
        val channel = StubChannel { _, src, _ ->
            random.nextInt(1, 8193)
                .coerceAtMost(src.remaining())
        }

        downloadWith(data, channel)

        assertExact(channel, data)
    }

    @Test
    fun zeroProgressTwiceThenCompletes() {

        val data = pattern(50_000)
        val channel = StubChannel { call, src, _ ->
            if (call < 2) 0 else src.remaining()
        }

        downloadWith(data, channel)

        assertExact(channel, data)
    }

    @Test
    fun zeroProgressThriceFailsClosed() {

        val data = pattern(10_000)
        val channel = StubChannel { _, _, _ -> 0 }

        try {

            downloadWith(data, channel)
            fail("zero-progress storage must fail closed")

        } catch (expected: IOException) {

            assertEquals(
                "Storage made no write progress",
                expected.message
            )
            assertEquals(0L, channel.maxEnd)
            assertTrue(channel.store.isEmpty())
        }
    }

    @Test
    fun errorAfterPartialProgressAborts() {

        val data = pattern(100_000)
        val channel = StubChannel { call, src, _ ->

            if (call == 0) {
                100
            } else {
                throw IOException("disk gone")
            }
        }

        try {

            downloadWith(data, channel)
            fail("storage error must abort the transfer")

        } catch (expected: IOException) {

            assertEquals("disk gone", expected.message)
            assertEquals(100L, channel.maxEnd)

            for (i in 0 until 100) {
                assertEquals(data[i], channel.store[i.toLong()])
            }
        }
    }

    @Test
    fun cancellationBetweenWritesStopsLoop() {

        val data = pattern(100_000)
        lateinit var engine: FluxEngine

        val channel = StubChannel { call, src, _ ->

            if (call == 0) {
                engine.cancel()
                50
            } else {
                src.remaining()
            }
        }

        try {

            downloadWith(data, channel) { engine = it }
            fail("cancellation must stop the write loop")

        } catch (expected: CancellationException) {

            assertEquals(50L, channel.maxEnd)
        }
    }
}
