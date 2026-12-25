package com.flux.engine

import kotlin.math.ceil

/**
 * F3.4 Range V2 duration-targeted allocation (P05 SS03-SS05).
 *
 * CandidateRangeBytes is a scheduling proposal only; ownership
 * is still registered atomically by FluxScheduler under its
 * gate. BodyRate (productive body-transfer rate) is used with
 * the uncovered turnaround added explicitly, so turnaround is
 * never double-counted (SS04).
 */
data class FluxRangeConfig(
    val minimumBytes: Long = 1_048_576L,
    val maximumBytes: Long = 33_554_432L,
    val alignmentBytes: Long = 65_536L,
    val targetSeconds: Double = 2.0,
    val desiredEfficiency: Double = 0.90,
    val fallbackBytes: Long = 4_194_304L
) {
    init {
        require(minimumBytes > 0L)
        require(maximumBytes >= minimumBytes)
        require(alignmentBytes > 0L)
        require(alignmentBytes <= maximumBytes)
        require(targetSeconds.isFinite())
        require(targetSeconds > 0.0)
        require(desiredEfficiency.isFinite())
        require(desiredEfficiency > 0.0)
        require(desiredEfficiency < 1.0)
        require(fallbackBytes in minimumBytes..maximumBytes)
    }
}

data class FluxRangeInput(
    val unassignedBytes: Long,
    val workersNeedingAssignments: Int,
    val workerBodyRate: Double?,
    val uncoveredTurnaroundSeconds: Double?
)

/**
 * Request sizes. [size] is the policy the app uses for files of
 * 1 GiB or more: each request costs at least one idle round trip,
 * so requests are sized by time and shrink only near the end.
 * [chooseBytes] belongs to the opt-in Range V2 experiment.
 */
object FluxRangePolicy {

    private const val MIB = 1024L * 1024

    const val LARGE_FILE = 1024L * MIB

    const val MINIMUM = 4L * MIB
    const val INITIAL = 16L * MIB
    const val MAXIMUM = 128L * MIB

    private const val SECONDS_PER_REQUEST = 20.0

    fun size(
        unassigned: Long,
        workers: Int,
        bytesPerSecondPerWorker: Double
    ): Long {

        val wanted = if (bytesPerSecondPerWorker > 0.0) {
            (bytesPerSecondPerWorker * SECONDS_PER_REQUEST)
                .toLong()
        } else {
            INITIAL
        }

        val fairShare =
            unassigned / (2L * workers.coerceAtLeast(1))

        return minOf(wanted, fairShare)
            .coerceIn(MINIMUM, MAXIMUM)
    }

    fun chooseBytes(
        input: FluxRangeInput,
        config: FluxRangeConfig = FluxRangeConfig()
    ): Long {

        require(input.unassignedBytes >= 0L)
        require(
            input.workersNeedingAssignments in 1..FluxWorkerSearch.MOST
        )

        val remaining = input.unassignedBytes

        if (remaining == 0L) {
            return 0L
        }

        val slots = minOf(
            input.workersNeedingAssignments.toLong(),
            remaining
        )

        val fairBound = remaining / slots +
            if (remaining % slots == 0L) 0L else 1L

        val upperBound = minOf(
            remaining,
            config.maximumBytes,
            fairBound
        )

        if (upperBound <= config.minimumBytes) {
            return upperBound
        }

        val rate = input.workerBodyRate?.takeIf {
            it.isFinite() && it > 0.0
        }

        val latency = input.uncoveredTurnaroundSeconds
            ?.takeIf { it.isFinite() && it >= 0.0 }

        val raw = if (rate == null) {
            config.fallbackBytes.toDouble()
        } else {
            val durationCandidate = rate * config.targetSeconds
            val efficiencyCandidate = if (latency != null) {
                rate * latency * config.desiredEfficiency /
                    (1.0 - config.desiredEfficiency)
            } else {
                0.0
            }
            maxOf(durationCandidate, efficiencyCandidate)
        }

        val bounded = if (!raw.isFinite()) {
            upperBound
        } else {
            ceil(raw).toLong().coerceIn(
                config.minimumBytes,
                upperBound
            )
        }

        val aligned = bounded - bounded % config.alignmentBytes

        return aligned.coerceIn(
            config.minimumBytes,
            upperBound
        )
    }
}
