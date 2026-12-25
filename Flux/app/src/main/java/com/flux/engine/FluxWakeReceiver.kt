package com.flux.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * Wakes a sleeping phone during a download that receives no data, so it
 * can try again. Only Flux and its own alarm can reach it.
 *
 * The alarm is inexact and needs no permission. Android delays it more
 * while the phone lies still for long, to about nine minutes.
 */
class FluxWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        FluxTransferRunner.get(context).wakeUp()
    }

    companion object {

        private fun pending(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, FluxWakeReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT
            )

        fun schedule(context: Context, delayMs: Long) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)
                    ?.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + delayMs,
                        pending(context)
                    )
            }
        }

        fun cancel(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)
                    ?.cancel(pending(context))
            }
        }
    }
}
