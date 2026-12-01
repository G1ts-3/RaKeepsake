package id.rakeepsake.shared.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import id.rakeepsake.shared.resources.Res
import id.rakeepsake.shared.resources.plus_jakarta_sans
import org.jetbrains.compose.resources.Font

@Immutable
data class RaColors(
    val bg: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val surfaceHigh: Color,
    val navBg: Color,
    val outline: Color,
    val text: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val sun: Color,
    val sunDim: Color,
    val sunSoft: Color,
    val onSun: Color,
    val danger: Color,
    val live: Color,
    val liveSoft: Color,
    val storyFg: Color,
    val storyBg: Color,
    val postFg: Color,
    val postBg: Color,
    val photoFg: Color,
    val photoBg: Color,
    val audioFg: Color,
    val audioBg: Color,
    val ribbon: Color,
)

val DarkRa = RaColors(
    bg = Color(0xFF18120F),
    surface = Color(0xFF211A17),
    surfaceAlt = Color(0xFF281F1B),
    surfaceHigh = Color(0xFF302825),
    navBg = Color(0xFF140F0D),
    outline = Color(0xFF3B3330),
    text = Color(0xFFEDE0DA),
    textSecondary = Color(0xFFD3C5B0),
    textMuted = Color(0xFFB3A792),
    sun = Color(0xFFFFC85A),
    sunDim = Color(0xFF3A2D1A),
    sunSoft = Color(0xFF514028),
    onSun = Color(0xFF3A2600),
    danger = Color(0xFFE8A39C),
    live = Color(0xFFFF5A4F),
    liveSoft = Color(0xFF3A1B18),
    storyFg = Color(0xFFB8A6FF),
    storyBg = Color(0xFF2A2340),
    postFg = Color(0xFF6FD6C2),
    postBg = Color(0xFF1B3330),
    photoFg = Color(0xFFFFB36B),
    photoBg = Color(0xFF3A2A18),
    audioFg = Color(0xFF8FC7FF),
    audioBg = Color(0xFF1B2B3A),
    ribbon = Color(0xFFD8433F),
)

val LightRa = RaColors(
    bg = Color(0xFFFFFFFF),
    surface = Color(0xFFF1EFEA),
    surfaceAlt = Color(0xFFF6F4F0),
    surfaceHigh = Color(0xFFE3DFD8),
    navBg = Color(0xFF2A1E19),
    outline = Color(0xFFDCD6CC),
    text = Color(0xFF2A1E19),
    textSecondary = Color(0xFF5E5650),
    textMuted = Color(0xFF6F665F),
    sun = Color(0xFFFDB835),
    sunDim = Color(0xFFFCEDCB),
    sunSoft = Color(0xFFF8E2B0),
    onSun = Color(0xFF2A1E19),
    danger = Color(0xFFB8402F),
    live = Color(0xFFD9382E),
    liveSoft = Color(0xFFFDE8E6),
    storyFg = Color(0xFF5B45B8),
    storyBg = Color(0xFFEEEAFC),
    postFg = Color(0xFF0E7A68),
    postBg = Color(0xFFE4F7F3),
    photoFg = Color(0xFFB85D00),
    photoBg = Color(0xFFFFF0E0),
    audioFg = Color(0xFF1E6BB8),
    audioBg = Color(0xFFE6F2FC),
    ribbon = Color(0xFFD8433F),
)

val LocalRaColors = staticCompositionLocalOf { DarkRa }

object Ra {
    val colors: RaColors
        @Composable get() = LocalRaColors.current
}

@Composable
fun RaSharedTheme(content: @Composable () -> Unit) {
    val isDark = isSystemInDarkTheme()
    val colors = if (isDark) DarkRa else LightRa
    val regularFont = Font(Res.font.plus_jakarta_sans, weight = FontWeight.Normal)
    val mediumFont = Font(Res.font.plus_jakarta_sans, weight = FontWeight.Medium)
    val semiBoldFont = Font(Res.font.plus_jakarta_sans, weight = FontWeight.SemiBold)
    val boldFont = Font(Res.font.plus_jakarta_sans, weight = FontWeight.Bold)

    val fontFamily = remember(regularFont, mediumFont, semiBoldFont, boldFont) {
        FontFamily(regularFont, mediumFont, semiBoldFont, boldFont)
    }

    val typography = remember(fontFamily) {
        fun st(w: FontWeight, size: androidx.compose.ui.unit.TextUnit, spacing: androidx.compose.ui.unit.TextUnit = 0.sp) =
            TextStyle(fontFamily = fontFamily, fontWeight = w, fontSize = size, letterSpacing = spacing)
        Typography(
            displayLarge = st(FontWeight.Bold, 30.sp, (-0.5).sp),
            titleLarge = st(FontWeight.Bold, 22.sp),
            titleMedium = st(FontWeight.SemiBold, 15.sp),
            titleSmall = st(FontWeight.SemiBold, 14.sp),
            bodyMedium = st(FontWeight.Medium, 14.sp),
            bodySmall = st(FontWeight.Medium, 13.sp),
            labelLarge = st(FontWeight.Bold, 14.sp),
            labelMedium = st(FontWeight.Medium, 12.sp),
            labelSmall = st(FontWeight.Bold, 12.sp, 0.5.sp),
        )
    }

    CompositionLocalProvider(LocalRaColors provides colors) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = colors.sun,
                onPrimary = colors.onSun,
                secondary = colors.sunSoft,
                surface = colors.bg,
                onSurface = colors.text,
                surfaceVariant = colors.surfaceAlt,
                onSurfaceVariant = colors.textSecondary,
                outline = colors.outline,
                background = colors.bg,
                error = colors.danger,
            ),
            typography = typography,
            content = content,
        )
    }
}
