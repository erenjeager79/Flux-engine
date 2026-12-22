package com.flux.engine

import java.nio.charset.StandardCharsets

/**
 * Filename component sanitizer (P15 section 11, task F1.1/F1.8).
 *
 * Server-provided and URL-derived names are untrusted data. This
 * sanitizer removes path separators and control characters,
 * strips bidirectional override/format characters, and truncates
 * by UTF-8 byte budget while protecting simple and compound
 * extensions. Truncation never splits a Unicode code point.
 *
 * This is a filename component sanitizer, not a complete
 * Content-Disposition parser. Reapply it after adding collision
 * suffixes (P15 section 11).
 */
object FluxSafeName {

    private val unsafe =
        Regex("""[\p{Cc}/\\:*?"<>|]""")

    private val bidi =
        Regex("[\u202A-\u202E\u2066-\u2069]")

    private val compound = listOf(
        ".tar.gz",
        ".tar.xz",
        ".tar.bz2",
        ".mkv.zip"
    )

    private fun bytes(value: String): Int {
        return value.toByteArray(StandardCharsets.UTF_8).size
    }

    private fun prefixWithin(value: String, budget: Int): String {

        if (budget <= 0) return ""

        val result = StringBuilder()
        var index = 0
        var used = 0

        while (index < value.length) {

            val codePoint = value.codePointAt(index)
            val text = String(Character.toChars(codePoint))
            val required = bytes(text)

            if (required > budget - used) break

            result.append(text)
            used += required
            index += Character.charCount(codePoint)
        }

        return result.toString()
    }

    fun sanitize(
        proposed: String,
        maximumUtf8Bytes: Int = 180
    ): String {

        require(maximumUtf8Bytes >= 32)

        val cleaned = bidi.replace(
            unsafe.replace(proposed, "_"),
            ""
        ).trim().trim('.')

        val candidate = cleaned.ifBlank {
            "FLUX-download.bin"
        }

        if (bytes(candidate) <= maximumUtf8Bytes) {
            return candidate
        }

        val compoundSuffix = compound.firstOrNull {
            candidate.endsWith(it, ignoreCase = true)
        }

        val separator = candidate.lastIndexOf('.')

        val possibleSuffix = when {
            compoundSuffix != null ->
                candidate.takeLast(compoundSuffix.length)
            separator > 0 ->
                candidate.substring(separator)
            else -> ""
        }

        val suffix =
            if (bytes(possibleSuffix) <= 24) {
                possibleSuffix
            } else {
                ""
            }

        val stem = candidate.dropLast(suffix.length)
        val budget = maximumUtf8Bytes - bytes(suffix)
        val shortened =
            prefixWithin(stem, budget).trimEnd(' ', '.')

        return shortened.ifBlank {
            "download"
        } + suffix
    }
}
