package app.grandvisor

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Load only the selected display face. Body text, captions and timing data keep their metrics.
private val displayFaces = mapOf(
    AppStyle.NEO_BRUTALISM to R.font.theme_archivoblack,
    AppStyle.CLAY to R.font.theme_fredoka,
    AppStyle.PLASMA to R.font.theme_orbitron,
    AppStyle.HARDWARE to R.font.theme_vt323,
    AppStyle.RETRO to R.font.theme_vt323,
    AppStyle.SKETCH to R.font.theme_caveat,
    AppStyle.BAUHAUS to R.font.theme_jost,
    AppStyle.CRT to R.font.theme_vt323,
    AppStyle.SWISS to R.font.theme_instrumentserif,
    AppStyle.RISO to R.font.theme_barlowcondensed,
).mapValues { FontFamily(Font(it.value)) }

internal val AppStyle.displayFace: FontFamily?
    get() = displayFaces[this] ?: when (this) {
        AppStyle.LIQUID_GLASS, AppStyle.SOFT_UI -> FontFamily.SansSerif
        else -> null
    }

internal val AppStyle.cornerLimit: Dp?
    get() = when (this) {
        AppStyle.DEFAULT, AppStyle.DOT_MATRIX, AppStyle.MERCURY -> null
        AppStyle.LIQUID_GLASS, AppStyle.CLAY, AppStyle.SOFT_UI -> 28.dp
        AppStyle.NEO_BRUTALISM, AppStyle.RISO -> 3.dp
        AppStyle.HARDWARE -> 7.dp
        AppStyle.PLASMA -> 14.dp
        AppStyle.SKETCH -> 10.dp
        AppStyle.RETRO, AppStyle.CRT, AppStyle.SWISS, AppStyle.BAUHAUS -> 0.dp
    }

@Composable
@ReadOnlyComposable
internal fun controlShape(radius: Dp? = null): RoundedCornerShape {
    val limit = LocalAppStyle.current.cornerLimit
    if (limit == null && radius == null) return CircleShape
    return RoundedCornerShape(minOf(limit ?: Dp.Infinity, radius ?: Dp.Infinity))
}

/** Cached paint only. No extra focus targets, touch modifiers, or running clocks. */
internal fun Modifier.themeFinish(style: AppStyle, palette: ThemePalette, radius: Dp) = drawWithCache {
    val ink = palette.primary
    val line = 1.dp.toPx()
    val r = CornerRadius(minOf(radius.toPx(), size.minDimension / 2))
    val white = Color.White
    val black = Color.Black
    val bevel = when (style) {
        AppStyle.LIQUID_GLASS -> Brush.linearGradient(listOf(white.copy(.9f), white.copy(.1f), Color(0x8890DEFF), white.copy(.68f)))
        AppStyle.CLAY, AppStyle.SOFT_UI -> Brush.linearGradient(listOf(white.copy(.92f), white.copy(.04f), Color(0x60465486)))
        AppStyle.PLASMA -> Brush.linearGradient(listOf(Color(0xFF9A7AFF), palette.selection, Color(0xFF7952EA)))
        AppStyle.HARDWARE -> Brush.verticalGradient(listOf(white.copy(.8f), Color.Gray, black.copy(.65f)))
        else -> null
    }
    val gloss = Brush.verticalGradient(listOf(white.copy(.16f), Color.Transparent, black.copy(.055f)))
    val weight = when (style) {
        AppStyle.NEO_BRUTALISM -> 2.5f
        AppStyle.CLAY -> 3.5f
        AppStyle.SOFT_UI -> 3f
        AppStyle.BAUHAUS, AppStyle.RISO, AppStyle.HARDWARE -> 1.6f
        else -> 1f
    } * line
    val origin = Offset(weight / 2, weight / 2)
    val bounds = Size((size.width - weight).coerceAtLeast(0f), (size.height - weight).coerceAtLeast(0f))
    val rim = Stroke(weight)
    val edge = when (style) {
        AppStyle.SWISS -> palette.outline
        AppStyle.CRT -> ink.copy(.65f)
        else -> ink
    }
    onDrawWithContent {
        drawContent()
        if (bevel != null) {
            if (style == AppStyle.PLASMA) {
                drawRoundRect(bevel, origin, bounds, r, alpha = .18f, style = Stroke(5 * line))
            } else {
                drawRoundRect(gloss, cornerRadius = r)
            }
            drawRoundRect(bevel, origin, bounds, r, style = rim)
        } else {
            drawRoundRect(edge, origin, bounds, r, style = rim)
        }
        val w = size.width
        val h = size.height
        when (style) {
            AppStyle.NEO_BRUTALISM, AppStyle.RISO -> {
                val shadow = if (style == AppStyle.RISO) Color(0xFFF32374) else ink
                drawLine(shadow, Offset(3*line, h-line), Offset(w, h-line), 2*line)
                drawLine(shadow, Offset(w-line, 3*line), Offset(w-line, h), 2*line)
            }
            AppStyle.SKETCH -> drawLine(ink.copy(.6f), Offset(6*line, h-2*line), Offset(w-7*line, h-line), line)
            AppStyle.BAUHAUS -> drawRect(Color(0xFF174499), Offset.Zero, Size(3*line, h))
            AppStyle.SWISS -> drawLine(palette.accent, Offset.Zero, Offset(w*.20f, 0f), 3*line)
            AppStyle.HARDWARE, AppStyle.CRT -> {
                var y = 2*line
                while (y < h) {
                    drawLine(black.copy(if (style == AppStyle.CRT) .13f else .045f), Offset(r.x, y), Offset(w-r.x, y), line*.6f)
                    y += 3*line
                }
            }
            AppStyle.RETRO -> drawLine(ink, Offset(0f,h-line), Offset(w,h-line), line*2)
            else -> Unit
        }
    }
}

