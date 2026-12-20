package com.keyfall.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

val LocalKeyfallColors = staticCompositionLocalOf { LightKeyfallColors }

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
}

@Composable
fun KeyfallTheme(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkKeyfallColors else LightKeyfallColors
    val materialScheme = if (darkTheme) ClassicPlusDarkScheme else ClassicPlusLightScheme

    CompositionLocalProvider(LocalKeyfallColors provides palette) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = Typography,
            content = content,
        )
    }
}
