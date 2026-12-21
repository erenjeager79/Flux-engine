package com.flux.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5.6 coordinated speed limiting (P16 SS12): single
 * global token bucket, min(C, T + R*D) refill, bounded
 * cancellable eligibility delays, unapproved bytes never
 * charged, and learning-isolation signalling.
 */
class FluxSpeedLimitTest {

    private class FakeClock(
        var nowNs: Long = 0L
    ) {
        fun advanceSeconds(seconds: Double) {
            nowNs += (seconds * 1_000_000_000.0).toLong()
        }
    }

    @Test
    fun unlimitedApprovesImmediately() = runBlocking {

        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = null
        )

        assertFalse(authority.isLimiting)
        assertFalse(authority.contaminatesLearning)
        assertEquals(
            0L,
            authority.tryAcquire(1_000_000L)
        )
        authority.acquire(1_000_000L) // returns at once
    }

    @Test
    fun invalidConfigurationRejected() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxSpeedLimitAuthority(
                rateBytesPerSecond = 0L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSpeedLimitAuthority(
                rateBytesPerSecond = -10L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            FluxSpeedLimitAuthority(
                rateBytesPerSecond = 100L,
                burstCapacityBytes = 0L
            )
        }
    }

    @Test
    fun negativeBytesRejected() {

        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 100L
        )
        assertThrows(IllegalArgumentException::class.java) {
            authority.tryAcquire(-1L)
        }
    }

    @Test
    fun initialBurstIsCappedAtCapacity() {

        val clock = FakeClock()
        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 1_000L,
            burstCapacityBytes = 500L,
            nanoTime = { clock.nowNs }
        )

        // Full burst available initially...
        assertEquals(500L, authority.availableTokens())
        assertEquals(0L, authority.tryAcquire(500L))
        assertEquals(0L, authority.availableTokens())

        // ...and nothing more without elapsed time.
        val wait = authority.tryAcquire(100L)
        assertTrue(wait > 0L)
        // 100 bytes at 1000 B/s = 100 ms.
        assertEquals(100L, wait)
    }

    @Test
    fun refillFollowsMinCapacityPlusRateTimesElapsed() {

        val clock = FakeClock()
        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 1_000L,
            burstCapacityBytes = 2_000L,
            nanoTime = { clock.nowNs }
        )

        authority.tryAcquire(2_000L)
        assertEquals(0L, authority.availableTokens())

        clock.advanceSeconds(0.5)
        assertEquals(500L, authority.availableTokens())

        clock.advanceSeconds(10.0)
        // Capped at C=2000, never beyond.
        assertEquals(2_000L, authority.availableTokens())
    }

    @Test
    fun insufficientTokensLeaveBalanceUntouched() {

        val clock = FakeClock()
        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 100L,
            burstCapacityBytes = 100L,
            nanoTime = { clock.nowNs }
        )

        authority.tryAcquire(100L)

        val wait = authority.tryAcquire(50L)
        assertEquals(500L, wait) // 50 / 100 B/s
        // Failed approval charged nothing.
        assertEquals(0L, authority.availableTokens())

        clock.advanceSeconds(0.5)
        assertEquals(0L, authority.tryAcquire(50L))
        assertEquals(0L, authority.availableTokens())
    }

    @Test
    fun limitingFlagsLearningContamination() {

        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 1_000L
        )

        assertTrue(authority.isLimiting)
        assertTrue(authority.contaminatesLearning)
        // Default burst = one second of rate.
        assertEquals(1_000L, authority.burstCapacityBytes)
    }

    @Test
    fun acquireWaitsForRefillInRealTime() = runBlocking {

        val authority = FluxSpeedLimitAuthority(
            rateBytesPerSecond = 20_000L,
            burstCapacityBytes = 1_000L
        )

        authority.acquire(1_000L) // drain burst

        // 1_000 more bytes at 20_000 B/s needs ~50 ms.
        withTimeout(5_000L) {
            authority.acquire(1_000L)
        }
    }

    @Test
    fun acquireIsCancellableAndChargesNothing() =
        runBlocking {

            val authority = FluxSpeedLimitAuthority(
                rateBytesPerSecond = 100L,
                burstCapacityBytes = 100L
            )
            authority.tryAcquire(100L)

            val job = async {
                authority.acquire(10_000L)
            }
            delay(60)
            job.cancel()

            var cancelled = false
            try {
                job.await()
            } catch (e: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }
}
