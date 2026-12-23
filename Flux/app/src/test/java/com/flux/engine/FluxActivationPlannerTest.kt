package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F3.2 activation planner semantics (P03 SS05/SS06).
 */
class FluxActivationPlannerTest {

    @Test
    fun prefixAndRemainingAreExactlyAdjacent() {

        val plan = BurstActivationPlanner.plan(
            totalBytes = 2147483648L,
            validatedPrefixBytes = 262144L,
            totalWorkerBudget = 8,
            minimumAdditionalRangeBytes = 1048576L
        )

        assertEquals(
            plan.prefix.endExclusive,
            plan.remaining.startInclusive
        )
        assertEquals(
            2147483648L,
            plan.prefix.length + plan.remaining.length
        )
        assertEquals(7, plan.additionalWorkerBudget)
        assertEquals("bytes=0-262143", plan.prefix.httpRange())
    }

    @Test
    fun completePrefixNeedsNoAdditionalWorkers() {

        val plan = BurstActivationPlanner.plan(
            totalBytes = 100L,
            validatedPrefixBytes = 100L,
            totalWorkerBudget = 16,
            minimumAdditionalRangeBytes = 1L
        )

        assertTrue(plan.remaining.isEmpty)
        assertEquals(0, plan.additionalWorkerBudget)
    }

    @Test
    fun singleWorkerBudgetCannotLaunchExtraWorkers() {

        val plan = BurstActivationPlanner.plan(
            totalBytes = 1_000_000_000L,
            validatedPrefixBytes = 262144L,
            totalWorkerBudget = 1,
            minimumAdditionalRangeBytes = 1048576L
        )

        assertEquals(0, plan.additionalWorkerBudget)
        assertEquals(1, plan.totalWorkerBudget)
    }

    @Test
    fun additionalCappedByRemainingAndMinimumRange() {

        val plan = BurstActivationPlanner.plan(
            totalBytes = 262144L + 3L * 1048576L,
            validatedPrefixBytes = 262144L,
            totalWorkerBudget = 16,
            minimumAdditionalRangeBytes = 1048576L
        )

        // Only 3 useful additional ranges exist.
        assertEquals(3, plan.additionalWorkerBudget)
    }

    @Test
    fun invalidArgumentsRejected() {

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(0L, 1L, 4, 1024L)
        }

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(100L, 0L, 4, 1024L)
        }

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(100L, 101L, 4, 1024L)
        }

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(100L, 50L, 0, 1024L)
        }

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(100L, 50L, 17, 1024L)
        }

        assertThrows(IllegalArgumentException::class.java) {
            BurstActivationPlanner.plan(100L, 50L, 4, 0L)
        }
    }
}
