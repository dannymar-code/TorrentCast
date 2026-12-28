package io.github.dannymarcode.torrentcast.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Dark = darkColorScheme(
    primary = Color(0xFFFF8A65), onPrimary = Color(0xFF3B1005),
    primaryContainer = Color(0xFF5E2413), onPrimaryContainer = Color(0xFFFFDBCF),
    secondaryContainer = Color(0xFF263341), onSecondaryContainer = Color(0xFFDCE5EE),
    background = Color(0xFF0F151C), onBackground = Color(0xFFE6EBF0),
    surface = Color(0xFF0F151C), onSurface = Color(0xFFE6EBF0),
    surfaceVariant = Color(0xFF263341), onSurfaceVariant = Color(0xFFA9B6C3),
    surfaceContainerLow = Color(0xFF17202A), surfaceContainer = Color(0xFF1B2530),
    surfaceContainerHigh = Color(0xFF22303D), surfaceContainerHighest = Color(0xFF2A3947),
    outline = Color(0xFF6B7A89), outlineVariant = Color(0xFF33424F),
    error = Color(0xFFFFB4AB),
)

private val Light = lightColorScheme(
    primary = Color(0xFFB23A1E), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDBCF), onPrimaryContainer = Color(0xFF3B0A00),
    secondaryContainer = Color(0xFFE4E8EC), onSecondaryContainer = Color(0xFF16202B),
    background = Color(0xFFFBF8F5), onBackground = Color(0xFF16202B),
    surface = Color(0xFFFBF8F5), onSurface = Color(0xFF16202B),
    surfaceVariant = Color(0xFFE9E5E0), onSurfaceVariant = Color(0xFF55616D),
    surfaceContainerLow = Color(0xFFF5F1EC), surfaceContainer = Color(0xFFF0ECE6),
    surfaceContainerHigh = Color(0xFFEAE6E0), surfaceContainerHighest = Color(0xFFE4E0DA),
    outline = Color(0xFF7D8894), outlineVariant = Color(0xFFD3CEC7),
    error = Color(0xFFB3261E),
)

@Composable
fun TorrentCastTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
