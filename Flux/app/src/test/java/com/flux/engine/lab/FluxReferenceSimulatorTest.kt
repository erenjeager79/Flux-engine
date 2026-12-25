package com.flux.engine.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F2.1 reference tests (P11 section 05) plus analytical cases.
 * L1 evidence only: simulation never proves device behavior.
 */
class FluxReferenceSimulatorTest {

    private val base = FluxLabScenario(
        fileBytes = 1_000_000_000L,
        networkBytesPerSecond = 62_500_000.0,
        perWorkerBytesPerSecond = 5_000_000.0,
        storageBytesPerSecond = 200_000_000.0,
        requestLatencySeconds = 0.0,
        initialConnectionSeconds = 0.0,
        rangeBytes = 1_000_000L,
        workers = 4
    )

    @Test
    fun deterministicSingleWorker() {

        val result = FluxReferenceSimulator.run(
            base.copy(workers = 1)
        )

        // 1e9 bytes at 5 MB/s per-worker capacity = 200 s.
        assertEquals(200.0, result.elapsedSeconds, 0.0001)
        assertEquals(1_000_000_000L, result.completedBytes)
    }

    @Test
    fun independentWorkerCapacityScales() {

        val four = FluxReferenceSimulator.run(base)
        val eight = FluxReferenceSimulator.run(
            base.copy(workers = 8)
        )

        assertTrue(eight.elapsedSeconds < four.elapsedSeconds)
    }

    @Test
    fun cannotExceedNetworkCapacity() {

        val result = FluxReferenceSimulator.run(
            base.copy(workers = 16)
        )

        assertTrue(
            result.usefulBytesPerSecond <=
                base.networkBytesPerSecond + 1.0
        )
    }

    @Test
    fun storageLimitsThroughput() {

        val result = FluxReferenceSimulator.run(
            base.copy(
                workers = 16,
                storageBytesPerSecond = 10_000_000.0
            )
        )

        // 1e9 bytes at most 10 MB/s storage = >= 100 s.
        assertTrue(result.elapsedSeconds >= 99.999)
    }

    @Test
    fun requestTurnaroundHasACost() {

        val fast = FluxReferenceSimulator.run(base)

        val delayed = FluxReferenceSimulator.run(
            base.copy(requestLatencySeconds = 0.1)
        )

        assertTrue(delayed.elapsedSeconds > fast.elapsedSeconds)
    }

    @Test
    fun largerRangesReduceRequests() {

        val small = FluxReferenceSimulator.run(base)

        val large = FluxReferenceSimulator.run(
            base.copy(rangeBytes = 8_000_000L)
        )

        assertTrue(large.requests < small.requests)
        assertEquals(1000L, small.requests)
        assertEquals(125L, large.requests)
    }

    @Test
    fun repeatRunsAreDeterministic() {

        val a = FluxReferenceSimulator.run(base)
        val b = FluxReferenceSimulator.run(base)

        assertEquals(a, b)
    }

    @Test
    fun zeroByteScenarioIsImmediate() {

        val result = FluxReferenceSimulator.run(
            base.copy(fileBytes = 0L)
        )

        assertEquals(0.0, result.elapsedSeconds, 0.0)
        assertEquals(0L, result.completedBytes)
        assertEquals(0L, result.requests)
    }

    @Test
    fun networkBoundIsExactWhenWorkersSaturate() {

        // Per-worker caps so high they never bind: elapsed is
        // governed solely by the 62.5 MB/s network ceiling.
        val scenario = base.copy(
            workers = 16,
            perWorkerBytesPerSecond = 1_000_000_000_000.0,
            storageBytesPerSecond = 1_000_000_000_000.0
        )

        val result = FluxReferenceSimulator.run(scenario)

        assertEquals(16.0, result.elapsedSeconds, 0.001)
        assertEquals(
            62_500_000.0,
            result.usefulBytesPerSecond,
            1.0
        )
    }
}
