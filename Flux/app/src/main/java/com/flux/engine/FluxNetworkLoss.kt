package com.flux.engine

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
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
     * Total per-lease network-wait budget (round 12
     * refinement): parking is unbounded in spirit
     * (DM Pro-class), but a hard accumulated cap keeps
     * semantics testable and prevents a permanently
     * dead route from parking a transfer forever with
     * no terminal state. 180 s covers airplane toggles
     * and DNS revalidation by two orders of magnitude;
     * beyond it the existing counted-retry path runs
     * and the durable session preserves bytes for a
     * manual (or next-launch) resume.
     */
    const val MAX_NETWORK_WAIT_MS = 180_000L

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
