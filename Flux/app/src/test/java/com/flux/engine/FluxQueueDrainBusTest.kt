package com.flux.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner round 7 drain bus: the Compose downloads
 * activity enqueues, then asks the (possibly alive)
 * legacy activity to drain. Contract: a registered
 * handler is invoked and reported; stale tokens can
 * never unregister a newer instance's handler.
 */
class FluxQueueDrainBusTest {

    @Test
    fun registeredHandlerIsInvokedOnRequest() {

        var calls = 0
        val token = FluxQueueDrainBus.register { calls++ }

        try {

            assertTrue(FluxQueueDrainBus.requestDrain())
            assertEqualsCalls(1, calls)

        } finally {
            FluxQueueDrainBus.unregister(token)
        }

        assertFalse(FluxQueueDrainBus.requestDrain())
    }

    @Test
    fun staleTokenCannotUnregisterNewerHandler() {

        var firstCalls = 0
        var secondCalls = 0

        val firstToken =
            FluxQueueDrainBus.register { firstCalls++ }
        val secondToken =
            FluxQueueDrainBus.register { secondCalls++ }

        try {

            // Destroyed first instance unregisters late:
            // must NOT clear the second instance's handler.
            FluxQueueDrainBus.unregister(firstToken)

            assertTrue(FluxQueueDrainBus.requestDrain())
            assertEqualsCalls(0, firstCalls)
            assertEqualsCalls(1, secondCalls)

        } finally {
            FluxQueueDrainBus.unregister(secondToken)
        }
    }

    private fun assertEqualsCalls(expected: Int, actual: Int) {

        org.junit.Assert.assertEquals(expected, actual)
    }
}
