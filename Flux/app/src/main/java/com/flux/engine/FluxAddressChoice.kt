package com.flux.engine

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * Uses the faster one of a server's IPv4 and IPv6 addresses.
 *
 * Providers can route the two very differently. OkHttp 4 takes them in
 * the given order, and tries the next one only after a long timeout.
 *
 * - Before the first connection both kinds may connect, the second one
 *   a little later (RFC 8305). The one that connects goes first.
 * - Then some connections use the other kind. If one kind delivers
 *   clearly more for each connection, only that one is used.
 *
 * One object belongs to one download. With only one kind of address it
 * does nothing.
 */
class FluxAddressChoice(
    private val host: String,
    private val port: Int,
    private val resolver: Dns = Dns.SYSTEM,

    // The result of an earlier download: true for IPv6.
    private val known: Boolean? = null,
    private val nanoTime: () -> Long = { System.nanoTime() },
    private val connects: (InetAddress, Int) -> Boolean = ::canConnect
) : Dns, Interceptor {

    /** Data over one kind of address. */
    private inner class Kind {

        var bytes = 0L
        var open = 0
        var seconds = 0.0
        private var since = nanoTime()

        fun update() {
            val now = nanoTime()
            seconds += open * (now - since) / 1e9
            since = now
        }

        val rate: Double
            get() = if (seconds > 0.0) bytes / seconds else 0.0
    }

    private val gate = Any()

    private val old = Kind()
    private val new = Kind()

    // The kind that connected first, for each server name.
    private val first = HashMap<String, Boolean>()

    // How often neither kind answered, for example because a redirect
    // leads to another port. Each such attempt costs seconds.
    private val unanswered = HashMap<String, Int>()
    private var lookups = 0
    private var bothSince: Long? = null

    // Set once the speeds are compared, or were in an earlier download.
    private var faster: Boolean? = known
    private var compared = known != null
    private var measured = false

    /** The kind that was clearly faster in this download, or null. */
    val result: Boolean?
        get() = synchronized(gate) { faster.takeIf { measured } }

    /** Another network has other routes. */
    fun networkChanged() {
        synchronized(gate) {
            first.clear()
            unanswered.clear()
            faster = null
            compared = false
            measured = false
            bothSince = null
            lookups = 0
            for (kind in listOf(old, new)) {
                kind.update()
                kind.bytes = 0L
                kind.seconds = 0.0
            }
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {

        val all = resolver.lookup(hostname)
        val (six, four) = all.partition { it is Inet6Address }

        if (six.isEmpty() || four.isEmpty()) return all

        val usual = all.first() is Inet6Address

        val reachable = synchronized(gate) {
            first[hostname] ?: usual.takeIf {
                (unanswered[hostname] ?: 0) >= MOST_UNANSWERED
            }
        } ?: race(hostname, six[0], four[0], usual)

        val useSix = synchronized(gate) {

            lookups++

            faster ?: if (!compared && lookups % 3 == 0) {
                !reachable
            } else {
                reachable
            }
        }

        return if (useSix) six + four else four + six
    }

    /** Which kind connects first. True for IPv6. */
    private fun race(
        name: String,
        six: InetAddress,
        four: InetAddress,
        usual: Boolean
    ): Boolean {

        // Without a result the order of the system counts.
        val preferred = synchronized(gate) { faster } ?: usual
        val lock = Object()
        var winner: Boolean? = null
        var failed = 0

        fun attempt(isSix: Boolean) {

            Thread({

                val connected = connects(
                    if (isSix) six else four,
                    if (name == host) port else HTTPS
                )

                synchronized(lock) {
                    if (!connected) {
                        failed++
                    } else if (winner == null) {
                        winner = isSix
                    }
                    lock.notifyAll()
                }
            }, "flux-address").apply { isDaemon = true }.start()
        }

        fun wait(attempts: Int, millis: Long) {

            val deadline = System.nanoTime() + millis * 1_000_000L

            synchronized(lock) {
                while (winner == null && failed < attempts) {
                    val left =
                        (deadline - System.nanoTime()) / 1_000_000L
                    if (left <= 0L) return
                    try {
                        lock.wait(left)
                    } catch (_: InterruptedException) {
                        // OkHttp only expects an IOException here.
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Interrupted")
                    }
                }
            }
        }

        attempt(preferred)
        wait(1, HEAD_START_MS)

        if (synchronized(lock) { winner } == null) {
            attempt(!preferred)
            wait(2, CONNECT_MS.toLong())
        }

        val connected = synchronized(lock) { winner }

        return synchronized(gate) {

            // The remembered kind does not work at the moment.
            if (connected != null && faster == !connected) faster = null

            // Without any answer the normal attempts decide.
            (connected ?: preferred).also {
                if (connected != null) {
                    first[name] = it
                } else {
                    unanswered[name] = (unanswered[name] ?: 0) + 1
                }
            }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {

        val address = chain.connection()?.route()?.socketAddress?.address
            ?: return chain.proceed(chain.request())

        val isSix = address is Inet6Address

        // Connections of the slower kind end after this request.
        val leaving = synchronized(gate) { faster == !isSix }

        val response = chain.proceed(
            if (leaving) {
                chain.request().newBuilder()
                    .header("Connection", "close").build()
            } else {
                chain.request()
            }
        )

        val body = response.body ?: return response
        val kind = if (isSix) new else old

        synchronized(gate) {
            kind.update()
            kind.open++
        }

        val counted = object : ForwardingSource(body.source()) {

            private var closed = false

            override fun read(sink: Buffer, byteCount: Long): Long {

                val count = super.read(sink, byteCount)

                if (count > 0L) received(kind, count)

                return count
            }

            override fun close() {

                synchronized(gate) {
                    if (!closed) {
                        closed = true
                        kind.update()
                        kind.open--
                    }
                }

                super.close()
            }
        }

        return response.newBuilder()
            .body(
                counted.buffer().asResponseBody(
                    body.contentType(), body.contentLength()
                )
            )
            .build()
    }

    private fun received(kind: Kind, count: Long) {

        synchronized(gate) {

            kind.bytes += count

            if (compared || old.open == 0 || new.open == 0) return

            val now = nanoTime()
            val since = bothSince

            if (since == null) {
                // The first bytes include opening the connections.
                bothSince = now
                for (each in listOf(old, new)) {
                    each.update()
                    each.bytes = 0L
                    each.seconds = 0.0
                }
                return
            }

            if (now - since < COMPARE_NANOS) return

            old.update()
            new.update()

            if (minOf(old.seconds, new.seconds) < COMPARE_SECONDS) return

            val best = maxOf(old, new, compareBy { it.rate })

            // A little data says little, unless there is never more.
            if (
                best.bytes < COMPARE_BYTES &&
                now - since < LONGEST_COMPARE_NANOS
            ) return

            compared = true

            val other = if (best === old) new else old

            if (best.rate >= other.rate * CLEARLY) {
                faster = best === new
                measured = true
            }
        }
    }

    /** For Diagnostics. Names no address. */
    fun report(): String? = synchronized(gate) {

        old.update()
        new.update()

        fun speed(kind: Kind) = String.format(
            Locale.US, "%.2f MB/s", kind.rate / 1e6
        )

        when {
            old.seconds == 0.0 && new.seconds == 0.0 -> null

            new.seconds == 0.0 -> "IPv4 only"
            old.seconds == 0.0 -> "IPv6 only"

            else -> "for each connection IPv4 ${speed(old)}, " +
                "IPv6 ${speed(new)}; " + when {
                    faster == null -> "no clear difference"
                    faster == true -> "IPv6 used"
                    else -> "IPv4 used"
                }
        }
    }

    companion object {

        private const val HTTPS = 443
        private const val HEAD_START_MS = 250L
        private const val CONNECT_MS = 3_000
        private const val MOST_UNANSWERED = 2

        private const val COMPARE_NANOS = 5_000_000_000L
        private const val LONGEST_COMPARE_NANOS = 20_000_000_000L
        private const val COMPARE_SECONDS = 5.0
        private const val COMPARE_BYTES = 8_000_000L
        private const val CLEARLY = 1.5

        private fun canConnect(address: InetAddress, port: Int) = try {
            Socket().use {
                it.connect(InetSocketAddress(address, port), CONNECT_MS)
            }
            true
        } catch (_: IOException) {
            false
        } catch (_: RuntimeException) {
            // For example no permission for this network.
            false
        }
    }
}
