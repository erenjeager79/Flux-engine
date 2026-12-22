package com.flux.engine.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flux.engine.FluxDiagnosticsSnapshot
import com.flux.engine.ui.theme.FluxPalette
import java.util.Locale

/**
 * F5.4 diagnostics screen (P16 SS13) from real
 * instrumentation only ([FluxDiagnosticsSnapshot], F3.8):
 * every row is a measured field; unavailable milestones
 * render "—" exactly as the text renderer does. Advanced
 * rows stay behind an explicit expander so ordinary usage
 * never requires network-engineering knowledge.
 */
data class FluxDiagnosticRow(

    val label: String,

    val value: String,

    val advanced: Boolean

)

object FluxDiagnosticRows {

    fun from(snapshot: FluxDiagnosticsSnapshot):
        List<FluxDiagnosticRow> {

        fun millis(value: Long): String =
            if (value < 0L) "—" else "$value ms"

        fun mib(value: Long): String = String.format(
            Locale.US, "%.2f MiB", value / 1_048_576.0
        )

        fun latencyMs(ns: Long): String = String.format(
            Locale.US, "%.2f ms", ns / 1e6
        )

        fun row(
            label: String,
            value: String,
            advanced: Boolean = false
        ) = FluxDiagnosticRow(label, value, advanced)

        return listOf(

            row("Phase", snapshot.phase),
            row(
                "Target workers",
                snapshot.targetWorkers.toString()
            ),
            row(
                "Active workers",
                snapshot.activeWorkers.toString()
            ),
            row(
                "Productive workers",
                snapshot.productiveWorkers.toString()
            ),
            row("Payload read", mib(snapshot.payloadBytes)),
            row("Discarded", mib(snapshot.discardedBytes)),
            row(
                "Range requests",
                snapshot.rangeRequests.toString()
            ),
            row("Stalls", snapshot.stalls.toString()),
            row("Elapsed", millis(snapshot.elapsedMs)),
            row(
                "Backoff remaining",
                "${snapshot.backoffRemainingMs} ms"
            ),
            row(
                "Storage pressure",
                if (snapshot.storagePressure) {
                    "Active"
                } else {
                    "None"
                }
            ),

            // Advanced engineering detail (SS13 expander).
            row(
                "Peak target workers",
                snapshot.peakWorkers.toString(),
                advanced = true
            ),
            row(
                "Dominant workers",
                if (snapshot.dominantWorkers < 0) {
                    "—"
                } else {
                    snapshot.dominantWorkers.toString()
                },
                advanced = true
            ),
            row(
                "Rollbacks",
                snapshot.rollbacks.toString(),
                advanced = true
            ),
            row(
                "Probe complete",
                millis(snapshot.probeCompleteMs),
                advanced = true
            ),
            row(
                "First productive",
                millis(snapshot.firstProductiveMs),
                advanced = true
            ),
            row(
                "Eighth active",
                millis(snapshot.eighthActiveMs),
                advanced = true
            ),
            row(
                "50% milestone",
                millis(snapshot.halfMs),
                advanced = true
            ),
            row(
                "85% milestone",
                millis(snapshot.eightyFiveMs),
                advanced = true
            ),
            row(
                "95% milestone",
                millis(snapshot.ninetyFiveMs),
                advanced = true
            ),
            row(
                "Range grants",
                snapshot.rangeGrants.toString(),
                advanced = true
            ),
            row(
                "Granted bytes",
                mib(snapshot.rangeGrantedBytes),
                advanced = true
            ),
            row(
                "Median grant",
                mib(snapshot.medianGrantBytes),
                advanced = true
            ),
            row(
                "P95 grant",
                mib(snapshot.p95GrantBytes),
                advanced = true
            ),
            row(
                "Tail proposals",
                snapshot.tailProposals.toString(),
                advanced = true
            ),
            row(
                "Tail accepted",
                snapshot.tailAccepted.toString(),
                advanced = true
            ),
            row(
                "Tail rejected",
                snapshot.tailRejected.toString(),
                advanced = true
            ),
            row(
                "Median write latency",
                latencyMs(snapshot.storageMedianLatencyNs),
                advanced = true
            ),
            row(
                "P95 write latency",
                latencyMs(snapshot.storageP95LatencyNs),
                advanced = true
            )
        )
    }
}

@Composable
fun FluxDiagnosticsScreen(

    snapshot: FluxDiagnosticsSnapshot,

    historySize: Int,

    onExport: () -> Unit,

    onClearHistory: () -> Unit,

    modifier: Modifier = Modifier

) {

    var expanded by remember { mutableStateOf(false) }

    val rows = remember(snapshot) {
        FluxDiagnosticRows.from(snapshot)
    }

    val visible = rows.filter {
        !it.advanced || expanded
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        Text(
            text = "Diagnostics",
            color = FluxPalette.Text
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement =
                Arrangement.spacedBy(4.dp)
        ) {

            items(
                items = visible,
                key = { row -> row.label }
            ) { row ->

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement =
                        Arrangement.SpaceBetween
                ) {

                    Text(
                        text = row.label,
                        color = FluxPalette.SecondaryText
                    )

                    Text(
                        text = row.value,
                        color = FluxPalette.Text
                    )
                }
            }
        }

        TextButton(
            onClick = { expanded = !expanded }
        ) {
            Text(
                if (expanded) {
                    "Hide advanced details"
                } else {
                    "Show advanced details"
                }
            )
        }

        Row(
            horizontalArrangement =
                Arrangement.spacedBy(8.dp)
        ) {

            Button(onClick = onExport) {
                Text("Export redacted diagnostics")
            }

            TextButton(
                onClick = onClearHistory,
                enabled = historySize > 0
            ) {
                Text("Clear history")
            }
        }

        Text(
            text = "Recorded sessions: $historySize",
            color = FluxPalette.SecondaryText
        )
    }
}
