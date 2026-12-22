package com.flux.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * F4.7 foreground-service execution host (P14).
 *
 * The service owns process lifetime + notification while a
 * transfer runs, independent of Activity recreation. The
 * Activity launches transfers through the controller (F4.1:
 * staging/publication stay Activity-owned until F6) and
 * then starts this service; the service immediately enters
 * the foreground with a dataSync notification, polls the
 * controller-owned engine on a throttled cadence, and stops
 * itself when the transfer terminates.
 *
 * P14 invariants:
 * - Notification text is fully redacted: sanitized display
 *   name + byte counts only. URLs, credentials, hosts, and
 *   storage paths never reach notification extras.
 * - Notification actions are generation-tagged; the service
 *   re-verifies the [FluxExecutionToken] against the
 *   controller registry before acting, so a stale action
 *   can never affect a newer execution. Pause currently
 *   maps to the engine-stop operation; protocol-backed
 *   pause lands with the Room controller (F4.8+).
 * - Progress posts are throttled (FluxNotificationThrottle)
 *   and generation-stale services stop quietly.
 */
class FluxTransferService : Service() {

    private val controller = FluxTaskRegistry.controller
    private val throttle = FluxNotificationThrottle()

    // Written on the main thread (onStartCommand), read on
    // the poller IO dispatcher: @Volatile for visibility
    // (F8.1 review C-1).
    @Volatile
    private var token: FluxExecutionToken? = null

    @Volatile
    private var displayName: String? = null
    private var poller: Job? = null
    private var terminalPosted = false
    private var lastEngine: FluxEngine? = null

    private val scope = CoroutineScope(
        Dispatchers.Default + SupervisorJob()
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_PAUSE, ACTION_CANCEL ->
                if (intent != null && acceptsIntent(intent)) {
                    controller.cancelActive()
                }

            ACTION_START -> {

                displayName = intent
                    ?.getStringExtra(EXTRA_NAME)
                token = controller.currentToken()
                terminalPosted = false

                enterForeground()
                startPoller()
            }

            else -> {

                // Restarted by the system without extras and
                // without a live transfer: nothing to host.
                if (controller.active == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                token = controller.currentToken()
                enterForeground()
                startPoller()
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {

        poller?.cancel()
        poller = null

        super.onDestroy()
    }

    private fun startPoller() {

        poller?.cancel()

        poller = scope.launch {

            // Bounded hosting window; the controller remains
            // the owner, this loop only mirrors progress.
            var polls = 0

            while (isActive && polls < MAX_POLLS) {

                polls++

                val myToken = token
                val engine = controller.active

                if (engine != null) {
                    lastEngine = engine
                }

                if (engine == null) {
                    postTerminal(engine = lastEngine)
                    stopSelf()
                    break
                }

                if (myToken == null ||
                    !controller.accepts(myToken)
                ) {
                    // Superseded by a newer execution; that
                    // execution's start refreshed this service.
                    break
                }

                val rendered = FluxNotificationPolicy.render(
                    displayName = displayName,
                    state = "DOWNLOADING",
                    downloaded = engine.downloaded.get(),
                    total = null
                )

                if (throttle.shouldPost(
                        SystemClock.elapsedRealtime(),
                        rendered.progressPercent
                    )
                ) {

                    notificationManager()?.notify(
                        NOTIFICATION_ID,
                        buildNotification(rendered)
                    )
                }

                delay(POLL_MS)
            }
        }
    }

    private fun postTerminal(engine: FluxEngine?) {

        if (terminalPosted) return
        terminalPosted = true

        val cancelled = engine?.isCancelled() ?: false

        val rendered = FluxNotificationPolicy.render(
            displayName = displayName,
            state = if (cancelled) "CANCELLED" else "DONE",
            downloaded = engine?.downloaded?.get() ?: 0L,
            total = null,
            cancelled = cancelled
        )

        val manager = notificationManager()
        manager?.notify(
            NOTIFICATION_ID,
            buildNotification(rendered, terminal = true)
        )
    }

    private fun enterForeground() {

        val rendered = FluxNotificationPolicy.render(
            displayName = displayName,
            state = "DOWNLOADING",
            downloaded = controller.active?.downloaded?.get()
                ?: 0L,
            total = null
        )

        val notification = buildNotification(rendered)

        if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {

            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )

        } else {

            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        rendered: FluxNotificationPolicy.Rendered,
        terminal: Boolean = false
    ): Notification {

        val openIntent = Intent(
            this,
            MainActivity::class.java
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra(
                EXTRA_TOKEN_GENERATION,
                token?.generation ?: -1L
            )
            putExtra(
                EXTRA_TOKEN_TASK,
                token?.taskId?.value ?: ""
            )
        }

        val openPending = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(rendered.title)
            .setContentText(rendered.body)
            .setContentIntent(openPending)
            .setOngoing(!terminal)

        val percent = rendered.progressPercent
        if (percent != null) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }

        val current = token
        if (current != null && !terminal) {

            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause,
                    "Pause",
                    actionPendingIntent(
                        ACTION_PAUSE, current, REQUEST_PAUSE
                    )
                ).build()
            )

            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel",
                    actionPendingIntent(
                        ACTION_CANCEL, current, REQUEST_CANCEL
                    )
                ).build()
            )
        }

        return builder.build()
    }

    private fun actionPendingIntent(
        action: String,
        tokenRef: FluxExecutionToken,
        requestCode: Int
    ): PendingIntent {

        val intent = Intent(
            this,
            FluxTransferService::class.java
        )
            .setAction(action)
            .putExtra(
                EXTRA_TOKEN_GENERATION,
                tokenRef.generation
            )
            .putExtra(
                EXTRA_TOKEN_TASK,
                tokenRef.taskId.value
            )

        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun acceptsIntent(intent: Intent): Boolean {

        val generation = intent
            .getLongExtra(EXTRA_TOKEN_GENERATION, -1L)
        val taskValue = intent
            .getStringExtra(EXTRA_TOKEN_TASK)

        val current = token ?: return false
        if (generation != current.generation) return false
        if (taskValue != current.taskId.value) return false

        return controller.accepts(current)
    }

    private fun ensureChannel() {

        val manager = notificationManager()

        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun notificationManager():
        NotificationManager? =

        getSystemService(NotificationManager::class.java)

    companion object {

        const val CHANNEL_ID = "flux_transfers"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.flux.engine.START"
        const val ACTION_PAUSE = "com.flux.engine.PAUSE"
        const val ACTION_CANCEL = "com.flux.engine.CANCEL"

        const val EXTRA_NAME = "name"
        const val EXTRA_TOKEN_GENERATION = "token_generation"
        const val EXTRA_TOKEN_TASK = "token_task"

        private const val REQUEST_OPEN = 10
        private const val REQUEST_PAUSE = 11
        private const val REQUEST_CANCEL = 12

        private const val POLL_MS = 500L

        // ~2.7 h of hosting per start; a still-live transfer
        // re-enters via ACTION_START on the next user action.
        private const val MAX_POLLS = 20_000

        fun startIntent(
            context: Context,
            name: String?
        ): Intent =

            Intent(context, FluxTransferService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_NAME, name ?: "")
    }
}
