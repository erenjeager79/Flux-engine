package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FluxBestStartTest {

    private fun measured(vararg values: Triple<Int, Double, Double>) =
        values.map { (workers, speed, seconds) ->
            FluxWorkerSearch.Measured(workers, speed * 1e6, seconds)
        }

    @Test
    fun theFewestOfTheFastNumbersIsUsed() {

        assertEquals(
            8,
            FluxBestStart.of(
                measured(
                    Triple(4, 24.0, 6.0),
                    Triple(8, 41.0, 20.0),
                    Triple(16, 42.0, 60.0),
                    Triple(32, 42.5, 40.0)
                )
            )
        )
    }

    @Test
    fun aHighNumberMustProveItselfEachTime() {
        assertEquals(
            16,
            FluxBestStart.of(
                measured(Triple(8, 10.0, 20.0), Triple(32, 40.0, 60.0))
            )
        )
    }

    @Test
    fun whatTheServerRefusedIsNotRemembered() {
        assertEquals(
            3,
            FluxBestStart.of(measured(Triple(8, 30.0, 9.0)), 3)
        )
    }

    @Test
    fun shortOrImpossibleMeasurementsSayNothing() {
        assertNull(FluxBestStart.of(emptyList()))
        assertNull(
            FluxBestStart.of(
                measured(
                    Triple(8, 30.0, 4.0),
                    Triple(16, 0.0, 30.0),
                    Triple(4, Double.NaN, 30.0)
                )
            )
        )
    }

    @Test
    fun oldAndDamagedEntriesAreIgnored() {

        val now = 1_800_000_000_000L

        assertEquals(8, FluxBestStart.valid(8, now - 1_000L, now))
        assertNull(
            FluxBestStart.valid(8, now - FluxBestStart.VALID_MS - 1L, now)
        )
        assertNull(FluxBestStart.valid(0, now, now))
        assertNull(FluxBestStart.valid(32, now, now))
        // The clock was set back.
        assertNull(FluxBestStart.valid(8, now + 1L, now))
        assertNull(FluxBestStart.valid(8, 0L, now))
    }
}
