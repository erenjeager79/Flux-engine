#!/usr/bin/env bash
set -euo pipefail

echo "Initializing FLUX Engine Android project"

mkdir -p Flux/app/src/main/java/com/flux/engine
mkdir -p Flux/app/src/test/java/com/flux/engine

cd Flux

cat > settings.gradle <<'EOF'
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = 'FluxEngine'
include ':app'
EOF

cat > build.gradle <<'EOF'
plugins {
    id 'com.android.application' version '8.5.2' apply false
    id 'org.jetbrains.kotlin.android' version '1.9.24' apply false
}
EOF

cat > gradle.properties <<'EOF'
android.useAndroidX=true
org.gradle.jvmargs=-Xmx3072m
android.nonTransitiveRClass=true
kotlin.code.style=official
EOF

cat > app/build.gradle <<'EOF'
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
}

android {
    namespace 'com.flux.engine'
    compileSdk 34

    defaultConfig {
        applicationId 'com.flux.engine'
        minSdk 29
        targetSdk 34
        versionCode 1
        versionName '0.1.0'
    }

    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = '17'
    }
}

dependencies {
    implementation 'com.squareup.okhttp3:okhttp:4.12.0'
}
EOF

cat > app/src/main/AndroidManifest.xml <<'EOF'
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-permission android:name="android.permission.INTERNET"/>

    <application
        android:label="FLUX Engine"
        android:allowBackup="false"
        android:usesCleartextTraffic="false"
        android:theme="@android:style/Theme.Material.NoActionBar">

        <activity
            android:name="com.flux.engine.MainActivity"
            android:exported="true">

            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>

        </activity>

    </application>

</manifest>
EOF

test -s settings.gradle
test -s build.gradle
test -s gradle.properties
test -s app/build.gradle
test -s app/src/main/AndroidManifest.xml

echo "Android project initialization successful" 
# ============================================================
# FLUX ENGINE V0.2 - PARALLEL CORE
# ============================================================

echo "Applying FLUX Engine V0.2 upgrade"

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

mkdir -p "$SRC" "$TEST"

sed -i \
    -e "s/applicationId 'com.flux.engine'/applicationId 'com.flux.engine.parallel'/" \
    -e 's/versionCode 1$/versionCode 2/' \
    -e "s/versionName '0.1.0'/versionName '0.2.0'/" \
    app/build.gradle

sed -i \
    's/android:label="FLUX Engine"/android:label="FLUX Parallel"/' \
    app/src/main/AndroidManifest.xml

cat >> app/build.gradle <<'EOF'

dependencies {
    testImplementation 'junit:junit:4.13.2'
    testImplementation 'com.squareup.okhttp3:mockwebserver:4.12.0'
}

tasks.configureEach {
    if (name == 'assembleDebug') {
        dependsOn 'testDebugUnitTest'
    }
}
EOF

cat > "$SRC/FluxEngine.kt" <<'EOF'
package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class Segment(
    val start: Long,
    val endExclusive: Long
) {
    val length: Long
        get() = endExclusive - start
}

object FluxSplitter {

    fun split(
        start: Long,
        endExclusive: Long,
        workers: Int
    ): List<Segment> {

        require(start >= 0)
        require(endExclusive > start)
        require(workers in 1..16)

        val length = endExclusive - start
        val count = minOf(workers.toLong(), length).toInt()

        val base = length / count
        val remainder = length % count

        var cursor = start

        return List(count) { index ->

            val extra = if (index.toLong() < remainder) 1L else 0L
            val next = cursor + base + extra

            Segment(cursor, next).also {
                cursor = next
            }
        }
    }
}

data class FluxResult(
    val bytes: Long,
    val workers: Int,
    val mode: String
)

private class RangeRejected(message: String) :
    IOException(message)

