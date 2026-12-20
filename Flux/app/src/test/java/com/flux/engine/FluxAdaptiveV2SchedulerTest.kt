package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F3.3 scheduler integration (P04 SS02/SS10): phase machine,
 * SETTLE observation, PRESSURE/RECOVER invalidation and
 * ETA-driven FINISH. All driven by a fake nanoTime clock,
 * following the FluxBackoffTrialTest pattern.
 */
class FluxAdaptiveV2SchedulerTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SECOND = 1_000_000_000L
    }

    private fun makeScheduler(
        clock: AtomicLong,
        adaptiveV2: Boolean,
        endExclusive: Long = 512L * MIB
    ): FluxScheduler =
        FluxScheduler(
            0L,
            endExclusive,
            8,
            16,
            true,
            clock::get,
            adaptiveV2 = adaptiveV2
        )

    private fun commitWindow(
        clock: AtomicLong,
        scheduler: FluxScheduler,
        lease: FluxLease,
        seconds: Long,
        bytes: Int,
        total: Long
    ) {
        clock.addAndGet(seconds * SECOND)
        val reservation = scheduler.reserve(lease, bytes)
        assertEquals(bytes, reservation.second)
        scheduler.committed(lease, bytes, total)
    }

    /** Drives three stable windows: legacy/V2 trial 8 -> 9. */
    private fun startTrial(
        clock: AtomicLong,
        scheduler: FluxScheduler,
        lease: FluxLease
    ) {
        var total = 0L
        repeat(3) {
            total += 256 * 1024L
            commitWindow(
                clock, scheduler, lease, 3L, 256 * 1024, total
            )
        }
        assertEquals(9, scheduler.workerTarget())
    }

    private fun continueTotal() =
        3L * 256 * 1024L

    @Test
    fun v2TrialSettlesBeforeRollbackWhenUnproductive() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, adaptiveV2 = true)
        val lease = requireNotNull(scheduler.acquire(0))

        startTrial(clock, scheduler, lease)

        // First trial window (3s): one productive lease of a
        // 9-worker trial must not be judged yet (SETTLE).
        commitWindow(
            clock, scheduler, lease, 3L, 256 * 1024,
            continueTotal() + 256 * 1024L
        )
        assertEquals(9, scheduler.workerTarget())
        assertEquals(FluxPhase.SETTLE, scheduler.controllerPhase())

        // Second trial window (6s >= max observation): the
        // unproductive trial expires and rolls back.
        commitWindow(
            clock, scheduler, lease, 3L, 256 * 1024,
            continueTotal() + 2 * 256 * 1024L
        )
        assertEquals(8, scheduler.workerTarget())
        assertEquals(1, scheduler.rollbacks())
        assertEquals(FluxPhase.CRUISE, scheduler.controllerPhase())
    }

    @Test
    fun legacyFlagOffConcludesTrialAtFirstWindow() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, adaptiveV2 = false)
        val lease = requireNotNull(scheduler.acquire(0))

        startTrial(clock, scheduler, lease)

        commitWindow(
            clock, scheduler, lease, 3L, 256 * 1024,
            continueTotal() + 256 * 1024L
        )

        // Legacy rule rolls back immediately; no SETTLE phase.
        assertEquals(8, scheduler.workerTarget())
        assertEquals(FluxPhase.BOOT, scheduler.controllerPhase())
    }

    @Test
    fun backoffEntersPressureAndRecoversWithoutRestoringTrial() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, adaptiveV2 = true)
        val lease = requireNotNull(scheduler.acquire(0))

        startTrial(clock, scheduler, lease)

        scheduler.backoff(5_000L)

        assertEquals(FluxPhase.PRESSURE, scheduler.controllerPhase())
        // Legacy halving applies; the 9-worker trial target
        // is invalidated, never restored.
        assertEquals(4, scheduler.workerTarget())

        // Move past the backoff deadline and commit a window.
        clock.addAndGet(5L * SECOND)
        commitWindow(
            clock, scheduler, lease, 3L, 256 * 1024,
            continueTotal() + 256 * 1024L
        )

        assertEquals(FluxPhase.RECOVER, scheduler.controllerPhase())
        assertEquals(4, scheduler.workerTarget())
    }

    @Test
    fun highFractionEntersFinish() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, adaptiveV2 = true)
        val lease = requireNotNull(scheduler.acquire(0))

        clock.addAndGet(3L * SECOND)
        val reservation = scheduler.reserve(lease, 1024)
        assertEquals(1024, reservation.second)
        // 450 MiB of 512 MiB = 87.9% >= 80% finish fraction.
        scheduler.committed(lease, 1024, 450L * MIB)

        assertEquals(FluxPhase.FINISH, scheduler.controllerPhase())
    }

    @Test
    fun shortEtaEntersFinishBeforeFraction() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, adaptiveV2 = true)
        val lease = requireNotNull(scheduler.acquire(0))

        clock.addAndGet(3L * SECOND)
        val reservation = scheduler.reserve(lease, 1024)
        assertEquals(1024, reservation.second)
        // 60 MiB in 3s = 20 MiB/s smoothed; remaining 112 MiB
        // gives ~5.6s ETA at 78% fraction (< 80%): V2 FINISH.
        scheduler.committed(
            lease,
            60 * 1024 * 1024,
            400L * MIB
        )

        assertEquals(FluxPhase.FINISH, scheduler.controllerPhase())
    }
}
