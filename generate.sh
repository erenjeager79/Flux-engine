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
# ============================================================
# FLUX ENGINE V0.4 - ADAPTIVE PERFORMANCE CORE
# ============================================================

set -euo pipefail

echo "Applying FLUX Engine V0.4"

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/MainActivity.kt"

sed -i \
    -e 's/versionCode 4$/versionCode 5/' \
    -e "s/versionName '0.3.0'/versionName '0.4.0'/" \
    -e "s/applicationId 'com.flux.engine.adaptive'/applicationId 'com.flux.engine.performance'/" \
    app/build.gradle

sed -i \
    's/android:label="FLUX Adaptive"/android:label="FLUX Performance"/' \
    app/src/main/AndroidManifest.xml

cat > "$SRC/FluxCore.kt" <<'EOF'
package com.flux.engine

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Protocol
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FluxController {

    companion object {
        private val ids = AtomicLong(0)
    }

    val generation = ids.incrementAndGet()

    private val state = AtomicInteger(0)

    fun cancel(): Boolean =
        state.compareAndSet(0, 1)

    fun cancelled(): Boolean =
        state.get() == 1

    fun check() {
        if (cancelled()) {
            throw CancellationException("Cancelled")
        }
    }

    fun beginPublish() {
        if (!state.compareAndSet(0, 2)) {
            throw CancellationException(
                "Publication cancelled"
            )
        }
    }

    fun finish() {
        state.set(3)
    }
}

object FluxBuffers {

    private const val SIZE = 131072

    private val available =
        ArrayBlockingQueue<ByteArray>(20)

    fun acquire(): ByteArray {
        return available.poll() ?: ByteArray(SIZE)
    }

    fun release(buffer: ByteArray) {
        if (buffer.size == SIZE) {
            available.offer(buffer)
        }
    }
}

object FluxRetry {

    fun delay(
        value: String?,
        attempt: Int,
        now: Long = System.currentTimeMillis()
    ): Long {

        if (!value.isNullOrBlank()) {

            val seconds = value.trim().toLongOrNull()

            if (seconds != null && seconds >= 0) {

                if (seconds > 120L) {
                    throw IOException(
                        "Server requested retry after $seconds seconds"
                    )
                }

                return seconds * 1000L
            }

            val date = runCatching {

                val parser = SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz",
                    Locale.US
                )

                parser.timeZone =
                    TimeZone.getTimeZone("GMT")

                parser.isLenient = false

                parser.parse(value)?.time

            }.getOrNull()

            if (date != null) {

                val delay =
                    (date - now).coerceAtLeast(0L)

                if (delay > 120000L) {
                    throw IOException(
                        "Server requested a long retry delay"
                    )
                }

                return delay
            }
        }

        val base =
            400L * (1L shl attempt.coerceIn(0, 4))

        return base + java.util.concurrent
            .ThreadLocalRandom.current()
            .nextLong(200L)
    }
}

class FluxHttpException(
    val status: Int,
    val retryAfter: String?
) : IOException("HTTP $status")

class FluxStorageException(
    cause: IOException
) : IOException(
    cause.message ?: "Storage write failed",
    cause
)

class FluxTransportStats : EventListener() {

    val connections = AtomicInteger(0)
    val acquisitions = AtomicInteger(0)

    private val seen =
        Collections.synchronizedSet(
            Collections.newSetFromMap(
                IdentityHashMap<Connection, Boolean>()
            )
        )

    @Volatile
    var protocol = "--"

    @Volatile
    var firstHeadersMs = -1L

    private val started = System.nanoTime()

    override fun connectStart(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy
    ) {
        connections.incrementAndGet()
    }

    override fun connectionAcquired(
        call: Call,
        connection: Connection
    ) {

        acquisitions.incrementAndGet()

        seen.add(connection)

        protocol = connection.protocol().toString()
    }

    override fun responseHeadersStart(call: Call) {

        if (firstHeadersMs < 0) {

            synchronized(this) {

                if (firstHeadersMs < 0) {
                    firstHeadersMs =
                        (System.nanoTime() - started) /
                        1_000_000L
                }
            }
        }
    }

    fun report(): String {

        val reused =
            (acquisitions.get() - seen.size)
                .coerceAtLeast(0)

        return "Protocol: $protocol" +
            "\nConnections observed: ${seen.size}" +
            "\nConnection attempts: ${connections.get()}" +
            "\nReused acquisitions: $reused" +
            "\nFirst headers: $firstHeadersMs ms"
    }
}

class FluxLease(
    val id: Long,
    val owner: Int,
    var cursor: Long,
    var end: Long,
    var attempts: Int = 0
) {
    var rate = 0.0
    var lastTime = System.nanoTime()
    var sampledBytes = 0L

    val remaining: Long
        get() = end - cursor
}

class FluxScheduler(
    start: Long,
    private val endExclusive: Long,
    initialWorkers: Int,
    private val maximum: Int,
    private val adaptive: Boolean
) {

    private val gate = Object()

    private val active =
        mutableMapOf<Int, FluxLease>()

    private val pending =
        ArrayDeque<FluxLease>()

    private var nextId = 0L
    private var cursor = start

    private var stopped = false

    private var target = initialWorkers
    private var peak = initialWorkers

    private var lastTune = System.nanoTime()
    private var lastBytes = 0L
    private var previousRate = 0.0
    private var smoothed = 0.0

    private var retryUntil = 0L

    private var fixedPlan = false

    private var chunk = when {

        endExclusive - start >= 128L * 1024 * 1024 ->
            4L * 1024 * 1024

        else -> 2L * 1024 * 1024
    }

    val splits = AtomicInteger(0)

    init {

        require(start >= 0)
        require(endExclusive > start)
        require(initialWorkers in 1..maximum)
        require(maximum <= 16)

        if (
            endExclusive - start <=
            maximum * 4L * 1024 * 1024
        ) {

            fixedPlan =
                endExclusive - start < 8L * 1024 * 1024

            FluxSplitter.split(
                start,
                endExclusive,
                maximum
            ).forEach { range ->

                pending.addLast(
                    FluxLease(
                        ++nextId,
                        -1,
                        range.start,
                        range.endExclusive
                    )
                )
            }

            cursor = endExclusive
        }
    }

    fun workerTarget(): Int =
        synchronized(gate) { target }

    fun peakTarget(): Int =
        synchronized(gate) { peak }

    fun stop() {
        synchronized(gate) {
            stopped = true
            gate.notifyAll()
        }
    }

    fun wake() {
        synchronized(gate) {
            gate.notifyAll()
        }
    }

    fun backoff(durationMs: Long) {

        synchronized(gate) {

            retryUntil = maxOf(
                retryUntil,
                System.nanoTime() +
                    durationMs * 1_000_000L
            )

            if (adaptive && target > 2) {
                target = maxOf(2, target / 2)
            }

            lastTune = System.nanoTime()

            gate.notifyAll()
        }
    }

    fun awaitPermission() {

        synchronized(gate) {

            while (!stopped) {

                val left =
                    retryUntil - System.nanoTime()

                if (left <= 0) return

                gate.wait(
                    (left / 1_000_000L)
                        .coerceAtLeast(1L)
                )
            }

            throw CancellationException(
                "Scheduler stopped"
            )
        }
    }

    fun acquire(worker: Int): FluxLease? {

        synchronized(gate) {

            while (!stopped) {

                if (
                    pending.isEmpty() &&
                    cursor >= endExclusive &&
                    active.isEmpty()
                ) {
                    return null
                }

                val wait = retryUntil - System.nanoTime()

                if (wait > 0L) {

                    gate.wait(
                        (wait / 1_000_000L)
                            .coerceAtLeast(1L)
                    )

                    continue
                }

                if (worker >= target) {

                    gate.wait()
                    continue
                }

                val queued = pending.pollFirst()

                if (queued != null) {

                    val lease = FluxLease(
                        queued.id,
                        worker,
                        queued.cursor,
                        queued.end,
                        queued.attempts
                    )

                    active[worker] = lease
                    return lease
                }

                if (cursor < endExclusive) {

                    val length = minOf(
                        chunk,
                        endExclusive - cursor
                    )

                    val lease = FluxLease(
                        ++nextId,
                        worker,
                        cursor,
                        cursor + length
                    )

                    cursor += length

                    active[worker] = lease

                    return lease
                }

                if (!fixedPlan) {

                    val candidate = active.values
                        .filter {
                            it.remaining >=
                                2L * 1024 * 1024 &&
                            it.attempts == 0
                        }
                        .maxByOrNull {

                            if (it.rate > 0.0) {
                                it.remaining /
                                    it.rate.coerceAtLeast(1.0)
                            } else {
                                it.remaining / 1_000_000.0
                            }
                        }

                    if (candidate != null) {

                        val oldEnd = candidate.end

                        val midpoint =
                            candidate.cursor +
                            candidate.remaining / 2

                        candidate.end = midpoint

                        val lease = FluxLease(
                            ++nextId,
                            worker,
                            midpoint,
                            oldEnd
                        )

                        active[worker] = lease

                        splits.incrementAndGet()

                        return lease
                    }
                }

                gate.wait()
            }

            return null
        }
    }

    fun bounds(lease: FluxLease): Pair<Long, Long> {

        synchronized(gate) {

            if (
                stopped ||
                active[lease.owner] !== lease
            ) {
                throw CancellationException(
                    "Stale range ownership"
                )
            }

            return lease.cursor to lease.end
        }
    }

    fun reserve(
        lease: FluxLease,
        requested: Int
    ): Pair<Long, Int> {

        synchronized(gate) {

            if (
                stopped ||
                active[lease.owner] !== lease
            ) {
                throw CancellationException(
                    "Stale range ownership"
                )
            }

            val amount = minOf(
                requested.toLong(),
                lease.remaining
            ).toInt()

            val position = lease.cursor

            lease.cursor += amount

            return position to amount
        }
    }

    fun committed(
        lease: FluxLease,
        amount: Int,
        totalBytes: Long
    ) {

        synchronized(gate) {

            if (stopped) return

            lease.sampledBytes += amount

            val now = System.nanoTime()

            val interval = now - lease.lastTime

            if (interval >= 400_000_000L) {

                val measured =
                    lease.sampledBytes *
                    1_000_000_000.0 / interval

                lease.rate = if (lease.rate == 0.0) {
                    measured
                } else {
                    lease.rate * 0.65 +
                    measured * 0.35
                }

                lease.lastTime = now
                lease.sampledBytes = 0L
            }

            if (!adaptive) return

            val elapsed = now - lastTune

            if (elapsed < 2_000_000_000L) return

            val rate =
                (totalBytes - lastBytes)
                    .coerceAtLeast(0L) *
                    1_000_000_000.0 / elapsed

            smoothed = if (smoothed <= 0.0) {
                rate
            } else {
                smoothed * 0.6 + rate * 0.4
            }

            if (previousRate > 0.0) {

                if (
                    smoothed >= previousRate * 1.07 &&
                    target < maximum &&
                    cursor < endExclusive
                ) {
                    target++
                } else if (
                    smoothed < previousRate * 0.76 &&
                    target > 2
                ) {
                    target--
                }
            } else if (
                target < maximum &&
                cursor < endExclusive
            ) {
                target++
            }

            peak = maxOf(peak, target)

            chunk = (
                smoothed /
                target.coerceAtLeast(1) *
                2.0
            ).toLong().coerceIn(
                1024L * 1024,
                8L * 1024 * 1024
            )

            previousRate = smoothed
            lastBytes = totalBytes
            lastTune = now

            gate.notifyAll()
        }
    }

    fun complete(lease: FluxLease) {

        synchronized(gate) {

            if (stopped) {
                throw CancellationException(
                    "Scheduler stopped"
                )
            }

            check(active[lease.owner] === lease)

            check(lease.cursor == lease.end) {
                "Range coverage incomplete"
            }

            active.remove(lease.owner)

            gate.notifyAll()
        }
    }
}
EOF

cat > "$SRC/FluxLearning.kt" <<'EOF'
package com.flux.engine

