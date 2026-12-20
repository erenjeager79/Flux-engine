package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F3.3: discovery ladder (P04 SS07) and noise (SS05). */
class FluxAdaptiveModelsTest {

    private companion object {
        const val MIB = 1_048_576L
    }

    @Test
    fun discoveryLadderClimbsBoundedCandidates() {
        assertEquals(
            2,
            FluxDiscoveryPlanner.nextCandidate(1, 16, 512 * MIB)
        )
        assertEquals(
            4,
            FluxDiscoveryPlanner.nextCandidate(2, 16, 512 * MIB)
        )
        assertEquals(
            8,
            FluxDiscoveryPlanner.nextCandidate(4, 16, 512 * MIB)
        )
        assertEquals(
            12,
            FluxDiscoveryPlanner.nextCandidate(8, 16, 512 * MIB)
        )
        assertEquals(
            16,
            FluxDiscoveryPlanner.nextCandidate(12, 16, 512 * MIB)
        )
        assertEquals(
            16,
            FluxDiscoveryPlanner.nextCandidate(16, 16, 512 * MIB)
        )
    }

    @Test
    fun discoveryRespectsAllowedMaximumAndWorkLimit() {
        // Allowed maximum caps the ladder step.
        assertEquals(
            3,
            FluxDiscoveryPlanner.nextCandidate(2, 3, 512 * MIB)
        )
        // Less than 2 MiB of work left: no new candidate.
        assertEquals(
            4,
            FluxDiscoveryPlanner.nextCandidate(4, 16, MIB)
        )
        // 6 MiB left allows at most 6 workers of 1 MiB each.
        assertEquals(
            6,
            FluxDiscoveryPlanner.nextCandidate(4, 16, 6 * MIB)
        )
    }

    @Test
    fun noiseIsZeroForConstantOrSparseSamples() {
        assertEquals(
            0.0,
            FluxNoise.relativeNoise(
                listOf(10.0, 10.0, 10.0, 10.0, 10.0)
            ),
            1e-9
        )
        assertEquals(
            0.0,
            FluxNoise.relativeNoise(listOf(10.0, 20.0)),
            1e-9
        )
    }

    @Test
    fun noiseDetectsAlternatingRates() {
        val noise = FluxNoise.relativeNoise(
            listOf(10.0, 20.0, 10.0, 20.0, 10.0, 20.0)
        )
        // median 15, MAD 5 -> 1.4826 * 5 / 15 ~= 0.494
        assertTrue(noise > 0.4 && noise < 0.6)
    }
}
