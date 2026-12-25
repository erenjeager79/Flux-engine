package com.flux.engine

import android.content.Context
import android.os.Build
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/**
 * The mobile signal, as the phone itself shows it in its settings. It
 * needs no permission and says nothing about the place or the SIM.
 */
data class FluxSignal(
    val dbm: Int,
    val asu: Int,
    // "" for 5G, which is usual here, otherwise for example "LTE".
    val kind: String = "",
    // How clean the signal is, if the phone reports it.
    val sinr: Int? = null,
    val rsrq: Int? = null
) {

    fun strength(): String =
        "$dbm dBm, $asu asu" + if (kind.isEmpty()) "" else " $kind"

    companion object {

        /** The values are not known, or not possible. */
        private fun usable(value: Int, range: IntRange): Int? =
            value.takeIf { it in range }

        /** Values outside of what a phone can measure are left out. */
        fun of(
            kind: String, dbm: Int, asu: Int, sinr: Int, rsrq: Int
        ): FluxSignal? {

            if (usable(dbm, -156..-20) == null) return null

            return FluxSignal(
                dbm, asu, kind,
                usable(sinr, -23..40), usable(rsrq, -43..20)
            )
        }

        private fun of(cell: CellSignalStrength): FluxSignal? =
            when (cell) {

                is CellSignalStrengthNr -> of(
                    "", cell.dbm, cell.asuLevel, cell.ssSinr, cell.ssRsrq
                )

                // Phones do not agree on the unit of its SINR.
                is CellSignalStrengthLte -> of(
                    "LTE", cell.dbm, cell.asuLevel, Int.MAX_VALUE, cell.rsrq
                )

                else -> of(
                    "older network", cell.dbm, cell.asuLevel,
                    Int.MAX_VALUE, Int.MAX_VALUE
                )
            }

        /** The SIM that is used for mobile data. */
        internal fun sim(): Int {

            var sim = SubscriptionManager.INVALID_SUBSCRIPTION_ID

            // Can be another SIM for a while on phones with two.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                sim = SubscriptionManager.getActiveDataSubscriptionId()
            }

            if (sim == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                sim = SubscriptionManager.getDefaultDataSubscriptionId()
            }

            return sim
        }

        internal fun phone(context: Context, sim: Int): TelephonyManager {

            val phone = context.getSystemService(TelephonyManager::class.java)

            return if (sim == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                phone
            } else {
                phone.createForSubscriptionId(sim)
            }
        }

        /**
         * The signal of that SIM, or null. It is the last value that
         * the phone has measured.
         */
        fun read(context: Context): FluxSignal? = runCatching {

            val cells = phone(context, sim())
                .signalStrength?.cellSignalStrengths.orEmpty()

            // With 5G beside LTE, the data mostly uses 5G.
            cells.filterIsInstance<CellSignalStrengthNr>()
                .firstNotNullOfOrNull { of(it) }
                ?: cells.firstNotNullOfOrNull { of(it) }
        }.getOrNull()
    }
}