import android.content.Context
import java.security.MessageDigest

class FluxLearning(context: Context) {

    private val preferences =
        context.getSharedPreferences(
            "flux_performance_v4",
            Context.MODE_PRIVATE
        )

    private fun key(
        host: String,
        transport: Int
    ): String {

        val value = "$host|$transport"

        return MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
    }

    fun recommendation(
        host: String,
        transport: Int
    ): Int {

        val prefix = key(host, transport)

        val timestamp =
            preferences.getLong("$prefix.time", 0L)

        val count =
            preferences.getInt("$prefix.count", 0)

        if (
            count < 3 ||
            System.currentTimeMillis() - timestamp >
            7L * 24 * 60 * 60 * 1000
        ) {
            return 4
        }

        return preferences.getInt(
            "$prefix.workers",
            4
        ).coerceIn(2, 8)
    }

    @Synchronized
    fun record(
        host: String,
        transport: Int,
        workers: Int,
        bytes: Long,
        speed: Double,
        retries: Int
    ) {

        if (
            bytes < 8_000_000L ||
            workers < 2 ||
            speed <= 0.0
        ) return

        val prefix = key(host, transport)

        val count =
            preferences.getInt("$prefix.count", 0)

        val oldSpeed =
            preferences.getFloat(
                "$prefix.speed",
                0f
            ).toDouble()

        val oldWorkers =
            preferences.getInt(
                "$prefix.workers",
                4
            )

        val selected = when {

            retries >= 2 ->
                maxOf(2, workers / 2)

            oldSpeed <= 0.0 ||
                speed > oldSpeed * 1.05 ->
                workers

            else -> oldWorkers
        }

        val average = if (oldSpeed == 0.0) {
            speed
        } else {
            oldSpeed * 0.75 + speed * 0.25
        }

        preferences.edit()
            .putInt(
                "$prefix.count",
                (count + 1).coerceAtMost(1000)
            )
            .putInt(
                "$prefix.workers",
                selected.coerceIn(2, 8)
            )
            .putFloat(
                "$prefix.speed",
                average.toFloat()
            )
            .putLong(
                "$prefix.time",
                System.currentTimeMillis()
            )
            .apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
    }
}
EOF

echo "V0.4 controller and scheduler generated"
# ============================================================
# FLUX ENGINE V0.4 - TRANSFER CORE
# ============================================================

python3 <<'PY'
from pathlib import Path

path = Path("app/src/main/java/com/flux/engine/FluxEngine.kt")
s = path.read_text()

def one(old, new):
    global s
    if s.count(old) != 1:
        raise RuntimeError(
            "V0.4 engine patch mismatch: " + repr(old[:80])
        )
    s = s.replace(old, new, 1)

one(
    """class FluxEngine(
    private val client: OkHttpClient
) {""",
    """class FluxEngine(
    private val client: OkHttpClient,
    private val learnedWorkers: Int = 4
) {

    val controller = FluxController()

    val tailSplits = AtomicInteger(0)

    @Volatile
    private var scheduler: FluxScheduler? = null

    private val startedOnce = AtomicBoolean(false)

    fun beginPublish() {
        controller.beginPublish()
    }

    fun finish() {
        controller.finish()
    }"""
)

one(
    """    fun cancel() {
        cancelled.set(true)

        synchronized(lock) {
            calls.forEach { it.cancel() }
        }
    }""",
    """    fun cancel() {

        if (!controller.cancel()) return

        cancelled.set(true)

        scheduler?.stop()

        val current = synchronized(lock) {
            calls.toList()
        }

        current.forEach { it.cancel() }
    }"""
)

one(
    """    private fun stopGroup() {
        synchronized(lock) {
            abortGroup = true
            calls.forEach { it.cancel() }
        }
    }""",
    """    private fun stopGroup() {

        val current = synchronized(lock) {
            abortGroup = true
            calls.toList()
        }

        current.forEach { it.cancel() }
    }"""
)

one(
    """        val buffer = ByteArray(BUFFER)

        var received = 0L

        body.byteStream().use { source ->""",
    """        val buffer = FluxBuffers.acquire()

        var received = 0L

        try {

        body.byteStream().use { source ->"""
)

one(
    """        checkRunning()

        return received
    }

    private fun singleResponse""",
    """        checkRunning()

        return received

        } finally {
            FluxBuffers.release(buffer)
        }
    }

    private fun singleResponse"""
)

start = s.index("    private fun buildChunks(")
end = s.index("    fun download(", start)

replacement = r'''
    private fun transferLease(
        request: Request,
        lease: FluxLease,
        size: Long,
        etag: String,
        channel: FileChannel,
        schedule: FluxScheduler,
        buffer: ByteArray
    ) {

        checkRunning()

        val bounds = schedule.bounds(lease)

        val start = bounds.first
        val end = bounds.second

        if (start >= end) return

        val rangeRequest = request.newBuilder()
            .header(
                "Range",
                "bytes=$start-${end - 1}"
            )
            .header("If-Range", etag)
            .build()

        execute(rangeRequest) { response ->

            when (response.code) {

                200, 416 ->
                    throw RangeRejected(
                        "Resource or range changed"
                    )

                206 -> Unit

                else ->
                    throw FluxHttpException(
                        response.code,
                        response.header("Retry-After")
                    )
            }

            validateType(response)

            if (response.request.url != request.url) {
                throw RangeRejected(
                    "Worker URL changed"
                )
            }

            if (response.header("ETag") != etag) {
                throw RangeRejected(
                    "Resource validator changed"
                )
            }

            val range = parseRange(response)
                ?: throw RangeRejected(
                    "Invalid Content-Range"
                )

            if (
                range.first != start ||
                range.second != end - 1 ||
                range.third != size
            ) {
                throw RangeRejected(
                    "Unexpected range boundaries"
                )
            }

            val body = response.body
                ?: throw IOException(
                    "Missing response body"
                )

            val declared = body.contentLength()

            if (
                declared >= 0 &&
                declared != end - start
            ) {
                throw java.io.EOFException(
                    "Incorrect response length"
                )
            }

            body.byteStream().use { source ->

                while (true) {

                    checkRunning()

                    val current = schedule.bounds(lease)

                    val remaining =
                        current.second - current.first

                    if (remaining <= 0L) break

                    val wanted = minOf(
                        remaining,
                        buffer.size.toLong()
                    ).toInt()

                    val count = source.read(
                        buffer,
                        0,
                        wanted
                    )

                    if (count == -1) {
                        throw java.io.EOFException(
                            "Incomplete range response"
                        )
                    }

                    if (count == 0) continue

                    val reservation =
                        schedule.reserve(lease, count)

                    val amount = reservation.second

                    if (amount <= 0) break

                    try {

                        write(
                            channel,
                            buffer,
                            amount,
                            reservation.first
                        )

                    } catch (e: IOException) {
                        throw FluxStorageException(e)
                    }

                    val successful =
                        downloaded.addAndGet(
                            amount.toLong()
                        )

                    schedule.committed(
                        lease,
                        amount,
                        successful
                    )

                    workerLimit = schedule.workerTarget()

                    tailSplits.set(
                        schedule.splits.get()
                    )

                    if (amount < count) break
                }
            }
        }
    }

    private fun retryable(e: IOException): Boolean {

        if (
            e is RangeRejected ||
            e is FluxStorageException ||
            e is StorageWriteException
        ) return false

        if (e is FluxHttpException) {
            return e.status in setOf(
                408, 429, 500, 502, 503, 504
            )
        }

        if (
            e is javax.net.ssl.SSLHandshakeException ||
            e is javax.net.ssl.SSLPeerUnverifiedException
        ) return false

        return true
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

        val schedule = FluxScheduler(
            firstLength,
            size,
            initialWorkers,
            maxWorkers,
            adaptive
        )

        scheduler = schedule

        if (isCancelled()) {
            schedule.stop()
            checkRunning()
        }

        val failure =
            java.util.concurrent.atomic.AtomicReference<Throwable?>(
                null
            )

        val pool = Executors.newFixedThreadPool(
            maxWorkers
        )

        val futures =
            mutableListOf<java.util.concurrent.Future<Unit>>()

        try {

            for (worker in 0 until maxWorkers) {

                val future = pool.submit(Callable<Unit> {

                    val buffer = FluxBuffers.acquire()

                    try {

                        while (true) {

                            checkRunning()

                            if (failure.get() != null) break

                            val lease =
                                schedule.acquire(worker)
                                    ?: break

                            while (true) {

                                checkRunning()

                                schedule.awaitPermission()

                                try {

                                    transferLease(
                                        request,
                                        lease,
                                        size,
                                        etag,
                                        channel,
                                        schedule,
                                        buffer
                                    )

                                    schedule.complete(lease)

                                    break

                                } catch (e: IOException) {

                                    checkRunning()

                                    if (failure.get() != null) {
                                        return@Callable Unit
                                    }

                                    if (
                                        !retryable(e) ||
                                        lease.attempts >=
                                            MAX_CHUNK_RETRIES
                                    ) {
                                        throw e
                                    }

                                    val delay = FluxRetry.delay(
                                        (e as? FluxHttpException)
                                            ?.retryAfter,
                                        lease.attempts
                                    )

                                    lease.attempts++

                                    retries.incrementAndGet()

                                    mode =
                                        "Recovery: retry ${lease.attempts}"

                                    schedule.backoff(delay)
                                }
                            }

                            mode = if (adaptive) {
                                "Adaptive: ${schedule.workerTarget()} workers"
                            } else {
                                "Parallel: ${schedule.workerTarget()} workers"
                            }
                        }

                    } catch (t: Throwable) {

                        if (
                            failure.compareAndSet(
                                null,
                                t
                            )
                        ) {
                            schedule.stop()
                            stopGroup()
                        }

                    } finally {
                        FluxBuffers.release(buffer)
                    }

                    Unit
                })

                futures.add(future)
            }

            futures.forEach { it.get() }

            checkRunning()

            failure.get()?.let { throw it }

            if (downloaded.get() != size) {
                throw IOException(
                    "Incomplete range coverage"
                )
            }

            tailSplits.set(schedule.splits.get())

            return schedule.peakTarget()

        } finally {

            schedule.stop()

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

            scheduler = null

            if (interrupted) {

                Thread.currentThread().interrupt()

                throw CancellationException(
                    "Interrupted"
                )
            }
        }
    }

    private fun waitRetry(delay: Long) {

        val deadline =
            System.nanoTime() + delay * 1_000_000L

        while (true) {

            checkRunning()

            val left = deadline - System.nanoTime()

            if (left <= 0) return

            Thread.sleep(
                minOf(
                    50L,
                    (left / 1_000_000L)
                        .coerceAtLeast(1L)
                )
            )
        }
    }

    private fun <T> withHttpRetry(
        operation: () -> T
    ): T {

        var attempt = 0

        while (true) {

            checkRunning()

            try {
                return operation()
            } catch (e: FluxHttpException) {

                if (!retryable(e) || attempt >= 3) {
                    throw e
                }

                val delay = FluxRetry.delay(
                    e.retryAfter,
                    attempt
                )

                retries.incrementAndGet()

                mode = "Server retry: ${attempt + 1}"

                attempt++

                waitRetry(delay)
            }
        }
    }

'''

s = s[:start] + replacement + s[end:]

one(
    """        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))""",
    """        require(requestedWorkers in setOf(0, 1, 2, 4, 8, 16))

        check(startedOnce.compareAndSet(false, true)) {
            "Engine generation already used"
        }"""
)

one(
    """        return execute(request) { response ->
            singleResponse(response, open, reason)
        }""",
    """        return withHttpRetry {
            execute(request) { response ->
                singleResponse(response, open, reason)
            }
        }"""
)

one(
    """    private fun httpError(response: Response): Nothing {

        val host""",
    """    private fun httpError(response: Response): Nothing {

        if (
            response.code in setOf(
                408, 429, 500, 502, 503, 504
            )
        ) {
            throw FluxHttpException(
                response.code,
                response.header("Retry-After")
            )
        }

        val host"""
)

