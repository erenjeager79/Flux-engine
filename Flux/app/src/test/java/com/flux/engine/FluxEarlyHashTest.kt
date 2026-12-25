package com.flux.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class FluxEarlyHashTest {

    private val mib = 1024 * 1024
    private val data = ByteArray(20 * mib + 77) { (it * 7 + it / 999).toByte() }
    private val file = File.createTempFile("flux", "hash")
    private val access = RandomAccessFile(file, "rw")
    private val finished = AtomicLong(0L)

    @After
    fun tearDown() {
        access.close()
        file.delete()
    }

    private fun start() = FluxEarlyHash(
        access.channel, { finished.get() }, 5L, 2_000_000_000L
    ).start()

    private fun write(from: Int, to: Int) {
        access.channel.write(
            ByteBuffer.wrap(data, from, to - from), from.toLong()
        )
    }

    private fun verify(early: FluxEarlyHash.Part?) =
        file.inputStream().use {
            it.skip(early?.bytes ?: 0L)
            FluxGuard.verify(
                it, "a.bin", data.size.toLong(), "", early = early
            ) { false }
        }

    @Test
    fun givesTheSameResultAsReadingEverything() {

        val hash = start()

        // The end arrives before the middle, as in a real download.
        write(15 * mib, data.size)
        write(0, 5 * mib)
        finished.set(5L * mib)
        Thread.sleep(300L)
        write(5 * mib, 15 * mib)
        finished.set(data.size.toLong())
        Thread.sleep(500L)

        val early = hash.stop()

        assertNotNull(early)
        assertTrue("${early!!.bytes}", early.bytes >= 15L * mib)
        assertEquals(verify(null), verify(early))
    }

    @Test
    fun neverReadsBeyondTheFinishedBeginning() {
        write(0, 8 * mib)
        finished.set(3L * mib + 100)
        val hash = start()
        Thread.sleep(300L)
        assertEquals(3L * mib, hash.stop()!!.bytes)
    }

    @Test
    fun aRestartedFileIsReadAgainCompletely() {
        write(0, 8 * mib)
        finished.set(8L * mib)
        val hash = start()
        Thread.sleep(300L)
        finished.set(mib.toLong())
        Thread.sleep(100L)
        assertNull(hash.stop())
    }

    @Test
    fun aWrongLengthIsStillRejected() {
        write(0, data.size)
        finished.set(data.size.toLong())
        val hash = start()
        Thread.sleep(300L)
        val early = hash.stop()
        access.setLength(data.size - 1L)
        try {
            verify(early)
        } catch (_: FluxRejectedException) {
            return
        }
        throw AssertionError("accepted")
    }

    /** The checksum of the user is compared with the early result too. */
    @Test
    fun aWrongChecksumIsStillFound() {

        write(0, data.size)
        finished.set(data.size.toLong())

        val hash = start()

        Thread.sleep(500L)

        val early = checkNotNull(hash.stop())
        val right = verify(null).sha256

        fun check(expected: String) = file.inputStream().use {
            it.skip(early.bytes)
            FluxGuard.verify(
                it, "a.bin", data.size.toLong(), expected, early = early
            ) { false }
        }

        assertEquals(right, check(right).sha256)

        val failure = runCatching { check("0".repeat(64)) }
        assertTrue("$failure", failure.isFailure)
    }
}
