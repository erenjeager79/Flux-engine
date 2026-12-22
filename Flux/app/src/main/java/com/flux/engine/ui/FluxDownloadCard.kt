package com.flux.engine.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flux.engine.ui.theme.FluxPalette

/**
 * F5.2 download card (P16 SS04/SS08): reference component
 * completed with progress (determinate only when total is
 * known, indeterminate otherwise), average speed, ETA and
 * worker count. Every control renders only when the
 * controller snapshot grants it — no fake controls.
 */
@Composable
fun FluxDownloadCard(

    model: FluxDownloadCardModel,

    sizeLabel: String,

    speedLabel: String,

    onPause: () -> Unit,

    onResume: () -> Unit,

    onCancel: () -> Unit,

    onRetry: () -> Unit,

    onOpen: () -> Unit,

    // Round 11 (1DM-style): true = also delete the
    // stored file, false = remove from list only.
    onDelete: (deleteFromStorage: Boolean) -> Unit = { _ -> }

) {

    Card(

        modifier = Modifier.fillMaxWidth(),

        colors = CardDefaults.cardColors(

            containerColor = FluxPalette.Card

        )

    ) {

        Column(

            modifier = Modifier.padding(16.dp),

            verticalArrangement =
                Arrangement.spacedBy(8.dp)

        ) {

            Text(

                text = model.displayName,

                color = FluxPalette.Text,

                maxLines = 2,

                overflow = TextOverflow.Ellipsis

            )

            Text(

                text = model.stateLabel,

                color = FluxPalette.SecondaryText

            )

            val progress = FluxDisplayMath.progress(
                model.downloadedBytes,
                model.totalBytes
            )

            if (model.stateLabel == "Queued") {

                // Owner round 7 cosmetic: a waiting item
                // is not progressing — an empty track, not
                // an animated indeterminate bar.
                LinearProgressIndicator(
                    progress = { 0f },
                    modifier = Modifier.fillMaxWidth()
                )

            } else if (progress != null) {

                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth()
                )

            } else {

                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Text(

                text = speedLabel,

                color = FluxPalette.Speed

            )

            Text(

                text = sizeLabel,

                color = FluxPalette.SecondaryText

            )

            val average = model.averageBytesPerSecond
            if (average != null && average.isFinite()) {

                Text(

                    text = "Average " +
                        FluxCardLabels.formatRate(average) +
                        "/s",

                    color = FluxPalette.SecondaryText

                )
            }

            FluxCardLabels.etaLabel(model)?.let { eta ->

                Text(

                    text = eta,

                    color = FluxPalette.SecondaryText

                )
            }

            if (model.activeWorkers > 0) {

                Text(

                    text = "Workers: ${model.activeWorkers}",

                    color = FluxPalette.SecondaryText

                )
            }

            Row(

                horizontalArrangement =
                    Arrangement.spacedBy(4.dp)

            ) {

                if (model.canPause) {

                    TextButton(onClick = onPause) {

                        Text("Pause")

                    }
                }

                if (model.canResume) {

                    TextButton(onClick = onResume) {

                        Text("Resume")

                    }
                }

                if (model.canRetry) {

                    TextButton(onClick = onRetry) {

                        Text("Retry")

                    }
                }

                if (model.canOpen) {

                    TextButton(onClick = onOpen) {

                        Text("Open")

                    }
                }

                if (model.canCancel) {

                    TextButton(onClick = onCancel) {

                        Text("Cancel")

                    }
                }

                if (model.canDelete) {

                    var confirmDelete by remember {
                        mutableStateOf(false)
                    }

                    if (confirmDelete) {

                        var alsoStorage by remember {
                            mutableStateOf(true)
                        }

                        AlertDialog(
                            onDismissRequest = {
                                confirmDelete = false
                            },
                            title = {
                                Text("Delete download?")
                            },
                            text = {
                                Column {
                                    Text(
                                        "Remove " +
                                            model.displayName +
                                            " from the history list?"
                                    )
                                    Row(
                                        verticalAlignment =
                                            Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = alsoStorage,
                                            onCheckedChange = {
                                                alsoStorage = it
                                            }
                                        )
                                        Text(
                                            "Delete file from " +
                                                "storage as well"
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        confirmDelete = false
                                        onDelete(alsoStorage)
                                    }
                                ) {
                                    Text("DELETE")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        confirmDelete = false
                                    }
                                ) {
                                    Text("NO")
                                }
                            }
                        )
                    }

                    TextButton(
                        onClick = { confirmDelete = true }
                    ) {

                        Text("Delete")

                    }
                }

            }

        }

    }

}
