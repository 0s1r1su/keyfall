package com.keyfall.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.keyfall.app.data.AlbumPalette
import com.keyfall.app.util.currentMonth1Based

enum class GameTheme(val label: String, val shortLabel: String) {
    NEON("Классика+", "Классика+"),
    WINTER_HOLIDAY("Зимняя сказка", "Зима"),
    ALBUM_ADAPTIVE("Обложка трека", "Обложка"),
    CYBER_NEON("Неон Cyber", "Cyber"),
}

fun defaultGameThemeForMonth(month1Based: Int): GameTheme =
    if (month1Based == 12 || month1Based == 1) GameTheme.WINTER_HOLIDAY else GameTheme.NEON

fun currentDefaultGameTheme(): GameTheme {
    return defaultGameThemeForMonth(currentMonth1Based())
}

// Classic+ Day Palette (Alabaster & Obsidian)
val AlabasterBg = Color(0xFFFAF8F4)
val SurfaceCream = Color(0xFFF2EEE6)
val CardWhite = Color(0xFFFFFFFF)
val HairlineWarm = Color(0xFFE5DFD4)

val ObsidianInk = Color(0xFF141418)
val ObsidianSoft = Color(0xFF232530)
val SlateMuted = Color(0xFF6E6B64)
val SlateLight = Color(0xFF9C978E)

val CobaltAccent = Color(0xFF2558F5)
val CobaltSoft = Color(0xFFEAF0FF)
val AmberGold = Color(0xFFD9821E)
val AmberSoft = Color(0xFFFFF4E3)
val CrimsonError = Color(0xFFDC3545)
val CrimsonSoft = Color(0xFFFDEBED)
val EmeraldOk = Color(0xFF1B8A5A)
val EmeraldSoft = Color(0xFFE6F5EE)

// Classic+ Night Palette (Deep Graphite & Luminous Ivory)
val NightBg = Color(0xFF0E1016)
val NightSurface = Color(0xFF171A23)
val NightCard = Color(0xFF1C202B)
val NightHairline = Color(0xFF282D3B)

val IvoryTile = Color(0xFFF3EFE6)
val IvoryTileLong = Color(0xFFE4E0D5)
val NightTextPrimary = Color(0xFFF5F3EE)
val NightTextMuted = Color(0xFFA2A6B5)
val NightTextLight = Color(0xFF757A8C)

val NightCobalt = Color(0xFF5B86FF)
val NightCobaltSoft = Color(0xFF1A2647)
val NightAmber = Color(0xFFF5A642)
val NightAmberSoft = Color(0xFF332514)
val NightCrimson = Color(0xFFFF5A6A)
val NightCrimsonSoft = Color(0xFF3A1B20)
val NightEmerald = Color(0xFF3CD08C)
val NightEmeraldSoft = Color(0xFF153125)

// Winter Holiday Palette (Frost & Festive Spruce)
val WinterDayBg = Color(0xFFF0F7FF)
val WinterDaySurface = Color(0xFFE3EFFC)
val WinterDayCard = Color(0xFFFFFFFF)
val WinterDayHairline = Color(0xFFCEE0F5)
val WinterDayInk = Color(0xFF10243E)
val WinterDayMuted = Color(0xFF4F6B8C)
val WinterDayLight = Color(0xFF7D97B5)
val WinterDayTile = Color(0xFF163A66)
val WinterDayTileLong = Color(0xFF214F85)
val WinterDayAccent = Color(0xFF0284C7)
val WinterDayAccentSoft = Color(0xFFE0F2FE)
val WinterDayGold = Color(0xFFD9821E)
val WinterDayGoldSoft = Color(0xFFFEF3C7)
val WinterDayCrimson = Color(0xFFD92638)
val WinterDayCrimsonSoft = Color(0xFFFEE2E2)
val WinterDayPine = Color(0xFF15803D)
val WinterDayPineSoft = Color(0xFFDCFCE7)

val WinterNightBg = Color(0xFF071324)
val WinterNightSurface = Color(0xFF0E2038)
val WinterNightCard = Color(0xFF132946)
val WinterNightHairline = Color(0xFF214066)
val WinterNightTextPrimary = Color(0xFFF1F7FF)
val WinterNightTextMuted = Color(0xFF9BBBE0)
val WinterNightTextLight = Color(0xFF688DB8)
val WinterNightTile = Color(0xFFE4F4FF)
val WinterNightTileLong = Color(0xFFC0E4FF)
val WinterNightAccent = Color(0xFF38BDF8)
val WinterNightAccentSoft = Color(0xFF123454)
val WinterNightGold = Color(0xFFFBBF24)
val WinterNightGoldSoft = Color(0xFF382810)
val WinterNightCrimson = Color(0xFFFB7185)
val WinterNightCrimsonSoft = Color(0xFF3E1924)
val WinterNightPine = Color(0xFF34D399)
val WinterNightPineSoft = Color(0xFF10362B)

