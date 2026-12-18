package app.grandvisor

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

internal data class ThemePalette(
    val background: Color,
    val surface: Color,
    val surfaceLow: Color,
    val surfaceHigh: Color,
    val outline: Color,
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    val accent: Color,
    val onAccent: Color,
    val selection: Color,
    val selectedSurface: Color,
    val live: Color,
)

private fun rgb(value: Int) = Color(value or 0xFF000000.toInt())

private fun palette(
    background: Int, surface: Int, low: Int, high: Int, outline: Int,
    primary: Int, secondary: Int, tertiary: Int, accent: Int, onAccent: Int,
    selection: Int, selected: Int, live: Int,
) = ThemePalette(
    rgb(background), rgb(surface), rgb(low), rgb(high), rgb(outline),
    rgb(primary), rgb(secondary), rgb(tertiary), rgb(accent), rgb(onAccent),
    rgb(selection), rgb(selected), rgb(live),
)

private val day = palette(
    0xF9F8F6, 0xFCFBF9, 0xF0EFED, 0xE9E8E6, 0xCECDCB,
    0x202023, 0x515157, 0x66666C, 0x202023, 0xFFFFFF, 0x1757B5, 0xF0F4FA, 0xB42119,
)
private val night = palette(
    0x151517, 0x171719, 0x1D1D20, 0x28282B, 0x48484C,
    0xF5F5F4, 0xC6C6CA, 0xADADB3, 0xF1F1F3, 0x151518, 0x82B8FF, 0x292D35, 0xFF6258,
)
private val matrixDay = palette(
    0xF0F3F9, 0xFCFDFF, 0xE5EAF3, 0xDCE3F0, 0xACB8CB,
    0x202023, 0x515157, 0x66666C, 0x173E90, 0xFFFFFF, 0x104EB9, 0xD2E3FF, 0xB42119,
)
private val matrixNight = palette(
    0x080B11, 0x101722, 0x151D2B, 0x222E42, 0x40516C,
    0xF5F5F4, 0xC6C6CA, 0xADADB3, 0xA9CAFF, 0x081631, 0x96C7FF, 0x1C3356, 0xFF6258,
)
private val mercuryDay = palette(
    0xF5F4F1, 0xFFFFFF, 0xEAEAEA, 0xDADCE0, 0xB9BCC1,
    0x202023, 0x515157, 0x66666C, 0x25272C, 0xFFFFFF, 0xAD370F, 0xFFE6DA, 0xB42119,
)
private val mercuryNight = palette(
    0x0D0D0F, 0x1C1D20, 0x212225, 0x303136, 0x55575C,
    0xF5F5F4, 0xC6C6CA, 0xADADB3, 0xE1E4EB, 0x101114, 0xFF9368, 0x42291F, 0xFF6258,
)

// Separate the action fill from the foreground used on a selected row.
// Bright inks such as pink and yellow need a darker reading color on paper.
private fun palette(
    paper: Int, plate: Int, ink: Int, action: Int, onAction: Int, selection: Int,
    selected: Int, live: Int = 0xAE2118,
): ThemePalette {
    val text = rgb(ink)
    val base = rgb(paper)
    val surface = rgb(plate)
    return ThemePalette(
        base, surface, lerp(base, surface, .65f), lerp(surface, text, .06f),
        lerp(surface, text, .35f), text, lerp(text, base, .14f), lerp(text, base, .20f),
        rgb(action), rgb(onAction), rgb(selection), rgb(selected), rgb(live),
    )
}

internal val LocalPalette = compositionLocalOf { night }

internal fun AppStyle.paletteFor(preference: AppAppearance): ThemePalette {
    val light = resolve(preference) == AppAppearance.LIGHT
    return when (this) {
        AppStyle.DEFAULT -> if (light) day else night
        AppStyle.DOT_MATRIX -> if (light) matrixDay else matrixNight
        AppStyle.MERCURY -> if (light) mercuryDay else mercuryNight
        AppStyle.LIQUID_GLASS -> if (light)
            palette(0xDBECF7, 0xF1FAFF, 0x0C2344, 0x194579, 0xFFFFFF, 0x123F78, 0xC6E3FC)
        else palette(0x0F233C, 0x203C58, 0xFFFFFF, 0xD4F4FF, 0x102843, 0xCCF5FF, 0x285577, 0xFFAD96)
        AppStyle.SOFT_UI -> palette(0xE5EBF2, 0xE5EBF2, 0x263349, 0x2356C9, 0xFFFFFF, 0x1644AC, 0xD3E0F5)
        AppStyle.NEO_BRUTALISM -> palette(0xFFFDF5, 0xFFFFFF, 0x111111, 0xFFE342, 0x111111, 0x111111, 0xFF73B8)
        AppStyle.CLAY -> palette(0xFFF4F0, 0xE9DEFF, 0x342953, 0x7042C2, 0xFFFFFF, 0x47278E, 0xB3EDDC)
        AppStyle.PLASMA -> palette(0x060711, 0x15162B, 0xF1F3FF, 0x79F9EA, 0x041614, 0x79F9EA, 0x252454, 0xFF899A)
        AppStyle.HARDWARE -> palette(0xE6E2D5, 0xD4D2CA, 0x272824, 0xAC3111, 0xFFFFFF, 0x752208, 0xFCE2B6)
        AppStyle.RETRO -> if (light)
            palette(0xFFFFFF, 0xFFFFFF, 0x000000, 0x000000, 0xFFFFFF, 0x000000, 0xDDDDDD, 0x000000)
        else palette(0x000000, 0x000000, 0xFFFFFF, 0xFFFFFF, 0x000000, 0xFFFFFF, 0x252525, 0xFFFFFF)
        AppStyle.SKETCH -> palette(0xFFFDF3, 0xFFF9E7, 0x182E4D, 0xFDE974, 0x162E45, 0x182E4D, 0xFFE778)
        AppStyle.BAUHAUS -> palette(0xF8F1DE, 0xFEF7E4, 0x181912, 0xC62C19, 0xFFFFFF, 0x102C75, 0xF4C232)
        AppStyle.CRT -> palette(0x010904, 0x061D10, 0x8BFFA4, 0x70FF93, 0x001808, 0x9AFFA6, 0x0D4323, 0xA6FFBF)
        AppStyle.SWISS -> if (light)
            palette(0xFFFFFF, 0xF7F6F3, 0x171716, 0xC4221B, 0xFFFFFF, 0xA01410, 0xFCE4DF)
        else palette(0x111110, 0x242423, 0xFCFAF4, 0xFF6154, 0x120505, 0xFF9988, 0x42221E, 0xFF9382)
        AppStyle.RISO -> palette(0xFFF2D6, 0xFFF7E5, 0x16347B, 0xFF6397, 0x150B32, 0x10235D, 0xFFCE40)
    }
}
