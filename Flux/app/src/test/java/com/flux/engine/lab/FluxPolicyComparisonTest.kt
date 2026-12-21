package com.flux.engine.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.7 policy comparison (P02/P11/P19): deterministic
 * fixed-worker sweeps over the F2.1 reference simulator.
 *
 * The simulator models fair-shared aggregate capacity and
 * per-worker limits with parallel startup; it does not model
 * AUTO dynamics, congestion, or real device throughput.
 * Assertions below are orderings forced by the model
 * arithmetic (documented in the F3.7 comparison report),
 * not performance claims about production FLUX.
 */
class FluxPolicyComparisonTest {

    private companion object {
        const val MIB = 1024.0 * 1024.0
    }

    private fun scenario(
        fileMiB: Double,
        networkMiBPerSecond: Double,
        perWorkerMiBPerSecond: Double,
        storageMiBPerSecond: Double,
        latencySeconds: Double,
        initialSeconds: Double,
        rangeMiB: Long,
        workers: Int
    ): FluxLabScenario =
        FluxLabScenario(
            fileBytes = (fileMiB * MIB).toLong(),
            networkBytesPerSecond =
                networkMiBPerSecond * MIB,
            perWorkerBytesPerSecond =
                perWorkerMiBPerSecond * MIB,
            storageBytesPerSecond =
                storageMiBPerSecond * MIB,
            requestLatencySeconds = latencySeconds,
            initialConnectionSeconds = initialSeconds,
            rangeBytes = rangeMiB * 1024L * 1024L,
            workers = workers
        )

    private fun elapsed(
        fileMiB: Double,
        networkMiBPerSecond: Double,
        perWorkerMiBPerSecond: Double,
        storageMiBPerSecond: Double,
        latencySeconds: Double,
        initialSeconds: Double,
        rangeMiB: Long,
        workers: Int
    ): Double =
        FluxReferenceSimulator.run(
            scenario(
                fileMiB,
                networkMiBPerSecond,
                perWorkerMiBPerSecond,
                storageMiBPerSecond,
                latencySeconds,
                initialSeconds,
                rangeMiB,
                workers
            )
        ).elapsedSeconds

    @Test
    fun perConnectionLimitScalesMonotonicallyWithWorkers() {

        // Per-worker cap 1 MiB/s, aggregate effectively
        // unbounded: elapsed ~ file / (W * 1 MiB/s), so the
        // fixed policies must order strictly by worker count.
        val file = 160.0

        val e1 = elapsed(file, 100_000.0, 1.0, 100_000.0,
            0.01, 0.1, 16L, 1)
        val e2 = elapsed(file, 100_000.0, 1.0, 100_000.0,
            0.01, 0.1, 16L, 2)
        val e4 = elapsed(file, 100_000.0, 1.0, 100_000.0,
            0.01, 0.1, 16L, 4)
        val e8 = elapsed(file, 100_000.0, 1.0, 100_000.0,
            0.01, 0.1, 16L, 8)
        val e16 = elapsed(file, 100_000.0, 1.0, 100_000.0,
            0.01, 0.1, 16L, 16)

        assertTrue(
            "expected strict decrease, got " +
                "$e1 $e2 $e4 $e8 $e16",
            e16 < e8 && e8 < e4 && e4 < e2 && e2 < e1
        )

        // Completion is conserved at every worker count.
        for (workers in listOf(1, 2, 4, 8, 16)) {

            val result = FluxReferenceSimulator.run(
                scenario(file, 100_000.0, 1.0, 100_000.0,
                    0.01, 0.1, 16L, workers)
            )
            assertEquals(
                (file * MIB).toLong(),
                result.completedBytes
            )
        }
    }

    @Test
    fun pureAggregateBottleneckMakesWorkerCountIrrelevant() {

        // Zero latency/startup, aggregate cap only: fair
        // sharing makes every fixed policy finish in
        // file/aggregate time (range divides the file).
        val file = 512.0

        val e1 = elapsed(file, 12.5, 100_000.0, 100_000.0,
            0.0, 0.0, 4L, 1)
        val e16 = elapsed(file, 12.5, 100_000.0, 100_000.0,
            0.0, 0.0, 4L, 16)

        assertTrue(
            "expected near-equality, got $e1 vs $e16",
            kotlin.math.abs(e1 - e16) < 0.05
        )
    }

    @Test
    fun latencyBoundSingleWorkerPrefersLargerRanges() {

        // One worker pays request latency per range serially:
        // 1 MiB ranges = 100 * 0.5s dead time; 16 MiB ranges
        // cut that to 7 waits. Justifies duration-targeted
        // range sizing (F3.4) without modelling the network.
        val file = 100.0

        val small = elapsed(file, 100_000.0, 10.0, 100_000.0,
            0.5, 0.0, 1L, 1)
        val large = elapsed(file, 100_000.0, 10.0, 100_000.0,
            0.5, 0.0, 16L, 1)

        assertTrue(
            "expected large << small, got $large vs $small",
            large < small * 0.5
        )
    }

    @Test
    fun storageLimitedLatencyIsHiddenByParallelWorkers() {

        // Storage aggregate caps throughput; request latency
        // is serial dead time for one worker but overlapped
        // across 16, so the single worker must trail by
        // more than a second over 50 ranges.
        val file = 200.0

        val e1 = elapsed(file, 100_000.0, 100_000.0, 5.0,
            0.05, 0.1, 4L, 1)
        val e16 = elapsed(file, 100_000.0, 100_000.0, 5.0,
            0.05, 0.1, 4L, 16)

        assertTrue(
            "expected e16 < e1 - 1s, got $e16 vs $e1",
            e16 < e1 - 1.0
        )
    }

    @Test
    fun aggregateBottleneckWithLatencyStillRewardsOverlap() {

        // Same aggregate cap for 1 and 16 workers, but the
        // single worker pays 0.2s latency per 4 MiB range
        // serially (128 ranges = 25.6s); 16 workers overlap
        // latency into ~8 waves. Worker count matters only
        // through latency hiding under a shared cap.
        val file = 512.0

        val e1 = elapsed(file, 12.5, 100_000.0, 100_000.0,
            0.2, 0.25, 4L, 1)
        val e16 = elapsed(file, 12.5, 100_000.0, 100_000.0,
            0.2, 0.25, 4L, 16)

        assertTrue(
            "expected overlap win > 10s, got $e16 vs $e1",
            e16 < e1 - 10.0
        )
    }
}
