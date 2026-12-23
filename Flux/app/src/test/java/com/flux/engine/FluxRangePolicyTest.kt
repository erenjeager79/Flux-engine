package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** P05 SS10 reference tests, transcribed, plus numeric edges. */
class FluxRangePolicyTest {

    private val mib = 1_048_576L

    @Test
    fun noRemainingWorkProducesNoRange() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(0L, 4, 10_000_000.0, 0.1)
        )
        assertEquals(0L, result)
    }

    @Test
    fun finalByteIsNotLost() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1L, 8, 10_000_000.0, 0.1)
        )
        assertEquals(1L, result)
    }

    @Test
    fun initialUnknownRateUsesFallback() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(100L * mib, 4, null, null)
        )
        assertEquals(4L * mib, result)
    }

    @Test
    fun preservesParallelOpportunities() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(64L * mib, 8, 100_000_000.0, 0.1)
        )
        assertTrue(result <= 8L * mib)
    }

    @Test
    fun fasterWorkerReceivesLargerCandidate() {
        val slow = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1024L * mib, 4, 2_000_000.0, 0.05)
        )
        val fast = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1024L * mib, 4, 10_000_000.0, 0.05)
        )
        assertTrue(fast > slow)
    }

    @Test
    fun expensiveTurnaroundCanIncreaseRange() {
        val config = FluxRangeConfig(targetSeconds = 0.5)

        val lowLatency = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1024L * mib, 4, 4_000_000.0, 0.01),
            config
        )

        val highLatency = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1024L * mib, 4, 4_000_000.0, 0.5),
            config
        )

        assertTrue(highLatency > lowLatency)
    }

    @Test
    fun supportsLongMaximum() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(Long.MAX_VALUE, 16, 100_000_000.0, 0.2)
        )
        assertTrue(result > 0L)
        assertTrue(result <= 32L * mib)
    }

    @Test
    fun deterministicRandomizedBounds() {
        val random = Random(732051)

        repeat(10_000) {
            val remaining = random.nextLong(1L, Long.MAX_VALUE)
            val workers = random.nextInt(1, 17)
            val rate = random.nextDouble(1.0, 200_000_000.0)
            val delay = random.nextDouble(0.0, 2.0)

            val result = FluxRangePolicy.chooseBytes(
                FluxRangeInput(remaining, workers, rate, delay)
            )

            assertTrue(result > 0L)
            assertTrue(result <= remaining)
            assertTrue(result <= 32L * mib)
        }
    }

    @Test
    fun nanRateFallsBackToFallbackBytes() {
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(100L * mib, 4, Double.NaN, null)
        )
        assertEquals(4L * mib, result)
    }

    @Test
    fun negativeLatencyIsIgnored() {
        // Invalid latency is treated as absent: only the
        // 2s duration candidate (10 MB/s * 2 = 20,000,000)
        // applies, aligned down to a 64 KiB boundary.
        val result = FluxRangePolicy.chooseBytes(
            FluxRangeInput(1024L * mib, 4, 10_000_000.0, -1.0)
        )
        assertEquals(19_988_480L, result)
    }
}
