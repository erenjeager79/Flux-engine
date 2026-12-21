package com.flux.engine

import com.flux.engine.ui.FluxDiagnosticRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F5.4 bounded history + redacted export + diagnostic
 * rows (P16 SS13): capacity eviction, clear, invalid-cap
 * rejection, unavailable milestones rendered "—", advanced
 * flagging, and export content free of URL/path material
 * by construction.
 */
class FluxDiagnosticsHistoryTest {

    private fun snapshot(
        phase: String = "DOWNLOADING",
        payloadBytes: Long = 1_048_576L,
        probeCompleteMs: Long = 120L,
        dominantWorkers: Int = 4
    ) = FluxDiagnosticsSnapshot(

        phase = phase,
        targetWorkers = 4,
        peakWorkers = 8,
        activeWorkers = 3,
        productiveWorkers = 2,
        dominantWorkers = dominantWorkers,
        rollbacks = 1,
        payloadBytes = payloadBytes,
        discardedBytes = 0L,
        rangeRequests = 7,
        stalls = 2,
        elapsedMs = 5_000L,
        probeCompleteMs = probeCompleteMs,
        firstProductiveMs = 300L,
        eighthActiveMs = -1L,
        halfMs = -1L,
        eightyFiveMs = -1L,
        ninetyFiveMs = -1L,
        backoffRemainingMs = 0L,
        rangeGrants = 9,
        rangeGrantedBytes = 2_048L,
        medianGrantBytes = 512L,
        p95GrantBytes = 1_024L,
        tailProposals = 3,
        tailAccepted = 1,
        tailRejected = 2,
        predictedSavingsSeconds = 0.25,
        storageMedianLatencyNs = 2_000_000L,
        storageP95LatencyNs = 9_000_000L,
        storagePressure = false
    )

    private fun session(epochMs: Long) =
        FluxDiagnosticsSession(epochMs, snapshot())

    @Test
    fun historyEvictsOldestBeyondCapacity() {

        val history = FluxDiagnosticsHistory(capacity = 3)
        for (epoch in 1L..5L) {
            history.add(session(epoch))
        }

        assertEquals(3, history.size())
        assertEquals(
            listOf(3L, 4L, 5L),
            history.entries().map { it.capturedEpochMs }
        )
    }

    @Test
    fun historyClearEmpties() {

        val history = FluxDiagnosticsHistory(capacity = 2)
        history.add(session(1L))
        history.add(session(2L))

        history.clear()

        assertEquals(0, history.size())
        assertTrue(history.entries().isEmpty())
    }

    @Test
    fun historyRejectsInvalidCapacity() {

        assertThrows(IllegalArgumentException::class.java) {
            FluxDiagnosticsHistory(capacity = 0)
        }
    }

    @Test
    fun exporterIncludesCurrentAndBoundedHistory() {

        val history = listOf(session(1_000L), session(2_000L))
        val text = FluxDiagnosticsExporter.export(
            current = snapshot(),
            history = history
        )

        assertTrue(text.contains("FLUX DIAGNOSTICS EXPORT"))
        assertTrue(text.contains("SESSION HISTORY (2)"))
        assertTrue(text.contains("[1000]"))
        assertTrue(text.contains("[2000]"))
        // Redaction smoke check: no URL material.
        assertFalse(text.contains("://"))
        assertFalse(text.contains("http"))
    }

    @Test
    fun exporterHandlesEmptyHistory() {

        val text = FluxDiagnosticsExporter.export(
            current = snapshot(),
            history = emptyList()
        )

        assertTrue(text.contains("SESSION HISTORY (0)"))
        assertTrue(text.contains("(none recorded)"))
    }

    @Test
    fun rowsRenderUnavailableMilestonesAndFlagAdvanced() {

        val rows = FluxDiagnosticRows.from(snapshot())
        val byLabel = rows.associateBy { it.label }

        // Unavailable milestones: honest em dash, never 0.
        assertEquals("—", byLabel["Eighth active"]?.value)
        assertEquals("—", byLabel["50% milestone"]?.value)
        assertEquals("—", byLabel["95% milestone"]?.value)

        // Available milestone renders its real value.
        assertEquals(
            "120 ms",
            byLabel["Probe complete"]?.value
        )

        // Advanced gating: engineering rows flagged,
        // primary rows not.
        assertEquals(
            true,
            byLabel["Probe complete"]?.advanced
        )
        assertEquals(
            false,
            byLabel["Phase"]?.advanced
        )
        assertEquals(
            false,
            byLabel["Payload read"]?.advanced
        )
    }

    @Test
    fun rowsRenderUnavailableDominantWorkers() {

        val rows = FluxDiagnosticRows.from(
            snapshot(dominantWorkers = -1)
        )

        assertEquals(
            "—",
            rows.first { it.label == "Dominant workers" }
                .value
        )
    }
}
