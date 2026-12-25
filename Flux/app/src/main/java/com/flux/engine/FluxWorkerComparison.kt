package com.flux.engine

import java.util.Locale

/**
 * Compares two numbers of connections inside one download, in the
 * order A-B-B-A, so that a steady change of the network affects both
 * equally. Only runs if the user switched it on.
 *
 * Not thread-safe. The scheduler calls it while holding its lock.
 */
class FluxWorkerComparison(
    val low: Int = 8,
    val high: Int = 16,
    private val blockSeconds: Long = 60L
) {

    private val order = listOf(low, high, high, low)

    private var block = -1
    private var blockStarted = 0L
    private var started = 0L

    private val bytes = DoubleArray(order.size)
    private val seconds = DoubleArray(order.size)

    /** Null while the comparison does not decide. */
    var target: Int? = null
        private set

    var result: String? = null
        private set

    private var ended = false

    /** One measured period. [secondsLeft] is the rest of the file. */
    fun window(from: Long, now: Long, rate: Double, secondsLeft: Double) {

        if (ended) return

        if (started == 0L) started = now

        if (block < 0) {

            // After the start, and only if most of it stays useful.
            if (
                now - started < START_AFTER ||
                secondsLeft < blockSeconds * order.size * 1.5
            ) return

            next(now)
            return
        }

        // The first seconds belong to the change itself.
        if (from >= blockStarted + SETTLE) {
            val length = (now - from) / 1e9
            bytes[block] += rate * length
            seconds[block] += length
        }

        if (now - blockStarted >= blockSeconds * 1_000_000_000L) next(now)
    }

    /** A refusal or another network makes the comparison unfair. */
    fun abort(reason: String) {

        if (ended || block < 0) return

        ended = true
        target = null
        result = "stopped: $reason"
    }

    private fun next(now: Long) {

        block++
        blockStarted = now

        if (block < order.size) {
            target = order[block]
            return
        }

        ended = true
        target = null

        val speeds = order.indices.map { bytes[it] / seconds[it] / 1e6 }

        result = String.format(
            Locale.US,
            "%d connections %.1f and %.1f MB/s, " +
                "%d connections %.1f and %.1f MB/s",
            low, speeds[0], speeds[3], high, speeds[1], speeds[2]
        )
    }

    private companion object {
        const val START_AFTER = 30_000_000_000L
        const val SETTLE = 12_000_000_000L
    }
}
