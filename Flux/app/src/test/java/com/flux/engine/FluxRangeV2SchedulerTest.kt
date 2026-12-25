package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.4 scheduler integration (P05 SS11): Range V2 candidate
 * sizing in the dynamic grant branch, fairness bound near the
 * tail, coverage conservation, and grant metrics. Fake clock
 * throughout, following the FluxBackoffTrialTest pattern.
 */
class FluxRangeV2SchedulerTest {

    private companion object {
        const val MIB = 1024L * 1024L
    }

    private fun makeScheduler(
        clock: AtomicLong,
        totalBytes: Long,
        rangeV2: Boolean
    ): FluxScheduler =
        FluxScheduler(
            0L,
            totalBytes,
            4,
            16,
            false,
            clock::get,
            rangeV2 = rangeV2
        )

    @Test
    fun flagOffUsesLegacyChunkAndRecordsNoMetrics() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, 1024L * MIB, false)

        val lease = requireNotNull(scheduler.acquire(0))

        // Changed when both versions were combined. Old
        // expectation: 8 MiB. Files of 1 GiB or more now start
        // with larger requests.
        assertEquals(16L * MIB, lease.end - lease.cursor)
        assertEquals(0, scheduler.rangeGrantCount())
        assertEquals(0L, scheduler.rangeGrantedBytes())
        assertEquals(0L, scheduler.medianGrantBytes())
        assertEquals(0L, scheduler.p95GrantBytes())
    }

    @Test
    fun measuredRateAndTurnaroundSizeTheNextGrant() {

        val clock = AtomicLong(0L)
        val scheduler = makeScheduler(clock, 1024L * MIB, true)

        // No observations yet: conservative 4 MiB fallback.
        val first = requireNotNull(scheduler.acquire(0))
        assertEquals(4L * MIB, first.end - first.cursor)

        // 1 MiB of body progress after 0.5s: BodyRate 2 MiB/s,
        // uncovered turnaround 0.5s.
        clock.addAndGet(500_000_000L)
        scheduler.committed(first, 1024 * 1024, 1024 * 1024)

        // Duration candidate 4 MiB; efficiency candidate
        // 2 MiB/s * 0.5s * 0.9/0.1 = 9 MiB wins.
        val second = requireNotNull(scheduler.acquire(1))
        assertEquals(9L * MIB, second.end - second.cursor)

        assertEquals(2, scheduler.rangeGrantCount())
        assertEquals(13L * MIB, scheduler.rangeGrantedBytes())
        assertEquals(
            13L * MIB / 2,
            scheduler.medianGrantBytes()
        )
        assertEquals(9L * MIB, scheduler.p95GrantBytes())
    }

    @Test
    fun grantsConserveCoverageAndRespectFairness() {

        val clock = AtomicLong(0L)
        val total = 37L * MIB + 12_345L
        val scheduler = FluxScheduler(
            0L,
            total,
            4,
            4,
            false,
            clock::get,
            rangeV2 = true
        )

        val intervals = mutableListOf<Pair<Long, Long>>()

        var iterations = 0
        while (true) {

            val lease = scheduler.acquire(0) ?: break

            val length = lease.end - lease.cursor
            assertTrue(length > 0L)

            // Fairness: never more than an equal share of the
            // work remaining when the grant was made.
            val remainingBefore = total - lease.cursor
            val fairBound =
                (remainingBefore + 3L) / 4L
            assertTrue(
                "grant $length exceeds fair bound $fairBound",
                length <= fairBound
            )

            intervals.add(lease.cursor to lease.end)

            // complete() requires the full range reserved.
            val reservation =
                scheduler.reserve(lease, length.toInt())
            assertEquals(length, reservation.second.toLong())
            scheduler.complete(lease)

            iterations++
            assertTrue(iterations < 10_000)
        }

        // Ownership conservation: disjoint, contiguous, exact.
        val sorted = intervals.sortedBy { it.first }
        var expectedStart = 0L
        for ((start, end) in sorted) {
            assertEquals(expectedStart, start)
            assertTrue(end > start)
            expectedStart = end
        }
        assertEquals(total, expectedStart)
        assertEquals(total, scheduler.rangeGrantedBytes())
    }
}
