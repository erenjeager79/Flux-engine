package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxIntelligenceTest {

    @Test
    fun coldStartUsesFourWorkersHTTP1() {

        val decision = FluxPolicy.choose(
            emptyList(),
            0,
            0
        )

        assertEquals(1, decision.transport)
        assertEquals(4, decision.workers)
        assertEquals(0, decision.confidence)
    }

    @Test
    fun measuredHTTP1CanWin() {

        val profiles = listOf(
            FluxProfile(
                1,
                4,
                4_770_000.0,
                5,
                0,
                0.0
            ),
            FluxProfile(
                2,
                4,
                2_120_000.0,
                5,
                0,
                1.0
            )
        )

        val decision = FluxPolicy.choose(
            profiles,
            0,
            0
        )

        assertEquals(1, decision.transport)

        assertEquals(4, decision.workers)
    }

    @Test
    fun measuredHTTP2CanWin() {

        val profiles = listOf(
            FluxProfile(
                1, 4,
                2000000.0,
                6, 0, 0.0
            ),
            FluxProfile(
                2, 4,
                6000000.0,
                6, 0, 0.0
            )
        )

        val decision = FluxPolicy.choose(
            profiles,
            0,
            0
        )

        assertEquals(2, decision.transport)
    }

    @Test
    fun singleSampleCannotOverrideColdStart() {

        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    2, 8,
                    99000000.0,
                    1, 0, 0.0
                )
            ),
            0,
            0
        )

        assertEquals(1, result.transport)
        assertEquals(4, result.workers)
    }

    @Test
    fun manualTransportIsRespected() {

        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 4,
                    9000000.0,
                    12, 0, 0.0
                )
            ),
            2,
            0
        )

        assertEquals(2, result.transport)
    }

    @Test
    fun autoCanSelectSixteenLearnedWorkers() {

        // Round 12: Auto previously clamped learned
        // workers to 8. A measured 16-worker profile
        // (samples >= 2, best score) must be selectable.
        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 8, 10_000_000.0, 12, 0, 0.0
                ),
                FluxProfile(
                    1, 16, 20_000_000.0, 12, 0, 0.0
                )
            ),
            0,
            0
        )

        assertEquals(16, result.workers)
    }

    @Test
    fun autoCeilingClampsLearnedWorkers() {

        // Round 12 (F5.3 wiring): the persisted settings
        // ceiling bounds Auto selection even when a
        // 16-worker profile has the best measured score.
        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 16, 20_000_000.0, 12, 0, 0.0
                )
            ),
            0,
            0,
            8
        )

        assertEquals(8, result.workers)
    }

    @Test
    fun manualWorkersAreRespected() {

        val result = FluxPolicy.choose(
            emptyList(),
            1,
            8
        )

        assertEquals(8, result.workers)
    }

    @Test
    fun unreliableConfigurationIsPenalized() {

        val clean = FluxProfile(
            1,
            4,
            4000000.0,
            10,
            0,
            0.0
        )

        val unstable = FluxProfile(
            1,
            8,
            4000000.0,
            10,
            5,
            3.0
        )

        assertTrue(
            FluxPolicy.score(clean) >
                FluxPolicy.score(unstable)
        )
    }

    @Test
    fun milestonesAreRecorded() {

        val metrics = FluxMetrics()

        metrics.progress(50, 100)
        metrics.progress(85, 100)
        metrics.progress(95, 100)

        val result = metrics.report(100)

        assertTrue(
            result.contains("50% reached:")
        )

        assertTrue(
            result.contains("85% reached:")
        )

        assertTrue(
            result.contains("95% reached:")
        )
    }

    @Test
    fun largestStallIsRetained() {

        val metrics = FluxMetrics()

        metrics.recordStall(5000)
        metrics.recordStall(9200)
        metrics.recordStall(6400)

        assertEquals(
            9200L,
            metrics.longestStall.get()
        )

        assertEquals(
            3,
            metrics.stalls.get()
        )
    }

    @Test
    fun cleanWorkerCountIsPreferred() {

        val decision = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 4,
                    4770000.0,
                    4, 0, 0.0
                ),
                FluxProfile(
                    1, 8,
                    3380000.0,
                    4, 0, 0.0
                )
            ),
            0,
            0
        )

        assertEquals(4, decision.workers)
    }
}
