package com.flux.engine.ui

import com.flux.engine.FluxNotificationPolicy
import kotlin.math.ceil

/**
 * F5.2 immutable download card model (P16 SS06), display
 * mathematics (P16 SS07, verbatim), honest state labels,
 * and the snapshot-to-model mapping.
 *
 * Models are built from authoritative controller snapshots
 * ([FluxCardSnapshot]); eligibility flags travel with the
 * snapshot and are re-validated by the controller at
 * execution time (SS06) — the UI never infers permission
 * from widget visibility.
 */
data class FluxDownloadCardModel(

    val id: String,

    val displayName: String,

    val stateLabel: String,

    val downloadedBytes: Long,

    val totalBytes: Long?,

    val currentBytesPerSecond: Double?,

    val averageBytesPerSecond: Double?,

    val etaSeconds: Long?,

    val activeWorkers: Int,

    val canPause: Boolean,

    val canResume: Boolean,

    val canCancel: Boolean,

    val canRetry: Boolean,

    val canOpen: Boolean,

    /** Owner round 7: delete the published file from
     *  Downloads/Flux. Only Done/history cards grant it. */
    val canDelete: Boolean = false

)

/** P16 SS07 display mathematics, verbatim semantics. */
object FluxDisplayMath {

    fun progress(
        completedBytes: Long,
        totalBytes: Long?
    ): Float? {

        if (totalBytes == null) return null

        if (totalBytes <= 0L) return null

        if (completedBytes < 0L) return null

        if (completedBytes > totalBytes) return null

        return (
            completedBytes.toDouble() /
                totalBytes.toDouble()
            ).toFloat().coerceIn(0f, 1f)
    }

    fun etaSeconds(
        completedBytes: Long,
        totalBytes: Long?,
        stableBytesPerSecond: Double?
    ): Long? {

        if (totalBytes == null) return null

        if (totalBytes < 0L) return null

        if (completedBytes < 0L) return null

        if (completedBytes > totalBytes) return null

        val remaining = totalBytes - completedBytes

        if (remaining == 0L) return 0L

        val rate = stableBytesPerSecond
            ?: return null

        if (!rate.isFinite() || rate <= 0.0) {
            return null
        }

        val estimate =
            remaining.toDouble() / rate

        if (!estimate.isFinite()) return null

        if (estimate >= Long.MAX_VALUE.toDouble()) {
            return null
        }

        return ceil(estimate).toLong()
    }
}

/**
 * Authoritative snapshot the controller publishes to the
 * UI. Unknown values stay null (rendered honestly as
 * indeterminate / unavailable) rather than invented.
 */
data class FluxCardSnapshot(

    val id: String,

    val state: String,

    val displayName: String?,

    val downloadedBytes: Long,

    val totalBytes: Long?,

    val currentBytesPerSecond: Double?,

    val averageBytesPerSecond: Double?,

    val stableBytesPerSecond: Double?,

    val activeWorkers: Int,

    val canPause: Boolean,

    val canResume: Boolean,

    val canCancel: Boolean,

    val canRetry: Boolean,

    val canOpen: Boolean

)

object FluxCardLabels {

    /**
     * Explicit honest labels (SS07). Verification and
     * saving are distinct states; a zero ETA never implies
     * them (the label comes from state, not arithmetic).
     */
    fun stateLabel(state: String): String = when (state) {

        "CREATED", "QUEUED" -> "Queued"
        "RESOLVING" -> "Resolving"
        "CONNECTING" -> "Connecting"
        "DOWNLOADING" -> "Downloading"
        "WAITING_FOR_NETWORK" -> "Waiting for network"
        "WAITING_FOR_STORAGE" -> "Waiting for storage"
        "RETRY_WAIT", "RETRYING" -> "Retrying"
        "VERIFYING" -> "Verifying"
        "PUBLISHING", "SAVING" -> "Saving"
        "PAUSING", "PAUSED" -> "Paused"
        "COMPLETED" -> "Completed"
        "FAILED" -> "Failed"
        "CANCELLED" -> "Cancelled"
        else -> state.replace('_', ' ')
            .lowercase()
            .replaceFirstChar { it.uppercase() }
    }

