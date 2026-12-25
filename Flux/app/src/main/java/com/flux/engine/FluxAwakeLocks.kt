package com.flux.engine

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * Keeps the processor and Wi-Fi awake while a download needs them.
 * Every lock also ends by itself, in case the app stops working.
 */
class FluxAwakeLocks(context: Context) {

    private val processor = context.applicationContext
        .getSystemService(PowerManager::class.java)
        ?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "flux:download"
        )
        ?.apply { setReferenceCounted(false) }

    // The replacement for this mode only works with the screen on.
    @Suppress("DEPRECATION")
    private val wifi = context.applicationContext
        .getSystemService(WifiManager::class.java)
        ?.createWifiLock(
            WifiManager.WIFI_MODE_FULL_HIGH_PERF, "flux:download"
        )
        ?.apply { setReferenceCounted(false) }

    private var renewed = 0L

    @Synchronized
    fun set(awake: Boolean, nowMs: Long) {

        if (!awake) {
            release()
            return
        }

        if (
            processor?.isHeld == true &&
            nowMs - renewed < RENEW_MS
        ) return

        renewed = nowMs

        runCatching { processor?.acquire(LIMIT_MS) }
        runCatching { wifi?.acquire() }
    }

    @Synchronized
    fun release() {
        runCatching { if (processor?.isHeld == true) processor.release() }
        runCatching { if (wifi?.isHeld == true) wifi.release() }
    }

    private companion object {
        const val LIMIT_MS = 600_000L
        const val RENEW_MS = 300_000L
    }
}
