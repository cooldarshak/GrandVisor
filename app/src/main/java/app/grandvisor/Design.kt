package app.grandvisor

import app.grandvisor.scene.rememberBakedRole
import app.grandvisor.scene.bakedVisual

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderState
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent

/**
 * Pitwall's racing-first Material 3 Expressive design tokens. The video canvas
 * stays neutral and visually stable; interactive chrome carries the stronger
 * racing accent, depth, accessible type, shapes, and remote focus ring.
 */
object Ink {
    val background = Color(0xFF07090D)
    /** Panels stay dark enough not to compete with 50 fps video windows. */
    val surface = Color(0xFF151922)
    val surfaceHigh = Color(0xFF282F3A)
    val surfaceLow = Color(0xFF10141B)
    val outline = Color(0xFF515D6F)
    val primary = Color(0xFFF7F8FC)
    val secondary = Color(0xFFBAC3D2)
    val tertiary = Color(0xFF8390A2)
    val accent = Color(0xFFE10600)
    /** Race red remains a semantic live/error color as well as a brand accent. */
    val live = Color(0xFFFF453A)
}

/**
 * Compact video-first typography; larger text and touch targets live in browsing and settings.
 */
object Type {
    val largeTitle = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.02).em, color = Ink.primary)
    val title1 = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.015).em, color = Ink.primary)
    val title2 = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em, color = Ink.primary)
    val headline = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.005).em, color = Ink.primary)
    val body = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, color = Ink.primary)
    val subhead = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, color = Ink.secondary)
    val footnote = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.005.em, color = Ink.secondary)
    val caption = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.01.em, color = Ink.secondary)
}

// One device lookup per theme, shared across the picker grid, tower and player controls.
// Isolated previews and tests without AppTheme still query their own display context.
private val LocalControlTv = compositionLocalOf<Boolean?> { null }

@Composable
internal fun rememberControlTv(): Boolean {
    LocalControlTv.current?.let { return it }
    val context = LocalContext.current
    return remember(context) { isTvDevice(context) }
}

internal val LocalAppStyle = compositionLocalOf { AppStyle.DEFAULT }
internal val LocalAppearance = compositionLocalOf { AppAppearance.DARK }

/** App surfaces follow the appearance setting. Video HUD drawing keeps its own contrast. */
internal object UiInk {
    val background @Composable @ReadOnlyComposable get() = LocalPalette.current.background
    val surface @Composable @ReadOnlyComposable get() = LocalPalette.current.surface
    val surfaceLow @Composable @ReadOnlyComposable get() = LocalPalette.current.surfaceLow
    val surfaceHigh @Composable @ReadOnlyComposable get() = LocalPalette.current.surfaceHigh
    val outline @Composable @ReadOnlyComposable get() = LocalPalette.current.outline
    val primary @Composable @ReadOnlyComposable get() = LocalPalette.current.primary
    val secondary @Composable @ReadOnlyComposable get() = LocalPalette.current.secondary
    val tertiary @Composable @ReadOnlyComposable get() = LocalPalette.current.tertiary
    val accent @Composable @ReadOnlyComposable get() = LocalPalette.current.accent
    val onAccent @Composable @ReadOnlyComposable get() = LocalPalette.current.onAccent
    val selection @Composable @ReadOnlyComposable get() = LocalPalette.current.selection
    val selectedSurface @Composable @ReadOnlyComposable get() = LocalPalette.current.selectedSurface
    val live @Composable @ReadOnlyComposable get() = LocalPalette.current.live
}

internal object UiType {
    val largeTitle @Composable @ReadOnlyComposable get() = Type.largeTitle.copy(color = UiInk.primary, fontFamily = LocalAppStyle.current.displayFace ?: Type.largeTitle.fontFamily)
    val title1 @Composable @ReadOnlyComposable get() = Type.title1.copy(color = UiInk.primary, fontFamily = LocalAppStyle.current.displayFace ?: Type.title1.fontFamily)
    val title2 @Composable @ReadOnlyComposable get() = Type.title2.copy(color = UiInk.primary, fontFamily = LocalAppStyle.current.displayFace ?: Type.title2.fontFamily)
    val headline @Composable @ReadOnlyComposable get() = Type.headline.copy(color = UiInk.primary)
    val body @Composable @ReadOnlyComposable get() = Type.body.copy(color = UiInk.primary)
    val subhead @Composable @ReadOnlyComposable get() = Type.subhead.copy(color = UiInk.secondary)
    val footnote @Composable @ReadOnlyComposable get() = Type.footnote.copy(color = UiInk.secondary)
    val caption @Composable @ReadOnlyComposable get() = Type.caption.copy(color = UiInk.secondary)
}

