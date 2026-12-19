#!/usr/bin/env bash
set -euo pipefail

mkdir -p Flux/app/src/main/java/com/flux/engine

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
            android:name=".MainActivity"
            android:exported="true">

            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>

        </activity>

    </application>

</manifest>
EOF

cat > app/src/main/java/com/flux/engine/MainActivity.kt <<'EOF'
package com.flux.engine

import android.app.Activity
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.provider.MediaStore
import android.webkit.URLUtil
import android.widget.*
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private var activeCall: Call? = null

    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var speed: TextView
    private lateinit var details: TextView
    private lateinit var average: TextView
    private lateinit var bar: ProgressBar
    private lateinit var start: Button
    private lateinit var paste: Button
    private lateinit var cancel: Button

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(30), dp(20), dp(24))
        }

        scroll.setBackgroundColor(Color.parseColor("#090B10"))
        scroll.addView(root)
        setContentView(scroll)

        fun label(value: String, size: Float, tint: String): TextView {
            val v = TextView(this)
            v.text = value
            v.textSize = size
            v.setTextColor(Color.parseColor(tint))
            v.setPadding(0, dp(12), 0, dp(10))
            root.addView(v)
            return v
        }

        fun button(value: String, tint: String): Button {
            val b = Button(this)
            b.text = value
            b.isAllCaps = false
            b.textSize = 16f
            b.setTextColor(Color.WHITE)
            b.setBackgroundColor(Color.parseColor(tint))

            val layout = LinearLayout.LayoutParams(-1, dp(52))
            layout.topMargin = dp(12)
            root.addView(b, layout)

            return b
        }

        label("FLUX", 34f, "#4388FF")
        label("Download Engine v0.1", 16f, "#97A5BC")

        input = EditText(this).apply {
            hint = "Enter direct HTTPS file URL"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setBackgroundColor(Color.parseColor("#151922"))
            setPadding(dp(14), dp(18), dp(14), dp(18))
        }

        root.addView(input)

        paste = button("Paste & Download", "#2563EB")
        start = button("Start Download", "#24395B")

        status = label("Ready", 16f, "#F1F5F9")
        speed = label("0.00 MB/s", 30f, "#42D6A4")

        bar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        )

        bar.max = 1000
        root.addView(bar, -1, dp(18))

        details = label("No active download", 15f, "#F1F5F9")
        average = label("Average: --", 15f, "#97A5BC")

        cancel = button("Cancel Download", "#713344")
        cancel.isEnabled = false

        label("Storage: Downloads / Flux", 14f, "#97A5BC")

        paste.setOnClickListener {
            val cm = getSystemService(
                Context.CLIPBOARD_SERVICE
            ) as ClipboardManager

            val clip = cm.primaryClip

            if (clip != null && clip.itemCount > 0) {
                val link = clip.getItemAt(0)
                    .coerceToText(this).toString().trim()

                input.setText(link)
                download(link)
            } else {
                status.text = "Clipboard is empty"
            }
        }

        start.setOnClickListener {
            download(input.text.toString().trim())
        }

        cancel.setOnClickListener {
            activeCall?.cancel()
            status.text = "Cancelling..."
        }
    }

    private fun mb(bytes: Double): String =
        String.format(Locale.US, "%.2f MB", bytes / 1000000.0)

    private fun download(link: String) {

        if (activeCall != null) return

        val url = link.toHttpUrlOrNull()

        if (url == null || !url.isHttps ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty()) {
            status.text = "Invalid HTTPS URL"
            return
        }

        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .build()

        val task = client.newCall(request)
        activeCall = task

        start.isEnabled = false
        paste.isEnabled = false
        cancel.isEnabled = true

        status.text = "Connecting..."
        details.text = "Resolving file..."
        speed.text = "0.00 MB/s"
        average.text = "Average: --"
        bar.progress = 0
        bar.isIndeterminate = true

        val started = SystemClock.elapsedRealtime()

        Thread {
            var pending: android.net.Uri? = null

            try {
                task.execute().use { response ->

                    if (response.code != 200) {
                        error("HTTP ${response.code}")
                    }

                    val body = response.body
                        ?: error("Empty response")

                    val total = body.contentLength()

                    val mime = body.contentType()
                        ?.toString()
                        ?.substringBefore(';')
                        ?: "application/octet-stream"

                    if (mime.equals("text/html", true) ||
                        mime.equals("application/xhtml+xml", true)) {
                        error("Not a direct download link")
                    }

                    val name = URLUtil.guessFileName(
                        response.request.url.toString(),
                        response.header("Content-Disposition"),
                        mime
                    ).replace('/', '_')
                     .replace('\\', '_')
                     .trim('.', ' ')
                     .take(100)
                     .ifBlank { "Flux-download.bin" }

                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/Flux"
                        )
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }

                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    ) ?: error("Cannot create file")

                    pending = uri

                    runOnUiThread {
                        status.text = name
                        bar.isIndeterminate = total < 0
                    }

                    var bytes = 0L
                    var previous = 0L
                    var previousTime = SystemClock.elapsedRealtime()

                    val output = contentResolver.openOutputStream(
                        uri, "w"
                    ) ?: error("Cannot open destination")

                    output.use { sink ->
                        body.byteStream().use { source ->

                            val buffer = ByteArray(131072)

                            while (true) {

                                if (task.isCanceled()) {
                                    error("Cancelled")
                                }

                                val count = source.read(buffer)

                                if (count == -1) break

                                sink.write(buffer, 0, count)
                                bytes += count

                                val now = SystemClock.elapsedRealtime()
                                val delta = now - previousTime

                                if (delta >= 500) {

                                    val current =
                                        (bytes - previous) * 1000.0 / delta

                                    val avg =
                                        bytes * 1000.0 /
                                        (now - started).coerceAtLeast(1)

                                    val done = bytes

                                    val ratio = if (total > 0)
                                        done.toDouble() / total
                                    else 0.0

                                    val eta = if (current > 0 && total > done)
                                        ((total - done) / current).toLong()
                                    else 0L

                                    runOnUiThread {
                                        speed.text = mb(current) + "/s"
                                        average.text = "Average: " +
                                            mb(avg) + "/s"

                                        if (total > 0) {
                                            bar.progress =
                                                (ratio * 1000).toInt()

                                            details.text =
                                                mb(done.toDouble()) +
                                                " / " +
                                                mb(total.toDouble()) +
                                                " | " +
                                                (ratio * 100).toInt() +
                                                "% | " + eta + "s left"
                                        } else {
                                            details.text = mb(done.toDouble())
                                        }
                                    }

                                    previous = bytes
                                    previousTime = now
                                }
                            }

                            sink.flush()
                        }
                    }

                    if (task.isCanceled()) error("Cancelled")

                    if (total >= 0 && total != bytes) {
                        error("Incomplete file")
                    }

                    val stored = contentResolver
                        .openFileDescriptor(uri, "r")
                        ?.use { it.statSize }
                        ?: error("Cannot verify storage")

                    if (stored >= 0 && stored != bytes) {
                        error("Stored size mismatch")
                    }

                    val publish = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }

                    if (task.isCanceled()) error("Cancelled")

                    if (contentResolver.update(
                            uri, publish, null, null
                        ) != 1) {
                        error("Cannot publish file")
                    }

                    pending = null

                    val elapsed =
                        (SystemClock.elapsedRealtime() - started)
                            .coerceAtLeast(1)

                    val result = bytes * 1000.0 / elapsed

                    runOnUiThread {
                        bar.isIndeterminate = false
                        bar.progress = 1000
                        status.text = "Download completed"
                        speed.text = mb(result) + "/s average"
                        details.text = "Downloads/Flux/" + name
                        average.text = "Total: " +
                            mb(bytes.toDouble()) +
                            " | " + elapsed / 1000.0 + "s"
                    }
                }

            } catch (e: Exception) {

                pending?.let {
                    runCatching {
                        contentResolver.delete(it, null, null)
                    }
                }

                val message = when {
                    task.isCanceled() -> "Cancelled"
                    e is IllegalStateException ->
                        e.message ?: "Download failed"
                    else -> e.javaClass.simpleName
                }

                runOnUiThread {
                    status.text = message
                    bar.isIndeterminate = false
                    bar.progress = 0
                    speed.text = "0.00 MB/s"
                    details.text = "Download not completed"
                }

            } finally {
                runOnUiThread {
                    activeCall = null
                    start.isEnabled = true
                    paste.isEnabled = true
                    cancel.isEnabled = false
                }
            }

        }.start()
    }

    override fun onDestroy() {
        activeCall?.cancel()
        super.onDestroy()
    }
}
EOF

echo "Android source project generated successfully"

find app/src/main -type f
