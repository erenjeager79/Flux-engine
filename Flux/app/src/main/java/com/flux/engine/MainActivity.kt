package com.flux.engine

import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.webkit.URLUtil
import android.widget.*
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
        .build()

    private val h1Client by lazy {

        client.newBuilder()
            .protocols(
                listOf(okhttp3.Protocol.HTTP_1_1)
            )
            .connectionPool(
                okhttp3.ConnectionPool(
                    16,
                    5,
                    TimeUnit.MINUTES
                )
            )
            .build()
    }

    private val partials by lazy {
        FluxPartialStore(
            java.io.File(noBackupFilesDir, "transfer-stage")
        )
    }

    // Set only when the user chooses to delete partial data.
    @Volatile
    private var discardRequested = false

    private lateinit var clearPartials: Button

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

    private var started = 0L
    private var previousTime = 0L
    private var previousBytes = 0L
    private var peakSpeed = 0.0
    private var sampleGeneration = 0

    private val modes = intArrayOf(
        0, 1, 2, 4, 8, 16
    )

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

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
            "Stop Download",
            "#713344"
        )

        cancel.isEnabled = false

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

        clearLearning = button(
            "Reset intelligent profiles",
            "#24395B"
        )

        clearPartials = button(
            "Delete unfinished downloads",
            "#24395B"
        )

        clearPartials.setOnClickListener {
            confirmDeletePartials()
        }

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

                val link = clip.getItemAt(0)
                    .coerceToText(this)
                    .toString()
                    .trim()

                input.setText(link)

                download(link)
            }
        }

        start.setOnClickListener {

            download(
                input.text.toString().trim()
            )
        }

        cancel.setOnClickListener {
            confirmStop()
        }

        // Data without a journal can never be resumed.
        partials.cleanOrphans()

        partials.entries().firstOrNull()?.let { saved ->

            input.setText(saved.url)

            status.text = "Unfinished download found"

            details.text =
                mb(saved.snapshot.completed.toDouble()) +
                " of " + mb(saved.snapshot.size.toDouble()) +
                " saved. Tap Start Download to continue."
        }

        refreshPartials()
    }

    private fun refreshPartials() {

        clearPartials.isEnabled =
            engine == null && partials.entries().isNotEmpty()
    }

    private fun confirmDeletePartials() {

        if (engine != null) return

        val saved = partials.entries()

        if (saved.isEmpty()) return

        val bytes = saved.sumOf { it.snapshot.completed }

        android.app.AlertDialog.Builder(this)
            .setTitle("Delete unfinished downloads?")
            .setMessage(
                "${saved.size} unfinished, " +
                mb(bytes.toDouble()) +
                " downloaded. They will have to start again."
            )
            .setNegativeButton("Keep", null)
            .setPositiveButton("Delete") { _, _ ->

                if (engine == null) {

                    val failed = saved.count {

                        // Another screen may still be stopping it.
                        if (!partials.acquire(it.url)) {
                            true
                        } else try {
                            runCatching {
                                partials.discard(it.url)
                            }.isFailure
                        } finally {
                            partials.release(it.url)
                        }
                    }

                    status.text = if (failed > 0) {
                        "Some unfinished downloads were not deleted"
                    } else {
                        "Unfinished downloads deleted"
                    }

                    details.text = "No active download"

                    refreshPartials()
                }
            }
            .show()
    }

    private fun confirmStop() {

        val current = engine ?: return

        fun stop(discard: Boolean) {

            // The download may have ended while the dialog was open.
            if (engine !== current) return

            // Set first: the transfer thread reads it on exit.
            discardRequested = discard

            current.cancel()

            cancel.isEnabled = false

            status.text = if (current.isCancelled()) {
                if (discard) "Cancelling..." else "Saving progress..."
            } else {
                "Finalizing publication..."
            }
        }

        android.app.AlertDialog.Builder(this)
            .setTitle("Stop download?")
            .setMessage(
                "Keep the downloaded part to continue later, " +
                "if the server supports it."
            )
            .setPositiveButton("Stop and keep") { _, _ ->
                stop(false)
            }
            .setNeutralButton("Stop and delete") { _, _ ->
                stop(true)
            }
            .setNegativeButton("Continue", null)
            .show()
    }

    private val monitor = object : Runnable {

        override fun run() {

            val task = engine ?: return

            if (verifying) return

            val now = SystemClock.elapsedRealtime()

            val done = task.downloaded.get()
            val total = task.total

            val elapsed =
                (now - started).coerceAtLeast(1L)

            // Restored bytes were not downloaded in this session.
            val restored = task.resumedBytes

            if (
                sampleGeneration != task.generation ||
                done < previousBytes ||
                previousBytes < restored
            ) {
                previousBytes = done
                previousTime = now
                peakSpeed = 0.0
                sampleGeneration = task.generation
            }

            val delta =
                (now - previousTime).coerceAtLeast(1L)

            val current =
                (done - previousBytes)
                    .coerceAtLeast(0L) * 1000.0 / delta

            val avg =
                (done - restored).coerceAtLeast(0L) *
                1000.0 / elapsed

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

            handler.postDelayed(this, 500)
        }
    }

    private fun download(link: String) {

        if (engine != null) return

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

        val expectedHash = expectedHashInput
            .text.toString()
            .trim()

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
            selected
        )

        val transportMode = decision.transport

        val learned = decision.workers

        val partialKey = url.toString()

        if (!partials.acquire(partialKey)) {
            status.text =
                "The previous attempt is still stopping. Try again."
            return
        }

        val networkStats = FluxTransportStats()

        val selectedClient = when (transportMode) {
            1 -> h1Client
            else -> client
        }

        val transferClient =
            selectedClient.newBuilder()
                .eventListener(networkStats)
                .build()

        val stageFile = partials.dataFile(partialKey)

        var stageResponse: Response? = null

        var stageSize = -1L

        var stageOutput: java.io.RandomAccessFile? = null

        fun openStage(
            response: Response,
            expected: Long,
            fresh: Boolean
        ): FileChannel {

            stageOutput?.close()

            val file = java.io.RandomAccessFile(stageFile, "rw")

            stageOutput = file

            if (fresh) file.setLength(0L)

            stageResponse = response

            stageSize = expected

            return file.channel
        }

        val task = FluxEngine(
            transferClient,
            learned,
            object : FluxRecovery {

                override fun load(): FluxSnapshot? =
                    partials.load(partialKey)

                override fun reopen(
                    response: Response,
                    size: Long
                ): FileChannel =
                    openStage(response, size, false)

                override fun save(snapshot: FluxSnapshot) =
                    partials.save(partialKey, snapshot)

                override fun clear() =
                    partials.forget(partialKey)
            }
        )

        val selectedProtocol =
            if (transportMode == 1) {
                "HTTP/1.1 multi-socket"
            } else {
                "Negotiated HTTP/2 preferred"
            }

        engine = task

        discardRequested = false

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
        peakSpeed = 0.0
        sampleGeneration = 0

        start.isEnabled = false
        paste.isEnabled = false
        selector.isEnabled = false
        transport.isEnabled = false
        clearLearning.isEnabled = false
        clearPartials.isEnabled = false
        input.isEnabled = false
        cancel.isEnabled = true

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

        Thread {

            var stageStart = 0L

            // True when the stored bytes must not be reused.
            var discardStage = false

            var pending: Uri? = null
            var output: FileOutputStream? = null
            var name = "Flux-download.bin"

            fun discardPending() {

                try {
                    output?.close()
                } finally {

                    output = null

                    pending?.let { uri ->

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

                name = URLUtil.guessFileName(
                    response.request.url.toString(),
                    response.header("Content-Disposition"),
                    mime
                ).replace('/', '_')
                 .replace('\\', '_')
                 .replace(Regex("[\\p{Cntrl}]"), "_")
                 .trim('.', ' ')
                 .take(100)
                 .ifBlank { "Flux-download.bin" }

                val values = ContentValues().apply {

                    put(
                        MediaStore.Downloads.DISPLAY_NAME,
                        name
                    )

                    put(
                        MediaStore.Downloads.MIME_TYPE,
                        mime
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
                    val uniqueName = "${base.take(80)}_${System.currentTimeMillis() % 1000000}$ext"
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

                val stageDirectory = checkNotNull(
                    stageFile.parentFile
                )

                if (
                    !stageDirectory.exists() &&
                    !stageDirectory.mkdirs()
                ) {
                    error("Cannot create staging directory")
                }

                // Saved bytes already occupy their share of space.
                partials.load(partialKey)?.let { saved ->

                    if (
                        stageDirectory.usableSpace <
                        saved.missing.sumOf { it.length } +
                        saved.size + 16L * 1024 * 1024
                    ) {
                        error(
                            "Insufficient space to continue; progress kept"
                        )
                    }
                }

                val result = task.download(
                    request,
                    selected
                ) { response, expected ->

                    // Truncates first, so replaced data does not
                    // count against the free space.
                    val stageChannel =
                        openStage(response, expected, true)

                    if (expected > 0L) {

                        val available =
                            stageDirectory.usableSpace

                        val reserve =
                            16L * 1024 * 1024

                        if (
                            available > 0L &&
                            expected >
                            (available - reserve) / 2L
                        ) {
                            error(
                                "Insufficient staging and publication space"
                            )
                        }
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
                                "Downloading to private stage"

                            diagnostics.text =
                                "Host: $host" +
                                "\nProtocol: $protocol" +
                                "\nExpected bytes: $expected" +
                                "\nLearned start: $learned workers" +
                                "\nGeneration: ${task.controller.generation}"
                        }
                    }

                    stageChannel
                }

                stageOutput?.close()
                stageOutput = null

                val transferFinished =
                    SystemClock.elapsedRealtime()

                if (stageFile.length() != result.bytes) {
                    error("Staging size mismatch")
                }

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val metadata = stageResponse
                    ?: error("Missing response metadata")

                openDestination(metadata, stageSize)

                val publicationOutput = output
                    ?: error("Cannot open publication stream")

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

                val integrity =
                    java.io.FileInputStream(
                        stageFile
                    ).use { stagedInput ->

                        FluxGuard.verify(
                            stagedInput,
                            actualName,
                            result.bytes,
                            expectedHash,
                            publicationOutput
                        ) {
                            task.isCancelled()
                        }
                    }

                publicationOutput.flush()

                publicationOutput.channel.force(false)

                publicationOutput.close()

                output = null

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
                    val fallbackName = "${base.take(80)}_${System.currentTimeMillis() % 1000000}$ext"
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

                discardStage = true

                task.finish()

                val elapsed =
                    (SystemClock.elapsedRealtime() - started)
                        .coerceAtLeast(1L)

                // Speeds describe this session only.
                val sessionBytes =
                    result.bytes - task.resumedBytes

                val finalSpeed =
                    sessionBytes * 1000.0 / elapsed

                // Auto starts next time from the worker count that
                // it finished with, not the one it started with.
                val recordedWorkers =
                    if (result.workers == 1) {
                        1
                    } else if (selected == 0) {
                        task.finalTarget.coerceIn(2, 8)
                    } else {
                        result.workers
                    }

                // A resumed or interrupted run does not measure
                // how well a worker count performs.
                if (task.resumedBytes == 0L && !task.interrupted) {

                    runCatching {

                        learning.record(
                            url.host,
                            networkType,
                            transportMode,
                            recordedWorkers,
                            result.bytes,
                            finalSpeed,
                            task.retries.get()
                        )
                    }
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

                    lastHash = integrity.sha256

                    hashDisplay.text =
                        "SHA-256:\n" + integrity.sha256

                    copyHash.isEnabled = true

                    val transferElapsed =
                        (transferFinished - started)
                            .coerceAtLeast(1L)

                    val transferSpeed =
                        sessionBytes * 1000.0 / transferElapsed

                    val hashStatus =
                        if (expectedHash.isNotEmpty()) {
                            "Matched expected checksum"
                        } else {
                            "Calculated; no reference supplied"
                        }

                    diagnostics.append(
                        "\nStored bytes: ${integrity.bytes}" +
                        "\nResumed bytes: ${task.resumedBytes}" +
                        "\nSignature: ${integrity.signature}" +
                        "\nSHA-256: $hashStatus" +
                        "\nVerification: ${verificationTime} ms" +
                        "\nBefore verification: " +
                        rate(transferSpeed) +
                        "\nEnd-to-end: " +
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
                        "\nFinal target: ${task.finalTarget}" +
                        "\nScaling rollbacks: ${task.rollbacks}" +
                        "\nFinal chunk bytes: ${task.finalChunk}" +
                        "\n" +
                        task.metrics.report(
                            sessionBytes,
                            transferFinished - stageStart
                        )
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
                    e is FluxRejectedException ||
                    (task.isCancelled() && discardRequested)
                ) {
                    discardStage = true
                }

                if (
                    !task.isCancelled() &&
                    !task.interrupted &&
                    (
                        e is java.net.SocketTimeoutException ||
                        e is java.net.SocketException ||
                        e is java.io.EOFException
                    )
                ) {

                    runCatching {

                        learning.failure(
                            url.host,
                            networkType,
                            transportMode,
                            learned
                        )
                    }
                }

                val cleanupFailed = runCatching {
                    discardPending()
                }.isFailure

                val kept = if (discardStage) {
                    null
                } else {
                    partials.load(partialKey)
                }

                val message = when {

                    task.isCancelled() && kept != null ->
                        "Stopped; progress saved"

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
                        "\n" + networkStats.report()
                    )

                    bar.isIndeterminate = false
                    bar.progress = 0

                    speed.text = "0.00 MB/s"

                    details.text = if (cleanupFailed) {
                        "Download failed; check unfinished storage"
                    } else if (kept?.missing?.isEmpty() == true) {
                        "Fully downloaded but not saved to " +
                        "Downloads. Tap Start Download to retry."
                    } else if (kept != null) {
                        mb(kept.completed.toDouble()) +
                        " of " + mb(kept.size.toDouble()) +
                        " saved. Tap Start Download to continue."
                    } else {
                        "Download not completed"
                    }

                    average.text = "Average: --"
                    peak.text = "Peak: --"
                    workers.text = "Active workers: 0"
                    engineMode.text = "Engine: Stopped"
                }

            } finally {

                runCatching {
                    stageOutput?.close()
                }

                // Keep the data only while a journal describes it.
                runCatching {

                    if (
                        discardStage ||
                        partials.load(partialKey) == null
                    ) {
                        partials.discard(partialKey)
                    }
                }

                partials.release(partialKey)

                runOnUiThread {

                    handler.removeCallbacks(monitor)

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

                    refreshPartials()
                }
            }

        }.start()
    }

    override fun onDestroy() {

        handler.removeCallbacks(monitor)

        engine?.cancel()

        super.onDestroy()
    }
}
