package com.flux.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while a download runs and shows its progress.
 *
 * - The notification shows the file name and sizes, never an address.
 * - Buttons carry the download's token, so an old notification cannot
 *   affect a newer download.
 * - The phone stays awake only when [FluxHostPolicy] says so.
 */
class FluxTransferService : Service() {

    private val controller = FluxTaskRegistry.controller
    private val throttle = FluxNotificationThrottle()

    private val runner by lazy { FluxTransferRunner.get(this) }
    private val locks by lazy { FluxAwakeLocks(this) }

    @Volatile
    private var policy = FluxHostPolicy()
    // Written on the main thread, read by the poller.
    @Volatile
    private var token: FluxExecutionToken? = null

    @Volatile
    private var state = "DOWNLOADING"

    private var poller: Job? = null

    private val scope = CoroutineScope(
        Dispatchers.Default + SupervisorJob()
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        runner.onActivity = {

            // Something changed, so the phone may stay awake for a new
            // attempt even after a long outage.
            policy = FluxHostPolicy()
            startPoller()
        }

        runner.onWake = ::woke
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_PAUSE -> if (acceptsIntent(intent)) runner.pause()

            ACTION_RESUME -> if (acceptsIntent(intent)) runner.resume()

            // Progress stays. Deleting it needs a question first.
            ACTION_CANCEL ->
                if (acceptsIntent(intent)) runner.stop(discard = false)

            ACTION_START -> {

                // Always required after startForegroundService().
                if (!enterForeground()) return START_NOT_STICKY

                policy = FluxHostPolicy()
                startPoller()
            }

            else -> {

                // Android ended the app and has now restarted it.
                if (!enterForeground()) {
                    offerToContinue(this)
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (
                    controller.active == null &&
                    !runner.continueInterrupted()
                ) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }

                startPoller()
            }
        }

        // A late button press must not leave an idle service behind.
        if (controller.active == null && poller?.isActive != true) {
            stopSelf()
        }