/** The one curve every transition uses: fast start, gentle settle. */
val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)

object Motion {
    const val PRESS_MS = 90
    const val SCREEN_MS = 380
    const val FADE_MS = 220
    // Browsing should respond quickly even when the video player runs at 50fps.
    // Keep the longer SCREEN_MS for protected SurfaceView/video geometry moves.
    const val BROWSE_NAV_MS = 240
    const val BROWSE_FADE_MS = 140
    // Fast control feedback without changing protected video geometry motion.
    const val CHROME_MS = 140
}

/**
 * Scrolling to whatever the remote moves onto, as on a phone: just far enough to show it. On a
 * TV, Compose instead slides everything focused to a third of the way in, which pulled home's
 * carousel half a slide sideways, where it fought its own snap and shook between the two.
 */
@OptIn(ExperimentalFoundationApi::class)
internal val PhoneScrolling = object : BringIntoViewSpec {}

/** Use the same nearest-edge destination with less settling time between remote presses. */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("OVERRIDE_DEPRECATION") // Compose 1.13's ContentInViewNode still reads this spec.
internal class TvFocusScrolling(reducedMotion: Boolean) : BringIntoViewSpec {
    override val scrollAnimationSpec = if (reducedMotion) snap<Float>() else
        spring<Float>(stiffness = Spring.StiffnessHigh)
}

/** Accessibility: respect Android's system-wide Remove Animations setting. */
internal val LocalReduceMotion = compositionLocalOf { false }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppTheme(appearance: AppAppearance = AppAppearance.DARK, style: AppStyle = AppStyle.DEFAULT, content: @Composable () -> Unit) {
    val reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled()
    val television = rememberControlTv()
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides if (television) remember(reducedMotion) { TvFocusScrolling(reducedMotion) } else PhoneScrolling,
        LocalReduceMotion provides reducedMotion,
        LocalAppearance provides style.resolve(appearance),
        LocalPalette provides style.paletteFor(appearance),
        LocalAppStyle provides style,
        LocalControlTv provides television,
    ) { Theme(content) }
}

@Composable
private fun Theme(content: @Composable () -> Unit) {
    val scheme = if (LocalAppearance.current == AppAppearance.LIGHT) lightColorScheme() else darkColorScheme()
    MaterialExpressiveTheme(
        colorScheme = scheme.copy(
            background = UiInk.background,
            onBackground = UiInk.primary,
            surface = UiInk.surface,
            surfaceContainer = UiInk.surface,
            surfaceContainerLowest = UiInk.background,
            surfaceContainerLow = UiInk.surfaceLow,
            surfaceContainerHigh = UiInk.surfaceHigh,
            surfaceContainerHighest = UiInk.surfaceHigh,
            outline = UiInk.outline,
            outlineVariant = UiInk.surfaceHigh,
            primary = UiInk.accent,
            onPrimary = UiInk.onAccent,
            secondary = UiInk.secondary,
            onSecondary = UiInk.background,
            onSurface = UiInk.primary,
            onSurfaceVariant = UiInk.secondary,
            surfaceVariant = UiInk.surfaceHigh,
            secondaryContainer = UiInk.surfaceHigh,
            onSecondaryContainer = UiInk.primary,
            error = UiInk.live,
        ),
        shapes = Shapes(
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(28.dp),
            extraLarge = RoundedCornerShape(36.dp),
        ),
        typography = Typography(
            displayLarge = Type.largeTitle.copy(color = Color.Unspecified),
            headlineLarge = Type.title1.copy(color = Color.Unspecified),
            headlineMedium = Type.title2.copy(color = Color.Unspecified),
            titleLarge = Type.headline.copy(color = Color.Unspecified),
            bodyLarge = Type.body.copy(color = Color.Unspecified),
            bodyMedium = Type.subhead.copy(color = Color.Unspecified),
            labelLarge = Type.footnote.copy(color = Color.Unspecified),
            labelMedium = Type.caption.copy(color = Color.Unspecified),
        ),
        content = content,
    )
}

/** Forward the original clickable interactions. Only the pressed cell notifies the
 * picker, without a separate collecting coroutine for each visible and prefetched cell.
 * Release is still handled by clickable, including keyboard and accessibility clicks. */
