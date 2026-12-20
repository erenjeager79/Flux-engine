package com.flux.engine

/**
 * Productive-concurrency histogram (P09 section 04, task F1.2).
 *
 * The engine samples on every active-worker change. The interval
 * since the previous sample — its duration and the useful bytes
 * committed during it — is attributed to the worker count that
 * was active throughout that interval:
 *
 *   WorkerTime[n]  = sum of duration at n workers
 *   WorkerBytes[n] = sum of useful bytes committed at n workers
 *   DominantProductiveWorkers = n with greatest WorkerBytes share
 *
 * Learning must never credit a requested or peak worker count:
 * attribution is the dominant productive count, and only when
 * that count holds a majority of attributed bytes (see
 * FluxLearning.record / MainActivity dominance threshold).
 *
 * Pure and deterministic: all inputs are supplied by the caller
 * (monotonic elapsed ms + cumulative downloaded bytes), so the
 * class is fully unit-testable without clocks or threads.
 * Non-monotonic inputs are clamped, never negative-attributed.
 */
class FluxWorkerHistogram {

    private var lastCount = 0
    private var lastTimeMs: Long? = null
    private var lastBytes = 0L

    private val timeByCount = HashMap<Int, Long>()
    private val bytesByCount = HashMap<Int, Long>()

    /** True once at least one sample established a baseline. */
    val sampled: Boolean
        get() = lastTimeMs != null

    @Synchronized
    fun onSample(
        activeWorkers: Int,
        nowMs: Long,
        downloadedNow: Long
    ) {

        val previousTime = lastTimeMs

        if (previousTime != null) {

            val duration =
                (nowMs - previousTime).coerceAtLeast(0L)

            if (duration > 0L) {
                timeByCount[lastCount] =
                    (timeByCount[lastCount] ?: 0L) + duration
            }

            val committed =
                (downloadedNow - lastBytes).coerceAtLeast(0L)

            if (committed > 0L) {
                bytesByCount[lastCount] =
                    (bytesByCount[lastCount] ?: 0L) + committed
            }
        }

        lastTimeMs = nowMs
        lastBytes = downloadedNow
        lastCount = activeWorkers.coerceAtLeast(0)
    }

    /** Flushes the final open interval up to [nowMs]. */
    @Synchronized
    fun finish(nowMs: Long, downloadedNow: Long) {
        onSample(lastCount, nowMs, downloadedNow)
    }

    @Synchronized
    fun workerTimeMs(): Map<Int, Long> =
        HashMap(timeByCount)

    @Synchronized
    fun workerBytes(): Map<Int, Long> =
        HashMap(bytesByCount)

    /**
     * Dominant productive workers and their byte share, or null
     * when no useful bytes were attributed to any count >= 1.
     * Ties resolve deterministically to the smaller count.
     */
    @Synchronized
    fun dominant(): Pair<Int, Double>? {

        val total = bytesByCount.values.sum()

        if (total <= 0L) return null

        val best = bytesByCount.entries
            .filter { it.key >= 1 }
            .sortedWith(
                compareByDescending<Map.Entry<Int, Long>> { it.value }
                    .thenBy { it.key }
            )
            .firstOrNull() ?: return null

        return best.key to
            best.value.toDouble() / total.toDouble()
    }
}
