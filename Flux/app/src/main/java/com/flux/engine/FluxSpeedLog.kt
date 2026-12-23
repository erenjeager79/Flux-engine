package com.flux.engine

import java.util.Locale

/**
 * A small record of one download's speed, so that a normal download
 * shows what limits it. It never contains an address or a file name.
 *
 * It is filled by a timer and not by the threads that download.
 */
class FluxSpeedLog(private val capacity: Int = 360) {

    /** Totals since the start of the download. */
    data class Reading(
        val elapsedMs: Long,
        val bytes: Long,
        val target: Int,
        val active: Int,
        val network: String,
        val retries: Int,
        // Time of all workers together.
        val writeMs: Long,
        val flushMs: Long,
        val cpuMs: Long,
        // Android's thermal status: 0 is cool, 3 and more is severe.
        val heat: Int,
        val waiting: Boolean
    )

    /** One period between two readings. */
    data class Line(
        val untilMs: Long,
        val durationMs: Long,
        val bytes: Long,
        val target: Int,
        val active: Int,
        val network: String,
        val retries: Int,
        val writeMs: Long,
        val flushMs: Long,
        val cpuMs: Long,
        val heat: Int,
        val waiting: Boolean
    ) {
        val bytesPerSecond: Double
            get() = bytes * 1000.0 / durationMs.coerceAtLeast(1L)

        operator fun plus(next: Line) = next.copy(
            durationMs = durationMs + next.durationMs,
            bytes = bytes + next.bytes,
            retries = retries + next.retries,
            writeMs = writeMs + next.writeMs,
            flushMs = flushMs + next.flushMs,
            cpuMs = cpuMs + next.cpuMs,
            heat = maxOf(heat, next.heat),
            waiting = waiting && next.waiting
        )
    }

    /** What is known only when the download has ended. */
    data class Facts(
        val cores: Int,
        val measured: List<FluxWorkerSearch.Measured>,
        val refusals: Int,
        val finalTarget: Int,
        val maximum: Int,
        val comparison: String?
    )

    private val lines = ArrayList<Line>()
    private var last: Reading? = null

    // Readings that make up one line. It doubles when the log is full.
    private var merged = 1
    private var open: Line? = null
    private var inOpen = 0

    @Synchronized
    fun add(reading: Reading) {

        val before = last

        last = reading

        if (before == null || reading.elapsedMs <= before.elapsedMs) return

        val line = Line(
            reading.elapsedMs,
            reading.elapsedMs - before.elapsedMs,
            (reading.bytes - before.bytes).coerceAtLeast(0L),
            reading.target,
            reading.active,
            reading.network,
            (reading.retries - before.retries).coerceAtLeast(0),
            (reading.writeMs - before.writeMs).coerceAtLeast(0L),
            (reading.flushMs - before.flushMs).coerceAtLeast(0L),
            (reading.cpuMs - before.cpuMs).coerceAtLeast(0L),
            reading.heat,
            reading.waiting
        )

        open = open?.plus(line) ?: line

        if (++inOpen < merged) return

        lines.add(open!!)
        open = null
        inOpen = 0

        if (lines.size < capacity) return

        val halved = lines.chunked(2).map { pair ->
            pair.reduce { a, b -> a + b }
        }

        lines.clear()
        lines.addAll(halved)
        merged *= 2
    }

    @Synchronized
    fun periods(): List<Line> = lines + listOfNotNull(open)

    /** The likely limit in plain words. */
    fun verdict(facts: Facts): String {

        val all = periods()
        val total = all.sumOf { it.durationMs }

        if (total < 20_000L) return "unclear (the download was too short)"

        val waiting = all.filter { it.waiting }.sumOf { it.durationMs }

        if (waiting * 5L > total) {
            return "interruptions: no data for " +
                "${waiting * 100L / total}% of the time"
        }

        val busy = all.filter { !it.waiting }
        val time = busy.sumOf { it.durationMs }.coerceAtLeast(1L)

        // Every active connection could write all of the time.
        val writable = busy.sumOf {
            it.durationMs * it.active.coerceAtLeast(1)
        }
        val writing = busy.sumOf { it.writeMs } * 100L / writable
        val processor = busy.sumOf { it.cpuMs } * 100L /
            (time * facts.cores.coerceAtLeast(1))

        if (writing >= 50L) {
            return "phone storage: connections spent $writing% of " +
                "their time writing"
        }

        if (processor >= 70L) {
            return "processor: Flux used $processor% of all cores"
        }

        if (facts.maximum <= 1) {
            return "one connection: the server gives no safe way to " +
                "check parts, so Flux cannot use more"
        }

        if (facts.refusals > 0 && facts.finalTarget < facts.maximum) {
            return "server: it refused more than about " +
                "${facts.finalTarget} connections"
        }

        val known = facts.measured
            .filter { it.seconds >= 5.0 }
            .sortedBy { it.workers }

        if (known.size < 2) return "unclear"

        val low = known[known.size - 2]
        val high = known.last()
        val gain = high.bytesPerSecond / low.bytesPerSecond - 1.0

        val compared = "${low.workers} connections " +
            "${speed(low.bytesPerSecond)}, " +
            "${high.workers} connections ${speed(high.bytesPerSecond)}"

        return when {
            gain >= 0.15 ->
                "speed of each connection (server or distance): " +
                    "more connections helped ($compared)"

            gain <= 0.05 ->
                "network, or the server's total speed: more " +
                    "connections did not help ($compared)"

            else -> "unclear ($compared)"
        }
    }

    fun text(facts: Facts): String = buildString {

        appendLine("Likely limit: ${verdict(facts)}")

        val all = periods()

        if (all.maxOfOrNull { it.heat } ?: 0 >= 3) {
            appendLine("The phone became hot. That can lower the speed.")
        }

        facts.comparison?.let { appendLine("Speed test: $it") }

        if (facts.measured.isNotEmpty()) {
            appendLine(
                "Measured: " + facts.measured.joinToString("; ") {
                    "${it.workers} connections " +
                        "${speed(it.bytesPerSecond)} " +
                        "(${it.seconds.toInt()} s)"
                }
            )
        }

        appendLine()
        appendLine(
            "time s | MB/s | target/active | network | retries | " +
                "write % | flush ms | heat"
        )

        for (line in all) {
            appendLine(
                String.format(
                    Locale.US,
                    "%d | %.1f | %d/%d | %s | %d | %d | %d | %d",
                    line.untilMs / 1000L,
                    line.bytesPerSecond / 1e6,
                    line.target,
                    line.active,
                    if (line.waiting) "waiting" else line.network,
                    line.retries,
                    line.writeMs * 100L / (
                        line.durationMs * line.active.coerceAtLeast(1)
                        ).coerceAtLeast(1L),
                    line.flushMs,
                    line.heat
                )
            )
        }
    }.trimEnd()

    private fun speed(bytesPerSecond: Double): String =
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1e6)
}
