package com.github.kusl.meshnotes.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.CaptureStatus

/** A bright palette: violet and teal, with coral, sun and sky accents. */
object Palette {
    val violet = Color(0xFF5B4BDB)
    val violetLight = Color(0xFFB8AEFF)
    val violetDeep = Color(0xFF2B2470)
    val teal = Color(0xFF19C3A6)
    val tealDeep = Color(0xFF00695C)
    val coral = Color(0xFFFF7A59)
    val sun = Color(0xFFFFC940)
    val sky = Color(0xFF3FA9F5)
    val rose = Color(0xFFE5487D)
    val night = Color(0xFF14112B)
    val ink = Color(0xFF1C1A33)

    val heroBrush: Brush get() = Brush.linearGradient(listOf(violet, sky, teal))
    val warmBrush: Brush get() = Brush.linearGradient(listOf(coral, sun))

    /** Each author gets a stable colour from their key, so the feed reads at a glance. */
    fun author(key: AuthorKey): Color {
        val b = key.bytes()
        val hue = ((b[0].toInt() and 0xFF) * 256 + (b[1].toInt() and 0xFF)) % 360
        return Color.hsv(hue.toFloat(), 0.62f, 0.86f)
    }

    fun status(status: CaptureStatus): Color = when (status) {
        CaptureStatus.CAPTURED -> teal
        CaptureStatus.NOT_ASKED, CaptureStatus.DISABLED_IN_SETTINGS -> Color(0xFF8A86A8)
        CaptureStatus.UNAVAILABLE -> Color(0xFF9E9E9E)
        CaptureStatus.PERMISSION_DENIED, CaptureStatus.SERVICES_DISABLED -> sun
        CaptureStatus.OFFLINE, CaptureStatus.TIMEOUT -> sky
        CaptureStatus.ERROR -> rose
    }
}

@Composable
fun MeshNotesTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (dark) {
        darkColorScheme(
            primary = Palette.violetLight,
            onPrimary = Palette.violetDeep,
            primaryContainer = Palette.violet,
            onPrimaryContainer = Color.White,
            secondary = Palette.teal,
            onSecondary = Color(0xFF00201A),
            secondaryContainer = Palette.tealDeep,
            onSecondaryContainer = Color(0xFFCFFFF4),
            tertiary = Palette.coral,
            onTertiary = Color(0xFF3B0A00),
            tertiaryContainer = Color(0xFF7A2E1A),
            onTertiaryContainer = Color(0xFFFFDBD0),
            background = Palette.night,
            onBackground = Color(0xFFE8E4FF),
            surface = Palette.night,
            onSurface = Color(0xFFE8E4FF),
            surfaceVariant = Color(0xFF2E2A4F),
            onSurfaceVariant = Color(0xFFC6C1E6),
            surfaceContainer = Color(0xFF1E1A3A),
            surfaceContainerLow = Color(0xFF191633),
            surfaceContainerHigh = Color(0xFF262246),
            surfaceContainerHighest = Color(0xFF2E2A4F),
            outline = Color(0xFF8F89B8),
            error = Color(0xFFFF8FA8),
        )
    } else {
        lightColorScheme(
            primary = Palette.violet,
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE4DFFF),
            onPrimaryContainer = Palette.violetDeep,
            secondary = Palette.tealDeep,
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFB9F5E7),
            onSecondaryContainer = Color(0xFF00201A),
            tertiary = Color(0xFFC2410C),
            onTertiary = Color.White,
            tertiaryContainer = Color(0xFFFFDBD0),
            onTertiaryContainer = Color(0xFF3B0A00),
            background = Color(0xFFFBF8FF),
            onBackground = Palette.ink,
            surface = Color(0xFFFBF8FF),
            onSurface = Palette.ink,
            surfaceVariant = Color(0xFFE6E1F5),
            onSurfaceVariant = Color(0xFF4A4566),
            surfaceContainer = Color(0xFFF1ECFD),
            surfaceContainerLow = Color(0xFFF6F2FF),
            surfaceContainerHigh = Color(0xFFEBE6F8),
            surfaceContainerHighest = Color(0xFFE6E1F5),
            outline = Color(0xFF7A7596),
            error = Color(0xFFB3261E),
        )
    }
    val base = Typography()
    val typography = base.copy(
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.Black),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Bold),
    )
    MaterialTheme(colorScheme = colors, typography = typography, content = content)
}
