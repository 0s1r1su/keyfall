package com.keyfall.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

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
