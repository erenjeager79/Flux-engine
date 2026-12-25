package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto's choice of connections, with a fake clock. */
class FluxWorkerSearchTest {

    private val second = 1_000_000_000L
    private var now = 0L

    private fun FluxWorkerSearch.run(
        seconds: Int,
        speed: (Int) -> Double
    ) = repeat(seconds) {
        val from = now
        now += second
        window(from, now, speed(target), target, 0, true)
    }

    private fun perConnection(count: Int) = count * 3e6

    @Test
    fun growsToTheMaximumWithinSeconds() {
        val search = FluxWorkerSearch(4, 16)
        search.run(12, ::perConnection)
        assertEquals(16, search.target)
        assertEquals(0, search.rollbacks)
    }

    @Test
    fun newConnectionsAreNotJudgedBeforeTheyDeliver() {
        val search = FluxWorkerSearch(8, 16)
        search.run(4) { 24e6 }
        assertEquals(16, search.target)

        // Five seconds of setup without any gain.
        repeat(5) {
            val from = now
            now += second
            search.window(from, now, 24e6, 8, 8, true)
        }
        assertEquals(16, search.target)

        search.run(6, ::perConnection)
        assertEquals(16, search.target)
        assertEquals(0, search.rollbacks)
    }

    @Test
    fun aSlowerNetworkDuringATrialDoesNotRejectIt() {
        val search = FluxWorkerSearch(8, 16)
        search.run(4, ::perConnection)
        assertEquals(16, search.target)

        // The network loses more than half of its speed for good.
        search.run(40) { perConnection(it) * 0.45 }
        assertEquals(16, search.target)
    }

    @Test
    fun aSlowerNetworkAloneNeverRemovesConnections() {
        val search = FluxWorkerSearch(16, 16)
        search.run(20, ::perConnection)
        search.run(30) { perConnection(it) * 0.2 }
        assertEquals(16, search.target)
    }

    @Test
    fun harmfulConnectionsAreRemoved() {
        val search = FluxWorkerSearch(8, 16)
        search.run(300) { if (it <= 8) 40e6 else 25e6 }

        val average = search.measured()
            .sumOf { it.bytesPerSecond * it.seconds } /
            search.measured().sumOf { it.seconds }

        assertTrue("average $average", average > 38e6)
    }

    @Test
    fun severalRefusalsAtOnceAreOneEvent() {
        val search = FluxWorkerSearch(8, 16)
        search.run(4, ::perConnection)
        assertEquals(16, search.target)

        // Eight new connections, and all are refused.
        for (others in listOf(15, 14, 13, 12, 11, 10, 9, 8)) {
            search.refused(now, others)
        }
        assertEquals(8, search.target)
        assertEquals(1, search.refusals)
    }

    @Test
    fun recoversWithinSecondsWhenTheServerAllowsMoreAgain() {
        val search = FluxWorkerSearch(8, 16)
        search.run(4, ::perConnection)
        search.refused(now, 8)
        assertEquals(8, search.target)

        search.run(30, ::perConnection)
        assertEquals(16, search.target)
    }

    @Test
    fun aPermanentLimitIsTestedLessAndLessOften() {
        val search = FluxWorkerSearch(8, 16)

        repeat(1_200) {
            val from = now
            now += second
            search.window(from, now, 24e6, 8, 0, true)
            if (search.target > 8) search.refused(now, 8)
        }

        assertEquals(8, search.target)
        assertTrue("${search.refusals}", search.refusals in 3..12)
    }

    @Test
    fun anotherNetworkForgetsTheOldLimit() {
        val search = FluxWorkerSearch(8, 16)
        search.run(4, ::perConnection)
        repeat(4) {
            search.refused(now, 8)
            now += 5 * second
        }
        search.networkChanged(now)
        search.run(14, ::perConnection)
        assertEquals(16, search.target)
        assertTrue(search.measured().isNotEmpty())
    }

    // ---- A-B-B-A comparison ----

    @Test
    fun comparisonUsesTheSameFileForBothCounts() {

        val test = FluxWorkerComparison(8, 16, 60L)
        val seen = mutableListOf<Int?>()

        // The network becomes slower all the time.
        repeat(400) {
            val from = now
            now += second
            val speed = (test.target ?: 4) * 1e6 * (1.0 - it / 1_000.0)
            test.window(from, now, speed, 5_000.0)
            if (seen.lastOrNull() != test.target) seen.add(test.target)
        }

        assertEquals(listOf(8, 16, 8, null), seen)

        val numbers = Regex("""\d+\.\d""")
            .findAll(assertNotNullText(test.result))
            .map { it.value.toDouble() }.toList()

        // Equal weight at both ends, so the factor stays two.
        assertEquals(
            2.0,
            (numbers[2] + numbers[3]) / (numbers[0] + numbers[1]),
            0.05
        )
    }

