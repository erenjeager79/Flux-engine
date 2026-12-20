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
        ): FileLock = throw UnsupportedOperationException()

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

}
