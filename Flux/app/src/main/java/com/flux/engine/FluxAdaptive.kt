package com.flux.engine

/**
 * F3.3 Adaptive V2 multiphase controller policy (P04).
 *
 * Pure decision logic only: this module owns no threads, no
 * HTTP calls and no worker activation. FluxScheduler remains
 * the single concurrency authority; it feeds windowed rate
 * evidence in and applies the decisions. Phases: BOOT ->
 * DISCOVER -> SETTLE -> CRUISE, with PRESSURE -> RECOVER on
 * backoff and FINISH near completion (P04 SS02).
 */
enum class FluxPhase {
    BOOT,
    DISCOVER,
    SETTLE,
    CRUISE,
    PRESSURE,
    RECOVER,
    FINISH
}

enum class FluxTrialDecision {
    KEEP,
    ROLLBACK,
    OBSERVE,
    BACKOFF
}

data class FluxTrialEvidence(
    val baselineBytesPerSecond: Double,
    val trialBytesPerSecond: Double,
    val baselineWorkers: Int,
    val trialWorkers: Int,
    val productiveWorkers: Int,
    val elapsedNs: Long,
    val relativeNoise: Double,
    val pressure: Boolean,
    val serverBackoff: Boolean
)

data class FluxTrialConfig(
    val minimumObservationNs: Long = 1_000_000_000L,
    val maximumObservationNs: Long = 4_000_000_000L,
    val minimumGain: Double = 0.04,
    val noiseMultiplier: Double = 1.5,
    val severeRegression: Double = 0.15
) {

    init {
        require(minimumObservationNs > 0L)
        require(maximumObservationNs >= minimumObservationNs)
        require(minimumGain.isFinite())
        require(minimumGain in 0.0..1.0)
        require(noiseMultiplier.isFinite())
        require(noiseMultiplier >= 0.0)
        require(severeRegression.isFinite())
        require(severeRegression in 0.0..1.0)
    }
}

object FluxTrialPolicy {

    fun evaluate(
        evidence: FluxTrialEvidence,
        config: FluxTrialConfig = FluxTrialConfig()
    ): FluxTrialDecision {

        val e = evidence

        if (e.serverBackoff || e.pressure) {
            return FluxTrialDecision.BACKOFF
        }

        if (
            e.baselineWorkers !in 1..16 ||
            e.trialWorkers !in 1..16 ||
            e.trialWorkers <= e.baselineWorkers ||
            e.productiveWorkers !in 0..e.trialWorkers ||
            e.elapsedNs < 0L
        ) {
            return FluxTrialDecision.ROLLBACK
        }

        if (
            !e.baselineBytesPerSecond.isFinite() ||
            e.baselineBytesPerSecond <= 0.0 ||
            !e.trialBytesPerSecond.isFinite() ||
            e.trialBytesPerSecond < 0.0 ||
            !e.relativeNoise.isFinite() ||
            e.relativeNoise < 0.0
        ) {
            return FluxTrialDecision.ROLLBACK
        }

        if (e.elapsedNs < config.minimumObservationNs) {
            return FluxTrialDecision.OBSERVE
        }

        val deadlineReached =
            e.elapsedNs >= config.maximumObservationNs

        if (e.productiveWorkers <= e.baselineWorkers) {
            return if (deadlineReached) {
                FluxTrialDecision.ROLLBACK
            } else {
                FluxTrialDecision.OBSERVE
            }
        }

        val gain =
            e.trialBytesPerSecond / e.baselineBytesPerSecond - 1.0

        if (!gain.isFinite()) {
            return FluxTrialDecision.ROLLBACK
        }

        if (gain <= -config.severeRegression) {
            return FluxTrialDecision.ROLLBACK
        }

        val requiredGain = maxOf(
            config.minimumGain,
            config.noiseMultiplier * e.relativeNoise
        )

        if (
            e.productiveWorkers == e.trialWorkers &&
            gain >= requiredGain
        ) {
            return FluxTrialDecision.KEEP
        }

        return if (deadlineReached) {
            FluxTrialDecision.ROLLBACK
        } else {
            FluxTrialDecision.OBSERVE
        }
    }
}

