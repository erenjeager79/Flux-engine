package com.flux.engine

/**
 * Finds a connection that should be closed and opened again.
 *
 * Servers and networks sometimes serve one connection far slower than
 * the others until it ends. A new connection usually gets a normal
 * share. Replacing costs a round trip, so it needs lasting evidence:
 *
 * - at least two other connections to compare with,
 * - under a quarter of their median speed for 15 s in a row,
 * - at least 20 s of work left at that speed,
 * - no recent error or request limit from the server.
 *
 * Replacements are at least 30 s apart. They stop for good once two of
 * them did not help, because then the server itself is the reason.
 */
class FluxSlowConnections {

    /**
     * A busy worker. [written] counts its whole download, because fast
     * workers finish many ranges while a slow one is still busy.
     * [remaining] is its range and its share of the unassigned data.
     */
    data class Sample(
        val worker: Int,
        val written: Long,
        val remaining: Long,
        // It receives data over a connection of its own.
        val replaceable: Boolean = true
    )

    private class History(
        var since: Long,
        var written: Long
    ) {
        var rate = -1.0
        var slowWindows = 0
    }

    private val histories = HashMap<Int, History>()
    private val replacedAt = HashMap<Int, Long>()

    private var lastCall = Long.MIN_VALUE
    private var lastReplacement: Long? = null
    private var unhelpful = 0

    /** Returns the worker whose connection should be replaced. */
    fun inspect(
        nowMs: Long,
        samples: List<Sample>,
        limited: Boolean
    ): Int? {

        // Paused, or the phone was asleep: old times mean nothing.
        if (limited || nowMs - lastCall > GAP_MS) histories.clear()

        lastCall = nowMs

        if (limited) return null

        val workers = samples.map { it.worker }.toSet()

        histories.keys.retainAll(workers)

        val measured = mutableListOf<Int>()

        for (sample in samples) {

            val history = histories.getOrPut(sample.worker) {
                History(nowMs, sample.written)
            }

            val elapsed = nowMs - history.since

            if (elapsed < WINDOW_MS) continue

            history.rate =
                (sample.written - history.written) * 1000.0 / elapsed
            history.since = nowMs
            history.written = sample.written

            measured.add(sample.worker)
        }

        // Compared only after every speed is known.
        for (worker in measured) {

            val history = histories.getValue(worker)

            val others = histories
                .filter { it.key != worker && it.value.rate >= 0.0 }
                .map { it.value.rate }
                .sorted()

            val slow = others.size >= 2 &&
                history.rate < others[others.size / 2] * SLOW_SHARE

            history.slowWindows =
                if (slow) history.slowWindows + 1 else 0
        }

        if (measured.isEmpty()) return null

        val sample = samples.firstOrNull {

            val history = histories[it.worker]

            history != null && it.replaceable &&
                history.slowWindows >= SLOW_WINDOWS &&
                it.remaining >= history.rate * MINIMUM_WORK_SECONDS &&
                it.remaining >= MINIMUM_WORK_BYTES

        } ?: return null

        val last = lastReplacement

        if (last != null && nowMs - last < SPACING_MS) return null

        // The new connection of this worker was slow as well.
        val earlier = replacedAt[sample.worker]

        if (earlier != null && nowMs - earlier < JUDGE_MS) unhelpful++

        if (unhelpful >= 2) return null

        lastReplacement = nowMs
        replacedAt[sample.worker] = nowMs
        histories.remove(sample.worker)

        return sample.worker
    }

    private companion object {
        const val GAP_MS = 3_000L
        const val WINDOW_MS = 5_000L
        const val SLOW_WINDOWS = 3
        const val SLOW_SHARE = 0.25
        const val MINIMUM_WORK_SECONDS = 20.0
        const val MINIMUM_WORK_BYTES = 2L * 1024 * 1024
        const val SPACING_MS = 30_000L
        const val JUDGE_MS = 120_000L
    }
}
