package com.flux.engine

/**
 * Which network carries the normal connections, and which one helps.
 *
 * Android has only one default network. When Wi-Fi appears, it becomes
 * the default at once, even if mobile data is much faster. A running
 * download must not follow that: its working connections stay, and the
 * new network starts beside them. It only moves when its own network is
 * gone, or when the other one was measured to be much faster.
 *
 * Without the user's permission for both networks, and with a VPN, the
 * default network is used, as Android decides.
 *
 * Not thread-safe.
 */
class FluxNetworkPlan<N : Any> {

    private var allowed = false
    private var ordinary: N? = null
    private var isWifi = false
    private var isVpn = false
    private var mobile: N? = null

    /** The network of the normal connections. Null: none at all. */
    var main: N? = null
        private set

    /** The network that helps, or null. */
    var second: N? = null
        private set

    /** Null if Android's default network should simply be used. */
    val bound: N?
        get() = main.takeIf { allowed && !isVpn }

    val any: Boolean
        get() = main != null

    /** True if [network] is the mobile one. */
    fun isMobile(network: N?): Boolean = network != null && network == mobile

    fun allow(both: Boolean) {
        allowed = both
        if (!both) mobile = null
        update()
    }

    /** Android's default network. [isWifi] is false for mobile data. */
    fun defaultChanged(network: N?, isWifi: Boolean, isVpn: Boolean) {
        ordinary = network
        this.isWifi = network != null && isWifi && !isVpn
        this.isVpn = network != null && isVpn
        update()
    }

    /** The mobile network that Android gave to this app, or null. */
    fun mobileChanged(network: N?) {
        mobile = network
        update()
    }

    /** The other network is much faster. False if there is none. */
    fun swap(): Boolean {
        val other = second ?: return false
        second = main
        main = other
        return true
    }

    private fun update() {

        if (!allowed || isVpn) {
            main = ordinary
            second = null
            return
        }

        val usable = listOfNotNull(
            // Without Wi-Fi the default is the mobile network itself.
            ordinary, mobile
        ).distinct()

        if (main == null || main !in usable) main = usable.firstOrNull()

        second = usable.firstOrNull { it != main }.takeIf {
            isWifi && mobile != null
        }
    }
}
