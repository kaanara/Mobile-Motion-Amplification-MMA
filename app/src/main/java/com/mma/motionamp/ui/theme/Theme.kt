package com.mma.motionamp.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val Surface0 = Color(0xFF070B11)
val Surface1 = Color(0xFF0E1522)
val Surface2 = Color(0xFF151F31)
val Surface3 = Color(0xFF1D2A40)

val CyanPrimary = Color(0xFF00E5FF)
val CyanContainer = Color(0xFF063744)
val AmberPeak = Color(0xFFFF8A00)
val EmeraldLock = Color(0xFF22C55E)
val CrimsonRec = Color(0xFFF43F5E)
val SubtleBorder = Color(0xFF243248)
val StrongBorder = Color(0xFF334766)
val MutedText = Color(0xFF94A3B8)
val TextPrimary = Color(0xFFF1F5F9)

private val MmaDarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = Color(0xFF001F27),
    primaryContainer = CyanContainer,
    onPrimaryContainer = Color(0xFFBDF7FF),
    secondary = AmberPeak,
    onSecondary = Color(0xFF2B1200),
    tertiary = EmeraldLock,
    background = Surface0,
    onBackground = TextPrimary,
    surface = Surface1,
    onSurface = TextPrimary,
    surfaceVariant = Surface2,
    onSurfaceVariant = MutedText,
    outline = SubtleBorder,
    outlineVariant = Surface3,
    error = CrimsonRec,
    onError = Color.White
)

private val MmaTypography = Typography(
    titleLarge = TextStyle(
        fontWeight = FontWeight.ExtraBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        color = TextPrimary
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        color = TextPrimary
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = TextPrimary
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 19.sp,
        color = TextPrimary
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        color = MutedText
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 13.sp
    )
)

@Composable
fun MmaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MmaDarkColorScheme,
        typography = MmaTypography,
        content = content
    )
}
