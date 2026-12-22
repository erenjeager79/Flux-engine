package com.flux.engine

/**
 * Pure, Android-free learning-profile rules (V6.0 package P09, task F1.1).
 *
 * Success evidence and failure evidence carry separate timestamps.
 * A failure therefore can never refresh the expiry of a previously
 * successful profile, which resurrects expired speed/samples under
 * the pre-F1.1 single-timestamp SharedPreferences schema.
 *
 * All entry points are total on their documented domains: malformed
 * timestamps, non-finite numbers, negative values and out-of-range
 * sample counts are rejected or normalized away, never propagated.
 */
data class FluxLearnState(
    val successfulSamples: Int = 0,
    val failedSamples: Int = 0,
    val speedBytesPerSecond: Double = 0.0,
    val retries: Double = 0.0,
    val lastSuccessMs: Long = 0L,
    val lastFailureMs: Long = 0L
)

data class FluxLearnObservation(
    val usefulBytes: Long,
    val elapsedMs: Long,
    val speedBytesPerSecond: Double,
    val retries: Int,
    val verified: Boolean,
    val published: Boolean,
    val speedLimited: Boolean,
    val networkUnchanged: Boolean,
    val attributionValid: Boolean
)

object FluxLearnRulesV2 {

    const val EXPIRY_MS = 7L * 24L * 60L * 60L * 1000L

    private const val MINIMUM_BYTES = 8_000_000L
    private const val MINIMUM_DURATION_MS = 5_000L

    private fun validTimestamp(timestamp: Long, now: Long): Boolean {
        return now > 0L &&
            timestamp > 0L &&
            timestamp <= now &&
            now - timestamp <= EXPIRY_MS
    }

    fun normalize(state: FluxLearnState, now: Long): FluxLearnState {

        val validSuccess =
            validTimestamp(state.lastSuccessMs, now) &&
                state.successfulSamples in 1..100 &&
                state.speedBytesPerSecond.isFinite() &&
                state.speedBytesPerSecond > 0.0 &&
                state.retries.isFinite() &&
                state.retries >= 0.0

        val validFailure =
            validTimestamp(state.lastFailureMs, now) &&
                state.failedSamples in 1..20

        return FluxLearnState(
            successfulSamples = if (validSuccess) state.successfulSamples else 0,
            failedSamples = if (validFailure) state.failedSamples else 0,
            speedBytesPerSecond = if (validSuccess) state.speedBytesPerSecond else 0.0,
            retries = if (validSuccess) state.retries else 0.0,
            lastSuccessMs = if (validSuccess) state.lastSuccessMs else 0L,
            lastFailureMs = if (validFailure) state.lastFailureMs else 0L
        )
    }

    /**
     * Records failure evidence WITHOUT touching success evidence.
     * In particular lastSuccessMs is never refreshed by a failure.
     */
    fun failure(previous: FluxLearnState, now: Long): FluxLearnState {

        val clean = normalize(previous, now)

        if (now <= 0L) return clean

        return clean.copy(
            failedSamples = minOf(20, clean.failedSamples + 1),
            lastFailureMs = now
        )
    }

    fun success(
        previous: FluxLearnState,
        observation: FluxLearnObservation,
        now: Long
    ): FluxLearnState {

        val clean = normalize(previous, now)
        val o = observation

        if (
            now <= 0L ||
            !o.verified ||
            !o.published ||
            o.speedLimited ||
            !o.networkUnchanged ||
            !o.attributionValid ||
            o.usefulBytes < MINIMUM_BYTES ||
            o.elapsedMs < MINIMUM_DURATION_MS ||
            !o.speedBytesPerSecond.isFinite() ||
            o.speedBytesPerSecond <= 0.0 ||
            o.retries < 0
        ) {
            return clean
        }

        val rate = o.speedBytesPerSecond

        val alpha = when {
            clean.successfulSamples == 0 -> 1.0
            clean.successfulSamples < 4 -> 0.40
            else -> 0.22
        }

        val updated =
            clean.speedBytesPerSecond * (1.0 - alpha) + rate * alpha

        val updatedRetries =
            clean.retries * (1.0 - alpha) + o.retries.toDouble() * alpha

        if (
            !updated.isFinite() || updated <= 0.0 ||
            !updatedRetries.isFinite() || updatedRetries < 0.0
        ) {
            return clean
        }

        val failures = maxOf(0, clean.failedSamples - 1)

        return clean.copy(
            successfulSamples = minOf(100, clean.successfulSamples + 1),
            failedSamples = failures,
            speedBytesPerSecond = updated,
            retries = updatedRetries,
            lastSuccessMs = now,
            lastFailureMs = if (failures == 0) 0L else clean.lastFailureMs
        )
    }
}