// Cyber Neon Palette (Deep Stage, Neon Cyan, Magenta & Cyber Gold)
val CyberCyan = Color(0xFF00E5FF)
val CyberMagenta = Color(0xFFFF2E93)
val CyberGold = Color(0xFFFFC400)

val CyberNightBg = Color(0xFF070812)
val CyberNightSurface = Color(0xFF0D1021)
val CyberNightCard = Color(0xFF12172E)
val CyberNightHairline = Color(0xFF23325C)
val CyberNightTextPrimary = Color(0xFFF2F8FF)
val CyberNightTextMuted = Color(0xFFA0B6DA)
val CyberNightTextLight = Color(0xFF758EBC)
val CyberNightTile = Color(0xFF102447)
val CyberNightTileLong = Color(0xFF231342)
val CyberNightTileText = Color(0xFFEAFBFF)
val CyberNightAccentSoft = Color(0xFF092A3A)
val CyberNightGoldSoft = Color(0xFF332606)
val CyberNightErrorSoft = Color(0xFF38102A)
val CyberNightOk = Color(0xFF00F5A0)
val CyberNightOkSoft = Color(0xFF0A3327)

val CyberDayBg = Color(0xFFEEF3FF)
val CyberDaySurface = Color(0xFFE0E8FC)
val CyberDayCard = Color(0xFFFFFFFF)
val CyberDayHairline = Color(0xFFC2D0F2)
val CyberDayTextPrimary = Color(0xFF090D24)
val CyberDayTextMuted = Color(0xFF3E4B76)
val CyberDayTextLight = Color(0xFF536394)
val CyberDayTile = Color(0xFF0D1433)
val CyberDayTileLong = Color(0xFF2A144D)
val CyberDayTileText = Color(0xFFEAFBFF)
val CyberDayAccent = Color(0xFF0077A8)
val CyberDayAccentSoft = Color(0xFFD9F6FF)
val CyberDayGold = Color(0xFFB87800)
val CyberDayGoldSoft = Color(0xFFFFF3CC)
val CyberDayError = Color(0xFFD6146F)
val CyberDayErrorSoft = Color(0xFFFFE0EF)
val CyberDayOk = Color(0xFF007A52)
val CyberDayOkSoft = Color(0xFFD9FFF0)

@Immutable
data class KeyfallColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val card: Color,
    val hairline: Color,
    val textPrimary: Color,
    val textMuted: Color,
    val textLight: Color,
    val tilePrimary: Color,
    val tileLong: Color,
    val tileText: Color,
    val tileShadow: Color,
    val tileHighlight: Color,
    val tileStem: Color,
    val accent: Color,
    val accentSoft: Color,
    val gold: Color,
    val goldSoft: Color,
    val error: Color,
    val errorSoft: Color,
    val ok: Color,
    val okSoft: Color,
    val scrim: Color,
    val buttonBg: Color,
    val buttonFg: Color,
)

val LightKeyfallColors = KeyfallColors(
    isDark = false,
    bg = AlabasterBg,
    surface = SurfaceCream,
    card = CardWhite,
    hairline = HairlineWarm,
    textPrimary = ObsidianInk,
    textMuted = SlateMuted,
    textLight = SlateLight,
    tilePrimary = ObsidianInk,
    tileLong = ObsidianSoft,
    tileText = Color.White,
    tileShadow = ObsidianInk.copy(alpha = 0.12f),
    tileHighlight = Color.White.copy(alpha = 0.16f),
    tileStem = Color.White.copy(alpha = 0.38f),
    accent = CobaltAccent,
    accentSoft = CobaltSoft,
    gold = AmberGold,
    goldSoft = AmberSoft,
    error = CrimsonError,
    errorSoft = CrimsonSoft,
    ok = EmeraldOk,
    okSoft = EmeraldSoft,
    scrim = ObsidianInk.copy(alpha = 0.38f),
    buttonBg = ObsidianInk,
    buttonFg = Color.White,
)