one(
    """        val immediate = execute<FluxResult?>(probe) { response ->""",
    """        val immediate = withHttpRetry {
            execute<FluxResult?>(probe) { response ->"""
)

one(
    """        if (immediate != null) return immediate""",
    """        }

        if (immediate != null) return immediate"""
)

one(
    """                val autoCap = if (isH2 || size < 16_000_000L) 4L else 8L
                maxWorkers = minOf(autoCap, available).toInt()
                initialWorkers = minOf(4, maxWorkers)""",
    """                val autoCap = when {
                    size < 16_000_000L -> 4L
                    isH2 -> 6L
                    else -> 8L
                }

                maxWorkers = minOf(
                    autoCap,
                    available
                ).toInt()

                initialWorkers = minOf(
                    learnedWorkers.coerceIn(2, 8),
                    maxWorkers
                )"""
)

one(
    """                isAdaptive && maxWorkers > initialWorkers""",
    """                isAdaptive"""
)

one(
    """            retries.set(0)
            generation++""",
    """            generation++"""
)

path.write_text(s)

print("V0.4 adaptive engine integrated")
PY

echo "V0.4 transfer engine generated"
# ============================================================
# FLUX ENGINE V0.4 - ANDROID PERFORMANCE INTEGRATION
# ============================================================

python3 <<'PY'
from pathlib import Path

root = Path("app/src/main/java/com/flux/engine")

activity = root / "MainActivity.kt"
guard = root / "FluxGuard.kt"

a = activity.read_text()
g = guard.read_text()

def one(text, old, new):
    if text.count(old) != 1:
        raise RuntimeError(
            "V0.4 patch mismatch: " +
            repr(old[:90]) +
            " matches=" +
            str(text.count(old))
        )
    return text.replace(old, new, 1)

g = one(
    g,
    """        expectedHash: String,
        cancelled: () -> Boolean""",
    """        expectedHash: String,
        output: java.io.OutputStream? = null,
        cancelled: () -> Boolean"""
)

g = one(
    g,
    """            digest.update(buffer, 0, count)""",
    """            output?.write(buffer, 0, count)

            digest.update(buffer, 0, count)"""
)

guard.write_text(g)

a = one(
    a,
    "ADAPTIVE ENGINE  •  V0.3.0",
    "PERFORMANCE CORE  •  V0.4.0"
)

a = one(
    a,
    """    private val handler = Handler(Looper.getMainLooper())""",
    """    private val h1Client by lazy {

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

    private val learning by lazy {
        FluxLearning(applicationContext)
    }

    private lateinit var transport: Spinner
    private lateinit var clearLearning: Button

    private val handler = Handler(Looper.getMainLooper())"""
)

a = one(
    a,
    """        root.addView(selector, -1, dp(52))""",
    """        root.addView(selector, -1, dp(52))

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
                "Auto — HTTP/2 or HTTP/1.1",
                "HTTP/1.1 — Multi-socket pool"
            )
        )

        transportAdapter.setDropDownViewResource(
            android.R.layout.simple_spinner_dropdown_item
        )

        transport.adapter = transportAdapter

        root.addView(transport, -1, dp(52))"""
)

a = one(
    a,
    """        copyHash.isEnabled = false

        copyHash.setOnClickListener""",
    """        copyHash.isEnabled = false

        clearLearning = button(
            "Reset performance learning",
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

        copyHash.setOnClickListener"""
)

a = one(
    a,
    """        val task = FluxEngine(client)""",
    """        val transportMode =
            transport.selectedItemPosition
                .coerceAtLeast(0)

        val networkStats = FluxTransportStats()

        val selectedClient = if (
            transportMode == 1
        ) {
            h1Client
        } else {
            client
        }

        val transferClient =
            selectedClient.newBuilder()
                .eventListener(networkStats)
                .build()

        val learned = learning.recommendation(
            url.host,
            transportMode
        )

        val task = FluxEngine(
            transferClient,
            learned
        )"""
)

a = one(
    a,
    """        selector.isEnabled = false""",
    """        selector.isEnabled = false
        transport.isEnabled = false
        clearLearning.isEnabled = false"""
)

a = one(
    a,
    """                    selector.isEnabled = true""",
    """                    selector.isEnabled = true
                    transport.isEnabled = true
                    clearLearning.isEnabled = true"""
)

a = one(
    a,
    """            var pending: Uri? = null""",
    """            var stage: java.io.File? = null

            var stageOutput: FileOutputStream? = null

            var stageResponse: Response? = null

            var stageSize = -1L

            var stageStart = 0L

            var pending: Uri? = null"""
)

a = one(
    a,
    """            try {

                val result = task.download(
                    request,
                    selected,
                    ::openDestination
                )

                output?.close()
                output = null""",
    """            try {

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

                val stageFile =
                    java.io.File.createTempFile(
                        "flux_${task.controller.generation}_",
                        ".partial",
                        stageDirectory
                    )

                stage = stageFile

                val result = task.download(
                    request,
                    selected
                ) { response, expected ->

                    stageOutput?.close()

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

                    stageResponse = response

                    stageSize = expected

                    val stream =
                        FileOutputStream(stageFile, false)

                    stageOutput = stream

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
                                "\\nProtocol: $protocol" +
                                "\\nExpected bytes: $expected" +
                                "\\nLearned start: $learned workers" +
                                "\\nGeneration: ${task.controller.generation}"
                        }
                    }

                    stream.channel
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
                    ?: error("Cannot open publication stream")"""
)

start = a.index(
    """                val stored = contentResolver"""
)

end = a.index(
    """                val publish = ContentValues().apply {""",
    start
)

a = a[:start] + r'''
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

''' + a[end:]

a = one(
    a,
    """                pending = null

                val elapsed =""",
    """                pending = null

                task.finish()

                val elapsed ="""
)

a = one(
    a,
    """                val duration = String.format(""",
    """                if (selected == 0) {

                    learning.record(
                        url.host,
                        transportMode,
                        result.workers,
                        result.bytes,
                        finalSpeed,
                        task.retries.get()
                    )
                }

                val duration = String.format("""
)

a = one(
    a,
    r'''                        "\nEnd-to-end: " +
                        rate(finalSpeed)''',
    r'''                        "\nEnd-to-end: " +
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
                        "\n" + networkStats.report()'''
)

a = one(
    a,
    """            } finally {

                runOnUiThread {

                    handler.removeCallbacks(monitor)""",
    """            } finally {

                runCatching {
                    stageOutput?.close()
                }

                runCatching {
                    stage?.delete()
                }

                runOnUiThread {

                    handler.removeCallbacks(monitor)"""
)

a = one(
    a,
    """            engineMode.text = "Engine: " + task.mode""",
    """            engineMode.text =
                "Engine: " + task.mode +
                " | Splits: " +
                task.tailSplits.get()"""
)

a = one(
    a,
    """        cancel.setOnClickListener {

            engine?.cancel()

            cancel.isEnabled = false

            status.text = "Cancelling..."
        }""",
    """        cancel.setOnClickListener {

            val current = engine

            current?.cancel()

            cancel.isEnabled = false

            status.text = if (
                current?.isCancelled() == true
            ) {
                "Cancelling..."
            } else {
                "Finalizing publication..."
            }
        }"""
)

a = a.replace(
    "Workers used: ${result.workers}",
    "Peak target: ${result.workers}"
)

a = a.replace(
    "Performance — 8 workers",
    "Performance — up to 8 workers"
)

a = a.replace(
    "Maximum — 16 workers",
    "Maximum — up to 16 workers"
)

activity.write_text(a)

print("Android V0.4 integration complete")
PY

cat > "$TEST/FluxCoreTest.kt" <<'EOF'
package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

class FluxCoreTest {

    @Test
    fun controllerIdsAreUnique() {

        val first = FluxController()
        val second = FluxController()

        assertTrue(
            second.generation > first.generation
        )
    }

    @Test
    fun repeatedCancellationIsSafe() {

        val controller = FluxController()

        assertTrue(controller.cancel())
        assertFalse(controller.cancel())
        assertTrue(controller.cancelled())
    }

    @Test(expected = CancellationException::class)
    fun cancelledGenerationCannotPublish() {

        val controller = FluxController()

        controller.cancel()

        controller.beginPublish()
    }

    @Test
    fun publicationCannotBeCancelledHalfway() {

        val controller = FluxController()

        controller.beginPublish()

        assertFalse(controller.cancel())

        controller.finish()
    }

    @Test
    fun retryAfterSeconds() {

        assertEquals(
            5000L,
            FluxRetry.delay("5", 0)
        )
    }

    @Test
    fun retryAfterZero() {

        assertEquals(
            0L,
            FluxRetry.delay("0", 0)
        )
    }

    @Test
    fun retryAfterHttpDate() {

        val value = FluxRetry.delay(
            "Thu, 01 Jan 1970 00:00:10 GMT",
            0,
            0L
        )

        assertEquals(10000L, value)
    }

    @Test(expected = IOException::class)
    fun excessiveRetryDelayStopsTransfer() {

        FluxRetry.delay("900", 0)
    }

    @Test
    fun bufferPoolReturnsCorrectSize() {

        val buffer = FluxBuffers.acquire()

        assertEquals(131072, buffer.size)

        FluxBuffers.release(buffer)
    }

    @Test
    fun legalLiveSplitHasNoOverlap() {

        val scheduler = FluxScheduler(
            0L,
            12L * 1024 * 1024,
            4,
            4,
            false
        )

        val a = scheduler.acquire(0)!!
        val b = scheduler.acquire(1)!!
        val c = scheduler.acquire(2)!!
        val d = scheduler.acquire(3)!!

        val end = d.end

        scheduler.reserve(
            d,
            d.remaining.toInt()
        )

        scheduler.complete(d)

        val tail = scheduler.acquire(3)

        assertNotNull(tail)

        val ranges = listOf(
            a.cursor to a.end,
            b.cursor to b.end,
            c.cursor to c.end,
            tail!!.cursor to tail.end
        ).sortedBy { it.first }

        ranges.zipWithNext().forEach {

            assertEquals(
                it.first.second,
                it.second.first
            )
        }

        assertEquals(
            0L,
            ranges.first().first
        )

        assertEquals(
            9L * 1024 * 1024,
            ranges.last().second
        )

        assertEquals(
            12L * 1024 * 1024,
            end
        )

        assertEquals(
            1,
            scheduler.splits.get()
        )

        scheduler.stop()
    }

    @Test
    fun reservationCannotExceedRange() {

        val scheduler = FluxScheduler(
            0L,
            1000L,
            1,
            1,
            false
        )

        val lease = scheduler.acquire(0)!!

        val result = scheduler.reserve(
            lease,
            5000
        )

        assertEquals(1000, result.second)
        assertEquals(1000L, lease.cursor)

        scheduler.complete(lease)

        assertTrue(
            scheduler.acquire(0) == null
        )
    }

    @Test(expected = CancellationException::class)
    fun staleLeaseCannotWrite() {

        val scheduler = FluxScheduler(
            0L,
            1024L,
            1,
            1,
            false
        )

        val lease = scheduler.acquire(0)!!

        scheduler.stop()

        scheduler.reserve(lease, 10)
    }

    @Test
    fun stagingCopyMatchesOriginal() {

        val bytes = ByteArray(
            1048576 + 329
        ) { index ->
            (index % 251).toByte()
        }

        val destination = ByteArrayOutputStream()

        val result = FluxGuard.verify(
            ByteArrayInputStream(bytes),
            "fixture.bin",
            bytes.size.toLong(),
            "",
            destination
        ) { false }

        assertEquals(
            bytes.size.toLong(),
            result.bytes
        )

        org.junit.Assert.assertArrayEquals(
            bytes,
            destination.toByteArray()
        )

        assertEquals(
            64,
            result.sha256.length
        )
    }
}
EOF

# Ensure old worker-count tests do not depend on
# HTTP request count for dynamically segmented downloads.

python3 <<'PY'
from pathlib import Path

