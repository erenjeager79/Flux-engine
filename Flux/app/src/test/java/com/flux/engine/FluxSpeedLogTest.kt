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
}
