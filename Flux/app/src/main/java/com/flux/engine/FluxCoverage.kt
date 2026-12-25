package com.flux.engine

/**
 * F4.2 durable-coverage arithmetic (P13 SS06): independently
 * testable interval operations over validated persisted
 * coverage. Normalization must never conceal illegal
 * overlapping active ownership — the active scheduler
 * detects overlap independently.
 */
data class FluxCoverageInterval(
    val start: Long,
    val endExclusive: Long
) {
    init {
        require(start >= 0L)
        require(endExclusive > start)
    }

    val length: Long
        get() = endExclusive - start
}

object FluxCoverage {

    fun normalize(
        intervals: List<FluxCoverageInterval>
    ): List<FluxCoverageInterval> {

        if (intervals.isEmpty()) return emptyList()

        val sorted = intervals.sortedWith(
            compareBy<FluxCoverageInterval> { it.start }
                .thenBy { it.endExclusive }
        )

        val result = ArrayList<FluxCoverageInterval>()
        var current = sorted.first()

        for (index in 1 until sorted.size) {

            val next = sorted[index]

            if (next.start <= current.endExclusive) {

                current = FluxCoverageInterval(
                    current.start,
                    maxOf(current.endExclusive, next.endExclusive)
                )

            } else {

                result.add(current)
                current = next
            }
        }

        result.add(current)
        return result
    }

    fun missing(
        totalBytes: Long,
        durable: List<FluxCoverageInterval>
    ): List<FluxCoverageInterval> {

        require(totalBytes >= 0L)

        val normalized = normalize(durable)
        val gaps = ArrayList<FluxCoverageInterval>()

        var cursor = 0L

        for (range in normalized) {

            require(range.endExclusive <= totalBytes)

            if (cursor < range.start) {
                gaps.add(
                    FluxCoverageInterval(cursor, range.start)
                )
            }

            cursor = range.endExclusive
        }

        if (cursor < totalBytes) {
            gaps.add(
                FluxCoverageInterval(cursor, totalBytes)
            )
        }

        return gaps
    }

    fun coveredBytes(
        intervals: List<FluxCoverageInterval>
    ): Long {

        var total = 0L

        for (range in normalize(intervals)) {
            total = Math.addExact(total, range.length)
        }

        return total
    }

    fun isComplete(
        totalBytes: Long,
        durable: List<FluxCoverageInterval>
    ): Boolean {

        return missing(totalBytes, durable).isEmpty()
    }
}
