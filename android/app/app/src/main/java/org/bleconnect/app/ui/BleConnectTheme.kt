package org.bleconnect.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Liquid Glass + semantic colors matching `M3Palette` in
 * `crates/bleconnect-desktop/src/theme.rs`.
 */
@Immutable
data class BleConnectExtendedColors(
    val isDark: Boolean,
    val canvasTop: Color,
    val canvasBottom: Color,
    val glowPrimary: Color,
    val glowAccent: Color,
    val glassFill: Color,
    val glassFillStrong: Color,
    val glassBorder: Color,
    val glassBorderStrong: Color,
    val glassTintBlue: Color,
    val glassTintBlueBorder: Color,
    val glassTintGreen: Color,
    val glassTintGreenBorder: Color,
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
)

private val DarkExtendedColors = BleConnectExtendedColors(
    isDark = true,
    canvasTop = Color(0xFF111318),
    canvasBottom = Color(0xFF111318),
    glowPrimary = Color.Transparent,
    glowAccent = Color.Transparent,
    glassFill = Color(0xFF1D2024),
    glassFillStrong = Color(0xFF282A2F),
    glassBorder = Color(0x9944474E),
    glassBorderStrong = Color(0xFF666A74),
    glassTintBlue = Color(0xFF213454),
    glassTintBlueBorder = Color(0x55AAC7FF),
    glassTintGreen = Color(0xFF18442A),
    glassTintGreenBorder = Color(0x5586DA9B),
    success = Color(0xFF86DA9B),
    onSuccess = Color(0xFF00391B),
    successContainer = Color(0xFF185230),
    onSuccessContainer = Color(0xFFB7F3C7),
)

private val LightExtendedColors = BleConnectExtendedColors(
    isDark = false,
    canvasTop = Color(0xFFF9F9FF),
    canvasBottom = Color(0xFFF9F9FF),
    glowPrimary = Color.Transparent,
    glowAccent = Color.Transparent,
    glassFill = Color(0xFFEDEDF4),
    glassFillStrong = Color(0xFFE7E8EE),
    glassBorder = Color(0xAAC4C6D0),
    glassBorderStrong = Color(0xFF74777F),
    glassTintBlue = Color(0xFFD6E3FF),
    glassTintBlueBorder = Color(0x55415F91),
    glassTintGreen = Color(0xFFC8F7D4),
    glassTintGreenBorder = Color(0x551B6D3D),
    success = Color(0xFF1B6D3D),
    onSuccess = Color(0xFFFFFFFF),
    successContainer = Color(0xFFC8F7D4),
    onSuccessContainer = Color(0xFF0B3D1F),
)

val LocalExtendedColors = staticCompositionLocalOf { DarkExtendedColors }

/**
 * Unified BLEConnect Liquid Glass Dark Color Scheme (Cobalt Seed `#415F91`),
 * matching `M3Palette::dark()` on the desktop companion.
 */
private val BleConnectDarkColorScheme = darkColorScheme(
    primary = Color(0xFFAAC7FF),
    onPrimary = Color(0xFF0B1A33),
    primaryContainer = Color(0xFF284777),
    onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFFBEC6DC),
    onSecondary = Color(0xFF283141),
    secondaryContainer = Color(0xFF30394A),
    onSecondaryContainer = Color(0xFFDEE6F8),
    tertiary = Color(0xFFDDBCE0),
    onTertiary = Color(0xFF3F2844),
    tertiaryContainer = Color(0xFF573E5C),
    onTertiaryContainer = Color(0xFFFAD8FD),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF70181C),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0B0D12),
    onBackground = Color(0xFFF0F3FA),
    surface = Color(0xFF0E1118),
    onSurface = Color(0xFFF0F3FA),
    surfaceVariant = Color(0xFF212734),
    onSurfaceVariant = Color(0xFFA8B0C2),
    surfaceContainerLowest = Color(0xFF0B0D12),
    surfaceContainerLow = Color(0xFF141821),
    surfaceContainer = Color(0xFF181D27),
    surfaceContainerHigh = Color(0xFF212734),
    surfaceContainerHighest = Color(0xFF2D3444),
    outline = Color(0xFF7A8294),
    outlineVariant = Color(0xFF3A4150),
)

/**
 * Unified BLEConnect Liquid Glass Light Color Scheme (Cobalt Seed `#415F91`),
 * matching `M3Palette::light()` on the desktop companion.
 */
private val BleConnectLightColorScheme = lightColorScheme(
    primary = Color(0xFF375A98),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E3FF),
    onPrimaryContainer = Color(0xFF0C2248),
    secondary = Color(0xFF565F71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDEE7F8),
    onSecondaryContainer = Color(0xFF141F34),
    tertiary = Color(0xFF705575),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFAD8FD),
    onTertiaryContainer = Color(0xFF28132E),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF4F6FC),
    onBackground = Color(0xFF161B26),
    surface = Color(0xFFF4F6FC),
    onSurface = Color(0xFF161B26),
    surfaceVariant = Color(0xFFEAEFF9),
    onSurfaceVariant = Color(0xFF545C6E),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFBFF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEAEFF9),
    surfaceContainerHighest = Color(0xFFDFE5F2),
    outline = Color(0xFF788092),
    outlineVariant = Color(0xFFC6CEDE),
)

private val BleConnectShapes = Shapes(
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun BleConnectTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) BleConnectDarkColorScheme else BleConnectLightColorScheme
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalExtendedColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = BleConnectShapes,
            content = content,
        )
    }
}