val DarkKeyfallColors = KeyfallColors(
    isDark = true,
    bg = NightBg,
    surface = NightSurface,
    card = NightCard,
    hairline = NightHairline,
    textPrimary = NightTextPrimary,
    textMuted = NightTextMuted,
    textLight = NightTextLight,
    tilePrimary = IvoryTile,
    tileLong = IvoryTileLong,
    tileText = ObsidianInk,
    tileShadow = Color.Black.copy(alpha = 0.38f),
    tileHighlight = Color.White.copy(alpha = 0.45f),
    tileStem = ObsidianInk.copy(alpha = 0.28f),
    accent = NightCobalt,
    accentSoft = NightCobaltSoft,
    gold = NightAmber,
    goldSoft = NightAmberSoft,
    error = NightCrimson,
    errorSoft = NightCrimsonSoft,
    ok = NightEmerald,
    okSoft = NightEmeraldSoft,
    scrim = Color.Black.copy(alpha = 0.62f),
    buttonBg = IvoryTile,
    buttonFg = ObsidianInk,
)

val WinterLightKeyfallColors = KeyfallColors(
    isDark = false,
    bg = WinterDayBg,
    surface = WinterDaySurface,
    card = WinterDayCard,
    hairline = WinterDayHairline,
    textPrimary = WinterDayInk,
    textMuted = WinterDayMuted,
    textLight = WinterDayLight,
    tilePrimary = WinterDayTile,
    tileLong = WinterDayTileLong,
    tileText = Color.White,
    tileShadow = WinterDayInk.copy(alpha = 0.14f),
    tileHighlight = Color.White.copy(alpha = 0.34f),
    tileStem = Color.White.copy(alpha = 0.45f),
    accent = WinterDayAccent,
    accentSoft = WinterDayAccentSoft,
    gold = WinterDayGold,
    goldSoft = WinterDayGoldSoft,
    error = WinterDayCrimson,
    errorSoft = WinterDayCrimsonSoft,
    ok = WinterDayPine,
    okSoft = WinterDayPineSoft,
    scrim = WinterDayInk.copy(alpha = 0.40f),
    buttonBg = WinterDayTile,
    buttonFg = Color.White,
)

val WinterDarkKeyfallColors = KeyfallColors(
    isDark = true,
    bg = WinterNightBg,
    surface = WinterNightSurface,
    card = WinterNightCard,
    hairline = WinterNightHairline,
    textPrimary = WinterNightTextPrimary,
    textMuted = WinterNightTextMuted,
    textLight = WinterNightTextLight,
    tilePrimary = WinterNightTile,
    tileLong = WinterNightTileLong,
    tileText = WinterNightBg,
    tileShadow = Color.Black.copy(alpha = 0.42f),
    tileHighlight = Color.White.copy(alpha = 0.65f),
    tileStem = WinterNightBg.copy(alpha = 0.28f),
    accent = WinterNightAccent,
    accentSoft = WinterNightAccentSoft,
    gold = WinterNightGold,
    goldSoft = WinterNightGoldSoft,
    error = WinterNightCrimson,
    errorSoft = WinterNightCrimsonSoft,
    ok = WinterNightPine,
    okSoft = WinterNightPineSoft,
    scrim = Color.Black.copy(alpha = 0.65f),
    buttonBg = WinterNightTile,
    buttonFg = WinterNightBg,
)

val CyberLightKeyfallColors = KeyfallColors(
    isDark = false,
    bg = CyberDayBg,
    surface = CyberDaySurface,
    card = CyberDayCard,
    hairline = CyberDayHairline,
    textPrimary = CyberDayTextPrimary,
    textMuted = CyberDayTextMuted,
    textLight = CyberDayTextLight,
    tilePrimary = CyberDayTile,
    tileLong = CyberDayTileLong,
    tileText = CyberDayTileText,
    tileShadow = CyberDayAccent.copy(alpha = 0.22f),
    tileHighlight = CyberCyan.copy(alpha = 0.26f),
    tileStem = CyberMagenta.copy(alpha = 0.72f),
    accent = CyberDayAccent,
    accentSoft = CyberDayAccentSoft,
    gold = CyberDayGold,
    goldSoft = CyberDayGoldSoft,
    error = CyberDayError,
    errorSoft = CyberDayErrorSoft,
    ok = CyberDayOk,
    okSoft = CyberDayOkSoft,
    scrim = CyberDayTextPrimary.copy(alpha = 0.44f),
    buttonBg = CyberDayTile,
    buttonFg = CyberCyan,
)

