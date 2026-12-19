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
