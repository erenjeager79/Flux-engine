package com.flux.engine.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import com.flux.engine.FluxDuplicatePolicy
import com.flux.engine.FluxPasteParser
import com.flux.engine.FluxPasteResult
import com.flux.engine.ui.theme.FluxPalette

/**
 * F5.5 Paste & Download bar (P16 SS10): the clipboard is
 * read exactly once, only inside the explicit button
 * action. A valid parse enqueues immediately — no second
 * download press. Invalid lines produce clear feedback;
 * unsupported schemes and credentialed URLs are rejected
 * by [FluxPasteParser] and never opened.
 */
@Composable
fun FluxPasteBar(

    existingUrls: Set<String>,

    duplicatePolicy: FluxDuplicatePolicy =

        FluxDuplicatePolicy.SKIP_EXISTING,

    onEnqueue: (List<String>) -> Unit,

    onResult: (FluxPasteResult) -> Unit = {},

    modifier: Modifier = Modifier

) {

    val clipboard = LocalClipboardManager.current

    var text by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("") }

    Column(modifier = modifier) {

        OutlinedTextField(

            value = text,

            onValueChange = { text = it },

            label = { Text("Download link(s)") },

            modifier = Modifier.fillMaxWidth()

        )

        Button(

            onClick = {

                val clipText = clipboard.getText()
                    ?.text
                    ?.trim()
                    .orEmpty()

                val combined = if (clipText.isEmpty()) {

                    text

                } else if (text.isBlank()) {

                    clipText

                } else {

                    text
                }

                val result = FluxPasteParser.parse(
                    combined,
                    existingUrls,
                    duplicatePolicy
                )

                onResult(result)

                if (result.valid.isNotEmpty()) {

                    onEnqueue(result.valid)
                    text = ""
                }

                feedback = buildFeedback(result)
            }

        ) {

            Text("Paste & Download")
        }

        if (feedback.isNotEmpty()) {

            Text(
                text = feedback,
                color = FluxPalette.SecondaryText
            )
        }
    }
}

private fun buildFeedback(result: FluxPasteResult): String {

    val parts = mutableListOf<String>()

    if (result.valid.isNotEmpty()) {

        parts.add(
            "Queued ${result.valid.size} download(s)"
        )
    }

    if (result.invalid.isNotEmpty()) {

        parts.add(
            "${result.invalid.size} invalid link(s) skipped"
        )
    }

    if (result.duplicatesInBatch > 0) {

        parts.add(
            "${result.duplicatesInBatch} duplicate(s) removed"
        )
    }

    if (result.skippedExisting > 0) {

        parts.add(
            "${result.skippedExisting} already queued"
        )
    }

    return if (parts.isEmpty()) {
        "No valid HTTPS links found"
    } else {
        parts.joinToString(" · ")
    }
}
