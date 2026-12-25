package com.flux.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import com.flux.engine.persistence.FluxDatabase
import com.flux.engine.persistence.FluxFileProbe
import com.flux.engine.persistence.FluxProcessRecovery
import com.flux.engine.persistence.FluxStartupReconciliation
import com.flux.engine.persistence.ProbedFile
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * F4.9 boot receiver (P14 SS13): honest reboot recovery.
 *
 * On BOOT_COMPLETED the receiver ONLY reconciles persisted
 * state (F4.5 + F4.9 policy) with auto-resume disabled.
 * It never starts a foreground service: Android restricts
 * background FGS starts (notably from boot contexts on
 * modern versions), and this app does not evade those
 * rules. Resuming anything after reboot therefore requires
 * the user to open the app (or another user-visible start),
 * which is the documented platform limitation — no
 * unsupported behavior is claimed.
 *
 * A force-stopped app receives no boot broadcast until the
 * user relaunches it; reconciliation then happens through
 * the same path on next open.
 */
class FluxBootReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob()
    )

    override fun onReceive(
        context: Context,
        intent: Intent?
    ) {

        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != ACTION_QUICKBOOT_POWERON
        ) {
            return
        }

        val pending = goAsync()

        scope.launch {

            try {
                offerInterrupted(context.applicationContext)
                reconcile(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }

    /**
     * A download that ran when the phone restarted is offered in a
     * notification. Opening the app is what starts it again.
     */
    private fun offerInterrupted(context: Context) {

        try {

            val runner = FluxTransferRunner.get(context)

            // Also extends the life of paused files in Downloads.
            runner.maintain()

            if (runner.orders.load()?.running == true) {
                FluxTransferService.offerToContinue(context)
            }

        } catch (_: Exception) {
            // The app offers it again when it is opened.
        }
    }

    private suspend fun reconcile(context: Context) {

        // F8.1 review G-1: database creation inside the
        // guard so any failure is contained (pending.finish
        // runs in the caller's finally either way).
        val db = try {
            FluxDatabase.create(context)
        } catch (e: Exception) {
            return
        }

        try {

            val connectivity = context.getSystemService(
                ConnectivityManager::class.java
            )

            val authority = FluxNetworkAuthority()
            authority.update(
                FluxNetworkMonitor.snapshotOf(connectivity)
            )

            val recovery = FluxProcessRecovery(
                db = db,
                reconciliation = FluxStartupReconciliation(
                    db,
                    FluxStageFileProbe(context)
                ),
                networkDecision = {
                    authority.decide(
                        wifiOnly = false,
                        requireValidated = false
                    )
                },
                // Boot never auto-resumes: reconciliation
                // only. Interrupted work becomes eligible
                // again once the user opens the app.
                autoResumeInterrupted = false
            )

            recovery.recoverAllPersisted()

        } finally {
            db.close()
        }
    }

    companion object {
        const val ACTION_QUICKBOOT_POWERON =
            "android.intent.action.QUICKBOOT_POWERON"
    }
}

/**
 * Filesystem probe rooted at the staging locations the
 * engine uses (noBackupFilesDir/transfer-stage, per
 * MainActivity). Relative stage paths are resolved against
 * each root; the first existing file wins.
 */
class FluxStageFileProbe(
    context: Context
) : FluxFileProbe {

    private val roots = listOfNotNull(
        context.noBackupFilesDir?.let {
            File(it, "transfer-stage")
        },
        context.noBackupFilesDir,
        context.filesDir
    ).distinct()

    override fun probe(relativePath: String): ProbedFile {

        for (root in roots) {

            val file = File(root, relativePath)
            if (file.isFile) {
                return ProbedFile(
                    exists = true,
                    length = file.length()
                )
            }
        }

        return ProbedFile(exists = false, length = 0L)
    }
}
