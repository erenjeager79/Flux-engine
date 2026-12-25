package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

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
 * [authority]. Android describes every new network right after it
 * became available, and those facts are newer than any query.
 * Unregister on [stop].
 */
class FluxNetworkMonitor(
    context: Context,
    private val authority: FluxNetworkAuthority,

    // The second value is null while there is no network.
    private val onChange: (FluxNetworkSnapshot, Network?) -> Unit =
        { _, _ -> }
) {
    private val connectivity =
        context.getSystemService(ConnectivityManager::class.java)

    private val callback = object : ConnectivityManager.NetworkCallback() {

        override fun onAvailable(network: Network) {

            // Until Android describes it, the kind may be unknown.
            publish(
                describe(connectivity?.getNetworkCapabilities(network))
                    .copy(available = true),
                network
            )
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities
        ) {
            publish(describe(capabilities), network)
        }

        override fun onLost(network: Network) {
            publish(NONE, null)
        }
    }

    fun start() {

        // Reconcile immediately, then observe.
        authority.update(snapshotOf(connectivity))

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

    private fun publish(
        snapshot: FluxNetworkSnapshot,
        network: Network?
    ) {
        onChange(authority.update(snapshot), network)
    }

    companion object {

        private val NONE = FluxNetworkSnapshot(
            available = false,
            internetCapability = false,
            validated = false,
            wifiTransport = false,
            cellularTransport = false,
            metered = false,
            networkGeneration = 0L
        )

        /** Maps the current default network to a snapshot.
         *  Metered derives from NOT_METERED capability —
         *  Wi-Fi presence never implies unmetered. VPN
         *  transport alone sets neither wifi nor cellular. */
        fun snapshotOf(
            connectivity: ConnectivityManager?
        ): FluxNetworkSnapshot = describe(
            connectivity?.activeNetwork
                ?.let { connectivity.getNetworkCapabilities(it) }
        )

        private fun describe(
            caps: NetworkCapabilities?
        ): FluxNetworkSnapshot {

            if (caps == null) return NONE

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

/**
 * Asks Android to keep mobile data on, also while Wi-Fi is used.
 * [onChange] gets the mobile network while it works, and otherwise null.
 * [onProblem] gets the reason if it does not work, each one once.
 * Roaming is excluded, and Android must have confirmed the internet.
 * Both are states that Android reports. Asking for them is forbidden:
 * until 0.9.2 that made Android refuse every request.
 * [FluxNetworkPlan] decides what to do with it.
 *
 * Mobile data stays on until [stop].
 */
class FluxSecondNetwork(
    context: Context,
    private val onProblem: (String) -> Unit = {},
    private val onChange: (Network?) -> Unit
) {
    private val connectivity =
        context.getSystemService(ConnectivityManager::class.java)

    private val told = HashSet<String>()

    private var mobile: Network? = null
    private var running = false

    private val callback = object : ConnectivityManager.NetworkCallback() {

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities
        ) {
            val problem = problem(capabilities::hasCapability)

            when {
                problem == null -> change(network)

                // Another network that works stays in use.
                mobile == null || mobile == network -> {
                    change(null)
                    tell(problem)
                }
            }
        }

        override fun onLost(network: Network) {
            if (mobile == network) change(null)
        }
    }

    /** False if Android refuses. */
    fun start(): Boolean {

        running = true

        return try {
            checkNotNull(connectivity).requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(
                        NetworkCapabilities.TRANSPORT_CELLULAR
                    )
                    .also { request ->
                        REQUESTED.forEach { request.addCapability(it) }
                    }
                    .build(),
                callback
            )
            true
        } catch (e: RuntimeException) {
            // Not permitted, or too many requests of this app.
            running = false
            tell("Android refused: ${reason(e)}")
            false
        }
    }

    fun stop() {

        if (!running) return

        running = false

        runCatching { connectivity?.unregisterNetworkCallback(callback) }

        change(null)
    }

    @Synchronized
    private fun change(network: Network?) {

        if (network == mobile) return

        mobile = network
        onChange(network)
    }

    private fun tell(problem: String) {
        if (synchronized(told) { told.add(problem) }) onProblem(problem)
    }

    companion object {

        /** What Android must provide. Only what an app may ask for. */
        internal val REQUESTED = listOf(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        )

        /** Why the network cannot be used now, or null if it can. */
        internal fun problem(has: (Int) -> Boolean): String? = when {

            !has(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) ->
                "mobile data is roaming"

            !has(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ->
                "Android has not confirmed the internet over mobile data"

            else -> null
        }

        /** Android's own words. They name no address and no person. */
        internal fun reason(e: RuntimeException): String =
            "${e.javaClass.simpleName} ${e.message.orEmpty()}"
                .replace(Regex("\\s+"), " ").trim().take(120)
    }
}

/**
 * Leads the connections of one client over [network]. Null means the
 * phone's normal network, as Android decides.
 */
class FluxNetworkPath(
    private val usualDns: okhttp3.Dns = okhttp3.Dns.SYSTEM,
    private val usual: javax.net.SocketFactory = getDefault()
) : javax.net.SocketFactory(), okhttp3.Dns {

    @Volatile
    var network: Network? = null

    private val factory: javax.net.SocketFactory
        get() = network?.socketFactory ?: usual

    override fun lookup(hostname: String): List<java.net.InetAddress> =
        network?.getAllByName(hostname)?.toList()
            ?: usualDns.lookup(hostname)

    override fun createSocket(): java.net.Socket = factory.createSocket()

    override fun createSocket(host: String, port: Int): java.net.Socket =
        factory.createSocket(host, port)

    override fun createSocket(
        host: String,
        port: Int,
        localHost: java.net.InetAddress,
        localPort: Int
    ): java.net.Socket =
        factory.createSocket(host, port, localHost, localPort)

    override fun createSocket(
        host: java.net.InetAddress,
        port: Int
    ): java.net.Socket = factory.createSocket(host, port)

    override fun createSocket(
        address: java.net.InetAddress,
        port: Int,
        localAddress: java.net.InetAddress,
        localPort: Int
    ): java.net.Socket =
        factory.createSocket(address, port, localAddress, localPort)
}