class FluxEngine(
    private val client: OkHttpClient
) {

    companion object {
        private const val BUFFER = 131072
        private const val PROBE = 262144L
        private const val MIN_SEGMENT = 1048576L

        private val RANGE_PATTERN =
            Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        private val STRONG_ETAG =
            Regex("""\x22[\x21\x23-\x7E\x80-\xFF]*\x22""")
    }

    val downloaded = AtomicLong(0)
    val activeWorkers = AtomicInteger(0)

    @Volatile
    var total = -1L
        private set

    @Volatile
    var mode = "Connecting"
        private set

    @Volatile
    var workerLimit = 1
        private set

    @Volatile
    var generation = 0
        private set

    private val cancelled = AtomicBoolean(false)

    private val lock = Any()
    private val calls = mutableSetOf<Call>()

    private var abortGroup = false

    fun isCancelled(): Boolean = cancelled.get()

    fun cancel() {
        cancelled.set(true)

        synchronized(lock) {
            calls.forEach { it.cancel() }
        }
    }

    private fun stopGroup() {
        synchronized(lock) {
            abortGroup = true
            calls.forEach { it.cancel() }
        }
    }

    private fun checkRunning() {
        if (cancelled.get()) {
            throw CancellationException("Cancelled")
        }
    }

    private fun <T> execute(
        request: Request,
        block: (Response) -> T
    ): T {

        checkRunning()

        val call = client.newCall(request)

        synchronized(lock) {
            checkRunning()

            if (abortGroup) {
                throw CancellationException("Worker group stopped")
            }

            calls.add(call)
        }

        activeWorkers.incrementAndGet()

        try {
            return call.execute().use { response ->
                checkRunning()
                block(response)
            }
        } finally {
            activeWorkers.decrementAndGet()

            synchronized(lock) {
                calls.remove(call)
            }
        }
    }

    private fun validateType(response: Response) {

        val mime = response.body
            ?.contentType()
            ?.toString()
            ?.substringBefore(';')
            ?.trim()

        if (
            mime.equals("text/html", true) ||
            mime.equals("application/xhtml+xml", true)
        ) {
            error("Not a direct download link")
        }

        val encoding = response.header("Content-Encoding")

        if (
            encoding != null &&
            !encoding.equals("identity", true)
        ) {
            error("Unexpected content encoding")
        }
    }

    private fun parseRange(
        response: Response
    ): Triple<Long, Long, Long>? {

        val value = response.header("Content-Range")
            ?.trim()
            ?: return null

        val match = RANGE_PATTERN.matchEntire(value)
            ?: return null

        val first = match.groupValues[1].toLongOrNull()
            ?: return null

        val last = match.groupValues[2].toLongOrNull()
            ?: return null

        val size = match.groupValues[3].toLongOrNull()
            ?: return null

        if (first > last || last >= size) return null

        return Triple(first, last, size)
    }

    private fun write(
        channel: FileChannel,
        buffer: ByteArray,
        count: Int,
        offset: Long
    ) {

        val data = ByteBuffer.wrap(buffer, 0, count)

        var position = offset

        while (data.hasRemaining()) {

            checkRunning()

            val written = channel.write(data, position)

            if (written <= 0) {
                throw IOException("Storage write failed")
            }

            position += written
        }
    }

    private fun copy(
        response: Response,
        channel: FileChannel,
        offset: Long,
        expected: Long
    ): Long {

        val body = response.body
            ?: error("Missing response body")

        val declared = body.contentLength()

        if (
            expected >= 0 &&
            declared >= 0 &&
            declared != expected
        ) {
            throw IOException("Incorrect response length")
        }

        val buffer = ByteArray(BUFFER)

        var received = 0L

        body.byteStream().use { source ->

            while (true) {

                checkRunning()

                val count = source.read(buffer)

                if (count == -1) break
                if (count == 0) continue

                if (
                    expected >= 0 &&
                    count.toLong() > expected - received
                ) {
                    throw IOException("Excess segment data")
                }

                write(
                    channel,
                    buffer,
                    count,
                    offset + received
                )

                received += count

                downloaded.addAndGet(count.toLong())
            }
        }

        if (expected >= 0 && received != expected) {
            throw IOException("Incomplete segment")
        }

        checkRunning()

        return received
    }

    private fun singleResponse(
        response: Response,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        if (response.code != 200) {
            error("HTTP ${response.code}")
        }

        validateType(response)

        val length = response.body
            ?.contentLength()
            ?: error("Missing response body")

        total = length
        workerLimit = 1
        mode = reason

        val channel = open(response, length)

        val bytes = copy(response, channel, 0L, length)

        if (channel.size() != bytes) {
            throw IOException("Stored size mismatch")
        }

        channel.force(false)

        checkRunning()

        return FluxResult(bytes, 1, reason)
    }

    private fun single(
        request: Request,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        return execute(request) { response ->
            singleResponse(response, open, reason)
        }
    }

    private fun downloadSegment(
        request: Request,
        segment: Segment,
        expectedSize: Long,
        etag: String,
        channel: FileChannel
    ): Long {

        checkRunning()

        val rangeRequest = request.newBuilder()
            .header(
                "Range",
                "bytes=${segment.start}-${segment.endExclusive - 1}"
            )
            .header("If-Range", etag)
            .build()

        return execute(rangeRequest) { response ->

            if (response.code in listOf(200, 416)) {
                throw RangeRejected("Range no longer supported")
            }

            if (response.code != 206) {
                throw IOException("Worker HTTP ${response.code}")
            }

            validateType(response)

            if (response.request.url != request.url) {
                throw RangeRejected("Worker URL changed")
            }

            val actualTag = response.header("ETag")

            if (actualTag != etag) {
                throw RangeRejected("Resource validation changed")
            }

            val range = parseRange(response)
                ?: throw RangeRejected("Invalid Content-Range")

            if (
                range.first != segment.start ||
                range.second != segment.endExclusive - 1 ||
                range.third != expectedSize
            ) {
                throw RangeRejected("Incorrect byte range")
            }

            copy(
                response,
                channel,
                segment.start,
                segment.length
            )
        }
    }

    private fun parallel(
        request: Request,
        segments: List<Segment>,
        size: Long,
        etag: String,
        channel: FileChannel
    ) {

        val pool = Executors.newFixedThreadPool(
            segments.size
        )

        val completion =
            ExecutorCompletionService<Long>(pool)

        try {

            segments.forEach { segment ->

                completion.submit(Callable<Long> {

                    downloadSegment(
                        request,
                        segment,
                        size,
                        etag,
                        channel
                    )
                })
            }

            var completedBytes = 0L

            repeat(segments.size) {

                checkRunning()

                try {
                    completedBytes += completion.take().get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }

            val expected = segments.sumOf { it.length }

            if (completedBytes != expected) {
                throw IOException("Segment coverage mismatch")
            }

        } finally {

            stopGroup()

            pool.shutdown()

            var interrupted = false

            while (!pool.isTerminated) {
                try {
                    pool.awaitTermination(
                        1,
                        TimeUnit.SECONDS
                    )
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }

            if (interrupted) {
                Thread.currentThread().interrupt()
                throw CancellationException("Interrupted")
            }
        }
    }

    fun download(
        request: Request,
        requestedWorkers: Int,
        open: (Response, Long) -> FileChannel
    ): FluxResult {

        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))

        checkRunning()

        val baseRequest = request.newBuilder()
            .removeHeader("Range")
            .removeHeader("If-Range")
            .header("Accept-Encoding", "identity")
            .build()

        if (requestedWorkers == 1) {
            return single(
                baseRequest,
                open,
                "Single stream"
            )
        }

        mode = "Checking server capabilities"

        val probe = baseRequest.newBuilder()
            .header("Range", "bytes=0-${PROBE - 1}")
            .build()

        var channel: FileChannel? = null

        var resolved = baseRequest
        var validator = ""
        var size = -1L
        var firstLength = 0L
        var workers = 1

        var fallbackReason = "Single stream fallback"

        val immediate = execute<FluxResult?>(probe) { response ->

            if (response.code == 200) {

                return@execute singleResponse(
                    response,
                    open,
                    "Single: range ignored"
                )
            }

            if (response.code in listOf(400, 403, 405, 416, 501)) {
                fallbackReason = "Single: range rejected"
                return@execute null
            }

            if (response.code != 206) {
                error("HTTP ${response.code}")
            }

            validateType(response)

            val range = parseRange(response)
                ?: return@execute null

            size = range.third
            firstLength = minOf(PROBE, size)

            if (
                range.first != 0L ||
                range.second != firstLength - 1
            ) {
                return@execute null
            }

            total = size

            if (size == firstLength) {

                mode = "Single: small file"

                val destination = open(response, size)

                val bytes = copy(
                    response,
                    destination,
                    0L,
                    size
                )

                destination.force(false)

                if (destination.size() != size) {
                    throw IOException("Storage mismatch")
                }

                return@execute FluxResult(
                    bytes,
                    1,
                    mode
                )
            }

            val tag = response.header("ETag")

            if (
                tag == null ||
                !STRONG_ETAG.matches(tag)
            ) {
                fallbackReason = "Single: no strong ETag"
                return@execute null
            }

            val cap = if (requestedWorkers == 0) {
                4
            } else {
                requestedWorkers
            }

            val available = (size - firstLength) / MIN_SEGMENT

            workers = minOf(
                cap.toLong(),
                available
            ).toInt()

            if (workers < 2) {
                fallbackReason = "Single: small file"
                return@execute null
            }

            validator = tag

            resolved = baseRequest.newBuilder()
                .url(response.request.url)
                .build()

            workerLimit = workers
            mode = "Preparing $workers workers"

            val destination = open(response, size)

            channel = destination

            copy(
                response,
                destination,
                0L,
                firstLength
            )

            null
        }

        if (immediate != null) return immediate

        val destination = channel

        if (destination == null) {

            checkRunning()

            return single(
                baseRequest,
                open,
                fallbackReason
            )
        }

        checkRunning()

        val segments = FluxSplitter.split(
            firstLength,
            size,
            workers
        )

        mode = "Parallel: $workers workers"

        try {

            parallel(
                resolved,
                segments,
                size,
                validator,
                destination
            )

        } catch (e: RangeRejected) {

            checkRunning()

            synchronized(lock) {
                abortGroup = false
            }

            downloaded.set(0)
            generation++

            return single(
                baseRequest,
                open,
                "Single: parallel safety fallback"
            )
        }

        checkRunning()

        if (downloaded.get() != size) {
            throw IOException("Incomplete parallel download")
        }

        if (destination.size() != size) {
            throw IOException("Final storage mismatch")
        }

        destination.force(false)

        checkRunning()

        return FluxResult(
            size,
            workers,
            "Parallel"
        )
    }
}
EOF

echo "FLUX parallel core generated"
# ============================================================
# FLUX ENGINE V0.2 - ANDROID INTERFACE
# ============================================================

