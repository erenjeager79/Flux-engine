package com.flux.engine

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Owner round 9 (dl.bin defect): files downloaded from
 * endpoint URLs (path basename like "dl", name carried
 * only in Content-Disposition or a query parameter)
 * were published as "dl.bin", while DM Pro / 1DM showed
 * the real names and the file only played after a manual
 * rename to .mp4. Android's URLUtil.guessFileName is too
 * weak for this: its Content-Disposition parsing knows
 * no RFC 5987 filename*, no query names, and it appends
 * ".bin" whenever the MIME type maps to no extension.
 *
 * Resolution order (first usable wins):
 *  1. Content-Disposition filename* (RFC 5987, decoded)
 *  2. Content-Disposition filename (quoted or token)
 *  3. Query parameter named file/filename/name/file_name
 *  4. Final (post-redirect) URL path basename
 *  5. Requested URL path basename
 *
 * The winner's extension is then corrected from the
 * MIME type when it is missing or the generic ".bin":
 * a video/mp4 payload named "dl" publishes as "dl.mp4",
 * playable without manual renaming. Truly unknown types
 * keep the honest ".bin" fallback.
 *
 * Pure JVM (no Android APIs) so the contract is unit
 * testable; callers still pass the result through
 * FluxSafeName.sanitize (names remain untrusted input).
 */
object FluxFileNameResolver {

    private val genericStems = setOf(
        "", "download", "downloadfile", "index", "default"
    )

    private val queryKeys = listOf(
        "filename", "file_name", "file", "name"
    )

    private val mimeExtensions = mapOf(
        "video/mp4" to "mp4",
        "video/x-matroska" to "mkv",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/x-matroska" to "mka",
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "application/zip" to "zip",
        "application/x-rar-compressed" to "rar",
        "application/vnd.rar" to "rar",
        "application/x-7z-compressed" to "7z",
        "application/pdf" to "pdf",
        "application/octet-stream" to "bin"
    )

    fun resolve(

        contentDisposition: String?,

        finalUrl: String?,

        requestedUrl: String?,

        mimeType: String?

    ): String {

        val candidates = listOfNotNull(

            fromContentDispositionStar(contentDisposition),

            fromContentDisposition(contentDisposition),

            fromQuery(finalUrl),

            fromPath(finalUrl),

            fromQuery(requestedUrl),

            fromPath(requestedUrl)
        )

        val named = candidates.firstOrNull {
            isUsableName(it)
        }

        val stem = named ?: "download"

        return withCorrectedExtension(stem, mimeType)
    }

    // --- sources -------------------------------------------------

    private fun fromContentDispositionStar(
        header: String?
    ): String? {

        if (header.isNullOrBlank()) return null

        // filename*=UTF-8''percent%20encoded%20name.mp4
        val marker = "filename*="
        val at = header.indexOf(marker, ignoreCase = true)
        if (at < 0) return null

        val rest = header.substring(at + marker.length)
            .substringBefore(';').trim().trim('"')

        // RFC 5987: charset'language'percent-encoded-value.
        val firstQuote = rest.indexOf('\'')
        val secondQuote = if (firstQuote >= 0) {
            rest.indexOf('\'', firstQuote + 1)
        } else {
            -1
        }
        val payload = if (secondQuote >= 0) {
            rest.substring(secondQuote + 1)
        } else {
            rest
        }

        val decoded = percentDecode(payload)
        return decoded.takeIf { it.isNotBlank() }
    }

    private fun fromContentDisposition(
        header: String?
    ): String? {

        if (header.isNullOrBlank()) return null

        val marker = "filename="
        val at = header.indexOf(marker, ignoreCase = true)
        if (at < 0) return null

        var rest = header.substring(at + marker.length)
            .trim()

        // Skip the tail of a filename*= match already lost
        // above (handled by the star parser first).
        val named = if (rest.startsWith("\"")) {

            val end = rest.indexOf('"', 1)
            if (end > 1) rest.substring(1, end)
            else rest.trim('"')
        } else {

            rest.substringBefore(';').trim()
        }

        val decoded = percentDecode(named)
        return basenameOf(decoded)
            ?.takeIf { it.isNotBlank() }
    }

    private fun fromQuery(url: String?): String? {

        if (url.isNullOrBlank()) return null

        val query = url.substringAfter('?', "")
            .substringBefore('#')
        if (query.isBlank()) return null

        val params = query.split('&').mapNotNull { part ->

            val eq = part.indexOf('=')
            if (eq <= 0) null
            else part.substring(0, eq)
                .lowercase() to part.substring(eq + 1)
        }.toMap()

        for (key in queryKeys) {

            val raw = params[key] ?: continue
            val decoded = percentDecode(raw)

            basenameOf(decoded)
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }

        return null
    }

    private fun fromPath(url: String?): String? {

        if (url.isNullOrBlank()) return null

        val path = url.substringBefore('?')
            .substringBefore('#')

        val base = path.substringAfterLast('/')
        if (base.isBlank()) return null

        return basenameOf(percentDecode(base))
    }

    // --- helpers -------------------------------------------------

    private fun basenameOf(value: String?): String? {

        if (value.isNullOrBlank()) return null

        val base = value.replace('\\', '/')
            .substringAfterLast('/')
            .trim().trim('"').trim()

        return base.takeIf { it.isNotEmpty() }
    }

    private fun isUsableName(candidate: String): Boolean {

        val stem = candidate.substringBeforeLast('.', candidate)

        // "dl" alone is an endpoint, not a name — but it is
        // still better than nothing when nothing else
        // exists, and the extension fix below makes it
        // playable (dl.mp4). Only fully generic stems
        // (download/index/...) defer to later sources.
        return stem.lowercase() !in genericStems
    }

    private fun withCorrectedExtension(
        candidate: String,
        mimeType: String?
    ): String {

        val dot = candidate.lastIndexOf('.')
        val hasExt = dot > 0 &&
            candidate.length - dot in 2..11 &&
            candidate.substring(dot + 1)
                .all { it.isLetterOrDigit() }

        val ext = if (hasExt) {
            candidate.substring(dot + 1).lowercase()
        } else {
            null
        }

        val mimeExt = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?.let { mimeExtensions[it] }

        return when {

            ext != null && ext != "bin" -> candidate

            mimeExt != null && mimeExt != "bin" -> {

                if (ext == "bin") {

                    candidate.substring(0, dot) +
                        "." + mimeExt

                } else {

                    "$candidate.$mimeExt"
                }
            }

            ext != null -> candidate

            else -> "$candidate.bin"
        }
    }

    /**
     * Percent-decoding only (no '+' -> space form rules:
     * filenames and CD parameters are not form data).
     * Malformed sequences pass through unchanged.
     */
    private fun percentDecode(value: String): String {

        if (!value.contains('%')) return value

        val out = ByteArrayOutputStream(value.length)
        var i = 0

        while (i < value.length) {

            val ch = value[i]

            if (ch == '%' && i + 2 < value.length) {

                val hex = value.substring(i + 1, i + 3)
                val byte = hex.toIntOrNull(16)

                if (byte != null) {
                    out.write(byte)
                    i += 3
                    continue
                }
            }

            out.write(ch.toString()
                .toByteArray(StandardCharsets.UTF_8))
            i++
        }

        return out.toString(StandardCharsets.UTF_8.name())
    }
}