val CyberDarkKeyfallColors = KeyfallColors(
    isDark = true,
    bg = CyberNightBg,
    surface = CyberNightSurface,
    card = CyberNightCard,
    hairline = CyberNightHairline,
    textPrimary = CyberNightTextPrimary,
    textMuted = CyberNightTextMuted,
    textLight = CyberNightTextLight,
    tilePrimary = CyberNightTile,
    tileLong = CyberNightTileLong,
    tileText = CyberNightTileText,
    tileShadow = CyberCyan.copy(alpha = 0.22f),
    tileHighlight = CyberCyan.copy(alpha = 0.30f),
    tileStem = CyberMagenta.copy(alpha = 0.80f),
    accent = CyberCyan,
    accentSoft = CyberNightAccentSoft,
    gold = CyberGold,
    goldSoft = CyberNightGoldSoft,
    error = CyberMagenta,
    errorSoft = CyberNightErrorSoft,
    ok = CyberNightOk,
    okSoft = CyberNightOkSoft,
    scrim = Color(0xFF03040A).copy(alpha = 0.74f),
    buttonBg = CyberCyan,
    buttonFg = CyberNightBg,
)

fun adaptiveKeyfallColors(palette: AlbumPalette?, darkTheme: Boolean): KeyfallColors {
    val base = if (darkTheme) DarkKeyfallColors else LightKeyfallColors
    if (palette == null) return base
    val rawPrimary = Color(palette.primaryArgb)
    val rawSecondary = Color(palette.secondaryArgb)
    val bgTint = Color(palette.backgroundTintArgb)
    return if (darkTheme) {
        val primary = rawPrimary.ensureMinLuminance(0.32f)
        val secondary = rawSecondary.ensureMinLuminance(0.42f)
        base.copy(
            bg = bgTint,
            surface = primary.copy(alpha = 0.14f).compositeOverDark(bgTint),
            card = primary.copy(alpha = 0.18f).compositeOverDark(bgTint),
            hairline = primary.copy(alpha = 0.28f).compositeOverDark(bgTint),
            accent = primary,
            accentSoft = primary.copy(alpha = 0.20f),
            gold = secondary,
            goldSoft = secondary.copy(alpha = 0.22f),
        )
    } else {
        val primary = rawPrimary.ensureMaxLuminance(0.34f)
        val gold = rawSecondary.ensureMaxLuminance(0.40f)
        base.copy(
            accent = primary,
            accentSoft = primary.copy(alpha = 0.14f),
            gold = gold,
            goldSoft = gold.copy(alpha = 0.14f),
        )
    }
}

private fun Color.perceivedLuminance(): Float =
    0.2126f * red + 0.7152f * green + 0.0722f * blue

private fun Color.ensureMinLuminance(minLum: Float): Color {
    val lum = perceivedLuminance()
    if (lum >= minLum) return this
    val t = ((minLum - lum) / (1f - lum).coerceAtLeast(0.01f)).coerceIn(0f, 0.78f)
    return Color(
        red = red + (1f - red) * t,
        green = green + (1f - green) * t,
        blue = blue + (1f - blue) * t,
        alpha = alpha,
    )
}

private fun Color.ensureMaxLuminance(maxLum: Float): Color {
    val lum = perceivedLuminance()
    if (lum <= maxLum) return this
    val factor = (maxLum / lum.coerceAtLeast(0.01f)).coerceIn(0.28f, 1f)
    return Color(
        red = red * factor,
        green = green * factor,
        blue = blue * factor,
        alpha = alpha,
    )
}

private fun Color.compositeOverDark(backdrop: Color): Color {
    val a = alpha.coerceIn(0f, 1f)
    val inv = 1f - a
    return Color(
        red = (red * a + backdrop.red * inv).coerceIn(0f, 1f),
        green = (green * a + backdrop.green * inv).coerceIn(0f, 1f),
        blue = (blue * a + backdrop.blue * inv).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

fun resolveThemeColors(
    gameTheme: GameTheme,
    darkTheme: Boolean,
    albumPalette: AlbumPalette? = null,
): KeyfallColors = when (gameTheme) {
    GameTheme.NEON -> if (darkTheme) DarkKeyfallColors else LightKeyfallColors
    GameTheme.WINTER_HOLIDAY -> if (darkTheme) WinterDarkKeyfallColors else WinterLightKeyfallColors
    GameTheme.ALBUM_ADAPTIVE -> adaptiveKeyfallColors(albumPalette, darkTheme)
    GameTheme.CYBER_NEON -> if (darkTheme) CyberDarkKeyfallColors else CyberLightKeyfallColors
}
