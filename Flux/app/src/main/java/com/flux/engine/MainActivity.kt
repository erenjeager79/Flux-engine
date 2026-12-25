package com.flux.engine

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.*
import java.util.Locale

class MainActivity : Activity(), FluxTransferRunner.Screen {

    // Owns the download. This screen only shows and controls it.
    private val runner by lazy { FluxTransferRunner.get(this) }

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
    private lateinit var selector: Spinner

    private lateinit var status: TextView
    private lateinit var speed: TextView
    private lateinit var details: TextView
    private lateinit var average: TextView
    private lateinit var changeWorkers: Button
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

    /** An unfinished download offered on the Resume button. */
    private class Offer(
        val url: String,
        // Null for a file of the older app, which starts again.
        val entry: FluxPartialStore.Entry?
    )

    private var pendingResume: Offer? = null

    private lateinit var unfinishedContainer: LinearLayout

    // Owner round 7: while alive, this instance accepts
    // queue-drain requests from the Compose downloads
    // activity (FluxQueueDrainBus). Token-checked unregister.
    private var drainBusToken: FluxQueueDrainBus.Token? = null

    private fun sessionDir(): java.io.File = runner.records

    // Read back from Diagnostics after a problem.
    private fun journal(event: String, detail: String = "") =
        runner.journal(event, detail)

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

            runner.activeOrder?.let { add(it.url) }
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

    /**
     * Offers the newest unfinished download on the Resume button.
     * The engine compares it with the server before any saved byte
     * is used.
     */
    private fun offerResumeIfAvailable() {

        refreshUnfinishedUi()

        val entry = runner.unfinished().firstOrNull()

        val old = if (entry == null) {
            FluxTransferSessionStore.load(sessionDir())
        } else {
            null
        }

        pendingResume = when {
            entry != null -> Offer(entry.url, entry)
            old != null -> Offer(old.url, null)
            else -> null
        }

        val offer = pendingResume

        journal(
            "SESSION_LOAD",
            "result=" + when {
                entry != null -> "offer"
                old != null -> "older_app"
                else -> "none"
            }
        )

        if (offer == null) {
            pauseResume.isEnabled = false
            pauseResume.text = "Pause Download"
            return
        }

        status.text = if (entry != null) {

            "Paused download found (${percent(entry)}%) — " +
                "tap Resume Download"

        } else {

            "An older unfinished download was found. Its saved part " +
                "cannot be checked, so Resume Download starts again."
        }

        if (input.text.isEmpty()) input.setText(offer.url)

        pauseResume.isEnabled = true
        pauseResume.text = "Resume Download"
    }

    private fun percent(entry: FluxPartialStore.Entry): Long =
        entry.snapshot.completed * 100L / entry.snapshot.size

    private fun nameOf(entry: FluxPartialStore.Entry): String =
        queueDisplayName(entry.url)

    /** Lists every unfinished download with its possible actions. */
    private fun refreshUnfinishedUi() {

        if (!::unfinishedContainer.isInitialized) return

        unfinishedContainer.removeAllViews()

        val idle = engine == null

        fun row(text: String, vararg actions: Pair<String, () -> Unit>) {

            unfinishedContainer.addView(
                TextView(this).apply {
                    this.text = text
                    textSize = 14f
                    setTextColor(Color.parseColor("#F1F5F9"))
                    setPadding(0, dp(8), 0, dp(4))
                }
            )

            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            for ((label, action) in actions) {

                buttons.addView(
                    Button(this).apply {
                        this.text = label
                        textSize = 13f
                        isAllCaps = false
                        isEnabled = idle
                        setTextColor(Color.WHITE)
                        setBackgroundColor(
                            Color.parseColor(
                                if (label == "Delete") {
                                    "#713344"
                                } else {
                                    "#24395B"
                                }
                            )
                        )
                        setOnClickListener { action() }
                    },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                        marginEnd = dp(6)
                    }
                )
            }

            unfinishedContainer.addView(buttons)
        }

        val entries = runner.unfinished()

        for (entry in entries) {

            row(
                "${nameOf(entry)} — " +
                    FluxTransferRunner.size(entry.snapshot.completed) +
                    " of " +
                    FluxTransferRunner.size(entry.snapshot.size),
                "Continue" to { begin(runner.orderFor(entry)) },
                "New link" to { askForNewLink(entry) },
                "Delete" to { confirmDelete(entry) }
            )
        }

