package com.keyfall.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import com.keyfall.app.data.AlbumPalette

val LocalKeyfallColors = staticCompositionLocalOf { LightKeyfallColors }
val LocalGameTheme = staticCompositionLocalOf { GameTheme.WINTER_HOLIDAY }
val LocalAppFontFamily = staticCompositionLocalOf<FontFamily?> { null }

private fun Typography.withFontFamily(fontFamily: FontFamily?): Typography {
    if (fontFamily == null) return this
    return copy(
        displayLarge = displayLarge.copy(fontFamily = fontFamily),
        displayMedium = displayMedium.copy(fontFamily = fontFamily),
        displaySmall = displaySmall.copy(fontFamily = fontFamily),
        headlineLarge = headlineLarge.copy(fontFamily = fontFamily),
        headlineMedium = headlineMedium.copy(fontFamily = fontFamily),
        headlineSmall = headlineSmall.copy(fontFamily = fontFamily),
        titleLarge = titleLarge.copy(fontFamily = fontFamily),
        titleMedium = titleMedium.copy(fontFamily = fontFamily),
        titleSmall = titleSmall.copy(fontFamily = fontFamily),
        bodyLarge = bodyLarge.copy(fontFamily = fontFamily),
        bodyMedium = bodyMedium.copy(fontFamily = fontFamily),
        bodySmall = bodySmall.copy(fontFamily = fontFamily),
        labelLarge = labelLarge.copy(fontFamily = fontFamily),
        labelMedium = labelMedium.copy(fontFamily = fontFamily),
        labelSmall = labelSmall.copy(fontFamily = fontFamily),
    )
}

private val ClassicPlusLightScheme = lightColorScheme(
    primary = ObsidianInk,
    onPrimary = Color.White,
    secondary = CobaltAccent,
    onSecondary = Color.White,
    tertiary = AmberGold,
    background = AlabasterBg,
    onBackground = ObsidianInk,
    surface = CardWhite,
    onSurface = ObsidianInk,
    surfaceVariant = SurfaceCream,
    onSurfaceVariant = SlateMuted,
    outline = HairlineWarm,
    error = CrimsonError,
    onError = Color.White,
)

private val ClassicPlusDarkScheme = darkColorScheme(
    primary = IvoryTile,
    onPrimary = ObsidianInk,
    secondary = NightCobalt,
    onSecondary = Color.White,
    tertiary = NightAmber,
    background = NightBg,
    onBackground = NightTextPrimary,
    surface = NightCard,
    onSurface = NightTextPrimary,
    surfaceVariant = NightSurface,
    onSurfaceVariant = NightTextMuted,
    outline = NightHairline,
    error = NightCrimson,
    onError = Color.White,
)

object KeyfallTheme {
    val colors: KeyfallColors
        @Composable
        @ReadOnlyComposable
        get() = LocalKeyfallColors.current

    val gameTheme: GameTheme
        @Composable
        @ReadOnlyComposable
        get() = LocalGameTheme.current
}

@Composable
fun KeyfallTheme(
    darkTheme: Boolean = false,
    gameTheme: GameTheme = GameTheme.NEON,
    albumPalette: AlbumPalette? = null,
    content: @Composable () -> Unit,
) {
    val palette = resolveThemeColors(
        gameTheme = gameTheme,
        darkTheme = darkTheme,
        albumPalette = albumPalette,
    )
    val baseScheme = if (darkTheme) ClassicPlusDarkScheme else ClassicPlusLightScheme
    val materialScheme = baseScheme.copy(
        primary = palette.buttonBg,
        onPrimary = palette.buttonFg,
        secondary = palette.accent,
        onSecondary = if (gameTheme == GameTheme.CYBER_NEON && darkTheme) CyberNightBg else Color.White,
        tertiary = palette.gold,
        background = palette.bg,
        onBackground = palette.textPrimary,
        surface = palette.card,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.surface,
        onSurfaceVariant = palette.textMuted,
        outline = palette.hairline,
        error = palette.error,
    )

    val appFont = LocalAppFontFamily.current
    val effectiveTypography = remember(appFont) { Typography.withFontFamily(appFont) }

    CompositionLocalProvider(
        LocalKeyfallColors provides palette,
        LocalGameTheme provides gameTheme,
    ) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = effectiveTypography,
            content = content,
        )
    }
}
