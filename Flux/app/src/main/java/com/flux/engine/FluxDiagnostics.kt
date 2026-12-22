package com.flux.engine

import java.util.Locale

/**
 * F3.8 textual diagnostics surface (P16 SS13, P10).
 *
 * Immutable snapshot of the instrumentation gathered in
 * Phases 1–3 (milestones, workers, adaptive decisions,
 * range/tail/storage signals, backoff), rendered as plain
 * text for the pre-Compose UI. Contains no URLs, file paths
 * or secrets by construction: it is safe to export/share.
 * Unavailable milestones (-1) render as "—" (§13: unavailable
 * remains unavailable).
 */
data class FluxDiagnosticsSnapshot(

    val phase: String,
    val targetWorkers: Int,
    val peakWorkers: Int,
    val activeWorkers: Int,
    val productiveWorkers: Int,
    val dominantWorkers: Int,
    val rollbacks: Int,

    val payloadBytes: Long,
    val discardedBytes: Long,
    val rangeRequests: Int,
    val stalls: Int,

    val elapsedMs: Long,
    val probeCompleteMs: Long,
    val firstProductiveMs: Long,
    val eighthActiveMs: Long,
    val halfMs: Long,
    val eightyFiveMs: Long,
    val ninetyFiveMs: Long,

    val backoffRemainingMs: Long,

    val rangeGrants: Int,
    val rangeGrantedBytes: Long,
    val medianGrantBytes: Long,
    val p95GrantBytes: Long,

    val tailProposals: Int,
    val tailAccepted: Int,
    val tailRejected: Int,
    val predictedSavingsSeconds: Double,

    val storageMedianLatencyNs: Long,
    val storageP95LatencyNs: Long,
    val storagePressure: Boolean
)

object FluxDiagnostics {

    fun snapshot(
        metrics: FluxMetrics,
        scheduler: FluxScheduler?,
        dominant: Pair<Int, Double>?
    ): FluxDiagnosticsSnapshot =

        FluxDiagnosticsSnapshot(

            phase = scheduler
                ?.controllerPhase()?.name ?: "BOOT",
            targetWorkers = scheduler?.workerTarget() ?: 0,
            peakWorkers = scheduler?.peakTarget() ?: 0,
            activeWorkers = scheduler?.activeWorkerCount() ?: 0,
            productiveWorkers =
                scheduler?.productiveWorkerCount() ?: 0,
            dominantWorkers = dominant?.first ?: -1,
            rollbacks = scheduler?.rollbacks() ?: 0,

            payloadBytes = metrics.payloadBytes.get(),
            discardedBytes =
                metrics.discardedPayloadBytes.get(),
            rangeRequests = metrics.rangeRequests.get(),
            stalls = metrics.stalls.get(),

            elapsedMs = metrics.elapsed(),
            probeCompleteMs = metrics.probeCompleteMs(),
            firstProductiveMs = metrics.firstProductiveMs(),
            eighthActiveMs = metrics.eighthActiveMs(),
            halfMs = metrics.halfMs(),
            eightyFiveMs = metrics.eightyFiveMs(),
            ninetyFiveMs = metrics.ninetyFiveMs(),

            backoffRemainingMs =
                scheduler?.backoffRemainingMs() ?: 0L,

            rangeGrants = scheduler?.rangeGrantCount() ?: 0,
            rangeGrantedBytes =
                scheduler?.rangeGrantedBytes() ?: 0L,
            medianGrantBytes =
                scheduler?.medianGrantBytes() ?: 0L,
            p95GrantBytes = scheduler?.p95GrantBytes() ?: 0L,

            tailProposals = scheduler?.tailProposals() ?: 0,
            tailAccepted = scheduler?.tailAccepted() ?: 0,
            tailRejected = scheduler?.tailRejected() ?: 0,
            predictedSavingsSeconds =
                scheduler?.tailPredictedSavingsSeconds()
                    ?: 0.0,

            storageMedianLatencyNs =
                scheduler?.storageMedianLatencyNs() ?: 0L,
            storageP95LatencyNs =
                scheduler?.storageP95LatencyNs() ?: 0L,
            storagePressure =
                scheduler?.storagePressureActive() ?: false
        )

    fun render(s: FluxDiagnosticsSnapshot): String {

        fun millis(value: Long): String =
            if (value < 0L) "—" else "${value} ms"

        fun seconds(value: Double): String =
            String.format(Locale.US, "%.2f s", value)

        fun mib(value: Long): String =
            String.format(
                Locale.US,
                "%.2f MiB",
                value / 1_048_576.0
            )

        fun latencyMs(ns: Long): String =
            String.format(Locale.US, "%.2f ms", ns / 1e6)

        return buildString {

            appendLine("FLUX DIAGNOSTICS")
            appendLine("Phase: ${s.phase}")
            appendLine(
                "Backoff remaining: ${s.backoffRemainingMs} ms"
            )
            appendLine()
            appendLine("Workers")
            appendLine("  Target: ${s.targetWorkers}")
            appendLine("  Peak target: ${s.peakWorkers}")
            appendLine("  Active: ${s.activeWorkers}")
            appendLine(
                "  Productive: ${s.productiveWorkers}"
            )
            appendLine(
                "  Dominant: " +
                    if (s.dominantWorkers < 0) "—"
                    else s.dominantWorkers.toString()
            )
            appendLine("  Rollbacks: ${s.rollbacks}")
            appendLine()
            appendLine("Milestones (from start)")
            appendLine(
                "  Elapsed: ${millis(s.elapsedMs)}"
            )
            appendLine(
                "  Probe complete: ${millis(s.probeCompleteMs)}"
            )
            appendLine(
                "  First productive: " +
                    millis(s.firstProductiveMs)
            )
            appendLine(
                "  Eighth active: " +
                    millis(s.eighthActiveMs)
            )
            appendLine("  50%: ${millis(s.halfMs)}")
            appendLine("  85%: ${millis(s.eightyFiveMs)}")
            appendLine("  95%: ${millis(s.ninetyFiveMs)}")
            appendLine()
            appendLine("Payload")
            appendLine("  Read: ${mib(s.payloadBytes)}")
            appendLine(
                "  Discarded: ${mib(s.discardedBytes)}"
            )
            appendLine(
                "  Range requests: ${s.rangeRequests}"
            )
            appendLine("  Stalls: ${s.stalls}")
            appendLine()
            appendLine("Ranges (Range V2)")
            appendLine("  Grants: ${s.rangeGrants}")
            appendLine(
                "  Granted: ${mib(s.rangeGrantedBytes)}"
            )
            appendLine(
                "  Median grant: ${mib(s.medianGrantBytes)}"
            )
            appendLine(
                "  P95 grant: ${mib(s.p95GrantBytes)}"
            )
            appendLine()
            appendLine("Tail planning")
            appendLine(
                "  Proposals: ${s.tailProposals}"
            )
            appendLine("  Accepted: ${s.tailAccepted}")
            appendLine("  Rejected: ${s.tailRejected}")
            appendLine(
                "  Predicted savings: " +
                    seconds(s.predictedSavingsSeconds)
            )
            appendLine()
            appendLine("Storage")
            appendLine(
                "  Median write: " +
                    latencyMs(s.storageMedianLatencyNs)
            )
            appendLine(
                "  P95 write: " +
                    latencyMs(s.storageP95LatencyNs)
            )
            appendLine(
                "  Pressure: " +
                    if (s.storagePressure) "ACTIVE"
                    else "clear"
            )
        }
    }
}
