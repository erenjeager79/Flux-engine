package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1.2 productive-concurrency histogram tests (P09 section 04).
 *
 * Intervals are attributed to the worker count active throughout
 * them. Dominant = greatest WorkerBytes share; learning must
 * never credit requested/peak counts (enforced at the call site
 * via the majority-share rule tested here through share values).
 */
class FluxWorkerHistogramTest {

    @Test
    fun rampAttributionMatchesSpec() {

        val h = FluxWorkerHistogram()
        h.onSample(1, 0L, 0L)
        h.onSample(2, 10L, 100L)
        h.onSample(4, 30L, 300L)
        h.onSample(4, 40L, 1000L)
        h.finish(50L, 1200L)

        assertEquals(
            mapOf(1 to 10L, 2 to 20L, 4 to 20L),
            h.workerTimeMs()
        )
        assertEquals(
            mapOf(1 to 100L, 2 to 200L, 4 to 900L),
            h.workerBytes()
        )

        val dominant = h.dominant()
        assertEquals(4, dominant?.first)
        assertEquals(0.75, dominant?.second ?: -1.0, 1e-12)
    }

    @Test
    fun splitTransferHasNoMajorityDominant() {

        val h = FluxWorkerHistogram()
        h.onSample(2, 0L, 0L)
        h.onSample(2, 10L, 400L)
        h.onSample(4, 20L, 400L)
        h.onSample(8, 30L, 750L)
        h.finish(40L, 1000L)

        val dominant = h.dominant()
        assertEquals(2, dominant?.first)
        // 40% share: below majority -> attribution invalid at
        // the learning call site (no fixed config credited).
        assertEquals(0.40, dominant?.second ?: -1.0, 1e-12)
        assertTrue((dominant?.second ?: 0.0) < 0.50)
    }

    @Test
    fun tieBreaksDeterministicallyToSmallerCount() {

        val h = FluxWorkerHistogram()
        h.onSample(8, 0L, 0L)
        h.onSample(2, 10L, 500L)
        h.finish(20L, 1000L)

        val dominant = h.dominant()
        assertEquals(2, dominant?.first)
        assertEquals(0.50, dominant?.second ?: -1.0, 1e-12)
    }

    @Test
    fun singleWorkerTransferHasFullShare() {

        val h = FluxWorkerHistogram()
        h.onSample(1, 0L, 0L)
        h.onSample(1, 100L, 5000L)
        h.finish(150L, 6000L)

        val dominant = h.dominant()
        assertEquals(1, dominant?.first)
        assertEquals(1.0, dominant?.second ?: -1.0, 1e-12)
    }

    @Test
    fun zeroByteTransferHasNoDominant() {

        val h = FluxWorkerHistogram()
        h.onSample(1, 0L, 0L)
        h.onSample(1, 10L, 0L)
        h.finish(20L, 0L)

        assertTrue(h.sampled)
        assertNull(h.dominant())
    }

    @Test
    fun unsampledHistogramReportsBaselineOnly() {

        val h = FluxWorkerHistogram()
        assertFalse(h.sampled)
        assertNull(h.dominant())

        // First finish establishes baseline; nothing attributed.
        h.finish(10L, 100L)

        assertTrue(h.sampled)
        assertNull(h.dominant())
        assertTrue(h.workerBytes().isEmpty())
    }

    @Test
    fun nonMonotonicClockIsClamped() {

        val h = FluxWorkerHistogram()
        h.onSample(2, 100L, 0L)
        h.onSample(2, 50L, 100L)
        h.finish(60L, 200L)

        assertEquals(mapOf(2 to 10L), h.workerTimeMs())
        assertEquals(mapOf(2 to 200L), h.workerBytes())
    }

    @Test
    fun byteRegressionIsClampedToZero() {

        val h = FluxWorkerHistogram()
        h.onSample(3, 0L, 500L)
        h.onSample(3, 10L, 300L)
        h.finish(20L, 300L)

        assertTrue(h.workerBytes().isEmpty())
        assertNull(h.dominant())
        assertEquals(mapOf(3 to 20L), h.workerTimeMs())
    }

    @Test
    fun zeroWorkerBucketNeverDominates() {

        val h = FluxWorkerHistogram()
        h.onSample(0, 0L, 0L)
        h.onSample(2, 10L, 300L)
        h.finish(20L, 300L)

        assertEquals(mapOf(0 to 300L), h.workerBytes())
        assertNull(h.dominant())
    }
}
