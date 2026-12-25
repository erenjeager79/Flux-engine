package com.flux.engine

/**
 * F3.2 header-gated parallel activation model (P03 SS04/SS05).
 *
 * After probe headers validate (206, Content-Range, strong
 * ETag, total size), the prefix [0, firstLength) stays
 * exclusively owned by the probe stream while additional
 * workers may begin on the remaining interval concurrently.
 * This planner only determines candidate ownership and worker
 * eligibility: it does not authorize HTTP requests, establish
 * resource identity, allocate leases, or prove durability.
 * It operates under the existing scheduler ownership rules.
 */
data class BurstInterval(
    val startInclusive: Long,
    val endExclusive: Long
) {

    init {
        require(startInclusive >= 0L)
        require(endExclusive >= startInclusive)
    }

    val length: Long
        get() = endExclusive - startInclusive

    val isEmpty: Boolean
        get() = startInclusive == endExclusive

    fun httpRange(): String {
        require(!isEmpty)
        return "bytes=$startInclusive-${endExclusive - 1L}"
    }
}

data class BurstActivationPlan(
    val prefix: BurstInterval,
    val remaining: BurstInterval,
    val totalWorkerBudget: Int,
    val additionalWorkerBudget: Int
) {

    init {
        require(!prefix.isEmpty)
        require(prefix.startInclusive == 0L)
        require(prefix.endExclusive == remaining.startInclusive)
        require(totalWorkerBudget >= 1)
        require(additionalWorkerBudget >= 0)
        require(additionalWorkerBudget < totalWorkerBudget)
    }
}

object BurstActivationPlanner {

    fun plan(
        totalBytes: Long,
        validatedPrefixBytes: Long,
        totalWorkerBudget: Int,
        minimumAdditionalRangeBytes: Long
    ): BurstActivationPlan {

        require(totalBytes > 0L)
        require(validatedPrefixBytes in 1L..totalBytes)
        require(totalWorkerBudget in 1..16)
        require(minimumAdditionalRangeBytes > 0L)

        val remainingBytes = totalBytes - validatedPrefixBytes

        val usefulAdditionalWorkers =
            remainingBytes / minimumAdditionalRangeBytes

        val additionalWorkers = minOf(
            usefulAdditionalWorkers,
            (totalWorkerBudget - 1).toLong()
        ).toInt()

        return BurstActivationPlan(
            prefix = BurstInterval(0L, validatedPrefixBytes),
            remaining = BurstInterval(
                validatedPrefixBytes,
                totalBytes
            ),
            totalWorkerBudget = totalWorkerBudget,
            additionalWorkerBudget = additionalWorkers
        )
    }
}
