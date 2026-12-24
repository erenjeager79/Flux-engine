package com.flux.engine

import okhttp3.Call
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/**
 * Decides which address of a server the next connection uses.
 *
 * A server often has several IPv4 and IPv6 addresses, and each can have
 * another way through the network. No choice here is final:
 *
 * - Addresses are only compared while they are used at the same time.
 * - One is preferred if it was clearly faster in two comparisons, or
 *   very much faster in one. Connections over the others then move.
 * - From time to time, and after every collapse of the speed, one
 *   connection tries another address again.
 * - An address that does not answer rests for some minutes.
 *
 * All functions may be called from any thread.
 */
class FluxRoutes(
    private val nanoTime: () -> Long = { System.nanoTime() }
) {

    /** One address with everything known about it. */
    private class Place(val address: InetAddress, val letter: Char) {

        var bytes = 0L
        var seconds = 0.0

        // Comparisons in a row that it has lost clearly.
        var losses = 0
        var slow = false

        // It was used beside others for this long.
        var evidence = 0.0
        var usedAt = Long.MIN_VALUE

        // It has delivered data, and has not failed since.
        var works = false
        var deadUntil = Long.MIN_VALUE
    }

    /** One server name. A redirect can lead to another one. */
    private class Server {

        val places = LinkedHashMap<InetAddress, Place>()
        var preferred: Place? = null
        var choices = 0

        // The next connection should use another address.
        var other = false
        var nextTry = Long.MIN_VALUE
        var pause = TRY_NS
    }

    /** One connection. */
    private class Flow(
        val server: Server,
        val place: Place,
        val opened: Long
    ) {
        // Requests that receive data at the moment.
        var open = 0
        var call: Call? = null
        var shared = false

        var lastData = opened

        // Of the current comparison.
        var bytes = 0L
        var seconds = 0.0
        var since = opened

        fun update(now: Long) {
            val from = maxOf(since, opened + START_NS)
            if (open > 0 && now > from) seconds += (now - from) / 1e9
            since = now
        }

        val rate: Double
            get() = if (seconds > 0.0) bytes / seconds else 0.0
    }

    private val gate = Any()

    private val servers = HashMap<String, Server>()
    private val flows = LinkedHashMap<Any, Flow>()
    private var letters = 0

    private var compareFrom = Long.MIN_VALUE
    private var lastMove = Long.MIN_VALUE

    /** Why the preferred address changed, for the speed log. */
    @Volatile
    var onChange: ((String) -> Unit)? = null

    private fun place(server: Server, address: InetAddress): Place =
        server.places.getOrPut(address) {
            Place(address, 'A' + minOf(letters++, 25))
        }

    /**
     * The addresses for the next connection, the best one first. With
     * [spread] some connections use other addresses from the start.
     *
     * While nothing works yet, all are in the list, and OkHttp tries
     * them one after another. Later it is only one: OkHttp moves every
     * address on which a connection has ever broken to the end, and
     * would ignore this choice for the rest of the download.
     */
    fun order(
        name: String,
        usual: List<InetAddress>,
        spread: Boolean
    ): List<InetAddress> {

        synchronized(gate) {

            val now = nanoTime()
            val server = servers.getOrPut(name) { Server() }
            val places = usual.map { place(server, it) }

            if (places.size < 2) return usual

            val alive = places.filter { it.deadUntil <= now }
                .ifEmpty { places }

            val main = server.preferred?.takeIf { it in alive }
                ?: alive.first()

            server.choices++

            val others = alive.filter { it !== main }

            // The one that was not used for the longest time.
            val another = others.filter { !it.slow }
                .ifEmpty { others }
                .minByOrNull { it.usedAt }

            val first = when {

                another == null -> main

                server.other -> {
                    server.other = false
                    another
                }

                spread && server.preferred == null &&
                    server.choices % 3 == 0 -> another

                else -> main
            }

            first.usedAt = now

            val working = flows.values.any {
                it.server === server && now - it.lastData < ALIVE_NS &&
                    it.place.works
            }

            if (first.works || working) return listOf(first.address)

            return (
                listOf(first, main) + alive.filter { !it.slow } +
                    alive + places
                ).distinct().map { it.address }
        }
    }

    /** [address] did not answer while others deliver data. */
    fun failed(name: String, address: InetAddress) {

        synchronized(gate) {

            val now = nanoTime()
            val server = servers[name] ?: return

            server.places[address]?.works = false

            // Without any data the network is the reason.
            if (
                flows.values.none {
                    it.place.address != address &&
                        now - it.lastData < ALIVE_NS
                }
            ) return

            server.places[address]?.let {
                it.deadUntil = now + DEAD_NS
                if (server.preferred === it) server.preferred = null
            }
        }
    }

    /**
     * [connection] starts to receive an answer. [shared] means that
     * several requests use one connection.
     */
    fun opened(
        connection: Any,
        name: String,
        address: InetAddress,
        call: Call?,
        shared: Boolean = false
    ) {
        synchronized(gate) {

            val now = nanoTime()
            val server = servers.getOrPut(name) { Server() }

            val flow = flows.getOrPut(connection) {
                Flow(server, place(server, address), now)
            }

            flow.update(now)
            flow.open++
            flow.call = call
            flow.shared = shared
            flow.lastData = now
        }
    }

    fun received(connection: Any, count: Long) {

        synchronized(gate) {

            val flow = flows[connection] ?: return
            val now = nanoTime()

            flow.lastData = now
            flow.place.bytes += count
            flow.place.works = true

            if (now >= flow.opened + START_NS) flow.bytes += count

            if (compareFrom == Long.MIN_VALUE) compareFrom = now
            if (now - compareFrom >= COMPARE_NS) compare(now)
        }
    }

    /** The answer over [connection] ended. It may be used again. */
    fun closed(connection: Any) {

        synchronized(gate) {

            val flow = flows[connection] ?: return

            flow.update(nanoTime())
            flow.open = maxOf(flow.open - 1, 0)
            if (flow.open == 0) flow.call = null
        }
    }

    /** True if the connection should not be used for another request. */
    fun isLeaving(name: String, address: InetAddress): Boolean =
        synchronized(gate) {
            val server = servers[name] ?: return false
            server.preferred != null && server.places[address]?.slow == true
        }

    private fun compare(now: Long) {

        compareFrom = now

        for (flow in flows.values) {
            flow.update(now)
            flow.place.seconds += flow.seconds
        }

        for (server in servers.values) compare(server, now)

        for (flow in flows.values) {
            flow.bytes = 0L
            flow.seconds = 0.0
        }

        flows.values.removeAll { it.open == 0 && now - it.since > IDLE_NS }
    }

    private fun compare(server: Server, now: Long) {

        class Result(val place: Place, val each: Double, val count: Int)

        val busy = flows.values
            .filter { it.server === server && it.seconds >= ENOUGH }
            .groupBy { it.place }

        if (busy.size < 2) {
            for (place in busy.keys) place.evidence = 0.0
            return
        }

        val results = busy.mapNotNull { (place, list) ->

            place.evidence += list.sumOf { it.seconds }

            // The middle one, because single connections can be odd.
            val rates = list.map { it.rate }.sorted()

            Result(
                place,
                (rates[(rates.size - 1) / 2] + rates[rates.size / 2]) / 2.0,
                rates.size
            ).takeIf { it.count >= 2 || place.evidence >= ALONE_SECONDS }
        }

        val best = results.maxByOrNull { it.each } ?: return

        if (best.each <= 0.0) return

        for (result in results) {

            val place = result.place

            if (result === best) {
                place.losses = 0
                place.slow = false
                continue
            }

            // Two connections each say more than one against one.
            val clearly = if (minOf(result.count, best.count) >= 2) {
                CLEARLY
            } else {
                CLEARLY_ALONE
            }

            when {
                result.each * VERY_MUCH < best.each -> place.losses += 2
                result.each * clearly < best.each -> place.losses++
                else -> place.losses = 0
            }

            place.slow = place.losses >= 2
        }

        val before = server.preferred

        when {
            // Without a clear loser every address is fine.
            results.none { it.place.slow } -> Unit

            before == null || before.slow -> server.preferred = best.place
        }

        val after = server.preferred

        if (after !== before && after != null) {
            measured = true
            server.nextTry = now + TRY_SOON_NS
            server.pause = TRY_NS
            onChange?.invoke("address ${after.letter} is clearly faster")
        }
    }

    // True once a comparison has decided something.
    private var measured = false

    /** The preferred address of [name] if it was measured, or null. */
    fun preferred(name: String): InetAddress? = synchronized(gate) {
        servers[name]?.preferred?.address?.takeIf { measured }
    }

    /**
     * A request whose connection should be closed, so that its range
     * continues over another address. Null most of the time.
     */
    fun leaving(): Call? {

        synchronized(gate) {

            val now = nanoTime()

            if (
                lastMove != Long.MIN_VALUE && now - lastMove < MOVE_NS
            ) return null

            for (server in servers.values) {

                val preferred = server.preferred ?: continue

                val own = flows.values.filter {
                    it.server === server && it.open > 0 && !it.shared &&
                        it.call != null
                }

                val slow = own.firstOrNull { it.place.slow }

                if (slow != null) {
                    lastMove = now
                    return slow.call
                }

                // One of many looks for something better.
                if (
                    now < server.nextTry || server.other ||
                    server.places.size < 2 || own.size < 4 ||
                    own.any { it.place !== preferred }
                ) continue

                val untried = server.places.values.any {
                    it.usedAt == Long.MIN_VALUE && it.deadUntil <= now
                }

                for (place in server.places.values) {
                    place.losses = 0
                    place.slow = false
                }

                server.other = true
                server.nextTry = now +
                    if (untried) TRY_SOON_NS else server.pause
                if (!untried) {
                    server.pause = minOf(server.pause * 2, LONGEST_TRY_NS)
                }

                lastMove = now
                return own.minByOrNull { it.rate }?.call
            }

            return null
        }
    }

    /** The speed collapsed: the next connection uses another way. */
    fun tryAnother() {

        synchronized(gate) {

            for (server in servers.values) {

                server.other = true
                server.pause = TRY_NS
                server.nextTry = nanoTime() + TRY_NS

                for (place in server.places.values) {
                    place.losses = 0
                    place.slow = false
                }
            }
        }
    }

    /**
     * The new connection was much faster than the old ones, so others
     * may follow it to its address.
     */
    fun follow(call: Call?) {

        synchronized(gate) {

            val flow = flows.values.firstOrNull {
                call != null && it.call === call
            } ?: return

            val server = flow.server

            if (server.places.size < 2 || server.preferred === flow.place) {
                return
            }

            server.preferred = flow.place
            measured = true
            onChange?.invoke("address ${flow.place.letter} was faster")
        }
    }

    /** Another network has other routes. */
    fun networkChanged() {

        synchronized(gate) {
            for (server in servers.values) {
                server.preferred = null
                server.choices = 0
                server.other = false
                for (place in server.places.values) {
                    place.losses = 0
                    place.slow = false
                    place.works = false
                    place.evidence = 0.0
                    place.deadUntil = Long.MIN_VALUE
                    place.usedAt = Long.MIN_VALUE
                }
            }
            flows.clear()
            compareFrom = Long.MIN_VALUE
            measured = false
        }
    }

    /** Data of each address so far. Names no address. */
    fun bytes(): Map<Char, Long> = synchronized(gate) {
        servers.values.flatMap { it.places.values }
            .filter { it.bytes > 0L }
            .associate { it.letter to it.bytes }
    }

    /** For Diagnostics. Names no address. */
    fun report(): String? = synchronized(gate) {

        val now = nanoTime()

        for (flow in flows.values) flow.update(now)

        val used = servers.values.flatMap { server ->
            server.places.values.filter { it.bytes > 0L }
                .map { server to it }
        }

        if (used.isEmpty()) return null

        used.joinToString("; ") { (server, place) ->

            val seconds = place.seconds + flows.values
                .filter { it.place === place }.sumOf { it.seconds }

            val kind = if (place.address is Inet6Address) "IPv6" else "IPv4"

            "${place.letter} ($kind) " + String.format(
                Locale.US, "%.0f MB", place.bytes / 1e6
            ) + (
                if (seconds >= 1.0) {
                    String.format(
                        Locale.US, ", %.2f MB/s for each connection",
                        place.bytes / 1e6 / seconds
                    )
                } else {
                    ""
                }
                ) + if (server.preferred === place) ", preferred" else ""
        }
    }

    private companion object {

        const val SECOND = 1_000_000_000L

        // A new connection needs a moment to reach its speed.
        const val START_NS = 2L * SECOND

        const val COMPARE_NS = 5L * SECOND
        const val ENOUGH = 1.5
        const val ALONE_SECONDS = 9.0

        const val CLEARLY = 1.5
        const val CLEARLY_ALONE = 2.0
        const val VERY_MUCH = 3.0

        const val MOVE_NS = SECOND / 2
        const val TRY_SOON_NS = 10L * SECOND
        const val TRY_NS = 60L * SECOND
        const val LONGEST_TRY_NS = 240L * SECOND

        const val DEAD_NS = 300L * SECOND
        const val ALIVE_NS = 5L * SECOND
        const val IDLE_NS = 20L * SECOND
    }
}
