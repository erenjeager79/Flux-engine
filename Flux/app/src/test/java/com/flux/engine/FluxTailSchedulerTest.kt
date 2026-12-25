package com.flux.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.5 scheduler integration (P06 SS09/SS13): observe-only
 * logging vs legacy midpoint, active single-helper split at
 * the planner boundary behind the reservation frontier, and
 * unprofitable-plan rejection. Fake clock; the cursor is
 * drained to the end so the tail-split path is exercised.
 */
class FluxTailSchedulerTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val TOTAL = 72L * MIB
    }

    private class Fixture(
        val scheduler: FluxScheduler,
        val slow: FluxLease,
        val fast: FluxLease
    )

    /**
     * Two active leases (slow 2 MiB/s; fast at fastBytes per
     * 0.5s), cursor drained to the end. Next acquire(2) must
     * take the tail-split path.
     */
    private fun fixture(
        mode: Int,
        fastBytes: Int,
        fastPreReserve: Int = 0
    ): Fixture {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            TOTAL,
            3,
            16,
            false,
            clock::get,
            tailPlanMode = mode
        )

        val slow = requireNotNull(scheduler.acquire(0))
        val fast = requireNotNull(scheduler.acquire(1))

        clock.addAndGet(500_000_000L)
        scheduler.committed(slow, 1024 * 1024, 1024 * 1024)
        scheduler.committed(fast, fastBytes, fastBytes.toLong())

        if (fastPreReserve > 0) {
            scheduler.reserve(fast, fastPreReserve)
        }

        while (true) {

            val drained = requireNotNull(
                scheduler.acquire(2)
            )
            val length =
                (drained.end - drained.cursor).toInt()
            val reservation =
                scheduler.reserve(drained, length)
            assertEquals(length, reservation.second)
            val atEnd = drained.end == TOTAL
            scheduler.complete(drained)
            if (atEnd) break
        }

        return Fixture(scheduler, slow, fast)
    }

    @Test
    fun observeModeLogsPlanButKeepsLegacyMidpoint() {

        val f = fixture(1, 4 * 1024 * 1024)

        val helper = requireNotNull(
            f.scheduler.acquire(2)
        )

        // Legacy boundary: half of the slow lease's 4 MiB.
        assertEquals(2L * MIB, helper.end - helper.cursor)
        assertEquals(f.slow.end, helper.cursor)
        assertEquals(
            4L * MIB,
            (f.slow.end - f.slow.cursor) +
                (helper.end - helper.cursor)
        )

        assertEquals(1, f.scheduler.tailProposals())
        assertEquals(1, f.scheduler.tailAccepted())
        assertEquals(0, f.scheduler.tailRejected())
        assertTrue(
            f.scheduler.tailPredictedSavingsSeconds() > 0.0
        )
    }

    @Test
    fun activeModeSplitsAtPlannerBoundaryAfterReservations() {

        val f = fixture(2, 4 * 1024 * 1024)

        // Advance the slow lease reservation frontier to 1 MiB;
        // the split must never intersect reservations (SS08).
        val reservation =
            f.scheduler.reserve(f.slow, 1024 * 1024)
        assertEquals(1024 * 1024, reservation.second)

        val helper = requireNotNull(
            f.scheduler.acquire(2)
        )

        assertTrue(helper.cursor >= f.slow.cursor)
        assertEquals(f.slow.end, helper.cursor)

        val retained = f.slow.end - f.slow.cursor
        val helperBytes = helper.end - helper.cursor

        // Conservation over the 3 MiB unreserved suffix.
        assertEquals(3L * MIB, retained + helperBytes)
        assertTrue(retained >= 262_144L)
        assertTrue(helperBytes >= 262_144L)
        // Planner (fast helper) gives the helper more than
        // the legacy 1.5 MiB midpoint share.
        assertTrue(helperBytes > 3L * MIB / 2)

        assertEquals(1, f.scheduler.tailProposals())
        assertEquals(1, f.scheduler.tailAccepted())
        assertEquals(0, f.scheduler.tailRejected())
    }

    @Test
    fun activeModeRejectsUnprofitableSplit() {

        // Peer rate 128 KiB/s with only 128 KiB remaining (so
        // the 2 MiB/s lease stays the split candidate):
        // combined derated rate 0.85*2MiB/s + 128KiB/s does
        // not exceed the original 2 MiB/s; planner rejects.
        val f = fixture(
            2,
            64 * 1024,
            4 * 1024 * 1024 - 128 * 1024
        )

        val result = AtomicReference<FluxLease?>()
        val done = CountDownLatch(1)

        val waiter = Thread {
            result.set(f.scheduler.acquire(2))
            done.countDown()
        }
        waiter.isDaemon = true
        waiter.start()

        assertFalse(
            done.await(300, TimeUnit.MILLISECONDS)
        )

        // No split happened; the slow lease is intact.
        assertEquals(4L * MIB, f.slow.end)
        assertEquals(1, f.scheduler.tailProposals())
        assertEquals(0, f.scheduler.tailAccepted())
        assertEquals(1, f.scheduler.tailRejected())

        // Finishing both leases releases the waiter with null.
        for (lease in listOf(f.slow, f.fast)) {

            val length =
                (lease.end - lease.cursor).toInt()
            f.scheduler.reserve(lease, length)
            f.scheduler.complete(lease)
        }

        assertTrue(done.await(2, TimeUnit.SECONDS))
        waiter.join(2_000)
        assertNull(result.get())
    }
}
