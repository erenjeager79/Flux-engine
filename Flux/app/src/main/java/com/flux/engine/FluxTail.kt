package com.flux.engine

import kotlin.math.floor

/**
 * F3.5 Predictive tail planner (P06 SS03-SS06).
 *
 * Pure proposal logic: the planner proposes a split size only
 * and never transfers ownership. FluxScheduler performs the
 * atomic, reservation-safe split transaction (SS08/SS09)
 * when the plan is accepted in active mode.
 */
data class FluxTailInput(
    val transferableBytes: Long,
    val originalRateBefore: Double,
    val originalRateAfter: Double,
    val helperRate: Double,
    val helperStartupSeconds: Double,
    val additionalCostSeconds: Double = 0.0
)

data class FluxTailConfig(
    val minimumRetainedBytes: Long = 262_144L,
    val minimumHelperBytes: Long = 262_144L,
    val minimumSavingsSeconds: Double = 0.25,
    val alignmentBytes: Long = 65_536L
) {
    init {
        require(minimumRetainedBytes > 0L)
        require(minimumHelperBytes > 0L)
        require(alignmentBytes > 0L)
        require(minimumSavingsSeconds.isFinite())
        require(minimumSavingsSeconds >= 0.0)
    }
}

data class FluxTailPlan(
    val originalRemainingBytes: Long,
    val helperBytes: Long,
    val originalCompletionSeconds: Double,
    val predictedCompletionSeconds: Double,
    val predictedSavingsSeconds: Double
)

object FluxTailPlanner {

    fun plan(
        input: FluxTailInput,
        config: FluxTailConfig = FluxTailConfig()
    ): FluxTailPlan? {

        val r = input.transferableBytes
        val a0 = input.originalRateBefore
        val a1 = input.originalRateAfter
        val b = input.helperRate
        val latency = input.helperStartupSeconds
        val cost = input.additionalCostSeconds

        if (r <= config.minimumRetainedBytes) {
            return null
        }

        if (r - config.minimumRetainedBytes <
            config.minimumHelperBytes
        ) {
            return null
        }

        if (
            !a0.isFinite() || a0 <= 0.0 ||
            !a1.isFinite() || a1 <= 0.0 ||
            !b.isFinite() || b <= 0.0 ||
            !latency.isFinite() || latency < 0.0 ||
            !cost.isFinite() || cost < 0.0
        ) {
            return null
        }

        val originalTime = r.toDouble() / a0

        if (!originalTime.isFinite()) {
            return null
        }

        if (latency >= originalTime) {
            return null
        }

        val combinedRate = a1 + b

        if (!combinedRate.isFinite() || combinedRate <= a0) {
            return null
        }

        val afterStartup = r.toDouble() - a0 * latency

        if (!afterStartup.isFinite() || afterStartup <= 0.0) {
            return null
        }

        val idealHelper = afterStartup * (b / combinedRate)

        if (!idealHelper.isFinite()) {
            return null
        }

        val maximumHelper = r - config.minimumRetainedBytes

        val boundedHelper = minOf(
            floor(idealHelper).toLong(),
            maximumHelper
        )

        val helper =
            boundedHelper - boundedHelper % config.alignmentBytes

        if (helper < config.minimumHelperBytes) {
            return null
        }

        val retained = r - helper

        val existingAtStartup = maxOf(
            0.0,
            retained.toDouble() - a0 * latency
        )

        val existingCompletion =
            if (existingAtStartup == 0.0) {
                retained.toDouble() / a0
            } else {
                latency + existingAtStartup / a1
            }

        val helperCompletion = latency + helper.toDouble() / b

        val predicted =
            maxOf(existingCompletion, helperCompletion) + cost

        if (!predicted.isFinite()) {
            return null
        }

        val savings = originalTime - predicted

        if (
            !savings.isFinite() || savings <= 0.0 ||
            savings < config.minimumSavingsSeconds
        ) {
            return null
        }

        return FluxTailPlan(
            originalRemainingBytes = retained,
            helperBytes = helper,
            originalCompletionSeconds = originalTime,
            predictedCompletionSeconds = predicted,
            predictedSavingsSeconds = savings
        )
    }
}