        val old = runner.oldSession()

        if (old != null) {

            row(
                "${queueDisplayName(old.url)} — unfinished file from " +
                    "an older version. It cannot be continued safely.",
                "Download again" to { download(old.url) },
                "Delete" to { confirmDeleteOld() }
            )
        }

        if (entries.isEmpty() && old == null) {

            unfinishedContainer.addView(
                TextView(this).apply {
                    text = "Nothing unfinished"
                    textSize = 14f
                    setTextColor(Color.parseColor("#97A5BC"))
                    setPadding(0, dp(6), 0, dp(6))
                }
            )
        }
    }

    /** For links that expired before the file was complete. */
    private fun askForNewLink(entry: FluxPartialStore.Entry) {

        val field = EditText(this).apply {
            hint = "New HTTPS link for the same file"
            setSingleLine(true)
        }

        AlertDialog.Builder(this)
            .setTitle("Continue with a new link")
            .setMessage(
                "Flux compares the size, the version and parts of the " +
                    "file before it continues ${nameOf(entry)}. " +
                    "If they do not match, the progress is kept."
            )
            .setView(field)
            .setPositiveButton("Continue") { _, _ ->

                begin(
                    runner.orderFor(entry).copy(
                        link = field.text.toString().trim(),
                        relinked = true
                    )
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(entry: FluxPartialStore.Entry) {

        AlertDialog.Builder(this)
            .setTitle("Delete unfinished download?")
            .setMessage(
                FluxTransferRunner.size(entry.snapshot.completed) +
                    " of ${nameOf(entry)} will be deleted and must be " +
                    "downloaded again."
            )
            .setPositiveButton("Delete") { _, _ ->

                if (engine == null) {

                    val deleted = runner.delete(entry.url)

                    offerResumeIfAvailable()

                    status.text = if (deleted) {
                        "Unfinished download deleted"
                    } else {
                        "Could not delete it. Try again."
                    }
                }
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    private fun confirmDeleteOld() {

        AlertDialog.Builder(this)
            .setTitle("Delete older unfinished file?")
            .setMessage("Only the unfinished file is deleted.")
            .setPositiveButton("Delete") { _, _ ->
                if (engine == null) {
                    runner.deleteOldSession()
                    offerResumeIfAvailable()
                    status.text = "Unfinished file deleted"
                }
            }
            .setNegativeButton("Keep", null)
            .show()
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

        if (engine != null) {

            val name = activeQueueName.ifBlank {
                runner.displayName ?: "Active download"
            }

            val label = TextView(this).apply {

                text = "Downloading: $name"
                textSize = 14f
                setTextColor(Color.parseColor("#42D6A4"))
                setPadding(0, dp(6), 0, dp(6))
            }

            activeQueueLabel = label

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

                        runner.stop(discard = true)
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

        // A refused start must not lose the item.
        if (!download(next.url, next.expectedHash)) {

            queueItems.add(0, next)
            persistQueue()
            refreshQueueUi()
        }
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

        journal(
            "RELAUNCH",
            "mode=reattach paused=${task.isPaused()} " +
                "downloaded=${task.downloaded.get()}"
        )

        show(task)

        val url = runner.activeOrder?.url
            ?: FluxTransferSessionStore.load(sessionDir())?.url

        if (url != null) {

            if (input.text.isEmpty()) input.setText(url)

            activeQueueName =
                runner.displayName ?: queueDisplayName(url)
        }

        refreshQueueUi()
        refreshUnfinishedUi()
    }

    /** Binds the controls to a download that is running. */
    private fun show(task: FluxEngine) {

        engine = task

        // The average describes the whole download, also if this
        // screen was closed for a while.
        val now = SystemClock.elapsedRealtime()

        started = runner.startedAt ?: now
        previousTime = now
        previousBytes = task.downloaded.get()
        restoredSeen = task.resumedBytes
        sessionStartBytes = restoredSeen
        changeWorkers.isEnabled = true
        peakSpeed = 0.0
        sampleGeneration = task.generation

        controls(false)

        // Paste stays enabled: it adds to the queue.
        cancel.isEnabled = true
        pauseResume.isEnabled = true
        pauseResume.text = if (task.isPaused()) {
            "Resume Download"
        } else {
            "Pause Download"
        }

        status.text = if (task.isPaused()) "Paused" else runner.status

        bar.isIndeterminate = task.total < 0L

        handler.removeCallbacks(monitor)
        handler.postDelayed(monitor, 500L)
    }

    private fun controls(enabled: Boolean) {
        start.isEnabled = enabled
        selector.isEnabled = enabled
        transport.isEnabled = enabled
        clearLearning.isEnabled = enabled
        input.isEnabled = enabled
        expectedHashInput.isEnabled = enabled
    }

    private companion object {
        const val CHANGE_WORKERS = "Change connections"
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
    private var restoredSeen = 0L

    private val modes = intArrayOf(
        0, 1, 2, 4, 8, 16
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * [text], then the signal in colour, and [below] in its own line.
     * The colours help the eye and promise no speed.
     */
    private fun withSignal(
        text: String,
        link: FluxLink,
        below: String?
    ): CharSequence = android.text.SpannableStringBuilder().apply {

        // The place of a file can have a second line of its own.
        val first = text.substringBefore('\n')

        append(first)

        val strength = link.strength()

        if (strength.isNotEmpty()) {

            append("  •  ")

            val from = length

            // A line may end before the signal, but not inside of it.
            append(strength.replace(' ', '\u00A0'))

            val dbm = link.signal?.dbm ?: link.wifi ?: 0

            setSpan(
                android.text.style.ForegroundColorSpan(
                    Color.parseColor(
                        when {
                            dbm >= -90 -> "#4ADE80"
                            dbm >= -105 -> "#FACC15"
                            else -> "#F87171"
                        }
                    )
                ),
                from,
                length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        append(text.substring(first.length))

        if (!below.isNullOrEmpty()) append("\n").append(below)
    }

    private fun mb(value: Double): String =
        String.format(
            Locale.US,
            "%.2f MB",
            value / 1000000.0
        )

    private fun rate(value: Double): String =
        mb(value) + "/s"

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
            "STABILITY CORE  •  V" + packageManager
                .getPackageInfo(packageName, 0).versionName,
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

        val compareSwitch = CheckBox(this).apply {
            text = "Speed test in large downloads " +
                "(compares 8 and 16 connections, about 4 minutes)"
            setTextColor(Color.parseColor("#F1F5F9"))
            isEnabled = false
        }

        root.addView(compareSwitch, -1, -2)

        val mobileSwitch = CheckBox(this).apply {
            text = "Use mobile data together with Wi-Fi " +
                "(faster on slow Wi-Fi, but uses your data plan)"
            setTextColor(Color.parseColor("#F1F5F9"))
            isEnabled = false
        }

        root.addView(mobileSwitch, -1, -2)

        // The saved choice is shown first, and only then can it change.
        runner.whenSettingsAreKnown {

            compareSwitch.isChecked = runner.compareWorkers

            compareSwitch.setOnCheckedChangeListener { _, on ->
                runner.changeSettings(compareWorkers = on)
            }

            compareSwitch.isEnabled = true

            mobileSwitch.isChecked = runner.mobileDataToo

            mobileSwitch.setOnCheckedChangeListener { _, on ->
                runner.changeSettings(mobileDataToo = on)
            }

            mobileSwitch.isEnabled = true
        }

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

        changeWorkers = button(
            CHANGE_WORKERS,
            "#24395B"
        )
        changeWorkers.isEnabled = false
        changeWorkers.setOnClickListener { askForWorkers() }

        engineMode = label(
            "Engine: Idle",
            15f,
            "#4388FF"
        )

        cancel = button(
            "Stop Download",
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
            "Unfinished",
            17f,
            "#F1F5F9"
        )

        unfinishedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(unfinishedContainer)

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

        fun copySpeedLog(everything: Boolean) {

            val log = runner.speedLog(everything)

            if (log != null) {

                val clipboard = getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as ClipboardManager

                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "Flux speed log",
                        log
                    )
                )

                diagnostics.text = log
            }

            Toast.makeText(
                this,
                if (log != null && everything) {
                    "All speed logs copied"
                } else if (log != null) {
                    "New speed logs copied. Hold the button for all."
                } else {
                    "No speed log yet. Start a download first."
                },
                Toast.LENGTH_SHORT
            ).show()
        }

        button(
            "Copy speed log",
            "#24395B"
        ).apply {

            setOnClickListener { copySpeedLog(false) }

            setOnLongClickListener {
                copySpeedLog(true)
                true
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

            runner.learning.clear()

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

            val offer = pendingResume

            if (engine == null && offer != null) {

                if (offer.entry != null) {
                    begin(runner.orderFor(offer.entry))
                } else {
                    download(offer.url)
                }

                return@setOnClickListener
            }

            val current = engine ?: return@setOnClickListener

            if (current.isPaused()) {

                runner.resume()

                pauseResume.text = "Pause Download"
                status.text = "Resuming..."

            } else {

                // The engine saves progress once writing has stopped.
                runner.pause()

                pauseResume.text = "Resume Download"
                status.text = "Paused"
            }
        }

        cancel.setOnClickListener { confirmStop() }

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

        runner.screen = this

        // Reads storage, so not on the main thread.
        Thread { runner.maintain() }.start()

        // Owner round 7: accept queue-drain requests from
        // the Compose downloads activity while alive.
        drainBusToken = FluxQueueDrainBus.register {
            drainQueue()
        }

        // F4.11 round 3 relaunch logic: if the process
        // survived (e.g. recents-clear kept it cached), a
        // transfer may still be running under the
        // controller — reattach this UI to it. Only when
        // no transfer is live do we offer a saved one.
        // A download that was running when the app ended continues.
        runner.continueInterrupted()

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

            if (FluxTaskRegistry.controller.active !== task) {

                // onEnded() follows if this app's runner owned it.
                idle()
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

            // Restored bytes were not downloaded in this session.
            if (task.resumedBytes != restoredSeen) {

                restoredSeen = task.resumedBytes
                sessionStartBytes = restoredSeen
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
                "Average while downloading: " +
                    rate(runner.averageWhileDownloading() ?: avg)
            peak.text =
                "Peak: " + rate(peakSpeed)

            workers.text =
                "Active workers: " +
                task.activeWorkers.get() +
                " / " + task.workerLimit +
                " | Retries: " + task.retries.get()

            changeWorkers.text = "$CHANGE_WORKERS (now: " +
                (if (task.choice == 0) "Auto" else "${task.choice}") +
                ")"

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
            status.text = when {
                task.isPaused() -> "Paused"
                task.isHeld() -> "Waiting for network"
                else -> runner.status
            }

            pauseResume.text = if (task.isPaused()) {
                "Resume Download"
            } else {
                "Pause Download"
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

                details.text = withSignal(
                    mb(done.toDouble()) +
                        " / " +
                        mb(total.toDouble()) +
                        " | " +
                        (ratio * 100).toInt() +
                        "% | " + eta,
                    runner.link,
                    runner.secondState()
                )

            } else {

                bar.isIndeterminate = true

                details.text = withSignal(
                    mb(done.toDouble()), runner.link, runner.secondState()
                )
            }

            previousBytes = done
            previousTime = now

            handler.postDelayed(this, 500)
        }
    }

    /** Starts [link] with the choices on this screen. */
    private fun download(
        link: String,
        expectedHashOverride: String? = null
    ): Boolean {

        val hash = expectedHashOverride
            ?: expectedHashInput.text.toString().trim()

        return begin(
            FluxOrder(
                url = link,
                // A link that was replaced earlier stays replaced.
                link = runner.unfinished()
                    .firstOrNull { it.url == link }?.link ?: link,
                expectedHash = hash,
                workers = modes[
                    selector.selectedItemPosition.coerceAtLeast(0)
                ],
                transport = transport.selectedItemPosition
                    .coerceAtLeast(0)
            )
        )
    }

    /**
     * A refused start changes nothing, so an offered download is
     * still offered after an invalid link. Returns false then.
     */
    private fun begin(order: FluxOrder): Boolean {

        if (engine != null) return false

        askForNotifications()

        val refusal = runner.start(order)

        if (refusal != null) {
            status.text = refusal
            return false
        }

        // It can only be missing here if it has already ended.
        val task = FluxTaskRegistry.controller.active ?: return true

        pendingResume = null

        lastHash = ""
        copyHash.isEnabled = false
        hashDisplay.text = "SHA-256: Pending"
        diagnostics.text = "Diagnostics: Running"

        show(task)

        activeQueueName =
            runner.displayName ?: queueDisplayName(order.url)

        refreshQueueUi()
        refreshUnfinishedUi()

        speed.text = "0.00 MB/s"
        details.text = "Resolving file..."
        average.text = "Average: --"
        peak.text = "Peak: --"
        workers.text = "Active workers: 0"
        engineMode.text = "Engine: Starting"

        bar.progress = 0
        bar.isIndeterminate = true

        return true
    }

    /** Without it, progress is not shown while the app is closed. */
    private fun askForNotifications() {

        if (Build.VERSION.SDK_INT < 33 || askedForNotifications) return

        askedForNotifications = true

        runCatching {

            val permission =
                android.Manifest.permission.POST_NOTIFICATIONS

            if (
                checkSelfPermission(permission) !=
                PackageManager.PERMISSION_GRANTED
            ) requestPermissions(arrayOf(permission), 1)
        }
    }

    private var askedForNotifications = false

    /** Changes the running download only. */
    private fun askForWorkers() {

        val current = engine ?: return

        val counts = intArrayOf(0, 1, 2, 4, 8, 16, 24, 32)

        AlertDialog.Builder(this)
            .setTitle("Connections for this download")
            .setSingleChoiceItems(
                counts.map {
                    when (it) {
                        0 -> "Auto (recommended)"
                        1 -> "1 connection"
                        else -> "$it connections"
                    }
                }.toTypedArray(),
                counts.indexOf(current.choice)
            ) { dialog, index ->

                dialog.dismiss()

                // It may have ended while the list was open.
                if (engine === current) {

                    val count = counts[index]

                    Toast.makeText(
                        this,
                        when {
                            !runner.chooseWorkers(count) ->
                                "Not possible for this file: it is " +
                                    "small or allows one connection"
                            count == 0 -> "Auto chooses again"
                            else -> "Changing to $count. The server " +
                                "may allow fewer."
                        },
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmStop() {
        val current = engine ?: return

        fun stop(discard: Boolean) {

            // It may have ended while the question was open.
            if (engine !== current) return

            runner.stop(discard)

            // A download that is being published cannot be stopped.
            status.text = when {
                !current.isCancelled() -> "Finishing..."
                discard -> "Deleting..."
                else -> "Saving progress..."
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Stop download?")
            .setMessage(
                "Keep the downloaded part to continue later, " +
                    "if the server supports it."
            )
            .setPositiveButton("Stop and keep") { _, _ -> stop(false) }
            .setNeutralButton("Stop and delete") { _, _ -> stop(true) }
            .setNegativeButton("Continue", null)
            .show()
    }

    private fun idle() {

        handler.removeCallbacks(monitor)

        engine = null

        controls(true)

        cancel.isEnabled = false
        pauseResume.isEnabled = false
        pauseResume.text = "Pause Download"
        changeWorkers.isEnabled = false
        changeWorkers.text = CHANGE_WORKERS

        activeQueueName = ""
        refreshQueueUi()
        refreshHistoryUi()
    }

    override fun onEnded(outcome: FluxTransferRunner.Outcome) {

        idle()

        // Offers this download again if it was not finished.
        offerResumeIfAvailable()

        status.text = outcome.message
        details.text = if (outcome.published) {
            withSignal(
                outcome.details, outcome.signal, outcome.signalRange
            )
        } else {
            outcome.details
        }

        diagnostics.text = outcome.report

        workers.text = "Active workers: 0"

        bar.isIndeterminate = false

        if (outcome.published) {

            // Resolved: an unrelated older file is not in the way.
            bar.progress = 1000

            speed.text = rate(outcome.average) + " average"

            average.text = "Time: " + String.format(
                Locale.US, "%.1f s", outcome.seconds
            )

            engineMode.text = "Engine: Finished"

            lastHash = outcome.sha256
            hashDisplay.text = "SHA-256:\n" + outcome.sha256
            copyHash.isEnabled = true

        } else {

            bar.progress = 0
            speed.text = "0.00 MB/s"
            average.text = "Average: --"
            peak.text = "Peak: --"
            engineMode.text = "Engine: Stopped"
            hashDisplay.text = "SHA-256: Not confirmed"
        }

        if (outcome.drains && queueItems.isNotEmpty()) {

            // The user started this queue after seeing any offer.
            pendingResume = null

            drainQueue()

        } else if (queueItems.isNotEmpty()) {

            status.text = outcome.message +
                " — ${queueItems.size} queued waiting"
        }
    }

    override fun onDestroy() {

        FluxQueueDrainBus.unregister(drainBusToken)
        drainBusToken = null

        handler.removeCallbacks(monitor)

        // The download continues without this screen.
        if (runner.screen === this) runner.screen = null

        super.onDestroy()
    }
}