p = Path(
    "app/src/test/java/com/flux/engine/FluxEngineTest.kt"
)

s = p.read_text()

old = """                assertEquals(
                    result.workers,
                    segmentRequests.get()
                )"""

new = """                assertTrue(
                    segmentRequests.get() >= result.workers
                )"""

if old not in s:
    raise RuntimeError(
        "Original engine request-count test missing"
    )

s = s.replace(old, new, 1)

p.write_text(s)
PY

test -s "$SRC/FluxCore.kt"
test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxLearning.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/MainActivity.kt"
test -s "$TEST/FluxCoreTest.kt"

grep -Fq "versionName '0.4.0'" app/build.gradle

grep -Fq \
    "applicationId 'com.flux.engine.performance'" \
    app/build.gradle

grep -Fq \
    "FluxScheduler" \
    "$SRC/FluxEngine.kt"

grep -Fq \
    "HTTP_1_1" \
    "$SRC/MainActivity.kt"

grep -Fq \
    "task.beginPublish()" \
    "$SRC/MainActivity.kt"

grep -Fq \
    "transfer-stage" \
    "$SRC/MainActivity.kt"

echo "========================================"
echo "FLUX PERFORMANCE CORE V0.4"
echo "Adaptive scheduler generated"
echo "Live tail splitting generated"
echo "Transport selector generated"
echo "Private staging generated"
echo "SHA-256 publication copy generated"
echo "Per-host learning generated"
echo "Automated tests generated"
echo "Awaiting compilation and test execution"
echo "========================================"

find app/src -type f
# ============================================================
# FLUX ENGINE V0.5 - INTELLIGENT TRANSPORT
# ============================================================

set -euo pipefail

echo "Applying FLUX V0.5 Intelligent Acceleration"

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/FluxCore.kt"
test -s "$SRC/FluxLearning.kt"
test -s "$SRC/MainActivity.kt"

sed -i \
    -e 's/versionCode 5$/versionCode 6/' \
    -e "s/versionName '0.4.0'/versionName '0.5.0'/" \
    -e "s/applicationId 'com.flux.engine.performance'/applicationId 'com.flux.engine.intelligent'/" \
    app/build.gradle

sed -i \
    's/android:label="FLUX Performance"/android:label="FLUX Intelligent"/' \
    app/src/main/AndroidManifest.xml

sed -i \
    '/<uses-permission android:name="android.permission.INTERNET"\/>/a\    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>' \
    app/src/main/AndroidManifest.xml

cat > "$SRC/FluxIntelligence.kt" <<'EOF'
package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call

data class FluxDecision(
    val transport: Int,
    val workers: Int,
    val reason: String,
    val confidence: Int
)

data class FluxProfile(
    val transport: Int,
    val workers: Int,
    val speed: Double,
    val samples: Int,
    val failures: Int,
    val retries: Double
)

object FluxPolicy {

    fun score(profile: FluxProfile): Double {

        if (
            profile.speed <= 0.0 ||
            profile.samples <= 0
        ) {
            return 0.0
        }

        val success =
            (profile.samples + 2.0) /
            (profile.samples + profile.failures + 2.0)

        val retryPenalty =
            1.0 / (1.0 + profile.retries * 0.12)

        val confidence =
            0.75 + 0.25 *
            (profile.samples / 5.0)
                .coerceAtMost(1.0)

        return profile.speed *
            success *
            retryPenalty *
            confidence
    }

    fun choose(
        profiles: List<FluxProfile>,
        requestedTransport: Int,
        requestedWorkers: Int
    ): FluxDecision {

        val allowed = profiles.filter {

            val transportAllowed =
                requestedTransport == 0 ||
                requestedTransport == it.transport

            val workersAllowed =
                requestedWorkers == 0 ||
                requestedWorkers == it.workers

            transportAllowed &&
                workersAllowed &&
                it.samples >= 2 &&
                it.speed > 0.0
        }

        val selected =
            allowed.maxByOrNull { score(it) }

        if (selected != null) {

            val confidence =
                (
                    selected.samples * 100.0 /
                    (
                        selected.samples +
                        selected.failures + 3
                    )
                ).toInt().coerceIn(0, 100)

            return FluxDecision(
                selected.transport,
                if (requestedWorkers == 0) {
                    selected.workers.coerceIn(1, 8)
                } else {
                    requestedWorkers
                },
                "Measured host performance",
                confidence
            )
        }

        val transport = when (requestedTransport) {
            1 -> 1
            2 -> 2
            else -> 1
        }

        val workers = if (requestedWorkers == 0) {
            4
        } else {
            requestedWorkers
        }

        return FluxDecision(
            transport,
            workers,
            if (requestedTransport == 0) {
                "Cold start: HTTP/1.1 Balanced"
            } else {
                "Manual transport selection"
            },
            0
        )
    }
}

class FluxMetrics {

    private val started = System.nanoTime()

    val rangeRequests = AtomicInteger(0)
    val stalls = AtomicInteger(0)
    val rescued = AtomicInteger(0)

    val payloadBytes = AtomicLong(0L)

    val longestStall = AtomicLong(0L)

    private val half = AtomicLong(-1)
    private val eightyFive = AtomicLong(-1)
    private val ninetyFive = AtomicLong(-1)

    private val actualPeak = AtomicInteger(0)

    fun elapsed(): Long {
        return (System.nanoTime() - started) /
            1_000_000L
    }

    fun observeWorkers(count: Int) {

        while (true) {

            val old = actualPeak.get()

            if (old >= count) return

            if (
                actualPeak.compareAndSet(old, count)
            ) return
        }
    }

    fun progress(done: Long, total: Long) {

        if (total <= 0) return

        val fraction =
            done.toDouble() / total.toDouble()

        val now = elapsed()

        if (fraction >= 0.50) {
            half.compareAndSet(-1, now)
        }

        if (fraction >= 0.85) {
            eightyFive.compareAndSet(-1, now)
        }

        if (fraction >= 0.95) {
            ninetyFive.compareAndSet(-1, now)
        }
    }

    fun recordStall(duration: Long) {

        stalls.incrementAndGet()

        while (true) {

            val old = longestStall.get()

            if (old >= duration) return

            if (
                longestStall.compareAndSet(
                    old,
                    duration
                )
            ) return
        }
    }

    private fun duration(value: Long): String {

        return if (value < 0L) {
            "--"
        } else {
            "$value ms"
        }
    }

    fun report(
        usefulBytes: Long,
        transferMs: Long
    ): String {

        val p85 = eightyFive.get()
        val p95 = ninetyFive.get()

        val final15 = if (p85 >= 0) {
            (transferMs - p85).coerceAtLeast(0)
        } else {
            -1
        }

        val final5 = if (p95 >= 0) {
            (transferMs - p95).coerceAtLeast(0)
        } else {
            -1
        }

        val extra =
            (payloadBytes.get() - usefulBytes)
                .coerceAtLeast(0L)

        return "Peak active calls: ${actualPeak.get()}" +
            "\nRange requests: ${rangeRequests.get()}" +
            "\nPayload bytes read: ${payloadBytes.get()}" +
            "\nExcess payload read: $extra" +
            "\n50% reached: ${duration(half.get())}" +
            "\n85% reached: ${duration(p85)}" +
            "\n95% reached: ${duration(p95)}" +
            "\nFinal 15%: ${duration(final15)}" +
            "\nFinal 5%: ${duration(final5)}" +
            "\nDetected stalls: ${stalls.get()}" +
            "\nLongest stall: ${longestStall.get()} ms" +
            "\nWatchdog cancellations: ${rescued.get()}"
    }
}

class FluxWatchdog(
    private val metrics: FluxMetrics
) {

    private class Entry(
        val call: Call
    ) {
        @Volatile
        var lastProgress = System.nanoTime()

        @Volatile
        var closed = false

        @Volatile
        var cancelled = false
    }

    private val entries =
        ConcurrentHashMap<Call, Entry>()

    fun register(call: Call) {
        entries[call] = Entry(call)
    }

    fun progress(call: Call) {

        val entry = entries[call] ?: return

        synchronized(entry) {

            if (!entry.closed) {
                entry.lastProgress = System.nanoTime()
            }
        }
    }

    fun remove(call: Call) {

        val entry = entries.remove(call) ?: return

        synchronized(entry) {
            entry.closed = true
        }
    }

    fun inspect(
        done: Long,
        total: Long
    ) {

        val now = System.nanoTime()

        val peersMoving = entries.values.any {
            !it.closed &&
                !it.cancelled &&
                now - it.lastProgress <
                1_500_000_000L
        }

        val tail =
            total > 0 &&
            done.toDouble() / total >= 0.85

        val threshold = when {
            tail && peersMoving -> 6000L
            tail -> 10000L
            peersMoving -> 9000L
            else -> 18000L
        }

        for (entry in entries.values) {

            synchronized(entry) {

                val age = (
                    now - entry.lastProgress
                ) / 1_000_000L

                if (
                    !entry.closed &&
                    !entry.cancelled &&
                    age >= threshold
                ) {

                    entry.cancelled = true

                    metrics.recordStall(age)

                    metrics.rescued.incrementAndGet()

                    entry.call.cancel()
                }
            }
        }
    }
}
EOF

cat > "$SRC/FluxLearning.kt" <<'EOF'
package com.flux.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.security.MessageDigest

class FluxLearning(
    private val context: Context
) {

    private val preferences =
        context.getSharedPreferences(
            "flux_intelligence_v5",
            Context.MODE_PRIVATE
        )

    private val lifetime =
        7L * 24 * 60 * 60 * 1000

    fun network(): String {

        return runCatching {

            val manager =
                context.getSystemService(
                    Context.CONNECTIVITY_SERVICE
                ) as ConnectivityManager

            val active = manager.activeNetwork

            val caps =
                manager.getNetworkCapabilities(active)

            when {

                caps == null -> "unknown"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_VPN
                ) -> "vpn"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                ) -> "wifi"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR
                ) -> "mobile"

                caps.hasTransport(
                    NetworkCapabilities.TRANSPORT_ETHERNET
                ) -> "ethernet"

                else -> "other"
            }

        }.getOrDefault("unknown")
    }

    private fun prefix(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): String {

        val value =
            "$host|$network|$transport|$workers"

        return MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") {
                "%02x".format(it.toInt() and 255)
            }
    }

    private fun read(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ): FluxProfile {

        val p = prefix(
            host,
            network,
            transport,
            workers
        )

        val timestamp =
            preferences.getLong("$p.time", 0L)

        if (
            timestamp <= 0L ||
            System.currentTimeMillis() - timestamp >
            lifetime
        ) {
            return FluxProfile(
                transport,
                workers,
                0.0,
                0,
                0,
                0.0
            )
        }

        return FluxProfile(
            transport,
            workers,
            preferences.getFloat(
                "$p.speed",
                0f
            ).toDouble(),
            preferences.getInt("$p.count", 0),
            preferences.getInt("$p.fail", 0),
            preferences.getFloat(
                "$p.retry",
                0f
            ).toDouble()
        )
    }

    fun decide(
        host: String,
        network: String,
        requestedTransport: Int,
        requestedWorkers: Int
    ): FluxDecision {

        val profiles = mutableListOf<FluxProfile>()

        for (transport in listOf(1, 2)) {

            for (workers in 1..16) {

                // Auto is limited to eight workers.
                if (
                    requestedWorkers == 0 &&
                    workers > 8
                ) continue

                profiles.add(
                    read(
                        host,
                        network,
                        transport,
                        workers
                    )
                )
            }
        }

        return FluxPolicy.choose(
            profiles,
            requestedTransport,
            requestedWorkers
        )
    }

    @Synchronized
    fun record(
        host: String,
        network: String,
        transport: Int,
        workers: Int,
        bytes: Long,
        speed: Double,
        retries: Int
    ) {

        if (
            bytes < 8_000_000L ||
            workers !in 1..16 ||
            speed <= 0.0
        ) return

        if (network != network()) return

        val old = read(
            host,
            network,
            transport,
            workers
        )

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        val alpha = when {
            old.samples == 0 -> 1.0
            old.samples < 4 -> 0.40
            else -> 0.22
        }

        val average =
            old.speed * (1.0 - alpha) +
            speed * alpha

        val retryAverage =
            old.retries * (1.0 - alpha) +
            retries * alpha

        preferences.edit()
            .putFloat(
                "$key.speed",
                average.toFloat()
            )
            .putFloat(
                "$key.retry",
                retryAverage.toFloat()
            )
            .putInt(
                "$key.count",
                (old.samples + 1)
                    .coerceAtMost(100)
            )
            .putInt(
                "$key.fail",
                (old.failures - 1)
                    .coerceAtLeast(0)
            )
            .putLong(
                "$key.time",
                System.currentTimeMillis()
            )
            .apply()
    }

    @Synchronized
    fun failure(
        host: String,
        network: String,
        transport: Int,
        workers: Int
    ) {

        if (workers !in 1..16) return

        val old = read(
            host,
            network,
            transport,
            workers
        )

        val key = prefix(
            host,
            network,
            transport,
            workers
        )

        preferences.edit()
            .putInt(
                "$key.fail",
                (old.failures + 1)
                    .coerceAtMost(20)
            )
            .putLong(
                "$key.time",
                System.currentTimeMillis()
            )
            .apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
    }
}
EOF

