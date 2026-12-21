package com.flux.engine

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.flux.engine.ui.FluxDownloadCardModel
import com.flux.engine.ui.FluxDownloadsModels
import com.flux.engine.ui.FluxDownloadsScreen
import com.flux.engine.ui.FluxPasteBar
import com.flux.engine.ui.theme.FluxPalette
import com.flux.engine.ui.theme.FluxTheme
import java.io.File
import kotlinx.coroutines.delay

/**
 * P16 hosting step: the Compose downloads list, reachable
 * from the legacy UI ("Downloads list (Compose)" button).
 * The legacy Views activity remains the launcher until
 * the owner round-7 retest passes — flipping the launcher
 * is then a one-line manifest change.
 *
 * Data flow mirrors the legacy monitor: every 500 ms the
 * models are rebuilt from the authoritative sources
 * (controller snapshot + persisted queue + Done history).
 * The stores are tiny line-based files (queue: waiting
 * items; history: <= 50 entries), so polling them here is
 * acceptable v1; the controller snapshot stays the
 * authority for the active card.
 *
 * Actions: Pause/Resume/Cancel on the active card route
 * to the process-scoped controller (same surface the
 * legacy UI uses); Cancel on a queued card removes that
 * item from the persisted queue. Cancelling the active
 * transfer from here does not set the legacy
 * user-discard flag, so its stage is preserved for the
 * next launch's resume offer — deliberate, documented.
 */
class FluxDownloadsActivity : ComponentActivity() {

    private fun storeDir(): File =
        File(noBackupFilesDir, "transfer-session")

    private fun buildModels():
        List<FluxDownloadCardModel> {

        val dir = storeDir()

        val active = try {

            FluxTaskRegistry.controller.cardSnapshot(null)

        } catch (_: Exception) {

            null
        }

        val queued = try {

            FluxTransferQueueStore.load(dir)

        } catch (_: Exception) {

            emptyList()
        }

        val history = try {

            FluxDownloadHistoryStore.load(dir)

        } catch (_: Exception) {

            emptyList()
        }

        return FluxDownloadsModels.build(active, queued, history)
    }

    private fun removeQueuedById(id: String) {

        val dir = storeDir()

        val queued = try {

            FluxTransferQueueStore.load(dir)

        } catch (_: Exception) {

            return
        }

        val remaining = queued.filter {
            FluxDownloadsModels.queuedId(it.url) != id
        }

        if (remaining.size != queued.size) {

            try {
                FluxTransferQueueStore.save(dir, remaining)
            } catch (_: Exception) {
            }
        }
    }

    private fun enqueue(urls: List<String>) {

        if (urls.isEmpty()) return

        val dir = storeDir()

        val queued = try {

            FluxTransferQueueStore.load(dir).toMutableList()

        } catch (_: Exception) {

            mutableListOf()
        }

        val known = queued.map { it.url }.toMutableSet()

        for (url in urls) {

            if (known.add(url)) {

                queued.add(FluxQueuedItem(url))
            }
        }

        try {
            FluxTransferQueueStore.save(dir, queued)
        } catch (_: Exception) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        setContent {

            FluxTheme {

                DownloadsHost(
                    initialModels = buildModels(),

                    onPause = { id -> onActiveAction(id) { it.pause() } },

                    onResume = { id -> onActiveAction(id) { it.resume() } },

                    onCancel = { id -> onCancelAction(id) },

                    onEnqueue = { urls -> enqueue(urls) }
                )
            }
        }
    }

    /** Pause/Resume only ever apply to the active card. */
    private fun onActiveAction(
        id: String,
        action: (FluxEngine) -> Unit
    ) {

        val controller = FluxTaskRegistry.controller
        val snapshot = controller.cardSnapshot(null)
            ?: return

        if (snapshot.id != id) return

        controller.active?.let(action)
    }

    private fun onCancelAction(id: String) {

        val controller = FluxTaskRegistry.controller
        val snapshot = controller.cardSnapshot(null)

        if (snapshot != null && snapshot.id == id) {

            controller.cancelActive()

        } else {

            removeQueuedById(id)
        }
    }

    @Composable
    private fun DownloadsHost(

        initialModels: List<FluxDownloadCardModel>,

        onPause: (String) -> Unit,

        onResume: (String) -> Unit,

        onCancel: (String) -> Unit,

        onEnqueue: (List<String>) -> Unit

    ) {

        var models by remember {
            mutableStateOf(initialModels)
        }

        LaunchedEffect(Unit) {

            while (true) {

                delay(500L)
                models = buildModels()
            }
        }

        // PasteBar's duplicate policy compares canonical
        // URLs — feed it the persisted queue URLs, not ids.
        val queuedUrls = remember(models) {

            try {

                FluxTransferQueueStore
                    .load(storeDir())
                    .map { it.url }
                    .toSet()

            } catch (_: Exception) {

                emptySet()
            }
        }

        Column(

            modifier = Modifier
                .fillMaxSize()
                .background(FluxPalette.Background)
                .padding(12.dp)

        ) {

            Text(
                text = "FLUX — Downloads",
                color = FluxPalette.Text,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            FluxPasteBar(

                existingUrls = queuedUrls,

                onEnqueue = onEnqueue
            )

            if (models.isEmpty()) {

                Text(
                    text = "No downloads yet",
                    color = FluxPalette.SecondaryText,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }

            FluxDownloadsScreen(

                models = models,

                onPause = onPause,

                onResume = onResume,

                onCancel = onCancel,

                onRetry = {},

                onOpen = {}

            )
        }
    }
}