internal class PressIntentSource(
    private val source: MutableInteractionSource = MutableInteractionSource(),
    private val onPressedChanged: ((Boolean) -> Unit)? = null,
    private val onIntent: (Boolean) -> Unit,
) : MutableInteractionSource by source {
    private var active: MutableSet<PressInteraction.Press>? = null

    private fun end(press: PressInteraction.Press) {
        val presses = active ?: return
        if (presses.remove(press) && presses.isEmpty()) onPressedChanged?.invoke(false)
    }

    private fun observe(event: Interaction) {
        when (event) {
            is PressInteraction.Press -> {
                if (onPressedChanged != null) {
                    val presses = active ?: mutableSetOf<PressInteraction.Press>().also { active = it }
                    if (presses.add(event) && presses.size == 1) onPressedChanged(true)
                }
                onIntent(true)
            }
            is PressInteraction.Release -> end(event.press)
            is PressInteraction.Cancel -> {
                end(event.press)
                onIntent(false)
            }
        }
    }

    override suspend fun emit(interaction: Interaction) {
        source.emit(interaction)
        observe(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        if (!source.tryEmit(interaction)) return false
        observe(interaction)
        return true
    }
}

/**
 * Touch-down can shrink the target. Accepted touch, key and accessibility actions share the
 * same activation feedback, with a steady focus ring for keyboard and remote navigation.
 */
fun Modifier.pressable(
    enabled: Boolean = true,
    scaleTo: Float = 0.97f,
    selection: Boolean = false,
    feedbackRadius: Dp = 12.dp,
    onPressIntent: ((Boolean) -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val isTv = rememberControlTv()
    // Read transient focus in the draw phase for ordinary playback. The
    // capture path additionally keys it for the separate recorded display.
    val showFocus = isTv || LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val feedback = if (enabled) rememberControlFeedback() else null
    // Remote focus and activation already draw their own feedback. Avoid a
    // per-control press animation layer on TV and for identity-scale cells.
    val scale = if (isTv || scaleTo == 1f || feedback == null) null else {
        remember(feedback, scaleTo) { feedback.pressScale(scaleTo) }
    }
    val interaction = if (scale != null || (onPressIntent != null && enabled)) {
        val notify by androidx.compose.runtime.rememberUpdatedState(onPressIntent)
        remember(scale) {
            PressIntentSource(onPressedChanged = scale?.let { it::setPressed }) { notify?.invoke(it) }
        }
    } else remember { MutableInteractionSource() }
    val visualRole=rememberBakedRole("press-feedback")
    val focusColor = if (LocalAppStyle.current.cornerLimit == null) Color(0xFF168BFF) else UiInk.selection
    val scaled = if (scale == null) this else graphicsLayer { scaleX = scale.value; scaleY = scale.value }
    val observed = if (visualRole == null) scaled else scaled.bakedVisual(
        visualRole, listOf(enabled,scaleTo,showFocus && focused,focusColor),
        read={listOf(scale?.value ?: 1f,showFocus && focused)})
    observed
        .onFocusChanged { focused = it.isFocused }
        .drawWithContent {
            drawContent()
            if (showFocus && focused) {
                val out = 3.dp.toPx()
                drawRoundRect(
                    focusColor,
                    Offset(-out, -out),
                    Size(size.width + 2 * out, size.height + 2 * out),
                    CornerRadius(12.dp.toPx()),
                    style = Stroke(2.5.dp.toPx()),
                )
            }
        }
        .controlFeedback(feedback, selection, feedbackRadius)
        .clickable(interactionSource = interaction, indication = null, enabled = enabled) {
            feedback?.acknowledge()
            onClick()
        }
}

/** A blue focus outline for native Compose controls such as sliders and map handles. */
fun Modifier.tvFocusRing(): Modifier = composed {
    val isTv = rememberControlTv()
    var focused by remember { mutableStateOf(false) }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val showFocus = isTv || keyboard
    val visualRole=rememberBakedRole("focus-ring")
    val focusColor = if (LocalAppStyle.current.cornerLimit == null) Color(0xFF168BFF) else UiInk.selection
    val observed = if (visualRole == null) this else bakedVisual(
        visualRole,listOf(showFocus && focused,focusColor),read={listOf(showFocus && focused)})
    // Touch-only playback needs no extra draw pass per tower row.
    // Keep the focus observer so a newly attached remote can take over.
    val tracked = observed.onFocusChanged { focused = it.isFocused }
    if (!showFocus) tracked else tracked.drawWithContent {
            drawContent()
            if (focused) {
                val out = 3.dp.toPx()
                drawRoundRect(
                    focusColor,
                    Offset(-out, -out),
                    Size(size.width + 2 * out, size.height + 2 * out),
                    CornerRadius(8.dp.toPx()),
                    style = Stroke(2.5.dp.toPx()),
                )
            }
        }
}

/**
 * One hundred steps across the slider's range. A held remote key naturally sends repeated
 * KeyDown events; accelerate after eight repeats without depending on Android's native event API.
 */
internal fun sliderDpadValue(
    value: Float,
    min: Float,
    max: Float,
    direction: Int,
    repeatCount: Int,
): Float {
    val span = (max - min).coerceAtLeast(0f)
    val multiplier = if (repeatCount >= 8) 5f else 1f
    return (value + direction * span / 100f * multiplier).coerceIn(min, max)
}

/** Compact racing-themed Material 3 slider retaining explicit TV arrow-key control. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AppleSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    trackColor: Color = Color.White.copy(alpha = 0.25f),
    /** The remote is on it: the thumb grows, without moving anything around it. */
    emphasised: Boolean = false,
    steps: Int = 0,
) {
    val reducedMotion = LocalReduceMotion.current
    val feedback = rememberControlFeedback()
    val commit = {
        feedback?.acknowledge()
        onValueChangeFinished?.invoke()
        Unit
    }
    val thumbScale by animateFloatAsState(if (emphasised) 1.5f else 1f,
        tween(if (reducedMotion) 0 else Motion.PRESS_MS, easing = EaseOut), label = "thumb")
    var dpadRepeats by remember { mutableIntStateOf(0) }
    // Material 3 1.5 moved custom thumb/track slots to the state-based overload.
    // Preserve two-way external state (remote, app settings, restore) as well as
    // direct drag updates. An active gesture must not be reset by recomposition.
    val sliderState = remember(valueRange, steps) { SliderState(value = value, steps = steps, trackRange = valueRange) }
    SideEffect {
        if (!sliderState.isDragging && sliderState.value != value) sliderState.value = value
    }
    androidx.compose.material3.Slider(
        state = sliderState,
        onValueChange = { updated ->
            sliderState.value = updated
            onValueChange(updated)
        },
        modifier = modifier
            .tvFocusRing()
            .onFocusChanged { if (!it.isFocused) dpadRepeats = 0 }
            // Preview intercepts TCL D-pad events before Material3 consumes
            // its own arrow keys. Do not also seek the active media player.
            .onPreviewKeyEvent { event ->
                when (event.key) {
                    Key.DirectionLeft, Key.DirectionRight -> when (event.type) {
                        KeyEventType.KeyDown -> {
                            dpadRepeats++
                            val direction = if (event.key == Key.DirectionLeft) -1 else 1
                            // Change the Material-owned state immediately before notifying
                            // the app. Holding a physical remote key can send events faster
                            // than the parent Compose snapshot recomposes; do not step from
                            // the stale externally-supplied value for every repeated key.
                            val next = if (steps > 0) {
                                val increment = (valueRange.endInclusive - valueRange.start) / (steps + 1)
                                (sliderState.value + direction * increment).coerceIn(valueRange.start,valueRange.endInclusive)
                            } else sliderDpadValue(
                                sliderState.value,
                                valueRange.start,
                                valueRange.endInclusive,
                                direction,
                                dpadRepeats,
                            )
                            sliderState.value = next
                            onValueChange(next)
                            true
                        }
                        KeyEventType.KeyUp -> {
                            dpadRepeats = 0
                            commit()
                            true
                        }
                        else -> false
                    }
                    else -> false
                }
            }
            .focusable(),
        onValueChangeFinished = commit,
        thumb = {
            androidx.compose.foundation.layout.Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { scaleX = thumbScale; scaleY = thumbScale }
                    .shadow(3.dp, androidx.compose.foundation.shape.CircleShape)
                    .controlFeedback(feedback, radius = 11.dp).finish(11.dp)
                    // The playback scrim stays dark in both themes. The perimeter also
                    // distinguishes the thumb from light settings and layout panels.
                    .background(Color.White, androidx.compose.foundation.shape.CircleShape)
                    .border(1.dp, Color(0xFF414145), androidx.compose.foundation.shape.CircleShape)
            )
        },
        track = { state ->
            val span = state.trackRange.endInclusive - state.trackRange.start
            val fraction = if (span == 0f) 0f else ((state.value - state.trackRange.start) / span).coerceIn(0f, 1f)
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxWidth().height(6.dp).background(trackColor, androidx.compose.foundation.shape.RoundedCornerShape(3.dp))
            ) {
                androidx.compose.foundation.layout.Box(
                    Modifier.fillMaxWidth(fraction).fillMaxHeight().background(UiInk.selection, androidx.compose.foundation.shape.RoundedCornerShape(3.dp))
                )
            }
        },
    )
}
