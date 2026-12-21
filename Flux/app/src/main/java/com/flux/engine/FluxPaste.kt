package com.flux.engine

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * F5.5 paste/share/batch parsing (P16 SS10).
 *
 * Explicit-action only: this parser runs solely when the
 * user presses Paste & Download (or shares text into the
 * app). It never monitors the clipboard continuously and
 * never auto-begins arbitrary shared content without
 * validation.
 *
 * Policy:
 * - One URL per line; blank lines ignored.
 * - HTTPS only. HTTP and every other scheme are rejected
 *   — arbitrary URI schemes are never opened (SS10).
 * - URLs carrying credentials (userinfo) are rejected,
 *   mirroring the existing download entry policy.
 * - Duplicates WITHIN the batch are always removed.
 * - Duplicates against already-queued downloads follow
 *   [FluxDuplicatePolicy]: skip by default (counted in
 *   the result), or enqueue anyway when configured.
 */
enum class FluxPasteInvalidReason {
    MALFORMED,
    UNSUPPORTED_SCHEME,
    CREDENTIALS_NOT_ALLOWED
}

enum class FluxDuplicatePolicy {
    SKIP_EXISTING,
    ENQUEUE_ANYWAY
}

data class FluxPasteInvalid(

    val line: String,

    val reason: FluxPasteInvalidReason

)

data class FluxPasteResult(

    /** Canonical HTTPS URLs ready to enqueue immediately. */
    val valid: List<String>,

    val invalid: List<FluxPasteInvalid>,

    /** Exact duplicates removed inside the batch. */
    val duplicatesInBatch: Int,

    /** Valid URLs skipped because already queued. */
    val skippedExisting: Int

)

object FluxPasteParser {

    /**
     * F8.1 review fix (I-1): explicit typed input wins;
     * the clipboard snapshot is only a fallback when the
     * field is blank. (Previously any non-empty clipboard
     * silently overrode what the user typed.)
     */
    fun chooseInput(typed: String, clipboard: String): String =
        if (typed.isNotBlank()) typed else clipboard

    fun parse(
        text: String,
        existing: Set<String> = emptySet(),
        policy: FluxDuplicatePolicy =
            FluxDuplicatePolicy.SKIP_EXISTING
    ): FluxPasteResult {

        val existingCanonical = existing.mapNotNull {
            it.toHttpUrlOrNull()?.toString() ?: it
        }.toSet()

        val valid = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        val invalid = mutableListOf<FluxPasteInvalid>()
        var duplicatesInBatch = 0
        var skippedExisting = 0

        for (rawLine in text.lines()) {

            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // Explicit scheme gate: anything declaring a
            // non-HTTPS scheme is rejected as such, never
            // opened (SS10). Scheme-less text falls through
            // to URL parsing and fails as malformed.
            val scheme = line.substringBefore("://")
                .takeIf {
                    line.contains("://") &&
                        it.matches(
                            Regex("[a-zA-Z][a-zA-Z0-9+.-]*")
                        )
                }
                ?.lowercase()

            if (scheme != null && scheme != "https") {
                invalid.add(
                    FluxPasteInvalid(
                        line,
                        FluxPasteInvalidReason.UNSUPPORTED_SCHEME
                    )
                )
                continue
            }

            val url = line.toHttpUrlOrNull()

            if (url == null) {
                invalid.add(
                    FluxPasteInvalid(
                        line, FluxPasteInvalidReason.MALFORMED
                    )
                )
                continue
            }

            if (!url.isHttps) {
                invalid.add(
                    FluxPasteInvalid(
                        line,
                        FluxPasteInvalidReason.UNSUPPORTED_SCHEME
                    )
                )
                continue
            }

            if (url.username.isNotEmpty() ||
                url.password.isNotEmpty()
            ) {
                invalid.add(
                    FluxPasteInvalid(
                        line,
                        FluxPasteInvalidReason
                            .CREDENTIALS_NOT_ALLOWED
                    )
                )
                continue
            }

            val canonical = url.toString()

            if (!seen.add(canonical)) {
                duplicatesInBatch++
                continue
            }

            if (policy ==
                FluxDuplicatePolicy.SKIP_EXISTING &&
                canonical in existingCanonical
            ) {
                skippedExisting++
                continue
            }

            valid.add(canonical)
        }

        return FluxPasteResult(
            valid = valid,
            invalid = invalid,
            duplicatesInBatch = duplicatesInBatch,
            skippedExisting = skippedExisting
        )
    }
}
