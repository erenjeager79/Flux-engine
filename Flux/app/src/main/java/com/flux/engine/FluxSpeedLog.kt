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
        val waiting: Boolean,
        // Total since the phone was started.
        val sleptMs: Long = 0L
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
        val waiting: Boolean,
        val sleptMs: Long = 0L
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
            waiting = waiting && next.waiting,
            sleptMs = sleptMs + next.sleptMs
        )
    }

    /** What is known only when the download has ended. */
    data class Facts(
        val cores: Int,
        val measured: List<FluxWorkerSearch.Measured>,
        // Answers in which the server itself refused a connection.
        val refusals: Int,
        val finalTarget: Int,
        val maximum: Int,
        val comparison: String?,
        val reasons: Map<String, Int> = emptyMap(),
        val wakes: Int = 0,
        // The number that the user chose, or 0 in Auto.
        val chosen: Int = 0,
        // Over mobile data, while the others used Wi-Fi.
        val secondBytes: Long = 0L,
        val secondProblem: String? = null,
        // IPv4 and IPv6, if the server has both.
        val addresses: String? = null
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
            reading.waiting,
            (reading.sleptMs - before.sleptMs).coerceAtLeast(0L)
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

        val slept = all.sumOf { it.sleptMs }
        if (slept * 5L > total) {
            return "weak network: no data came for minutes, so the " +
                "phone slept ${slept * 100L / total}% of the time"
        }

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

        // Counts that ran long enough to say something.
        val known = facts.measured
            .filter { it.seconds >= 5.0 }
            .sortedBy { it.workers }

        val most = known.lastOrNull()?.workers ?: 0

        // Not a limit if the server served clearly more for a while.
        if (
            facts.refusals > 0 && facts.finalTarget < facts.maximum &&
            most <= facts.finalTarget * 5 / 4
        ) {
            return "server: it refused more than about " +
                "${facts.finalTarget} connections"
        }

        // The count that was used most, compared with clearly more, or
        // with clearly fewer if there were none.
        val main = known.maxByOrNull { it.seconds } ?: return "unclear"
        val more = known.filter { it.workers >= main.workers * 3 / 2 }
            .filter { it.workers > main.workers }
        val fewer = known.filter { it.workers <= main.workers * 2 / 3 }

        val low = if (more.isNotEmpty()) listOf(main) else fewer
        val high = if (more.isNotEmpty()) more else listOf(main)

        if (low.isEmpty()) return "unclear"

        val gain = average(high) / average(low) - 1.0
        val compared = "${named(low)}, ${named(high)}"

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

    private fun average(of: List<FluxWorkerSearch.Measured>): Double =
        of.sumOf { it.bytesPerSecond * it.seconds } /
            of.sumOf { it.seconds }

    private fun named(of: List<FluxWorkerSearch.Measured>): String {

        val first = of.first().workers
        val last = of.last().workers

        return (if (first == last) "$first" else "$first to $last") +
            " connections ${speed(average(of))}"
    }

    /**
     * How much the speed changed although the number of connections
     * did not. A wide range points to the network or the server.
     */
    private fun steadiness(facts: Facts): String? {

        val main = facts.measured.maxByOrNull { it.seconds }
            ?: return null

        // At the end the file is checked, and nothing arrives. The last
        // period with data was only partly used.
        val speeds = periods()
            .dropLastWhile { it.bytes == 0L }
            .dropLast(1)
            .filter { it.target == main.workers && !it.waiting }
            .map { it.bytesPerSecond }
            .sorted()

        if (speeds.size < 10) return null

        return "With ${main.workers} connections the speed was mostly " +
            "${speed(speeds[speeds.size / 10])} to " +
            speed(speeds[speeds.size * 9 / 10])
    }

    fun text(facts: Facts): String = buildString {

        appendLine("Likely limit: ${verdict(facts)}")

        val all = periods()

        if (all.maxOfOrNull { it.heat } ?: 0 >= 3) {
            appendLine("The phone became hot. That can lower the speed.")
        }

        val slept = all.sumOf { it.sleptMs }
        if (slept >= 1_000L || facts.wakes > 0) {
            appendLine(
                "The phone slept ${slept / 1000L} s and was woken " +
                    "${facts.wakes} times to try again."
            )
        }

        if (facts.chosen > 0) {
            appendLine("Connections chosen by hand: ${facts.chosen}")
        }

        if (facts.secondBytes > 0L || facts.secondProblem != null) {
            appendLine(
                "Mobile data beside Wi-Fi: " + String.format(
                    Locale.US, "%.1f MB", facts.secondBytes / 1e6
                ) + (
                    facts.secondProblem?.let { " (ended: $it)" } ?: ""
                    )
            )
        }

        facts.addresses?.let { appendLine("Kind of address: $it") }

        facts.comparison?.let { appendLine("Speed test: $it") }

        steadiness(facts)?.let { appendLine(it) }

        if (facts.reasons.isNotEmpty()) {
            appendLine(
                "Retries: " + facts.reasons.entries
                    .sortedByDescending { it.value }
                    .joinToString("; ") { "${it.value} ${it.key}" }
            )
        }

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
                "write % | flush ms | heat | slept s"
        )

        for (line in all) {
            appendLine(
                String.format(
                    Locale.US,
                    "%d | %.1f | %d/%d | %s | %d | %d | %d | %d | %d",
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
                    line.heat,
                    line.sleptMs / 1000L
                )
            )
        }
    }.trimEnd()

    private fun speed(bytesPerSecond: Double): String =
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1e6)
}
