package com.flux.engine

/**
 * With how many connections the next Auto download from the same server
 * should start. It is only a start: the search goes on from there.
 */
object FluxBestStart {

    /** Older results say little about a server or a home network. */
    const val VALID_MS = 30L * 24 * 60 * 60 * 1000

    // More than this must prove its gain in every download.
    private const val HIGHEST = 16

    private const val MEASURED_SECONDS = 5.0

    /**
     * The fewest connections that were about as fast as the best
     * number. Null if nothing was measured long enough.
     *
     * [allowed] is what the server still served at the end, if it has
     * refused connections.
     */
    fun of(
        measured: List<FluxWorkerSearch.Measured>,
        allowed: Int? = null
    ): Int? {

        val known = measured.filter {
            it.seconds >= MEASURED_SECONDS &&
                it.bytesPerSecond.isFinite() && it.bytesPerSecond > 0.0
        }

        val best = known.maxOfOrNull { it.bytesPerSecond } ?: return null

        return known
            .filter { it.bytesPerSecond >= best * 0.95 }
            .minOf { it.workers }
            .coerceAtMost(minOf(HIGHEST, allowed ?: HIGHEST))
            .coerceAtLeast(1)
    }

    /** The stored number, unless it is too old or impossible. */
    fun valid(workers: Int, storedMs: Long, nowMs: Long): Int? =
        workers.takeIf {
            it in 1..HIGHEST && storedMs in 1L..nowMs &&
                nowMs - storedMs <= VALID_MS
        }
}
