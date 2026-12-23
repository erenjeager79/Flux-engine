package com.flux.engine.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * F5.2 downloads screen (P16 SS06/SS09): immutable models
 * in a LazyColumn keyed by stable task id. Recomposition
 * is driven by snapshot-to-model mapping at the controller
 * boundary, never per network buffer, and unchanged models
 * keep stable identities across frames.
 */
@Composable
fun FluxDownloadsScreen(

    models: List<FluxDownloadCardModel>,

    onPause: (String) -> Unit,

    onResume: (String) -> Unit,

    onCancel: (String) -> Unit,

    onRetry: (String) -> Unit,

    onOpen: (String) -> Unit,

    onDelete: (String, Boolean) -> Unit = { _, _ -> },

    modifier: Modifier = Modifier

) {

    LazyColumn(

        modifier = modifier
            .fillMaxSize()
            .padding(12.dp),

        verticalArrangement = Arrangement.spacedBy(12.dp)

    ) {

        items(
            items = models,
            key = { model -> model.id }
        ) { model ->

            FluxDownloadCard(

                model = model,

                sizeLabel = FluxCardLabels.sizeLabel(model),

                speedLabel = FluxCardLabels.speedLabel(model),

                onPause = { onPause(model.id) },

                onResume = { onResume(model.id) },

                onCancel = { onCancel(model.id) },

                onRetry = { onRetry(model.id) },

                onOpen = { onOpen(model.id) },

                onDelete = { fromStorage ->
                    onDelete(model.id, fromStorage)
                }

            )
        }
    }
}