    private fun assertNotNullText(text: String?): String {
        assertNotNull(text)
        return text!!
    }

    @Test
    fun comparisonNeedsEnoughWorkAndStopsAfterARefusal() {

        val short = FluxWorkerComparison(8, 16, 60L)
        repeat(100) {
            now += second
            short.window(now - second, now, 1e6, 100.0)
        }
        assertNull(short.target)
        assertNull(short.result)

        val test = FluxWorkerComparison(8, 16, 60L)
        repeat(100) {
            now += second
            test.window(now - second, now, 1e6, 5_000.0)
        }
        assertEquals(16, test.target)
        test.abort("the server refused a connection")
        assertNull(test.target)
        assertTrue(test.result!!.startsWith("stopped"))
        assertFalse(test.result!!.contains("MB/s"))
    }

    @Test
    fun theChoiceOfTheUserIsKept() {

        val search = FluxWorkerSearch(4, 32, 8)
        search.run(30, ::perConnection)

        // Auto itself stays below its own maximum.
        assertEquals(8, search.target)

        search.choose(24, now)
        search.run(300) { 20e6 }
        assertEquals(24, search.target)

        search.choose(2, now)
        search.run(300, ::perConnection)
        assertEquals(2, search.target)

        search.choose(null, now)
        assertEquals(null, search.chosen)
        search.run(30, ::perConnection)
        assertEquals(8, search.target)

        // More than Auto may use: back within its maximum.
        search.choose(32, now)
        assertEquals(32, search.target)
        search.choose(null, now)
        assertEquals(8, search.target)
    }

    @Test
    fun theLimitOfTheServerAlsoAppliesToAChoice() {

        val search = FluxWorkerSearch(8, 32)
        search.run(3, ::perConnection)
        search.choose(32, now)

        // The server serves ten and refuses the others.
        assertTrue(search.refused(now, 10))
        assertEquals(10, search.target)

        search.run(10, ::perConnection)
        assertEquals(10, search.target)

        // Later the choice is tried again.
        search.run(10, ::perConnection)
        assertEquals(32, search.target)
    }

    @Test
    fun aProvenCountIsNotDoubtedAtEachChangeOfTheNetwork() {

        fun steps(cost: Double): Int {

            now = 0L

            val search = FluxWorkerSearch(8, 32)
            var last = search.target
            var steps = 0

            // The network changes between 15 and 45 MB/s every 30 s.
            repeat(60) { half ->
                search.run(30) { count ->
                    val line = if (half % 2 == 0) 45e6 else 15e6
                    line * (1.0 - cost * maxOf(0, count - 8))
                }
                if (search.target != last) steps++
                last = search.target
            }

            assertTrue(
                "${search.target}", search.target in 8..12 || cost == 0.0
            )

            return steps
        }

        assertTrue("${steps(0.015)}", steps(0.015) <= 12)
    }

    @Test
    fun aMuchFasterNetworkIsStillUsed() {

        val search = FluxWorkerSearch(8, 32)

        // For ten minutes the line is slow, and more only disturb.
        search.run(600) { count ->
            15e6 * (1.0 - 0.015 * maxOf(0, count - 8))
        }
        assertTrue("${search.target}", search.target <= 16)

        // Then every connection counts.
        search.run(60, ::perConnection)
        assertEquals(32, search.target)
    }

    // ---- Fewer connections than at the start ----

    @Test
    fun oneConnectionIsFoundIfItIsFastest() {

        val search = FluxWorkerSearch(4, 32)
        val speeds = mapOf(1 to 25e6, 2 to 20e6, 3 to 14e6, 4 to 10e6)

        search.run(120) { speeds[it] ?: (40e6 / it) }

        assertEquals(1, search.target)
    }

    @Test
    fun aShortGoodPeriodIsNotForgotten() {

        // As on the phone: 8 was fast for a few seconds, then 16 made
        // everything slow.
        val search = FluxWorkerSearch(8, 32)
        search.run(4) { 26e6 }
        assertEquals(16, search.target)

        search.run(15) { if (it > 8) 6e6 else 26e6 }
        assertTrue("${search.target}", search.target <= 8)

        // And 16 has to wait for minutes.
        var again = 0
        repeat(100) {
            search.run(1) { if (it > 8) 6e6 else 26e6 }
            if (search.target >= 16) again++
        }
        assertEquals(0, again)
    }