echo "V0.5 intelligence generated"
# ============================================================
# FLUX V0.5 - ADAPTIVE V2 AND FINISHER
# ============================================================

python3 <<'PY'
from pathlib import Path

root = Path("app/src/main/java/com/flux/engine")

core = root / "FluxCore.kt"
engine = root / "FluxEngine.kt"

c = core.read_text()
e = engine.read_text()

def one(text, old, new):

    count = text.count(old)

    if count != 1:
        raise RuntimeError(
            "V0.5 patch mismatch: " +
            repr(old[:100]) +
            " matches=" + str(count)
        )

    return text.replace(old, new, 1)

c = one(
    c,
    """    private var smoothed = 0.0""",
    """    private var smoothed = 0.0

    private var baseline = 0.0

    private var trialWorkers = 0

    private var cooldownUntil = 0L

    private var stableWindows = 0

    private var rollbackCount = 0"""
)

c = one(
    c,
    """        endExclusive - start >= 128L * 1024 * 1024 ->
            4L * 1024 * 1024

        else -> 2L * 1024 * 1024""",
    """        endExclusive - start >= 512L * 1024 * 1024 ->
            8L * 1024 * 1024

        endExclusive - start >= 64L * 1024 * 1024 ->
            4L * 1024 * 1024

        else -> 3L * 1024 * 1024"""
)

c = one(
    c,
    """    fun peakTarget(): Int =
        synchronized(gate) { peak }""",
    """    fun peakTarget(): Int =
        synchronized(gate) { peak }

    fun rollbacks(): Int =
        synchronized(gate) { rollbackCount }

    fun currentChunk(): Long =
        synchronized(gate) { chunk }

    fun individualFailure() {

        synchronized(gate) {

            val now = System.nanoTime()

            if (
                adaptive &&
                target > 2 &&
                now >= cooldownUntil
            ) {

                target--

                trialWorkers = 0

                cooldownUntil =
                    now + 6_000_000_000L
            }

            gate.notifyAll()
        }
    }"""
)

c = one(
    c,
    """                            it.remaining >=
                                2L * 1024 * 1024 &&
                            it.attempts == 0""",
    """                            val estimatedRemaining =
                                active.values.sumOf { a ->
                                    a.remaining
                                }

                            val tail =
                                estimatedRemaining <=
                                endExclusive * 0.15

                            val threshold = if (tail) {
                                768L * 1024
                            } else {
                                2L * 1024 * 1024
                            }

                            it.remaining >= threshold &&
                                it.attempts == 0"""
)

start = c.index(
    "            if (elapsed < 2_000_000_000L) return"
)

end = c.index(
    "            gate.notifyAll()",
    start
)

c = c[:start] + r'''
            if (elapsed < 3_000_000_000L) return

            val rate =
                (totalBytes - lastBytes)
                    .coerceAtLeast(0L) *
                    1_000_000_000.0 / elapsed

            lastBytes = totalBytes
            lastTune = now

            if (rate <= 0.0) return

            smoothed = if (smoothed <= 0.0) {
                rate
            } else {
                smoothed * 0.65 + rate * 0.35
            }

            val fraction =
                totalBytes.toDouble() / endExclusive

            if (fraction >= 0.80) {

                chunk = 2L * 1024 * 1024

                trialWorkers = 0

                previousRate = smoothed

                gate.notifyAll()

                return
            }

            if (fraction >= 0.65) {

                chunk = 3L * 1024 * 1024

            } else if (
                endExclusive >= 128L * 1024 * 1024
            ) {

                chunk = when {

                    smoothed >= 12_000_000.0 ->
                        8L * 1024 * 1024

                    smoothed >= 6_000_000.0 ->
                        6L * 1024 * 1024

                    else ->
                        4L * 1024 * 1024
                }

            } else {

                chunk = 3L * 1024 * 1024
            }

            if (trialWorkers > 0) {

                if (rate < baseline * 1.06) {

                    target = trialWorkers

                    rollbackCount++

                    cooldownUntil =
                        now + 12_000_000_000L

                } else {

                    cooldownUntil =
                        now + 6_000_000_000L
                }

                trialWorkers = 0
                stableWindows = 0

            } else if (
                previousRate > 0.0 &&
                now >= cooldownUntil
            ) {

                val ratio = rate / previousRate

                if (ratio in 0.85..1.15) {
                    stableWindows++
                } else {
                    stableWindows = 0
                }

                if (
                    stableWindows >= 2 &&
                    target < maximum &&
                    cursor < endExclusive &&
                    fraction < 0.60
                ) {

                    baseline = smoothed

                    trialWorkers = target

                    target++

                    peak = maxOf(peak, target)

                    stableWindows = 0

                } else if (
                    ratio < 0.60 &&
                    target > 2
                ) {

                    target--

                    cooldownUntil =
                        now + 8_000_000_000L

                    stableWindows = 0
                }
            }

            previousRate = smoothed

''' + c[end:]

core.write_text(c)

e = one(
    e,
    """    val controller = FluxController()""",
    """    val controller = FluxController()

    val metrics = FluxMetrics()

    private val watchdog = FluxWatchdog(metrics)

    private val workerCall =
        ThreadLocal<Call>()

    @Volatile
    var rollbacks = 0
        private set

    @Volatile
    var finalTarget = 1
        private set

    @Volatile
    var finalChunk = 0L
        private set"""
)

e = one(
    e,
    """        activeWorkers.incrementAndGet()

        try {
            return call.execute().use { response ->""",
    """        val active = activeWorkers.incrementAndGet()

        metrics.observeWorkers(active)

        val rangeRequest =
            request.header("Range") != null

        val parallelRequest =
            request.header("If-Range") != null

        if (rangeRequest) {
            metrics.rangeRequests.incrementAndGet()
        }

        if (parallelRequest) {
            workerCall.set(call)
            watchdog.register(call)
        }

        try {
            return call.execute().use { response ->"""
)

e = one(
    e,
    """            activeWorkers.decrementAndGet()

            synchronized(lock)""",
    """            if (parallelRequest) {

                watchdog.remove(call)

                workerCall.remove()
            }

            activeWorkers.decrementAndGet()

            synchronized(lock)"""
)

e = one(
    e,
    """                downloaded.addAndGet(count.toLong())

                onProgress?.invoke(received)""",
    """                metrics.payloadBytes.addAndGet(
                    count.toLong()
                )

                val successful =
                    downloaded.addAndGet(count.toLong())

                metrics.progress(successful, total)

                onProgress?.invoke(received)"""
)

e = one(
    e,
    """                    val reservation =
                        schedule.reserve(lease, count)""",
    """                    metrics.payloadBytes.addAndGet(
                        count.toLong()
                    )

                    workerCall.get()?.let {
                        watchdog.progress(it)
                    }

                    val reservation =
                        schedule.reserve(lease, count)"""
)

e = one(
    e,
    """                    schedule.committed(
                        lease,
                        amount,
                        successful
                    )""",
    """                    metrics.progress(
                        successful,
                        size
                    )

                    schedule.committed(
                        lease,
                        amount,
                        successful
                    )"""
)

e = one(
    e,
    """        val futures =
            mutableListOf<java.util.concurrent.Future<Unit>>()""",
    """        val futures =
            mutableListOf<java.util.concurrent.Future<Unit>>()

        val monitor =
            Executors.newSingleThreadScheduledExecutor()

        monitor.scheduleWithFixedDelay(
            {
                if (!isCancelled()) {

                    watchdog.inspect(
                        downloaded.get(),
                        size
                    )
                }
            },
            500L,
            500L,
            TimeUnit.MILLISECONDS
        )"""
)

e = one(
    e,
    """                                    schedule.backoff(delay)""",
    """                                    if (
                                        e is FluxHttpException &&
                                        (
                                            e.status == 429 ||
                                            e.status == 503 ||
                                            e.retryAfter != null
                                        )
                                    ) {

                                        schedule.backoff(delay)

                                    } else {

                                        schedule.individualFailure()

                                        waitRetry(delay)
                                    }"""
)

e = one(
    e,
    """            tailSplits.set(schedule.splits.get())

            return schedule.peakTarget()""",
    """            tailSplits.set(schedule.splits.get())

            rollbacks = schedule.rollbacks()

            finalTarget = schedule.workerTarget()

            finalChunk = schedule.currentChunk()

            return schedule.peakTarget()"""
)

e = one(
    e,
    """            schedule.stop()

            stopGroup()

            pool.shutdown()""",
    """            monitor.shutdownNow()

            schedule.stop()

            stopGroup()

            pool.shutdown()"""
)

e = one(
    e,
    """                    size < 16_000_000L -> 4L
                    isH2 -> 6L
                    else -> 8L""",
    """                    size < 16_000_000L -> 4L
                    isH2 -> 4L
                    size < 64_000_000L -> 4L
                    else -> 8L"""
)

e = one(
    e,
    """        if (requestedWorkers == 1) {""",
    """        if (
            requestedWorkers == 1 ||
            (
                requestedWorkers == 0 &&
                learnedWorkers == 1
            )
        ) {"""
)

engine.write_text(e)

print("V0.5 adaptive scheduler integrated")
print("V0.5 isolated recovery integrated")
print("V0.5 watchdog integrated")
PY

echo "V0.5 adaptive transfer engine generated"
# ============================================================
# FLUX V0.5 - UI, DIAGNOSTICS AND TESTS
# ============================================================

python3 <<'PY'
from pathlib import Path

root = Path("app/src/main/java/com/flux/engine")

activity = root / "MainActivity.kt"

a = activity.read_text()

def one(text, old, new):

    count = text.count(old)

    if count != 1:
        raise RuntimeError(
            "V0.5 Activity patch mismatch: " +
            repr(old[:100]) +
            " matches=" + str(count)
        )

    return text.replace(old, new, 1)

a = one(
    a,
    "PERFORMANCE CORE  •  V0.4.0",
    "INTELLIGENT CORE  •  V0.5.0"
)

a = one(
    a,
    '"Auto — adaptive workers"',
    '"Intelligent Auto — learned workers"'
)

a = one(
    a,
    '''                "Auto — HTTP/2 or HTTP/1.1",
                "HTTP/1.1 — Multi-socket pool"''',
    '''                "Intelligent Auto — learned transport",
                "HTTP/1.1 — Multi-socket pool",
                "Negotiated — HTTP/2 preferred"'''
)

start = a.index(
    """        val transportMode ="""
)

end = a.index(
    """        engine = task""",
    start
)

a = a[:start] + r'''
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

        val networkStats = FluxTransportStats()

        val selectedClient = when (transportMode) {
            1 -> h1Client
            else -> client
        }

        val transferClient =
            selectedClient.newBuilder()
                .eventListener(networkStats)
                .build()

        val task = FluxEngine(
            transferClient,
            learned
        )

        val selectedProtocol =
            if (transportMode == 1) {
                "HTTP/1.1 multi-socket"
            } else {
                "Negotiated HTTP/2 preferred"
            }

''' + a[end:]

