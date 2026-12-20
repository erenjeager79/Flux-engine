package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1.1 regression tests (P09 section 09).
 *
 * Central regression: under the pre-F1.1 schema FluxLearning kept a
 * single shared timestamp. A success at t0 expired after 7 days, a
 * later failure() rewrote that shared timestamp to "now" without
 * clearing speed/count, and the next read() resurrected the expired
 * profile as if it were fresh. failure() must only record failure
 * evidence; success evidence keeps its own timestamp and expiry.
 */
class FluxLearnRulesTest {

    private val now = 1_700_000_000_000L

    private fun validSuccess(
        successAt: Long = now
    ) = FluxLearnState(
        successfulSamples = 5,
        failedSamples = 0,
        speedBytesPerSecond = 20_000_000.0,
        retries = 1.0,
        lastSuccessMs = successAt,
        lastFailureMs = 0L
    )

    private fun observation(
        usefulBytes: Long = 50_000_000L,
        elapsedMs: Long = 10_000L,
        speed: Double = 30_000_000.0,
        retries: Int = 2,
        verified: Boolean = true,
        published: Boolean = true,
        speedLimited: Boolean = false,
        networkUnchanged: Boolean = true,
        attributionValid: Boolean = true
    ) = FluxLearnObservation(
        usefulBytes = usefulBytes,
        elapsedMs = elapsedMs,
        speedBytesPerSecond = speed,
        retries = retries,
        verified = verified,
        published = published,
        speedLimited = speedLimited,
        networkUnchanged = networkUnchanged,
        attributionValid = attributionValid
    )

    @Test
    fun expiredSuccessIsNotResurrectedByFailure() {

        val expiredAt = now - FluxLearnRulesV2.EXPIRY_MS - 1L

        val afterFailure = FluxLearnRulesV2.failure(
            validSuccess(successAt = expiredAt),
            now
        )

        // The old shared-timestamp behaviour returned speed=20M,
        // samples=5 here. Both must be gone.
        assertEquals(0, afterFailure.successfulSamples)
        assertEquals(0.0, afterFailure.speedBytesPerSecond, 0.0)
        assertEquals(0L, afterFailure.lastSuccessMs)

        // The failure itself is legitimate fresh evidence.
        assertEquals(1, afterFailure.failedSamples)
        assertEquals(now, afterFailure.lastFailureMs)
    }

    @Test
    fun failurePreservesStillValidSuccessEvidence() {

        val successAt = now - 1_000L
        val before = validSuccess(successAt = successAt)

        val after = FluxLearnRulesV2.failure(before, now)

        assertEquals(5, after.successfulSamples)
        assertEquals(20_000_000.0, after.speedBytesPerSecond, 0.0)
        assertEquals(
            successAt,
            after.lastSuccessMs,
            0L
        )
        assertEquals(1, after.failedSamples)
        assertEquals(now, after.lastFailureMs)
    }

    @Test
    fun failureOnlyProfileHasZeroSuccessSpeed() {

        val after = FluxLearnRulesV2.failure(FluxLearnState(), now)

        assertEquals(0, after.successfulSamples)
        assertEquals(0.0, after.speedBytesPerSecond, 0.0)
        assertEquals(1, after.failedSamples)
    }

    @Test
    fun zeroAndFutureTimestampsAreRejected() {

        val zeroSuccess = validSuccess(successAt = 0L)
        val futureSuccess = validSuccess(successAt = now + 1L)

        for (state in listOf(zeroSuccess, futureSuccess)) {
            val normalized = FluxLearnRulesV2.normalize(state, now)
            assertEquals(0, normalized.successfulSamples)
            assertEquals(0.0, normalized.speedBytesPerSecond, 0.0)
        }

        val futureFailure = FluxLearnState(
            failedSamples = 3,
            lastFailureMs = now + 60_000L
        )
        assertEquals(
            0,
            FluxLearnRulesV2.normalize(futureFailure, now).failedSamples
        )
    }

    @Test
    fun exactExpiryBoundaryIsValidAndOneMsBeyondIsNot() {

        val boundary =
            validSuccess(successAt = now - FluxLearnRulesV2.EXPIRY_MS)

        assertEquals(
            5,
            FluxLearnRulesV2.normalize(boundary, now).successfulSamples
        )

        val beyond = validSuccess(
            successAt = now - FluxLearnRulesV2.EXPIRY_MS - 1L
        )

        assertEquals(
            0,
            FluxLearnRulesV2.normalize(beyond, now).successfulSamples
        )
    }

    @Test
    fun malformedSpeedsAreRejectedByNormalize() {

        for (speed in listOf(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            -1.0,
            0.0
        )) {
            val state = validSuccess().copy(speedBytesPerSecond = speed)
            val normalized = FluxLearnRulesV2.normalize(state, now)
            assertEquals(0, normalized.successfulSamples)
            assertEquals(0.0, normalized.speedBytesPerSecond, 0.0)
        }

        val badRetries = validSuccess().copy(retries = Double.NaN)
        assertEquals(
            0,
            FluxLearnRulesV2.normalize(badRetries, now).successfulSamples
        )
    }

