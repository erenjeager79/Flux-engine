package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class FluxRoutesTest {

    private val addresses = listOf(
        "2001:db8::1", "2001:db8::2", "192.0.2.1", "192.0.2.2"
    ).map { InetAddress.getByName(it) }

    private var now = 1L
    private val routes = FluxRoutes { now }
    private val client = OkHttpClient()
    private val events = mutableListOf<String>()

    init {
        routes.onChange = { events.add(it) }
    }

    private fun call(): Call = client.newCall(
        Request.Builder().url("https://a.example/").build()
    )

    private fun next(spread: Boolean = false) =
        routes.order("a.example", addresses, spread).first()

    /** One open connection to each address of [speeds], in MB/s. */
    private fun run(seconds: Int, speeds: Map<String, Pair<Int, Double>>) {
        repeat(seconds * 2) {
            now += 500_000_000L
            for ((name, value) in speeds) {
                routes.received(name, (value.second * 5e5).toLong())
            }
        }
    }

    private fun open(vararg which: Int): Map<Int, Call> =
        which.withIndex().associate { (index, address) ->
            index to call().also {
                routes.opened("c$index", "a.example", addresses[address], it)
            }
        }

    @Test
    fun aSlowAddressIsLeftAndItsConnectionsMove() {

        val calls = open(0, 0, 2, 2)

        run(
            14, mapOf(
                "c0" to (0 to 1.0), "c1" to (0 to 1.1),
                "c2" to (2 to 4.0), "c3" to (2 to 4.5)
            )
        )

        assertEquals(addresses[2], routes.preferred("a.example"))
        assertEquals(addresses[2], next())
        assertTrue(routes.isLeaving("a.example", addresses[0]))
        assertFalse(routes.isLeaving("a.example", addresses[2]))
        assertTrue(routes.leaving() in listOf(calls[0], calls[1]))

        // One after another, not all at once.
        assertNull(routes.leaving())
        assertEquals(1, events.size)
    }

    @Test
    fun equalButUnevenConnectionsDecideNothing() {

        open(0, 0, 2, 2)

        run(
            60, mapOf(
                "c0" to (0 to 2.0), "c1" to (0 to 4.0),
                "c2" to (2 to 2.6), "c3" to (2 to 4.4)
            )
        )

        assertNull(routes.preferred("a.example"))
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun oneShortComparisonIsNotEnough() {

        open(0, 0, 2, 2)

        run(
            6, mapOf(
                "c0" to (0 to 2.0), "c1" to (0 to 2.0),
                "c2" to (2 to 4.0), "c3" to (2 to 4.0)
            )
        )

        assertNull(routes.preferred("a.example"))
    }

    @Test
    fun aWrongChoiceIsCorrected() {

        open(0, 0, 2, 2)

        run(
            14, mapOf(
                "c0" to (0 to 1.0), "c1" to (0 to 1.0),
                "c2" to (2 to 5.0), "c3" to (2 to 5.0)
            )
        )
        assertEquals(addresses[2], next())

        // Now the preferred address becomes the slow one.
        run(
            14, mapOf(
                "c0" to (0 to 5.0), "c1" to (0 to 5.0),
                "c2" to (2 to 1.0), "c3" to (2 to 1.0)
            )
        )
        assertEquals(addresses[0], routes.preferred("a.example"))
        assertEquals(2, events.size)
    }

    @Test
    fun twoAddressesOfOneKindAreDifferent() {

        open(2, 2, 3, 3)

        run(
            14, mapOf(
                "c0" to (2 to 1.0), "c1" to (2 to 1.0),
                "c2" to (3 to 6.0), "c3" to (3 to 6.0)
            )
        )

        assertEquals(addresses[3], next())
    }

    @Test
    fun aDeadAddressRestsOnlyWhileOthersWork() {

        // Nothing works: the network is the reason.
        assertEquals(addresses[0], next())
        routes.failed("a.example", addresses[0])
        assertEquals(addresses[0], next())

        open(2)
        routes.received("c0", 1_000L)
        routes.failed("a.example", addresses[0])
        assertNotEquals(addresses[0], next())

        // Only one, because OkHttp would change the order.
        assertEquals(1, routes.order("a.example", addresses, false).size)

        // It is still tried when all others fail as well.
        now += 6_000_000_000L
        for (address in addresses) routes.failed("a.example", address)
        assertEquals(
            addresses.toSet(),
            routes.order("a.example", addresses, false).toSet()
        )

        now += 301_000_000_000L
        assertEquals(addresses[0], next())
    }

    @Test
    fun aCollapseTriesAnotherAddressOnce() {

        assertEquals(addresses[0], next())
        routes.tryAnother()
        assertNotEquals(addresses[0], next())
        assertEquals(addresses[0], next())
    }

    @Test
    fun othersFollowAFasterConnection() {

        val calls = open(0, 3)

        routes.follow(calls[1])

        assertEquals(addresses[3], next())
    }

    @Test
    fun anotherNetworkStartsWithoutAnOpinion() {

        val calls = open(0, 3)
        routes.follow(calls[1])
        routes.networkChanged()

        assertNull(routes.preferred("a.example"))
        assertEquals(addresses[0], next())
    }

    @Test
    fun oneAddressIsNeverDelayedOrChanged() {

        val one = addresses.take(1)

        repeat(5) {
            assertSame(one, routes.order("b.example", one, true))
        }
        assertNull(routes.leaving())
    }

    @Test
    fun theReportNamesNoAddress() {

        open(0, 2)
        run(10, mapOf("c0" to (0 to 1.0), "c1" to (2 to 5.0)))
        run(10, mapOf("c0" to (0 to 1.0), "c1" to (2 to 5.0)))

        val text = routes.report() + events + routes.bytes()

        assertTrue(text, "A (IPv6)" in text && "B (IPv4)" in text)
        assertFalse(text, "2001" in text || "192" in text || "db8" in text)
        assertFalse(text, "example" in text)
    }

    private var number = 0

    /** What the runner's timer does twice a second. */
    private fun live(
        seconds: Int, flows: MutableMap<String, Pair<Int, Double>>,
        calls: MutableMap<Int, Call>, movedTo: Int, movedSpeed: Double
    ) {
        repeat(seconds * 2) {
            now += 500_000_000L
            for ((name, value) in flows) {
                routes.received(name, (value.second * 5e5).toLong())
            }
            val leaving = routes.leaving() ?: return@repeat
            val index = calls.entries.first { it.value === leaving }.key
            routes.closed(flows.keys.elementAt(index))
            calls[index] = call()

            // A new connection, in the same place of the list.
            val all = flows.toList().toMutableList()
            all[index] = "n${number++}" to (movedTo to movedSpeed)
            flows.clear()
            flows.putAll(all)
            routes.opened(
                all[index].first, "a.example", addresses[movedTo],
                calls[index]
            )
        }
    }

    @Test
    fun leavingAnAddressIsUndoneIfTheTotalFalls() {

        val calls = open(0, 0, 2, 2).toMutableMap()
        val flows = mutableMapOf(
            "c0" to (0 to 2.0), "c1" to (0 to 2.0),
            "c2" to (2 to 5.0), "c3" to (2 to 5.0)
        )

        // The better address is full already: a third connection
        // there brings nothing, so the total falls from 14 to 10.
        live(40, flows, calls, 2, 0.0)

        assertTrue("$events", events.any { "all addresses" in it })
        assertNull(routes.preferred("a.example"))
        assertFalse(routes.isLeaving("a.example", addresses[0]))
        assertEquals(
            "both connections were moved once", 2, flows.values.count {
                it.second == 0.0
            }
        )
    }

    @Test
    fun aMoveThatHelpsIsCompleted() {

        val calls = open(0, 0, 2, 2).toMutableMap()
        val flows = mutableMapOf(
            "c0" to (0 to 1.0), "c1" to (0 to 1.0),
            "c2" to (2 to 5.0), "c3" to (2 to 5.0)
        )

        live(60, flows, calls, 2, 5.0)

        assertEquals(addresses[2], routes.preferred("a.example"))
        assertTrue("$flows", flows.values.all { it.first == 2 })
        assertFalse("$events", events.any { "all addresses" in it })
    }

    @Test
    fun manyAddressesKeepDifferentLetters() {

        for (i in 1..60) {
            routes.opened(
                "m$i", "a.example",
                InetAddress.getByName("192.0.2.$i"), call()
            )
            routes.received("m$i", 1_000L)
        }

        assertEquals(53, routes.bytes().size)
        assertEquals(60_000L, routes.bytes().values.sum())
        assertEquals("IPv4", routes.families()['A'])
    }
}
