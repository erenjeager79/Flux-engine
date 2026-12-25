package com.flux.engine

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A small record of one download's speed, so that a normal download
 * shows what limits it. It never contains an address or a file name.
 *
 * It is filled by a timer and not by the threads that download. The
 * text is written for the analysis of a speed problem: neighbouring
 * readings that say the same become one row, so it stays short.
 */
class FluxSpeedLog(
    private val capacity: Int = 720,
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
        val signal: FluxSignal? = null,
        // From the network, also what is thrown away or not saved yet.
        val receivedBytes: Long = 0L,
        // What other apps received since the phone was started.
        val otherBytes: Long = 0L,
        // New connections, and the time until they were ready.
        val opened: Int = 0,
        val openMs: Long = 0L,
        // Requests, and the time until the first byte of the answer.
        val answers: Int = 0,
        val answerMs: Long = 0L,
        // Wi-Fi signal in dBm.
        val wifi: Int? = null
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
        val signal: FluxSignal? = null,
        val receivedBytes: Long = 0L,
        val otherBytes: Long = 0L,
        val opened: Int = 0,
        val openMs: Long = 0L,
        val answers: Int = 0,
        val answerMs: Long = 0L,
        val wifi: Int? = null,
        // The slowest and the fastest single reading in it. Readings
        // that are too short to be sure do not count.
        val slowest: Double? = null,
        val fastest: Double? = null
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
            signal = next.signal ?: signal,
            receivedBytes = receivedBytes + next.receivedBytes,
            otherBytes = otherBytes + next.otherBytes,
            opened = opened + next.opened,
            openMs = openMs + next.openMs,
            answers = answers + next.answers,
            answerMs = answerMs + next.answerMs,
            wifi = next.wifi ?: wifi,
            slowest = listOfNotNull(slowest, next.slowest).minOrNull(),
            fastest = listOfNotNull(fastest, next.fastest).maxOrNull()
        )

        /** Paused, waiting, or the networks that were used. */
        val state: String
            get() = when {
                pausedMs * 2L > durationMs -> "paused"
                waiting -> "waiting"
                else -> network
            }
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
        val families: Map<Char, String> = emptyMap(),

        // Steps of the start and of the end, with their times.
        val start: String? = null,
        val end: String? = null,

        // Data of each connection number.
        val connections: List<Long> = emptyList(),

        // The networks, the SIM and Android's estimate of the line.
        val link: String? = null,

        // Other totals.
        val totals: String? = null,

        // What the log itself could not record.
        val problem: String? = null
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

        // A second without data is part of the speed. The time before
        // the first and after the last byte is not.
        val busy = periods()
            .dropWhile { it.bytes == 0L }
            .dropLastWhile { it.bytes == 0L }
            .filter { !it.waiting }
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

        val speeds = even()
            .filter { it.target == workers && !it.waiting && it.bytes > 0L }
            .map { it.bytesPerSecond }
            .sorted()

        if (speeds.size < 2) return false

        return speeds[speeds.size / 10] >=
            speeds[(speeds.size - 1) * 9 / 10] * 0.5
    }

    /** Periods of 5 s and more: single seconds always differ. */
    private fun even(): List<Line> {

        val result = ArrayList<Line>()

        for (line in periods()) {

            val before = result.lastOrNull()

            if (
                before != null && before.durationMs < EVEN_MS &&
                before.target == line.target && before.state == line.state
            ) {
                result[result.size - 1] = before + line
            } else {
                result.add(line)
            }
        }

        return result
    }

    // Data of the first and of the last seconds, each on its own.
    private val first = ArrayList<Line>()
    private val latest = ArrayDeque<Line>()
    private val without = ArrayDeque<Line>()

    private fun edges(line: Line) {

        if (first.size < EDGE) first.add(line)

        // Only the seconds up to the last byte belong to the end.
        without.addLast(line)

        if (line.bytes > 0L) {
            latest.addAll(without)
            without.clear()
        }

        while (without.size > EDGE) without.removeFirst()
        while (latest.size > EDGE) latest.removeFirst()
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
            reading.signal,
            (reading.receivedBytes - before.receivedBytes)
                .coerceAtLeast(0L),
            (reading.otherBytes - before.otherBytes).coerceAtLeast(0L),
            (reading.opened - before.opened).coerceAtLeast(0),
            (reading.openMs - before.openMs).coerceAtLeast(0L),
            (reading.answers - before.answers).coerceAtLeast(0),
            (reading.answerMs - before.answerMs).coerceAtLeast(0L),
            reading.wifi
        ).let {
            if (it.durationMs < SURE_MS) {
                it
            } else {
                it.copy(
                    slowest = it.bytesPerSecond, fastest = it.bytesPerSecond
                )
            }
        }

        edges(line)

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
        val speeds = even()
            .dropLastWhile { it.bytes == 0L }
            .dropLast(1)
            .filter { it.target == main.workers && !it.waiting }
            .map { it.bytesPerSecond }
            .sorted()

        if (speeds.size < 10) return null

        return "with ${main.workers} conn mostly " +
            "${number(speeds[speeds.size / 10])} to " +
            number(speeds[speeds.size * 9 / 10])
    }

    /** Paid when two neighbouring periods are shown as one row. */
    private fun cost(a: Line, b: Line): Double {

        val x = a.durationMs / 1000.0
        val y = b.durationMs / 1000.0

        val ratio = Math.log(
            (a.bytesPerSecond + 5e5) / (b.bytesPerSecond + 5e5)
        )

        return ratio * ratio * x * y / (x + y).coerceAtLeast(0.001) +
            (if (a.state != b.state) 1_000.0 else 0.0) +
            (if (a.target != b.target) 1.0 else 0.0)
    }

    /**
     * Periods with a similar speed become one row. The most different
     * ones stay apart if there would be more than [most] rows. Totals
     * stay exact.
     */
    fun rows(most: Int = MOST_ROWS): List<Line> {

        val rows = ArrayList(periods())

        if (rows.size < 2) return rows

        // An even download still shows how things change over time.
        val longest = (rows.sumOf { it.durationMs } / 12L)
            .coerceAtLeast(EVEN_MS)

        fun price(at: Int): Double {

            val a = rows[at]
            val b = rows[at + 1]
            val price = cost(a, b)

            return if (
                price <= SIMILAR && a.state != "paused" &&
                a.durationMs + b.durationMs > longest
            ) SIMILAR + price + 0.001 else price
        }

        val prices = ArrayList<Double>()
        for (i in 0 until rows.size - 1) prices.add(price(i))

        while (rows.size > 1) {

            var best = 0
            for (i in prices.indices) if (prices[i] < prices[best]) best = i

            if (rows.size <= most && prices[best] > SIMILAR) break

            rows[best] = rows[best] + rows[best + 1]
            rows.removeAt(best + 1)
            prices.removeAt(best)

            if (best < prices.size) prices[best] = price(best)
            if (best > 0) prices[best - 1] = price(best - 1)
        }

        return rows
    }

    /** Everything that is known, in at most [MOST_TEXT] characters. */
    @Synchronized
    fun text(facts: Facts): String {

        val head = head(facts)

        var rows = MOST_ROWS
        var happened = MOST_SHOWN

        while (true) {

            val text = (
                head + "\n\n" + table(rows(rows)) + happened(happened)
                ).trimEnd()

            if (text.length <= MOST_TEXT || rows <= 12) {
                return text.take(MOST_TEXT)
            }

            rows -= 4
            happened -= 4
        }
    }

    private fun head(facts: Facts): String = buildString {

        val all = periods()

        // The first line says enough for a download that was read before.
        append(
            listOfNotNull(
                at(0L, "d MMM yyyy HH:mm:ss").takeIf { startedAt > 0L },
                facts.header.takeIf { it.isNotEmpty() },
                all.lastOrNull()?.let {
                    "${it.untilMs / 1000L} s, average " +
                        speed(averageWhileDownloading())
                },
                "limit: ${verdict(facts)}"
            ).joinToString(" | ")
        )

        fun line(name: String, vararg parts: String?) {
            val known = parts.filter { !it.isNullOrEmpty() }
            if (known.isNotEmpty()) {
                append("\n$name: ${known.joinToString("; ")}")
            }
        }

        val seconds = all.dropWhile { it.bytes == 0L }
            .dropLastWhile { it.bytes == 0L }
            .filter { it.state != "paused" }
        val fastest = seconds.filter { it.fastest != null }
            .maxByOrNull { it.fastest!! }

        line(
            "speed MB/s",
            steadiness(facts),
            fastest?.let {
                "fastest second ${number(it.fastest!!)}" +
                    if (startedAt > 0L) {
                        " at ${at(it.untilMs, "HH:mm:ss")}"
                    } else {
                        ""
                    }
            },
            seconds.filter { it.bytes == 0L }.sumOf { it.durationMs }
                .takeIf { it > 0L }?.let { "without data ${it / 1000L} s" }
        )

        line(
            "tested conn=MB/s(s)",
            facts.measured.joinToString(" ") {
                "${it.workers}=${number(it.bytesPerSecond)}" +
                    "(${it.seconds.toInt()})"
            },
            facts.chosen.takeIf { it > 0 }?.let { "chosen by hand $it" },
            facts.refusals.takeIf { it > 0 }?.let { "server refused $it" },
            facts.comparison
        )

        line(
            "start", facts.start,
            first.takeIf { it.isNotEmpty() }?.let {
                "MB/s each second " + singles(it)
            }
        )

        line(
            "end", facts.end,
            latest.takeIf { it.isNotEmpty() }?.let {
                "MB/s each second to the last byte " + singles(it)
            }
        )

        line(
            "MB of connection 1, 2, ...",
            facts.connections.dropLastWhile { it == 0L }
                .joinToString(" ") { "${it / 1_000_000L}" }
        )

        line("addresses", facts.addresses)

        line("network", facts.link, range(all))

        if (facts.secondBytes > 0L || facts.secondProblem != null) {
            line(
                "mobile beside Wi-Fi",
                String.format(Locale.US, "%.1f MB", facts.secondBytes / 1e6),
                facts.secondProblem
            )
        }

        line(
            "retries",
            facts.reasons.entries.sortedByDescending { it.value }
                .joinToString("; ") { "${it.value} ${it.key}" },
            facts.rescues.takeIf { it > 0 }?.let {
                "speed collapsed ${it}x, new connections repaired it " +
                    "${facts.rescuesHelped}x"
            }
        )

        val slept = all.sumOf { it.sleptMs }
        val paused = all.sumOf { it.pausedMs }
        val time = all.filter { it.state != "paused" }
        val worked = time.sumOf {
            it.durationMs * it.active.coerceAtLeast(1)
        }.coerceAtLeast(1L)
        val asked = all.sumOf { it.answers }
        val opened = all.sumOf { it.opened }

        line(
            "phone",
            "writing ${time.sumOf { it.writeMs } * 100L / worked}% of the " +
                "connections' time",
            "flush ${all.sumOf { it.flushMs }} ms",
            "cpu " + time.sumOf { it.cpuMs } * 100L / (
                time.sumOf { it.durationMs } *
                    facts.cores.coerceAtLeast(1)
                ).coerceAtLeast(1L) + "%",
            "heat ${all.maxOfOrNull { it.heat } ?: 0} of 6",
            paused.takeIf { it > 0L }?.let { "paused by you ${it / 1000L} s" },
            if (slept >= 1_000L || facts.wakes > 0) {
                "slept ${slept / 1000L} s, woken ${facts.wakes}x"
            } else {
                null
            }
        )

        line(
            "requests",
            opened.takeIf { it > 0 }?.let {
                "$it connections opened, each " +
                    "${all.sumOf { line -> line.openMs } / it} ms"
            },
            asked.takeIf { it > 0 }?.let {
                "$it answered, first byte after " +
                    "${all.sumOf { line -> line.answerMs } / it} ms"
            },
            facts.totals
        )

        line("NOT RECORDED", facts.problem)

        if (all.any { "mobile" in it.network }) {
            append("\n$SIGNAL_NOTE")
        }
    }

    private fun singles(of: Collection<Line>): String =
        of.joinToString(" ") { number(it.bytesPerSecond) }

    /** Weakest, middle and strongest signal. */
    private fun range(all: List<Line>): String? = listOfNotNull(
        range("signal", all.mapNotNull { it.signal?.dbm }),
        range("Wi-Fi signal", all.mapNotNull { it.wifi })
    ).joinToString("; ").ifEmpty { null }

    private fun range(name: String, dbm: List<Int>): String? =
        dbm.sorted().takeIf { it.isNotEmpty() }?.let {
            "$name ${it.first()} to ${it.last()} dBm, middle " +
                "${it[it.size / 2]}"
        }

    private class Column(
        val name: String,
        // Too small to matter in every row: only the totals are shown.
        val matters: (Line) -> Boolean = { true },
        val value: (Line) -> String
    )

    private val columns = listOf(
        Column("until") {
            if (startedAt > 0L) {
                at(it.untilMs, "HH:mm:ss")
            } else {
                "${it.untilMs / 1000L}s"
            }
        },
        Column("s") { "${(it.durationMs + 500L) / 1000L}" },
        Column("MB/s") { number(it.bytesPerSecond) },
        Column("min-max") {
            if (it.slowest == null || it.fastest == null) {
                "-"
            } else {
                "${number(it.slowest)}-${number(it.fastest)}"
            }
        },
        Column("conn") { "${it.target}/${it.active}" },
        Column("net") { it.state },
        Column("dBm") { it.signal?.let { s -> "${s.dbm}${s.kind}" } ?: "-" },
        Column("SINR/RSRQ") {
            it.signal?.let { s ->
                "${s.sinr ?: ""}/${s.rsrq ?: ""}"
            }?.takeIf { text -> text != "/" } ?: "-"
        },
        Column("wifi") { it.wifi?.toString() ?: "-" },
        Column("MB per address") {
            it.addresses.entries.sortedBy { e -> e.key }
                .joinToString("") { e -> "${e.key}${e.value / 1_000_000L}" }
                .ifEmpty { "-" }
        },
        Column("2nd MB/s") { number(each(it, it.secondBytes)) },
        Column("silent") { "${it.silent}" },
        Column("retry") { "${it.retries}" },
        Column("opened") {
            if (it.opened == 0) "0" else "${it.opened}x${it.openMs / it.opened}ms"
        },
        Column("1st byte ms") {
            if (it.answers == 0) "-" else "${it.answerMs / it.answers}"
        },
        // Clearly more than was saved: repeated, or waiting for storage.
        Column(
            "received",
            { it.receivedBytes > it.bytes * 1.15 + 1e6 }
        ) { number(each(it, it.receivedBytes)) },
        Column(
            "other apps", { each(it, it.otherBytes) >= 2e5 }
        ) { number(each(it, it.otherBytes)) },
        Column("write%", { writing(it) >= 10L }) { "${writing(it)}" },
        Column(
            "flush ms", { it.flushMs * 10L >= it.durationMs }
        ) { "${it.flushMs}" },
        Column("heat") { "${it.heat}" },
        Column("slept", { it.sleptMs >= 1_000L }) {
            "${it.sleptMs / 1000L}"
        }
    )

    private fun each(line: Line, bytes: Long): Double =
        bytes * 1000.0 / line.durationMs.coerceAtLeast(1L)

    private fun writing(line: Line): Long = line.writeMs * 100L / (
        line.durationMs * line.active.coerceAtLeast(1)
        ).coerceAtLeast(1L)

    /** Columns that say the same in every row are named only once. */
    private fun table(rows: List<Line>): String {

        if (rows.isEmpty()) return "No reading yet"

        val used = columns.filter { rows.any(it.matters) }
            .map { it to rows.map(it.value) }

        val (same, different) = used.partition { (column, values) ->
            column.name !in ALWAYS && values.distinct().size == 1
        }

        return buildString {

            val constant = same
                .filter { (_, values) -> values[0] !in NOTHING }
                .joinToString(", ") { (column, values) ->
                    "${column.name} ${values[0]}"
                }

            if (constant.isNotEmpty()) append("In all rows: $constant\n")

            append(different.joinToString("|") { it.first.name })

            for (i in rows.indices) {
                append('\n')
                append(different.joinToString("|") { it.second[i] })
            }
        }
    }

    /** The same event is named once, with all its times. */
    private fun happened(most: Int): String {

        val all = synchronized(this) { events.toList() }
            .groupBy({ it.second }, { it.first }).entries.toList()

        if (all.isEmpty()) return ""

        // The beginning and the end say most.
        val shown = if (all.size <= most) {
            all
        } else {
            all.take(most / 4) + all.takeLast(most - most / 4)
        }

        return "\n\nevents:\n" + shown.joinToString("\n") { (what, times) ->

            val named = if (times.size <= MOST_TIMES) {
                times
            } else {
                times.take(2) + times.takeLast(MOST_TIMES - 2)
            }

            named.joinToString(" ") {
                if (startedAt > 0L) {
                    at(it, "HH:mm:ss")
                } else {
                    String.format(Locale.US, "%.1fs", it / 1000.0)
                }
            } + (if (times.size > 1) " (${times.size}x)" else "") + " $what"
        } + if (shown.size < all.size) {
            "\n${all.size - shown.size} other events are left out"
        } else {
            ""
        }
    }

    /** MB/s, with one digit after the point only while it matters. */
    private fun number(bytesPerSecond: Double): String {
        val value = bytesPerSecond / 1e6
        return when {
            value < 0.05 -> "0"
            else -> String.format(Locale.US, "%.1f", value)
        }
    }

    /** The phone's clock at [elapsedMs]. */
    private fun at(elapsedMs: Long, pattern: String): String =
        if (startedAt <= 0L) {
            "-"
        } else {
            DateTimeFormatter.ofPattern(pattern, Locale.US)
                .withZone(zone)
                .format(Instant.ofEpochMilli(startedAt + elapsedMs))
        }

    private fun speed(bytesPerSecond: Double): String =
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1e6)

    /**
     * The logs of the last downloads, so that several apps can be
     * compared before anything is copied.
     */
    class Store(private val directory: java.io.File) {

        // The log of the running download, if Android ends the app.
        private val running = java.io.File(directory, "running.txt")

        // Names of the logs that were copied completely.
        private val copied = java.io.File(directory, "copied.txt")

        private fun files() = directory.listFiles { file ->
            file.name.endsWith(".log")
        }.orEmpty().sortedByDescending { it.name }

        @Synchronized
        fun add(text: String, nowMs: Long = System.currentTimeMillis()) {

            directory.mkdirs()

            java.io.File(directory, "%015d.log".format(Locale.US, nowMs))
                .writeText(text.take(MOST_CHARACTERS))

            running.delete()

            files().drop(KEPT).forEach { it.delete() }
        }

        /** Keeps [text] in case that the app is ended. */
        @Synchronized
        fun keep(text: String) {

            directory.mkdirs()

            val next = java.io.File(directory, "running.new")

            next.writeText(text.take(MOST_CHARACTERS))
            next.renameTo(running)
        }

        /** Only while no download runs: the app was ended during one. */
        @Synchronized
        fun recover() {

            if (!running.exists()) return

            val text = runCatching { running.readText() }.getOrNull()
            val time = running.lastModified()

            if (text.isNullOrBlank()) running.delete() else {
                add(
                    "$text\nThe app was ended here, by Android or by " +
                        "you. The last seconds are missing.",
                    time
                )
            }
        }

        /** Newest first. */
        @Synchronized
        fun all(): List<String> = files().take(KEPT)
            .mapNotNull { runCatching { it.readText() }.getOrNull() }

        /**
         * Newest first, to be copied. Those that were copied before are
         * only one line, but the newest log is always complete.
         * [newer]: the log of a running download comes before these.
         */
        @Synchronized
        fun fresh(newer: Boolean): List<String> {

            val names = runCatching { copied.readLines() }
                .getOrDefault(emptyList())

            val files = files().take(KEPT)

            val texts = files.mapIndexedNotNull { index, file ->

                val text = runCatching { file.readText() }.getOrNull()

                if (file.name in names && (newer || index > 0)) {
                    text?.lineSequence()?.first()?.plus(COPIED)
                } else {
                    text
                }
            }

            runCatching { copied.writeText(files.joinToString("\n") { it.name }) }

            return texts
        }
    }

    private companion object {
        const val MOST_EVENTS = 200
        const val MOST_CHARACTERS = 20_000
        const val KEPT = 5

        // Of one log, for the clipboard.
        const val MOST_TEXT = 5_000
        const val MOST_ROWS = 40
        const val MOST_SHOWN = 40
        const val MOST_TIMES = 6

        const val EDGE = 10
        const val EVEN_MS = 5_000L
        const val SURE_MS = 500L

        // Neighbours that differ less than this are one row: about 60 s
        // with 10 MB/s and 60 s with 11.5 MB/s.
        const val SIMILAR = 0.5

        const val COPIED = " | (copied before; hold the button for all of it)"

        val ALWAYS = setOf("until", "s", "MB/s")
        val NOTHING = setOf("0", "-")

        const val SIGNAL_NOTE =
            "A strong signal does not always mean fast internet. Band: " +
                "\"NR Frequency\" on the Phone info page, HIGH is the " +
                "fast band, LOW the slow one."
    }
}