    fun sizeLabel(model: FluxDownloadCardModel): String {

        val done = formatBytes(model.downloadedBytes)
        val total = model.totalBytes
            ?: return done

        return "$done / ${formatBytes(total)}"
    }

    fun speedLabel(model: FluxDownloadCardModel): String {

        val current = model.currentBytesPerSecond
        if (current != null && current.isFinite() &&
            current >= 0.0
        ) {
            return "${formatRate(current)}/s"
        }

        if (model.stateLabel == "Completed") {

            // Owner round 7 cosmetic: a finished transfer
            // has no speed; "Calculating speed" was a lie.
            return "Size checked"
        }

        val average = model.averageBytesPerSecond
        if (average != null && average.isFinite() &&
            average >= 0.0
        ) {
            return "avg ${formatRate(average)}/s"
        }

        return "Calculating speed"
    }

    fun etaLabel(model: FluxDownloadCardModel): String? {

        val eta = model.etaSeconds ?: return null

        return when {

            eta < 60L -> "${eta}s left"
            eta < 3600L -> "${eta / 60L}m left"
            else -> "${eta / 3600L}h left"
        }
    }

    internal fun formatBytes(bytes: Long): String {

        val value = bytes.coerceAtLeast(0L)

        return when {

            value < 1_024L -> "$value B"
            value < 1_024L * 1_024L ->
                "${value / 1_024L} KiB"

            value < 1_024L * 1_024L * 1_024L ->
                "${value / (1_024L * 1_024L)} MiB"

            else ->
                "${value / (1_024L * 1_024L * 1_024L)} GiB"
        }
    }

    internal fun formatRate(bytesPerSecond: Double): String {

        val value = bytesPerSecond.coerceAtLeast(0.0)

        return when {

            value < 1_024.0 -> "${value.toLong()} B"
            value < 1_024.0 * 1_024.0 ->
                "${(value / 1_024.0).toInt()} KiB"

            value < 1_024.0 * 1_024.0 * 1_024.0 ->
                "${(value / (1_024.0 * 1_024.0)).toInt()} MiB"

            else ->
                "${(value / (1_024.0 * 1_024.0 * 1_024.0)).toInt()} GiB"
        }
    }
}

object FluxDownloadCardMapper {

    fun model(snapshot: FluxCardSnapshot):
        FluxDownloadCardModel {

        // Redaction reuse (P14): the display name is the
        // sanitized short label or a generic fallback —
        // sensitive URLs never reach card text through
        // control characters or unbounded length.
        val safeName = FluxNotificationPolicy
            .sanitizeName(snapshot.displayName)
            ?: "Download"

        return FluxDownloadCardModel(
            id = snapshot.id,
            displayName = safeName,
            stateLabel = FluxCardLabels.stateLabel(
                snapshot.state
            ),
            downloadedBytes =
                snapshot.downloadedBytes.coerceAtLeast(0L),
            totalBytes = snapshot.totalBytes,
            currentBytesPerSecond =
                snapshot.currentBytesPerSecond,
            averageBytesPerSecond =
                snapshot.averageBytesPerSecond,
            etaSeconds = FluxDisplayMath.etaSeconds(
                completedBytes = snapshot.downloadedBytes,
                totalBytes = snapshot.totalBytes,
                stableBytesPerSecond =
                    snapshot.stableBytesPerSecond
            ),
            activeWorkers =
                snapshot.activeWorkers.coerceAtLeast(0),
            canPause = snapshot.canPause,
            canResume = snapshot.canResume,
            canCancel = snapshot.canCancel,
            canRetry = snapshot.canRetry,
            canOpen = snapshot.canOpen
        )
    }
}
