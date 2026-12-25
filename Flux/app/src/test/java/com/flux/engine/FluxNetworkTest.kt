package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F4.8 network policy + authority (P14 SS08–SS10): the
 * reference decision matrix, no silent cellular under
 * wifi-only, fail-closed before first observation, and
 * generation bumps only on relevant changes so adaptive
 * trials are invalidated exactly when the network changes.
 */
class FluxNetworkTest {

    private fun snapshot(
        available: Boolean = true,
        internetCapability: Boolean = true,
        validated: Boolean = true,
        wifiTransport: Boolean = true,
        cellularTransport: Boolean = false,
        metered: Boolean = false,
        networkGeneration: Long = 0L
    ) = FluxNetworkSnapshot(
        available = available,
        internetCapability = internetCapability,
        validated = validated,
        wifiTransport = wifiTransport,
        cellularTransport = cellularTransport,
        metered = metered,
        networkGeneration = networkGeneration
    )

    @Test
    fun policyUnavailableWaitsForNetwork() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(available = false),
            wifiOnly = false,
            requireValidated = false
        )

        assertEquals(
            FluxNetworkDecision.WAIT_FOR_NETWORK,
            decision
        )
    }

    @Test
    fun policyWithoutInternetCapabilityWaits() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(internetCapability = false),
            wifiOnly = false,
            requireValidated = false
        )

        assertEquals(
            FluxNetworkDecision.WAIT_FOR_NETWORK,
            decision
        )
    }

    @Test
    fun wifiOnlyNeverAllowsCellular() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(
                wifiTransport = false,
                cellularTransport = true
            ),
            wifiOnly = true,
            requireValidated = true
        )

        assertEquals(
            FluxNetworkDecision.WAIT_FOR_WIFI,
            decision
        )
    }

    @Test
    fun wifiOnlyAllowsValidatedWifi() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(),
            wifiOnly = true,
            requireValidated = true
        )

        assertEquals(FluxNetworkDecision.ALLOW, decision)
    }

    @Test
    fun requireValidatedReassessesUnvalidated() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(validated = false),
            wifiOnly = true,
            requireValidated = true
        )

        assertEquals(FluxNetworkDecision.REASSESS, decision)
    }

    @Test
    fun validationNotRequiredAllowsUnvalidated() {

        val decision = FluxNetworkPolicy.evaluate(
            snapshot(validated = false),
            wifiOnly = false,
            requireValidated = false
        )

        assertEquals(FluxNetworkDecision.ALLOW, decision)
    }

    @Test
    fun meteredWifiAllowedButMeteredTracked() {

        val snap = snapshot(metered = true)

        // Wi-Fi presence does not imply unmetered: the
        // reference policy does not block metered Wi-Fi,
        // but the snapshot must carry the fact separately.
        assertTrue(snap.metered)
        assertTrue(snap.wifiTransport)
        assertEquals(
            FluxNetworkDecision.ALLOW,
            FluxNetworkPolicy.evaluate(
                snap,
                wifiOnly = true,
                requireValidated = true
            )
        )
    }

    @Test
    fun wifiOnlyRejectsNonWifiTransports() {

        // Neither Wi-Fi nor cellular evidence (e.g. VPN-only
        // classification) must not satisfy wifi-only.
        val decision = FluxNetworkPolicy.evaluate(
            snapshot(
                wifiTransport = false,
                cellularTransport = false
            ),
            wifiOnly = true,
            requireValidated = false
        )

        assertEquals(
            FluxNetworkDecision.WAIT_FOR_WIFI,
            decision
        )
    }

    @Test
    fun authorityFailClosedBeforeFirstSnapshot() {

        val authority = FluxNetworkAuthority()

        assertEquals(
            FluxNetworkDecision.WAIT_FOR_NETWORK,
            authority.decide(
                wifiOnly = false,
                requireValidated = false
            )
        )
        assertEquals(0L, authority.generation())
    }

    @Test
    fun authorityStampsGenerationAndIgnoresIdenticalUpdates() {

        val authority = FluxNetworkAuthority()

        val first = authority.update(
            snapshot(networkGeneration = 999L)
        )
        assertEquals(1L, first.networkGeneration)
        assertEquals(1L, authority.generation())

        // Identical relevant fields: no bump, and the
        // stamped generation overwrites candidate input.
        val again = authority.update(
            snapshot(networkGeneration = 555L)
        )
        assertEquals(1L, again.networkGeneration)
        assertEquals(1L, authority.generation())
        assertEquals(first, authority.snapshot())
    }

    @Test
    fun authorityBumpsOnlyOnRelevantChanges() {

        val authority = FluxNetworkAuthority()
        val wifiGen = authority.update(snapshot())
            .networkGeneration

        // Wi-Fi -> cellular: relevant, generation bumps and
        // trials stamped with the old generation are stale.
        val cellularGen = authority.update(
            snapshot(
                wifiTransport = false,
                cellularTransport = true
            )
        ).networkGeneration

        assertEquals(wifiGen + 1L, cellularGen)
        assertFalse(authority.isCurrent(wifiGen))
        assertTrue(authority.isCurrent(cellularGen))

        // Metered flip alone is also relevant.
        val meteredGen = authority.update(
            snapshot(
                wifiTransport = false,
                cellularTransport = true,
                metered = true
            )
        ).networkGeneration

        assertEquals(cellularGen + 1L, meteredGen)
        assertFalse(authority.isCurrent(cellularGen))
    }

    @Test
    fun snapshotOfNullConnectivityIsUnavailable() {

        val snap = FluxNetworkMonitor.snapshotOf(null)

        assertFalse(snap.available)
        assertFalse(snap.internetCapability)
        assertFalse(snap.wifiTransport)
        assertFalse(snap.cellularTransport)
        assertEquals(
            FluxNetworkDecision.WAIT_FOR_NETWORK,
            FluxNetworkPolicy.evaluate(
                snap,
                wifiOnly = false,
                requireValidated = false
            )
        )
    }
}
