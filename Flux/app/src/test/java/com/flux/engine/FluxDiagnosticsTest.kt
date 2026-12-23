package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.8 diagnostics surface (P16 SS13): snapshot completeness,
 * unavailable-milestone rendering, phase/worker/backoff/
 * decision/storage exposure, and export redaction.
 */
class FluxDiagnosticsTest {

    private companion object {
        const val MIB = 1024L * 1024L
    }

    @Test
    fun rendersAllSectionsWithLiveValues() {

        val metricsClock = AtomicLong(0L)
        val metrics = FluxMetrics(metricsClock::get)
        metricsClock.set(5_000_000L)
        metrics.progress(600L, 1000L)
        metrics.payloadBytes.addAndGet(2L * MIB)
        metrics.discardedPayloadBytes.addAndGet(2048L)
        metrics.rangeRequests.incrementAndGet()

        val clock = AtomicLong(0L)
        val scheduler = FluxScheduler(
            0L,
            512L * MIB,
            4,
            16,
            false,
            clock::get,
            storageGate = true
        )
        requireNotNull(scheduler.acquire(0))
        repeat(8) {
            scheduler.storageWriteSample(100_000_000L, 4096)
        }

        val text = FluxDiagnostics.render(
            FluxDiagnostics.snapshot(
                metrics, scheduler, 6 to 0.75
            )
        )

        assertTrue(text.contains("FLUX DIAGNOSTICS"))
        assertTrue(text.contains("Phase: PRESSURE"))
        assertTrue(text.contains("Workers"))
        assertTrue(text.contains("Target: 4"))
        assertTrue(text.contains("Active: 1"))
        assertTrue(text.contains("Dominant: 6"))
        assertTrue(text.contains("50%: 5 ms"))
        assertTrue(text.contains("85%: —"))
        assertTrue(text.contains("Discarded:"))
        assertTrue(text.contains("Range requests: 1"))
        assertTrue(text.contains("Ranges (Range V2)"))
        assertTrue(text.contains("Tail planning"))
        assertTrue(text.contains("Storage"))
        assertTrue(text.contains("Pressure: ACTIVE"))
        assertTrue(text.contains("100.00 ms"))
    }

    @Test
    fun unavailableMilestonesRenderAsDash() {

        val metrics = FluxMetrics()

        val snapshot = FluxDiagnostics.snapshot(
            metrics, null, null
        )
        val text = FluxDiagnostics.render(snapshot)

        assertEquals("BOOT", snapshot.phase)
        assertEquals(-1, snapshot.dominantWorkers)
        assertTrue(text.contains("Probe complete: —"))
        assertTrue(text.contains("First productive: —"))
        assertTrue(text.contains("Dominant: —"))
        assertTrue(text.contains("Backoff remaining: 0 ms"))
        assertTrue(text.contains("Pressure: clear"))
    }

    @Test
    fun engineDiagnosticsTextContainsNoSecrets() {

        val engine = FluxEngine(OkHttpClient())

        val text = engine.diagnosticsText()

        assertTrue(text.contains("FLUX DIAGNOSTICS"))
        assertTrue(text.contains("Phase: BOOT"))
        assertFalse(text.contains("http"))
        assertFalse(text.contains("://"))
        assertFalse(text.contains("/data/"))
        assertFalse(text.contains("/storage/"))
    }
}
