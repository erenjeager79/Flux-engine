package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P04 SS09 reference regression tests, transcribed. */
class FluxTrialPolicyTest {

    private val base = FluxTrialEvidence(
        baselineBytesPerSecond = 20_000_000.0,
        trialBytesPerSecond = 35_000_000.0,
        baselineWorkers = 4,
        trialWorkers = 8,
        productiveWorkers = 8,
        elapsedNs = 2_000_000_000L,
        relativeNoise = 0.02,
        pressure = false,
        serverBackoff = false
    )

    @Test
    fun acceptsProductiveImprovement() {
        assertEquals(
            FluxTrialDecision.KEEP,
            FluxTrialPolicy.evaluate(base)
        )
    }

    @Test
    fun doesNotEvaluateUnproductiveWorkersTooEarly() {
        assertEquals(
            FluxTrialDecision.OBSERVE,
            FluxTrialPolicy.evaluate(
                base.copy(productiveWorkers = 4)
            )
        )
    }

    @Test
    fun rejectsUnproductiveExpiredTrial() {
        assertEquals(
            FluxTrialDecision.ROLLBACK,
            FluxTrialPolicy.evaluate(
                base.copy(
                    productiveWorkers = 4,
                    elapsedNs = 5_000_000_000L
                )
            )
        )
    }

    @Test
    fun rejectsSevereRegression() {
        assertEquals(
            FluxTrialDecision.ROLLBACK,
            FluxTrialPolicy.evaluate(
                base.copy(trialBytesPerSecond = 10_000_000.0)
            )
        )
    }

    @Test
    fun serverBackoffOverridesSuccessfulTrial() {
        assertEquals(
            FluxTrialDecision.BACKOFF,
            FluxTrialPolicy.evaluate(
                base.copy(serverBackoff = true)
            )
        )
    }

    @Test
    fun rejectsGainInsideHighNoiseAtDeadline() {
        assertEquals(
            FluxTrialDecision.ROLLBACK,
            FluxTrialPolicy.evaluate(
                base.copy(
                    trialBytesPerSecond = 22_000_000.0,
                    relativeNoise = 0.15,
                    elapsedNs = 5_000_000_000L
                )
            )
        )
    }

    @Test
    fun invalidNumericDataCannotCreateSuccess() {
        assertEquals(
            FluxTrialDecision.ROLLBACK,
            FluxTrialPolicy.evaluate(
                base.copy(trialBytesPerSecond = Double.NaN)
            )
        )
    }

    @Test
    fun largeTransferCanJustifyExploration() {
        val savings = FluxExplorationBenefit
            .expectedSavingsSeconds(
                remainingBytes = 2_000_000_000L,
                currentRate = 20_000_000.0,
                predictedRate = 40_000_000.0,
                startupSeconds = 0.5,
                additionalCostSeconds = 0.1
            )
        assertTrue(savings > 49.0)
    }

    @Test
    fun nearlyCompletedTransferAvoidsExploration() {
        val savings = FluxExplorationBenefit
            .expectedSavingsSeconds(
                remainingBytes = 100_000L,
                currentRate = 20_000_000.0,
                predictedRate = 40_000_000.0,
                startupSeconds = 0.5,
                additionalCostSeconds = 0.1
            )
        assertTrue(savings < 0.0)
    }

    @Test
    fun partiallyProductiveTrialStillRollsBackAtDeadline() {
        // 6 of 8 trial workers productive: better than the
        // 4-worker baseline headcount but not the full trial
        // configuration, so no KEEP may be issued (P04 SS06).
        assertEquals(
            FluxTrialDecision.ROLLBACK,
            FluxTrialPolicy.evaluate(
                base.copy(
                    productiveWorkers = 6,
                    elapsedNs = 5_000_000_000L
                )
            )
        )
    }
}
