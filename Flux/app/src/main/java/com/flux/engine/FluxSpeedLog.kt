package com.flux.engine

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A small record of one download's speed, so that a normal download
 * shows what limits it. It never contains an address or a file name.
 *
 * It is filled by a timer and not by the threads that download.
 */
class FluxSpeedLog(
    private val capacity: Int = 360,
    // The clock when the download started, or 0 if it is not known.
    private val startedAt: Long = 0L,
    private val zone: ZoneId = ZoneId.systemDefault()
) {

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
        val sleptMs: Long = 0L,
        // Data of each server address, called A, B, C and so on.
        val addresses: Map<Char, Long> = emptyMap(),
        // Data of the second network, part of [bytes].
        val secondBytes: Long = 0L,
        // Connections that wait for data although others get some.
        val silent: Int = 0,
        // The user has paused it. Then [waiting] is true as well.
        val paused: Boolean = false,
        // Only while mobile data is used.
        val signal: FluxSignal? = null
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
        val sleptMs: Long = 0L,
        val addresses: Map<Char, Long> = emptyMap(),
        val secondBytes: Long = 0L,
        val silent: Int = 0,
        val pausedMs: Long = 0L,
        // At the end of the period.
        val signal: FluxSignal? = null
    ) {
        /** Without the time in which the user had paused it. */
        val wantedMs: Long
            get() = durationMs - pausedMs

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
            sleptMs = sleptMs + next.sleptMs,
            addresses = (addresses.keys + next.addresses.keys)
                .associateWith {
                    (addresses[it] ?: 0L) + (next.addresses[it] ?: 0L)
                },
            secondBytes = secondBytes + next.secondBytes,
            silent = maxOf(silent, next.silent),
            pausedMs = pausedMs + next.pausedMs,
            signal = next.signal ?: signal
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
        val addresses: String? = null,

        // Which app, network and protocol this was.
        val header: String = "",

        // Repairs after a collapse, and how many of them helped.
        val rescues: Int = 0,
        val rescuesHelped: Int = 0,

        // IPv4 or IPv6 for each letter in [Reading.addresses].
        val families: Map<Char, String> = emptyMap()
    )

    private val events = ArrayList<Pair<Long, String>>()

    /** Something happened at [elapsedMs]. [what] names no address. */
    @Synchronized
    fun event(elapsedMs: Long, what: String) {

        if (events.size >= MOST_EVENTS) {
            // The beginning and the end say most.
            events.removeAt(MOST_EVENTS / 2)
        }

        events.add(elapsedMs to what)
    }

    /** Average speed without the time in which nothing could arrive. */
    @Synchronized
    fun averageWhileDownloading(): Double {

        val busy = periods().filter { !it.waiting && it.bytes > 0L }
        val time = busy.sumOf { it.durationMs }

        return if (time > 0L) {
            busy.sumOf { it.bytes } * 1000.0 / time
        } else {
            0.0
        }
    }

    /**
     * True if the speed with [workers] connections was so even that it
     * says something about the server, and not about the signal.
     */
    fun isSteady(workers: Int): Boolean {

        val speeds = periods()
            .filter { it.target == workers && !it.waiting && it.bytes > 0L }
            .map { it.bytesPerSecond }
            .sorted()

        if (speeds.size < 2) return false

        return speeds[speeds.size / 10] >=
            speeds[(speeds.size - 1) * 9 / 10] * 0.5
    }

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
            // During a pause the phone is meant to sleep.
            if (reading.paused) {
                0L
            } else {
                (reading.sleptMs - before.sleptMs).coerceAtLeast(0L)
            },
            reading.addresses.mapValues { (address, bytes) ->
                (bytes - (before.addresses[address] ?: 0L))
                    .coerceAtLeast(0L)
            }.filterValues { it > 0L },
            (reading.secondBytes - before.secondBytes).coerceAtLeast(0L),
            reading.silent,
            if (reading.paused) reading.elapsedMs - before.elapsedMs else 0L,
            reading.signal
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

        // The user's own pauses limit nothing.
        val all = periods()
        val total = all.sumOf { it.wantedMs }

        if (total < 20_000L) return "unclear (the download was too short)"

        val slept = all.sumOf { it.sleptMs }
        if (slept * 5L > total) {
            return "weak network: no data came for minutes, so the " +
                "phone slept ${slept * 100L / total}% of the time"
        }

        val waiting = all.filter { it.waiting }.sumOf { it.wantedMs }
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

        if (facts.header.isNotEmpty()) appendLine(facts.header)

        if (startedAt > 0L) {
            appendLine("Started: ${at(0L, "d MMM yyyy, HH:mm:ss")}")
        }

        if (all.isNotEmpty()) {
            appendLine(
                "Average while downloading: " +
                    "${speed(averageWhileDownloading())}; total time " +
                    "${all.last().untilMs / 1000L} s"
            )

            val paused = all.sumOf { it.pausedMs }

            if (paused > 0L) {
                appendLine(
                    "You paused it for ${paused / 1000L} s. That is not " +
                        "an interruption."
                )
            }
        }

        if (facts.rescues > 0) {
            appendLine(
                "The speed collapsed ${facts.rescues} times. " + when {
                    facts.rescuesHelped > 0 ->
                        "New connections repaired it " +
                            "${facts.rescuesHelped} times"
                    else ->
                        "New connections were slow too: weak signal " +
                            "or server"
                }
            )
        }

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

        facts.addresses?.let { appendLine("Addresses: $it") }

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

        if (all.any { "mobile" in it.network }) {
            appendLine(SIGNAL_NOTE)
            appendLine()
        }

        appendLine(
            "clock | speed | target/active | network | signal | " +
                "time s | retries | " +
                "write % | flush ms | heat | slept s | " +
                "MB for each address | 2nd network MB/s | silent | " +
                "signal quality"
        )

        for (line in all) {
            appendLine(
                String.format(
                    Locale.US,
                    "%s | %.1f MB/s | %d/%d | %s | %s | %d | %d | %d" +
                        " | %d | %d | %d | %s | %.1f | %d | %s",
                    at(line.untilMs, "HH:mm:ss"),
                    line.bytesPerSecond / 1e6,
                    line.target,
                    line.active,
                    when {
                        line.pausedMs * 2L > line.durationMs ->
                            "paused by you"
                        line.waiting -> "waiting"
                        else -> line.network
                    },
                    line.signal?.strength() ?: "-",
                    line.untilMs / 1000L,
                    line.retries,
                    line.writeMs * 100L / (
                        line.durationMs * line.active.coerceAtLeast(1)
                        ).coerceAtLeast(1L),
                    line.flushMs,
                    line.heat,
                    line.sleptMs / 1000L,
                    addresses(line, facts),
                    line.secondBytes / 1e3 /
                        line.durationMs.coerceAtLeast(1L),
                    line.silent,
                    line.signal?.quality() ?: "-"
                )
            )
        }

        val happened = synchronized(this@FluxSpeedLog) { events.toList() }

        if (happened.isNotEmpty()) {

            appendLine()
            appendLine("clock | time s | event")

            for ((at, what) in happened) {
                appendLine(
                    String.format(
                        Locale.US, "%s | %.1f | %s",
                        at(at, "HH:mm:ss"), at / 1000.0, what
                    )
                )
            }
        }
    }.trimEnd()

    /** The phone's clock at [elapsedMs]. */
    private fun at(elapsedMs: Long, pattern: String): String =
        if (startedAt <= 0L) {
            "-"
        } else {
            DateTimeFormatter.ofPattern(pattern, Locale.US)
                .withZone(zone)
                .format(Instant.ofEpochMilli(startedAt + elapsedMs))
        }

    /** For example "IPv6 A100 B20, IPv4 C5", in MB. */
    private fun addresses(line: Line, facts: Facts): String =
        line.addresses.entries.sortedBy { it.key }
            .groupBy { facts.families[it.key].orEmpty() }
            .map { (family, entries) ->
                "$family " + entries.joinToString(" ") {
                    "${it.key}${it.value / 1_000_000L}"
                }
            }
            .joinToString(", ") { it.trim() }
            .ifEmpty { "-" }

    private fun speed(bytesPerSecond: Double): String =
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1e6)

    /**
     * The logs of the last downloads, so that several apps can be
     * compared before anything is copied.
     */
    class Store(private val directory: java.io.File) {

        private fun files() = directory.listFiles { file ->
            file.name.endsWith(".log")
        }.orEmpty().sortedByDescending { it.name }

        @Synchronized
        fun add(text: String, nowMs: Long = System.currentTimeMillis()) {

            directory.mkdirs()

            java.io.File(directory, "%015d.log".format(Locale.US, nowMs))
                .writeText(text.take(MOST_CHARACTERS))

            files().drop(KEPT).forEach { it.delete() }
        }

        /** Newest first. */
        @Synchronized
        fun all(): List<String> = files().take(KEPT)
            .mapNotNull { runCatching { it.readText() }.getOrNull() }
    }

    private companion object {
        const val MOST_EVENTS = 200
        const val MOST_CHARACTERS = 75_000
        const val KEPT = 5

        const val SIGNAL_NOTE =
            "A strong signal does not always mean fast internet. The " +
                "slow 700 MHz band often has a strong signal too. For " +
                "the band, keep checking \"NR Frequency\" on your " +
                "Phone info page: HIGH is the fast band, LOW the slow one."
    }
}