        return START_STICKY
    }

    /**
     * Android 15 and later stop this kind of service after about six
     * hours in the background, for apps that target it. Flux targets
     * Android 14, so this is only a precaution. It overrides
     * Service.onTimeout(int, int), which this SDK does not know yet.
     */
    @Suppress("unused")
    fun onTimeout(startId: Int, type: Int) {

        runner.journal("SERVICE_TIME_LIMIT", "type=$type")

        // Before stopping: this cannot wait for the last flush.
        runner.stop(discard = false)

        sleep()
        stopForeground(STOP_FOREGROUND_REMOVE)
        offerToContinue(this)
        stopSelf()
    }

    override fun onDestroy() {

        runner.onActivity = null
        runner.onWake = null

        poller?.cancel()
        poller = null
        scope.cancel()

        sleep()

        super.onDestroy()
    }

    @Synchronized
    private fun startPoller() {

        poller?.cancel()

        poller = scope.launch {

            var polls = 0
            var idle = 0

            // No limit: a slow 50 GB file takes many hours.
            while (isActive) {

                val engine = controller.active

                if (engine == null) {

                    // The next queued file may start at once.
                    if (++idle > IDLE_POLLS) {
                        finish()
                        break
                    }

                    delay(POLL_MS)
                    continue
                }

                idle = 0

                if (polls++ % NETWORK_POLLS == 0) {
                    runner.refreshNetwork()
                }

                show(engine)

                delay(POLL_MS)
            }
        }
    }

    private fun show(engine: FluxEngine) {

        val now = SystemClock.elapsedRealtime()

        val decision = decide(engine, now)

        val current = controller.currentToken()

        val next = when (decision.state) {
            FluxHostPolicy.State.ACTIVE -> "DOWNLOADING"
            FluxHostPolicy.State.PAUSED -> "PAUSED"
            FluxHostPolicy.State.WAITING -> "WAITING"
            FluxHostPolicy.State.PUBLISHING -> "PUBLISHING"
        }

        val changed = next != state || current != token

        state = next
        token = current

        val rendered = render(engine)

        if (
            throttle.shouldPost(
                now, rendered.progressPercent, terminal = changed
            )
        ) {
            notificationManager()?.notify(
                NOTIFICATION_ID,
                buildNotification(rendered)
            )
        }
    }

    // Together, so an old decision cannot undo a newer one.
    @Synchronized
    private fun decide(
        engine: FluxEngine,
        now: Long
    ): FluxHostPolicy.Decision {

        val decision = policy.decide(
            now,
            engine.downloaded.get(),
            engine.isPaused(),
            engine.isHeld(),
            engine.publishing
        )

        // Set before the phone may sleep.
        plan(decision.wakeInMs)
        locks.set(decision.awake, now)

        return decision
    }

    /** The alarm keeps the phone awake only until this returns. */
    @Synchronized
    private fun woke() {

        val now = SystemClock.elapsedRealtime()

        alarm = false
        policy.woke(now)
        locks.set(true, now)
        startPoller()
    }

    // True while the alarm for the next attempt is set.
    @Volatile
    private var alarm = false

    @Synchronized
    private fun plan(delayMs: Long?) {

        if (delayMs == null) {
            if (alarm) FluxWakeReceiver.cancel(this)
            alarm = false
            return
        }

        if (alarm) return

        alarm = true
        FluxWakeReceiver.schedule(this, delayMs)
    }

    /** Nothing is downloading any more. */
    private fun sleep() {
        plan(null)
        locks.release()
    }

    private fun render(engine: FluxEngine?) =
        FluxNotificationPolicy.render(
            displayName = runner.displayName,
            state = state,
            downloaded = engine?.downloaded?.get() ?: 0L,
            total = engine?.total?.takeIf { it > 0L }
        )

    private fun finish() {

        sleep()
        val outcome = runner.lastOutcome

        // Detached first, or Android removes the result with the
        // service.
        stopForeground(
            if (outcome == null || outcome.discarded) {
                STOP_FOREGROUND_REMOVE
            } else {
                STOP_FOREGROUND_DETACH
            }
        )

        if (outcome != null && !outcome.discarded) {

            val title = FluxNotificationPolicy.render(
                displayName = outcome.name,
                state = "DONE",
                downloaded = 0L,
                total = null,
                cancelled = outcome.stopped,
                failed = !outcome.published && !outcome.stopped
            ).title

            notificationManager()?.notify(
                NOTIFICATION_ID,
                buildNotification(
                    FluxNotificationPolicy.Rendered(
                        title,
                        if (outcome.published) {
                            "Saved in Downloads/Flux"
                        } else {
                            outcome.message.take(120)
                        },
                        null
                    ),
                    terminal = true
                )
            )
        }

        stopSelf()
    }

    /** False if Android does not allow a foreground service now. */
    private fun enterForeground(): Boolean = try {

        token = controller.currentToken()

        startForeground(
            NOTIFICATION_ID,
            buildNotification(render(controller.active)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        true

    } catch (e: Exception) {
        runner.journal("FOREGROUND_REFUSED", e.javaClass.simpleName)
        false
    }

    private fun buildNotification(
        rendered: FluxNotificationPolicy.Rendered,
        terminal: Boolean = false
    ): Notification {

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (terminal) {
                    android.R.drawable.stat_sys_download_done
                } else {
                    android.R.drawable.stat_sys_download
                }
            )
            .setContentTitle(rendered.title)
            .setContentText(rendered.body)
            .setContentIntent(openApp(this))
            .setOnlyAlertOnce(true)
            .setAutoCancel(terminal)
            .setOngoing(!terminal)

        val percent = rendered.progressPercent
        if (percent != null) {
            builder.setProgress(100, percent, false)
        } else if (!terminal) {
            builder.setProgress(0, 0, true)
        }

        val current = token
        if (current != null && !terminal) {

            val paused = state == "PAUSED"

            builder.addAction(
                Notification.Action.Builder(
                    if (paused) {
                        android.R.drawable.ic_media_play
                    } else {
                        android.R.drawable.ic_media_pause
                    },
                    if (paused) "Resume" else "Pause",
                    actionPendingIntent(
                        if (paused) ACTION_RESUME else ACTION_PAUSE,
                        current,
                        if (paused) REQUEST_RESUME else REQUEST_PAUSE
                    )
                ).build()
            )

            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Stop",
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

    private fun ensureChannel() = createChannel(this)

    private fun notificationManager(): NotificationManager? =
        getSystemService(NotificationManager::class.java)

    companion object {

        const val CHANNEL_ID = "flux_transfers"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.flux.engine.START"
        const val ACTION_PAUSE = "com.flux.engine.PAUSE"
        const val ACTION_RESUME = "com.flux.engine.RESUME"
        const val ACTION_CANCEL = "com.flux.engine.CANCEL"

        const val EXTRA_NAME = "name"
        const val EXTRA_TOKEN_GENERATION = "token_generation"
        const val EXTRA_TOKEN_TASK = "token_task"

        private const val REQUEST_OPEN = 10
        private const val REQUEST_PAUSE = 11
        private const val REQUEST_CANCEL = 12
        private const val REQUEST_RESUME = 13

        private const val POLL_MS = 500L
        private const val IDLE_POLLS = 3
        private const val NETWORK_POLLS = 10

        fun startIntent(
            context: Context,
            name: String?
        ): Intent =

            Intent(context, FluxTransferService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_NAME, name ?: "")

        private fun createChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
        }

        private fun openApp(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context,
                REQUEST_OPEN,
                Intent(context, MainActivity::class.java).setFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )

        /** Used when Android does not let Flux continue by itself. */
        fun offerToContinue(context: Context) {

            createChannel(context)

            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.notify(
                        NOTIFICATION_ID,
                        Notification.Builder(context, CHANNEL_ID)
                            .setSmallIcon(
                                android.R.drawable.stat_sys_download_done
                            )
                            .setContentTitle("Download not finished")
                            .setContentText(
                                "Progress is saved. Tap to continue."
                            )
                            .setContentIntent(openApp(context))
                            .setAutoCancel(true)
                            .build()
                    )
            }
        }
    }
}