    @Test
    fun noiseAloneDoesNotLeadToTheMaximum() {

        // The number makes no difference at all.
        val above = (1L..40L).count { seed ->

            val random = java.util.Random(seed)
            val search = FluxWorkerSearch(4, 32)

            now = 0L
            var highest = 0

            repeat(120) {
                search.run(1) {
                    3e6 * Math.exp(0.4 * random.nextGaussian())
                }
                if (it > 60) highest = maxOf(highest, search.target)
            }

            highest > 16
        }

        assertTrue("$above of 40", above <= 14)
    }

    @Test
    fun aCollapseTakesTheLastStepBack() {

        val search = FluxWorkerSearch(8, 32)
        search.run(4, ::perConnection)
        assertEquals(16, search.target)

        assertEquals(8, search.collapsed(now))
        assertEquals(8, search.target)

        // Without a step before it, the number is not the reason.
        assertEquals(0, search.collapsed(now))
    }

    @Test
    fun aPauseStartsWithAtMostSixteen() {

        val search = FluxWorkerSearch(8, 32)
        search.run(30, ::perConnection)
        assertEquals(32, search.target)

        search.resumed(now)
        assertEquals(16, search.target)

        search.run(20, ::perConnection)
        assertEquals(32, search.target)
    }

    @Test
    fun anotherNetworkStartsWithItsOwnNumber() {

        val search = FluxWorkerSearch(8, 32)
        search.run(30, ::perConnection)

        search.networkChanged(now, 4)
        assertEquals(4, search.target)

        search.run(30, ::perConnection)
        assertEquals(32, search.target)
    }

    // ---- Slow lines and a network that becomes faster ----

    @Test
    fun aSlowLineIsNotTestedAllTheTime() {

        val search = FluxWorkerSearch(4, 32)
        var steps = 0
        var before = search.target

        repeat(300) {
            search.run(1) { 3e6 }
            if (search.target > before) steps++
            before = search.target
        }

        assertTrue("$steps", steps <= 5)
        assertTrue("${search.target}", search.target <= 8)
    }

    /** As in a real download: 2 MB/s for minutes, then 31 MB/s. */
    @Test
    fun oneConnectionIsNotKeptWhenTheNetworkBecomesMuchFaster() {

        val search = FluxWorkerSearch(4, 32)

        // Here one connection is the best.
        search.run(400) { 2.4e6 / (1.0 + 0.25 * (it - 1)) }
        assertTrue("${search.target}", search.target <= 2)

        // Then each connection brings something again.
        search.run(45) { minOf(it * 15e6, 66e6) }
        assertTrue("${search.target}", search.target >= 4)
    }

    @Test
    fun oneBadMomentDoesNotKeepOneConnectionForMinutes() {

        val search = FluxWorkerSearch(1, 32)

        // Exactly when it tries two, the line is slow.
        repeat(30) {
            search.run(1) { if (it > 1) 14e6 else 30e6 }
        }

        search.run(75) { minOf(it * 25e6, 66e6) }
        assertTrue("${search.target}", search.target >= 2)
    }

    /**
     * On a weak mobile line the speed jumps by itself. Each needless
     * change closes connections or opens slow new ones.
     */
    @Test
    fun aJumpingWeakLineCausesFewChanges() {

        var changes = 0
        var received = 0.0

        for (seed in 1L..40L) {

            now = 0L

            val random = java.util.Random(seed)
            val search = FluxWorkerSearch(4, 32)
            var level = 0.0
            var before = search.target

            repeat(420) {

                level += -level / 6.0 + 0.45 * random.nextGaussian()

                search.run(1) { count ->
                    // More than 8 connections bring nothing here.
                    minOf(count / 8.0, 1.0) * 5e6 * Math.exp(level * 0.8)
                }

                received += minOf(search.target / 8.0, 1.0)
                if (search.target != before) changes++
                before = search.target
            }
        }

        val each = changes / 40.0 / 7.0
        val used = received / 40.0 / 420.0

        // 4.6 until version 0.9.2, and as many connections in use.
        assertTrue("$each", each < 4.3)
        assertTrue("$used", used > 0.9)
    }
}
