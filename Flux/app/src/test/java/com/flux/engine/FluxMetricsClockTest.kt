package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1.4 single-origin monotonic clock tests.
 *
 * FluxMetrics timing derives from one injected nanoTime origin;
 * milestones stay unavailable ("--") until actually reached, and
 * report() totals share the metrics origin (no foreign-clock
 * subtraction).
 */
class FluxMetricsClockTest {

    private class FakeClock {
        var nowNs = 0L
        fun advanceMs(ms: Long) {
            nowNs += ms * 1_000_000L
        }
    }

    @Test
    fun elapsedUsesInjectedClock() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        assertEquals(0L, metrics.elapsed())

        clock.advanceMs(5)
        assertEquals(5L, metrics.elapsed())

        clock.advanceMs(95)
        assertEquals(100L, metrics.elapsed())
    }

    @Test
    fun milestonesStayUnavailableUntilReached() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        val report = metrics.report(0L)

        assertTrue(report.contains("50% reached: --"))
        assertTrue(report.contains("85% reached: --"))
        assertTrue(report.contains("95% reached: --"))
        assertTrue(report.contains("Final 15%: --"))
        assertTrue(report.contains("Final 5%: --"))
    }

    @Test
    fun milestoneRecordedInMetricsOrigin() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(42)
        metrics.progress(50, 100)

        assertTrue(
            metrics.report(50L).contains("50% reached: 42 ms")
        )
    }

    @Test
    fun finalFifteenComputedInSameOrigin() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(100)
        metrics.progress(85, 100)

        clock.advanceMs(60)
        val report = metrics.report(85L)

        assertTrue(report.contains("Final 15%: 60 ms"))
        // 95% never reached: stays unavailable, not invented.
        assertTrue(report.contains("Final 5%: --"))
    }

    @Test
    fun discardClearsStaleMilestones() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(30)
        metrics.progress(95, 100)
        assertTrue(
            metrics.report(95L).contains("50% reached: 30 ms")
        )

        // F1.5: fallback abandons the attempt; its milestones
        // must not contaminate the new attempt's evidence.
        metrics.discardMilestones()

        val report = metrics.report(95L)
        assertTrue(report.contains("50% reached: --"))
        assertTrue(report.contains("85% reached: --"))
        assertTrue(report.contains("95% reached: --"))
    }

    @Test
    fun milestonesReRecordAfterDiscard() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(30)
        metrics.progress(60, 100)
        metrics.discardMilestones()

        clock.advanceMs(70)
        metrics.progress(50, 100)

        // Reaches 50% again at 100 ms in the new attempt.
        assertTrue(
            metrics.report(50L).contains("50% reached: 100 ms")
        )
    }

    @Test
    fun finalFiveComputedInSameOrigin() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(200)
        metrics.progress(95, 100)

        clock.advanceMs(25)
        val report = metrics.report(95L)

        assertTrue(report.contains("95% reached: 200 ms"))
        assertTrue(report.contains("Final 5%: 25 ms"))
    }

    @Test
    fun startupMarkersStampFirstCrossingOnly() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        assertEquals(-1L, metrics.probeCompleteMs())
        assertEquals(-1L, metrics.firstProductiveMs())
        assertEquals(-1L, metrics.eighthActiveMs())

        clock.advanceMs(40)
        metrics.markProbeComplete()

        clock.advanceMs(10)
        metrics.markFirstProductive()

        clock.advanceMs(30)
        metrics.markEighthActive()

        // Later marks must not move stamped milestones.
        clock.advanceMs(500)
        metrics.markProbeComplete()
        metrics.markFirstProductive()
        metrics.markEighthActive()

        assertEquals(40L, metrics.probeCompleteMs())
        assertEquals(50L, metrics.firstProductiveMs())
        assertEquals(80L, metrics.eighthActiveMs())
    }

    @Test
    fun discardMilestonesResetsStartupTrace() {

        val clock = FakeClock()
        val metrics = FluxMetrics { clock.nowNs }

        clock.advanceMs(10)
        metrics.markProbeComplete()
        metrics.markFirstProductive()
        metrics.markEighthActive()

        metrics.discardMilestones()

        assertEquals(-1L, metrics.probeCompleteMs())
        assertEquals(-1L, metrics.firstProductiveMs())
        assertEquals(-1L, metrics.eighthActiveMs())

        // A later fallback attempt may stamp fresh values.
        clock.advanceMs(5)
        metrics.markProbeComplete()
        assertEquals(15L, metrics.probeCompleteMs())
    }
}