a = one(
    a,
    '''        diagnostics.text = "Diagnostics: Connecting"''',
    r'''        diagnostics.text =
            "Transport: $selectedProtocol" +
            "\nNetwork: $networkType" +
            "\nSelection: ${decision.reason}" +
            "\nConfidence: ${decision.confidence}%" +
            "\nInitial workers: $learned"'''
)

a = one(
    a,
    '''                if (selected == 0) {

                    learning.record(
                        url.host,
                        transportMode,
                        result.workers,
                        result.bytes,
                        finalSpeed,
                        task.retries.get()
                    )
                }''',
    '''                val recordedWorkers =
                    if (result.workers == 1) {
                        1
                    } else if (selected == 0) {
                        minOf(
                            learned,
                            result.workers
                        )
                    } else {
                        result.workers
                    }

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
                }'''
)

a = one(
    a,
    r'''                        "\n" + networkStats.report()''',
    r'''                        "\n" + networkStats.report() +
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
                            result.bytes,
                            transferFinished - stageStart
                        )'''
)

a = one(
    a,
    '''                val cleanupFailed = runCatching {''',
    '''                if (
                    !task.isCancelled() &&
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

                val cleanupFailed = runCatching {'''
)

a = one(
    a,
    r'''                        "\nRetries: " +
                        task.retries.get() +
                        "\nMode: " +
                        task.mode''',
    r'''                        "\nRetries: " +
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
                        "\n" + networkStats.report()'''
)

a = one(
    a,
    '''                " | Splits: " +
                task.tailSplits.get()''',
    '''                " | Splits: " +
                task.tailSplits.get() +
                " | Stalls: " +
                task.metrics.stalls.get()'''
)

a = one(
    a,
    '''        clearLearning = button(
            "Reset performance learning",''',
    '''        clearLearning = button(
            "Reset intelligent profiles",'''
)

activity.write_text(a)

print("V0.5 Android integration complete")
PY

cat > "$TEST/FluxIntelligenceTest.kt" <<'EOF'
package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxIntelligenceTest {

    @Test
    fun coldStartUsesFourWorkersHTTP1() {

        val decision = FluxPolicy.choose(
            emptyList(),
            0,
            0
        )

        assertEquals(1, decision.transport)
        assertEquals(4, decision.workers)
        assertEquals(0, decision.confidence)
    }

    @Test
    fun measuredHTTP1CanWin() {

        val profiles = listOf(
            FluxProfile(
                1,
                4,
                4_770_000.0,
                5,
                0,
                0.0
            ),
            FluxProfile(
                2,
                4,
                2_120_000.0,
                5,
                0,
                1.0
            )
        )

        val decision = FluxPolicy.choose(
            profiles,
            0,
            0
        )

        assertEquals(1, decision.transport)

        assertEquals(4, decision.workers)
    }

    @Test
    fun measuredHTTP2CanWin() {

        val profiles = listOf(
            FluxProfile(
                1, 4,
                2000000.0,
                6, 0, 0.0
            ),
            FluxProfile(
                2, 4,
                6000000.0,
                6, 0, 0.0
            )
        )

        val decision = FluxPolicy.choose(
            profiles,
            0,
            0
        )

        assertEquals(2, decision.transport)
    }

    @Test
    fun singleSampleCannotOverrideColdStart() {

        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    2, 8,
                    99000000.0,
                    1, 0, 0.0
                )
            ),
            0,
            0
        )

        assertEquals(1, result.transport)
        assertEquals(4, result.workers)
    }

    @Test
    fun manualTransportIsRespected() {

        val result = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 4,
                    9000000.0,
                    12, 0, 0.0
                )
            ),
            2,
            0
        )

        assertEquals(2, result.transport)
    }

    @Test
    fun manualWorkersAreRespected() {

        val result = FluxPolicy.choose(
            emptyList(),
            1,
            8
        )

        assertEquals(8, result.workers)
    }

    @Test
    fun unreliableConfigurationIsPenalized() {

        val clean = FluxProfile(
            1,
            4,
            4000000.0,
            10,
            0,
            0.0
        )

        val unstable = FluxProfile(
            1,
            8,
            4000000.0,
            10,
            5,
            3.0
        )

        assertTrue(
            FluxPolicy.score(clean) >
                FluxPolicy.score(unstable)
        )
    }

    @Test
    fun milestonesAreRecorded() {

        val metrics = FluxMetrics()

        metrics.progress(50, 100)
        metrics.progress(85, 100)
        metrics.progress(95, 100)

        val result = metrics.report(
            100,
            1000
        )

        assertTrue(
            result.contains("50% reached:")
        )

        assertTrue(
            result.contains("85% reached:")
        )

        assertTrue(
            result.contains("95% reached:")
        )
    }

    @Test
    fun largestStallIsRetained() {

        val metrics = FluxMetrics()

        metrics.recordStall(5000)
        metrics.recordStall(9200)
        metrics.recordStall(6400)

        assertEquals(
            9200L,
            metrics.longestStall.get()
        )

        assertEquals(
            3,
            metrics.stalls.get()
        )
    }

    @Test
    fun cleanWorkerCountIsPreferred() {

        val decision = FluxPolicy.choose(
            listOf(
                FluxProfile(
                    1, 4,
                    4770000.0,
                    4, 0, 0.0
                ),
                FluxProfile(
                    1, 8,
                    3380000.0,
                    4, 0, 0.0
                )
            ),
            0,
            0
        )

        assertEquals(4, decision.workers)
    }
}
EOF

# Final source checks

test -s "$SRC/FluxIntelligence.kt"
test -s "$SRC/FluxLearning.kt"
test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxCore.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/MainActivity.kt"

test -s "$TEST/FluxIntelligenceTest.kt"

grep -Fq \
    "versionName '0.5.0'" \
    app/build.gradle

grep -Fq \
    "applicationId 'com.flux.engine.intelligent'" \
    app/build.gradle

grep -Fq \
    "FluxWatchdog" \
    "$SRC/FluxEngine.kt"

grep -Fq \
    "FluxPolicy.choose" \
    "$SRC/FluxLearning.kt"

grep -Fq \
    "ACCESS_NETWORK_STATE" \
    app/src/main/AndroidManifest.xml

grep -Fq \
    "Scaling rollbacks" \
    "$SRC/MainActivity.kt"

grep -Fq \
    "individualFailure" \
    "$SRC/FluxCore.kt"

echo "=========================================="
echo "FLUX ENGINE V0.5 INTELLIGENT CORE"
echo "Transport intelligence generated"
echo "Network-aware profiles generated"
echo "Adaptive scheduler V2 generated"
echo "Scaling rollback generated"
echo "Anti-stall watchdog generated"
echo "Isolated recovery generated"
echo "Tail rescue generated"
echo "Performance diagnostics generated"
echo "Automated tests generated"
echo "Awaiting compilation and tests"
echo "=========================================="

find app/src -type f
# ============================================================
# FLUX ENGINE V0.5.2 - PASSIVE WATCHDOG STABILITY BASELINE
# Specification V5.0 | S.09-S.11
# BEGIN FLUX V0.5.2 PATCH
# ============================================================

echo "Preparing FLUX V0.5.2 stability baseline"

SRC="app/src/main/java/com/flux/engine"
TEST="app/src/test/java/com/flux/engine"

test -s "$SRC/FluxIntelligence.kt"
test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxCore.kt"
test -s "$SRC/MainActivity.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/FluxLearning.kt"

mkdir -p "$TEST"

# ------------------------------------------------------------
# Verify inspected V0.5 implementation before modifying it.
# ------------------------------------------------------------

python3 <<'PY'
from pathlib import Path
import hashlib

root = Path("app/src/main/java/com/flux/engine")

path = root / "FluxIntelligence.kt"

text = path.read_text(encoding="utf-8")

actual = hashlib.sha256(
    text.encode("utf-8")
).hexdigest()

expected = (
    "52c33f252cbb2aa7b3a9a82ac707db07"
    "38f318c1471d9879fbf262d3a4651393"
)

if actual != expected:
    raise RuntimeError(
        "V0.5.2 source fingerprint mismatch. "
        "No watchdog changes applied. "
        "Expected=" + expected +
        " Actual=" + actual
    )

if text.count("class FluxWatchdog(") != 1:
    raise RuntimeError(
        "Unexpected FluxWatchdog declaration count"
    )

if text.count("entry.call.cancel()") != 1:
    raise RuntimeError(
        "Unexpected active watchdog cancellation count"
    )

print("Verified inspected V0.5 intelligence source")
print("SHA-256:", actual)
PY

# ------------------------------------------------------------
# Regression tests for passive watchdog behavior.
# ------------------------------------------------------------

cat > "$TEST/FluxPassiveWatchdogTest.kt" <<'EOF'
package com.flux.engine

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class FluxPassiveWatchdogTest {

    private val client = OkHttpClient()

    private fun newCall(): Call {

        val request = Request.Builder()
            .url("https://example.com/fixture.bin")
            .build()

        return client.newCall(request)
    }

    private class TestClock {

        private val time = AtomicLong(0L)

        fun now(): Long = time.get()

        fun advance(milliseconds: Long) {

            require(milliseconds >= 0L)

            time.addAndGet(
                milliseconds * 1_000_000L
            )
        }
    }

    @Test
    fun slowCallIsObservedButNeverCancelled() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        clock.advance(30_000L)

        watchdog.inspect(10L, 100L)

        assertFalse(call.isCanceled())

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )

        assertEquals(
            30_000L,
            metrics.longestStall.get()
        )

        watchdog.remove(call)
    }

    @Test
    fun continuousStallIsCountedOnlyOnce() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        repeat(100) {

            clock.advance(1_000L)

            watchdog.inspect(20L, 100L)
        }

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())

        assertEquals(
            0,
            metrics.rescued.get()
        )

        assertEquals(
            100_000L,
            metrics.longestStall.get()
        )

        watchdog.remove(call)
    }

    @Test
    fun progressAllowsANewStallEpisode() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        clock.advance(25_000L)
        watchdog.inspect(10L, 100L)

        assertEquals(
            1,
            metrics.stalls.get()
        )

        watchdog.progress(call)

        clock.advance(25_000L)
        watchdog.inspect(40L, 100L)

        assertEquals(
            2,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())

        watchdog.remove(call)
    }

    @Test
    fun tailStallDoesNotCancelCall() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val slow = newCall()
        val moving = newCall()

        watchdog.register(slow)
        watchdog.register(moving)

        clock.advance(7_000L)

        watchdog.progress(moving)

        watchdog.inspect(95L, 100L)

        assertFalse(slow.isCanceled())
        assertFalse(moving.isCanceled())

        assertEquals(
            1,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )

        watchdog.remove(slow)
        watchdog.remove(moving)
    }

    @Test
    fun simultaneousStallsDoNotCancelAnyWorker() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val calls = List(8) {
            newCall()
        }

        calls.forEach {
            watchdog.register(it)
        }

        clock.advance(45_000L)

        watchdog.inspect(50L, 100L)

        calls.forEach {

            assertFalse(it.isCanceled())

            watchdog.remove(it)
        }

        assertEquals(
            8,
            metrics.stalls.get()
        )

        assertEquals(
            0,
            metrics.rescued.get()
        )
    }

    @Test
    fun removedCallIsNotMonitored() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)
        watchdog.remove(call)

        clock.advance(60_000L)

        watchdog.inspect(95L, 100L)

        assertEquals(
            0,
            metrics.stalls.get()
        )

        assertFalse(call.isCanceled())
    }

    @Test
    fun explicitCancellationRemainsEffective() {

        val clock = TestClock()
        val metrics = FluxMetrics()

        val watchdog = FluxWatchdog(
            metrics,
            clock::now
        )

        val call = newCall()

        watchdog.register(call)

        call.cancel()

        clock.advance(30_000L)

        watchdog.inspect(80L, 100L)

        assertTrue(call.isCanceled())

        assertEquals(
            0,
            metrics.rescued.get()
        )

        watchdog.remove(call)
    }
}
EOF

