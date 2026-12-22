package com.flux.engine.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * F5.1 reference theme foundation (P16 SS05), verbatim
 * palette and dark color scheme. The existing Activity UI
 * is untouched in this migration step; screens bind to
 * this theme from F5.2 onward.
 */
object FluxPalette {

    val Background = Color(0xFF090B10)

    val Card = Color(0xFF151922)

    val Primary = Color(0xFF4388FF)

    val Speed = Color(0xFF42D6A4)

    val Text = Color(0xFFF1F5F9)

    val SecondaryText = Color(0xFF97A5BC)

    val Warning = Color(0xFFF5B942)

    val Error = Color(0xFFFF647C)

}

val FluxDarkColors = darkColorScheme(

    primary = FluxPalette.Primary,

    background = FluxPalette.Background,

    surface = FluxPalette.Card,

    onBackground = FluxPalette.Text,

    onSurface = FluxPalette.Text,

    error = FluxPalette.Error

)

@Composable
fun FluxTheme(
    content: @Composable () -> Unit
) {

    MaterialTheme(
        colorScheme = FluxDarkColors,
        content = content
    )
}
