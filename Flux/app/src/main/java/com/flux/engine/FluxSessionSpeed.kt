package com.flux.engine

/**
 * Round 11 speed-glitch fix: session-scoped speed maths.
 *
 * A resumed transfer seeds the engine counter with bytes
 * downloaded in an earlier session. Those covered bytes
 * must never count as this session's throughput: the
 * average divides only bytes fetched since this session
 * started by this session's elapsed time, and the current
 * rate is measured from the last sampled counter value.
 */
object FluxSessionSpeed {

    fun sessionBytes(
        totalDownloaded: Long,
        sessionStartBytes: Long
    ): Long =
        (totalDownloaded - sessionStartBytes).coerceAtLeast(0L)

    fun average(
        totalDownloaded: Long,
        sessionStartBytes: Long,
        elapsedMs: Long
    ): Double =
        sessionBytes(totalDownloaded, sessionStartBytes) *
            1000.0 / elapsedMs.coerceAtLeast(1L)

    fun current(
        downloaded: Long,
        previousBytes: Long,
        deltaMs: Long
    ): Double =
        (downloaded - previousBytes).coerceAtLeast(0L) *
            1000.0 / deltaMs.coerceAtLeast(1L)
}
