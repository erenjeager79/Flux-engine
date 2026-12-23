package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

class FluxCoreTest {

    @Test
    fun controllerIdsAreUnique() {

        val first = FluxController()
        val second = FluxController()

        assertTrue(
            second.generation > first.generation
        )
    }

    @Test
    fun repeatedCancellationIsSafe() {

        val controller = FluxController()

        assertTrue(controller.cancel())
        assertFalse(controller.cancel())
        assertTrue(controller.cancelled())
    }

    @Test(expected = CancellationException::class)
    fun cancelledGenerationCannotPublish() {

        val controller = FluxController()

        controller.cancel()

        controller.beginPublish()
    }

    @Test
    fun publicationCannotBeCancelledHalfway() {

        val controller = FluxController()

        controller.beginPublish()

        assertFalse(controller.cancel())

        controller.finish()
    }

    @Test
    fun retryAfterSeconds() {

        assertEquals(
            5000L,
            FluxRetry.delay("5", 0)
        )
    }

    @Test
    fun retryAfterZero() {

        assertEquals(
            0L,
            FluxRetry.delay("0", 0)
        )
    }

    @Test
    fun retryAfterHttpDate() {

        val value = FluxRetry.delay(
            "Thu, 01 Jan 1970 00:00:10 GMT",
            0,
            0L
        )

        assertEquals(10000L, value)
    }

    @Test(expected = IOException::class)
    fun excessiveRetryDelayStopsTransfer() {

        FluxRetry.delay("900", 0)
    }

    @Test
    fun oversizedRetryAfterFallsThroughToExponential() {

        // Beyond Long range: must not overflow-throw or wrap;
        // falls through to the bounded exponential base.
        val value = FluxRetry.delay(
            "99999999999999999999999999",
            0
        )

        assertTrue(value in 400L..599L)
    }

    @Test
    fun negativeAttemptIsClamped() {

        val value = FluxRetry.delay(null, -5)

        assertTrue(value in 400L..599L)
    }

    @Test
    fun bufferPoolReturnsCorrectSize() {

        val buffer = FluxBuffers.acquire()

        assertEquals(131072, buffer.size)

        FluxBuffers.release(buffer)
    }

    @Test
    fun legalLiveSplitHasNoOverlap() {

        val scheduler = FluxScheduler(
            0L,
            12L * 1024 * 1024,
            4,
            4,
            false
        )

        val a = scheduler.acquire(0)!!
        val b = scheduler.acquire(1)!!
        val c = scheduler.acquire(2)!!
        val d = scheduler.acquire(3)!!

        val end = d.end

        scheduler.reserve(
            d,
            d.remaining.toInt()
        )

        scheduler.complete(d)

        val tail = scheduler.acquire(3)

        assertNotNull(tail)

        val ranges = listOf(
            a.cursor to a.end,
            b.cursor to b.end,
            c.cursor to c.end,
            tail!!.cursor to tail.end
        ).sortedBy { it.first }

        ranges.zipWithNext().forEach {

            assertEquals(
                it.first.second,
                it.second.first
            )
        }

        assertEquals(
            0L,
            ranges.first().first
        )

        assertEquals(
            9L * 1024 * 1024,
            ranges.last().second
        )

        assertEquals(
            12L * 1024 * 1024,
            end
        )

        assertEquals(
            1,
            scheduler.splits.get()
        )

        scheduler.stop()
    }

    @Test
    fun reservationCannotExceedRange() {

        val scheduler = FluxScheduler(
            0L,
            1000L,
            1,
            1,
            false
        )

        val lease = scheduler.acquire(0)!!

        val result = scheduler.reserve(
            lease,
            5000
        )

        assertEquals(1000, result.second)
        assertEquals(1000L, lease.cursor)

        scheduler.complete(lease)

        assertTrue(
            scheduler.acquire(0) == null
        )
    }

    @Test(expected = CancellationException::class)
    fun staleLeaseCannotWrite() {

        val scheduler = FluxScheduler(
            0L,
            1024L,
            1,
            1,
            false
        )

        val lease = scheduler.acquire(0)!!

        scheduler.stop()

        scheduler.reserve(lease, 10)
    }

    @Test
    fun stagingCopyMatchesOriginal() {

        val bytes = ByteArray(
            1048576 + 329
        ) { index ->
            (index % 251).toByte()
        }

        val destination = ByteArrayOutputStream()

        val result = FluxGuard.verify(
            ByteArrayInputStream(bytes),
            "fixture.bin",
            bytes.size.toLong(),
            "",
            destination
        ) { false }

        assertEquals(
            bytes.size.toLong(),
            result.bytes
        )

        org.junit.Assert.assertArrayEquals(
            bytes,
            destination.toByteArray()
        )

        assertEquals(
            64,
            result.sha256.length
        )
    }
}
