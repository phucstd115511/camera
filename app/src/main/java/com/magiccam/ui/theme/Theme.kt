package com.magiccam.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF9AA4B8),
    onPrimary = Color(0xFF14181F),
    primaryContainer = Color(0xFF2B3344),
    onPrimaryContainer = Color(0xFFD8E0F8),
    secondary = Color(0xFFC9B0A0),
    onSecondary = Color(0xFF261A14),
    secondaryContainer = Color(0xFF3A2E26),
    onSecondaryContainer = Color(0xFFF8DCCB),
    tertiary = Color(0xFF8FD8C4),
    onTertiary = Color(0xFF0F2E27),
    background = Color(0xFF0B0D10),
    onBackground = Color(0xFFE3E2E9),
    surface = Color(0xFF14161C),
    onSurface = Color(0xFFE3E2E9),
    surfaceVariant = Color(0xFF1F222B),
    onSurfaceVariant = Color(0xFFB9BAC5),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2A0000)
)

@Composable
fun ZoomForgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else DarkColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = MaterialTheme.typography,
        content = content
    )
}