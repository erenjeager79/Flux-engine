package com.flux.engine

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FluxAddressChoiceTest {

    private val four = InetAddress.getByName("127.0.0.1")
    private val six = InetAddress.getByName("::1")

    private fun resolver(vararg addresses: InetAddress) = object : Dns {
        override fun lookup(hostname: String) = addresses.toList()
    }

    private val servers = mutableListOf<MockWebServer>()

    @After
    fun tearDown() = servers.forEach { it.shutdown() }

    private fun choice(
        known: Boolean? = null,
        dns: Dns = resolver(six, four),
        connects: (InetAddress, Int) -> Boolean
    ) = FluxAddressChoice(
        "a.example", 443, dns, known, connects = connects
    )

    private fun firstOf(choice: FluxAddressChoice) =
        choice.lookup("a.example").first()

    @Test
    fun oneKindOfAddressIsLeftAlone() {

        val attempts = AtomicInteger(0)

        for (only in listOf(four, six)) {
            val choice = choice(dns = resolver(only)) { _, _ ->
                attempts.incrementAndGet() > 0
            }
            assertEquals(listOf(only), choice.lookup("a.example"))
        }

        assertEquals(0, attempts.get())
    }

    @Test
    fun aDeadKindCostsLessThanASecond() {

        val choice = choice { address, _ ->
            if (address is Inet6Address) {
                Thread.sleep(3_000L)
                false
            } else {
                true
            }
        }

        val started = System.nanoTime()

        assertEquals(listOf(four, six), choice.lookup("a.example"))
        assertTrue(System.nanoTime() - started < 900_000_000L)
    }

    @Test
    fun aRefusedKindIsReplacedAtOnce() {

        val choice = choice { address, _ -> address !is Inet6Address }

        val started = System.nanoTime()

        assertEquals(four, firstOf(choice))
        assertTrue(System.nanoTime() - started < 200_000_000L)
    }

    @Test
    fun ipv6GoesFirstIfItAnswersInTime() {
        assertEquals(six, firstOf(choice { _, _ -> true }))
    }

    @Test
    fun someConnectionsTryTheOtherKind() {

        val choice = choice { _, _ -> true }

        // IPv4 is not known to work here. Only one connection tries it.
        assertEquals(
            listOf(six, four, six, six, six, six),
            List(6) { firstOf(choice) }
        )
    }

    @Test
    fun theResultOfAnEarlierDownloadIsUsed() {

        val choice = choice(known = false) { _, _ -> true }

        assertTrue(List(6) { firstOf(choice) }.all { it == four })

        // It is a memory, not a new result.
        assertNull(choice.result)

        // Another network has other routes.
        choice.networkChanged()
        assertEquals(six, firstOf(choice))
    }

    @Test
    fun aRememberedKindThatIsDeadIsForgotten() {

        val choice = choice(known = true) { address, _ ->
            address !is Inet6Address
        }

        assertEquals(four, firstOf(choice))
    }

    @Test
    fun withoutAnyAnswerNothingIsRemembered() {

        val attempts = AtomicInteger(0)

        val choice = choice { _, _ ->
            attempts.incrementAndGet()
            false
        }

        assertEquals(2, choice.lookup("a.example").size)
        assertEquals(2, choice.lookup("a.example").size)
        assertEquals(4, attempts.get())
    }

    @Test
    fun aServerThatNeverAnswersDoesNotDelayEveryConnection() {

        val attempts = AtomicInteger(0)

        val choice = choice(dns = resolver(four, six)) { _, _ ->
            attempts.incrementAndGet()
            false
        }

        // Then the order of the system is used at once. Every third
        // connection still tries the other kind.
        repeat(4) { choice.lookup("a.example") }
        assertEquals(4, attempts.get())
        assertEquals(four, firstOf(choice))

        choice.networkChanged()
        choice.lookup("a.example")
        assertEquals(6, attempts.get())
    }

    @Test
    fun anInterruptedLookupIsAnOrdinaryNetworkError() {

        val choice = choice { _, _ ->
            Thread.sleep(3_000L)
            false
        }

        var problem: Throwable? = null
        var stillInterrupted = false

        val thread = Thread {
            try {
                choice.lookup("a.example")
            } catch (error: Throwable) {
                problem = error
                stillInterrupted = Thread.currentThread().isInterrupted
            }
        }

        thread.start()
        Thread.sleep(100L)
        thread.interrupt()
        thread.join(2_000L)

        assertTrue("$problem", problem is IOException)
        assertTrue(stillInterrupted)
    }

    // ---- Real connections over both kinds ----

    private val data = ByteArray(48 * 1024 * 1024) {
        (1 + (it * 41L + it / 977) % 250).toByte()
    }

    private val bySix = CopyOnWriteArrayList<Long>()
    private val byFour = CopyOnWriteArrayList<Long>()

    private fun serve(
        address: InetAddress,
        port: Int,
        bytesPer10Ms: Long,
        times: MutableList<Long>
    ) = MockWebServer().also { server ->

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                times.add(System.nanoTime())

                val (from, to) = request.getHeader("Range")!!
                    .substringAfter('=').split('-').map { it.toInt() }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"one\"")
                    .setHeader(
                        "Content-Range", "bytes $from-$to/${data.size}"
                    )
                    .setBody(Buffer().write(data, from, to - from + 1))
                    .throttleBody(bytesPer10Ms, 10, TimeUnit.MILLISECONDS)
            }
        }

        server.start(address, port)
        servers.add(server)
    }

    /** Null if this computer has no IPv6. */
    private fun run(
        sixSpeed: Long,
        fourSpeed: Long
    ): FluxAddressChoice? {

        val port = try {
            serve(six, 0, sixSpeed, bySix).port
        } catch (_: IOException) {
            return null
        }

        serve(four, port, fourSpeed, byFour)

        val choice = FluxAddressChoice(
            "both.example", port, resolver(six, four)
        )

        val client = OkHttpClient.Builder()
            .dns(choice)
            .addNetworkInterceptor(choice)
            .build()

        val file = Files.createTempFile("flux-kind", ".bin").toFile()

        try {
            RandomAccessFile(file, "rw").use { target ->
                FluxEngine(client, 4).download(
                    Request.Builder()
                        .url("http://both.example:$port/f").build(),
                    4
                ) { _, _ -> target.channel }
            }
            assertArrayEquals(data, file.readBytes())
        } finally {
            client.connectionPool.evictAll()
            file.delete()
        }

        return choice
    }

    @Test
    fun aSlowRouteIsLeft() {

        val choice = run(3 * 1024L, 24 * 1024L) ?: return

        assertEquals(choice.report(), false, choice.result)

        // The first connections use IPv6, the last ones IPv4.
        assertTrue(bySix.isNotEmpty())
        assertTrue(byFour.last() > bySix.last())
    }

    @Test
    fun equalRoutesAreBothFine() {

        val choice = run(16 * 1024L, 16 * 1024L) ?: return

        assertNull(choice.report(), choice.result)
    }
}
