package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Round 12 (owner airplane-mode report): network-loss
 * classification decides park-vs-retry-budget. TLS and
 * generic failures must never park.
 */
class FluxNetworkLossTest {

    @Test
    fun dnsFailureIsNetworkLoss() {
        assertTrue(
            FluxNetworkLoss.isNetworkLoss(
                UnknownHostException("host")
            )
        )
    }

    @Test
    fun connectAndRouteFailuresAreNetworkLoss() {
        assertTrue(
            FluxNetworkLoss.isNetworkLoss(
                ConnectException("Network is unreachable")
            )
        )
        assertTrue(
            FluxNetworkLoss.isNetworkLoss(
                NoRouteToHostException("10.0.0.1")
            )
        )
    }

    @Test
    fun resetAndTimeoutAreNetworkLoss() {
        assertTrue(
            FluxNetworkLoss.isNetworkLoss(
                SocketException("Connection reset")
            )
        )
        assertTrue(
            FluxNetworkLoss.isNetworkLoss(
                SocketTimeoutException("read timed out")
            )
        )
    }

    @Test
    fun tlsFailuresAreNotNetworkLoss() {
        // SSLHandshakeException extends SocketException;
        // classification must still say false.
        assertFalse(
            FluxNetworkLoss.isNetworkLoss(
                SSLHandshakeException("bad cert")
            )
        )
        assertFalse(
            FluxNetworkLoss.isNetworkLoss(
                SSLPeerUnverifiedException("peer")
            )
        )
    }

    @Test
    fun genericIoAndNullAreNotNetworkLoss() {
        assertFalse(
            FluxNetworkLoss.isNetworkLoss(
                IOException("disk full")
            )
        )
        assertFalse(FluxNetworkLoss.isNetworkLoss(null))
    }

    @Test
    fun wrappedCauseIsUnwrapped() {
        val wrapped = IOException(
            "failed to connect",
            UnknownHostException("host")
        )
        assertTrue(FluxNetworkLoss.isNetworkLoss(wrapped))
    }

    @Test
    fun parkBudgetIsBounded() {

        // Parking must be generous (airplane toggles)
        // yet finite: at/after the cap the counted
        // retry path (and ultimately a resumable
        // terminal state) takes over.
        assertFalse(
            FluxNetworkLoss.parkBudgetExceeded(0L)
        )
        assertFalse(
            FluxNetworkLoss.parkBudgetExceeded(
                FluxNetworkLoss.MAX_NETWORK_WAIT_MS - 1L
            )
        )
        assertTrue(
            FluxNetworkLoss.parkBudgetExceeded(
                FluxNetworkLoss.MAX_NETWORK_WAIT_MS
            )
        )
        assertTrue(
            FluxNetworkLoss.MAX_NETWORK_WAIT_MS >=
                120_000L
        )
    }

    @Test
    fun backoffEscalatesAndCaps() {
        assertEquals(1_000L, FluxNetworkLoss.backoffMs(0))
        assertEquals(2_000L, FluxNetworkLoss.backoffMs(1))
        assertEquals(4_000L, FluxNetworkLoss.backoffMs(2))
        assertEquals(8_000L, FluxNetworkLoss.backoffMs(3))
        assertEquals(16_000L, FluxNetworkLoss.backoffMs(4))
        assertEquals(30_000L, FluxNetworkLoss.backoffMs(5))
        assertEquals(30_000L, FluxNetworkLoss.backoffMs(99))
        assertEquals(1_000L, FluxNetworkLoss.backoffMs(-3))
    }
}
