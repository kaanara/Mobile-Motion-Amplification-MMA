package com.mma.s25ultra.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val CyanPrimary = Color(0xFF00E5FF)
val CyanContainer = Color(0xFF003844)
val AmberPeak = Color(0xFFFF6D00)
val EmeraldLock = Color(0xFF22C55E)
val CrimsonRec = Color(0xFFEF4444)
val AmoledBackground = Color(0xFF070B11)
val InstrumentSurface = Color(0xFF111827)
val InstrumentSurfaceHigh = Color(0xFF1B2436)
val SubtleBorder = Color(0xFF28354C)
val MutedText = Color(0xFF94A3B8)

private val S25ProDarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = Color(0xFF002026),
    primaryContainer = CyanContainer,
    onPrimaryContainer = Color(0xFFB8F8FF),
    secondary = AmberPeak,
    onSecondary = Color(0xFF2A1000),
    tertiary = EmeraldLock,
    background = AmoledBackground,
    onBackground = Color(0xFFF1F5F9),
    surface = InstrumentSurface,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = InstrumentSurfaceHigh,
    onSurfaceVariant = MutedText,
    outline = SubtleBorder,
    error = CrimsonRec
)

@Composable
fun MmaS25UltraTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = S25ProDarkColorScheme,
        content = content
    )
}
