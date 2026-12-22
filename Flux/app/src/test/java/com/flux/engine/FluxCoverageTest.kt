package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** P13 SS07 reference coverage tests, transcribed. */
class FluxCoverageTest {

    @Test
    fun detectsMiddleGap() {
        val ranges = listOf(
            FluxCoverageInterval(0L, 10L),
            FluxCoverageInterval(20L, 30L)
        )
        assertEquals(
            listOf(FluxCoverageInterval(10L, 20L)),
            FluxCoverage.missing(30L, ranges)
        )
    }

    @Test
    fun adjacentIntervalsMerge() {
        val result = FluxCoverage.normalize(
            listOf(
                FluxCoverageInterval(10L, 20L),
                FluxCoverageInterval(0L, 10L)
            )
        )
        assertEquals(
            listOf(FluxCoverageInterval(0L, 20L)),
            result
        )
    }

    @Test
    fun duplicateBytesCannotHideMissingBytes() {
        val intervals = listOf(
            FluxCoverageInterval(0L, 50L),
            FluxCoverageInterval(0L, 50L)
        )
        assertEquals(50L, FluxCoverage.coveredBytes(intervals))
        assertFalse(FluxCoverage.isComplete(100L, intervals))
    }

    @Test
    fun resumeUnionCompletesAcrossPersistedAndNew() {

        // Round 13 (Task 32): publication unions the
        // persisted resume coverage with the engine's
        // fresh intervals. Shuffled/overlapping union
        // spanning the total is complete; the same union
        // with a middle hole is not.
        val persisted = listOf(
            FluxCoverageInterval(0L, 400L)
        )
        val fresh = listOf(
            FluxCoverageInterval(600L, 1000L),
            FluxCoverageInterval(400L, 650L)
        )

        assertTrue(
            FluxCoverage.isComplete(
                1000L, persisted + fresh
            )
        )
        assertFalse(
            FluxCoverage.isComplete(
                1000L,
                persisted +
                    listOf(FluxCoverageInterval(700L, 1000L))
            )
        )
    }

    @Test
    fun legitimateEmptyResourceHasCompleteCoverage() {
        assertTrue(FluxCoverage.isComplete(0L, emptyList()))
    }

    @Test
    fun supportsTenGiB() {
        val total = 10_737_418_240L
        val intervals = listOf(
            FluxCoverageInterval(0L, 5_368_709_120L),
            FluxCoverageInterval(5_368_709_120L, total)
        )
        assertTrue(FluxCoverage.isComplete(total, intervals))
    }

    @Test
    fun randomizedCoverageMatchesIndependentBitmap() {

        val random = Random(713945)

        repeat(1000) {

            val total = random.nextInt(1, 1000)
            val expected = BooleanArray(total)
            val intervals = ArrayList<FluxCoverageInterval>()

            repeat(random.nextInt(1, 50)) {

                val start = random.nextInt(total)
                val end = random.nextInt(start + 1, total + 1)

                intervals.add(
                    FluxCoverageInterval(start.toLong(), end.toLong())
                )

                for (i in start until end) {
                    expected[i] = true
                }
            }

            assertEquals(
                expected.count { it }.toLong(),
                FluxCoverage.coveredBytes(intervals)
            )

            assertEquals(
                expected.all { it },
                FluxCoverage.isComplete(total.toLong(), intervals)
            )
        }
    }
}
