package com.flux.engine

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * F4.11 durable transfer session (owner device report:
 * clearing the app from recents lost the whole transfer
 * with no trace). Persisted across process death in
 * app-private storage: final URL, strong validator,
 * expected size, stage file name and conservative
 * completed-coverage intervals. The stage BYTES live in
 * the stage file itself; this record only describes them.
 *
 * Format is a tiny line-based text format (no JSON
 * dependency). Parsing is fail-closed: any malformed
 * content yields null (caller discards the orphan stage
 * and starts fresh). Nothing here is trusted blindly —
 * the engine revalidates identity against the server and
 * clamps/validates coverage before resuming.
 */
data class FluxTransferSession(
    val url: String,
    val etag: String?,
    val totalBytes: Long,
    val stageFileName: String,
    val coverage: List<FluxCoverageInterval>,

    // Round 12 step 2: direct-mode transfers write into a
    // pending MediaStore item in Downloads/Flux; this is
    // that item's content URI (string form), persisted so
    // resume-after-death reopens the same destination.
    // Optional for v1 compatibility: null = private stage.
    val destinationUri: String? = null,

    // Round 10 (background-kill trace loss): Last-Modified
    // companion validator. Servers of very large files
    // often send no strong ETag; without any persisted
    // validator, durable resume always mismatched and
    // restarted from zero. Optional for v1 compatibility:
    // records written before this field load as null.
    val lastModified: String? = null
) {

    val coveredBytes: Long
        get() = coverage.sumOf { it.length }
}

object FluxTransferSessionStore {

    const val FILE_NAME = "transfer-session.txt"

    const val STAGE_FILE_NAME = "active.partial"

    /** The record after another download was started. */
    const val RETIRED_NAME = "transfer-session-old.txt"

    private val STAGE_NAME_PATTERN =
        Regex("""[A-Za-z0-9._-]+""")

    private fun file(dir: File): File =
        File(dir, FILE_NAME)

    fun save(dir: File, session: FluxTransferSession) {

        val tmp = File(dir, "$FILE_NAME.tmp")

        val text = buildString {

            appendLine("flux-transfer-session-v1")
            appendLine(
                "url=" + URLEncoder.encode(
                    session.url,
                    StandardCharsets.UTF_8.name()
                )
            )
            appendLine(
                "etag=" + (session.etag?.let {
                    URLEncoder.encode(
                        it,
                        StandardCharsets.UTF_8.name()
                    )
                } ?: "-")
            )
            appendLine(
                "modified=" + (session.lastModified?.let {
                    URLEncoder.encode(
                        it,
                        StandardCharsets.UTF_8.name()
                    )
                } ?: "-")
            )
            if (session.destinationUri != null) {
                appendLine(
                    "destination=" + URLEncoder.encode(
                        session.destinationUri,
                        StandardCharsets.UTF_8.name()
                    )
                )
            }
            appendLine("total=${session.totalBytes}")
            appendLine("stage=${session.stageFileName}")
            appendLine(
                "coverage=" + session.coverage.joinToString(",") {
                    "${it.start}-${it.endExclusive}"
                }
            )
        }

        dir.mkdirs()
        tmp.writeText(text, StandardCharsets.UTF_8)
        // Rename over the previous record; fall back to a
        // direct write if the rename is refused.
        if (!tmp.renameTo(file(dir))) {
            file(dir).writeText(text, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    /** Keeps the record for the user, without offering it first. */
    fun retire(dir: File) {
        if (file(dir).isFile) {
            file(dir).renameTo(File(dir, RETIRED_NAME))
        }
    }

    fun load(
        dir: File,
        name: String = FILE_NAME
    ): FluxTransferSession? {

        return try {

            val target = File(dir, name)
            if (!target.isFile) return null

            val lines = target
                .readLines(StandardCharsets.UTF_8)
                .filter { it.isNotBlank() }

            if (lines.firstOrNull() !=
                "flux-transfer-session-v1"
            ) {
                return null
            }

            val fields = HashMap<String, String>()

            for (line in lines.drop(1)) {

                val eq = line.indexOf('=')
                if (eq <= 0) return null
                fields[line.substring(0, eq)] =
                    line.substring(eq + 1)
            }

            val url = URLDecoder.decode(
                fields["url"] ?: return null,
                StandardCharsets.UTF_8.name()
            )

            if (!url.startsWith("https://")) return null

            val etagRaw = fields["etag"] ?: return null
            val etag = if (etagRaw == "-") {
                null
            } else {
                URLDecoder.decode(
                    etagRaw,
                    StandardCharsets.UTF_8.name()
                )
            }

            val modifiedRaw = fields["modified"]
            val lastModified = if (
                modifiedRaw == null || modifiedRaw == "-"
            ) {
                null
            } else {
                URLDecoder.decode(
                    modifiedRaw,
                    StandardCharsets.UTF_8.name()
                )
            }

            // Round 12 step 2 (optional, v1-compatible):
            // absent destination loads as null (stage
            // mode), exactly like lastModified.
            val destinationRaw = fields["destination"]
            val destinationUri = if (
                destinationRaw == null ||
                destinationRaw == "-"
            ) {
                null
            } else {
                URLDecoder.decode(
                    destinationRaw,
                    StandardCharsets.UTF_8.name()
                )
            }

            val total = fields["total"]
                ?.toLongOrNull()
                ?: return null

            if (total < 0L) return null

            val stage = fields["stage"] ?: return null

            if (!STAGE_NAME_PATTERN.matches(stage) ||
                stage.contains("..")
            ) {
                return null
            }

            val coverageRaw = fields["coverage"]
                ?: return null

            val coverage = if (coverageRaw.isEmpty()) {

                emptyList()

            } else {

                coverageRaw.split(",").map { part ->

                    val dash = part.indexOf('-')
                    if (dash <= 0) return null

                    val start = part.substring(0, dash)
                        .toLongOrNull() ?: return null
                    val end = part.substring(dash + 1)
                        .toLongOrNull() ?: return null

                    if (end <= start || end > total) {
                        return null
                    }

                    FluxCoverageInterval(start, end)
                }
            }

            FluxTransferSession(
                url = url,
                etag = etag,
                totalBytes = total,
                stageFileName = stage,
                coverage = FluxCoverage.normalize(coverage),
                lastModified = lastModified,
                destinationUri = destinationUri
            )

        } catch (e: Exception) {
            null
        }
    }

    fun clear(dir: File) {

        try {
            file(dir).delete()
        } catch (_: Exception) {
        }
    }
}