    @Test
    fun malformedSpeedsAreRejectedBySuccess() {

        val before = validSuccess()

        for (speed in listOf(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            -5.0,
            0.0
        )) {
            val after = FluxLearnRulesV2.success(
                before,
                observation(speed = speed),
                now
            )
            // Unchanged clean state: still the original 5 samples.
            assertEquals(5, after.successfulSamples)
            assertEquals(20_000_000.0, after.speedBytesPerSecond, 0.0)
        }
    }

    @Test
    fun successRequiresVerifiedPublishedSizedAndTimedEvidence() {

        val before = validSuccess()

        val rejected = listOf(
            observation(verified = false),
            observation(published = false),
            observation(speedLimited = true),
            observation(networkUnchanged = false),
            observation(attributionValid = false),
            observation(usefulBytes = 7_999_999L),
            observation(elapsedMs = 4_999L),
            observation(retries = -1)
        )

        for (bad in rejected) {
            val after = FluxLearnRulesV2.success(before, bad, now)
            assertEquals(5, after.successfulSamples)
        }

        // Boundary values are accepted.
        val accepted = FluxLearnRulesV2.success(
            before,
            observation(usefulBytes = 8_000_000L, elapsedMs = 5_000L),
            now
        )
        assertEquals(6, accepted.successfulSamples)
    }

    @Test
    fun successAppliesEmaAndDecrementFailureEvidence() {

        // First success on an empty profile: alpha = 1.0.
        val first = FluxLearnRulesV2.success(
            FluxLearnState(),
            observation(speed = 10_000_000.0, retries = 4),
            now
        )
        assertEquals(1, first.successfulSamples)
        assertEquals(10_000_000.0, first.speedBytesPerSecond, 0.0)
        assertEquals(4.0, first.retries, 0.0)
        assertEquals(now, first.lastSuccessMs)

        // Second success with samples < 4: alpha = 0.40.
        val second = FluxLearnRulesV2.success(
            first.copy(failedSamples = 2, lastFailureMs = now - 10L),
            observation(speed = 20_000_000.0, retries = 0),
            now
        )
        assertEquals(14_000_000.0, second.speedBytesPerSecond, 0.0)
        assertEquals(2.4, second.retries, 1e-9)
        assertEquals(1, second.failedSamples)

        // A success that clears the last failure clears its timestamp.
        val third = FluxLearnRulesV2.success(
            second,
            observation(speed = 20_000_000.0, retries = 0),
            now
        )
        assertEquals(0, third.failedSamples)
        assertEquals(0L, third.lastFailureMs)
    }

    @Test
    fun sampleCapsAreEnforced() {

        val overCapSuccess = validSuccess().copy(successfulSamples = 101)
        assertEquals(
            0,
            FluxLearnRulesV2.normalize(overCapSuccess, now).successfulSamples
        )

        val atCap = validSuccess().copy(successfulSamples = 100)
        val afterSuccess = FluxLearnRulesV2.success(
            atCap,
            observation(),
            now
        )
        assertEquals(100, afterSuccess.successfulSamples)

        val failuresAtCap = FluxLearnState(
            failedSamples = 20,
            lastFailureMs = now - 10L
        )
        val afterFailure = FluxLearnRulesV2.failure(failuresAtCap, now)
        assertEquals(20, afterFailure.failedSamples)
    }

    @Test
    fun expiredFailureEvidenceExpiresIndependentlyOfSuccess() {

        val state = validSuccess().copy(
            failedSamples = 4,
            lastFailureMs = now - FluxLearnRulesV2.EXPIRY_MS - 1L
        )

        val normalized = FluxLearnRulesV2.normalize(state, now)

        assertEquals(5, normalized.successfulSamples)
        assertEquals(0, normalized.failedSamples)
        assertEquals(0L, normalized.lastFailureMs)
    }

    @Test
    fun policyScoreRejectsNonFiniteProfileValues() {

        val nanSpeed = FluxProfile(1, 4, Double.NaN, 5, 0, 0.0)
        val infiniteSpeed =
            FluxProfile(1, 4, Double.POSITIVE_INFINITY, 5, 0, 0.0)
        val nanRetries = FluxProfile(1, 4, 20_000_000.0, 5, 0, Double.NaN)

        assertEquals(0.0, FluxPolicy.score(nanSpeed), 0.0)
        assertEquals(0.0, FluxPolicy.score(infiniteSpeed), 0.0)
        assertEquals(0.0, FluxPolicy.score(nanRetries), 0.0)
        assertTrue(FluxPolicy.score(validSuccessProfile()) > 0.0)
    }

    private fun validSuccessProfile() = FluxProfile(
        transport = 1,
        workers = 4,
        speed = 20_000_000.0,
        samples = 5,
        failures = 0,
        retries = 1.0
    )
}
