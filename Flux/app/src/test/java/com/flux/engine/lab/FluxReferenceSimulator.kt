package com.flux.engine.lab

import kotlin.math.min

/**
 * F2.1 deterministic reference simulator (P11 section 04, L1).
 *
 * Test-source only: the lab never ships in the APK. Virtual
 * monotonic clock (event-stepped, no Thread.sleep), bounded
 * event budget, fully deterministic for a given scenario.
 *
 * Adopted from the P11 reference after independent review of
 * its arithmetic (fair-share rates, next-ready jumps, epsilon
 * snapping, precision/budget guards). Known limitations, kept
 * verbatim from P11: assumes fair shared aggregate capacity and
 * stable independent worker limits; simplifies connection
 * reuse; does not model congestion dynamics, packet loss,
 * publication, or real throughput; completedBytes is NOT
 * verified real-file integrity. Seeded stochastic layers are
 * built on this core by F2.3 property tests.
 */
data class FluxLabScenario(
    val fileBytes: Long,
    val networkBytesPerSecond: Double,
    val perWorkerBytesPerSecond: Double,
    val storageBytesPerSecond: Double,
    val requestLatencySeconds: Double,
    val initialConnectionSeconds: Double,
    val rangeBytes: Long,
    val workers: Int
) {
    init {
        require(fileBytes >= 0L)
        require(networkBytesPerSecond.isFinite())
        require(networkBytesPerSecond > 0.0)
        require(perWorkerBytesPerSecond.isFinite())
        require(perWorkerBytesPerSecond > 0.0)
        require(storageBytesPerSecond.isFinite())
        require(storageBytesPerSecond > 0.0)
        require(requestLatencySeconds.isFinite())
        require(requestLatencySeconds >= 0.0)
        require(initialConnectionSeconds.isFinite())
        require(initialConnectionSeconds >= 0.0)
        require(rangeBytes > 0L)
        require(workers in 1..64)
    }
}

data class FluxLabResult(
    val elapsedSeconds: Double,
    val completedBytes: Long,
    val requests: Long,
    val usefulBytesPerSecond: Double
)

object FluxReferenceSimulator {

    private class Worker {
        var remaining = 0.0
        var readyAt = 0.0
        var connected = false
    }

    fun run(scenario: FluxLabScenario): FluxLabResult {

        val s = scenario

        if (s.fileBytes == 0L) {
            return FluxLabResult(0.0, 0L, 0L, 0.0)
        }

        val workers = Array(s.workers) { Worker() }

        var unassigned = s.fileBytes
        var now = 0.0
        var requests = 0L
        var iterations = 0L

        while (true) {

            iterations++

            check(iterations <= 10_000_000L) {
                "Simulation event budget exhausted"
            }

            for (worker in workers) {

                if (worker.remaining <= 0.0 && unassigned > 0L) {

                    val bytes = min(unassigned, s.rangeBytes)

                    unassigned -= bytes

                    worker.remaining = bytes.toDouble()

                    val startup =
                        if (worker.connected) {
                            0.0
                        } else {
                            s.initialConnectionSeconds
                        }

                    worker.readyAt =
                        now + startup + s.requestLatencySeconds

                    worker.connected = true

                    requests++
                }
            }

            if (
                unassigned == 0L &&
                workers.all { it.remaining <= 0.0 }
            ) {
                break
            }

            var productive = 0

            for (worker in workers) {
                if (worker.remaining > 0.0 && worker.readyAt <= now) {
                    productive++
                }
            }

            var nextReady = Double.POSITIVE_INFINITY

            for (worker in workers) {
                if (worker.remaining > 0.0 && worker.readyAt > now) {
                    nextReady = min(nextReady, worker.readyAt)
                }
            }

            if (productive == 0) {

                check(nextReady.isFinite())

                now = nextReady

                continue
            }

            val aggregateCapacity = min(
                s.networkBytesPerSecond,
                s.storageBytesPerSecond
            )

            val rate = min(
                s.perWorkerBytesPerSecond,
                aggregateCapacity / productive
            )

            check(rate.isFinite() && rate > 0.0)

            var duration = nextReady - now

            for (worker in workers) {

                if (
                    worker.remaining > 0.0 &&
                    worker.readyAt <= now
                ) {

                    duration = min(
                        duration,
                        worker.remaining / rate
                    )
                }
            }

            check(duration.isFinite() && duration > 0.0)

            for (worker in workers) {

                if (
                    worker.remaining > 0.0 &&
                    worker.readyAt <= now
                ) {

                    val used = duration * rate

                    worker.remaining =
                        maxOf(0.0, worker.remaining - used)

                    if (worker.remaining < 0.000001) {
                        worker.remaining = 0.0
                    }
                }
            }

            val advanced = now + duration

            check(advanced > now) {
                "Simulation clock lost precision"
            }

            now = advanced
        }

        return FluxLabResult(
            elapsedSeconds = now,
            completedBytes = s.fileBytes,
            requests = requests,
            usefulBytesPerSecond =
                s.fileBytes.toDouble() / now
        )
    }
}