cat > "$SRC/MainActivity.kt" <<'EOF'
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
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build()

    private val handler = Handler(Looper.getMainLooper())

    private var engine: FluxEngine? = null

    private lateinit var input: EditText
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
            "PARALLEL ENGINE  •  V0.2",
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

        label(
            "Download mode",
            15f,
            "#97A5BC"
        )

        selector = Spinner(this)

        val options = arrayOf(
            "Auto — up to 4 workers",
            "Single — 1 worker",
            "Dual — 2 workers",
            "Balanced — 4 workers",
            "Performance — 8 workers",
            "Maximum — 16 workers"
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

        label(
            "Storage: Downloads / Flux",
            14f,
            "#97A5BC"
        )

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

            engine?.cancel()

            cancel.isEnabled = false

            status.text = "Cancelling..."
        }
    }

    private val monitor = object : Runnable {

        override fun run() {

            val task = engine ?: return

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

            val delta =
                (now - previousTime).coerceAtLeast(1L)

            val current =
                (done - previousBytes)
                    .coerceAtLeast(0L) * 1000.0 / delta

            val avg = done * 1000.0 / elapsed

            peakSpeed = maxOf(peakSpeed, current)

            speed.text = rate(current)

            average.text =
                "Average: " + rate(avg)

            peak.text =
                "Peak: " + rate(peakSpeed)

            workers.text =
                "Active workers: " +
                task.activeWorkers.get() +
                " / " + task.workerLimit

            engineMode.text = "Engine: " + task.mode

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

        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .build()

        val selected =
            modes[selector.selectedItemPosition.coerceAtLeast(0)]

        val task = FluxEngine(client)

        engine = task

        started = SystemClock.elapsedRealtime()

        previousTime = started
        previousBytes = 0L
        peakSpeed = 0.0
        sampleGeneration = 0

        start.isEnabled = false
        paste.isEnabled = false
        selector.isEnabled = false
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

                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: error("Cannot create file")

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

                runOnUiThread {

                    if (engine === task && !task.isCancelled()) {

                        status.text = displayName

                        bar.isIndeterminate = total < 0
                    }
                }

                return channel
            }

            try {

                val result = task.download(
                    request,
                    selected,
                    ::openDestination
                )

                output?.close()
                output = null

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val uri = pending
                    ?: error("Missing destination")

                val stored = contentResolver
                    .openFileDescriptor(uri, "r")
                    ?.use { it.statSize }
                    ?: error("Cannot verify storage")

                if (stored != result.bytes) {
                    error("Stored size mismatch")
                }

                val actualName = contentResolver.query(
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

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val publish = ContentValues().apply {

                    put(
                        MediaStore.Downloads.IS_PENDING,
                        0
                    )
                }

                if (
                    contentResolver.update(
                        uri,
                        publish,
                        null,
                        null
                    ) != 1
                ) {
                    error("Cannot publish file")
                }

                pending = null

                val elapsed =
                    (SystemClock.elapsedRealtime() - started)
                        .coerceAtLeast(1L)

                val finalSpeed =
                    result.bytes * 1000.0 / elapsed

                val duration = String.format(
                    Locale.US,
                    "%.2f",
                    elapsed / 1000.0
                )

                runOnUiThread {

                    handler.removeCallbacks(monitor)

                    bar.isIndeterminate = false
                    bar.progress = 1000

                    status.text = "Download completed"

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
                        "Workers used: ${result.workers}"

                    engineMode.text =
                        "Engine: ${result.mode}"
                }

            } catch (e: Exception) {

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

                    status.text = message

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

                runOnUiThread {

                    handler.removeCallbacks(monitor)

                    engine = null

                    start.isEnabled = true
                    paste.isEnabled = true
                    selector.isEnabled = true
                    input.isEnabled = true
                    cancel.isEnabled = false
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
EOF

echo "FLUX V0.2 Android interface generated"
# ============================================================
# FLUX ENGINE V0.2 - AUTOMATED ENGINE TESTS
# ============================================================

cat > "$TEST/FluxEngineTest.kt" <<'EOF'
package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FluxEngineTest {

    private val data = ByteArray(
        6 * 1024 * 1024 + 123
    ) { index ->
        ((index * 31 + index / 997) % 251).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
    }

    @Test
    fun segmentBoundariesAreExact() {

        val sizes = listOf(
            1L,
            2L,
            17L,
            1024L,
            1000003L,
            4294967296L,
            8589934593L,
            100000000000L
        )

        for (size in sizes) {

            for (workers in listOf(1, 2, 4, 8, 16)) {

                val start = 263L
                val end = start + size

                val parts = FluxSplitter.split(
                    start,
                    end,
                    workers
                )

                assertEquals(start, parts.first().start)

                assertEquals(
                    end,
                    parts.last().endExclusive
                )

                assertEquals(
                    size,
                    parts.sumOf { it.length }
                )

                parts.forEach {
                    assertTrue(it.length > 0)
                }

                parts.zipWithNext().forEach { pair ->

                    assertEquals(
                        pair.first.endExclusive,
                        pair.second.start
                    )
                }
            }
        }
    }

    private fun exercise(
        requested: Int,
        ignoreRange: Boolean = false,
        includeETag: Boolean = true,
        wrongWorkerRange: Boolean = false,
        changedWorkerETag: Boolean = false
    ): FluxResult {

        val server = MockWebServer()

        val segmentRequests = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val header = request.getHeader("Range")

                if (header == null || ignoreRange) {

                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader(
                            "Content-Type",
                            "application/octet-stream"
                        )
                        .setBody(Buffer().write(data))
                }

                val match = Regex(
                    """bytes=(\d+)-(\d+)"""
                ).matchEntire(header)
                    ?: return MockResponse()
                        .setResponseCode(400)

                val start =
                    match.groupValues[1].toInt()

                val end = minOf(
                    match.groupValues[2].toInt(),
                    data.lastIndex
                )

                if (start !in data.indices || start > end) {
                    return MockResponse()
                        .setResponseCode(416)
                }

                if (start > 0) {

                    segmentRequests.incrementAndGet()

                    if (
                        request.getHeader("If-Range") !=
                        "\"fixture-v1\""
                    ) {
                        return MockResponse()
                            .setResponseCode(412)
                    }
                }

                val reportedStart = if (
                    wrongWorkerRange && start > 0
                ) {
                    start + 1
                } else {
                    start
                }

                val response = MockResponse()
                    .setResponseCode(206)
                    .setHeader(
                        "Content-Type",
                        "application/octet-stream"
                    )
                    .setHeader(
                        "Content-Range",
                        "bytes $reportedStart-$end/${data.size}"
                    )
                    .setBody(
                        Buffer().write(
                            data,
                            start,
                            end - start + 1
                        )
                    )

                if (includeETag) {

                    val tag = if (
                        changedWorkerETag && start > 0
                    ) {
                        "\"fixture-v2\""
                    } else {
                        "\"fixture-v1\""
                    }

                    response.setHeader(
                        "ETag",
                        tag
                    )
                }

                return response
            }
        }

        server.start()

        val file = File.createTempFile(
            "flux-engine-test",
            ".bin"
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {

            val engine = FluxEngine(client)

            val request = Request.Builder()
                .url(server.url("/fixture.bin"))
                .build()

            val result = RandomAccessFile(
                file,
                "rw"
            ).use { destination ->

                engine.download(
                    request,
                    requested
                ) { _, _ ->

                    destination.setLength(0)

                    destination.channel
                }
            }

            val actual = file.readBytes()

            assertEquals(
                data.size.toLong(),
                result.bytes
            )

            assertEquals(
                data.size.toLong(),
                file.length()
            )

            assertEquals(
                result.bytes,
                engine.downloaded.get()
            )

            assertEquals(
                0,
                engine.activeWorkers.get()
            )

            assertArrayEquals(
                sha256(data),
                sha256(actual)
            )

            assertArrayEquals(
                data,
                actual
            )

            if (result.workers > 1) {

                assertEquals(
                    result.workers,
                    segmentRequests.get()
                )
            }

            return result

        } finally {

            file.delete()

            client.connectionPool.evictAll()

            server.shutdown()
        }
    }

    @Test
    fun singleStreamMatchesOriginal() {

        val result = exercise(
            requested = 1
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun twoWorkersMatchOriginal() {

        val result = exercise(
            requested = 2
        )

        assertEquals(2, result.workers)
    }

    @Test
    fun fourWorkersMatchOriginal() {

        val result = exercise(
            requested = 4
        )

        assertEquals(4, result.workers)
    }

    @Test
    fun autoModeMatchesOriginal() {

        val result = exercise(
            requested = 0
        )

        assertEquals(4, result.workers)
    }

    @Test
    fun workerCountRespectsFileSize() {

        val result = exercise(
            requested = 16
        )

        assertEquals(5, result.workers)
    }

    @Test
    fun serverIgnoringRangeFallsBack() {

        val result = exercise(
            requested = 8,
            ignoreRange = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun missingETagFallsBack() {

        val result = exercise(
            requested = 4,
            includeETag = false
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun incorrectRangeCannotCorruptFile() {

        val result = exercise(
            requested = 4,
            wrongWorkerRange = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun changedETagCannotMixVersions() {

        val result = exercise(
            requested = 4,
            changedWorkerETag = true
        )

        assertEquals(1, result.workers)
    }

    @Test
    fun cancellationPreventsTransfer() {

        val engine = FluxEngine(
            OkHttpClient()
        )

        engine.cancel()

        val request = Request.Builder()
            .url("https://example.com/fixture.bin")
            .build()

        try {

            engine.download(request, 4) { _, _ ->
                error("Destination must not open")
            }

            fail("Cancelled transfer unexpectedly started")

        } catch (_: CancellationException) {

            assertEquals(
                0L,
                engine.downloaded.get()
            )

            assertEquals(
                0,
                engine.activeWorkers.get()
            )
        }
    }
}
EOF

echo "FLUX automated tests generated"

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/MainActivity.kt"
test -s "$TEST/FluxEngineTest.kt"

grep -Fq "versionName '0.2.0'" app/build.gradle

grep -Fq \
    "applicationId 'com.flux.engine.parallel'" \
    app/build.gradle

grep -Fq \
    "testDebugUnitTest" \
    app/build.gradle

echo "========================================"
echo "FLUX ENGINE V0.2 PROJECT READY"
echo "Parallel engine: Generated"
echo "Android UI: Generated"
echo "Automated tests: Generated"
echo "Version: 0.2.0"
echo "========================================"

find app/src -type f
# ============================================================
# FLUX ENGINE V0.2.1 - INTEGRITY AND DIAGNOSTICS
# ============================================================

echo "Applying FLUX Engine V0.2.1"

set -euo pipefail

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/MainActivity.kt"

sed -i \
    -e 's/versionCode 2$/versionCode 3/' \
    -e "s/versionName '0.2.0'/versionName '0.2.1'/" \
    -e "s/applicationId 'com.flux.engine.parallel'/applicationId 'com.flux.engine.integrity'/" \
    app/build.gradle

sed -i \
    's/android:label="FLUX Parallel"/android:label="FLUX Integrity"/' \
    app/src/main/AndroidManifest.xml

cat > "$SRC/FluxGuard.kt" <<'EOF'
package com.flux.engine

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class IntegrityResult(
    val bytes: Long,
    val sha256: String,
    val signature: String
)

object FluxGuard {

    private const val BUFFER = 262144
    private const val HEADER = 4096

    private val hex =
        "0123456789abcdef".toCharArray()

    private fun hashString(bytes: ByteArray): String {

        val result = StringBuilder(bytes.size * 2)

        for (b in bytes) {

            val value = b.toInt() and 255

            result.append(hex[value ushr 4])
            result.append(hex[value and 15])
        }

        return result.toString()
    }

    fun validHash(value: String): Boolean {
        return value.matches(
            Regex("[a-fA-F0-9]{64}")
        )
    }

    fun identify(
        header: ByteArray,
        length: Int,
        filename: String
    ): String {

        if (length == 0) {
            throw IOException("Empty downloaded file")
        }

        val text = String(
            header,
            0,
            length,
            Charsets.UTF_8
        ).removePrefix("\uFEFF")
            .trimStart()
            .lowercase(Locale.US)

        val html =
            text.startsWith("<!doctype html") ||
            text.startsWith("<html") ||
            text.startsWith("<head>") ||
            text.startsWith("<body>") ||
            text.startsWith("<script")

        if (html) {
            throw IOException(
                "HTML webpage received instead of file"
            )
        }

        val extension = filename
            .substringAfterLast('.', "")
            .lowercase(Locale.US)

        val mp4 = length >= 12 &&
            String(
                header,
                4,
                4,
                Charsets.US_ASCII
            ) == "ftyp"

        val zip = length >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte()

        val pdf = length >= 5 &&
            String(
                header,
                0,
                5,
                Charsets.US_ASCII
            ) == "%PDF-"

        val jpeg = length >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()

        val png = length >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()

        val webm = length >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()

        if (
            extension in setOf("mp4", "m4v", "m4a") &&
            !mp4
        ) {
            throw IOException(
                "Missing expected MP4 signature"
            )
        }

        if (extension == "apk" && !zip) {
            throw IOException(
                "Missing expected APK signature"
            )
        }

        return when {
            mp4 -> "ISO BMFF / MP4 family"
            zip -> "ZIP family"
            pdf -> "PDF"
            jpeg -> "JPEG"
            png -> "PNG"
            webm -> "WebM / Matroska family"
            else -> "Unrecognized / generic binary"
        }
    }

    fun verify(
        input: InputStream,
        filename: String,
        expectedSize: Long,
        expectedHash: String,
        cancelled: () -> Boolean
    ): IntegrityResult {

        val digest =
            MessageDigest.getInstance("SHA-256")

        val buffer = ByteArray(BUFFER)
        val header = ByteArray(HEADER)

        var bytes = 0L
        var headerSize = 0

        while (true) {

            if (cancelled()) {
                throw IOException("Cancelled")
            }

            val count = input.read(buffer)

            if (count == -1) break
            if (count == 0) continue

            if (headerSize < HEADER) {

                val amount = minOf(
                    HEADER - headerSize,
                    count
                )

                System.arraycopy(
                    buffer,
                    0,
                    header,
                    headerSize,
                    amount
                )

                headerSize += amount
            }

            digest.update(buffer, 0, count)

            bytes += count

            if (
                expectedSize >= 0 &&
                bytes > expectedSize
            ) {
                throw IOException(
                    "Unexpected extra stored bytes"
                )
            }
        }

        if (bytes != expectedSize) {
            throw IOException(
                "Integrity failure: incorrect file size"
            )
        }

        val signature = identify(
            header,
            headerSize,
            filename
        )

        val hash = hashString(digest.digest())

        if (
            expectedHash.isNotEmpty() &&
            !hash.equals(expectedHash, true)
        ) {
            throw IOException(
                "SHA-256 mismatch: file rejected"
            )
        }

        return IntegrityResult(
            bytes,
            hash,
            signature
        )
    }
}
EOF

python3 <<'PY'
from pathlib import Path

root = Path("app/src/main/java/com/flux/engine")

activity = root / "MainActivity.kt"
engine = root / "FluxEngine.kt"

a = activity.read_text()
e = engine.read_text()

def replace_once(text, old, new):
    count = text.count(old)
    if count != 1:
        raise RuntimeError(
            "Patch location mismatch: " +
            repr(old[:80]) +
            " matches=" + str(count)
        )
    return text.replace(old, new, 1)

a = replace_once(
    a,
    "PARALLEL ENGINE  •  V0.2",
    "INTEGRITY ENGINE  •  V0.2.1"
)

a = replace_once(
    a,
    "private lateinit var input: EditText",
    """private lateinit var input: EditText
    private lateinit var expectedHashInput: EditText
    private lateinit var diagnostics: TextView
    private lateinit var hashDisplay: TextView
    private lateinit var copyHash: Button

    private var lastHash = ""
    private var verifying = false"""
)

a = replace_once(
    a,
    "        root.addView(input)",
    """        root.addView(input)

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
        )"""
)

a = replace_once(
    a,
    """        paste.setOnClickListener {""",
    """        diagnostics = label(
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

        paste.setOnClickListener {"""
)

a = replace_once(
    a,
    """            val task = engine ?: return""",
    """            val task = engine ?: return

            if (verifying) return"""
)

a = replace_once(
    a,
    """        val request = Request.Builder()""",
    """        val expectedHash = expectedHashInput
            .text.toString()
            .trim()

        if (
            expectedHash.isNotEmpty() &&
            !FluxGuard.validHash(expectedHash)
        ) {
            status.text = "Invalid SHA-256: expected 64 hex characters"
            return
        }

        val request = Request.Builder()"""
)

a = replace_once(
    a,
    """        engine = task""",
    """        engine = task

        verifying = false

        lastHash = ""

        expectedHashInput.isEnabled = false

        copyHash.isEnabled = false

        hashDisplay.text = "SHA-256: Pending"

        diagnostics.text = "Diagnostics: Connecting" """
)

a = replace_once(
    a,
    """                val displayName = name""",
    r"""                val displayName = name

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
                    "Expected bytes: $total" """
)

a = replace_once(
    a,
    """                        status.text = displayName""",
    """                        status.text = displayName

                        diagnostics.text = networkInfo"""
)

a = replace_once(
    a,
    """                val publish = ContentValues().apply {""",
    r"""                val transferFinished =
                    SystemClock.elapsedRealtime()

                runOnUiThread {

                    if (
                        engine === task &&
                        !task.isCancelled()
                    ) {

                        verifying = true

                        handler.removeCallbacks(monitor)

                        status.text = "Verifying stored file..."

                        engineMode.text =
                            "Engine: SHA-256 verification"

                        workers.text = "Active workers: 0"

                        bar.isIndeterminate = true
                    }
                }

                val verificationStart =
                    SystemClock.elapsedRealtime()

                val integrity = contentResolver
                    .openInputStream(uri)
                    ?.use { inputStream ->

                        FluxGuard.verify(
                            inputStream,
                            actualName,
                            result.bytes,
                            expectedHash
                        ) {
                            task.isCancelled()
                        }

                    } ?: error("Cannot read stored file")

                val verificationTime =
                    SystemClock.elapsedRealtime() -
                    verificationStart

                if (task.isCancelled()) {
                    error("Cancelled")
                }

                val publish = ContentValues().apply {"""
)

a = replace_once(
    a,
    """                    status.text = "Download completed" """.rstrip(),
    r"""                    verifying = false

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
                        result.bytes * 1000.0 / transferElapsed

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
                        "\nEnd-to-end: " +
                        rate(finalSpeed)
                    )"""
)

a = replace_once(
    a,
    """                    status.text = message""",
    r"""                    verifying = false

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
                        "\nMode: " +
                        task.mode
                    )"""
)

a = replace_once(
    a,
    """                    input.isEnabled = true""",
    """                    input.isEnabled = true

                    expectedHashInput.isEnabled = true

                    verifying = false"""
)

e = replace_once(
    e,
    """    private fun validateType(response: Response) {""",
    r"""    private fun httpError(response: Response): Nothing {

        val host = response.request.url.host

        val reason = when (response.code) {

            400 -> "Invalid request"

            401 -> "Authentication required"

            403 -> "Server denied access"

            404 -> "File not found"

            405 -> "Method not permitted"

            408 -> "Request timeout"

            410 -> "File no longer available"

            416 -> "Requested range unavailable"

            429 -> "Server rate limit"

            500 -> "Server internal error"

            502 -> "Bad gateway"

            503 -> "Server temporarily unavailable"

            504 -> "Gateway timeout"

            in 300..399 -> "Redirect not completed"

            else -> "Unexpected HTTP response"
        }

        val retry = response.header("Retry-After")

        val suffix = if (retry != null) {
            " | Retry-After: $retry"
        } else {
            ""
        }

        throw IOException(
            "HTTP ${response.code}: $reason | $host$suffix"
        )
    }

    private fun validateType(response: Response) {"""
)

e = e.replace(
    'error("HTTP ${response.code}")',
    'httpError(response)'
)

e = e.replace(
    'throw IOException("Worker HTTP ${response.code}")',
    'httpError(response)'
)

e = e.replace(
    'error("Not a direct download link")',
    'throw IOException("Webpage returned instead of file | ${response.request.url.host} | $mime")'
)

a = replace_once(
    a,
    """        .followSslRedirects(false)""",
    """        .followRedirects(true)
        .followSslRedirects(false)"""
)

a = replace_once(
    a,
    """            .header("Accept-Encoding", "identity")""",
    """            .header("Accept-Encoding", "identity")
            .header("Accept", "*/*")
            .header("User-Agent", "FLUX-Engine/0.2.1 (Android)")"""
)

activity.write_text(a)
engine.write_text(e)

print("Integrity and diagnostics patches applied successfully")
PY

cat > "$TEST/FluxGuardTest.kt" <<'EOF'
package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class FluxGuardTest {

    @Test
    fun knownSHA256Matches() {

        val data = "abc".toByteArray()

        val expected =
            "ba7816bf8f01cfea414140de5dae2223" +
            "b00361a396177a9cb410ff61f20015ad"

        val result = FluxGuard.verify(
            ByteArrayInputStream(data),
            "fixture.bin",
            3L,
            expected
        ) { false }

        assertEquals(expected, result.sha256)
        assertEquals(3L, result.bytes)
    }

    @Test(expected = IOException::class)
    fun wrongChecksumRejected() {

        val data = "abc".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "fixture.bin",
            3L,
            "0".repeat(64)
        ) { false }
    }

    @Test(expected = IOException::class)
    fun webpageRejected() {

        val data =
            "<!DOCTYPE html><html>Error</html>".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "movie.mp4",
            data.size.toLong(),
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun fakeMP4Rejected() {

        val data =
            "not a video file".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "movie.mp4",
            data.size.toLong(),
            ""
        ) { false }
    }

    @Test
    fun mp4HeaderRecognized() {

        val data = byteArrayOf(
            0, 0, 0, 20,
            102, 116, 121, 112,
            105, 115, 111, 109,
            0, 0, 0, 0,
            105, 115, 111, 109
        )

        val result = FluxGuard.verify(
            ByteArrayInputStream(data),
            "video.mp4",
            data.size.toLong(),
            ""
        ) { false }

        assertTrue(
            result.signature.contains("MP4")
        )
    }

    @Test(expected = IOException::class)
    fun truncatedFileRejected() {

        val data = "abc".toByteArray()

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "file.bin",
            500L,
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun emptyFileRejected() {

        FluxGuard.verify(
            ByteArrayInputStream(ByteArray(0)),
            "empty.bin",
            0L,
            ""
        ) { false }
    }

    @Test(expected = IOException::class)
    fun cancelledVerificationStops() {

        val data = ByteArray(1024)

        FluxGuard.verify(
            ByteArrayInputStream(data),
            "file.bin",
            data.size.toLong(),
            ""
        ) { true }
    }

    @Test
    fun hashFormatValidation() {

        assertTrue(
            FluxGuard.validHash("a".repeat(64))
        )

        assertFalse(
            FluxGuard.validHash("a".repeat(63))
        )

        assertFalse(
            FluxGuard.validHash("z".repeat(64))
        )
    }
}
EOF

test -s "$SRC/FluxGuard.kt"
test -s "$SRC/FluxEngine.kt"
test -s "$SRC/MainActivity.kt"
test -s "$TEST/FluxGuardTest.kt"
test -s "$TEST/FluxEngineTest.kt"

grep -Fq "versionName '0.2.1'" app/build.gradle
grep -Fq "FluxGuard.verify" "$SRC/MainActivity.kt"
grep -Fq "httpError(response)" "$SRC/FluxEngine.kt"

echo "========================================"
echo "FLUX ENGINE V0.2.1"
echo "Integrity module generated"
echo "SHA-256 verification included"
echo "File signature checks included"
echo "HTTP diagnostics included"
echo "20 automated tests defined"
echo "Awaiting Gradle compilation and tests"
echo "========================================"
# ============================================================
# FLUX ENGINE V0.3 - WORK STEALING, RETRIES AND MEDIASTORE FIX
# ============================================================

echo "Applying FLUX Engine V0.3"

set -euo pipefail

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/MainActivity.kt"

sed -i \
    -e 's/versionCode 3$/versionCode 4/' \
    -e "s/versionName '0.2.1'/versionName '0.3.0'/" \
    -e "s/applicationId 'com.flux.engine.integrity'/applicationId 'com.flux.engine.adaptive'/" \
    app/build.gradle

sed -i \
    's/android:label="FLUX Integrity"/android:label="FLUX Adaptive"/' \
    app/src/main/AndroidManifest.xml

cat > "$SRC/FluxEngine.kt" <<'EOF'
package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class Segment(
    val start: Long,
    val endExclusive: Long
) {
    val length: Long
        get() = endExclusive - start
}

object FluxSplitter {

    fun split(
        start: Long,
        endExclusive: Long,
        workers: Int
    ): List<Segment> {

        require(start >= 0)
        require(endExclusive > start)
        require(workers in 1..16)

        val length = endExclusive - start
        val count = minOf(workers.toLong(), length).toInt()

        val base = length / count
        val remainder = length % count

        var cursor = start

        return List(count) { index ->

            val extra = if (index.toLong() < remainder) 1L else 0L
            val next = cursor + base + extra

            Segment(cursor, next).also {
                cursor = next
            }
        }
    }
}

data class FluxResult(
    val bytes: Long,
    val workers: Int,
    val mode: String
)

private data class ChunkTask(
    val start: Long,
    val endExclusive: Long,
    val attempts: Int = 0
) {
    val length: Long
        get() = endExclusive - start
}

private class RangeRejected(message: String) :
    IOException(message)

private class StorageWriteException(message: String) :
    IOException(message)

class FluxEngine(
    private val client: OkHttpClient
) {

    companion object {
        private const val BUFFER = 131072
        private const val PROBE = 262144L
        private const val MIN_SEGMENT = 1048576L
        private const val CHUNK_MEDIUM = 2097152L
        private const val CHUNK_LARGE = 4194304L
        private const val MAX_CHUNK_RETRIES = 3

        private val RANGE_PATTERN =
            Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        private val STRONG_ETAG =
            Regex("""\x22[\x21\x23-\x7E\x80-\xFF]*\x22""")
    }

    val downloaded = AtomicLong(0)
    val activeWorkers = AtomicInteger(0)
    val retries = AtomicInteger(0)

    @Volatile
    var total = -1L
        private set

    @Volatile
    var mode = "Connecting"
        private set

    @Volatile
    var workerLimit = 1
        private set

    @Volatile
    var generation = 0
        private set

    private val cancelled = AtomicBoolean(false)

    private val lock = Any()
    private val calls = mutableSetOf<Call>()

    private var abortGroup = false

    fun isCancelled(): Boolean = cancelled.get()

    fun cancel() {
        cancelled.set(true)

        synchronized(lock) {
            calls.forEach { it.cancel() }
        }
    }

    private fun stopGroup() {
        synchronized(lock) {
            abortGroup = true
            calls.forEach { it.cancel() }
        }
    }

    private fun checkRunning() {
        if (cancelled.get()) {
            throw CancellationException("Cancelled")
        }
    }

    private fun <T> execute(
        request: Request,
        block: (Response) -> T
    ): T {

        checkRunning()

        val call = client.newCall(request)

        synchronized(lock) {
            checkRunning()

            if (abortGroup) {
                throw CancellationException("Worker group stopped")
            }

            calls.add(call)
        }

        activeWorkers.incrementAndGet()

        try {
            return call.execute().use { response ->
                checkRunning()
                block(response)
            }
        } finally {
            activeWorkers.decrementAndGet()

            synchronized(lock) {
                calls.remove(call)
            }
        }
    }

    private fun httpError(response: Response): Nothing {

        val host = response.request.url.host

        val reason = when (response.code) {
            400 -> "Invalid request"
            401 -> "Authentication required"
            403 -> "Server denied access"
            404 -> "File not found"
            405 -> "Method not permitted"
            408 -> "Request timeout"
            410 -> "File no longer available"
            416 -> "Requested range unavailable"
            429 -> "Server rate limit"
            500 -> "Server internal error"
            502 -> "Bad gateway"
            503 -> "Server temporarily unavailable"
            504 -> "Gateway timeout"
            in 300..399 -> "Redirect not completed"
            else -> "Unexpected HTTP response"
        }

        val retry = response.header("Retry-After")

        val suffix = if (retry != null) {
            " | Retry-After: $retry"
        } else {
            ""
        }

        throw IOException(
            "HTTP ${response.code}: $reason | $host$suffix"
        )
    }

    private fun validateType(response: Response) {

        val mime = response.body
            ?.contentType()
            ?.toString()
            ?.substringBefore(';')
            ?.trim()

        if (
            mime.equals("text/html", true) ||
            mime.equals("application/xhtml+xml", true)
        ) {
            throw IOException(
                "Webpage returned instead of file | ${response.request.url.host} | $mime"
            )
        }

        val encoding = response.header("Content-Encoding")

        if (
            encoding != null &&
            !encoding.equals("identity", true)
        ) {
            error("Unexpected content encoding")
        }
    }

    private fun parseRange(
        response: Response
    ): Triple<Long, Long, Long>? {

        val value = response.header("Content-Range")
            ?.trim()
            ?: return null

        val match = RANGE_PATTERN.matchEntire(value)
            ?: return null

        val first = match.groupValues[1].toLongOrNull()
            ?: return null

        val last = match.groupValues[2].toLongOrNull()
            ?: return null

        val size = match.groupValues[3].toLongOrNull()
            ?: return null

        if (first > last || last >= size) return null

        return Triple(first, last, size)
    }

    private fun write(
        channel: FileChannel,
        buffer: ByteArray,
        count: Int,
        offset: Long
    ) {

        val data = ByteBuffer.wrap(buffer, 0, count)

        var position = offset

        while (data.hasRemaining()) {

            checkRunning()

            val written = try {
                channel.write(data, position)
            } catch (e: IOException) {
                throw StorageWriteException(e.message ?: "Storage write failed")
            }

            if (written <= 0) {
                throw StorageWriteException("Storage write failed")
            }

            position += written
        }
    }

    private fun copy(
        response: Response,
        channel: FileChannel,
        offset: Long,
        expected: Long,
        onProgress: ((Long) -> Unit)? = null
    ): Long {

        val body = response.body
            ?: error("Missing response body")

        val declared = body.contentLength()

        if (
            expected >= 0 &&
            declared >= 0 &&
            declared != expected
        ) {
            throw IOException("Incorrect response length")
        }

        val buffer = ByteArray(BUFFER)

        var received = 0L

        body.byteStream().use { source ->

            while (true) {

                checkRunning()

                val count = source.read(buffer)

                if (count == -1) break
                if (count == 0) continue

                if (
                    expected >= 0 &&
                    count.toLong() > expected - received
                ) {
                    throw IOException("Excess segment data")
                }

                write(
                    channel,
                    buffer,
                    count,
                    offset + received
                )

                received += count

                downloaded.addAndGet(count.toLong())

                onProgress?.invoke(received)
            }
        }

        if (expected >= 0 && received != expected) {
            throw IOException("Incomplete segment")
        }

        checkRunning()

        return received
    }

    private fun singleResponse(
        response: Response,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        if (response.code != 200) {
            httpError(response)
        }

        validateType(response)

        val length = response.body
            ?.contentLength()
            ?: error("Missing response body")

        total = length
        workerLimit = 1
        mode = reason

        val channel = open(response, length)

        val bytes = copy(response, channel, 0L, length)

        if (channel.size() != bytes) {
            throw IOException("Stored size mismatch")
        }

        channel.force(false)

        checkRunning()

        return FluxResult(bytes, 1, reason)
    }

    private fun single(
        request: Request,
        open: (Response, Long) -> FileChannel,
        reason: String
    ): FluxResult {

        return execute(request) { response ->
            singleResponse(response, open, reason)
        }
    }

    private fun buildChunks(
        start: Long,
        endExclusive: Long,
        workers: Int
    ): ConcurrentLinkedDeque<ChunkTask> {

        val remaining = endExclusive - start

        val queue = ConcurrentLinkedDeque<ChunkTask>()

        if (remaining <= workers * CHUNK_LARGE) {

            FluxSplitter.split(start, endExclusive, workers).forEach {
                queue.addLast(ChunkTask(it.start, it.endExclusive, 0))
            }

            return queue
        }

        val chunkSize = if (remaining >= 100_000_000L) {
            CHUNK_LARGE
        } else {
            CHUNK_MEDIUM
        }

        var cursor = start

        while (cursor < endExclusive) {

            val left = endExclusive - cursor

            val next = if (left <= chunkSize + MIN_SEGMENT) {
                endExclusive
            } else {
                cursor + chunkSize
            }

            queue.addLast(ChunkTask(cursor, next, 0))

            cursor = next
        }

        return queue
    }

    private fun downloadChunk(
        request: Request,
        task: ChunkTask,
        expectedSize: Long,
        etag: String,
        channel: FileChannel,
        onProgress: (Long) -> Unit
    ): Long {

        checkRunning()

        val rangeRequest = request.newBuilder()
            .header(
                "Range",
                "bytes=${task.start}-${task.endExclusive - 1}"
            )
            .header("If-Range", etag)
            .build()

        return execute(rangeRequest) { response ->

            if (response.code in listOf(200, 416)) {
                throw RangeRejected("Range no longer supported")
            }

            if (response.code != 206) {
                httpError(response)
            }

            validateType(response)

            if (response.request.url != request.url) {
                throw RangeRejected("Worker URL changed")
            }

            val actualTag = response.header("ETag")

            if (actualTag != etag) {
                throw RangeRejected("Resource validation changed")
            }

            val range = parseRange(response)
                ?: throw RangeRejected("Invalid Content-Range")

            if (
                range.first != task.start ||
                range.second != task.endExclusive - 1 ||
                range.third != expectedSize
            ) {
                throw RangeRejected("Incorrect byte range")
            }

            copy(
                response,
                channel,
                task.start,
                task.length,
                onProgress
            )
        }
    }

    private fun parallel(
        request: Request,
        firstLength: Long,
        size: Long,
        etag: String,
        channel: FileChannel,
        initialWorkers: Int,
        maxWorkers: Int,
        adaptive: Boolean
    ): Int {

        val queue = buildChunks(firstLength, size, maxWorkers)

        val gate = ReentrantLock()
        val condition = gate.newCondition()

        val inFlight = AtomicInteger(0)
        val completedBytes = AtomicLong(0L)
        val activeTarget = AtomicInteger(initialWorkers)
        val peakUsed = AtomicInteger(initialWorkers)
        val failed = AtomicBoolean(false)

        val pool = Executors.newFixedThreadPool(maxWorkers + if (adaptive) 1 else 0)
        val completion = ExecutorCompletionService<Unit>(pool)

        val scaleLock = Any()
        var lastScaleTime = System.nanoTime()

        fun stepDownOnError() {
            synchronized(scaleLock) {
                val cur = activeTarget.get()
                if (cur > 2) {
                    val next = maxOf(2, cur - 1)
                    activeTarget.set(next)
                    workerLimit = next
                    lastScaleTime = System.nanoTime()
                }
            }
        }

        val monitorStop = AtomicBoolean(false)

        if (adaptive) {
            pool.execute {
                var lastBytes = downloaded.get()
                var lastTime = System.nanoTime()
                var prevRate = 0.0
                var lastRetries = retries.get()

                while (!monitorStop.get() && !cancelled.get() && !failed.get()) {
                    try {
                        Thread.sleep(1500)
                    } catch (_: InterruptedException) {
                        break
                    }

                    if (monitorStop.get() || cancelled.get() || failed.get()) break

                    val now = System.nanoTime()
                    val nowBytes = downloaded.get()
                    val dtMs = ((now - lastTime) / 1_000_000L).coerceAtLeast(1L)
                    val rate = (nowBytes - lastBytes).coerceAtLeast(0L) * 1000.0 / dtMs
                    val curRetries = retries.get()

                    synchronized(scaleLock) {
                        if (curRetries > lastRetries) {
                            lastRetries = curRetries
                            lastScaleTime = now
                        } else if ((now - lastScaleTime) >= 2_500_000_000L) {
                            val cur = activeTarget.get()
                            if (cur < maxWorkers && queue.size > cur && (prevRate <= 0.0 || rate >= prevRate * 1.10)) {
                                val next = minOf(maxWorkers, cur + 2)
                                activeTarget.set(next)
                                workerLimit = next
                                mode = "Adaptive: $next workers"
                                while (true) {
                                    val p = peakUsed.get()
                                    if (next <= p || peakUsed.compareAndSet(p, next)) break
                                }
                                gate.withLock { condition.signalAll() }
                                lastScaleTime = now
                            }
                            prevRate = rate
                        }
                    }

                    lastBytes = nowBytes
                    lastTime = now
                }
            }
        }

        try {

            for (workerId in 0 until maxWorkers) {

                completion.submit(Callable<Unit> {

                    while (true) {

                        var task: ChunkTask? = null

                        gate.withLock {
                            while (true) {
                                checkRunning()
                                if (failed.get()) return@Callable Unit

                                val target = activeTarget.get()

                                if (workerId >= target) {
                                    if (queue.isEmpty() && inFlight.get() == 0) {
                                        return@Callable Unit
                                    }
                                    condition.await(250, TimeUnit.MILLISECONDS)
                                    continue
                                }

                                val polled = queue.pollFirst()
                                if (polled != null) {
                                    inFlight.incrementAndGet()
                                    task = polled
                                    break
                                }

                                if (inFlight.get() == 0) {
                                    return@Callable Unit
                                }

                                condition.await(250, TimeUnit.MILLISECONDS)
                            }
                        }

                        val current = task ?: continue
                        var progress = 0L

                        try {

                            val done = downloadChunk(
                                request,
                                current,
                                size,
                                etag,
                                channel
                            ) { written ->
                                progress = written
                            }

                            completedBytes.addAndGet(done)

                            gate.withLock {
                                inFlight.decrementAndGet()
                                condition.signalAll()
                            }

                        } catch (e: RangeRejected) {
                            failed.set(true)
                            stopGroup()
                            gate.withLock {
                                inFlight.decrementAndGet()
                                condition.signalAll()
                            }
                            throw e
                        } catch (e: CancellationException) {
                            failed.set(true)
                            stopGroup()
                            gate.withLock {
                                inFlight.decrementAndGet()
                                condition.signalAll()
                            }
                            throw e
                        } catch (e: StorageWriteException) {
                            failed.set(true)
                            stopGroup()
                            gate.withLock {
                                inFlight.decrementAndGet()
                                condition.signalAll()
                            }
                            throw e
                        } catch (e: IOException) {

                            if (progress > 0L) {
                                completedBytes.addAndGet(progress)
                            }

                            val nextStart = current.start + progress

                            if (nextStart >= current.endExclusive) {
                                gate.withLock {
                                    inFlight.decrementAndGet()
                                    condition.signalAll()
                                }
                            } else if (current.attempts < MAX_CHUNK_RETRIES && !cancelled.get()) {
                                retries.incrementAndGet()
                                stepDownOnError()

                                val backoffMs = 250L * (current.attempts + 1)
                                Thread.sleep(backoffMs)
                                checkRunning()

                                queue.addFirst(
                                    ChunkTask(
                                        nextStart,
                                        current.endExclusive,
                                        current.attempts + 1
                                    )
                                )

                                gate.withLock {
                                    inFlight.decrementAndGet()
                                    condition.signalAll()
                                }
                            } else {
                                failed.set(true)
                                stopGroup()
                                gate.withLock {
                                    inFlight.decrementAndGet()
                                    condition.signalAll()
                                }
                                throw e
                            }

                        } catch (t: Throwable) {
                            failed.set(true)
                            stopGroup()
                            gate.withLock {
                                inFlight.decrementAndGet()
                                condition.signalAll()
                            }
                            throw t
                        }
                    }
                })
            }

            repeat(maxWorkers) {

                checkRunning()

                try {
                    completion.take().get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }

            val expected = size - firstLength

            if (completedBytes.get() != expected) {
                throw IOException("Segment coverage mismatch")
            }

            return peakUsed.get()

        } finally {

            monitorStop.set(true)
            stopGroup()

            gate.withLock { condition.signalAll() }

            pool.shutdown()

            var interrupted = false

            while (!pool.isTerminated) {
                try {
                    pool.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }

            if (interrupted) {
                Thread.currentThread().interrupt()
                throw CancellationException("Interrupted")
            }
        }
    }

    fun download(
        request: Request,
        requestedWorkers: Int,
        open: (Response, Long) -> FileChannel
    ): FluxResult {

        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))

        checkRunning()

        val baseRequest = request.newBuilder()
            .removeHeader("Range")
            .removeHeader("If-Range")
            .header("Accept-Encoding", "identity")
            .build()

        if (requestedWorkers == 1) {
            return single(
                baseRequest,
                open,
                "Single stream"
            )
        }

        mode = "Checking server capabilities"

        val probe = baseRequest.newBuilder()
            .header("Range", "bytes=0-${PROBE - 1}")
            .build()

        var channel: FileChannel? = null

        var resolved = baseRequest
        var validator = ""
        var size = -1L
        var firstLength = 0L
        var initialWorkers = 1
        var maxWorkers = 1
        var isAdaptive = false

        var fallbackReason = "Single stream fallback"

        val immediate = execute<FluxResult?>(probe) { response ->

            if (response.code == 200) {
                return@execute singleResponse(
                    response,
                    open,
                    "Single: range ignored"
                )
            }

            if (response.code in listOf(400, 403, 405, 416, 501)) {
                fallbackReason = "Single: range rejected"
                return@execute null
            }

            if (response.code != 206) {
                httpError(response)
            }

            validateType(response)

            val range = parseRange(response)
                ?: return@execute null

            size = range.third
            firstLength = minOf(PROBE, size)

            if (
                range.first != 0L ||
                range.second != firstLength - 1
            ) {
                return@execute null
            }

            total = size

            if (size == firstLength) {

                mode = "Single: small file"

                val destination = open(response, size)

                val bytes = copy(
                    response,
                    destination,
                    0L,
                    size
                )

                destination.force(false)

                if (destination.size() != size) {
                    throw IOException("Storage mismatch")
                }

                return@execute FluxResult(
                    bytes,
                    1,
                    mode
                )
            }

            val tag = response.header("ETag")

            if (
                tag == null ||
                !STRONG_ETAG.matches(tag)
            ) {
                fallbackReason = "Single: no strong ETag"
                return@execute null
            }

            val available = (size - firstLength) / MIN_SEGMENT
            val isH2 = response.protocol == Protocol.HTTP_2

            if (requestedWorkers == 0) {
                isAdaptive = true
                val autoCap = if (isH2 || size < 16_000_000L) 4L else 8L
                maxWorkers = minOf(autoCap, available).toInt()
                initialWorkers = minOf(4, maxWorkers)
            } else {
                val cap = if (isH2 && requestedWorkers > 6) 6L else requestedWorkers.toLong()
                maxWorkers = minOf(cap, available).toInt()
                initialWorkers = maxWorkers
            }

            if (maxWorkers < 2) {
                fallbackReason = "Single: small file"
                return@execute null
            }

            validator = tag

            resolved = baseRequest.newBuilder()
                .url(response.request.url)
                .build()

            workerLimit = initialWorkers
            mode = if (isAdaptive) {
                "Adaptive: $initialWorkers workers"
            } else {
                "Parallel: $initialWorkers workers"
            }

            val destination = open(response, size)

            channel = destination

            copy(
                response,
                destination,
                0L,
                firstLength
            )

            null
        }

        if (immediate != null) return immediate

        val destination = channel

        if (destination == null) {
            checkRunning()
            return single(
                baseRequest,
                open,
                fallbackReason
            )
        }

        checkRunning()

        val usedWorkers = try {

            parallel(
                resolved,
                firstLength,
                size,
                validator,
                destination,
                initialWorkers,
                maxWorkers,
                isAdaptive && maxWorkers > initialWorkers
            )

        } catch (e: RangeRejected) {

            checkRunning()

            synchronized(lock) {
                abortGroup = false
            }

            downloaded.set(0)
            retries.set(0)
            generation++

            return single(
                baseRequest,
                open,
                "Single: parallel safety fallback"
            )
        }

        checkRunning()

        if (downloaded.get() != size) {
            throw IOException("Incomplete parallel download")
        }

        if (destination.size() != size) {
            throw IOException("Final storage mismatch")
        }

        destination.force(false)

        checkRunning()

        return FluxResult(
            size,
            usedWorkers,
            if (isAdaptive) "Adaptive" else "Parallel"
        )
    }
}
EOF

python3 <<'PY'
from pathlib import Path

activity = Path("app/src/main/java/com/flux/engine/MainActivity.kt")
a = activity.read_text()

def replace_once(text, old, new):
    count = text.count(old)
    if count != 1:
        raise RuntimeError(
            "Patch mismatch: " + repr(old[:80]) + " matches=" + str(count)
        )
    return text.replace(old, new, 1)

a = replace_once(
    a,
    """        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)""",
    """        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)"""
)

a = replace_once(
    a,
    "INTEGRITY ENGINE  •  V0.2.1",
    "ADAPTIVE ENGINE  •  V0.3.0"
)

a = replace_once(
    a,
    '"Auto — up to 4 workers"',
    '"Auto — adaptive workers"'
)

a = replace_once(
    a,
    '"FLUX-Engine/0.2.1 (Android)"',
    '"Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"'
)

a = replace_once(
    a,
    '''            workers.text =
                "Active workers: " +
                task.activeWorkers.get() +
                " / " + task.workerLimit''',
    '''            workers.text =
                "Active workers: " +
                task.activeWorkers.get() +
                " / " + task.workerLimit +
                " | Retries: " + task.retries.get()'''
)

a = replace_once(
    a,
    '''                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: error("Cannot create file")''',
    '''                val uri = try {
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
                } ?: error("Cannot create file")'''
)

a = replace_once(
    a,
    "                val actualName = contentResolver.query(",
    "                var actualName = contentResolver.query("
)

a = replace_once(
    a,
    '''                val publish = ContentValues().apply {

                    put(
                        MediaStore.Downloads.IS_PENDING,
                        0
                    )
                }

                if (
                    contentResolver.update(
                        uri,
                        publish,
                        null,
                        null
                    ) != 1
                ) {
                    error("Cannot publish file")
                }''',
    '''                val publish = ContentValues().apply {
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
                }'''
)

a = replace_once(
    a,
    '''                    workers.text =
                        "Workers used: ${result.workers}"''',
    '''                    workers.text =
                        "Workers used: ${result.workers} | Retries: ${task.retries.get()}"'''
)

a = replace_once(
    a,
    '''                        "\\nMode: " +
                        task.mode''',
    '''                        "\\nRetries: " +
                        task.retries.get() +
                        "\\nMode: " +
                        task.mode'''
)

activity.write_text(a)
print("MainActivity V0.3 patches applied")
PY

cat > "$TEST/FluxEngineV3Test.kt" <<'EOF'
package com.flux.engine

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FluxEngineV3Test {

    private val largeData = ByteArray(
        18 * 1024 * 1024 + 517
    ) { index ->
        ((index * 29 + index / 509) % 251).toByte()
    }

    private fun sha256(bytes: ByteArray): ByteArray {
        return MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
    }

    @Test
    fun chunkRetryRecoversPartialProgressWithoutCorruption() {

        val server = MockWebServer()
        val droppedOnce = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val header = request.getHeader("Range")
                    ?: return MockResponse().setResponseCode(400)

                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(header)
                    ?: return MockResponse().setResponseCode(400)

                val start = match.groupValues[1].toInt()
                val end = minOf(match.groupValues[2].toInt(), largeData.lastIndex)

                if (start > 262144 && droppedOnce.compareAndSet(0, 1)) {
                    val half = maxOf(1024, (end - start + 1) / 2)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Type", "application/octet-stream")
                        .setHeader("ETag", "\"v3-fixture\"")
                        .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                        .setBody(Buffer().write(largeData, start, half))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setHeader("ETag", "\"v3-fixture\"")
                    .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                    .setBody(Buffer().write(largeData, start, end - start + 1))
            }
        }

        server.start()

        val file = File.createTempFile("flux-v3-retry", ".bin")
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            val engine = FluxEngine(client)
            val request = Request.Builder()
                .url(server.url("/large.bin"))
                .build()

            val result = RandomAccessFile(file, "rw").use { dest ->
                engine.download(request, 0) { _, _ ->
                    dest.setLength(0)
                    dest.channel
                }
            }

            val actual = file.readBytes()

            assertEquals(largeData.size.toLong(), result.bytes)
            assertEquals(largeData.size.toLong(), engine.downloaded.get())
            assertTrue(engine.retries.get() >= 1)
            assertArrayEquals(sha256(largeData), sha256(actual))
        } finally {
            file.delete()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test(expected = IOException::class)
    fun repeatedChunkFailuresAbortCleanly() {

        val server = MockWebServer()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val header = request.getHeader("Range") ?: ""
                val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(header)
                    ?: return MockResponse().setResponseCode(400)

                val start = match.groupValues[1].toInt()
                val end = minOf(match.groupValues[2].toInt(), largeData.lastIndex)

                if (start > 0) {
                    return MockResponse().setResponseCode(503)
                }

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setHeader("ETag", "\"v3-fail\"")
                    .setHeader("Content-Range", "bytes $start-$end/${largeData.size}")
                    .setBody(Buffer().write(largeData, start, end - start + 1))
            }
        }

        server.start()

        val file = File.createTempFile("flux-v3-fail", ".bin")
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        try {
            val engine = FluxEngine(client)
            val request = Request.Builder()
                .url(server.url("/fail.bin"))
                .build()

            RandomAccessFile(file, "rw").use { dest ->
                engine.download(request, 4) { _, _ ->
                    dest.setLength(0)
                    dest.channel
                }
            }
        } finally {
            file.delete()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
EOF

test -s "$SRC/FluxEngine.kt"
test -s "$TEST/FluxEngineV3Test.kt"
grep -Fq "versionName '0.3.0'" app/build.gradle
grep -Fq "applicationId 'com.flux.engine.adaptive'" app/build.gradle
grep -Fq "fallbackName" "$SRC/MainActivity.kt"
grep -Fq "ChunkTask" "$SRC/FluxEngine.kt"

echo "========================================"
echo "FLUX ENGINE V0.3 READY"
echo "Work-stealing chunk queue: Generated"
echo "Per-chunk partial retry: Generated"
echo "HTTP/2 stream cap: Generated"
echo "MediaStore unique fallback: Generated"
echo "========================================"
