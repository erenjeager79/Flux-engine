package com.flux.engine

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        // Round 12 (owner speed report): OkHttp's default
        // pool holds only 5 idle connections. At 16
        // workers doing lease churn (3-8 MB leases),
        // connections beyond 5 were evicted and re-created
        // (fresh TCP+TLS handshakes) instead of reused.
        // 32 idle slots cover every worker.
        .connectionPool(
            okhttp3.ConnectionPool(
                32,
                5,
                TimeUnit.MINUTES
            )
        )
        .build()

    private val h1Client by lazy {

        client.newBuilder()
            .protocols(
                listOf(okhttp3.Protocol.HTTP_1_1)
            )
            .connectionPool(
                okhttp3.ConnectionPool(
                    32,
                    5,
                    TimeUnit.MINUTES
                )
            )
            .build()
    }

    private val learning by lazy {
        FluxLearning(applicationContext)
    }

    private lateinit var transport: Spinner
    private lateinit var clearLearning: Button

    private val handler = Handler(Looper.getMainLooper())

    private var engine: FluxEngine? = null

    private lateinit var input: EditText
    private lateinit var expectedHashInput: EditText
    private lateinit var diagnostics: TextView
    private lateinit var diagnosticsButton: Button
    private lateinit var hashDisplay: TextView
    private lateinit var copyHash: Button

    private var lastHash = ""
    private var verifying = false
    private lateinit var selector: Spinner

    private lateinit var status: TextView
    private lateinit var speed: TextView
    private lateinit var details: TextView
    private lateinit var average: TextView
    private lateinit var peak: TextView
    private lateinit var workers: TextView
    private lateinit var engineMode: TextView

    private lateinit var bar: ProgressBar

    private lateinit var paste: Button
    private lateinit var start: Button
    private lateinit var cancel: Button
    private lateinit var pauseResume: Button

    // Phase 9 queue (PACKAGE-COMPARISON design): sequential
    // FIFO, one active transfer; pending items persist in
    // FluxTransferQueueStore and drain automatically when
    // the active transfer completes or is discarded.
    private val queueItems = mutableListOf<FluxQueuedItem>()

    private lateinit var queueContainer: LinearLayout
    private lateinit var historyContainer: LinearLayout
    private lateinit var pauseAll: Button
    private lateinit var resumeAll: Button

    private var activeQueueLabel: TextView? = null
    private var activeQueueName = ""

    // F4.11 durable session state (survives process death
    // via FluxTransferSessionStore on disk; these fields
    // are only the in-process mirrors).
    private var pendingResume: FluxTransferSession? = null

    // Owner round 7: while alive, this instance accepts
    // queue-drain requests from the Compose downloads
    // activity (FluxQueueDrainBus). Token-checked unregister.
    private var drainBusToken: FluxQueueDrainBus.Token? = null

    // F4.11 round 3: set ONLY by the explicit Cancel
    // button. Download-thread cleanup discards the stage
    // + session only on this flag (or success/mismatch) —
    // lifecycle and failure paths preserve them for resume.
    @Volatile
    private var userRequestedDiscard = false

    @Volatile
    private var activeSessionUrl: String? = null

    @Volatile
    private var activeSessionEtag: String? = null

    // Round 10: companion validator for no-strong-ETag
    // servers (Last-Modified), persisted in the session.
    @Volatile
    private var activeSessionLastModified: String? = null

    @Volatile
    private var activeSessionTotal = -1L

    // Round 12 step 2: pending MediaStore destination URI
    // (string form) for direct-mode transfers; null in
    // stage mode. Seeded from a resumed session and set
    // when the direct destination is created, so every
    // checkpoint snapshot persists it.
    private var activeSessionDestinationUri: String? = null

    // Round 12: journal the direct-destination probe
    // outcome once per process (owner device evidence:
    // a stage-mode run at 04:38 after a direct-mode
    // refusal at 03:59 needed a visible explanation).
    private var directProbeJournaled = false

    // Round 12 (F5.3 wiring): persisted Auto ceiling
    // (FluxSettings.maximumAutoWorkers, default 16),
    // read once at startup. The settings model existed
    // but nothing in the decision path ever read it.
    @Volatile
    private var cachedMaximumAutoWorkers = 16

    @Volatile
    private var lastCheckpointBytes = 0L

    private val sessionExecutor =
        java.util.concurrent.Executors
            .newSingleThreadExecutor { runnable ->
                Thread(runnable, "flux-session-writer")
                    .apply { isDaemon = true }
            }

    private fun sessionDir(): java.io.File =
        java.io.File(noBackupFilesDir, "transfer-session")

    // Round 10 evidence journal (SS5b): every session
    // lifecycle decision is recorded on-device so a
    // future "killed without trace" report can be read
    // back from Diagnostics instead of guessed.
    private fun journal(event: String, detail: String = "") {

        try {

            FluxLifecycleJournal.append(
                sessionDir(), event, detail
            )

        } catch (_: Exception) {
        }
    }

    private fun journalHost(url: String): String {

        return try {
            Uri.parse(url).host ?: "?"
        } catch (_: Exception) {
            "?"
        }
    }

    /**
     * P15 SS04 / F6.3: the capability-driven storage
     * planner is the single strategy decision point.
     * MediaStore pending-destination capabilities are
     * NOT device-proven yet (round-9 probe owed), so
     * every capability except applicationOwned stays
     * false and the planner conservatively returns
     * PRIVATE_STAGE. Step 2 (direct destination, 1x
     * space) flips exactly this evidence source when
     * the on-device probe proves each capability.
     */
    private fun storageStrategy(): FluxStorageStrategy {

        // Round 12 step 2: runtime probe on THIS device
        // (FluxDirectDestination). The probe inserts a
        // pending fixture into Downloads/Flux and proves
        // pending queryability, "rw" positional random
        // access, fsync and reopen-readback against the
        // real provider; any doubt keeps PRIVATE_STAGE.
        // Result is cached process-wide.
        val direct = FluxDirectDestination.isCapable(this)

        if (!directProbeJournaled) {

            directProbeJournaled = true

            journal(
                "DIRECT_PROBE",
                "capable=$direct"
            )
        }

        return FluxStoragePlanner.choose(

            FluxStorageCapabilities(

                applicationOwned = true,
                pendingVisibilitySupported = direct,
                randomAccessVerified = direct,
                truncationVerified = direct,
                reopeningVerified = direct,
                durabilitySupported = direct,
                recoveryReferencePersistable = direct,
                destinationReadbackSupported = direct
            )
        )
    }

    private fun saveSessionSnapshot(
        url: String,
        etag: String?,
        total: Long,
        coverage: List<FluxCoverageInterval>,
        lastModified: String? = null,
        source: String = "checkpoint",
        destinationUri: String? = null
    ) {

        // Round 12 step 2: captured synchronously (not on
        // the session executor) so a following download's
        // reset can never leak into this snapshot. Call
        // sites that do not pass it explicitly inherit
        // the active session's direct destination.
        val effectiveDestination =
            destinationUri ?: activeSessionDestinationUri

        val dir = sessionDir()

        sessionExecutor.execute {

            try {

                FluxTransferSessionStore.save(
                    dir,
                    FluxTransferSession(
                        url = url,
                        etag = etag,
                        totalBytes = total,
                        stageFileName =
                            FluxTransferSessionStore
                                .STAGE_FILE_NAME,
                        coverage = coverage,
                        lastModified = lastModified,
                        destinationUri = effectiveDestination
                    )
                )

                journal(
                    "SESSION_SAVE",
                    "source=$source " +
                    "host=${journalHost(url)} " +
                    "total=$total " +
                    "covered=${coverage.sumOf { it.length }} " +
                    "etag=" + when {
                        etag == null -> "none"
                        etag.startsWith("W/") -> "weak"
                        else -> "strong"
                    } +
                    " modified=" +
                        if (lastModified != null) "yes" else "no" +
                    " dest=" +
                        if (effectiveDestination != null) {
                            "yes"
                        } else {
                            "no"
                        }
                )

            } catch (_: Exception) {

                // Round 13 (Task 9): a failed checkpoint
                // save was previously invisible (empty
                // catch) — BUG-R5's suspect link #1. The
                // journal is the only store of truth here,
                // so record the failure; journal() itself
                // never throws.
                journal(
                    "SESSION_SAVE_FAILED",
                    "source=$source " +
                        "host=${journalHost(url)}"
                )
            }
        }
    }

    /**
     * F4.11: after process death (e.g. cleared from
     * recents), offer the persisted session for resume
     * instead of leaving no trace. The stage file must
     * physically exist; identity is fully revalidated by
     * the engine before staged bytes are trusted.
     */
    // Round 12 (F5.5): single intake for Paste & Download
    // and ACTION_SEND shares. Explicit user action only;
    // HTTPS validation + duplicate policy live in
    // FluxPasteParser (SS10). Idle: first link starts
    // now, rest queue FIFO. Busy: all queue FIFO.
    private fun ingestLinks(text: String) {

        // Phase 9: batch links — one URL per line,
        // HTTPS-only, duplicates skipped (existing
        // queue/active URLs count as existing).
        val existing = HashSet<String>().apply {

            addAll(queueItems.map { it.url })

            activeSessionUrl?.let { add(it) }
        }

        val parsed = FluxPasteParser.parse(
            text, existing
        )

        if (parsed.valid.isEmpty()) {

            status.text = if (parsed.invalid.isNotEmpty()) {

                "Invalid HTTPS URL"

            } else {

                "Clipboard is empty"
            }

        } else {

            val hash = expectedHashInput
                .text.toString().trim()

            input.setText(parsed.valid.first())

            if (engine == null && queueItems.isEmpty() &&
                pendingResume == null
            ) {

                // Idle: first link starts now, the
                // rest wait FIFO behind it. A pending
                // resume offer also blocks the slot
                // (round-13 Task 22): shared/pasted links
                // queue behind it instead of silently
                // starting fresh over the offered resume.
                val rest = parsed.valid.drop(1)

                queueItems.addAll(
                    rest.map {
                        FluxQueuedItem(it, hash)
                    }
                )
                persistQueue()
                refreshQueueUi()

                download(parsed.valid.first())

            } else {

                // Busy (or an offer blocks the slot):
                // everything waits in FIFO order.
                queueItems.addAll(
                    parsed.valid.map {
                        FluxQueuedItem(it, hash)
                    }
                )
                persistQueue()
                refreshQueueUi()

                status.text = "Queued " +
                    parsed.valid.size +
                    " download(s) — " +
                    queueItems.size + " waiting"
            }
        }
    }

    // Round 12 (F5.5 shared links): ACTION_SEND text is
    // fed through the same intake as Paste & Download.
    // EXTRA_TEXT only; no uri/grenade schemes, no
    // auto-open of anything the parser rejects.
    private fun handleShareIntent(intent: Intent?) {

        if (intent?.action != Intent.ACTION_SEND) return

        val text = intent.getStringExtra(
            Intent.EXTRA_TEXT
        ) ?: return

        if (text.isBlank()) return

        journal(
            "SHARE_INTENT",
            "chars=" + text.length
        )

        ingestLinks(text)
    }

    override fun onNewIntent(intent: Intent) {

        super.onNewIntent(intent)

        setIntent(intent)

        handleShareIntent(intent)
    }

    private fun offerResumeIfAvailable() {

        val session = try {

            FluxTransferSessionStore.load(sessionDir())

        } catch (_: Exception) {

            null
        }

        if (session == null) {

            journal("SESSION_LOAD", "result=miss")
            return
        }

        val stage = java.io.File(
            java.io.File(
                noBackupFilesDir,
                "transfer-stage"
            ),
            session.stageFileName
        )

        // Round 12 step 2: direct-mode sessions have no
        // private stage file; the pending destination IS
        // the resumable byte store.
        val destinationOk =
            session.destinationUri?.let { stored ->

                try {

                    contentResolver.openFileDescriptor(
                        Uri.parse(stored), "r"
                    )?.use { it.statSize > 0L } ?: false

                } catch (_: Exception) {

                    false
                }

            } ?: false

        if (!destinationOk &&
            (!stage.isFile || stage.length() == 0L)
        ) {

            journal(
                "SESSION_LOAD",
                "result=stage_missing " +
                "stageBytes=" +
                    if (stage.isFile) stage.length() else -1L
            )
            return
        }

        pendingResume = session

        val pct = if (session.totalBytes > 0L) {

            (session.coveredBytes * 100L /
                session.totalBytes).toInt()

        } else {

            0
        }

        journal(
            "SESSION_LOAD",
            "result=offer pct=$pct " +
            "total=${session.totalBytes} " +
            "covered=${session.coveredBytes} " +
            "etag=" +
                if (session.etag == null) "none" else "present" +
            " modified=" +
                if (session.lastModified != null) "yes" else "no"
        )

        status.text =
            "Paused download found ($pct%) — " +
                "tap Resume Download"

        // F4.11 round 3: prefill the link field too — the
        // owner reported "even the link isn't appearing".
        if (input.text.isEmpty()) {

            input.setText(session.url)
        }

        pauseResume.isEnabled = true
        pauseResume.text = "Resume Download"
    }

    // Phase 9: --- queue + history helpers ----------------

    private fun persistQueue() {

        try {

            FluxTransferQueueStore.save(
                sessionDir(),
                queueItems.toList()
            )

        } catch (_: Exception) {
        }
    }

    private fun queueDisplayName(url: String): String {

        // Owner round 9: same resolver as publication, so
        // the queue row names the file it will become.
        return FluxFileNameResolver.resolve(
            null, url, url, null
        )
    }

    /** Rebuilds the waiting-queue rows (+ active row). */
    private fun refreshQueueUi() {

        if (!::queueContainer.isInitialized) return

        queueContainer.removeAllViews()
        activeQueueLabel = null

        if (engine != null || activeSessionUrl != null) {

            val name = activeQueueName.ifBlank {
                activeSessionUrl?.let { queueDisplayName(it) }
                    ?: "Active download"
            }

            val label = TextView(this).apply {

                text = "Downloading: $name"
                textSize = 14f
                setTextColor(Color.parseColor("#42D6A4"))
                setPadding(0, dp(6), 0, dp(6))
            }

            activeQueueLabel = label

            if (engine != null) {

                // Round 11 (1DM-style delete): deleting the
                // active item cancels it and discards the
                // staged file; the queue then drains onward.
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }

                val deleteActive = Button(this).apply {

                    text = "DELETE"
                    textSize = 12f
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    setBackgroundColor(
                        Color.parseColor("#713344")
                    )
                }

                deleteActive.setOnClickListener {

                    AlertDialog.Builder(this)
                        .setTitle("Delete download?")
                        .setMessage(
                            "Cancel this download and " +
                            "delete its staged file? " +
                            "Queued downloads will continue."
                        )
                        .setPositiveButton("DELETE") { _, _ ->

                            journal(
                                "DELETE_ACTIVE",
                                "host=" + journalHost(
                                    activeSessionUrl ?: ""
                                )
                            )

                            userRequestedDiscard = true

                            FluxTaskRegistry.controller
                                .cancelActive()
                        }
                        .setNegativeButton("NO", null)
                        .show()
                }

                row.addView(
                    label,
                    LinearLayout.LayoutParams(0, -2, 1f)
                )
                row.addView(deleteActive, -2, dp(38))

                queueContainer.addView(row)

            } else {

                queueContainer.addView(label)
            }
        }

        if (queueItems.isEmpty()) {

            if (activeQueueLabel == null) {

                val empty = TextView(this).apply {

                    text = "Queue empty"
                    textSize = 14f
                    setTextColor(Color.parseColor("#97A5BC"))
                    setPadding(0, dp(6), 0, dp(6))
                }

                queueContainer.addView(empty)
            }

            return
        }

        queueItems.forEachIndexed { index, item ->

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val label = TextView(this).apply {

                text = "${index + 1}. " +
                    "${queueDisplayName(item.url)} — Queued"
                textSize = 14f
                setTextColor(Color.parseColor("#F1F5F9"))
                setPadding(0, dp(6), dp(8), dp(6))
            }

            val remove = Button(this).apply {

                text = "DELETE"
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#713344"))
            }

            remove.setOnClickListener {

                // Round 11 (1DM-style): confirm before
                // removing from the queue list. Removal is
                // by identity, not captured index — the
                // queue may have drained behind the dialog.
                AlertDialog.Builder(this)
                    .setTitle("Delete queued download?")
                    .setMessage(
                        "Remove ${queueDisplayName(item.url)} " +
                        "from the queue list? No file has " +
                        "been downloaded for it yet."
                    )
                    .setPositiveButton("DELETE") { _, _ ->

                        val pos = queueItems.indexOfFirst {
                            it.url == item.url
                        }

                        if (pos >= 0) {

                            val removed =
                                queueItems.removeAt(pos)
                            persistQueue()
                            refreshQueueUi()

                            status.text =
                                "Removed from queue: " +
                                queueDisplayName(removed.url)
                        }
                    }
                    .setNegativeButton("NO", null)
                    .show()
            }

            row.addView(
                label,
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            row.addView(remove, -2, dp(40))

            queueContainer.addView(row)
        }
    }

    /** Rebuilds the Done/history rows (newest first). */
    private fun refreshHistoryUi() {

        if (!::historyContainer.isInitialized) return

        historyContainer.removeAllViews()

        val entries = try {

            FluxDownloadHistoryStore.load(sessionDir())

        } catch (_: Exception) {

            emptyList()
        }

        if (entries.isEmpty()) {

            val empty = TextView(this).apply {

                text = "No completed downloads yet"
                textSize = 14f
                setTextColor(Color.parseColor("#97A5BC"))
                setPadding(0, dp(6), 0, dp(6))
            }

            historyContainer.addView(empty)
            return
        }

        for (entry in entries.asReversed().take(20)) {

            // Owner round 7: Done rows carry a DELETE
            // action (delete published file + history
            // entry), mirroring the Compose list button.
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val label = TextView(this).apply {

                text = "Done: ${entry.displayName} • " +
                    mb(entry.bytes.toDouble())
                textSize = 14f
                setTextColor(Color.parseColor("#97A5BC"))
                setPadding(0, dp(6), dp(8), dp(6))
            }

            val delete = Button(this).apply {

                text = "DELETE"
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#713344"))
            }

            delete.setOnClickListener {

                // Round 11 (1DM-style): choose remove-from-
                // list only, or also delete the stored file.
                val deleteFile = CheckBox(this).apply {

                    text = "Delete file from storage as well"
                    isChecked = true
                    setTextColor(Color.parseColor("#F1F5F9"))
                }

                AlertDialog.Builder(this)
                    .setTitle("Delete download?")
                    .setMessage(
                        "Remove ${entry.displayName} " +
                        "from the history list?"
                    )
                    .setView(deleteFile)
                    .setPositiveButton("DELETE") { _, _ ->

                        val deleted = if (deleteFile.isChecked) {

                            FluxStoredFileDeleter
                                .deleteFromStorage(
                                    this, entry.displayName
                                )

                        } else {
                            0
                        }

                        try {

                            FluxDownloadHistoryStore.remove(
                                sessionDir(), entry
                            )

                        } catch (_: Exception) {
                        }

                        refreshHistoryUi()

                        Toast.makeText(
                            this,
                            when {
                                deleteFile.isChecked &&
                                    deleted > 0 ->
                                    "Deleted from storage"

                                deleteFile.isChecked ->
                                    "Removed history entry " +
                                    "(file not found)"

                                else ->
                                    "Removed from list " +
                                    "(file kept)"
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .setNegativeButton("NO", null)
                    .show()
            }

            row.addView(
                label,
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            row.addView(delete, -2, dp(38))

            historyContainer.addView(row)
        }
    }

    /**
     * Phase 9 drain: starts the head waiting item when the
     * slot is free. A paused/offered active transfer blocks
     * the queue (design decision 4) — drain is a no-op
     * while `pendingResume` is set or a transfer is live.
     */
    private fun drainQueue() {

        if (engine != null || pendingResume != null) return
        if (queueItems.isEmpty()) return

        val next = queueItems.removeAt(0)
        persistQueue()
        refreshQueueUi()

        input.setText(next.url)

        if (next.expectedHash.isNotEmpty()) {

            expectedHashInput.setText(next.expectedHash)
        }

        download(next.url, null, next.expectedHash)
    }

    /**
     * F4.11 round 3: this Activity instance is new, but
     * the process-scoped controller still owns a live
     * transfer (relaunch after recents-clear with the
     * process kept alive). Rebind controls + monitor to
     * the running engine instead of showing an idle UI
     * over an invisible download.
     */
    private fun reattachToRunning(task: FluxEngine) {

        engine = task

        journal(
            "RELAUNCH",
            "mode=reattach paused=${task.isPaused()} " +
            "downloaded=${task.downloaded.get()}"
        )

        val now = SystemClock.elapsedRealtime()

        // Round 11: average is session-scoped (since this
        // binding). Backdating by the engine's elapsed
        // inflated the average after a resumed restart
        // because the numerator included covered bytes.
        started = now
        sessionStartBytes = task.downloaded.get()
        resumeBaselineBytes = -1L
        previousTime = now
        previousBytes = task.downloaded.get()
        peakSpeed = 0.0
        sampleGeneration = task.generation
        lastCheckpointBytes = previousBytes

        start.isEnabled = false
        // Phase 9: Paste stays enabled during a transfer —
        // it enqueues waiting items instead of downloading.
        selector.isEnabled = false
        transport.isEnabled = false
        clearLearning.isEnabled = false
        input.isEnabled = false
        expectedHashInput.isEnabled = false

        cancel.isEnabled = true
        pauseResume.isEnabled = true
        pauseResume.text = if (task.isPaused()) {

            "Resume Download"

        } else {

            "Pause Download"
        }

        status.text = if (task.isPaused()) {

            "Paused"

        } else {

            "Downloading to private stage"
        }

        bar.isIndeterminate = task.total < 0L

        // Phase 9: show the reattached transfer + waiting
        // queue (and prefill the link field — round-5 bundle).
        //
        // Round 13 (Task 6 gap): the reattach branch never
        // actually prefilled (activeSessionUrl is null on a
        // fresh Activity instance). The persisted session
        // carries the final URL from transfer start, so
        // prefill from there exactly like the offer branch.
        val persistedSession = try {

            FluxTransferSessionStore.load(
                sessionDir()
            )

        } catch (_: Exception) {

            null
        }

        if (persistedSession != null) {

            activeSessionUrl = persistedSession.url

            if (input.text.isEmpty()) {

                input.setText(persistedSession.url)
            }
        }

        activeSessionUrl?.let { activeQueueName =
            queueDisplayName(it) }
        refreshQueueUi()

        handler.removeCallbacks(monitor)
        handler.postDelayed(monitor, 500L)
    }

    private var started = 0L
    private var previousTime = 0L
    private var previousBytes = 0L
    private var peakSpeed = 0.0
    private var sampleGeneration = 0

    // Round 11 speed glitch: resumed transfers seed the
    // engine counter with already-downloaded bytes. Those
    // bytes must never count as this session's speed:
    // sessionStartBytes scopes the average, and the
    // one-time baseline jump is consumed without entering
    // current/peak calculations.
    private var sessionStartBytes = 0L
    private var resumeBaselineBytes = -1L

    private val modes = intArrayOf(
        0, 1, 2, 4, 8, 16
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // F2.4: startup critical-path trace (P03). Unreached
    // milestones render as unavailable, never fabricated.
    private fun startupTrace(result: FluxResult): String {

        fun stamp(value: Long): String =
            if (value < 0L) "--" else "$value ms"

        return "\nStartup: probe ${stamp(result.startupProbeMs)}" +
            " · first worker ${stamp(result.startupFirstWorkerMs)}" +
            " · 8 workers ${stamp(result.startupEightWorkersMs)}"
    }

    private fun mb(value: Double): String =
        String.format(
            Locale.US,
            "%.2f MB",
            value / 1000000.0
        )

    private fun rate(value: Double): String =
        mb(value) + "/s"

    // Owner large-file requirement (main files 20-50 GB):
    // space messages must read in GB, not 51200.00 MB.
    private fun gb(bytes: Long): String =
        String.format(
            Locale.US,
            "%.1f GB",
            bytes.coerceAtLeast(0L) / 1_000_000_000.0
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            setPadding(
                dp(20),
                dp(24),
                dp(20),
                dp(30)
            )
        }

        scroll.setBackgroundColor(
            Color.parseColor("#090B10")
        )

        scroll.addView(root)
        setContentView(scroll)

        // Round 12 (F5.3 wiring): one-shot settings read.
        // No settings UI exists yet, so the persisted
        // value cannot change under us; any failure
        // (no DataStore file yet, IO error) keeps the
        // default ceiling of 16. Live re-reads land
        // with the settings screen.
        CoroutineScope(Dispatchers.IO).launch {

            try {

                cachedMaximumAutoWorkers =
                    FluxSettingsStore
                        .create(applicationContext)
                        .settings
                        .first()
                        .maximumAutoWorkers

            } catch (_: Exception) {

                // Round 13 (Task 9/P-4): falling back to
                // the default ceiling silently hid
                // DataStore failures. Record it; the
                // default still applies.
                journal(
                    "SETTINGS_READ_FAILED",
                    "ceiling=default16"
                )
            }
        }

        fun label(
            value: String,
            size: Float,
            tint: String
        ): TextView {

            val view = TextView(this).apply {

                text = value
                textSize = size

                setTextColor(Color.parseColor(tint))

                setPadding(
                    0,
                    dp(9),
                    0,
                    dp(7)
                )
            }

            root.addView(view)

            return view
        }

        fun button(
            value: String,
            tint: String
        ): Button {

            val view = Button(this).apply {

                text = value
                textSize = 16f
                isAllCaps = false

                setTextColor(Color.WHITE)

                setBackgroundColor(
                    Color.parseColor(tint)
                )
            }

            val layout =
                LinearLayout.LayoutParams(-1, dp(52))

            layout.topMargin = dp(10)

            root.addView(view, layout)

            return view
        }

        label("FLUX", 34f, "#4388FF")

        label(
            "STABILITY CORE  •  V0.5.2",
            15f,
            "#97A5BC"
        )

        input = EditText(this).apply {

            hint = "Enter direct HTTPS file URL"

            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)

            setBackgroundColor(
                Color.parseColor("#151922")
            )

            setPadding(
                dp(14),
                dp(16),
                dp(14),
                dp(16)
            )
        }

        root.addView(input)

        expectedHashInput = EditText(this).apply {

            hint = "Expected SHA-256 (optional)"
            setSingleLine(true)

            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)

            textSize = 13f

            setBackgroundColor(
                Color.parseColor("#151922")
            )

            setPadding(
                dp(14),
                dp(14),
                dp(14),
                dp(14)
            )
        }

        val hashLayout =
            LinearLayout.LayoutParams(-1, -2)

        hashLayout.topMargin = dp(10)

        root.addView(
            expectedHashInput,
            hashLayout
        )

        label(
            "Download mode",
            15f,
            "#97A5BC"
        )

        selector = Spinner(this)

        val options = arrayOf(
            "Intelligent Auto — learned workers",
            "Single — 1 worker",
            "Dual — 2 workers",
            "Balanced — 4 workers",
            "Performance — up to 8 workers",
            "Maximum — up to 16 workers"
        )

        val modeAdapter = ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            options
        )

        modeAdapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        selector.adapter = modeAdapter

        root.addView(selector, -1, dp(52))

        label(
            "Network transport",
            15f,
            "#97A5BC"
        )

        transport = Spinner(this)

        val transportAdapter = ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            arrayOf(
                "Intelligent Auto — learned transport",
                "HTTP/1.1 — Multi-socket pool",
                "Negotiated — HTTP/2 preferred"
            )
        )

        transportAdapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        transport.adapter = transportAdapter

        root.addView(transport, -1, dp(52))

        paste = button(
            "Paste & Download",
            "#2563EB"
        )

        start = button(
            "Start Download",
            "#24395B"
        )

        status = label(
            "Ready",
            17f,
            "#F1F5F9"
        )

        speed = label(
            "0.00 MB/s",
            32f,
            "#42D6A4"
        )

        bar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        )

        bar.max = 1000

        root.addView(bar, -1, dp(18))

        details = label(
            "No active download",
            15f,
            "#F1F5F9"
        )

        average = label(
            "Average: --",
            15f,
            "#97A5BC"
        )

        peak = label(
            "Peak: --",
            15f,
            "#97A5BC"
        )

        workers = label(
            "Active workers: 0",
            15f,
            "#97A5BC"
        )

        engineMode = label(
            "Engine: Idle",
            15f,
            "#4388FF"
        )

        cancel = button(
            "Cancel Download",
            "#713344"
        )

        cancel.isEnabled = false

        // F4.11 owner-device feedback: pause/resume for
        // the live transfer (in-process transport pause).
        pauseResume = button(
            "Pause Download",
            "#24395B"
        )

        pauseResume.isEnabled = false

        // Phase 9 queue UI: waiting rows appear here;
        // Paste & Download enqueues while busy, drains
        // FIFO as transfers complete.
        label(
            "Queue",
            17f,
            "#F1F5F9"
        )

        queueContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(queueContainer)

        pauseAll = button(
            "Pause all",
            "#24395B"
        )

        resumeAll = button(
            "Resume all",
            "#2563EB"
        )

        label(
            "History / Done",
            17f,
            "#F1F5F9"
        )

        historyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(historyContainer)

        label(
            "Storage: Downloads / Flux",
            14f,
            "#97A5BC"
        )

        diagnostics = label(
            "Diagnostics: Ready",
            14f,
            "#97A5BC"
        )

        diagnostics.setTextIsSelectable(true)

        hashDisplay = label(
            "SHA-256: --",
            13f,
            "#42D6A4"
        )

        hashDisplay.setTextIsSelectable(true)

        copyHash = button(
            "Copy SHA-256",
            "#24395B"
        )

        copyHash.isEnabled = false

        // F3.8 (P16 SS13): on-demand textual diagnostics.
        diagnosticsButton = button(
            "Diagnostics",
            "#24395B"
        )

        diagnosticsButton.setOnClickListener {

            val tail = try {

                FluxLifecycleJournal.tail(sessionDir(), 30)

            } catch (_: Exception) {

                emptyList()
            }

            diagnostics.text =
                FluxTaskRegistry.controller.diagnosticsText() +
                if (tail.isEmpty()) {

                    ""

                } else {

                    "\n\nLifecycle journal:\n" +
                        tail.joinToString("\n")
                }
        }

        // P16 hosting step: open the Compose downloads
        // list (same controller/queue/history sources).
        // Legacy UI remains the launcher pending owner
        // round-7 retest of the queue.
        button(
            "Downloads list (Compose)",
            "#24395B"
        ).setOnClickListener {

            startActivity(
                Intent(this, FluxDownloadsActivity::class.java)
            )
        }

        clearLearning = button(
            "Reset intelligent profiles",
            "#24395B"
        )

        clearLearning.setOnClickListener {

            learning.clear()

            Toast.makeText(
                this,
                "Local performance history cleared",
                Toast.LENGTH_SHORT
            ).show()
        }

        copyHash.setOnClickListener {

            if (lastHash.isNotEmpty()) {

                val clipboard = getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as ClipboardManager

                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "SHA-256",
                        lastHash
                    )
                )

                Toast.makeText(
                    this,
                    "SHA-256 copied",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        paste.setOnClickListener {

            val clipboard = getSystemService(
                Context.CLIPBOARD_SERVICE
            ) as ClipboardManager

            val clip = clipboard.primaryClip

            if (clip == null || clip.itemCount == 0) {

                status.text = "Clipboard is empty"

            } else {

                val text = clip.getItemAt(0)
                    .coerceToText(this)
                    .toString()

                ingestLinks(text)
            }
        }

        start.setOnClickListener {

            download(
                input.text.toString().trim()
            )
        }

        pauseResume.setOnClickListener {

            // F4.11: idle + persisted session from a
            // previous process lifetime -> durable resume.
            val pending = pendingResume

            if (engine == null && pending != null) {

                pendingResume = null

                download(pending.url, pending)

                return@setOnClickListener
            }

            val current = engine ?: return@setOnClickListener

            if (current.isPaused()) {

                current.resume()

                pauseResume.text = "Pause Download"

                status.text = "Resuming..."

            } else {

                current.pause()

                pauseResume.text = "Resume Download"

                status.text = "Paused"

                // BUG-R4: snapshot IMMEDIATELY on pause —
                // coverage snapshots are conservative (they
                // discount in-flight reservations), so this
                // is safe mid-flight, and a recents-clear
                // inside the settle window below still
                // finds a fresh session.
                val immediateUrl = activeSessionUrl
                val immediateTotal = activeSessionTotal

                if (immediateUrl != null && immediateTotal > 0L) {

                    saveSessionSnapshot(
                        immediateUrl,
                        activeSessionEtag,
                        immediateTotal,
                        current.snapshotCoverage(),
                        activeSessionLastModified,
                        "pause_immediate"
                    )
                }

                // F4.11: persist a durable session once
                // workers have parked at buffer boundaries
                // (settle), so coverage is exact even if
                // the process dies right after the tap.
                Thread {

                    try {
                        Thread.sleep(400L)
                    } catch (_: InterruptedException) {
                    }

                    val url = activeSessionUrl
                    val etag = activeSessionEtag
                    val total = activeSessionTotal
                    val modified = activeSessionLastModified

                    if (url != null && total > 0L) {

                        saveSessionSnapshot(
                            url,
                            etag,
                            total,
                            current.snapshotCoverage(),
                            modified,
                            "pause_settle"
                        )
                    }

                }.start()
            }
        }

        cancel.setOnClickListener {

            val current = engine

            // Explicit user discard: thread cleanup may
            // delete stage + session (F4.11 round 3).
            userRequestedDiscard = true

            FluxTaskRegistry.controller.cancelActive()

            cancel.isEnabled = false

            pauseResume.isEnabled = false

            status.text = if (
                current?.isCancelled() == true
            ) {
                "Cancelling..."
            } else {
                "Finalizing publication..."
            }
        }
        // Phase 9: Pause all / Resume all. Pause all only
        // ever pauses (no toggle); Resume all resumes the
        // live paused transfer, the durable offer, or —
        // when idle — drains the waiting queue.
        pauseAll.setOnClickListener {

            val current = engine

            if (current != null && !current.isPaused()) {

                pauseResume.performClick()
            }
        }

        resumeAll.setOnClickListener {

            val current = engine

            when {

                engine == null && pendingResume != null ->

                    pauseResume.performClick()

                current != null && current.isPaused() ->

                    pauseResume.performClick()

                engine == null ->

                    drainQueue()

                else -> {
                    // Live and running: nothing to resume.
                }
            }
        }

        // Phase 9: restore persisted queue + Done history
        // before relaunch decisions (reattach / offer /
        // drain) render or act on them.
        queueItems.clear()
        queueItems.addAll(
            try {
                FluxTransferQueueStore.load(sessionDir())
            } catch (_: Exception) {
                emptyList()
            }
        )
        refreshQueueUi()
        refreshHistoryUi()

        // Owner round 7: accept queue-drain requests from
        // the Compose downloads activity while alive.
        drainBusToken = FluxQueueDrainBus.register {
            drainQueue()
        }

        // F4.11 round 3 relaunch logic: if the process
        // survived (e.g. recents-clear kept it cached), a
        // transfer may still be running under the
        // controller — reattach this UI to it. Only when
        // no transfer is live do we offer durable resume
        // from the persisted session.
        val running = FluxTaskRegistry.controller.active

        if (running != null && !running.isCancelled()) {

            reattachToRunning(running)

        } else {

            offerResumeIfAvailable()

            // Phase 9: idle relaunch with waiting items
            // (process died while transfers queued) —
            // start draining unless a resume offer is
            // blocking the slot.
            if (pendingResume == null) {

                drainQueue()
            }
        }

        // Round 12 (F5.5): cold-start share delivery.
        handleShareIntent(intent)
    }

    private val monitor = object : Runnable {

        override fun run() {

            val task = engine ?: return

            if (verifying) return

            // F4.11 round 3: reattached UI whose transfer
            // finished under a previous Activity instance
            // (controller.active cleared by its finally):
            // reset controls instead of polling forever.
            if (
                FluxTaskRegistry.controller
                    .cardSnapshot(null) == null
            ) {

                engine = null

                start.isEnabled = true
                paste.isEnabled = true
                selector.isEnabled = true
                transport.isEnabled = true
                clearLearning.isEnabled = true
                input.isEnabled = true
                expectedHashInput.isEnabled = true
                cancel.isEnabled = false
                pauseResume.isEnabled = false

                val finishedCompleted =
                    task.total > 0L &&
                        task.downloaded.get() >= task.total

                status.text = if (finishedCompleted) {

                    "Completed"

                } else {

                    "Stopped"
                }

                // Phase 9: reflect any background Done
                // record, and drain the queue when the
                // finished-under-us transfer frees the slot.
                activeQueueName = ""
                refreshQueueUi()
                refreshHistoryUi()

                if (finishedCompleted) {

                    drainQueue()
                }

                return
            }

            val now = SystemClock.elapsedRealtime()

            val done = task.downloaded.get()
            val total = task.total

            val elapsed =
                (now - started).coerceAtLeast(1L)

            if (
                sampleGeneration != task.generation ||
                done < previousBytes
            ) {
                previousBytes = done
                previousTime = now
                peakSpeed = 0.0
                sampleGeneration = task.generation
            }

            if (resumeBaselineBytes >= 0L &&
                done >= resumeBaselineBytes
            ) {

                sessionStartBytes = resumeBaselineBytes
                resumeBaselineBytes = -1L
                previousBytes = done
                previousTime = now
                peakSpeed = 0.0
            }

            val delta =
                (now - previousTime).coerceAtLeast(1L)

            val current = FluxSessionSpeed.current(
                done, previousBytes, delta
            )

            val avg = FluxSessionSpeed.average(
                done, sessionStartBytes, elapsed
            )

            peakSpeed = maxOf(peakSpeed, current)

            speed.text = rate(current)

            average.text =
                "Average: " + rate(avg)

            peak.text =
                "Peak: " + rate(peakSpeed)

            workers.text =
                "Active workers: " +
                task.activeWorkers.get() +
                " / " + task.workerLimit +
                " | Retries: " + task.retries.get()

            engineMode.text =
                "Engine: " + task.mode +
                " | Splits: " +
                task.tailSplits.get() +
                " | Stalls: " +
                task.metrics.stalls.get()

            // Phase 9: live queue row percentage.
            activeQueueLabel?.let { row ->

                val pct = if (total > 0L) {

                    (done * 100L / total).coerceIn(0L, 100L)

                } else {

                    -1L
                }

                row.text = if (pct >= 0L) {

                    "Downloading: $activeQueueName — $pct%"

                } else {

                    "Downloading: $activeQueueName"
                }
            }

            // F4.11 + BUG-R4: the monitor owns the status
            // line during a live transfer — stale texts
            // (offer, invalid-URL error, Paused/Resuming)
            // must not persist over running progress.
            if (task.isPaused()) {

                status.text = "Paused"

            } else if (
                status.text == "Paused" ||
                status.text == "Resuming..." ||
                status.text == "Invalid HTTPS URL" ||
                status.text.startsWith("Paused download found")
            ) {

                status.text = "Downloading to private stage"
            }

            if (total > 0) {

                bar.isIndeterminate = false

                val ratio =
                    (done.toDouble() / total)
                        .coerceIn(0.0, 1.0)

                bar.progress = (ratio * 1000).toInt()

                val eta = if (current > 0 && total > done) {

                    ((total - done) / current)
                        .toLong()
                        .toString() + "s left"

                } else {

                    "--"
                }

                details.text =
                    mb(done.toDouble()) +
                    " / " +
                    mb(total.toDouble()) +
                    " | " +
                    (ratio * 100).toInt() +
                    "% | " + eta

            } else {

                bar.isIndeterminate = true

                details.text = mb(done.toDouble())
            }

            previousBytes = done
            previousTime = now

            // F4.11 durable checkpoints: persist coverage
            // after every >=4 MiB of newly committed bytes,
            // so clearing the app from recents mid-download
            // still leaves a resumable session behind.
            if (task.total > 0L &&
                done - lastCheckpointBytes >= 4L * 1024L * 1024L
            ) {

                lastCheckpointBytes = done

                val url = activeSessionUrl
                val etag = activeSessionEtag
                val total = activeSessionTotal

                if (url != null && total > 0L) {

                    val coverage = task.snapshotCoverage()

                    saveSessionSnapshot(
                        url,
                        etag,
                        total,
                        coverage,
                        activeSessionLastModified,
                        "monitor"
                    )
                }
            }

            handler.postDelayed(this, 500)
        }
    }

    private fun download(
        link: String,
        resume: FluxTransferSession? = null,
        expectedHashOverride: String? = null
    ) {

        if (engine != null) return

        // BUG-R4 (MASTER-PROMPT SS5): the persisted session
        // is cleared ONLY once a fresh transfer actually
        // starts (just before controller.start below) —
        // never before URL/hash validation. Previously an
        // invalid Start/Paste tap while a resume was merely
        // offered destroyed the session and the offer.

        val url = link.toHttpUrlOrNull()

        if (
            url == null ||
            !url.isHttps ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty()
        ) {
            status.text = "Invalid HTTPS URL"
            return
        }

        // Phase 9: queued items carry the hash captured
        // at enqueue time; direct starts read the field.
        val expectedHash = expectedHashOverride
            ?: expectedHashInput.text.toString().trim()

        if (
            expectedHash.isNotEmpty() &&
            !FluxGuard.validHash(expectedHash)
        ) {
            status.text = "Invalid SHA-256: expected 64 hex characters"
            return
        }

        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .header("Accept", "*/*")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
            .build()

        val selected =
            modes[selector.selectedItemPosition.coerceAtLeast(0)]


        val requestedTransport =
            transport.selectedItemPosition
                .coerceAtLeast(0)

        val networkType = learning.network()

        val decision = learning.decide(
            url.host,
            networkType,
            requestedTransport,
            selected,
            cachedMaximumAutoWorkers
        )

        val transportMode = decision.transport

        val learned = decision.workers

        val networkStats = FluxTransportStats()

        val selectedClient = when (transportMode) {
            1 -> h1Client
            else -> client
        }

        val transferClient =
            selectedClient.newBuilder()
                .eventListener(networkStats)
                .build()

        // F4.1: transfer ownership lives in the application-
        // scoped controller; the Activity only holds the
        // returned handle for polling/rendering.
        // BUG-R4: validation passed and a fresh transfer
        // is about to start — only now may it supersede a
        // persisted session offered for resume.
        if (resume == null) {

            pendingResume = null

            journal("SESSION_CLEAR", "reason=fresh_start")

            try {
                FluxTransferSessionStore.clear(sessionDir())
            } catch (_: Exception) {
            }
        }

        val task = FluxTaskRegistry.controller.start(
            FluxTaskConfig(
                client = transferClient,
                learnedWorkers = learned
            )
        )

        journal(
            "TRANSFER_START",
            "mode=" + if (resume != null) "resume" else "fresh" +
            " host=${url.host} " +
            "covered=${resume?.coveredBytes ?: 0L}"
        )

        val selectedProtocol =
            if (transportMode == 1) {
                "HTTP/1.1 multi-socket"
            } else {
                "Negotiated HTTP/2 preferred"
            }

        engine = task

        // F4.7: foreground-service host (P14). Started
        // immediately after controller.start so the
        // foreground call lands inside the platform
        // window; only the guessed file name travels in
        // the intent — never the URL itself.
        try {
            startForegroundService(
                FluxTransferService.startIntent(
                    this,
                    FluxFileNameResolver.resolve(
                        null, url.toString(), url.toString(), null
                    )
                )
            )
        } catch (e: Exception) {
            // Hosting is best-effort; transfer ownership
            // stays with the controller regardless.
        }

        verifying = false

        lastHash = ""

        expectedHashInput.isEnabled = false

        copyHash.isEnabled = false

        hashDisplay.text = "SHA-256: Pending"

        diagnostics.text =
            "Transport: $selectedProtocol" +
            "\nNetwork: $networkType" +
            "\nSelection: ${decision.reason}" +
            "\nConfidence: ${decision.confidence}%" +
            "\nInitial workers: $learned" 

        started = SystemClock.elapsedRealtime()

        previousTime = started
        previousBytes = 0L
        sessionStartBytes = resume?.coveredBytes ?: 0L
        resumeBaselineBytes = resume?.coveredBytes ?: 0L
        lastCheckpointBytes = 0L
        userRequestedDiscard = false
        activeSessionUrl = null
        activeSessionEtag = null
        activeSessionLastModified = null
        activeSessionTotal = -1L
        activeSessionDestinationUri =
            resume?.destinationUri
        peakSpeed = 0.0
        sampleGeneration = 0

        start.isEnabled = false
        // Phase 9: Paste stays enabled — while busy it
        // enqueues waiting items (batch paste included).
        selector.isEnabled = false
        transport.isEnabled = false
        clearLearning.isEnabled = false
        input.isEnabled = false
        cancel.isEnabled = true
        pauseResume.isEnabled = true
        pauseResume.text = "Pause Download"

        // Phase 9: name the active queue row.
        activeQueueName = queueDisplayName(url.toString())
        refreshQueueUi()

        status.text = "Connecting..."
        speed.text = "0.00 MB/s"
        details.text = "Resolving file..."
        average.text = "Average: --"
        peak.text = "Peak: --"
        workers.text = "Active workers: 0"
        engineMode.text = "Engine: Starting"

        bar.progress = 0
        bar.isIndeterminate = true

        handler.removeCallbacks(monitor)
        handler.postDelayed(monitor, 500)

        // Round 10: checkpoints must not die with the
        // Activity. The UI monitor above stops when this
        // activity is destroyed (recents/background), so
        // a transfer-thread loop keeps the durable session
        // current until the transfer ends. Snapshots are
        // conservative (in-flight bytes discounted), the
        // same property the pause-immediate save relies on.
        val transferEnded =
            java.util.concurrent.atomic.AtomicBoolean(false)

        Thread {

            while (!transferEnded.get()) {

                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }

                if (transferEnded.get()) break

                val cpUrl = activeSessionUrl
                val cpTotal = activeSessionTotal

                if (cpUrl != null && cpTotal > 0L &&
                    !task.isCancelled()
                ) {

                    saveSessionSnapshot(
                        cpUrl,
                        activeSessionEtag,
                        cpTotal,
                        task.snapshotCoverage(),
                        activeSessionLastModified,
                        "bg_checkpoint"
                    )

                    lastCheckpointBytes =
                        task.downloaded.get()
                }
            }

        }.apply {
            name = "flux-checkpointer"
            isDaemon = true
        }.start()

        Thread {

            var stage: java.io.File? = null

            var stageRandom: java.io.RandomAccessFile? = null

            // Round 12 step 2: direct destination state
            // for this transfer (see FluxDirectDestination).
            var directUri: Uri? = null

            var directStream:
                ParcelFileDescriptor.AutoCloseOutputStream? =
                    null

            var directChannel: FileChannel? = null

            val directMode =
                storageStrategy() ==
                    FluxStorageStrategy
                        .DIRECT_PENDING_DESTINATION

            var stageResponse: Response? = null

            var stageSize = -1L

            var stageStart = 0L

            // F1.6 (P15 SS02/SS06): once transfer completion is
            // reached and verification/copy begins, a publication
            // failure must preserve the valid private stage rather
            // than deleting it in finally. Reset to false only
            // after publication succeeds (stage then obsolete).
            // Mid-transfer failures still clean up as before.
            var preserveStage = false

            // F4.11: set when a durable resume fails
            // identity validation; the thread relaunches a
            // fresh download after cleanup (see thread end).
            var pendingRestartUrl: String? = null

            // F4.11 round 3: true only after successful
            // publication. Cleanup discards stage+session
            // only on success / explicit user cancel /
            // mismatch restart — never on lifecycle or
            // network failure paths (resume must survive).
            var completedSuccessfully = false

            var pending: Uri? = null
            var output: FileOutputStream? = null
            var name = "Flux-download.bin"

            // Round 12 (.bin recurrence): magic-byte
            // sniffing helpers. Header-only naming stays
            // ".bin" on application/octet-stream hosts;
            // the payload's own first bytes decide.
            fun extensionOf(value: String): String? {

                val dot = value.lastIndexOf('.')

                return if (dot > 0) {
                    value.substring(dot + 1).lowercase()
                } else {
                    null
                }
            }

            fun peekPrefix(
                response: Response
            ): ByteArray? {

                return try {
                    response.peekBody(512).bytes()
                } catch (_: Exception) {
                    null
                }
            }

            fun readHead(
                input: java.io.InputStream
            ): ByteArray {

                val buffer = ByteArray(512)
                var offset = 0

                while (offset < buffer.size) {

                    val count = input.read(
                        buffer, offset, buffer.size - offset
                    )

                    if (count <= 0) break

                    offset += count
                }

                return if (offset == buffer.size) {
                    buffer
                } else {
                    buffer.copyOf(offset)
                }
            }

            fun needsSniff(
                extension: String?
            ): Boolean =
                extension == null ||
                    extension == "bin" ||
                    extension in setOf(
                        "zip", "mkv", "webm",
                        "mp4", "mov", "m4v"
                    )

            fun sniffCorrectedName(
                current: String,
                prefix: ByteArray?
            ): Pair<String, String>? {

                if (prefix == null ||
                    prefix.isEmpty()
                ) {
                    return null
                }

                // Round 13 (SS-A): generic names take the
                // plain correction; container names whose
                // extension confidently contradicts the
                // offset-0 magic (zip-named MKV, video-named
                // zip) take the contradiction correction.
                val corrected =
                    FluxContentSniffer.correctedName(
                        current, prefix
                    ) ?: FluxContentSniffer
                        .contradictionCorrection(
                            current, prefix
                        ) ?: return null

                return FluxSafeName.sanitize(
                    corrected.first
                ) to corrected.second.mimeType
            }

            fun discardPending() {

                try {
                    output?.close()
                } finally {

                    output = null

                    pending?.let { uri ->

                        if (directMode && uri == directUri) {

                            // Round 12 step 2: this pending
                            // item IS the transfer's byte
                            // store. A publication-phase
                            // failure must preserve it so
                            // the persisted session can
                            // resume into it; only the
                            // finally discard path
                            // (success/cancel/mismatch)
                            // may delete it.
                            return@let
                        }

                        val deleted = contentResolver.delete(
                            uri,
                            null,
                            null
                        )

                        if (deleted != 1) {
                            throw IOException(
                                "Cannot remove unfinished file"
                            )
                        }
                    }

                    pending = null
                }
            }

            // Round 12 step 2: create (or reopen, when
            // resuming) the pending MediaStore destination
            // and return its positional channel. The
            // engine writes 1x bytes straight into
            // Downloads/Flux; publication later just
            // flips IS_PENDING. Idempotent within a
            // transfer: the engine may open more than
            // once (probe + transfer), so an existing
            // channel is reused, never re-truncated.
            fun openDirectDestination(
                response: Response
            ): FileChannel {

                directChannel?.let { return it }

                val storedUri = resume?.destinationUri

                val uri = if (storedUri != null) {

                    val parsed = try {
                        Uri.parse(storedUri)
                    } catch (_: Exception) {
                        null
                    }

                    if (parsed == null) {
                        error("Direct destination invalid")
                    }

                    parsed

                } else {

                    val mime = response.body
                        ?.contentType()
                        ?.toString()
                        ?.substringBefore(';')
                        ?: "application/octet-stream"

                    var provisional = FluxSafeName.sanitize(
                        FluxFileNameResolver.resolve(
                            response.header(
                                "Content-Disposition"
                            ),
                            response.request.url.toString(),
                            url.toString(),
                            mime
                        )
                    )

                    var provisionalMime = mime

                    // Round 12 (.bin recurrence): headers
                    // alone publish a generic name on
                    // octet-stream hosts — sniff instead.
                    val provisionalExt =
                        extensionOf(provisional)

                    if (needsSniff(provisionalExt)) {

                        val corrected =
                            sniffCorrectedName(
                                provisional,
                                peekPrefix(response)
                            )

                        if (corrected != null) {

                            provisional = corrected.first
                            provisionalMime = corrected.second
                        }
                    }

                    val values = ContentValues().apply {

                        put(
                            MediaStore.Downloads.DISPLAY_NAME,
                            provisional
                        )

                        put(
                            MediaStore.Downloads.MIME_TYPE,
                            provisionalMime
                        )

                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS +
                                "/Flux"
                        )

                        put(
                            MediaStore.Downloads.IS_PENDING,
                            1
                        )
                    }

                    try {

                        contentResolver.insert(
                            MediaStore.Downloads
                                .EXTERNAL_CONTENT_URI,
                            values
                        )

                    } catch (_: IllegalStateException) {

                        val dot = provisional
                            .lastIndexOf('.')

                        val base = if (dot > 0) {
                            provisional.substring(0, dot)
                        } else {
                            provisional
                        }

                        val ext = if (dot > 0) {
                            provisional.substring(dot)
                        } else {
                            ""
                        }

                        val uniqueName =
                            FluxSafeName.sanitize(
                                "${base.take(80)}_" +
                                (System.currentTimeMillis() %
                                    1000000) + ext
                            )

                        values.put(
                            MediaStore.Downloads
                                .DISPLAY_NAME,
                            uniqueName
                        )

                        contentResolver.insert(
                            MediaStore.Downloads
                                .EXTERNAL_CONTENT_URI,
                            values
                        )
                    } ?: error("Cannot create direct destination")
                }

                val descriptor =
                    contentResolver.openFileDescriptor(
                        uri, "rw"
                    ) ?: error("Cannot open direct destination")

                val stream =
                    ParcelFileDescriptor
                        .AutoCloseOutputStream(descriptor)

                directUri = uri
                directStream = stream
                activeSessionDestinationUri = uri.toString()

                val channel = stream.channel

                directChannel = channel

                if (resume == null) {
                    channel.truncate(0)
                }

                journal(
                    "DIRECT_OPEN",
                    "host=" + journalHost(url.toString()) +
                        " resumed=" + (resume != null)
                )

                return channel
            }

            fun openDestination(
                response: Response,
                total: Long
            ): FileChannel {

                if (pending != null) {
                    discardPending()
                }

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val mime = response.body
                    ?.contentType()
                    ?.toString()
                    ?.substringBefore(';')
                    ?: "application/octet-stream"

                // Owner round 9: proper server/URL name
                // (Content-Disposition, query, final path)
                // with MIME-corrected extension — endpoint
                // URLs no longer publish as "dl.bin" for
                // known media types.
                name = FluxSafeName.sanitize(
                    FluxFileNameResolver.resolve(
                        response.header("Content-Disposition"),
                        response.request.url.toString(),
                        url.toString(),
                        mime
                    )
                )

                var effectiveMime = mime

                // Round 12 (.bin recurrence): header-only
                // naming stays generic on octet-stream
                // hosts; sniff the payload magic instead.
                val resolvedExt = extensionOf(name)

                if (needsSniff(resolvedExt)) {

                    val corrected = sniffCorrectedName(
                        name, peekPrefix(response)
                    )

                    if (corrected != null) {

                        name = corrected.first
                        effectiveMime = corrected.second
                    }
                }

                val values = ContentValues().apply {

                    put(
                        MediaStore.Downloads.DISPLAY_NAME,
                        name
                    )

                    put(
                        MediaStore.Downloads.MIME_TYPE,
                        effectiveMime
                    )

                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/Flux"
                    )

                    put(
                        MediaStore.Downloads.IS_PENDING,
                        1
                    )
                }

                val uri = try {
                    contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    )
                } catch (_: IllegalStateException) {
                    val dot = name.lastIndexOf('.')
                    val base = if (dot > 0) name.substring(0, dot) else name
                    val ext = if (dot > 0) name.substring(dot) else ""
                    val uniqueName = FluxSafeName.sanitize(
                        "${base.take(80)}_${System.currentTimeMillis() % 1000000}$ext"
                    )
                    name = uniqueName
                    values.put(MediaStore.Downloads.DISPLAY_NAME, uniqueName)
                    contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    )
                } ?: error("Cannot create file")

                pending = uri

                val descriptor =
                    contentResolver.openFileDescriptor(
                        uri,
                        "rw"
                    ) ?: error("Cannot open destination")

                val stream =
                    ParcelFileDescriptor.AutoCloseOutputStream(
                        descriptor
                    )

                output = stream

                val channel = stream.channel

                channel.truncate(0)

                val displayName = name

                val protocol = response.protocol.toString()

                val httpCode = response.code

                val serverHost = response.request.url.host

                val responseTag = response.header("ETag")

                val validator = when {

                    responseTag == null -> "Missing"

                    responseTag.startsWith("W/", true) ->
                        "Weak ETag"

                    else -> "ETag present"
                }

                var redirects = 0

                var prior = response.priorResponse

                while (prior != null) {

                    if (prior.isRedirect) {
                        redirects++
                    }

                    prior = prior.priorResponse
                }

                val networkInfo =
                    "Host: $serverHost\n" +
                    "HTTP: $httpCode | $protocol\n" +
                    "MIME: $mime\n" +
                    "Redirects: $redirects\n" +
                    "Validator: $validator\n" +
                    "Expected bytes: $total" 

                runOnUiThread {

                    if (engine === task && !task.isCancelled()) {

                        status.text = displayName

                        diagnostics.text = networkInfo

                        bar.isIndeterminate = total < 0
                    }
                }

                return channel
            }

            try {

                stageStart = SystemClock.elapsedRealtime()

                val stageDirectory =
                    java.io.File(
                        noBackupFilesDir,
                        "transfer-stage"
                    )

                if (
                    !stageDirectory.exists() &&
                    !stageDirectory.mkdirs()
                ) {
                    error("Cannot create staging directory")
                }

                // F4.11: stable stage name — the persisted
                // session refers to this exact file across
                // process death. Fresh downloads truncate
                // it in open(); resumes preserve it.
                val stageFile =
                    java.io.File(
                        stageDirectory,
                        resume?.stageFileName
                            ?: FluxTransferSessionStore
                                .STAGE_FILE_NAME
                    )

                stage = stageFile

                val result = try {

                    task.download(
                        request,
                        selected,
                        resume?.let { session ->
                            ResumeState(
                                coverage = session.coverage,
                                etag = session.etag,
                                totalBytes = session.totalBytes,
                                lastModified =
                                    session.lastModified
                            )
                        }
                    ) { response, expected ->

                    stageRandom?.close()

                    if (expected > 0L) {

                        // P15 SS08/SS09 space gate (owner
                        // large-file requirement): stage and
                        // final copy coexist at publication
                        // peak under PRIVATE_STAGE, so the
                        // requirement is remaining + export +
                        // margin. Resume-aware: bytes the
                        // durable session already staged are
                        // not charged twice.
                        val available =
                            stageDirectory.usableSpace

                        val reserve =
                            16L * 1024 * 1024

                        val alreadyStaged =
                            (resume?.coveredBytes ?: 0L)
                                .coerceIn(0L, expected)

                        val remaining =
                            expected - alreadyStaged

                        val strategy = storageStrategy()

                        // Round 12 device-evidence fix:
                        // strategy-aware gate (direct =
                        // 1x, stage = 2x). The previous
                        // call charged full export bytes
                        // even for direct mode and refused
                        // a 26.5 GB file with 51.9 GB free.
                        val required =
                            FluxSpaceGate.requiredBytes(
                                strategy,
                                remaining,
                                expected,
                                reserve
                            )

                        val decision =
                            FluxSpaceGate.decide(

                                strategy,

                                available
                                    .takeIf { it > 0L },

                                remaining,
                                expected,
                                reserve
                            )

                        // SS09 UNKNOWN (usableSpace reports
                        // 0): explicit safe policy = proceed
                        // (unchanged from prior behaviour);
                        // only a proven INSUFFICIENT refuses.
                        if (decision ==
                            FluxSpaceDecision.INSUFFICIENT
                        ) {
                            error(
                                "Not enough free space: " +
                                "needs about " +
                                gb(required) +
                                " (" +
                                if (strategy ==
                                    FluxStorageStrategy
                                        .DIRECT_PENDING_DESTINATION
                                ) {
                                    "direct to Downloads/Flux"
                                } else {
                                    "stage + final copy"
                                } +
                                "), only " + gb(available) +
                                " free. Free up space, " +
                                "then try again."
                            )
                        }
                    }

                    stageResponse = response

                    stageSize = expected

                    // F4.11: remember session identity for
                    // checkpoints; persist an initial
                    // (empty-coverage) session right away so
                    // even an instant process kill leaves a
                    // resumable record behind.
                    val sessionUrl =
                        response.request.url.toString()

                    activeSessionUrl = sessionUrl
                    activeSessionEtag =
                        response.header("ETag")
                    activeSessionLastModified =
                        response.header("Last-Modified")
                    activeSessionTotal = expected

                    // Round 12 step 2: create/reopen the
                    // direct destination BEFORE the initial
                    // snapshot below, so the persisted
                    // session carries its URI from the
                    // very first checkpoint.
                    if (directMode &&
                        directChannel == null
                    ) {

                        openDirectDestination(response)
                    }

                    if (resume == null && expected >= 0L) {

                        saveSessionSnapshot(
                            sessionUrl,
                            activeSessionEtag,
                            expected,
                            emptyList(),
                            activeSessionLastModified,
                            "initial"
                        )
                    }

                    val channel = if (directMode) {

                        directChannel
                            ?: error(
                                "Direct destination not opened"
                            )

                    } else {

                        val random =
                            java.io.RandomAccessFile(
                                stageFile, "rw"
                            )

                        // Fresh downloads truncate the stable
                        // stage file; resumes preserve staged
                        // bytes and rely on absolute positional
                        // writes (append mode would
                        // force EOF writes on Linux and
                        // corrupt resume).
                        if (resume == null) {

                            random.setLength(0L)
                        }

                        stageRandom = random

                        random.channel
                    }

                    val host = response.request.url.host

                    val protocol =
                        response.protocol.toString()

                    runOnUiThread {

                        if (
                            engine === task &&
                            !task.isCancelled()
                        ) {

                            status.text =
                                if (directMode) {

                                    "Downloading directly " +
                                    "to Downloads/Flux"

                                } else {

                                    // Round 13 (Task 9/17):
                                    // name the fallback so
                                    // the owner never again
                                    // has to guess why a
                                    // transfer is staging.
                                    "Downloading to private " +
                                        "stage (direct " +
                                        "destination unavailable)"
                                }

                            diagnostics.text =
                                "Host: $host" +
                                "\nProtocol: $protocol" +
                                "\nExpected bytes: $expected" +
                                "\nLearned start: $learned workers" +
                                "\nGeneration: ${task.controller.generation}"
                        }
                    }

                    channel
                    }

                } catch (e: ResumeMismatchException) {

                    journal(
                        "RESUME_MISMATCH",
                        e.message ?: e.javaClass.simpleName
                    )

                    // F4.11: identity drift on resume — the
                    // outer catch/finally cleans up the
                    // stage + session, then the thread end
                    // relaunches a fresh download.
                    if (resume != null) {

                        pendingRestartUrl = resume.url
                    }

                    throw e
                }

                stageRandom?.close()
                stageRandom = null

                val transferFinished =
                    SystemClock.elapsedRealtime()

                if (directMode) {

                    val directSize =
                        directChannel?.size() ?: -1L

                    runCatching {
                        directChannel?.force(false)
                    }

                    directStream?.close()
                    directStream = null
                    directChannel = null

                    if (directSize != result.bytes) {
                        error("Direct destination size mismatch")
                    }

                } else if (stageFile.length() != result.bytes) {
                    error("Staging size mismatch")
                }

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val metadata = stageResponse
                    ?: error("Missing response metadata")

                if (directMode) {

                    // Round 12 step 2: the bytes already
                    // live in the pending destination.
                    // Align its name with the transfer
                    // response (rename while still
                    // pending), then fall through to the
                    // shared verify-statSize-publish block
                    // with pending pointing at it.
                    val destUri = directUri
                        ?: error("Missing direct destination")

                    pending = destUri

                    val mime = metadata.body
                        ?.contentType()
                        ?.toString()
                        ?.substringBefore(';')
                        ?: "application/octet-stream"

                    name = FluxSafeName.sanitize(
                        FluxFileNameResolver.resolve(
                            metadata.header(
                                "Content-Disposition"
                            ),
                            metadata.request.url.toString(),
                            url.toString(),
                            mime
                        )
                    )

                    var renameMime = mime

                    // Round 12 (.bin recurrence): align
                    // the pending row's name AND type
                    // with the sniffed payload magic.
                    val renameExt = extensionOf(name)

                    if (needsSniff(renameExt)) {

                        val corrected =
                            sniffCorrectedName(
                                name, peekPrefix(metadata)
                            )

                        if (corrected != null) {

                            name = corrected.first
                            renameMime = corrected.second
                        }
                    }

                    try {

                        val rename = ContentValues().apply {
                            put(
                                MediaStore.Downloads
                                    .DISPLAY_NAME,
                                name
                            )

                            put(
                                MediaStore.Downloads
                                    .MIME_TYPE,
                                renameMime
                            )
                        }

                        contentResolver.update(
                            destUri, rename, null, null
                        )

                    } catch (_: Exception) {
                    }

                } else {

                    openDestination(metadata, stageSize)
                }

                val publicationOutput = output

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val uri = pending
                    ?: error("Missing destination")


                var actualName = contentResolver.query(
                    uri,
                    arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->

                    if (cursor.moveToFirst()) {
                        cursor.getString(0)
                    } else {
                        null
                    }

                } ?: name

                // Round 12 (.bin recurrence): final safety
                // net — sniff the actual stored bytes
                // (stage head or pending-destination head)
                // and rename BEFORE verification/publish
                // if the name is still generic. Cosmetic
                // only: any failure keeps the old name.
                val storedExt = extensionOf(actualName)

                if (needsSniff(storedExt)) {

                    try {

                        val head = if (directMode) {

                            contentResolver
                                .openInputStream(uri)
                                ?.use { readHead(it) }

                        } else {

                            java.io.FileInputStream(
                                stageFile
                            ).use { readHead(it) }
                        }

                        val corrected = sniffCorrectedName(
                            actualName, head
                        )

                        if (corrected != null) {

                            val renameValues =
                                ContentValues().apply {

                                    put(
                                        MediaStore.Downloads
                                            .DISPLAY_NAME,
                                        corrected.first
                                    )

                                    put(
                                        MediaStore.Downloads
                                            .MIME_TYPE,
                                        corrected.second
                                    )
                                }

                            if (contentResolver.update(
                                    uri, renameValues,
                                    null, null
                                ) == 1
                            ) {

                                journal(
                                    "NAME_SNIFF",
                                    "from=" + actualName +
                                        " to=" + corrected.first
                                )

                                actualName = corrected.first
                                name = corrected.first
                            }
                        }

                    } catch (_: Exception) {
                    }
                }

                runOnUiThread {

                    if (
                        engine === task &&
                        !task.isCancelled()
                    ) {

                        verifying = true

                        handler.removeCallbacks(monitor)

                        status.text =
                            "Verifying and publishing..."

                        engineMode.text =
                            "Engine: Sequential copy + SHA-256"

                        workers.text =
                            "Active workers: 0"

                        bar.isIndeterminate = true
                    }
                }

                val verificationStart =
                    SystemClock.elapsedRealtime()

                preserveStage = true

                // Round 13 (Task 32 holes class): the
                // server-total expectation catches
                // truncation, but a same-length file with
                // zero-filled holes would pass every size
                // check. Require the union of persisted
                // resume coverage and the engine's own
                // coverage intervals to span the full
                // server total before verifying/publishing
                // anything. Failure preserves the stage
                // (preserveStage above) for resume/repair.
                if (stageSize > 0L) {

                    val unionCoverage =
                        (resume?.coverage.orEmpty() +
                            task.snapshotCoverage())
                            .filter {
                                it.start < stageSize
                            }
                            .map {
                                FluxCoverageInterval(
                                    it.start,
                                    minOf(
                                        it.endExclusive,
                                        stageSize
                                    )
                                )
                            }

                    if (!FluxCoverage.isComplete(
                            stageSize, unionCoverage
                        )
                    ) {

                        journal(
                            "COVERAGE_INCOMPLETE",
                            "total=$stageSize " +
                                "covered=" +
                                FluxCoverage.coveredBytes(
                                    unionCoverage
                                )
                        )

                        error(
                            "Incomplete transfer coverage"
                        )
                    }
                }

                val integrity = if (directMode) {

                    // Direct destination holds the bytes:
                    // verify in place, no second copy.
                    val destinationInput =
                        contentResolver.openInputStream(
                            pending
                                ?: error("Missing destination")
                        ) ?: error("Cannot read destination")

                    destinationInput.use { input ->

                        FluxGuard.verify(
                            input,
                            actualName,
                            FluxGuard
                                .publicationExpectedSize(
                                    stageSize,
                                    result.bytes
                                ),
                            expectedHash,
                            null
                        ) {
                            task.isCancelled()
                        }
                    }

                } else {

                    java.io.FileInputStream(
                        stageFile
                    ).use { stagedInput ->

                        FluxGuard.verify(
                            stagedInput,
                            actualName,
                            FluxGuard
                                .publicationExpectedSize(
                                    stageSize,
                                    result.bytes
                                ),
                            expectedHash,
                            publicationOutput
                                ?: error(
                                    "Cannot open publication stream"
                                )
                        ) {
                            task.isCancelled()
                        }
                    }
                }

                if (!directMode) {

                    publicationOutput!!.flush()

                    publicationOutput.channel.force(false)

                    publicationOutput.close()

                    output = null
                }

                val stored = contentResolver
                    .openFileDescriptor(uri, "r")
                    ?.use { it.statSize }
                    ?: error("Cannot verify publication")

                if (stored != result.bytes) {
                    error("Published storage size mismatch")
                }

                val verificationTime =
                    SystemClock.elapsedRealtime() -
                    verificationStart

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                task.beginPublish()

                val publish = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }

                val published = try {
                    contentResolver.update(uri, publish, null, null) == 1
                } catch (_: IllegalStateException) {
                    false
                }

                if (!published) {
                    val dot = actualName.lastIndexOf('.')
                    val base = if (dot > 0) actualName.substring(0, dot) else actualName
                    val ext = if (dot > 0) actualName.substring(dot) else ""
                    val fallbackName = FluxSafeName.sanitize(
                        "${base.take(80)}_${System.currentTimeMillis() % 1000000}$ext"
                    )
                    val retryPublish = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fallbackName)
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    if (contentResolver.update(uri, retryPublish, null, null) != 1) {
                        error("Cannot publish file")
                    }
                    actualName = fallbackName
                }

                pending = null

                preserveStage = false

                completedSuccessfully = true

                // Phase 9/history (owner round 6): record
                // the publication NOW, on the transfer
                // thread — if this Activity is already
                // destroyed (recents-clear mid-download),
                // the Done entry still persists for the
                // next relaunch instead of vanishing.
                try {

                    FluxDownloadHistoryStore.append(
                        sessionDir(),
                        FluxHistoryEntry(
                            url = url.toString(),
                            displayName = actualName,
                            bytes = result.bytes,
                            sha256 = integrity.sha256,
                            completedAtMillis =
                                System.currentTimeMillis()
                        )
                    )

                } catch (_: Exception) {
                }

                task.finish()

                val elapsed =
                    (SystemClock.elapsedRealtime() - started)
                        .coerceAtLeast(1L)

                // Round 11: session-scoped completion speed.
                // result.bytes includes bytes resumed from
                // an earlier session; charging them to this
                // session's elapsed inflated the average
                // (and poisoned the learning record).
                val sessionBytes =
                    FluxSessionSpeed.sessionBytes(
                        result.bytes, sessionStartBytes
                    )

                val finalSpeed = FluxSessionSpeed.average(
                    result.bytes, sessionStartBytes, elapsed
                )

                // F1.2 (P09 SS04): credit the dominant productive
                // worker count by attributed byte share, never the
                // requested/target/peak count. No majority holder
                // means attribution is invalid (learning skips).
                val recordedWorkers =
                    result.dominantWorkers.coerceIn(1, 16)

                // F1.3: key learning on the negotiated protocol,
                // not the selected client. Unknown actuals are
                // unattributable (the rules reject the observation).
                val negotiatedTransport =
                    FluxProtocolAttribution.learningTransport(
                        result.negotiatedProtocol
                    )

                val attributionValid =
                    negotiatedTransport >= 1 &&
                    result.dominantShare >= 0.50

                runCatching {

                    learning.record(
                        url.host,
                        networkType,
                        if (negotiatedTransport >= 1) {
                            negotiatedTransport
                        } else {
                            transportMode
                        },
                        recordedWorkers,
                        sessionBytes,
                        finalSpeed,
                        task.retries.get(),
                        elapsed,
                        attributionValid
                    )
                }

                val duration = String.format(
                    Locale.US,
                    "%.2f",
                    elapsed / 1000.0
                )

                runOnUiThread {

                    handler.removeCallbacks(monitor)

                    bar.isIndeterminate = false
                    bar.progress = 1000

                    verifying = false

                    status.text = if (expectedHash.isNotEmpty()) {
                        "Completed • SHA-256 matched"
                    } else {
                        "Completed • Size checked"
                    }

                    refreshHistoryUi()

                    lastHash = integrity.sha256

                    hashDisplay.text =
                        "SHA-256:\n" + integrity.sha256

                    copyHash.isEnabled = true

                    val transferElapsed =
                        (transferFinished - started)
                            .coerceAtLeast(1L)

                    val transferSpeed =
                        FluxSessionSpeed.average(
                            result.bytes,
                            sessionStartBytes,
                            transferElapsed
                        )

                    val hashStatus =
                        if (expectedHash.isNotEmpty()) {
                            "Matched expected checksum"
                        } else {
                            "Calculated; no reference supplied"
                        }

                    diagnostics.append(
                        "\nStored bytes: ${integrity.bytes}" +
                        "\nSignature: ${integrity.signature}" +
                        "\nSHA-256: $hashStatus" +
                        "\nVerification: ${verificationTime} ms" +
                        "\nBefore verification: " +
                        rate(transferSpeed) +
                        "\nSession average: " +
                        rate(finalSpeed) +
                        "\nPeak worker target: ${result.workers}" +
                        "\nRetries: ${task.retries.get()}" +
                        "\nLive tail splits: ${task.tailSplits.get()}" +
                        "\nLearned start: $learned" +
                        "\nGeneration: ${task.controller.generation}" +
                        "\nStaging transfer: " +
                        (transferFinished - stageStart) +
                        " ms" +
                        "\nPublication copy + SHA-256: " +
                        verificationTime + " ms" +
                        "\nTotal duration: $duration s" +
                        "\n" + networkStats.report() +
                        "\nSelected transport: $selectedProtocol" +
                        "\nNetwork category: $networkType" +
                        "\nDecision: ${decision.reason}" +
                        "\nConfidence: ${decision.confidence}%" +
                        "\nRecorded worker mode: $recordedWorkers" +
                        "\nNegotiated protocol: ${result.negotiatedProtocol.ifBlank { "unknown" }}" +
                        startupTrace(result) +
                        "\nFinal target: ${task.finalTarget}" +
                        "\nScaling rollbacks: ${task.rollbacks}" +
                        "\nFinal chunk bytes: ${task.finalChunk}" +
                        "\n" +
                        task.metrics.report(result.bytes)
                    )

                    speed.text =
                        rate(finalSpeed) + " average"

                    details.text =
                        "Downloads/Flux/" + actualName

                    average.text =
                        "Total: " +
                        mb(result.bytes.toDouble()) +
                        " | " + duration + "s"

                    peak.text = if (peakSpeed > 0) {
                        "Peak: " + rate(peakSpeed)
                    } else {
                        "Peak: insufficient samples"
                    }

                    workers.text =
                        "Peak target: ${result.workers} | Retries: ${task.retries.get()}"

                    engineMode.text =
                        "Engine: ${result.mode}"
                }

            } catch (e: Exception) {

                if (
                    !task.isCancelled() &&
                    (
                        e is java.net.SocketTimeoutException ||
                        e is java.net.SocketException ||
                        e is java.io.EOFException
                    )
                ) {

                    runCatching {

                        // F1.3: failures attribute to the actually
                        // negotiated protocol when known; without a
                        // response there is nothing honest to key on.
                        val failureTransport =
                            FluxProtocolAttribution.learningTransport(
                                task.negotiatedProtocol
                            )

                        if (failureTransport >= 1) {

                            learning.failure(
                                url.host,
                                networkType,
                                failureTransport,
                                learned
                            )
                        }
                    }
                }

                val cleanupFailed = runCatching {
                    discardPending()
                }.isFailure

                val message = when {

                    task.isCancelled() -> "Cancelled"

                    e is IllegalStateException ->
                        e.message ?: "Download failed"

                    e is IOException ->
                        e.message ?: "Network or storage error"

                    else -> e.javaClass.simpleName
                }

                runOnUiThread {

                    handler.removeCallbacks(monitor)

                    verifying = false

                    status.text = message

                    hashDisplay.text =
                        "SHA-256: Not confirmed"

                    diagnostics.append(
                        "\nFailure: " +
                        e.javaClass.simpleName +
                        "\nReason: " + message +
                        "\nReceived bytes: " +
                        task.downloaded.get() +
                        "\nExpected bytes: " +
                        task.total +
                        "\nRetries: " +
                        task.retries.get() +
                        "\nMode: " +
                        task.mode +
                        "\nSelected: $selectedProtocol" +
                        "\nNetwork: $networkType" +
                        "\nStalls: ${task.metrics.stalls.get()}" +
                        "\nWatchdog cancellations: " +
                        task.metrics.rescued.get() +
                        "\nRange requests: " +
                        task.metrics.rangeRequests.get() +
                        (if (preserveStage) {
                            "\nStage preserved: " +
                            (stage?.name ?: "unknown") +
                            "\n"
                        } else {
                            ""
                        }) +
                        "\n" + networkStats.report()
                    )

                    bar.isIndeterminate = false
                    bar.progress = 0

                    speed.text = "0.00 MB/s"

                    details.text = if (cleanupFailed) {
                        "Download failed; check unfinished storage"
                    } else {
                        "Download not completed"
                    }

                    average.text = "Average: --"
                    peak.text = "Peak: --"
                    workers.text = "Active workers: 0"
                    engineMode.text = "Engine: Stopped"
                }

            } finally {

                transferEnded.set(true)

                runCatching {
                    stageRandom?.close()
                }

                // F4.11 round 3: discard stage+session ONLY
                // on success, explicit user cancel, or
                // mismatch restart. Lifecycle teardown and
                // network failures preserve both so the next
                // launch can offer resume — clearing from
                // recents must never erase the transfer.
                val discardStage = !preserveStage && (
                    completedSuccessfully ||
                        userRequestedDiscard ||
                        pendingRestartUrl != null
                    )

                if (discardStage) {

                    journal(
                        "SESSION_DISCARD",
                        "reason=" + when {
                            completedSuccessfully ->
                                "success"
                            userRequestedDiscard ->
                                "user_cancel"
                            pendingRestartUrl != null ->
                                "mismatch_restart"
                            else -> "discard"
                        }
                    )

                    runCatching {
                        stage?.delete()
                    }

                    // Round 12 step 2: a discarded direct
                    // transfer must not leave its pending
                    // item behind. On success the item was
                    // published (pending == null) and is
                    // never deleted here.
                    if (directMode &&
                        !completedSuccessfully
                    ) {

                        directUri?.let { stuck ->

                            runCatching {

                                contentResolver.delete(
                                    stuck, null, null
                                )
                            }
                        }
                    }

                    runCatching {
                        FluxTransferSessionStore.clear(
                            sessionDir()
                        )
                    }

                } else {

                    journal(
                        "SESSION_PRESERVE",
                        "completed=$completedSuccessfully " +
                        "cancelled=${task.isCancelled()}"
                    )
                }

                runOnUiThread {

                    handler.removeCallbacks(monitor)

                    FluxTaskRegistry.controller.finish(task)

                    engine = null

                    start.isEnabled = true
                    paste.isEnabled = true
                    selector.isEnabled = true
                    transport.isEnabled = true
                    clearLearning.isEnabled = true
                    input.isEnabled = true

                    expectedHashInput.isEnabled = true

                    verifying = false
                    cancel.isEnabled = false
                    pauseResume.isEnabled = false

                    // Phase 9: the active row is gone;
                    // waiting rows remain visible.
                    activeQueueName = ""
                    refreshQueueUi()

                    // Phase 9 drain (design decision 1):
                    // completion or explicit cancel frees
                    // the slot for the next FIFO item.
                    // Failures deliberately do NOT drain —
                    // the preserved session blocks the
                    // queue until resumed/discarded, and
                    // the waiting items stay listed.
                    if (pendingRestartUrl == null &&
                        (completedSuccessfully ||
                            userRequestedDiscard)
                    ) {

                        drainQueue()

                    } else if (queueItems.isNotEmpty()) {

                        status.text = status.text.toString() +
                            " — " + queueItems.size +
                            " queued waiting"
                    }
                }
            }

            // F4.11: resume identity drift — stage and
            // session were cleaned up above; relaunch a
            // fresh download of the same URL.
            if (pendingRestartUrl != null) {

                val url = pendingRestartUrl

                runOnUiThread {

                    status.text =
                        "File changed on server — restarting"

                    download(url)
                }
            }

        }.start()
    }

    override fun onDestroy() {

        FluxQueueDrainBus.unregister(drainBusToken)
        drainBusToken = null

        handler.removeCallbacks(monitor)

        // F4.11 round 3 (owner device report): swiping the
        // app from recents arrives here with
        // isFinishing == true, and the previous behaviour
        // cancelled the transfer — its cleanup then deleted
        // the stage file AND the durable session, so the
        // relaunch found no trace. Ownership lives in the
        // process-scoped controller + foreground service:
        // lifecycle teardown must NEVER cancel. Users
        // cancel explicitly via the Cancel button; process
        // death leaves the durable session for resume.
        super.onDestroy()
    }
}
