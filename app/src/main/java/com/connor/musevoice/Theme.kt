package com.connor.musevoice

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** The recording screen's red — the app's accent everywhere (settings,
 *  review, failure). */
internal val ProxyRed = Color(0xFF8E1F1F)

/** Dark gray base the fallback screens already use. */
internal val ProxyDarkBackground = Color(0xFF202124)

/**
 * Dark Material 3 scheme for the SMS screens and settings: dark gray
 * surfaces, white text, the recording red as the accent. The recording
 * flow paints its own full-screen red and never goes through this.
 */
@Composable
internal fun MuseProxyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = ProxyRed,
            onPrimary = Color.White,
            background = ProxyDarkBackground,
            onBackground = Color.White,
            surface = Color(0xFF2A2B2F),
            onSurface = Color.White,
            surfaceVariant = Color(0xFF34353B),
            onSurfaceVariant = Color(0xFFDADCE0),
            secondary = Color(0xFFB0B3B8),
            onSecondary = Color.White,
        ),
        content = content,
    )
}
