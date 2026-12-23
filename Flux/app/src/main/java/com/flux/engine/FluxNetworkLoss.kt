package com.flux.engine

import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Owner airplane-mode report (round 12): toggling airplane
 * mode mid-transfer killed the download terminally. The
 * retry budget (3 attempts, sub-second delays) is sized
 * for transient server errors, not for radio-off periods.
 *
 * Network-loss failures are a different class: DNS down
 * ([UnknownHostException]), connection refused/unreachable
 * ([ConnectException], [NoRouteToHostException]), resets
 * ([SocketException]) and reads/connects that time out
 * while the radio is off ([SocketTimeoutException]).
 * Workers PARK on these (bounded exponential backoff,
 * attempts not consumed) until the network returns or the
 * user pauses/cancels — DM Pro-class behavior.
 *
 * TLS failures stay non-network-loss: SSLHandshakeException
 * extends SocketException, so the SSL checks must run
 * first and short-circuit to false.
 */
object FluxNetworkLoss {

    fun isNetworkLoss(e: Throwable?): Boolean {

        var cur = e

        while (cur != null) {

            if (cur is SSLHandshakeException ||
                cur is SSLPeerUnverifiedException
            ) {
                return false
            }

            if (cur is UnknownHostException ||
                cur is ConnectException ||
                cur is NoRouteToHostException ||
                cur is SocketTimeoutException ||
                cur is SocketException
            ) {
                return true
            }

            cur = cur.cause
        }

        return false
    }

    /**
     * The connection ended in the middle of an answer. Servers and
     * proxies do this to long downloads. A wrong certificate or an
     * answer that Flux itself rejects does not count.
     */
    fun isBroken(e: Throwable?): Boolean =
        generateSequence(e) { it.cause }.none {
            it is SSLHandshakeException ||
                it is SSLPeerUnverifiedException
        } && generateSequence(e) { it.cause }.any {
            it is EOFException ||
                it is SSLException ||
                it is StreamResetException ||
                it is ConnectionShutdownException ||
                it.message.orEmpty()
                    .startsWith("unexpected end of stream")
        }

    /**
     * Longest time without any useful data before a transfer stops.
     * Saved progress is kept, and an Android network callback can
     * continue it later. Short enough not to hold the phone awake
     * for hours beside a dead router.
     */
    const val MAX_NETWORK_WAIT_MS = 600_000L

    fun parkBudgetExceeded(accumulatedWaitMs: Long): Boolean =
        accumulatedWaitMs >= MAX_NETWORK_WAIT_MS

    /**
     * Parking backoff: 1s, 2s, 4s, 8s, 16s, then capped at
     * 30s. Worst-case added latency after the network
     * returns is one capped sleep plus connect time.
     */
    fun backoffMs(waitIndex: Int): Long {

        val step = waitIndex.coerceIn(0, 5)

        return minOf(1000L * (1L shl step), 30_000L)
    }
}
