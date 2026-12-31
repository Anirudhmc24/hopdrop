package com.hopdrop.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF0B6B4F), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEBDD), onPrimaryContainer = Color(0xFF04231A),
    background = Color(0xFFF4F6F4), onBackground = Color(0xFF14211C),
    surface = Color(0xFFF4F6F4), onSurface = Color(0xFF14211C),
    surfaceVariant = Color(0xFFE3EAE6), onSurfaceVariant = Color(0xFF4C5D55),
    outline = Color(0xFF7C8D85), error = Color(0xFFA8321E),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF5FD3AB), onPrimary = Color(0xFF04231A),
    primaryContainer = Color(0xFF12503D), onPrimaryContainer = Color(0xFFCDEBDD),
    background = Color(0xFF0F1613), onBackground = Color(0xFFE6EEEA),
    surface = Color(0xFF0F1613), onSurface = Color(0xFFE6EEEA),
    surfaceVariant = Color(0xFF24302B), onSurfaceVariant = Color(0xFFA9BBB2),
    outline = Color(0xFF75877E), error = Color(0xFFFFA08C),
)

@Composable
fun HopdropTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
