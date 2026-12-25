package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call

data class FluxDecision(
    val transport: Int,
    val workers: Int,
    val reason: String,
    val confidence: Int
)

data class FluxProfile(
    val transport: Int,
    val workers: Int,
    val speed: Double,
    val samples: Int,
    val failures: Int,
    val retries: Double
)

object FluxPolicy {

    fun score(profile: FluxProfile): Double {

        if (
            !profile.speed.isFinite() ||
            !profile.retries.isFinite() ||
            profile.retries < 0.0 ||
            profile.speed <= 0.0 ||
            profile.samples <= 0
        ) {
            return 0.0
        }

        val success =
            (profile.samples + 2.0) /
            (profile.samples + profile.failures + 2.0)

        val retryPenalty =
            1.0 / (1.0 + profile.retries * 0.12)

        val confidence =
            0.75 + 0.25 *
            (profile.samples / 5.0)
                .coerceAtMost(1.0)

        return profile.speed *
            success *
            retryPenalty *
            confidence
    }

    fun choose(
        profiles: List<FluxProfile>,
        requestedTransport: Int,
        requestedWorkers: Int,
        // Round 12 (F5.3 wiring): persisted settings
        // ceiling for Auto selection (SS11 ceiling
        // semantics). Default preserves every existing
        // call site and test.
        maximumAutoWorkers: Int = 16
    ): FluxDecision {

        val allowed = profiles.filter {

            val transportAllowed =
                requestedTransport == 0 ||
                requestedTransport == it.transport

            val workersAllowed =
                requestedWorkers == 0 ||
                requestedWorkers == it.workers

            transportAllowed &&
                workersAllowed &&
                it.samples >= 2 &&
                it.speed > 0.0
        }

        val selected =
            allowed.maxByOrNull { score(it) }

        if (selected != null) {

            val confidence =
                (
                    selected.samples * 100.0 /
                    (
                        selected.samples +
                        selected.failures + 3
                    )
                ).toInt().coerceIn(0, 100)

            return FluxDecision(
                selected.transport,
                if (requestedWorkers == 0) {
                    // Round 12: was coerceIn(1, 8) — Auto
                    // could never start above 8 workers
                    // even with a measured 16-worker
                    // profile. Aligned with the settings
                    // ceiling default (maximumAutoWorkers
                    // = 16).
                    selected.workers.coerceIn(
                        1,
                        maximumAutoWorkers.coerceIn(1, 16)
                    )
                } else {
                    requestedWorkers
                },
                "Measured host performance",
                confidence
            )
        }

        val transport = when (requestedTransport) {
            1 -> 1
            2 -> 2
            else -> 1
        }

        val workers = if (requestedWorkers == 0) {
            4
        } else {
            requestedWorkers
        }

        return FluxDecision(
            transport,
            workers,
            if (requestedTransport == 0) {
                "Cold start: HTTP/1.1 Balanced"
            } else {
                "Manual transport selection"
            },
            0
        )
    }
}

