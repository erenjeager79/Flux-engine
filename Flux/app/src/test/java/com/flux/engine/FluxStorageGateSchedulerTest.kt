package com.flux.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.6 storage-pressure gate (P08 SS07): sustained write
 * latency throttles NEW assignments under the scheduler gate
 * while active leases and accounting stay intact; flag off
 * is fully inert; a single spike never latches.
 */
class FluxStorageGateSchedulerTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SLOW_NS = 100_000_000L
        const val FAST_NS = 1_000_000L
    }

    private fun makeScheduler(
        clock: AtomicLong,
        storageGate: Boolean
    ): FluxScheduler =
        FluxScheduler(
            0L,
            512L * MIB,
            4,
            16,
            false,
            clock::get,
            storageGate = storageGate
        )

    @Test
    fun flagOffIgnoresSamplesAndNeverThrottles() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, storageGate = false)

        requireNotNull(scheduler.acquire(0))

        repeat(8) {
            scheduler.storageWriteSample(SLOW_NS, 1024)
        }

        assertFalse(scheduler.storagePressureActive())
        assertEquals(0, scheduler.storageSampleCount())
        assertEquals(0L, scheduler.storageMedianLatencyNs())

        // Grants proceed immediately.
        assertNotNull(scheduler.acquire(1))
    }

    @Test
    fun sustainedLatencyThrottlesThenRecovers() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, storageGate = true)

        requireNotNull(scheduler.acquire(0))

        repeat(8) {
            scheduler.storageWriteSample(SLOW_NS, 1024)
        }

        assertTrue(scheduler.storagePressureActive())
        assertEquals(SLOW_NS, scheduler.storageMedianLatencyNs())
        assertEquals(SLOW_NS, scheduler.storageP95LatencyNs())
        assertEquals(
            FluxPhase.PRESSURE,
            scheduler.controllerPhase()
        )

        val result = AtomicReference<FluxLease?>()
        val done = CountDownLatch(1)
        val waiter = Thread {
            result.set(scheduler.acquire(1))
            done.countDown()
        }
        waiter.isDaemon = true
        waiter.start()

        // New assignment is throttled while pressure latched.
        assertFalse(done.await(300, TimeUnit.MILLISECONDS))

        // Fast samples flip the median: pressure clears.
        repeat(20) {
            scheduler.storageWriteSample(FAST_NS, 1024)
        }

        assertFalse(scheduler.storagePressureActive())
        assertEquals(
            FluxPhase.RECOVER,
            scheduler.controllerPhase()
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        waiter.join(2_000)
        assertNotNull(result.get())
    }

    @Test
    fun singleSpikeDoesNotLatchPressure() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, storageGate = true)

        requireNotNull(scheduler.acquire(0))

        scheduler.storageWriteSample(500_000_000L, 1024)

        assertFalse(scheduler.storagePressureActive())
        assertNotNull(scheduler.acquire(1))
    }

    @Test
    fun activeLeaseAccountingIntactDuringPressure() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, storageGate = true)

        val held = requireNotNull(scheduler.acquire(0))

        repeat(8) {
            scheduler.storageWriteSample(SLOW_NS, 4096)
        }
        assertTrue(scheduler.storagePressureActive())

        // The active lease keeps reserving, committing and
        // completing normally; accounting is not corrupted.
        val first = scheduler.reserve(held, 1024)
        assertEquals(1024, first.second)
        scheduler.committed(held, 1024, 1024)

        val rest = (held.end - held.cursor).toInt()
        val second = scheduler.reserve(held, rest)
        assertEquals(rest, second.second)
        scheduler.complete(held)

        assertEquals(4, scheduler.workerTarget())
        assertEquals(
            FluxPhase.PRESSURE,
            scheduler.controllerPhase()
        )
    }
}