# ------------------------------------------------------------
# Replace only the inspected watchdog implementation.
# Preserve policy, metrics and other intelligence classes.
# ------------------------------------------------------------

python3 <<'PY'
from pathlib import Path

root = Path("app/src/main/java/com/flux/engine")

path = root / "FluxIntelligence.kt"

text = path.read_text(encoding="utf-8")

start = text.index("class FluxWatchdog(")

old = text[start:]

if old.count("entry.call.cancel()") != 1:
    raise RuntimeError(
        "Watchdog cancellation anchor mismatch"
    )

if old.count("class FluxWatchdog(") != 1:
    raise RuntimeError(
        "Unexpected watchdog source"
    )

if not old.rstrip().endswith("}"):
    raise RuntimeError(
        "Unexpected watchdog ending"
    )

replacement = r'''class FluxWatchdog(
    private val metrics: FluxMetrics,
    private val nanoTime: () -> Long = {
        System.nanoTime()
    }
) {

    private class Entry(
        initialTime: Long
    ) {

        @Volatile
        var lastProgress = initialTime

        @Volatile
        var closed = false

        var reported = false
    }

    private val entries =
        ConcurrentHashMap<Call, Entry>()

    fun register(call: Call) {

        entries[call] = Entry(nanoTime())
    }

    fun progress(call: Call) {

        val entry = entries[call] ?: return

        synchronized(entry) {

            if (!entry.closed) {

                entry.lastProgress = nanoTime()

                entry.reported = false
            }
        }
    }

    fun remove(call: Call) {

        val entry = entries.remove(call) ?: return

        synchronized(entry) {
            entry.closed = true
        }
    }

    private fun observeLongest(duration: Long) {

        while (true) {

            val old = metrics.longestStall.get()

            if (old >= duration) return

            if (
                metrics.longestStall.compareAndSet(
                    old,
                    duration
                )
            ) return
        }
    }

    fun inspect(
        done: Long,
        total: Long
    ) {

        if (entries.isEmpty()) return

        val now = nanoTime()

        val peersMoving = entries.entries.any {

            !it.value.closed &&
                !it.key.isCanceled() &&
                now - it.value.lastProgress <
                    1_500_000_000L
        }

        val tail =
            total > 0L &&
                done.toDouble() /
                total.toDouble() >= 0.85

        val threshold = when {

            tail && peersMoving -> 6_000L

            tail -> 10_000L

            peersMoving -> 9_000L

            else -> 18_000L
        }

        for ((call, entry) in entries) {

            synchronized(entry) {

                if (
                    entry.closed ||
                    call.isCanceled()
                ) {
                    return@synchronized
                }

                val age = (
                    (now - entry.lastProgress)
                        .coerceAtLeast(0L)
                ) / 1_000_000L

                if (age >= threshold) {

                    if (!entry.reported) {

                        entry.reported = true

                        metrics.recordStall(age)

                    } else {

                        observeLongest(age)
                    }
                }
            }
        }
    }
}
'''

updated = text[:start] + replacement

if "entry.call.cancel()" in updated:
    raise RuntimeError(
        "Active watchdog cancellation remains"
    )

if updated.count("class FluxWatchdog(") != 1:
    raise RuntimeError(
        "Unexpected generated watchdog count"
    )

path.write_text(
    updated,
    encoding="utf-8"
)

print("Passive watchdog generated")
print("One observation per inactivity episode")
print("No automatic watchdog cancellations")
PY

# ------------------------------------------------------------
# Isolated experimental APK identity.
# ------------------------------------------------------------

python3 <<'PY'
from pathlib import Path
import re

gradle = Path("app/build.gradle")

manifest = Path(
    "app/src/main/AndroidManifest.xml"
)

activity = Path(
    "app/src/main/java/com/flux/engine/MainActivity.kt"
)

def replace_once(text, old, new):

    count = text.count(old)

    if count != 1:

        raise RuntimeError(
            "V0.5.2 identity mismatch: " +
            repr(old) +
            " matches=" + str(count)
        )

    return text.replace(old, new, 1)

g = gradle.read_text()

g = replace_once(
    g,
    "applicationId 'com.flux.engine.intelligent'",
    "applicationId 'com.flux.engine.passive'"
)

g = replace_once(
    g,
    "versionCode 6",
    "versionCode 8"
)

g = replace_once(
    g,
    "versionName '0.5.0'",
    "versionName '0.5.2'"
)

a = activity.read_text()

a = replace_once(
    a,
    "INTELLIGENT CORE  •  V0.5.0",
    "STABILITY CORE  •  V0.5.2"
)

m = manifest.read_text()

pattern = (
    r'(<application\b[^>]*?'
    r'android:label=")[^"]*(")'
)

m, count = re.subn(
    pattern,
    r'\g<1>FLUX Stability\g<2>',
    m,
    count=1,
    flags=re.DOTALL
)

if count != 1:

    raise RuntimeError(
        "Application label not found"
    )

gradle.write_text(g)
activity.write_text(a)
manifest.write_text(m)

print("V0.5.2 application identity configured")
PY

# ------------------------------------------------------------
# Final source-level safety checks.
# ------------------------------------------------------------

test -s "$SRC/FluxEngine.kt"
test -s "$SRC/FluxCore.kt"
test -s "$SRC/FluxIntelligence.kt"
test -s "$SRC/FluxLearning.kt"
test -s "$SRC/FluxGuard.kt"
test -s "$SRC/MainActivity.kt"

test -s "$TEST/FluxPassiveWatchdogTest.kt"
test -s "$TEST/FluxIntelligenceTest.kt"
test -s "$TEST/FluxEngineTest.kt"
test -s "$TEST/FluxCoreTest.kt"
test -s "$TEST/FluxGuardTest.kt"
test -s "$TEST/FluxEngineV3Test.kt"

grep -Fq \
    "versionName '0.5.2'" \
    app/build.gradle

grep -Fq \
    "applicationId 'com.flux.engine.passive'" \
    app/build.gradle

grep -Fq \
    "FLUX Stability" \
    app/src/main/AndroidManifest.xml

grep -Fq \
    "STABILITY CORE" \
    "$SRC/MainActivity.kt"

grep -Fq \
    "watchdog.inspect(" \
    "$SRC/FluxEngine.kt"

grep -Fq \
    "metrics.recordStall(age)" \
    "$SRC/FluxIntelligence.kt"

if grep -Fq \
    "entry.call.cancel()" \
    "$SRC/FluxIntelligence.kt"; then

    echo "ERROR: active watchdog remains"
    exit 1
fi

echo "=========================================="
echo "FLUX ENGINE V0.5.2 STABILITY BASELINE"
echo "Passive watchdog generated"
echo "Automatic watchdog cancellation removed"
echo "User cancellation preserved in engine"
echo "Adaptive scheduler unchanged"
echo "HTTP transport unchanged"
echo "Storage pipeline unchanged"
echo "Integrity pipeline unchanged"
echo "Seven regression tests generated"
echo "Awaiting compilation and test execution"
echo "=========================================="

# END FLUX V0.5.2 PATCH
# FLUX V0.5.3 C.02 - DETERMINISTIC SCHEDULER CLOCK

echo "Applying FLUX C.02 scheduler clock injection"

python3 <<'PY'
from pathlib import Path

core = Path(
    "app/src/main/java/com/flux/engine/FluxCore.kt"
)

if not core.is_file():
    raise SystemExit(
        "C.02: FluxCore.kt missing"
    )

source = core.read_text(encoding="utf-8")

marker = "class FluxScheduler("

if source.count(marker) != 1:
    raise SystemExit(
        "C.02: scheduler class anchor mismatch"
    )

before, separator, scheduler = source.partition(marker)

if "private val nanoTime:" in scheduler:
    raise SystemExit(
        "C.02: scheduler clock already exists"
    )

old_constructor = """    private val maximum: Int,
    private val adaptive: Boolean
) {"""

new_constructor = """    private val maximum: Int,
    private val adaptive: Boolean,
    private val nanoTime: () -> Long = {
        System.nanoTime()
    }
) {"""

if scheduler.count(old_constructor) != 1:
    raise SystemExit(
        "C.02: scheduler constructor mismatch"
    )

calls = scheduler.count("System.nanoTime()")

if calls != 7:
    raise SystemExit(
        f"C.02: expected 7 scheduler clock calls, found {calls}"
    )

scheduler = scheduler.replace(
    "System.nanoTime()",
    "nanoTime()"
)

scheduler = scheduler.replace(
    old_constructor,
    new_constructor,
    1
)

if scheduler.count("System.nanoTime()") != 1:
    raise SystemExit(
        "C.02: production clock verification failed"
    )

if "private var lastTune = nanoTime()" not in scheduler:
    raise SystemExit(
        "C.02: initial timing anchor missing"
    )

# Lease sampling must share the scheduler clock.
# Initialize each newly owned lease before publishing it.

lines = scheduler.splitlines(keepends=True)

output = []
ownership_count = 0

for line in lines:
    if line.strip() == "active[worker] = lease":
        indent = line[:len(line) - len(line.lstrip())]

        output.append(
            indent + "lease.lastTime = nanoTime()\n"
        )

        ownership_count += 1

    output.append(line)

if ownership_count != 3:
    raise SystemExit(
        "C.02: expected 3 lease ownership sites, "
        f"found {ownership_count}"
    )

scheduler = "".join(output)

if scheduler.count("lease.lastTime = nanoTime()") != 3:
    raise SystemExit(
        "C.02: lease clock verification failed"
    )

updated = before + separator + scheduler

core.write_text(
    updated,
    encoding="utf-8"
)

print("C.02: Scheduler clock injected")
print("C.02: Production monotonic clock retained")
print("C.02: Lease sampling clock aligned")
print("C.02: Existing worker limits unchanged")
PY

TEST="app/src/test/java/com/flux/engine"

mkdir -p "$TEST"

if [ -e "$TEST/FluxSchedulerClockTest.kt" ]; then
    echo "C.02: Test file already exists"
    exit 1
fi

cat > "$TEST/FluxSchedulerClockTest.kt" <<'EOF'
package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxSchedulerClockTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SECOND = 1_000_000_000L
    }

    private class Fixture(
        adaptive: Boolean = true,
        initial: Int = 4,
        maximum: Int = 8
    ) {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            256L * MIB,
            initial,
            maximum,
            adaptive,
            clock::get
        )

        val lease = requireNotNull(
            scheduler.acquire(0)
        )

        private var total = 0L

        fun advance(
            seconds: Long,
            bytes: Int
        ) {
            clock.addAndGet(seconds * SECOND)

            val reservation =
                scheduler.reserve(lease, bytes)

            check(reservation.second == bytes)

            total += bytes.toLong()

            scheduler.committed(
                lease,
                bytes,
                total
            )
        }
    }

    @Test
    fun productionConstructorRemainsCompatible() {

        val scheduler = FluxScheduler(
            0L,
            256L * MIB,
            4,
            8,
            true
        )

        assertEquals(
            4,
            scheduler.workerTarget()
        )

        assertEquals(
            4,
            scheduler.peakTarget()
        )

        scheduler.stop()
    }

    @Test
    fun unchangedTimeCannotTriggerScaling() {

        val f = Fixture()

        repeat(20) {
            f.advance(0L, 1024)
        }

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun firstTwoWindowsDoNotScale() {

        val f = Fixture()

        f.advance(3L, 256 * 1024)
        f.advance(3L, 256 * 1024)

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            4,
            f.scheduler.peakTarget()
        )
    }

    @Test
    fun stableThirdWindowStartsTrial() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        assertEquals(
            5,
            f.scheduler.peakTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun ineffectiveTrialRollsBack() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        f.advance(3L, 256 * 1024)

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            1,
            f.scheduler.rollbacks()
        )

        assertEquals(
            5,
            f.scheduler.peakTarget()
        )
    }

    @Test
    fun productiveTrialKeepsNewTarget() {

        val f = Fixture()

        repeat(3) {
            f.advance(3L, 256 * 1024)
        }

        f.advance(3L, 512 * 1024)

        assertEquals(
            5,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun manualWorkersRemainFixed() {

        val f = Fixture(
            adaptive = false
        )

        repeat(8) {
            f.advance(3L, 128 * 1024)
        }

        f.scheduler.individualFailure()

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            0,
            f.scheduler.rollbacks()
        )
    }

    @Test
    fun individualFailureRespectsCooldown() {

        val f = Fixture()

        f.scheduler.individualFailure()

        assertEquals(
            3,
            f.scheduler.workerTarget()
        )

        f.scheduler.individualFailure()

        assertEquals(
            3,
            f.scheduler.workerTarget()
        )

        f.clock.addAndGet(
            6L * SECOND
        )

        f.scheduler.individualFailure()

        assertEquals(
            2,
            f.scheduler.workerTarget()
        )
    }

    @Test
    fun workerRateUsesInjectedClock() {

        val f = Fixture()

        f.advance(
            1L,
            128 * 1024
        )

        assertEquals(
            131072.0,
            f.lease.rate,
            0.001
        )

        assertTrue(
            f.lease.rate > 0.0
        )
    }

    @Test
    fun adaptiveTargetCannotExceedMaximum() {

        val f = Fixture(
            initial = 4,
            maximum = 4
        )

        repeat(6) {
            f.advance(3L, 128 * 1024)
        }

        assertEquals(
            4,
            f.scheduler.workerTarget()
        )

        assertEquals(
            4,
            f.scheduler.peakTarget()
        )
    }
}
EOF

