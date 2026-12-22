package com.flux.engine

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Round 10 evidence journal (MASTER-PROMPT SS5b):
 * "killed without trace" class defects were previously
 * undiagnosable because every session save/load/clear
 * failure was swallowed in silence. This append-only,
 * capped, on-device journal records the lifecycle events
 * that decide whether a transfer survives process death:
 * session saves (with source + coverage + validator kind),
 * loads/offers, clears/discards (with reason), preserves,
 * resume mismatches, relaunches and transfer starts.
 * The owner reads the tail from the Diagnostics action.
 *
 * Format: one event per line,
 *   <epochMillis>\t<EVENT>\t<detail>
 * Details are caller-built single-line summaries (tabs
 * and newlines are stripped here regardless). URLs are
 * never journaled whole — callers log host + sizes only.
 * All IO is best-effort: appends happen on the session
 * writer thread / UI thread and must never break the
 * transfer they describe.
 */
object FluxLifecycleJournal {

    const val FILE_NAME = "lifecycle-journal.txt"

    const val MAX_LINES = 200

    private fun file(dir: File): File = File(dir, FILE_NAME)

    @Synchronized
    fun append(dir: File, event: String, detail: String = "") {

        try {

            val line = listOf(
                System.currentTimeMillis().toString(),
                sanitize(event),
                sanitize(detail)
            ).joinToString("\t")

            val kept = readLines(dir)
                .takeLast(MAX_LINES - 1) + line

            dir.mkdirs()
            file(dir).writeText(
                kept.joinToString("\n", postfix = "\n"),
                StandardCharsets.UTF_8
            )

        } catch (_: Exception) {
            // Journaling must never break the transfer.
        }
    }

    /** Newest-free tail: last [maxLines] lines, oldest first. */
    @Synchronized
    fun tail(dir: File, maxLines: Int = 30): List<String> {

        if (maxLines <= 0) return emptyList()

        return try {
            readLines(dir).takeLast(maxLines)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readLines(dir: File): List<String> {

        val target = file(dir)
        if (!target.isFile) return emptyList()

        return target.readLines(StandardCharsets.UTF_8)
            .filter { it.isNotBlank() }
    }

    private fun sanitize(value: String): String =
        value.replace('\t', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
}
