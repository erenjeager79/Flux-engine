package com.flux.engine

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Protocol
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

/**
 * Connects OkHttp with [FluxRoutes].
 *
 * Providers can route IPv4 and IPv6 very differently. OkHttp 4 takes
 * them in the given order, and tries the next one only after a long
 * timeout. So before the first connection both kinds may connect, the
 * second one a little later (RFC 8305). The one that connects goes
 * first. After that the speed of every single address decides.
 *
 * One object belongs to one download. With only one address it does
 * nothing.
 */
class FluxAddressChoice(
    private val host: String,
    private val port: Int,
    private val resolver: Dns = Dns.SYSTEM,

    // The result of an earlier download: true for IPv6. Only the first
    // guess, because it may be wrong today.
    known: Boolean? = null,
    private val nanoTime: () -> Long = { System.nanoTime() },
    private val connects: (InetAddress, Int) -> Boolean = ::canConnect,

    // Large files are worth trying several addresses from the start.
    private val spread: () -> Boolean = { true }
) : Dns, Interceptor {

    val routes = FluxRoutes(nanoTime)

    private val gate = Any()

    // The kind that connected first, for each server name.
    private val first = HashMap<String, Boolean>()

    // How often neither kind answered, for example because a redirect
    // leads to another port. Each such attempt costs seconds.
    private val unanswered = HashMap<String, Int>()

    private var guess: Boolean? = known

    @Volatile
    private var latest = host

    /** The kind of the address that was clearly faster, or null. */
    val result: Boolean?
        get() = routes.preferred(latest)?.let { it is Inet6Address }

    /** Another network has other routes. */
    fun networkChanged() {
        synchronized(gate) {
            first.clear()
            unanswered.clear()
            guess = null
        }
        routes.networkChanged()
    }

    override fun lookup(hostname: String): List<InetAddress> {

        val all = resolver.lookup(hostname)

        if (all.size < 2) return all

        latest = hostname

        val (six, four) = all.partition { it is Inet6Address }

        if (six.isEmpty() || four.isEmpty()) {
            return routes.order(hostname, all, spread())
        }

        val usual = all.first() is Inet6Address

        val reachable = synchronized(gate) {
            first[hostname] ?: usual.takeIf {
                (unanswered[hostname] ?: 0) >= MOST_UNANSWERED
            }
        } ?: race(hostname, six[0], four[0], usual)

        val guessed = synchronized(gate) { guess != null }

        return routes.order(
            hostname,
            if (reachable) six + four else four + six,
            !guessed && spread()
        )
    }

    /** Which kind connects first. True for IPv6. */
    private fun race(
        name: String,
        six: InetAddress,
        four: InetAddress,
        usual: Boolean
    ): Boolean {

        // Without a result the order of the system counts.
        val preferred = synchronized(gate) { guess } ?: usual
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
            if (connected != null && guess == !connected) guess = null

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

        val connection = chain.connection()
        val route = connection?.route()
        val address = route?.socketAddress?.address
            ?: return chain.proceed(chain.request())

        val name = route.address.url.host
        val asked = nanoTime()

        val response = try {
            chain.proceed(
                // Connections of a slow address end after this request.
                if (routes.isLeaving(name, address)) {
                    chain.request().newBuilder()
                        .header("Connection", "close").build()
                } else {
                    chain.request()
                }
            )
        } catch (error: IOException) {

            if (nanoTime() - asked >= NO_ANSWER_NANOS) {
                routes.failed(name, address)
            }

            throw error
        }

        val body = response.body ?: return response

        // An error page says nothing about speed.
        if (!response.isSuccessful) return response

        routes.opened(
            connection, name, address, chain.call(),
            connection.protocol() == Protocol.HTTP_2
        )

        val counted = object : ForwardingSource(body.source()) {

            private var closed = false

            override fun read(sink: Buffer, byteCount: Long): Long {

                val count = super.read(sink, byteCount)

                if (count > 0L) routes.received(connection, count)

                return count
            }

            override fun close() {

                if (!closed) {
                    closed = true
                    routes.closed(connection)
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

    /** For Diagnostics. Names no address. */
    fun report(): String? = routes.report()

    companion object {

        private const val HTTPS = 443
        private const val HEAD_START_MS = 250L
        private const val CONNECT_MS = 3_000
        private const val MOST_UNANSWERED = 2

        // Then this address rests, if others deliver data.
        private const val NO_ANSWER_NANOS = 5_000_000_000L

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
