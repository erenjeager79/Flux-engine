package com.flux.engine

import java.util.Locale

/**
 * F5.4 bounded diagnostics history + redacted export
 * (P16 SS13).
 *
 * History is a fixed-capacity ring of captured snapshots:
 * oldest sessions are evicted beyond the cap so memory
 * stays bounded for the process lifetime. Export is built
 * exclusively from [FluxDiagnostics.render] output and
 * numeric session summaries — snapshot fields are metrics
 * and internal phase words only, so URLs, credentials and
 * storage paths have no path into the exported text
 * (redacted by construction, N-09).
 */
data class FluxDiagnosticsSession(

    val capturedEpochMs: Long,

    val snapshot: FluxDiagnosticsSnapshot

)

class FluxDiagnosticsHistory(
    private val capacity: Int = DEFAULT_CAPACITY
) {

    init {
        require(capacity >= 1) {
            "capacity must be >= 1"
        }
    }

    private val sessions = ArrayDeque<FluxDiagnosticsSession>()

    @Synchronized
    fun add(session: FluxDiagnosticsSession) {

        sessions.addLast(session)
        while (sessions.size > capacity) {
            sessions.removeFirst()
        }
    }

    @Synchronized
    fun entries(): List<FluxDiagnosticsSession> =
        sessions.toList()

    @Synchronized
    fun size(): Int = sessions.size

    @Synchronized
    fun clear() {
        sessions.clear()
    }

    companion object {
        const val DEFAULT_CAPACITY = 50
    }
}

object FluxDiagnosticsExporter {

    /**
     * Redacted plain-text export: current session rendered
     * in full, then one bounded summary line per recorded
     * history session (oldest first).
     */
    fun export(
        current: FluxDiagnosticsSnapshot,
        history: List<FluxDiagnosticsSession>
    ): String = buildString {

        appendLine("FLUX DIAGNOSTICS EXPORT (REDACTED)")
        appendLine()
        appendLine(FluxDiagnostics.render(current))
        appendLine()
        appendLine("SESSION HISTORY (${history.size})")

        if (history.isEmpty()) {

            appendLine("  (none recorded)")

        } else {

            for (session in history) {

                val s = session.snapshot
                val payloadMiB = String.format(
                    Locale.US,
                    "%.2f",
                    s.payloadBytes / 1_048_576.0
                )

                appendLine(
                    "  [${session.capturedEpochMs}] " +
                        "${s.phase} " +
                        "payload=${payloadMiB} MiB " +
                        "workers=${s.activeWorkers}/" +
                        "${s.targetWorkers} " +
                        "stalls=${s.stalls}"
                )
            }
        }
    }
}
