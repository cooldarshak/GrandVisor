package app.grandvisor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.*
import org.junit.Test

class ThemePaletteTest {
    @Test fun originalStylesAndAllTwelveStudiesRemainAvailable() {
        assertEquals(listOf("DEFAULT", "DOT_MATRIX", "MERCURY"), AppStyle.entries.take(3).map { it.name })
        assertEquals(15, AppStyle.entries.map { it.label }.distinct().size)
        assertEquals(21, AppStyle.entries.flatMap { style ->
            AppAppearance.entries.map(style::paletteFor)
        }.distinct().size)
    }

    @Test fun onlyAdaptiveStylesFollowTheSavedPreference() {
        val adaptive = setOf(AppStyle.DEFAULT, AppStyle.DOT_MATRIX, AppStyle.MERCURY,
            AppStyle.LIQUID_GLASS, AppStyle.RETRO, AppStyle.SWISS)
        for (style in AppStyle.entries) {
            val day = style.paletteFor(AppAppearance.LIGHT)
            val night = style.paletteFor(AppAppearance.DARK)
            if (style in adaptive) {
                assertTrue(style.name, day.surface.luminance() > night.surface.luminance())
            } else {
                assertEquals(style.name, day, night)
                val dark = style == AppStyle.PLASMA || style == AppStyle.CRT
                assertEquals(style.name, dark, style.fixedMode == AppAppearance.DARK)
            }
        }
    }

    @Test fun controlsAndSelectedLabelsHaveReadableContrast() {
        for (style in AppStyle.entries) for (mode in AppAppearance.entries) {
            val palette = style.paletteFor(mode)
            fun checkContrast(a: Color, b: Color) {
                val first = a.luminance() + .05f
                val second = b.luminance() + .05f
                val ratio = maxOf(first, second) / minOf(first, second)
                assertTrue("$style $mode $a on $b contrast $ratio", ratio >= 4.5f)
            }
            with(palette) {
                checkContrast(primary, background)
                checkContrast(primary, surface)
                checkContrast(secondary, surface)
                checkContrast(onAccent, accent)
                checkContrast(selection, selectedSurface)
                checkContrast(primary, selectedSurface)
            }
        }
    }
}