echo "C.02: Ten scheduler clock tests generated"

python3 <<'PY'
from pathlib import Path

test = Path(
    "app/src/test/java/com/flux/engine/"
    "FluxSchedulerClockTest.kt"
)

source = test.read_text(encoding="utf-8")

if source.count("@Test") != 10:
    raise SystemExit(
        "C.02: scheduler test count mismatch"
    )

if "Thread.sleep" in source:
    raise SystemExit(
        "C.02: real sleeping is not allowed"
    )

print("C.02: Test source checks passed")
print("C.02: Gradle compilation and tests still required")
PY

# END FLUX V0.5.3 C.02
# FLUX V0.5.3 C.03 - BACKOFF TRIAL REGRESSION TEST

echo "Generating FLUX C.03 backoff regression test"

TEST="app/src/test/java/com/flux/engine"

mkdir -p "$TEST"

if [ -e "$TEST/FluxBackoffTrialTest.kt" ]; then
    echo "C.03: Regression test already exists"
    exit 1
fi

cat > "$TEST/FluxBackoffTrialTest.kt" <<'EOF'
package com.flux.engine

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Test

class FluxBackoffTrialTest {

    private companion object {
        const val MIB = 1024L * 1024L
        const val SECOND = 1_000_000_000L
    }

    @Test
    fun serverBackoffMustInvalidateActiveTrial() {

        val clock = AtomicLong(0L)

        val scheduler = FluxScheduler(
            0L,
            512L * MIB,
            8,
            16,
            true,
            clock::get
        )

        val lease = requireNotNull(
            scheduler.acquire(0)
        )

        var total = 0L

        fun commitWindow(
            seconds: Long,
            bytes: Int
        ) {

            clock.addAndGet(
                seconds * SECOND
            )

            val reservation =
                scheduler.reserve(
                    lease,
                    bytes
                )

            assertEquals(
                bytes,
                reservation.second
            )

            total += bytes.toLong()

            scheduler.committed(
                lease,
                bytes,
                total
            )
        }

        try {

            assertEquals(
                "Initial target",
                8,
                scheduler.workerTarget()
            )

            repeat(3) {
                commitWindow(
                    3L,
                    256 * 1024
                )
            }

            assertEquals(
                "Expected active 8-to-9 trial",
                9,
                scheduler.workerTarget()
            )

            scheduler.backoff(1000L)

            assertEquals(
                "Server backoff must halve target",
                4,
                scheduler.workerTarget()
            )

            commitWindow(
                3L,
                256 * 1024
            )

            assertEquals(
                "Obsolete trial must not restore " +
                    "pre-backoff concurrency",
                4,
                scheduler.workerTarget()
            )

            assertEquals(
                "Abandoned trial is not a " +
                    "performance rollback",
                0,
                scheduler.rollbacks()
            )

            assertEquals(
                "Historical peak remains valid",
                9,
                scheduler.peakTarget()
            )

        } finally {

            scheduler.stop()
        }
    }
}
EOF

echo "C.03: Regression test generated"
echo "C.03: Existing scheduler remains unchanged"

# END FLUX V0.5.3 C.03
# FLUX V0.5.3 C.04-R2 - VERIFIED BACKOFF CORRECTION

echo "========================================"
echo "FLUX C.04-R2 CORRECTION START"
echo "========================================"

python3 <<'PY'
from pathlib import Path
import hashlib

core = Path(
    "app/src/main/java/com/flux/engine/FluxCore.kt"
)

if not core.is_file():
    raise SystemExit(
        "C.04-R2 ERROR: FluxCore.kt missing"
    )

original = core.read_bytes()

actual_hash = hashlib.sha256(
    original
).hexdigest()

expected_hash = (
    "e7c097783121ee8c54067114c870a26b"
    "26115d0766162c52fc94903f638ad150"
)

print("C.04-R2 INPUT SHA256:", actual_hash)

if actual_hash != expected_hash:
    raise SystemExit(
        "C.04-R2 ERROR: Unexpected scheduler fingerprint"
    )

source = original.decode("utf-8")

start_token = "fun backoff(durationMs: Long) {"
end_token = "fun awaitPermission("

if source.count(start_token) != 1:
    raise SystemExit(
        "C.04-R2 ERROR: Backoff declaration mismatch"
    )

start = source.index(start_token)

end = source.find(end_token, start)

if end == -1:
    raise SystemExit(
        "C.04-R2 ERROR: Backoff boundary missing"
    )

backoff = source[start:end]

anchor = "            lastTune = nanoTime()"

if backoff.count(anchor) != 1:
    raise SystemExit(
        "C.04-R2 ERROR: Timing anchor mismatch"
    )

if "trialWorkers = 0" in backoff:
    raise SystemExit(
        "C.04-R2 ERROR: Trial reset already exists"
    )

if "target = maxOf(2, target / 2)" not in backoff:
    raise SystemExit(
        "C.04-R2 ERROR: Worker reduction mismatch"
    )

correction = """            // FLUX C.04: invalidate obsolete trial
            trialWorkers = 0
            stableWindows = 0
            baseline = 0.0

"""

updated_backoff = backoff.replace(
    anchor,
    correction + anchor,
    1
)

result = (
    source[:start]
    + updated_backoff
    + source[end:]
)

if result.replace(correction, "", 1) != source:
    raise SystemExit(
        "C.04-R2 ERROR: Unexpected source changes"
    )

core.write_text(
    result,
    encoding="utf-8"
)

verified = core.read_text(encoding="utf-8")

if verified != result:
    raise SystemExit(
        "C.04-R2 ERROR: Written source mismatch"
    )

print()
print("C.04-R2: CORRECTION APPLIED")
print("C.04-R2: Trial workers cleared")
print("C.04-R2: Stable windows cleared")
print("C.04-R2: Trial baseline cleared")
print("C.04-R2: Retry deadline unchanged")
print("C.04-R2: Existing limits unchanged")

print()
print("===== CORRECTED BACKOFF =====")
print(updated_backoff)
print("===== END CORRECTED BACKOFF =====")

print()
print(
    "C.04-R2 OUTPUT SHA256:",
    hashlib.sha256(
        core.read_bytes()
    ).hexdigest()
)

print("C.04-R2: Gradle verification required")
PY

echo "========================================"
echo "FLUX C.04-R2 CORRECTION END"
echo "========================================"

# END FLUX V0.5.3 C.04-R2
# FLUX V0.5.3 C.04-D1 - DIAGNOSTIC ISOLATION

echo "========================================"
echo "FLUX C.04-D1 DIAGNOSTIC START"
echo "========================================"

echo "GITHUB BRANCH: ${GITHUB_REF_NAME:-unknown}"
echo "GITHUB COMMIT: ${GITHUB_SHA:-unknown}"
echo "RUN ID: ${GITHUB_RUN_ID:-unknown}"
echo "RUN ATTEMPT: ${GITHUB_RUN_ATTEMPT:-unknown}"

python3 <<'PY'
from pathlib import Path
import hashlib

core = Path(
    "app/src/main/java/com/flux/engine/FluxCore.kt"
)

test = Path(
    "app/src/test/java/com/flux/engine/FluxBackoffTrialTest.kt"
)

if not core.is_file():
    raise SystemExit(
        "D1 ERROR: FluxCore.kt missing"
    )

if not test.is_file():
    raise SystemExit(
        "D1 ERROR: C.03 regression test missing"
    )

source = core.read_text(encoding="utf-8")
test_source = test.read_text(encoding="utf-8")

print()
print("===== SOURCE FINGERPRINTS =====")

for path in (core, test):
    fingerprint = hashlib.sha256(
        path.read_bytes()
    ).hexdigest()

    print(path.name)
    print("SHA256:", fingerprint)

print()
print("===== PATCH STATUS =====")

print(
    "C.02 CLOCK:",
    "PRESENT"
    if "private val nanoTime:" in source
    else "MISSING"
)

print(
    "C.03 TEST:",
    "PRESENT"
    if "serverBackoffMustInvalidateActiveTrial"
    in test_source
    else "MISSING"
)

print(
    "C.04 FIX:",
    "PRESENT"
    if "FLUX C.04: invalidate obsolete trial"
    in source
    else "MISSING"
)

lines = source.splitlines()

def show_function(start_token, end_token):
    starts = [
        i for i, line in enumerate(lines)
        if start_token in line
    ]

    if len(starts) != 1:
        print(
            "Cannot uniquely locate:",
            start_token,
            "matches:",
            len(starts)
        )
        return

    start = starts[0]

    end = next(
        (
            i for i in range(start + 1, len(lines))
            if end_token in lines[i]
        ),
        min(start + 220, len(lines))
    )

    for i in range(start, end):
        print(f"{i + 1:04d} | {lines[i]}")

print()
print("===== ACTUAL BACKOFF SOURCE =====")

show_function(
    "fun backoff(",
    "fun awaitPermission("
)

print()
print("===== ACTUAL ADAPTIVE LOGIC =====")

show_function(
    "fun committed(",
    "fun complete("
)

print()
print("===== ACTUAL REGRESSION TEST =====")

for number, line in enumerate(
    test_source.splitlines(),
    start=1
):
    print(f"{number:04d} | {line}")

print()
print("===== END SOURCE DIAGNOSTICS =====")
PY

echo "Enabling full Gradle assertion reporting"

cat >> app/build.gradle <<'EOF'

// FLUX C.04-D1 - Full test failure diagnostics

tasks.withType(
    org.gradle.api.tasks.testing.Test
).configureEach {

    testLogging {

        events "failed", "skipped"

        exceptionFormat =
            org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL

        showExceptions = true

        showCauses = true

        showStackTraces = true
    }

    afterSuite { descriptor, result ->

        if (descriptor.parent == null) {

            println ""
            println "===== FLUX TEST RESULTS ====="
            println "TOTAL: ${result.testCount}"
            println "PASSED: ${result.successfulTestCount}"
            println "FAILED: ${result.failedTestCount}"
            println "SKIPPED: ${result.skippedTestCount}"
            println "RESULT: ${result.resultType}"
            println "============================="
        }
    }
}
EOF

echo "Full assertion reporting enabled"
echo "No scheduler behavior modified"
echo "No test assertions modified"

echo "========================================"
echo "FLUX C.04-D1 DIAGNOSTIC END"
echo "========================================"

# END FLUX V0.5.3 C.04-D1
