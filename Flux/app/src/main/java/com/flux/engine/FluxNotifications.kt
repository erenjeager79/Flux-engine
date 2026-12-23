package com.flux.engine

/**
 * F4.7 notification policy (P14): pure decision logic,
 * unit-testable without Android.
 *
 * Redaction invariant (N-08): notification text carries only
 * the sanitized display name and counts — never the URL, host
 * (beyond what the display name itself contains), credentials,
 * or storage paths.
 *
 * Throttling invariant (P14 SS09): progress notifications
 * refresh at most once per [MIN_UPDATE_MS] and only when the
 * displayed percentage actually changes; terminal/actioning
 * updates always pass.
 */
object FluxNotificationPolicy {

    const val MIN_UPDATE_MS = 300L

    data class Rendered(
        val title: String,
        val body: String,
        val progressPercent: Int?
    )

    private const val MAX_BODY_BYTES = 120

    /**
     * Sanitizes a display name for notification text:
     * single line, no control characters, bounded length.
     * Returns null for blank/unsupported names so callers
     * can fall back to a generic title.
     */
    fun sanitizeName(name: String?): String? {

        if (name == null) return null

        val cleaned = name
            .map { ch ->
                if (ch.code < 0x20 || ch.code == 0x7F) {
                    ' '
                } else {
                    ch
                }
            }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleaned.isEmpty()) return null

        val bytes = cleaned.toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_BODY_BYTES) return cleaned

        var end = MAX_BODY_BYTES

        // Walk back over continuation bytes to the lead
        // byte of the last (possibly partial) character.
        while (end > 0 &&
            (bytes[end - 1].toInt() and 0xC0) == 0x80
        ) {
            end--
        }

        if (end > 0) {

            val lead = bytes[end - 1].toInt() and 0xFF

            val expected = when {

                lead and 0xE0 == 0xC0 -> 2
                lead and 0xF0 == 0xE0 -> 3
                lead and 0xF8 == 0xF0 -> 4
                else -> 1
            }

            // Bytes available from the lead byte to the
            // budget end. If the character is cut short,
            // drop it entirely (never emit a replacement
            // character into UI text); otherwise keep the
            // full budget slice through the complete char.
            val available = MAX_BODY_BYTES - (end - 1)
            end = if (available < expected) {
                end - 1
            } else {
                MAX_BODY_BYTES
            }
        }

        return String(bytes, 0, end, Charsets.UTF_8).trimEnd()
    }

    fun render(
        displayName: String?,
        state: String,
        downloaded: Long,
        total: Long?,
        cancelled: Boolean = false,
        failed: Boolean = false
    ): Rendered {

        val name = sanitizeName(displayName) ?: "Download"

        val percent = when {

            total != null && total > 0L ->
                ((downloaded.coerceAtLeast(0L) * 100L) /
                    total).toInt().coerceIn(0, 100)

            else -> null
        }

        val title = when {

            failed -> "$name — failed"
            cancelled -> "$name — cancelled"
            state in setOf("PAUSED", "PAUSING") -> "$name — paused"
            state == "DONE" -> "$name — finished"
            state == "WAITING" -> "$name — waiting for network"
            state == "PUBLISHING" -> "$name — checking the file"
            percent != null -> "$name — $percent%"
            else -> "$name — downloading"
        }

        val body = when {

            percent != null && total != null ->
                "${formatBytes(downloaded)} of ${formatBytes(total)}"

            total != null -> "of ${formatBytes(total)}"

            else -> formatBytes(downloaded)
        }

        return Rendered(title, body, percent)
    }

    private fun formatBytes(bytes: Long): String {

        val value = bytes.coerceAtLeast(0L)

        return when {

            value < 1_024L -> "$value B"
            value < 1_024L * 1_024L ->
                "${value / 1_024L} KiB"

            value < 1_024L * 1_024L * 1_024L ->
                "${value / (1_024L * 1_024L)} MiB"

            else -> "${value / (1_024L * 1_024L * 1_024L)} GiB"
        }
    }
}

/**
 * Update throttle: decides whether a progress refresh may be
 * posted now. Monotonic timestamps are supplied by the
 * caller (SystemClock.elapsedRealtime on Android).
 */
class FluxNotificationThrottle {

    private var initialized = false
    private var lastPostMs: Long = 0L
    private var lastPercent: Int? = null

    @Synchronized
    fun shouldPost(
        nowMs: Long,
        percent: Int?,
        terminal: Boolean = false
    ): Boolean {

        if (terminal || !initialized) {

            initialized = true
            lastPostMs = nowMs
            lastPercent = percent
            return true
        }

        val changed = percent != lastPercent
        val elapsed = nowMs - lastPostMs

        if (changed &&
            elapsed >= FluxNotificationPolicy.MIN_UPDATE_MS
        ) {

            lastPostMs = nowMs
            lastPercent = percent
            return true
        }

        return false
    }
}
