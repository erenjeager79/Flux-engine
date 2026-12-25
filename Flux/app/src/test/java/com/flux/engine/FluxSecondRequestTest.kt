package com.flux.engine

import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Flux asks Android for to use mobile data beside Wi-Fi. */
class FluxSecondRequestTest {

    /**
     * Android refuses a request that names a state it only reports.
     * Until 0.9.2 mobile data could therefore never start.
     */
    @Test
    fun onlyAllowedCapabilitiesAreRequested() {

        val forbidden = listOf(
            NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING,
            NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL,
            NetworkCapabilities.NET_CAPABILITY_FOREGROUND,
            NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED,
            NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED
        )

        assertTrue(
            FluxSecondNetwork.REQUESTED
                .contains(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        )
        assertTrue(FluxSecondNetwork.REQUESTED.none { it in forbidden })
    }

    @Test
    fun roamingAndNoInternetAreStillRefused() {

        val roaming = NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING
        val validated = NetworkCapabilities.NET_CAPABILITY_VALIDATED

        assertNull(FluxSecondNetwork.problem { true })
        assertEquals(
            "mobile data is roaming",
            FluxSecondNetwork.problem { it != roaming }
        )
        assertTrue(
            FluxSecondNetwork.problem { it != validated }!!
                .startsWith("Android has not confirmed")
        )
    }

    @Test
    fun theReasonOfARefusalIsShort() {
        assertEquals(
            "SecurityException not allowed",
            FluxSecondNetwork.reason(SecurityException("not  allowed\n"))
        )
        assertTrue(
            FluxSecondNetwork.reason(
                IllegalArgumentException("x".repeat(500))
            ).length <= 120
        )
    }
}
