package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 11 owner screenshot: a resumed 46 GB transfer
 * showed Average 106.50 MB/s and Peak 3740.24 MB/s while
 * the live rate agreed with the system meter (~51-53
 * MB/s). Covered bytes from the earlier session were
 * being charged to this session. These tests pin the
 * session-scoped arithmetic.
 */
class FluxSessionSpeedTest {

    private val mb = 1_000_000L

    @Test
    fun resumedCoveredBytesDoNotInflateAverage() {
        // Screenshot shape: 3277 MB already covered when
        // this session began, only seconds elapsed since.
        val covered = 3277L * mb
        val done = covered + 51L * mb
        val avg = FluxSessionSpeed.average(
            done, covered, 1_000L
        )
        assertEquals(51.0 * mb, avg, 1.0)
        assertTrue(avg < 200.0 * mb)
    }

    @Test
    fun baselineJumpProducesZeroCurrentRate() {
        // The one-time engine-counter jump to the covered
        // baseline (consumed by the monitor) must read as
        // zero current speed, never a multi-GB/s spike.
        val covered = 3277L * mb
        val current = FluxSessionSpeed.current(
            covered, covered, 16L
        )
        assertEquals(0.0, current, 0.0)
    }

    @Test
    fun freshDownloadAverageMatchesTotal() {
        val avg = FluxSessionSpeed.average(
            100L * mb, 0L, 2_000L
        )
        assertEquals(50.0 * mb, avg, 1.0)
        assertEquals(
            100L * mb,
            FluxSessionSpeed.sessionBytes(100L * mb, 0L)
        )
    }

    @Test
    fun sessionBytesNeverNegative() {
        assertEquals(
            0L,
            FluxSessionSpeed.sessionBytes(10L, 99L)
        )
        assertEquals(
            0.0,
            FluxSessionSpeed.current(10L, 99L, 100L),
            0.0
        )
    }
}