/**
 * One bounded exploration trial (P04 SS10). Identity +
 * generation let the scheduler invalidate obsolete trials on
 * backoff, generation change or FINISH; a KEEP never restores
 * a saved target above current limits because conclusions
 * apply to the live configuration only.
 */
class FluxTrialRecord(
    val id: Long,
    val generation: Long,
    val baselineWorkers: Int,
    val trialWorkers: Int,
    val baselineBytesPerSecond: Double,
    val startedNs: Long,
    val settleDeadlineNs: Long,
    val evalDeadlineNs: Long
)

/** Rapid exploration ladder (P04 SS07). */
object FluxDiscoveryPlanner {

    private const val MIB = 1_048_576L

    fun nextCandidate(
        currentWorkers: Int,
        allowedMaximum: Int,
        remainingBytes: Long,
        minimumWorkPerWorker: Long = MIB
    ): Int {

        require(currentWorkers in 1..16)
        require(allowedMaximum in 1..16)
        require(remainingBytes >= 0L)
        require(minimumWorkPerWorker > 0L)

        if (currentWorkers >= allowedMaximum) {
            return allowedMaximum
        }

        val workLimitedMaximum = minOf(
            remainingBytes / minimumWorkPerWorker,
            allowedMaximum.toLong()
        ).toInt()

        if (workLimitedMaximum <= currentWorkers) {
            return currentWorkers
        }

        val candidate = when {
            currentWorkers < 2 -> 2
            currentWorkers < 4 -> 4
            currentWorkers < 8 -> 8
            currentWorkers < 12 -> 12
            else -> 16
        }

        return minOf(candidate, workLimitedMaximum, allowedMaximum)
    }
}

/** Expected completion benefit model (P04 SS08). */
object FluxExplorationBenefit {

    fun expectedSavingsSeconds(
        remainingBytes: Long,
        currentRate: Double,
        predictedRate: Double,
        startupSeconds: Double,
        additionalCostSeconds: Double
    ): Double {

        require(remainingBytes >= 0L)
        require(currentRate.isFinite() && currentRate > 0.0)
        require(predictedRate.isFinite() && predictedRate > 0.0)
        require(startupSeconds.isFinite() && startupSeconds >= 0.0)
        require(additionalCostSeconds.isFinite() &&
            additionalCostSeconds >= 0.0)

        val remaining = remainingBytes.toDouble()

        val withoutChange = remaining / currentRate

        if (!withoutChange.isFinite()) {
            return 0.0
        }

        if (startupSeconds >= withoutChange) {
            return -additionalCostSeconds
        }

        val afterStartup = maxOf(
            0.0,
            remaining - currentRate * startupSeconds
        )

        val withChange = startupSeconds +
            afterStartup / predictedRate +
            additionalCostSeconds

        if (!withChange.isFinite()) {
            return 0.0
        }

        return withoutChange - withChange
    }
}

/**
 * Robust relative-noise estimate (P04 SS05):
 * 1.4826 * MAD / median over recent rate samples. A
 * variability indicator, not a confidence interval.
 */
object FluxNoise {

    fun relativeNoise(samples: List<Double>): Double {

        val valid = samples.filter {
            it.isFinite() && it > 0.0
        }

        if (valid.size < 4) return 0.0

        val sorted = valid.sorted()
        val median = medianOf(sorted)

        if (median <= 0.0) return 0.0

        val deviations = sorted
            .map { kotlin.math.abs(it - median) }
            .sorted()

        val mad = medianOf(deviations)

        val noise = 1.4826 * mad / median

        return if (noise.isFinite()) {
            noise.coerceIn(0.0, 1.0)
        } else {
            0.0
        }
    }

    private fun medianOf(sorted: List<Double>): Double {

        val mid = sorted.size / 2

        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2.0
        }
    }
}
