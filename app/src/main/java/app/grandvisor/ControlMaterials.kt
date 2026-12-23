package app.grandvisor

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Draw only. Keep focus, touch bounds and semantics on the original control. */
@Composable
internal fun Modifier.finish(radius: Dp): Modifier {
    val style = LocalAppStyle.current
    if (style == AppStyle.DEFAULT) return this
    style.cornerLimit?.let { return themeFinish(style, LocalPalette.current, minOf(radius, it)) }
    val matrix = style == AppStyle.DOT_MATRIX
    val ink = UiInk.primary
    return drawWithCache {
        val half = size.minDimension / 2
        val r = CornerRadius(radius.toPx().coerceAtMost(half))
        val bright = Color.White
        val shade = Color.Black
        val rim = Brush.verticalGradient(listOf(bright.copy(.58f), ink.copy(.16f), shade.copy(.3f), bright.copy(.35f)))
        val sheen = Brush.verticalGradient(0f to bright.copy(.32f), .36f to bright.copy(.04f),
            .52f to shade.copy(.07f), .86f to bright.copy(.1f), 1f to shade.copy(.2f))
        val stroke = Stroke(1.dp.toPx())
        val dots = Path()
        if (matrix) {
            val pitch = 3.dp.toPx()
            var y = pitch
            while (y < size.height - pitch / 2) {
                val edge = (r.x - minOf(y, size.height - y)).coerceAtLeast(0f)
                val margin = r.x - kotlin.math.sqrt(r.x * r.x - edge * edge) + pitch / 2
                var x = pitch
                while (x < size.width - margin) {
                    if (x > margin) dots.addOval(androidx.compose.ui.geometry.Rect(Offset(x,y), pitch * .22f))
                    x += pitch
                }
                y += pitch
            }
        }
        onDrawWithContent {
            drawContent()
            if (matrix) drawPath(dots, ink.copy(.11f))
            else drawRoundRect(sheen, cornerRadius = r)
            drawRoundRect(rim, cornerRadius = r, style = stroke)
        }
    }
}

// A translucent lattice leaves fine icon strokes readable between LED cells.
@Composable
internal fun Modifier.matrixGlyph(): Modifier {
    if (LocalAppStyle.current != AppStyle.DOT_MATRIX) return this
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val lattice = Path()
        val pitch = 2.4.dp.toPx()
        var x = pitch
        while (x < size.width) {
            lattice.moveTo(x, 0f)
            lattice.lineTo(x, size.height)
            x += pitch
        }
        var y = pitch
        while (y < size.height) {
            lattice.moveTo(0f, y)
            lattice.lineTo(size.width, y)
            y += pitch
        }
        val line = Stroke(.55.dp.toPx())
        onDrawWithContent {
            drawContent()
            drawPath(lattice, Color.Black.copy(.65f), style = line, blendMode = BlendMode.DstOut)
        }
    }
}

@Composable
internal fun StyledSwitch(checked: Boolean) {
    val style = LocalAppStyle.current
    val matrix = style == AppStyle.DOT_MATRIX
    val progress = animateFloatAsState(if (checked) 1f else 0f,
        tween(if (LocalReduceMotion.current) 0 else if (matrix) 240 else 410), label = "Switch")
    val base = UiInk.surfaceHigh
    val corner = style.cornerLimit
    val on = UiInk.selection
    val off = UiInk.secondary
    Canvas(Modifier.size(52.dp, 32.dp).finish(16.dp)) {
        val p = progress.value
        val radius = size.height / 2
        val center = Offset(radius + (size.width - 2 * radius) * p, radius)
        val color = lerp(off, on, p)
        scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
            drawRoundRect(base, cornerRadius = CornerRadius(minOf(radius, corner?.toPx() ?: radius)))
            if (corner != null) {
                val half = 10.dp.toPx()
                val thumb = Size(half * 2, half * 2)
                drawRoundRect(color, center - Offset(half, half), thumb, CornerRadius(minOf(half, corner.toPx())))
                if (checked) {
                    drawLine(base, center - Offset(0f, half / 2), center + Offset(0f, half / 2), 2.dp.toPx())
                } else {
                    drawCircle(base, half * .45f, center, style = Stroke(1.5.dp.toPx()))
                }
            } else if (matrix) {
                drawCircle(color, 11.dp.toPx(), center)
                for (i in -2..2) for (j in -2..2) {
                    if (if (checked) i*i+j*j <= 5 else i == 0) {
                        drawCircle(base, 1.dp.toPx(), center + Offset(i * 3.dp.toPx(), j * 3.dp.toPx()))
                    }
                }
            } else {
                val stretch = (1 - abs(2*p - 1)) * 5.dp.toPx()
                val bounds = Size(24.dp.toPx() + stretch * 2, 24.dp.toPx())
                drawOval(Brush.verticalGradient(listOf(Color.White, Color(0xFF858991), Color.White, Color.DarkGray)),
                    center - Offset(bounds.width / 2, bounds.height / 2), bounds)
                drawCircle(color, 4.dp.toPx(), center)
            }
        }
    }
}
