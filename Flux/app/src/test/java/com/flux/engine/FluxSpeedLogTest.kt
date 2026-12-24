package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxSpeedLogTest {

    private fun log(
        periods: Int = 60,
        writeMs: Long = 100L,
        cpuMs: Long = 1_000L,
        waiting: (Int) -> Boolean = { false }
    ) = FluxSpeedLog().apply {
        for (i in 0..periods) {
            add(
                FluxSpeedLog.Reading(
                    i * 5_000L, i * 200_000_000L, 16, 16, "wifi",
                    i / 10, i * writeMs, i * 3L, i * cpuMs, 0,
                    waiting(i)
                )
            )
        }
    }

    private fun facts(
        vararg measured: Pair<Int, Double>,
        refusals: Int = 0,
        finalTarget: Int = 16,
        maximum: Int = 16
    ) = FluxSpeedLog.Facts(
        8,
        measured.map { FluxWorkerSearch.Measured(it.first, it.second, 60.0) },
        refusals, finalTarget, maximum, null
    )

    @Test
    fun namesTheLikelyLimit() {

        fun verdict(log: FluxSpeedLog, facts: FluxSpeedLog.Facts) =
            log.verdict(facts).substringBefore(':')

        assertEquals("unclear", verdict(log(), facts()))
        assertEquals(
            "speed of each connection (server or distance)",
            verdict(log(), facts(8 to 24e6, 16 to 45e6))
        )
        assertEquals(
            "network, or the server's total speed",
            verdict(log(), facts(8 to 40e6, 16 to 40.5e6))
        )
        assertEquals(
            "server",
            verdict(log(), facts(refusals = 3, finalTarget = 8))
        )
        assertEquals(
            "one connection", verdict(log(), facts(maximum = 1))
        )
        assertEquals(
            "phone storage", verdict(log(writeMs = 48_000L), facts())
        )
        assertEquals(
            "processor", verdict(log(cpuMs = 36_000L), facts())
        )
        assertEquals(
            "interruptions",
            verdict(log(waiting = { it > 40 }), facts())
        )
        assertTrue(
            log(periods = 2).verdict(facts()).startsWith("unclear")
        )
    }

    @Test
    fun aDayFitsAndKeepsTheTotals() {

        val log = log(periods = 17_280)
        val lines = log.periods()

        assertTrue("${lines.size}", lines.size <= 360)
        assertEquals(17_280 * 200_000_000L, lines.sumOf { it.bytes })
        assertEquals(17_280 * 5_000L, lines.sumOf { it.durationMs })
        assertEquals(1_728, lines.sumOf { it.retries })
    }

    @Test
    fun theTextNamesNoAddress() {
        val text = log().text(facts(8 to 24e6, 16 to 45e6))
        assertTrue(text.startsWith("Likely limit: "))
        assertTrue(text.contains("40.0 | 16/16 | wifi"))
        assertFalse(text.contains("http"))
    }

    /** The log of a real 16.6 GB download on mobile data. */
    @Test
    fun servedConnectionsAreNotCalledRefused() {

        val measured = listOf(
            Triple(4, 21.1, 3.0), Triple(8, 34.0, 343.0),
            Triple(9, 28.2, 16.0), Triple(10, 14.3, 8.0),
            Triple(12, 24.8, 6.0), Triple(16, 28.3, 14.0),
            Triple(24, 31.5, 10.0), Triple(25, 28.6, 7.0),
            Triple(31, 18.0, 6.0), Triple(32, 21.5, 35.0)
        ).map { (count, speed, seconds) ->
            FluxWorkerSearch.Measured(count, speed * 1e6, seconds)
        }

        val facts = FluxSpeedLog.Facts(8, measured, 4, 8, 32, null)
        val verdict = log().verdict(facts)

        assertTrue(verdict, verdict.startsWith("network, or the server"))
        assertTrue(
            verdict,
            verdict.contains(
                "8 connections 34.0 MB/s, 12 to 32 connections"
            )
        )
    }

    @Test
    fun aSingleSpeedSaysNothingAboutTheLimit() {

        assertEquals("unclear", log().verdict(facts(8 to 30e6)))
        assertTrue(
            log().verdict(facts(8 to 30e6, 9 to 60e6))
                .startsWith("unclear")
        )
    }

    @Test
    fun sleepAndReasonsAreShown() {

        val log = FluxSpeedLog()

        for (i in 0..20) {

            // The phone slept for 100 s in the tenth period.
            val extra = if (i >= 10) 100_000L else 0L

            log.add(
                FluxSpeedLog.Reading(
                    i * 5_000L + extra, i * 50_000_000L, 8, 8, "mobile",
                    i, 0L, 0L, 0L, 0, false, 7_000L + extra
                )
            )
        }

        assertEquals(100_000L, log.periods().sumOf { it.sleptMs })

        val text = log.text(
            facts(8 to 30e6).copy(
                reasons = mapOf(
                    "no data in time" to 3, "server answered 503" to 9
                ),
                wakes = 2,
                chosen = 16
            )
        )

        assertTrue(text, text.startsWith("Likely limit: weak network"))
        assertTrue(text, text.contains("slept 100 s and was woken 2 times"))
        assertTrue(text, text.contains("chosen by hand: 16"))
        assertTrue(
            text,
            text.contains(
                "Retries: 9 server answered 503; 3 no data in time"
            )
        )
        assertTrue(
            text,
            text.contains("With 8 connections the speed was mostly 10.0")
        )
    }

    @Test
    fun theLogShowsRoutesNetworksAndEvents() {

        val log = FluxSpeedLog()

        fun reading(at: Long, a: Long, b: Long, second: Long, silent: Int) =
            log.add(
                FluxSpeedLog.Reading(
                    at, a + b, 8, 8, "wifi+mobile", 0, 0, 0, 0, 0, false,
                    addresses = mapOf('A' to a, 'B' to b),
                    secondBytes = second, silent = silent
                )
            )

        reading(0L, 0L, 0L, 0L, 0)
        reading(5_000L, 100_000_000L, 20_000_000L, 5_000_000L, 0)
        reading(10_000L, 101_000_000L, 90_000_000L, 5_000_000L, 3)
        log.event(7_400L, "speed collapsed, one connection is renewed")

        val text = log.text(
            facts(8 to 24e6).copy(
                header = "Flux 1", rescues = 1, rescuesHelped = 1
            )
        )

        assertTrue(text, "| A100 B20 | 1.0 | 0" in text)
        assertTrue(text, "| A1 B70 | 0.0 | 3" in text)
        assertTrue(text, "7.4 | speed collapsed" in text)
        assertTrue(text, "New connections repaired it 1 times" in text)
        assertTrue(text, "Flux 1" in text)
    }

    @Test
    fun pausesDoNotLowerTheAverage() {

        val log = log(periods = 20)
        assertEquals(40e6, log.averageWhileDownloading(), 1.0)

        for (i in 21..60) {
            log.add(
                FluxSpeedLog.Reading(
                    i * 5_000L, 20 * 200_000_000L, 16, 0, "wifi",
                    2, 0, 0, 0, 0, true
                )
            )
        }

        assertEquals(40e6, log.averageWhileDownloading(), 1.0)
        assertTrue("total time 300 s" in log.text(facts()))
    }

    @Test
    fun onlyAnEvenSpeedIsWorthRemembering() {

        assertTrue(log().isSteady(16))
        assertFalse(log().isSteady(8))

        val weak = FluxSpeedLog()
        var bytes = 0L

        for (i in 0..40) {
            weak.add(
                FluxSpeedLog.Reading(
                    i * 5_000L, bytes, 8, 8, "mobile", 0, 0, 0, 0, 0, false
                )
            )
            bytes += if (i % 3 == 0) 10_000_000L else 120_000_000L
        }

        assertFalse(weak.isSteady(8))
    }

    @Test
    fun theLogsOfTheLastFiveDownloadsAreKept() {

        val directory = java.nio.file.Files
            .createTempDirectory("flux-logs").toFile()

        try {
            val store = FluxSpeedLog.Store(directory)
            for (i in 1L..8L) store.add("log $i", i)

            assertEquals(
                listOf("log 8", "log 7", "log 6", "log 5", "log 4"),
                store.all()
            )

            store.add("x".repeat(200_000), 9L)
            assertTrue(store.all().first().length <= 60_000)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun manyEventsDoNotFillTheMemory() {
        val log = log()
        repeat(5_000) { log.event(it * 10L, "event $it") }
        val text = log.text(facts())
        assertEquals(200, text.lines().count { "| event " in it })
        assertTrue("event 4999" in text && "event 0" in text)
    }
}
