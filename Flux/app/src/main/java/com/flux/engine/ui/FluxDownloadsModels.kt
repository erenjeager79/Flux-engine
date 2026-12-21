package com.flux.engine.ui

import com.flux.engine.FluxHistoryEntry
import com.flux.engine.FluxNotificationPolicy
import com.flux.engine.FluxQueuedItem

/**
 * P16 hosting step: builds the downloads-list models from
 * the three authoritative sources — the live controller
 * snapshot (active card), the persisted FIFO queue
 * (QUEUED cards), and the persisted Done history
 * (COMPLETED cards, newest first). Pure mapping: no
 * Android or Compose types, so the ordering/flag contract
 * is unit-testable on the JVM.
 *
 * Ids are stable across rebuilds for the same underlying
 * item (active = controller token id; queued = URL hash;
 * done = completion time + SHA prefix), which keeps
 * LazyColumn item identity stable while polling.
 *
 * Honest flags v1: queued cards can only be Cancelled
 * (= removed from the persisted queue); Done cards grant
 * canDelete (owner round 7: delete the published file
 * from Downloads/Flux plus its history entry) but no
 * Open (history stores no content URI, so Open would be
 * a lie); Retry/Open on the active card stay false per
 * the controller snapshot.
 */
object FluxDownloadsModels {

    fun build(

        active: FluxCardSnapshot?,

        queued: List<FluxQueuedItem>,

        history: List<FluxHistoryEntry>

    ): List<FluxDownloadCardModel> {

        val models = mutableListOf<FluxDownloadCardModel>()

        if (active != null) {

            models.add(FluxDownloadCardMapper.model(active))
        }

        for (item in queued) {

            models.add(
                FluxDownloadCardModel(
                    id = queuedId(item.url),
                    displayName = safeName(
                        fileNameOf(item.url)
                    ),
                    stateLabel = FluxCardLabels
                        .stateLabel("QUEUED"),
                    downloadedBytes = 0L,
                    totalBytes = null,
                    currentBytesPerSecond = null,
                    averageBytesPerSecond = null,
                    etaSeconds = null,
                    activeWorkers = 0,
                    canPause = false,
                    canResume = false,
                    canCancel = true,
                    canRetry = false,
                    canOpen = false
                )
            )
        }

        // Store order is oldest -> newest (append-then-cap);
        // the list shows newest Done first.
        for (entry in history.asReversed()) {

            models.add(
                FluxDownloadCardModel(
                    id = doneId(entry),
                    displayName = safeName(entry.displayName),
                    stateLabel = FluxCardLabels
                        .stateLabel("COMPLETED"),
                    downloadedBytes = entry.bytes,
                    totalBytes = entry.bytes,
                    currentBytesPerSecond = null,
                    averageBytesPerSecond = null,
                    etaSeconds = 0L,
                    activeWorkers = 0,
                    canPause = false,
                    canResume = false,
                    canCancel = false,
                    canRetry = false,
                    canOpen = false,
                    canDelete = true
                )
            )
        }

        return models
    }

    fun queuedId(url: String): String =
        "q:${url.hashCode()}"

    fun doneId(entry: FluxHistoryEntry): String =
        "done:${entry.completedAtMillis}:" +
            entry.sha256.take(8)

    private fun safeName(name: String): String =
        FluxNotificationPolicy.sanitizeName(name)
            ?: "Download"

    /**
     * Last path segment of the URL (query stripped).
     * Deliberately avoids android.webkit.URLUtil so this
     * stays pure-JVM testable; the legacy UI's URLUtil
     * guess remains the richer variant there.
     */
    internal fun fileNameOf(url: String): String {

        val path = url.substringBefore('?')
            .substringBefore('#')

        val last = path.substringAfterLast('/')

        return last.ifBlank { "download" }
    }
}
