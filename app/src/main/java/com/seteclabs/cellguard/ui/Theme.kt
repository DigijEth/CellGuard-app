package com.seteclabs.cellguard.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// ---- CellGuard palette (dark-only, tuned for a monitoring/console feel) ----

val CgBackground = Color(0xFF0B0F14)
val CgSurface = Color(0xFF121A22)
val CgSurfaceHi = Color(0xFF18222C)
val CgOutline = Color(0xFF243140)
val CgOnBackground = Color(0xFFE6EDF3)
val CgOnSurfaceMuted = Color(0xFF8B99A6)

val CgGreen = Color(0xFF3FE08A)   // armed / safe RAT
val CgCyan = Color(0xFF3FC6E0)    // NR
val CgAmber = Color(0xFFE0B23F)   // weak RAT (WCDMA/TDSCDMA)
val CgRed = Color(0xFFF0656A)     // alert / 2G / suspect
val CgGray = Color(0xFF5A6773)    // off

private val CgColorScheme = darkColorScheme(
    primary = CgGreen,
    onPrimary = Color(0xFF06130B),
    secondary = CgCyan,
    onSecondary = Color(0xFF04141A),
    background = CgBackground,
    onBackground = CgOnBackground,
    surface = CgSurface,
    onSurface = CgOnBackground,
    surfaceVariant = CgSurfaceHi,
    onSurfaceVariant = CgOnSurfaceMuted,
    outline = CgOutline,
    error = CgRed,
    onError = Color(0xFF1A0405),
)

private val CgTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        letterSpacing = 0.2.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        letterSpacing = 0.6.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
    ),
)

@Composable
fun CellGuardTheme(content: @Composable () -> Unit) {
    // The console is dark-only by design; ignore the system light/dark setting.
    @Suppress("UNUSED_EXPRESSION")
    isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = CgColorScheme,
        typography = CgTypography,
        content = content,
    )
}
