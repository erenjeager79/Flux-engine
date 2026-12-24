package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxRescueTest {

    private val rescue = FluxRescue()
    private var now = 0L
    private val written = LongArray(16)
    private val renewed = mutableListOf<Int>()

    // Speed of every connection in MB/s, and of a renewed one.
    private var old = DoubleArray(8) { 3.0 }
    private var fresh = 3.0

    private fun run(
        seconds: Int,
        limited: Boolean = false,
        left: Long = 50_000_000_000L
    ) {
        repeat(seconds * 2) {
            now += 500_000_000L
            for (worker in old.indices) {
                written[worker] += (old[worker] * 5e5).toLong()
            }
            for (
                worker in rescue.inspect(
                    now,
                    old.indices.map {
                        FluxRescue.Sample(it, written[it], true)
                    },
                    limited, left
                )
            ) {
                renewed.add(worker)
                old[worker] = fresh
            }
        }
    }

    @Test
    fun damagedConnectionsAreReplacedWithinSeconds() {

        run(20)
        assertEquals(emptyList<Int>(), renewed)

        old.fill(0.3)
        run(20)

        assertEquals(old.indices.toSet(), renewed.toSet())
        assertEquals(1, rescue.started)
        assertEquals(1, rescue.helped)
        assertFalse(rescue.busy)
    }

    @Test
    fun aWeakSignalCostsOneConnectionAndThenPauses() {

        run(20)
        old.fill(0.3)
        fresh = 0.3
        run(60)

        // 30 s, then 60 s.
        assertTrue("$renewed", renewed.size in 1..2)
        assertEquals(0, rescue.helped)
    }

    @Test
    fun smallChangesAreNotACollapse() {

        run(20)
        old.fill(1.7)
        run(60)
        assertEquals(0, rescue.started)
    }

    @Test
    fun aRefusingServerAndTheEndOfAFileAreLeftAlone() {

        run(20)
        old.fill(0.3)
        run(20, limited = true)
        assertEquals(0, rescue.started)

        old.fill(3.0)
        run(20)
        old.fill(0.3)
        run(20, left = 10_000_000L)
        assertEquals(0, rescue.started)
    }

    @Test
    fun anOutageIsNotACollapse() {

        run(20)
        old.fill(0.0)
        fresh = 0.0
        run(20)
        assertTrue("$renewed", renewed.size <= 1)
    }

    @Test
    fun aPauseForgetsTheOldSpeed() {

        run(20)
        rescue.reset()
        old.fill(0.3)
        run(40)
        assertEquals(0, rescue.started)
    }

    @Test
    fun anotherNumberOfConnectionsIsNotACollapse() {

        run(20)

        // The user goes from 8 connections to 1.
        rescue.changing(now, another = true)
        old = DoubleArray(1) { 3.0 }
        run(60)

        assertEquals(0, rescue.started)
        assertEquals(emptyList<Int>(), renewed)
    }

    @Test
    fun aRealCollapseAfterAChangeIsStillFound() {

        run(20)
        rescue.changing(now, another = true)
        run(30)
        old.fill(0.3)
        run(20)

        assertEquals(1, rescue.started)
        assertEquals(1, rescue.helped)
    }

    @Test
    fun aMoveToAnotherAddressIsNotACollapse() {

        run(20)

        // Some seconds in which most connections start again.
        rescue.changing(now)
        old.fill(0.5)
        run(5)
        old.fill(3.0)
        run(40)

        assertEquals(0, rescue.started)
    }
}
