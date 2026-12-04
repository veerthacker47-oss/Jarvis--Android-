package com.jarvis.assistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object JarvisColors {
    val Obsidian = Color(0xFF060709)
    val SurfaceDark = Color(0xFF0C0F14)
    val SurfaceElevated = Color(0xFF131821)
    val SurfaceCard = Color(0xFF171D28)
    val Hairline = Color(0xFF232B38)
    val PureWhite = Color(0xFFFFFFFF)
    val TextPrimary = Color(0xFFF2F5F8)
    val TextSecondary = Color(0xFF9BA7B8)
    val TextMuted = Color(0xFF647082)
    val AccentSilver = Color(0xFFD5DEE8)
    val AccentIce = Color(0xFFAEC0D4)
    val StatusPositive = Color(0xFF8AB89F)
    val StatusWarning = Color(0xFFD1B37E)
    val StatusDanger = Color(0xFFC97A7E)
}

private val JarvisDarkScheme = darkColorScheme(
    primary = JarvisColors.AccentSilver,
    onPrimary = JarvisColors.Obsidian,
    secondary = JarvisColors.AccentIce,
    onSecondary = JarvisColors.Obsidian,
    background = JarvisColors.Obsidian,
    onBackground = JarvisColors.TextPrimary,
    surface = JarvisColors.SurfaceDark,
    onSurface = JarvisColors.TextPrimary,
    surfaceVariant = JarvisColors.SurfaceElevated,
    onSurfaceVariant = JarvisColors.TextSecondary,
    outline = JarvisColors.Hairline,
    error = JarvisColors.StatusDanger,
    onError = JarvisColors.PureWhite
)

private val JarvisTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 20.sp,
        letterSpacing = 0.4.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
        letterSpacing = 0.2.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        letterSpacing = 0.8.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        letterSpacing = 0.6.sp
    )
)

@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JarvisDarkScheme,
        typography = JarvisTypography,
        content = content
    )
}
