package com.keyfall.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.keyfall.app.data.AlbumPalette

val LocalKeyfallColors = staticCompositionLocalOf { LightKeyfallColors }
val LocalGameTheme = staticCompositionLocalOf { GameTheme.WINTER_HOLIDAY }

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
        secondary = palette.accent,
        background = palette.bg,
        surface = palette.card,
        surfaceVariant = palette.surface,
        outline = palette.hairline,
    )

    CompositionLocalProvider(
        LocalKeyfallColors provides palette,
        LocalGameTheme provides gameTheme,
    ) {
        MaterialTheme(
            colorScheme = materialScheme,
            typography = Typography,
            content = content,
        )
    }
}
