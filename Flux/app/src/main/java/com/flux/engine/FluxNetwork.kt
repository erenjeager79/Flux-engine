package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * F4.8 network observation + policy (P14 SS08–SS10).
 *
 * [FluxNetworkPolicy] is the P14 SS08 reference decision,
 * verbatim. [FluxNetworkAuthority] is the single scoped
 * observation authority: it owns the current snapshot and a
 * monotonic network generation that bumps ONLY on relevant
 * changes (availability, internet, validation, transports,
 * metered) — insignificant capability churn must not
 * invalidate adaptive trials, while real changes must
 * (P14 SS10 steps 1–3). [FluxNetworkMonitor] registers one
 * ConnectivityManager callback feeding the authority; no
 * per-worker callbacks exist.
 *
 * Invariants honored: validation is a signal, not proof of
 * reachability; Wi-Fi does not imply unmetered (metered is
 * tracked independently); VPN transport is not treated as
 * Wi-Fi or cellular evidence. Wi-Fi-only policy never
 * silently continues over cellular (evaluate() returns
 * WAIT_FOR_WIFI whenever the current transport is not Wi-Fi).
 */
data class FluxNetworkSnapshot(
    val available: Boolean,
    val internetCapability: Boolean,
    val validated: Boolean,
    val wifiTransport: Boolean,
    val cellularTransport: Boolean,
    val metered: Boolean,
    val networkGeneration: Long
) {

    /** Fields whose change constitutes a relevant network
     *  change for generation purposes (generation itself
     *  excluded). */
    fun relevantKey(): List<Boolean> = listOf(
        available,
        internetCapability,
        validated,
        wifiTransport,
        cellularTransport,
        metered
    )
}

enum class FluxNetworkDecision {
    ALLOW,
    WAIT_FOR_NETWORK,
    WAIT_FOR_WIFI,
    REASSESS
}

object FluxNetworkPolicy {

    fun evaluate(
        network: FluxNetworkSnapshot,
        wifiOnly: Boolean,
        requireValidated: Boolean
    ): FluxNetworkDecision {

        if (!network.available || !network.internetCapability) {
            return FluxNetworkDecision.WAIT_FOR_NETWORK
        }

        if (wifiOnly && !network.wifiTransport) {
            return FluxNetworkDecision.WAIT_FOR_WIFI
        }

        if (requireValidated && !network.validated) {
            return FluxNetworkDecision.REASSESS
        }

        return FluxNetworkDecision.ALLOW
    }
}

/**
 * Single network observation authority (P14 SS09).
 * Thread-safe; callbacks from ConnectivityManager threads
 * only touch this synchronized holder, never block.
 */
class FluxNetworkAuthority {

    private var current: FluxNetworkSnapshot? = null
    private var generation: Long = 0L

    /**
     * Publishes [candidate]; returns the stored snapshot
     * with the authoritative generation stamped in. The
     * generation increments only when a relevant field
     * changed (or on first publication).
     */
    @Synchronized
    fun update(candidate: FluxNetworkSnapshot):
        FluxNetworkSnapshot {

        val previous = current

        if (previous == null ||
            previous.relevantKey() != candidate.relevantKey()
        ) {
            generation++
        }

        val stored = candidate.copy(
            networkGeneration = generation
        )
        current = stored
        return stored
    }

    @Synchronized
    fun snapshot(): FluxNetworkSnapshot? = current

    @Synchronized
    fun generation(): Long = generation

    /** True iff [candidateGeneration] is still current.
     *  Adaptive trials stamped with an older generation are
     *  invalid after a relevant network change. */
    fun isCurrent(candidateGeneration: Long): Boolean =
        candidateGeneration == generation()

    fun decide(
        wifiOnly: Boolean,
        requireValidated: Boolean
    ): FluxNetworkDecision {

        val snap = snapshot()
            ?: return FluxNetworkDecision.WAIT_FOR_NETWORK

        return FluxNetworkPolicy.evaluate(
            snap, wifiOnly, requireValidated
        )
    }
}

/**
 * Android binding: one default-network callback feeding
 * [authority]. Reconciles from the actual current default
 * network on every event (callbacks may arrive out of
 * order, P14 SS09). Unregister on [stop].
 */
class FluxNetworkMonitor(
    context: Context,
    private val authority: FluxNetworkAuthority,
    private val onAvailable: (Boolean) -> Unit = {}
) {

    private val connectivity =
        context.getSystemService(ConnectivityManager::class.java)

    private val callback = object : ConnectivityManager.NetworkCallback() {

        override fun onAvailable(network: Network) {
            publish()
            // The callback itself is newer than any query.
            this@FluxNetworkMonitor.onAvailable(true)
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities
        ) {
            publish()
        }

        override fun onLost(network: Network) {
            publish()
            this@FluxNetworkMonitor.onAvailable(false)
        }
    }

    fun start() {

        // Reconcile immediately, then observe.
        publish()

        try {
            connectivity?.registerDefaultNetworkCallback(
                callback
            )
        } catch (e: SecurityException) {
            // Authority keeps its last reconciled snapshot;
            // policy decisions remain fail-closed.
        }
    }

    fun stop() {

        try {
            connectivity?.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    private fun publish() {

        authority.update(snapshotOf(connectivity))
    }

    companion object {

        /** Maps the current default network to a snapshot.
         *  Metered derives from NOT_METERED capability —
         *  Wi-Fi presence never implies unmetered. VPN
         *  transport alone sets neither wifi nor cellular. */
        fun snapshotOf(
            connectivity: ConnectivityManager?
        ): FluxNetworkSnapshot {

            val network = connectivity?.activeNetwork
            val caps = if (connectivity == null || network == null) {
                null
            } else {
                connectivity.getNetworkCapabilities(network)
            }

            if (network == null || caps == null) {

                return FluxNetworkSnapshot(
                    available = false,
                    internetCapability = false,
                    validated = false,
                    wifiTransport = false,
                    cellularTransport = false,
                    metered = false,
                    networkGeneration = 0L
                )
            }

            return FluxNetworkSnapshot(
                available = true,
                internetCapability = caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                ),
                validated = caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED
                ),
                wifiTransport = caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                ),
                cellularTransport = caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR
                ),
                metered = !caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                ),
                networkGeneration = 0L
            )
        }
    }
}
