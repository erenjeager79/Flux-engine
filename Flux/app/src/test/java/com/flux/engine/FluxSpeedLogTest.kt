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

        assertTrue("${lines.size}", lines.size <= 720)
        assertEquals(17_280 * 200_000_000L, lines.sumOf { it.bytes })
        assertEquals(17_280 * 5_000L, lines.sumOf { it.durationMs })
        assertEquals(1_728, lines.sumOf { it.retries })

        val rows = log.rows()

        assertTrue("${rows.size}", rows.size in 10..40)
        assertEquals(17_280 * 200_000_000L, rows.sumOf { it.bytes })
        assertEquals(17_280 * 5_000L, rows.sumOf { it.durationMs })
        assertEquals(1_728, rows.sumOf { it.retries })
    }

    @Test
    fun theTextNamesNoAddress() {
        val text = log().text(facts(8 to 24e6, 16 to 45e6))
        assertTrue(text, "limit: speed of each conn" in text.lines()[0])
        assertTrue(text, "average 40.0 MB/s" in text.lines()[0])
        assertTrue(text, "conn 16/16, net wifi" in text)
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

        assertTrue(text, "limit: weak network" in text)
        assertTrue(text, text.contains("slept 100 s, woken 2x"))
        assertTrue(text, text.contains("chosen by hand 16"))
        assertTrue(
            text,
            text.contains(
                "retries: 9 server answered 503; 3 no data in time"
            )
        )
        assertTrue(
            text,
            text.contains("with 8 conn mostly 10.0")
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

        assertTrue(text, "|A100B20|1.0|0" in text)
        assertTrue(text, "|A1B70|0|3" in text)
        assertTrue(text, "7.4s speed collapsed" in text)
        assertTrue(text, "new connections repaired it 1x" in text)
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
        assertTrue("300 s, average 40.0" in log.text(facts()))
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
            assertTrue(store.all().first().length <= 75_000)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun manyEventsDoNotFillTheMemory() {
        val log = log()
        repeat(5_000) { log.event(it * 10L, "event $it") }
        val text = log.text(facts())
        assertTrue(text, text.lines().count { "s event " in it } in 20..40)
        assertTrue(text, "event 4999" in text && "event 0" in text)
        assertTrue(text, "other events are left out" in text)
    }

    private val india = java.time.ZoneId.of("Asia/Kolkata")

    // 24 December 2026, 15:12:30 there.
    private val start = 1_798_105_350_000L

    private fun mobile(
        at: Long, bytes: Long, signal: FluxSignal?, paused: Boolean = false,
        slept: Long = 0L
    ) = FluxSpeedLog.Reading(
        at, bytes, 6, if (paused) 0 else 6, "mobile", 0, 0, 0, 0, 0,
        paused, slept, mapOf('A' to bytes / 2, 'B' to bytes / 2),
        paused = paused, signal = signal
    )

    @Test
    fun eachRowShowsTheClockAndTheSignal() {

        val log = FluxSpeedLog(startedAt = start, zone = india)
        val good = FluxSignal(-85, 55, sinr = 14, rsrq = -11)

        log.add(mobile(0L, 0L, good))
        log.add(mobile(5_000L, 200_000_000L, good))
        log.add(mobile(10_000L, 510_500_000L, good))
        log.add(
            mobile(15_000L, 520_000_000L, FluxSignal(-101, 39, "LTE"))
        )
        log.event(10_200L, "speed collapsed")

        val text = log.text(
            facts(6 to 60e6).copy(
                families = mapOf('A' to "IPv6", 'B' to "IPv4")
            )
        )

        assertTrue(
            text,
            "15:12:40|5|62.1|62.1-62.1|-85|14/-11|" in text
        )
        assertTrue(text, "|-101LTE|" in text)
        assertTrue(text, "|A155B155" in text)
        assertTrue(text, "15:12:40 speed collapsed" in text)
        assertTrue(text, text.startsWith("24 Dec 2026 15:12:30"))
        assertTrue(text, "signal -101 to -85 dBm, middle -85" in text)
        assertTrue(
            text,
            "A strong signal does not always mean fast internet." in text &&
                "HIGH is the fast band" in text
        )
    }

    @Test
    fun wifiNeedsNoNoteAboutTheSignal() {
        val text = log().text(facts())
        assertFalse(text, "A strong signal" in text)
        assertFalse(text, "dBm" in text)
    }

    @Test
    fun theUsersOwnPauseIsNoInterruption() {

        val log = FluxSpeedLog()
        var bytes = 0L

        for (i in 0..12) {
            log.add(mobile(i * 5_000L, bytes, null))
            bytes += 150_000_000L
        }
        bytes -= 150_000_000L

        // 39 minutes, in which the phone slept.
        for (i in 13..480) {
            log.add(
                mobile(i * 5_000L, bytes, null, true, (i - 12) * 4_000L)
            )
        }

        val slept = 468 * 4_000L

        for (i in 481..492) {
            bytes += 150_000_000L
            log.add(mobile(i * 5_000L, bytes, null, false, slept))
        }

        val text = log.text(facts(1 to 30e6, 6 to 30e6))

        assertTrue(text, "limit: network" in text)
        assertTrue(text, "paused by you 2340 s" in text)
        assertTrue(text, "|paused" in text)
        assertFalse(text, "interruptions:" in text)
        assertEquals(30e6, log.averageWhileDownloading(), 1e6)
    }

    @Test
    fun anUnknownSignalIsNotShown() {

        val unknown = Int.MAX_VALUE

        assertEquals(null, FluxSignal.of("", unknown, 99, 3, -10))

        val part = FluxSignal.of("", -85, 55, unknown, unknown)!!
        assertEquals("-85 dBm, 55 asu", part.strength())
        assertEquals(null, part.sinr)
        assertEquals(null, part.rsrq)

        val lte = FluxSignal.of("LTE", -99, 41, unknown, -12)!!
        assertEquals(null, lte.sinr)
        assertEquals(-12, lte.rsrq)
    }

    /** The clipboard of Android takes less than 1 MB for all logs. */
    @Test
    fun aFullLogKeepsItsEvents() {

        val log = FluxSpeedLog(startedAt = start, zone = india)
        val signal = FluxSignal(-101, 39, "LTE", 12, -11)

        for (i in 0..5_000) {
            log.add(mobile(i * 5_000L, i * 100_000_000L, signal))
        }
        repeat(300) {
            log.event(it * 10L, "address B was faster, connections move $it")
        }

        val text = log.text(
            facts(6 to 20e6).copy(
                families = mapOf('A' to "IPv6", 'B' to "IPv4")
            )
        )

        assertTrue("${text.length}", text.length <= 5_000)
        assertTrue("connections move 299" in text)
    }

    /** 160 s on a weak line, with a reading every second. */
    private fun weakLine(): FluxSpeedLog {

        val log = FluxSpeedLog(startedAt = start, zone = india)
        val random = java.util.Random(4)
        var bytes = 0L
        var others = 7_000_000_000L

        for (i in 0..165) {

            val second = when {
                i < 4 -> 100_000L
                i in 60..66 -> 0L
                i in 100..125 -> 1_300_000L
                i > 160 -> 0L
                else -> 9_000_000L
            }

            bytes += (second * (0.7 + random.nextDouble() * 0.6)).toLong()
            if (i in 100..125) others += 6_000_000L

            log.add(
                FluxSpeedLog.Reading(
                    i * 1_000L, bytes, if (i < 80) 8 else 16,
                    if (i < 80) 8 else 15, "mobile", i / 40, i * 12L,
                    i * 9L, i * 250L, i / 100, false,
                    addresses = mapOf('A' to bytes * 2 / 3, 'B' to bytes / 3),
                    silent = if (i in 60..66) 5 else 0,
                    signal = FluxSignal(-99 - i % 6, 41, "", 9 - i % 7, -12),
                    receivedBytes = bytes + bytes / 50, otherBytes = others,
                    opened = 8 + i / 9, openMs = (8 + i / 9) * 180L,
                    answers = 10 + i / 4, answerMs = (10 + i / 4) * 95L
                )
            )
        }

        for (i in 1..14) {
            log.event(i * 11_000L, "address ${"AB"[i % 2]} is clearly faster")
        }

        log.event(80_000L, "you chose 16 connections")
        return log
    }

    @Test
    fun aWeakDownloadIsCompleteAndShort() {

        val log = weakLine()
        val text = log.text(
            facts(8 to 9e6, 16 to 6e6).copy(
                header = "Flux 0.9.3, Android 34",
                start = "first answer 310 ms", end = "last byte 160500 ms",
                connections = listOf(120_000_000L, 0L, 90_000_000L, 0L),
                link = "5G SA Jio SIM 1", problem = "2x SecurityException"
            )
        )

        assertTrue("${text.length}", text.length < 4_000)

        // The collapse and the seconds without data stay visible.
        val rows = log.rows()
        assertTrue("$rows", rows.any { it.bytes == 0L && it.silent == 5 })
        assertTrue(
            "$rows",
            rows.filter { it.bytesPerSecond in 1e6..1.7e6 }
                .sumOf { it.durationMs } in 24_000L..28_000L
        )
        // So does the change by hand.
        assertTrue(rows.any { it.untilMs in 79_000L..80_000L })

        assertTrue(text, "without data " in text)
        assertTrue(text, "other apps" in text)
        assertTrue(text, "start: first answer 310 ms; MB/s each second 0.1" in text)
        assertTrue(text, "MB/s each second to the last byte " in text)
        assertTrue(text, "MB of connection 1, 2, ...: 120 0 90\n" in text)
        assertTrue(text, "5G SA Jio SIM 1" in text)
        assertTrue(text, "(7x) address B is clearly faster" in text)
        assertTrue(text, "you chose 16 connections" in text)
        assertTrue(text, "NOT RECORDED: 2x SecurityException" in text)
    }

    @Test
    fun secondsWithoutDataLowerTheAverage() {

        val log = FluxSpeedLog()

        // 10 s with data, 10 s without, 10 s with; then it is checked.
        for (i in 0..60) {
            val with = minOf(i, 10) + (minOf(i, 30) - 20).coerceAtLeast(0)
            log.add(
                FluxSpeedLog.Reading(
                    i * 1_000L, with * 9_000_000L, 8, 8, "wifi",
                    0, 0, 0, 0, 0, false
                )
            )
        }

        assertEquals(6e6, log.averageWhileDownloading(), 1.0)
    }

    /** Single seconds jump more than periods of 5 s. */
    @Test
    fun jumpingSecondsAreStillAnEvenSpeed() {

        val log = FluxSpeedLog()
        var bytes = 0L

        for (i in 0..100) {
            log.add(
                FluxSpeedLog.Reading(
                    i * 1_000L, bytes, 8, 8, "wifi", 0, 0, 0, 0, 0, false
                )
            )
            bytes += if (i % 5 == 0) 1_000_000L else 12_000_000L
        }

        assertTrue(log.isSteady(8))
    }

    private fun inDirectory(test: (java.io.File) -> Unit) {

        val directory = java.nio.file.Files
            .createTempDirectory("flux-logs").toFile()

        try {
            test(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun copiedLogsBecomeOneLine() = inDirectory { directory ->

        val store = FluxSpeedLog.Store(directory)

        store.add("one\nrows 1", 1L)
        store.add("two\nrows 2", 2L)

        assertEquals(listOf("two\nrows 2", "one\nrows 1"), store.fresh(false))

        // The newest is complete each time, in case it was lost.
        val again = store.fresh(false)
        assertEquals("two\nrows 2", again[0])
        assertTrue(again[1], again[1].startsWith("one | (copied before"))
        assertFalse("rows" in again[1])

        store.add("three\nrows 3", 3L)

        val next = store.fresh(false)
        assertEquals("three\nrows 3", next[0])
        assertTrue(next[1], next[1].startsWith("two | (copied before"))

        assertTrue(store.fresh(true).none { "rows" in it })
        assertEquals("one\nrows 1", store.all().last())
    }

    @Test
    fun aLogSurvivesTheEndOfTheApp() = inDirectory { directory ->

        val store = FluxSpeedLog.Store(directory)

        store.recover()
        assertEquals(emptyList<String>(), store.all())

        store.keep("first")
        store.keep("second")

        // The next start of the app.
        val later = FluxSpeedLog.Store(directory)
        later.recover()
        later.recover()

        assertEquals(1, later.all().size)
        assertTrue(later.all()[0].startsWith("second\nThe app was ended"))

        // A download that ends normally leaves nothing behind.
        later.keep("third")
        later.add("third complete")
        later.recover()
        assertEquals("third complete", later.all()[0])
        assertEquals(2, later.all().size)
    }

    @Test
    fun theNetworkIsNamedWithoutAPlace() {

        assertEquals("5G SA", FluxLink.kind(20, true, false))
        assertEquals("5G beside LTE", FluxLink.kind(13, true, true))
        assertEquals("LTE", FluxLink.kind(13, false, true))
        assertEquals("5G, probably SA", FluxLink.kind(0, true, false))
        assertEquals("", FluxLink.kind(0, false, false))

        assertEquals("5 GHz", FluxLink.band(5_180))
        assertEquals("2.4 GHz", FluxLink.band(2_437))
        assertEquals(null, FluxLink.band(0))

        assertEquals("", FluxLink().strength())
        assertEquals(
            "Wi-Fi -54 dBm + -85 dBm, 55 asu",
            FluxLink(FluxSignal(-85, 55), -54).strength()
        )
    }
}
