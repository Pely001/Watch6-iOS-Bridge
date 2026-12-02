package com.pmwatch.iosbridge.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

private val BridgeColors = Colors(
    primary = Color(0xFF4FC3F7),
    primaryVariant = Color(0xFF0288D1),
    secondary = Color(0xFF69F0AE),
    secondaryVariant = Color(0xFF00C853),
    background = Color(0xFF000000),
    surface = Color(0xFF111927),
    error = Color(0xFFFF5252),
    onPrimary = Color(0xFF04131E),
    onSecondary = Color(0xFF031B11),
    onBackground = Color(0xFFF4F7FB),
    onSurface = Color(0xFFF4F7FB),
    onSurfaceVariant = Color(0xFF94A3B8),
    onError = Color(0xFF1A0000),
)

@Composable
fun BridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = BridgeColors,
        content = content,
    )
}
