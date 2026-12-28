package app.grandvisor

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.grandvisor.scene.bakedVisual
import app.grandvisor.scene.rememberBakedRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val CONTROL_FEEDBACK_MS = 700
private const val CONTROL_FEEDBACK_SWEEP_MS = 125f

/** The first actual touch starts animation work. Idle cells need no collector or tween. */
internal class ControlPressScale(private val scope: CoroutineScope, private val target: Float) {
    var value by mutableFloatStateOf(1f)
        private set
    private var animation: Job? = null

    fun setPressed(pressed: Boolean) {
        animation?.cancel()
        val end = if (pressed) target else 1f
        if (end == value) return
        animation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            animate(value, end, animationSpec = tween(Motion.PRESS_MS, easing = EaseOut)) { current, _ ->
                value = current
            }
        }
    }
}

/** Feedback starts on activation. A repeated press replaces the previous sweep. */
internal class ControlFeedback(private val scope: CoroutineScope) {
    var progress by mutableFloatStateOf(1f)
        private set

    private var animation: Job? = null

    fun pressScale(target: Float) = ControlPressScale(scope, target)

    fun acknowledge() {
        animation?.cancel()
        progress = 0f
        animation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            animate(0f, 1f, animationSpec = tween(CONTROL_FEEDBACK_MS, easing = LinearEasing)) { value, _ ->
                progress = value
            }
        }
    }
}

@Composable
internal fun rememberControlFeedback(): ControlFeedback? {
    // Leaving this composition also cancels an in-flight sweep if reduced motion is enabled.
    if (LocalReduceMotion.current) return null
    val scope = rememberCoroutineScope()
    return remember(scope) { ControlFeedback(scope) }
}

@Composable
internal fun Modifier.controlFeedback(
    feedback: ControlFeedback?,
    selection: Boolean = false,
    radius: Dp = 12.dp,
): Modifier {
    if (feedback == null) return this
    val style = LocalAppStyle.current
    val blue = UiInk.selection
    val corner = minOf(radius, style.cornerLimit ?: radius)
    val dark = LocalAppearance.current == AppAppearance.DARK
    val yellow = if (dark) Color(0xFFFFD761) else Color(0xFFC68100)
    val red = if (dark) Color(0xFFFF6758) else Color(0xFFD34437)
    val role = rememberBakedRole("control-activation")
    return bakedVisual(role, listOf(blue, selection, radius, dark, style), read = { listOf(feedback.progress) })
        .drawWithCache {
            val line = 2.dp.toPx()
            val inset = line / 2
            val maxRadius = (size.minDimension - line).coerceAtLeast(0f) / 2
            val r = CornerRadius((corner.toPx() - inset).coerceIn(0f, maxRadius))
            val outline = Size((size.width - line).coerceAtLeast(0f), (size.height - line).coerceAtLeast(0f))
            // Idle buttons never need a gradient. Allocate once on first use for this draw cache.
            val brush by lazy(LazyThreadSafetyMode.NONE) {
                if (style == AppStyle.MERCURY) {
                    Brush.horizontalGradient(listOf(blue, Color.White, blue))
                } else if (style == AppStyle.DOT_MATRIX) {
                    Brush.horizontalGradient(listOf(blue, Color(0xFFAE91FF), Color(0xFFFF876C)))
                } else if (style == AppStyle.PLASMA) {
                    Brush.horizontalGradient(listOf(blue, Color(0xFFAC7CFF), blue))
                } else if (style != AppStyle.DEFAULT) {
                    Brush.horizontalGradient(listOf(blue.copy(.5f), blue, blue.copy(.85f)))
                } else if (selection) {
                    Brush.horizontalGradient(0f to blue, 0.56f to blue, 0.78f to yellow, 1f to red)
                } else {
                    val edge = blue.copy(alpha = 0.4f)
                    Brush.horizontalGradient(listOf(edge, blue, edge))
                }
            }
            onDrawWithContent {
                drawContent()
                val progress = feedback.progress
                if (progress < 1f && outline.width > 0f && outline.height > 0f) {
                    val alpha = ((1f - progress) * 1.7f).coerceAtMost(1f)
                    val duration = when (style) {
                        AppStyle.DEFAULT -> CONTROL_FEEDBACK_SWEEP_MS
                        AppStyle.DOT_MATRIX -> 340f
                        AppStyle.MERCURY, AppStyle.LIQUID_GLASS -> 480f
                        AppStyle.NEO_BRUTALISM, AppStyle.HARDWARE, AppStyle.BAUHAUS -> 95f
                        AppStyle.PLASMA, AppStyle.SWISS, AppStyle.SKETCH -> 370f
                        else -> 230f
                    }
                    val sweepProgress = (progress * CONTROL_FEEDBACK_MS / duration)
                        .coerceAtMost(1f)
                    val travel = when (style) {
                        AppStyle.DOT_MATRIX, AppStyle.RETRO, AppStyle.CRT -> (sweepProgress * 16).toInt() / 16f
                        AppStyle.NEO_BRUTALISM, AppStyle.RISO -> (sweepProgress * 3).toInt() / 3f
                        AppStyle.CLAY, AppStyle.SOFT_UI -> EaseOut.transform(sweepProgress)
                        else -> sweepProgress
                    }
                    val visibleWidth = size.width * (0.25f + 0.75f * travel)
                    if (style == AppStyle.MERCURY || style == AppStyle.LIQUID_GLASS) {
                        val x = (1.5f * travel - .25f) * size.width
                        clipRect(left = (x - size.width * .1f).coerceAtLeast(0f), right = x.coerceAtLeast(0f)) {
                            drawRoundRect(Color.White, cornerRadius = r, alpha = .16f * alpha)
                        }
                    }
                    clipRect(right = visibleWidth) {
                        drawRoundRect(
                            brush, topLeft = Offset(inset, inset), size = outline,
                            cornerRadius = r, alpha = alpha, style = Stroke(line),
                        )
                    }
                }
            }
        }
}
