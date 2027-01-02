package com.keyfall.app.game

import androidx.compose.ui.graphics.Color
import com.keyfall.app.data.AlbumPalette
import com.keyfall.app.ui.theme.CyberCyan
import com.keyfall.app.ui.theme.CyberDarkKeyfallColors
import com.keyfall.app.ui.theme.CyberGold
import com.keyfall.app.ui.theme.CyberLightKeyfallColors
import com.keyfall.app.ui.theme.CyberMagenta
import com.keyfall.app.ui.theme.CyberNightBg
import com.keyfall.app.ui.theme.CyberNightSurface
import com.keyfall.app.ui.theme.DarkKeyfallColors
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.LightKeyfallColors
import com.keyfall.app.ui.theme.WinterDarkKeyfallColors
import com.keyfall.app.ui.theme.WinterLightKeyfallColors
import com.keyfall.app.ui.theme.defaultGameThemeForMonth
import com.keyfall.app.ui.theme.resolveThemeColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class CyberThemeAndStageTest {

    private fun linearize(channel: Float): Double {
        val c = channel.toDouble().coerceIn(0.0, 1.0)
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = maxOf(relativeLuminance(fg), relativeLuminance(bg))
        val l2 = minOf(relativeLuminance(fg), relativeLuminance(bg))
        return (l1 + 0.05) / (l2 + 0.05)
    }

    @Test
    fun legacyGameThemeOrdinalsAndDefaultsArePreserved() {
        assertEquals(4, GameTheme.entries.size)
        assertEquals(0, GameTheme.NEON.ordinal)
        assertEquals(1, GameTheme.WINTER_HOLIDAY.ordinal)
        assertEquals(2, GameTheme.ALBUM_ADAPTIVE.ordinal)
        assertEquals(3, GameTheme.CYBER_NEON.ordinal)

        assertEquals(GameTheme.WINTER_HOLIDAY, defaultGameThemeForMonth(12))
        assertEquals(GameTheme.WINTER_HOLIDAY, defaultGameThemeForMonth(1))
        assertEquals(GameTheme.NEON, defaultGameThemeForMonth(6))

        assertEquals("Классика+", GameTheme.NEON.label)
        assertEquals("Неон Cyber", GameTheme.CYBER_NEON.label)
    }

    @Test
    fun cyberNeonPaletteColorsAreExactAndUnique() {
        assertEquals(Color(0xFF070812), CyberNightBg)
        assertEquals(Color(0xFF0D1021), CyberNightSurface)
        assertEquals(Color(0xFF00E5FF), CyberCyan)
        assertEquals(Color(0xFFFF2E93), CyberMagenta)
        assertEquals(Color(0xFFFFC400), CyberGold)

        val cyberDark = resolveThemeColors(GameTheme.CYBER_NEON, darkTheme = true)
        val cyberLight = resolveThemeColors(GameTheme.CYBER_NEON, darkTheme = false)

        assertEquals(CyberDarkKeyfallColors, cyberDark)
        assertEquals(CyberLightKeyfallColors, cyberLight)
        assertEquals(CyberNightBg, cyberDark.bg)
        assertEquals(CyberNightSurface, cyberDark.surface)
        assertEquals(CyberCyan, cyberDark.accent)
        assertEquals(CyberGold, cyberDark.gold)

        val sampleAlbum = AlbumPalette(
            primaryArgb = 0xFF336699.toInt(),
            secondaryArgb = 0xFFFF9900.toInt(),
            backgroundTintArgb = 0xFF101824.toInt(),
        )
        assertEquals(cyberDark, resolveThemeColors(GameTheme.CYBER_NEON, darkTheme = true, albumPalette = sampleAlbum))
        assertNotEquals(cyberDark, cyberLight)
        assertNotEquals(DarkKeyfallColors, cyberDark)
        assertNotEquals(WinterDarkKeyfallColors, cyberDark)
        assertNotEquals(LightKeyfallColors, cyberLight)
        assertNotEquals(WinterLightKeyfallColors, cyberLight)
        assertNotEquals(resolveThemeColors(GameTheme.ALBUM_ADAPTIVE, darkTheme = true, albumPalette = sampleAlbum), cyberDark)
    }

    @Test
    fun cyberDarkPaletteHasHighTextAndAccentContrast() {
        val c = CyberDarkKeyfallColors
        assertTrue("textPrimary/bg", contrastRatio(c.textPrimary, c.bg) >= 12.0)
        assertTrue("textPrimary/card", contrastRatio(c.textPrimary, c.card) >= 12.0)
        assertTrue("textMuted/bg", contrastRatio(c.textMuted, c.bg) >= 7.0)
        assertTrue("textMuted/card", contrastRatio(c.textMuted, c.card) >= 6.0)
        assertTrue("textLight/bg", contrastRatio(c.textLight, c.bg) >= 4.5)
        assertTrue("tileText/tilePrimary", contrastRatio(c.tileText, c.tilePrimary) >= 10.0)
        assertTrue("tileText/tileLong", contrastRatio(c.tileText, c.tileLong) >= 10.0)
        assertTrue("buttonFg/buttonBg", contrastRatio(c.buttonFg, c.buttonBg) >= 10.0)
        assertTrue("accent/bg", contrastRatio(c.accent, c.bg) >= 10.0)
        assertTrue("gold/bg", contrastRatio(c.gold, c.bg) >= 10.0)
        assertTrue("ok/bg", contrastRatio(c.ok, c.bg) >= 10.0)
        assertTrue("error/bg", contrastRatio(c.error, c.bg) >= 5.0)
    }

    @Test
    fun cyberLightPaletteHasHighTextAndButtonContrast() {
        val c = CyberLightKeyfallColors
        assertTrue("textPrimary/bg", contrastRatio(c.textPrimary, c.bg) >= 12.0)
        assertTrue("textPrimary/card", contrastRatio(c.textPrimary, c.card) >= 15.0)
        assertTrue("textMuted/bg", contrastRatio(c.textMuted, c.bg) >= 6.5)
        assertTrue("textLight/bg", contrastRatio(c.textLight, c.bg) >= 4.5)
        assertTrue("tileText/tilePrimary", contrastRatio(c.tileText, c.tilePrimary) >= 12.0)
        assertTrue("tileText/tileLong", contrastRatio(c.tileText, c.tileLong) >= 12.0)
        assertTrue("buttonFg/buttonBg", contrastRatio(c.buttonFg, c.buttonBg) >= 10.0)
        assertTrue("accent/card", contrastRatio(c.accent, c.card) >= 4.5)
        assertTrue("error/card", contrastRatio(c.error, c.card) >= 4.5)
        assertTrue("ok/card", contrastRatio(c.ok, c.card) >= 4.5)
    }
}
