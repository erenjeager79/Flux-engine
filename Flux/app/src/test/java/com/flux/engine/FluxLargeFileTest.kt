package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/** Scheduler arithmetic with a fake clock. No network or disk. */
class FluxLargeFileTest {

    private companion object {
        const val MIB = 1024L * 1024
        const val GB = 1_000_000_000L
        const val SECOND = 1_000_000_000L
    }

    private class Fixture(
        size: Long = 50L * GB,
        initial: Int = 4,
        maximum: Int = 16
    ) {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            size,
            initial,
            maximum,
            true,
            clock::get,
            fastStart = true
        )

        private var lease = scheduler.acquire(0)!!

        private var total = 0L

        /** One three-second window at the given speed. */
        fun window(megabytesPerSecond: Int, seconds: Long = 3L) {

            clock.addAndGet(seconds * SECOND)

            var left = megabytesPerSecond * 3_000_000

            // One commit closes the window and the rest is counted
            // in the next one, so keep a single commit per window.
            if (lease.remaining < left) {

                val rest = lease.remaining.toInt()

                scheduler.reserve(lease, rest)
                lease.written += rest
                total += rest
                scheduler.complete(lease)
                lease = scheduler.acquire(0)!!
            }

            left = minOf(left.toLong(), lease.remaining).toInt()

            scheduler.reserve(lease, left)
            total += left
            scheduler.committed(lease, left, total)
        }
    }

    @Test
    fun fiftyGigabytesNeedFewRequestsAndExactCoverage() {

        for (workers in listOf(1, 8, 16)) {
            checkCoverage(50L * GB, workers, 100L..800L)
        }
    }

    @Test
    fun twentyAndHundredGigabytesNeedFewRequestsAndExactCoverage() {

        checkCoverage(20L * GB, 8, 40L..400L)
        checkCoverage(100L * GB, 8, 200L..1600L)
    }

    private fun checkCoverage(
        size: Long,
        workers: Int,
        expected: LongRange
    ) {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            size,
            workers,
            workers,
            false,
            clock::get
        )

        val leases = arrayOfNulls<FluxLease>(workers)
        val covered = mutableListOf<Segment>()

        for (worker in 0 until workers) {
            leases[worker] = scheduler.acquire(worker)
        }

        // Each worker moves 5 MB per simulated second.
        while (leases.any { it != null }) {

            clock.addAndGet(SECOND)

            for (worker in 0 until workers) {

                val lease = leases[worker] ?: continue

                val part = scheduler.reserve(lease, 5_000_000)

                scheduler.committed(lease, part.second, 0L)

                if (part.second > 0) {
                    covered.add(
                        Segment(
                            part.first,
                            part.first + part.second
                        )
                    )
                }

                if (lease.remaining == 0L) {

                    scheduler.complete(lease)

                    leases[worker] =
                        if (scheduler.missing().isEmpty()) {
                            null
                        } else if (
                            scheduler.missing().sumOf {
                                it.length
                            } < workers * 16L * MIB
                        ) {
                            // acquire() may wait here, which a
                            // single-threaded test cannot do.
                            drain(scheduler, leases, covered, size)
                            null
                        } else {
                            scheduler.acquire(worker)
                        }
                }
            }
        }

        var end = 0L

        for (part in covered.sortedBy { it.start }) {
            assertEquals(end, part.start)
            end = part.endExclusive
        }

        assertEquals(size, end)

        assertTrue(scheduler.missing().isEmpty())

        // Before this policy: at least 5,960 requests.
        val requests = scheduler.issued()

        assertTrue(
            "workers=$workers requests=$requests",
            requests in expected
        )
    }

    private fun drain(
        scheduler: FluxScheduler,
        leases: Array<FluxLease?>,
        covered: MutableList<Segment>,
        size: Long
    ) {

        for (worker in leases.indices) {

            var lease = leases[worker]

            if (lease != null && lease.remaining == 0L) {
                lease = null
            }

            while (true) {

                if (lease == null) {

                    if (
                        scheduler.missing().none {
                            it.endExclusive == size
                        } || scheduler.unassigned() == 0L
                    ) break

                    lease = scheduler.acquire(worker) ?: break
                }

                val start = lease.cursor
                val length = lease.remaining.toInt()

                scheduler.reserve(lease, length)
                scheduler.committed(lease, length, 0L)
                covered.add(Segment(start, start + length))
                scheduler.complete(lease)

                lease = null
            }

            leases[worker] = null
        }
    }

    @Test
    fun aServerThatRefusesConnectionsGetsFewer() {

        val clock = AtomicLong(SECOND)

        val scheduler = FluxScheduler(
            0L, 3L * GB, 8, 8, false, clock::get
        )

        // Refused together, so they count once.
        repeat(3) { scheduler.backoff(2_000L) }

        assertEquals(8, scheduler.workerTarget())

        // Much later: again a single refusal.
        clock.addAndGet(60L * SECOND)
        scheduler.backoff(2_000L)

        assertEquals(8, scheduler.workerTarget())

        clock.addAndGet(3L * SECOND)
        repeat(3) { scheduler.backoff(2_000L) }

        assertEquals(7, scheduler.workerTarget())

        repeat(20) {
            clock.addAndGet(3L * SECOND)
            scheduler.backoff(2_000L)
        }

        assertEquals(1, scheduler.workerTarget())
    }

    @Test
    fun rangeSizeFollowsSpeedAndRemainingWork() {

        // Unknown speed.
        assertEquals(
            FluxRangePolicy.INITIAL,
            FluxRangePolicy.size(50L * GB, 8, 0.0)
        )

        // Twenty seconds of work per request.
        assertEquals(
            40_000_000L,
            FluxRangePolicy.size(50L * GB, 8, 2_000_000.0)
        )

        assertEquals(
            FluxRangePolicy.MAXIMUM,
            FluxRangePolicy.size(50L * GB, 8, 90_000_000.0)
        )

        // Smaller near the real end so workers finish together.
        assertEquals(
            10L * MIB,
            FluxRangePolicy.size(160L * MIB, 8, 90_000_000.0)
        )

        assertEquals(
            FluxRangePolicy.MINIMUM,
            FluxRangePolicy.size(1L, 8, 90_000_000.0)
        )
    }

    @Test
    fun effectiveWorkersDoubleWithinSeconds() {

        val f = Fixture()

        f.window(4)
        assertEquals(4, f.scheduler.workerTarget())

        f.window(4)
        assertEquals(8, f.scheduler.workerTarget())

        f.window(8)
        assertEquals(8, f.scheduler.workerTarget())

        f.window(8)
        assertEquals(16, f.scheduler.workerTarget())

        assertEquals(12L * SECOND, f.clock.get())
        assertEquals(0, f.scheduler.rollbacks())
    }

    @Test
    fun fastDownloadStillAddsWorkers() {

        // Forty seconds of work: long enough to benefit.
        val f = Fixture(size = 3L * GB)

        f.window(75)
        f.window(75)

        assertEquals(8, f.scheduler.workerTarget())
    }

    @Test
    fun uselessWorkersAreRemovedAndRetestedLessOften() {

        val f = Fixture()

        f.window(8)
        f.window(8)
        assertEquals(8, f.scheduler.workerTarget())

        // Doubling did not help: return to four, then try again, with
        // growing pauses in between. An unnecessary trial is almost
        // free. Every number has its own pause, so that 6 can be tried
        // while 8 still waits.
        val trials = mutableMapOf<Int, MutableList<Long>>()

        var previous = 8

        repeat(200) {

            f.window(8)

            val target = f.scheduler.workerTarget()

            assertTrue(target in 4..8)

            if (target > previous) {
                trials.getOrPut(target) { mutableListOf() }
                    .add(f.clock.get())
            }

            previous = target
        }

        for ((workers, times) in trials) {

            val pauses = times.zipWithNext { a, b -> (b - a) / SECOND }

            assertTrue("$workers: $pauses", pauses.last() >= 60L)
            assertTrue(
                "$workers: $pauses",
                pauses.zipWithNext().all { (a, b) -> b >= a - 10L }
            )
        }
    }

    @Test
    fun outageDoesNotReduceWorkers() {

        val f = Fixture()

        f.window(4)
        f.window(4)
        f.window(8)
        assertEquals(8, f.scheduler.workerTarget())

        // Five minutes without data, then normal speed again.
        f.window(8, seconds = 300L)
        assertEquals(8, f.scheduler.workerTarget())

        f.window(8)
        assertTrue(f.scheduler.workerTarget() >= 8)
        assertEquals(0, f.scheduler.rollbacks())
    }

    @Test
    fun progressRestoresTheRetryAllowance() {

        val scheduler = FluxScheduler(
            0L, 64L * MIB, 1, 1, false
        )

        val lease = scheduler.acquire(0)!!

        lease.attempts = 3
        lease.recovered = 0L

        scheduler.reserve(lease, 100_000)
        scheduler.committed(lease, 100_000, 100_000L)

        assertEquals(3, lease.attempts)

        scheduler.reserve(lease, 200_000)
        scheduler.committed(lease, 200_000, 300_000L)

        assertEquals(0, lease.attempts)
    }

    @Test
    fun reservedButUnwrittenBytesStayMissing() {

        val scheduler = FluxScheduler(
            0L, 64L * MIB, 1, 1, false
        )

        val lease = scheduler.acquire(0)!!

        scheduler.reserve(lease, 1000)

        assertEquals(
            listOf(Segment(0L, 64L * MIB)),
            scheduler.missing()
        )

        // A write that finishes during shutdown still counts.
        scheduler.stop()
        scheduler.committed(lease, 1000, 1000L)

        assertEquals(
            listOf(Segment(1000L, 64L * MIB)),
            scheduler.missing()
        )
    }

    @Test
    fun resumedRangesCoverExactlyTheMissingBytes() {

        val random = Random(7L)

        repeat(200) { round ->

            // Random stop points across several sessions.
            val size = 200L * MIB + round
            var missing = listOf(Segment(0L, size))
            var written = 0L

            while (missing.isNotEmpty()) {

                val scheduler = FluxScheduler(
                    262144L, size, 4, 4, false,
                    ranges = missing
                )

                assertEquals(missing, scheduler.missing())

                val leases = (0 until 4).mapNotNull {

                    if (
                        scheduler.missing().isEmpty() ||
                        scheduler.unassigned() == 0L
                    ) null else scheduler.acquire(it)
                }

                for (lease in leases) {

                    val part = scheduler.reserve(
                        lease,
                        1 + random.nextInt(
                            lease.remaining.toInt()
                        )
                    )

                    scheduler.committed(lease, part.second, 0L)

                    written += part.second

                    if (lease.remaining == 0L) {
                        scheduler.complete(lease)
                    }
                }

                scheduler.stop()

                missing = scheduler.missing()

                assertEquals(
                    size - written,
                    missing.sumOf { it.length }
                )
            }

            assertEquals(size, written)
        }
    }
}