class FluxMetrics(
    // F1.4: single monotonic origin for all metrics timing.
    // Injectable for deterministic tests; production default is
    // the monotonic nanoTime source. No wall-clock durations.
    private val nanoTime: () -> Long = { System.nanoTime() }
) {

    private val started = nanoTime()

    val rangeRequests = AtomicInteger(0)
    val stalls = AtomicInteger(0)
    val rescued = AtomicInteger(0)

    val payloadBytes = AtomicLong(0L)

    // F3.5 (P06 SS10/SS14): payload read from the wire but not
    // written because lease ownership was shortened (tail
    // split) between read and reservation. Useful bytes are
    // payloadBytes - discardedPayloadBytes.
    val discardedPayloadBytes = AtomicLong(0L)

    val longestStall = AtomicLong(0L)

    private val half = AtomicLong(-1)
    private val eightyFive = AtomicLong(-1)
    private val ninetyFive = AtomicLong(-1)

    private val actualPeak = AtomicInteger(0)

    // F2.4 startup critical-path trace (P03 SS02, gate N-15):
    // elapsed ms from metrics origin to three milestones.
    // -1 means the milestone never happened (e.g. single-stream
    // transfers never reach the parallel milestones); P03:
    // unavailable milestones remain unavailable.
    private val probeComplete = AtomicLong(-1)
    private val firstProductive = AtomicLong(-1)
    private val eighthActive = AtomicLong(-1)

    fun markProbeComplete() {
        probeComplete.compareAndSet(-1, elapsed())
    }

    fun markFirstProductive() {
        firstProductive.compareAndSet(-1, elapsed())
    }

    fun markEighthActive() {
        eighthActive.compareAndSet(-1, elapsed())
    }

    private val complete = AtomicLong(-1)

    /** When the last byte was stored, or -1. */
    fun completeMs(): Long = complete.get()

    fun halfMs(): Long = half.get()

    fun eightyFiveMs(): Long = eightyFive.get()

    fun ninetyFiveMs(): Long = ninetyFive.get()

    fun probeCompleteMs(): Long = probeComplete.get()

    fun firstProductiveMs(): Long = firstProductive.get()

    fun eighthActiveMs(): Long = eighthActive.get()

    fun elapsed(): Long {
        return (nanoTime() - started) /
            1_000_000L
    }

    fun observeWorkers(count: Int) {

        while (true) {

            val old = actualPeak.get()

            if (old >= count) return

            if (
                actualPeak.compareAndSet(old, count)
            ) return
        }
    }

    fun progress(done: Long, total: Long) {

        if (total <= 0) return

        val fraction =
            done.toDouble() / total.toDouble()

        val now = elapsed()

        if (fraction >= 0.50) {
            half.compareAndSet(-1, now)
        }

        if (fraction >= 0.85) {
            eightyFive.compareAndSet(-1, now)
        }

        if (fraction >= 0.95) {
            ninetyFive.compareAndSet(-1, now)
        }

        if (done >= total) complete.compareAndSet(-1, now)
    }

    /**
     * F1.5: discards milestone evidence from an abandoned
     * attempt (e.g. range-rejected fallback to single-stream).
     * Stale milestones must never contaminate the fallback
     * attempt's measurements; later progress re-records them.
     */
    fun discardMilestones() {
        complete.set(-1)
        half.set(-1)
        eightyFive.set(-1)
        ninetyFive.set(-1)
        // F2.4: startup trace is attempt-scoped identically.
        probeComplete.set(-1)
        firstProductive.set(-1)
        eighthActive.set(-1)
    }

    fun recordStall(duration: Long) {

        stalls.incrementAndGet()

        while (true) {

            val old = longestStall.get()

            if (old >= duration) return

            if (
                longestStall.compareAndSet(
                    old,
                    duration
                )
            ) return
        }
    }

    private fun duration(value: Long): String {

        return if (value < 0L) {
            "--"
        } else {
            "$value ms"
        }
    }

    fun report(
        usefulBytes: Long
    ): String {

        // F1.4: milestones and total share this metrics origin.
        // (Previously a caller-supplied transferMs from a
        // different clock origin was subtracted from them.)
        val transferMs = elapsed()

        val p85 = eightyFive.get()
        val p95 = ninetyFive.get()

        val final15 = if (p85 >= 0) {
            (transferMs - p85).coerceAtLeast(0)
        } else {
            -1
        }

        val final5 = if (p95 >= 0) {
            (transferMs - p95).coerceAtLeast(0)
        } else {
            -1
        }

        val extra =
            (payloadBytes.get() - usefulBytes)
                .coerceAtLeast(0L)

        return "Peak active calls: ${actualPeak.get()}" +
            "\nRange requests: ${rangeRequests.get()}" +
            "\nPayload bytes read: ${payloadBytes.get()}" +
            "\nExcess payload read: $extra" +
            "\n50% reached: ${duration(half.get())}" +
            "\n85% reached: ${duration(p85)}" +
            "\n95% reached: ${duration(p95)}" +
            "\nFinal 15%: ${duration(final15)}" +
            "\nFinal 5%: ${duration(final5)}" +
            "\nDetected stalls: ${stalls.get()}" +
            "\nLongest stall: ${longestStall.get()} ms" +
            "\nSlow connections replaced: ${rescued.get()}"
    }
}

class FluxWatchdog(
    private val metrics: FluxMetrics,
    private val nanoTime: () -> Long = {
        System.nanoTime()
    }
) {

    private class Entry(
        initialTime: Long
    ) {

        @Volatile
        var lastProgress = initialTime

        @Volatile
        var closed = false

        var reported = false
    }

    private val entries =
        ConcurrentHashMap<Call, Entry>()

    fun register(call: Call) {

        entries[call] = Entry(nanoTime())
    }

    fun progress(call: Call) {

        val entry = entries[call] ?: return

        synchronized(entry) {

            if (!entry.closed) {

                entry.lastProgress = nanoTime()

                entry.reported = false
            }
        }
    }

    fun remove(call: Call) {

        val entry = entries.remove(call) ?: return

        synchronized(entry) {
            entry.closed = true
        }
    }

    private fun observeLongest(duration: Long) {

        while (true) {

            val old = metrics.longestStall.get()

            if (old >= duration) return

            if (
                metrics.longestStall.compareAndSet(
                    old,
                    duration
                )
            ) return
        }
    }

    fun inspect(
        done: Long,
        total: Long
    ) {

        if (entries.isEmpty()) return

        val now = nanoTime()

        val peersMoving = entries.entries.any {

            !it.value.closed &&
                !it.key.isCanceled() &&
                now - it.value.lastProgress <
                    1_500_000_000L
        }

        val tail =
            total > 0L &&
                done.toDouble() /
                total.toDouble() >= 0.85

        val threshold = when {

            tail && peersMoving -> 6_000L

            tail -> 10_000L

            peersMoving -> 9_000L

            else -> 18_000L
        }

        for ((call, entry) in entries) {

            synchronized(entry) {

                if (
                    entry.closed ||
                    call.isCanceled()
                ) {
                    return@synchronized
                }

                val age = (
                    (now - entry.lastProgress)
                        .coerceAtLeast(0L)
                ) / 1_000_000L

                if (age >= threshold) {

                    if (!entry.reported) {

                        entry.reported = true

                        metrics.recordStall(age)

                    } else {

                        observeLongest(age)
                    }
                }
            }
        }
    }
}
