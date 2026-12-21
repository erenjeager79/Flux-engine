package com.flux.engine

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Phase 9 queue (PACKAGE-COMPARISON design, decision 2):
 * ordered list of pending URLs persisted alongside the
 * active durable session in app-private storage, so the
 * queue survives recents-clear / process death exactly
 * like the round-3 session machinery. Sequential FIFO:
 * one active transfer at a time (engine/controller are
 * single-active by design); the queue orchestrates what
 * starts next.
 *
 * Fail-closed per item: non-HTTPS, credentialed, malformed
 * or duplicate lines are dropped on load; a bad header
 * yields an empty queue rather than a crash. Nothing here
 * is trusted blindly — [download] revalidates the URL and
 * hash again immediately before any transfer starts.
 */
data class FluxQueuedItem(
    val url: String,
    val expectedHash: String = ""
)

object FluxTransferQueueStore {

    const val FILE_NAME = "transfer-queue.txt"

    private fun file(dir: File): File = File(dir, FILE_NAME)

    @Synchronized
    fun save(dir: File, items: List<FluxQueuedItem>) {

        val text = buildString {

            appendLine("flux-transfer-queue-v1")

            for (item in items) {

                appendLine(
                    "item=" +
                        URLEncoder.encode(
                            item.url,
                            StandardCharsets.UTF_8.name()
                        ) +
                        "\t" +
                        item.expectedHash.trim()
                )
            }
        }

        dir.mkdirs()

        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(text, StandardCharsets.UTF_8)

        if (!tmp.renameTo(file(dir))) {
            file(dir).writeText(text, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    @Synchronized
    fun load(dir: File): List<FluxQueuedItem> {

        return try {

            val target = file(dir)
            if (!target.isFile) return emptyList()

            val lines = target
                .readLines(StandardCharsets.UTF_8)
                .filter { it.isNotBlank() }

            if (lines.firstOrNull() !=
                "flux-transfer-queue-v1"
            ) {
                return emptyList()
            }

            val result = mutableListOf<FluxQueuedItem>()
            val seen = HashSet<String>()

            for (line in lines.drop(1)) {

                if (!line.startsWith("item=")) continue

                val payload = line.substring(5)
                val parts = payload.split("\t", limit = 2)

                val url = URLDecoder.decode(
                    parts[0],
                    StandardCharsets.UTF_8.name()
                )

                // HTTPS-only + no credentials, mirroring
                // the download entry policy (and the
                // session store: never trust the file).
                val parsed = url.toHttpUrlOrNull()
                    ?: continue

                if (!parsed.isHttps ||
                    parsed.username.isNotEmpty() ||
                    parsed.password.isNotEmpty()
                ) {
                    continue
                }

                val canonical = parsed.toString()
                if (!seen.add(canonical)) continue

                val hash = parts.getOrNull(1)?.trim()
                    ?: ""

                if (hash.isNotEmpty() &&
                    !FluxGuard.validHash(hash)
                ) {
                    continue
                }

                result.add(FluxQueuedItem(canonical, hash))
            }

            result

        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear(dir: File) {

        try {
            file(dir).delete()
        } catch (_: Exception) {
        }
    }
}

/**
 * Completed-download history (owner round 6: "the file is
 * already there in device, but its history isn't
 * appearing"). A transfer that finishes in the background
 * after the Activity is destroyed publishes correctly to
 * Downloads/Flux but previously left no trace in the UI:
 * the durable session is (correctly) discarded on success
 * and the relaunch showed an idle screen. This store
 * records every publication so Done persists across
 * relaunch/process death. Capped; newest retained.
 */
data class FluxHistoryEntry(
    val url: String,
    val displayName: String,
    val bytes: Long,
    val sha256: String,
    val completedAtMillis: Long
)

object FluxDownloadHistoryStore {

    const val FILE_NAME = "download-history.txt"

    const val MAX_ENTRIES = 50

    private fun file(dir: File): File = File(dir, FILE_NAME)

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun decode(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())

    @Synchronized
    fun load(dir: File): List<FluxHistoryEntry> {

        return try {

            val target = file(dir)
            if (!target.isFile) return emptyList()

            val lines = target
                .readLines(StandardCharsets.UTF_8)
                .filter { it.isNotBlank() }

            if (lines.firstOrNull() !=
                "flux-download-history-v1"
            ) {
                return emptyList()
            }

            val result = mutableListOf<FluxHistoryEntry>()

            for (line in lines.drop(1)) {

                if (!line.startsWith("entry=")) continue

                val parts = line.substring(6).split("\t")
                if (parts.size != 5) continue

                val url = decode(parts[0])
                if (!url.startsWith("https://")) continue

                val bytes = parts[2].toLongOrNull()
                    ?: continue
                if (bytes < 0L) continue

                val sha = parts[3]
                if (!FluxGuard.validHash(sha)) continue

                val at = parts[4].toLongOrNull() ?: continue

                result.add(
                    FluxHistoryEntry(
                        url = url,
                        displayName = decode(parts[1])
                            .ifBlank { "download" },
                        bytes = bytes,
                        sha256 = sha,
                        completedAtMillis = at
                    )
                )
            }

            result.takeLast(MAX_ENTRIES)

        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun append(dir: File, entry: FluxHistoryEntry) {

        val entries = (load(dir) + entry)
            .takeLast(MAX_ENTRIES)

        val text = buildString {

            appendLine("flux-download-history-v1")

            for (e in entries) {

                appendLine(
                    "entry=" +
                        encode(e.url) + "\t" +
                        encode(e.displayName) + "\t" +
                        e.bytes + "\t" +
                        e.sha256 + "\t" +
                        e.completedAtMillis
                )
            }
        }

        dir.mkdirs()

        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(text, StandardCharsets.UTF_8)

        if (!tmp.renameTo(file(dir))) {
            file(dir).writeText(text, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    @Synchronized
    fun clear(dir: File) {

        try {
            file(dir).delete()
        } catch (_: Exception) {
        }
    }
}
