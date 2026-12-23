package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

import java.util.concurrent.CancellationException
import kotlin.random.Random

/**
 * F2.3 ownership property tests (P11, gates N-02/N-05).
 *
 * Seeded single-threaded harnesses drive the real FluxScheduler
 * through randomized acquire/reserve/commit/complete sequences
 * and assert the ledger-conservation oracle after every
 * operation: interval coverage is disjoint, committed bytes
 * never exceed the resource, completed coverage is exact, and
 * stale generations are rejected after stop(). Deterministic:
 * scheduler nanoTime is injected and advanced by the harness.
 *
 * The harness never calls acquire() in states where the
 * scheduler would block (production workers block on condition
 * variables; a single test thread must not): dynamic-mode
 * acquires are gated on carve room, stealable remainder, or an
 * empty active set. Fixed-plan sizes use the acquire-all-first
 * pattern the pre-split pending queue supports.
 */
class FluxOwnershipPropertyTest {

    private class Harness(
        seed: Int,
        private val start: Long,
        private val endExclusive: Long,
        maximum: Int
    ) {

        val random = Random(seed)

        var nowNs = 0L

        val scheduler = FluxScheduler(
            start,
            endExclusive,
            maximum,
            maximum,
            false,
            nanoTime = { nowNs }
        )

        // worker -> model cursor (mirrors scheduler bounds)
        val active = mutableMapOf<Int, FluxLease>()

        val intervals = mutableListOf<Pair<Long, Long>>()

        var committedTotal = 0L

        var modelCursor = start

        fun tick() {
            nowNs += 1_000_000L
        }

        fun maxRemaining(): Long =
            active.values.maxOfOrNull { it.remaining } ?: 0L

        fun recordInterval(from: Long, amount: Int) {

            val to = from + amount

            assertTrue(
                "interval [$from,$to) outside resource",
                from >= start && to <= endExclusive
            )

            for ((a, b) in intervals) {
                assertTrue(
                    "overlap [$from,$to) with [$a,$b)",
                    to <= a || from >= b
                )
            }

            intervals.add(from to to)
            committedTotal += amount

            assertTrue(
                "committed exceeds resource",
                committedTotal <= endExclusive - start
            )
        }

        fun acquire(worker: Int) {

            tick()

            val lease = scheduler.acquire(worker)
                ?: error("acquire unexpectedly returned null")

            val bounds = scheduler.bounds(lease)

            if (bounds.first == modelCursor) {
                modelCursor = bounds.second
            }

            active[worker] = lease
        }

        fun workOneStep(worker: Int) {

            tick()

            val lease = active.getValue(worker)
            val bounds = scheduler.bounds(lease)

            if (bounds.first == bounds.second) {

                scheduler.complete(lease)
                active.remove(worker)
                return
            }

            val requested = random.nextInt(1, 131072)
            val (position, amount) = scheduler.reserve(
                lease,
                requested
            )

            assertEquals(bounds.first, position)
            assertTrue(amount in 1..requested)
            assertTrue(
                amount.toLong() <= bounds.second - bounds.first
            )

            recordInterval(position, amount)
            scheduler.committed(
                lease,
                amount,
                committedTotal
            )
        }

        fun assertExactCoverage() {

            val merged = intervals.sortedBy { it.first }

            assertTrue(merged.isNotEmpty())

            var cursor = start

            for ((from, to) in merged) {

                assertEquals(cursor, from)
                cursor = to
            }

            assertEquals(endExclusive, cursor)
            assertEquals(
                endExclusive - start,
                committedTotal
            )
        }
    }

    @Test
    fun dynamicModeConservesLedgerAcrossSeeds() {

        for (seed in 1..25) {

            val start = 262_144L
            val length = 17L * 1024 * 1024 +
                (seed * 1_000_003L % (48L * 1024 * 1024))
            val endExclusive = start + length
            val maximum = 4

            val h = Harness(seed, start, endExclusive, maximum)

            var iterations = 0
            var started = false

            while (true) {

                iterations++
                assertTrue(
                    "seed $seed harness did not terminate",
                    iterations < 2_000_000
                )

                if (h.active.isEmpty() && !started) {

                    h.acquire(0)
                    started = true
                    continue
                }

                if (h.active.isEmpty()) {

                    h.tick()
                    val done = h.scheduler.acquire(0)
                    assertNull(
                        "seed $seed final acquire must be null",
                        done
                    )
                    break
                }

                val idle = (0 until maximum)
                    .filter { it !in h.active }

                val canAcquire = idle.isNotEmpty() && (
                    h.modelCursor < endExclusive ||
                        h.maxRemaining() >= STEAL_SAFE_BYTES
                    )

                val doAcquire = canAcquire &&
                    h.random.nextInt(100) < 35

                if (doAcquire) {

                    h.acquire(idle.first())

                } else {

                    val workers = h.active.keys.toList()
                    val worker = workers[
                        h.random.nextInt(workers.size)
                    ]

                    h.workOneStep(worker)
                }
            }

            h.assertExactCoverage()
        }
    }

    @Test
    fun fixedPlanConservesLedgerAcrossSeeds() {

        for (seed in 1..10) {

            val start = 0L
            val length = 1_000_000L +
                (seed * 613_001L % 6_000_000L)
            val endExclusive = start + length
            val maximum = 4

            val h = Harness(seed, start, endExclusive, maximum)

            // Pre-split pending queue: first `maximum` acquires
            // are guaranteed grants without blocking.
            for (worker in 0 until maximum) {
                h.acquire(worker)
            }

            var iterations = 0

            while (h.active.isNotEmpty()) {

                iterations++
                assertTrue(
                    "seed $seed fixed-plan did not terminate",
                    iterations < 2_000_000
                )

                val workers = h.active.keys.toList()
                val worker = workers[
                    h.random.nextInt(workers.size)
                ]

                h.workOneStep(worker)
            }

            h.scheduler.acquire(0).also { lease ->
                assertNull(
                    "seed $seed fixed-plan final acquire",
                    lease
                )
            }

            h.assertExactCoverage()
        }
    }

    @Test
    fun staleGenerationRejectedAfterStop() {

        var nowNs = 0L

        val scheduler = FluxScheduler(
            0L,
            32L * 1024 * 1024,
            2,
            2,
            false,
            nanoTime = { nowNs }
        )

        val lease = scheduler.acquire(0)
            ?: error("expected initial lease")

        scheduler.stop()

        assertThrows(CancellationException::class.java) {
            scheduler.bounds(lease)
        }

        assertThrows(CancellationException::class.java) {
            scheduler.reserve(lease, 1024)
        }

        assertThrows(CancellationException::class.java) {
            scheduler.complete(lease)
        }

        assertNull(scheduler.acquire(1))
    }

    @Test
    fun completeRejectsIncompleteCoverage() {

        var nowNs = 0L

        val scheduler = FluxScheduler(
            0L,
            32L * 1024 * 1024,
            2,
            2,
            false,
            nanoTime = { nowNs }
        )

        val lease = scheduler.acquire(0)
            ?: error("expected initial lease")

        scheduler.reserve(lease, 1024)

        assertThrows(IllegalStateException::class.java) {
            scheduler.complete(lease)
        }
    }

    private companion object {
        const val STEAL_SAFE_BYTES = 2L * 1024 * 1024
    }
}
