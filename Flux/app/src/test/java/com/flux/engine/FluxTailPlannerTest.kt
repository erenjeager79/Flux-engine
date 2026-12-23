package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P06 SS12 reference tests, transcribed. */
class FluxTailPlannerTest {

    private val idealConfig = FluxTailConfig(
        minimumRetainedBytes = 1L,
        minimumHelperBytes = 1L,
        minimumSavingsSeconds = 0.0,
        alignmentBytes = 1L
    )

    @Test
    fun weightedSplitMatchesIdealExample() {
        val plan = FluxTailPlanner.plan(
            FluxTailInput(
                transferableBytes = 40_000_000L,
                originalRateBefore = 2_000_000.0,
                originalRateAfter = 2_000_000.0,
                helperRate = 8_000_000.0,
                helperStartupSeconds = 0.5
            ),
            idealConfig
        )

        assertNotNull(plan)
        val p = requireNotNull(plan)

        assertEquals(31_200_000L, p.helperBytes)
        assertEquals(8_800_000L, p.originalRemainingBytes)
        assertEquals(4.4, p.predictedCompletionSeconds, 0.000001)
        assertEquals(15.6, p.predictedSavingsSeconds, 0.000001)
    }

    @Test
    fun rejectsHelperThatArrivesTooLate() {
        val plan = FluxTailPlanner.plan(
            FluxTailInput(
                1_000_000L, 10_000_000.0, 10_000_000.0,
                20_000_000.0, 1.0
            ),
            idealConfig
        )
        assertNull(plan)
    }

    @Test
    fun sharedCapacityWithoutGainRejectsSplit() {
        val plan = FluxTailPlanner.plan(
            FluxTailInput(
                40_000_000L, 10_000_000.0, 5_000_000.0,
                5_000_000.0, 0.1
            ),
            idealConfig
        )
        assertNull(plan)
    }

    @Test
    fun excessiveExtraCostRejectsSplit() {
        val plan = FluxTailPlanner.plan(
            FluxTailInput(
                40_000_000L, 2_000_000.0, 2_000_000.0,
                8_000_000.0, 0.5, 20.0
            ),
            idealConfig
        )
        assertNull(plan)
    }

    @Test
    fun successfulPlanConservesBytes() {
        val total = 123_456_789L

        val plan = requireNotNull(
            FluxTailPlanner.plan(
                FluxTailInput(
                    total, 3_000_000.0, 3_000_000.0,
                    9_000_000.0, 0.2
                )
            )
        )

        assertEquals(
            total,
            plan.originalRemainingBytes + plan.helperBytes
        )
        assertTrue(plan.originalRemainingBytes > 0L)
        assertTrue(plan.helperBytes > 0L)
    }

    @Test
    fun malformedRateRejectsSplit() {
        val plan = FluxTailPlanner.plan(
            FluxTailInput(
                40_000_000L, Double.NaN, 2_000_000.0,
                8_000_000.0, 0.5
            )
        )
        assertNull(plan)
    }
}
