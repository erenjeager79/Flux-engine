package com.flux.engine.lab

import com.flux.engine.FluxRangePolicy
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6.4 profiling triage (P17 SS10–SS11): measure the
 * candidate CPU costs (hashing, copying, scheduler math)
 * on this CPU, express each as a fraction P of end-to-end
 * completion time at realistic network rates, and apply
 * Amdahl's law. Native work is proposed only when the
 * predicted end-to-end gain exceeds the rejection
 * threshold — device CPU/thermal profiling (Perfetto)
 * remains owed at L3 and is not claimed here.
 */
object FluxAmdahl {

    /** Overall speedup when fraction P improves by S×. */
    fun speedup(fraction: Double, factor: Double): Double {
        require(fraction in 0.0..1.0)
        require(factor >= 1.0)
        return 1.0 / ((1.0 - fraction) + fraction / factor)
    }
}

class FluxProfilingTriageTest {

    private fun medianMs(repeats: Int, block: () -> Unit):
        Double {

        val samples = mutableListOf<Long>()
        repeat(repeats) {
            val start = System.nanoTime()
            block()
            samples.add(System.nanoTime() - start)
        }
        samples.sort()
        return samples[samples.size / 2] / 1_000_000.0
    }

    @Test
    fun amdahlReferenceValues() {

        // P17 SS11 worked example: P=5%, S=2 -> ~1.0256.
        assertEquals(
            1.0256,
            FluxAmdahl.speedup(0.05, 2.0),
            0.0001
        )
        assertEquals(
            1.0,
            FluxAmdahl.speedup(0.0, 100.0),
            1e-9
        )
        assertEquals(
            2.0,
            FluxAmdahl.speedup(1.0, 2.0),
            1e-9
        )
    }

    @Test
    fun hashingShareIsSmallAtRealisticRates() {

        val data = ByteArray(16 * 1024 * 1024) { 0x41 }

        val hashMs = medianMs(3) {
            MessageDigest.getInstance("SHA-256")
                .digest(data)
        }

        // Sanity: 16 MiB hashes in well under 5 s here.
        assertTrue("hashMs=$hashMs", hashMs < 5_000.0)

        // At 25 MB/s network, 16 MiB transfer takes ~0.67 s
        // of wall time during which hashing (verification
        // pass) is the serial fraction P.
        val transferMs = 16 * 1024.0 * 1024.0 / 25.0 / 1024.0
        val fraction = hashMs / (hashMs + transferMs)

        // Even with generous CI-noise headroom, hashing at
        // a 2x native speedup cannot yield a material
        // end-to-end gain (rejection threshold: 5%).
        assertTrue(
            "hashFraction=$fraction hashMs=$hashMs",
            fraction <= 0.15
        )
        val gain = FluxAmdahl.speedup(fraction, 2.0) - 1.0
        assertTrue("gain=$gain", gain < 0.10)
    }

    @Test
    fun copyingShareIsSmallAtRealisticRates() {

        val source = ByteArray(16 * 1024 * 1024) { 0x42 }

        val copyMs = medianMs(3) {
            source.copyOf()
        }

        assertTrue("copyMs=$copyMs", copyMs < 5_000.0)

        val transferMs = 16 * 1024.0 * 1024.0 / 25.0 / 1024.0
        val fraction = copyMs / (copyMs + transferMs)

        assertTrue(
            "copyFraction=$fraction copyMs=$copyMs",
            fraction <= 0.15
        )
        val gain = FluxAmdahl.speedup(fraction, 2.0) - 1.0
        assertTrue("gain=$gain", gain < 0.10)
    }

    @Test
    fun schedulerMathIsNegligible() {

        val start = System.nanoTime()
        var accumulator = 0L
        repeat(100_000) { i ->
            accumulator += FluxRangePolicy.chooseBytes(
                com.flux.engine.FluxRangeInput(
                    unassignedBytes =
                        900_000_000L - (i * 997L) % 800_000_000L,
                    workersNeedingAssignments = 8,
                    workerBodyRate = 1_000_000.0,
                    uncoveredTurnaroundSeconds = 0.5
                )
            )
        }
        val elapsedMs =
            (System.nanoTime() - start) / 1_000_000.0

        // 100k planner decisions must stay far below any
        // transfer-critical threshold (and the result is
        // consumed so the work cannot be elided).
        assertTrue("elapsedMs=$elapsedMs", elapsedMs < 5_000.0)
        assertTrue(accumulator > 0L)
    }
}