/** Static details on cards and sheets, behind content and away from the video layer. */
@Composable
internal fun Modifier.panelFinish(radius: Dp): Modifier {
    val style = LocalAppStyle.current
    val limit = style.cornerLimit ?: return this
    val ink = UiInk.primary
    val accent = UiInk.accent
    val corner = minOf(limit, radius)
    return drawWithCache {
        val unit = 1.dp.toPx()
        val outline = Stroke(if (style == AppStyle.NEO_BRUTALISM) unit * 3 else unit)
        val r = CornerRadius(corner.toPx())
        val points = mutableListOf<Offset>()
        if (style == AppStyle.RISO || style == AppStyle.SKETCH) {
            val pitch = if (style == AppStyle.SKETCH) 13.dp.toPx() else 6.dp.toPx()
            var y = pitch / 2
            while (y < size.height) {
                var x = pitch / 2
                while (x < size.width) {
                    points.add(Offset(x,y))
                    x += pitch
                }
                y += pitch
            }
        }
        val glow = Brush.linearGradient(listOf(accent.copy(.15f), Color.Transparent, ink.copy(.05f)))
        onDrawWithContent {
            when (style) {
                AppStyle.SKETCH, AppStyle.RISO ->
                    drawPoints(points, androidx.compose.ui.graphics.PointMode.Points, ink.copy(.12f), 1.4f * unit)
                AppStyle.RETRO -> repeat(3) { i ->
                    drawLine(ink, Offset(0f, i * 2 * unit), Offset(size.width, i * 2 * unit), unit)
                }
                AppStyle.SWISS -> drawLine(ink, Offset.Zero, Offset(size.width, 0f), 2 * unit)
                AppStyle.BAUHAUS -> drawRect(Color(0xFF174499), size = Size(size.width * .25f, 3 * unit))
                AppStyle.HARDWARE, AppStyle.CRT, AppStyle.NEO_BRUTALISM -> Unit
                else -> drawRoundRect(glow, cornerRadius = r)
            }
            drawContent()
            val edge = when (style) {
                AppStyle.NEO_BRUTALISM, AppStyle.SKETCH, AppStyle.RETRO, AppStyle.BAUHAUS -> ink
                AppStyle.PLASMA, AppStyle.CRT, AppStyle.RISO -> accent.copy(.8f)
                AppStyle.LIQUID_GLASS -> Color.White.copy(.8f)
                else -> ink.copy(.23f)
            }
            drawRoundRect(edge, cornerRadius = r, style = outline)
        }
    }
}
