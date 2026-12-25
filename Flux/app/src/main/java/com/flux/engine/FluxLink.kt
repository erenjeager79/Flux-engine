package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiInfo
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/**
 * What the phone says about its networks, for the speed log and the
 * screen. Never a place, a phone number, or the number of a SIM or of
 * the phone.
 */
data class FluxLink(
    val signal: FluxSignal? = null,
    // Signal of the Wi-Fi in dBm.
    val wifi: Int? = null,
    // Kind, operator and SIM slot, or the band of the Wi-Fi.
    val name: String = "",
    // Android's own estimate of the line in Mbit/s, or 0.
    val estimate: Int = 0
) {
    /** For the screen, or "" if nothing is known. */
    fun strength(): String = listOfNotNull(
        wifi?.let { "Wi-Fi $it dBm" }, signal?.strength()
    ).joinToString(" + ")

    companion object {

        // TelephonyManager.NETWORK_TYPE_LTE and NETWORK_TYPE_NR.
        private const val LTE = 13
        private const val NR = 20

        /**
         * [type]: what Android calls the network, or 0 if it does not
         * say it. 5G beside LTE is called LTE there.
         */
        internal fun kind(type: Int, has5g: Boolean, hasLte: Boolean) = when {
            type == NR -> "5G SA"
            type == LTE && has5g -> "5G beside LTE"
            type == LTE -> "LTE"
            type != 0 -> "network type $type"
            has5g && hasLte -> "5G, probably beside LTE"
            has5g -> "5G, probably SA"
            hasLte -> "LTE"
            else -> ""
        }

        /** The band that belongs to a frequency in MHz. */
        internal fun band(mhz: Int): String? = when (mhz) {
            in 2400..2500 -> "2.4 GHz"
            in 4900..5920 -> "5 GHz"
            in 5925..7125 -> "6 GHz"
            else -> null
        }

        /** [networks] are those that this download uses. */
        fun read(
            context: Context,
            networks: List<Network?>,
            mobile: Boolean
        ): FluxLink {

            val connectivity = runCatching {
                context.getSystemService(ConnectivityManager::class.java)
            }.getOrNull()

            val all = networks.mapNotNull { network ->
                runCatching {
                    connectivity?.getNetworkCapabilities(
                        network ?: connectivity.activeNetwork
                    )
                }.getOrNull()
            }

            val wifi = all.firstOrNull {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }

            return FluxLink(
                if (mobile) FluxSignal.read(context) else null,
                wifi?.signalStrength?.takeIf { it in -120..-10 },
                listOfNotNull(
                    wifi?.let { wifiName(it) },
                    if (mobile) simName(context) else null
                ).joinToString(" + "),
                all.firstOrNull()?.linkDownstreamBandwidthKbps
                    ?.let { it / 1000 } ?: 0
            )
        }

        private fun wifiName(wifi: NetworkCapabilities): String? {

            // Older versions of Android do not tell it here.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null

            val info = wifi.transportInfo as? WifiInfo ?: return null

            return listOfNotNull(
                "Wi-Fi", band(info.frequency),
                // It changes all the time, so only its size counts.
                info.rxLinkSpeedMbps.takeIf { it > 0 }?.let {
                    "link about ${it / 100 * 100} Mbit/s"
                }
            ).joinToString(" ")
        }

        private fun simName(context: Context): String? = runCatching {

            val sim = FluxSignal.sim()
            val phone = FluxSignal.phone(context, sim)
            val cells = phone.signalStrength?.cellSignalStrengths.orEmpty()

            val type = runCatching { phone.dataNetworkType }.getOrDefault(0)

            val slot = SubscriptionManager.getSlotIndex(sim)

            listOfNotNull(
                kind(
                    type,
                    cells.any {
                        it is android.telephony.CellSignalStrengthNr
                    },
                    cells.any {
                        it is android.telephony.CellSignalStrengthLte
                    }
                ).ifEmpty { null },
                phone.networkOperatorName?.trim()?.take(20)
                    ?.ifEmpty { null },
                if (slot >= 0) "SIM ${slot + 1}" else null,
                if (phone.isNetworkRoaming) "roaming" else null
            ).joinToString(" ").ifEmpty { null }
        }.getOrNull()

        /** What other apps have received since the phone was started. */
        fun otherBytes(): Long = runCatching {

            val all = TrafficStats.getTotalRxBytes()
            val own = TrafficStats.getUidRxBytes(android.os.Process.myUid())

            if (all < 0L || own < 0L) 0L else (all - own).coerceAtLeast(0L)
        }.getOrDefault(0L)
    }
}
