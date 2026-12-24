package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxBothNetworksTest {

    private val both = FluxBothNetworks()
    private var now = 0L
    private var total = 0L
    private var second = 0L
    private var rests = false
    private val actions = mutableListOf<FluxBothNetworks.Action>()
    private var restSeconds = 0.0

    /** Speeds in MB/s: the main network alone, with help, and the help. */
    private fun run(
        seconds: Int,
        alone: Double,
        helped: Double,
        help: Double,
        usable: Boolean = true
    ) {
        repeat(seconds * 2) {

            now += 500_000_000L

            if (rests || !usable) {
                total += (alone * 5e5).toLong()
                restSeconds += 0.5
            } else {
                total += ((helped + help) * 5e5).toLong()
                second += (help * 5e5).toLong()
            }

            val action = both.inspect(
                now, total, second, usable, false, 50_000_000_000L
            )

            if (action != FluxBothNetworks.Action.NONE) actions.add(action)

            when (action) {
                FluxBothNetworks.Action.REST -> rests = true
                FluxBothNetworks.Action.CONTINUE -> rests = false
                else -> Unit
            }
        }
    }

    @Test
    fun aUsefulSecondNetworkStays() {

        run(300, 30.0, 30.0, 10.0)

        assertEquals(false, rests)
        assertTrue("$restSeconds", restSeconds < 15.0)
    }

    @Test
    fun aSharedInternetConnectionStopsIt() {

        run(60, 25.0, 15.0, 10.0)
        assertTrue(rests)

        // It is tried again after two minutes, then after five.
        run(200, 25.0, 15.0, 10.0)
        assertTrue(rests)
        assertEquals(
            "$actions", 4,
            actions.count { it == FluxBothNetworks.Action.REST }
        )
    }

    @Test
    fun almostNoHelpIsNotWorthMobileData() {
        run(60, 25.0, 25.0, 0.3)
        assertTrue(rests)
    }

    @Test
    fun aMuchFasterSecondNetworkTakesOver() {

        run(20, 0.4, 0.4, 20.0)

        assertEquals(listOf(FluxBothNetworks.Action.SWAP), actions)
    }

    @Test
    fun nothingHappensWithoutASecondNetwork() {
        run(100, 20.0, 20.0, 0.0, usable = false)
        assertEquals(emptyList<Any>(), actions)
    }
}
