package app.grandvisor

import app.grandvisor.scene.LocalBakedViewerRevisions
import app.grandvisor.scene.BakedUnknownLayer
import app.grandvisor.scene.bakedVisual
import app.grandvisor.scene.rememberBakedInteractionSource
import app.grandvisor.scene.bakedFeedback
import androidx.compose.foundation.LocalIndication


import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.SnapshotMutationPolicy
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil
import kotlin.math.floor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import androidx.compose.runtime.snapshotFlow

/**
 * Maps archive coordinates onto a box. The track is turned to whichever angle lets it fill the
 * box the most, and y is flipped (the archive's y points up).
 */
class MapFit private constructor(
    private val cos: Float,
    private val sin: Float,
    private val scale: Float,
    private val left: Float,
    private val top: Float,
    private val minX: Float,
    private val maxY: Float,
) {
    internal fun nativeProjection()=floatArrayOf(cos,sin,scale,left,top,minX,maxY)

    fun map(x: Float, y: Float): Offset {
        val rx = x * cos - y * sin
        val ry = x * sin + y * cos
        return Offset(left + (rx - minX) * scale, top + (maxY - ry) * scale)
    }

    companion object {
        /**
         * The fit at whichever angle fills the box best, then turned a further [turn] degrees (the
         * user's own rotation), still fitted to the box.
         */
        fun of(outline: FloatArray, width: Float, height: Float, margin: Float, turn: Float = 0f): MapFit? =
            if (validBox(width, height, margin, turn)) angles(outline)?.fit(outline, width, height, margin, turn) else null

        // Only published immutable session outlines use this cache. Input and painters
        // can request the identical transform; values never retain their weak key.
        private val publishedAngles = java.util.WeakHashMap<FloatArray, Angles>()
        internal fun published(outline: FloatArray, width: Float, height: Float, margin: Float, turn: Float = 0f): MapFit? {
            if (!validBox(width, height, margin, turn)) return null
            val prior = synchronized(publishedAngles) { publishedAngles[outline] }
            val prepared = prior ?: angles(outline)?.also {
                synchronized(publishedAngles) { publishedAngles[outline] = it }
            } ?: return null
            return prepared.fit(outline, width, height, margin, turn)
        }

        private fun validBox(w: Float, h: Float, margin: Float, turn: Float) =
            w.isFinite() && h.isFinite() && w > 0 && h > 0 && margin.isFinite() && turn.isFinite()

        private fun angles(outline: FloatArray): Angles? {
            if (outline.size < 4 || outline.size % 2 != 0 || outline.any { !it.isFinite() } ||
                (0 until outline.size step 2).none { outline[it] != outline[0] || outline[it + 1] != outline[1] }) return null
            return Angles(Array(36) { extent(outline, it * 5f) })
        }

        private class Angles(private val angles: Array<Extent>) {
            private var previous: MapFit? = null
            private var lastWidth = 0f
            private var lastHeight = 0f
            private var lastMargin = 0f
            private var lastTurn = 0f

            @Synchronized fun fit(outline: FloatArray, width: Float, height: Float, margin: Float, turn: Float): MapFit {
                if (width == lastWidth && height == lastHeight && margin == lastMargin && turn == lastTurn)
                    previous?.let { return it }
                val safe = margin.coerceIn(0f, minOf(width, height) * 0.45f)
                val w = width - 2 * safe
                val h = height - 2 * safe
                var best = 0
                var scale = angles[0].scale(w, h)
                for (i in 1 until angles.size) {
                    val next = angles[i].scale(w, h)
                    if (next > scale) { best = i; scale = next }
                }
                val e = if (turn == 0f) angles[best] else extent(outline, best * 5f + turn)
                scale = e.scale(w, h)
                lastWidth = width; lastHeight = height; lastMargin = margin; lastTurn = turn
                return MapFit(e.c, e.s, scale, safe + (w - e.w * scale) / 2,
                    safe + (h - e.h * scale) / 2, e.minX, e.maxY).also { previous = it }
            }
        }

        private class Extent(val c: Float, val s: Float, val minX: Float, val maxY: Float, val w: Float, val h: Float) {
            fun scale(width: Float, height: Float) = min(width / w, height / h)
        }

        private fun extent(outline: FloatArray, degrees: Float): Extent {
            val a = Math.toRadians(degrees.toDouble())
            val c = cos(a).toFloat()
            val s = sin(a).toFloat()
            var minX = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            for (i in outline.indices step 2) {
                val rx = outline[i] * c - outline[i + 1] * s
                val ry = outline[i] * s + outline[i + 1] * c
                minX = min(minX, rx); maxX = maxOf(maxX, rx)
                minY = min(minY, ry); maxY = maxOf(maxY, ry)
            }
            return Extent(c, s, minX, maxY, maxX - minX, maxY - minY)
        }
    }

    /** The drawn track's bounding box, in the box's pixels. */
    fun bounds(outline: FloatArray): androidx.compose.ui.geometry.Rect {
        var l = Float.MAX_VALUE
        var t = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (i in outline.indices step 2) {
            val p = map(outline[i], outline[i + 1])
            l = min(l, p.x); r = maxOf(r, p.x)
            t = min(t, p.y); b = maxOf(b, p.y)
        }
        return androidx.compose.ui.geometry.Rect(l, t, r, b)
    }

    /** True when ([px], [py]), in the box's pixels, is within [reach] of the drawn track line. */
    fun nearLine(outline: FloatArray, px: Float, py: Float, reach: Float): Boolean {
        val n = outline.size / 2
        for (i in 0 until n) {
            val a = map(outline[i * 2], outline[i * 2 + 1])
            val j = (i + 1) % n
            val b = map(outline[j * 2], outline[j * 2 + 1])
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len2 = dx * dx + dy * dy
            val k = if (len2 == 0f) 0f else (((px - a.x) * dx + (py - a.y) * dy) / len2).coerceIn(0f, 1f)
            if (hypot(a.x + dx * k - px, a.y + dy * k - py) <= reach) return true
        }
        return false
    }
}

private val PUSH_RING = Color(0xFFFFD400)

/**
 * Common draw-time contract for immutable receiver packets and retained map markers.
 * The actual immutable Cast packet and 60Hz mutable map marker remain separate owners.
 */
internal interface OverlayMotionCar {
    val number: String
    val x: Float
    val y: Float
    val state: LapState
}

internal class Car(
    override val number: String, override val x: Float,
    override val y: Float, override val state: LapState,
) : OverlayMotionCar

/** The video keeps its 50 fps clock. Text overlays need fewer Compose updates than the video. */
@Composable
internal fun rememberMapTime(app: AppState): Long = rememberMapTimeState(app).value

/** The shared viewer badge clock is passed as State, not read by the parent.
 * Multiple onboards publish one synchronized metadata tick instead of waking
 * independent Compose text and accessibility updates across the next frame. */
@Composable
internal fun rememberMapTimeState(app: AppState): State<Long> =
    rememberMapRenderTimeState(app, rememberMapClock(app, motionRequired = false))

internal fun shouldShareOnboardBadgeClock(inPip: Boolean, timingAvailable: Boolean,
    visibleDriverCount: Int): Boolean = !inPip && timingAvailable && visibleDriverCount > 0

/**
 * Map geometry and marker hit positions do not need to trigger a full Compose pass at 60/120 Hz.
 * Publish static/hit-target/flag state at 10 Hz, while moving car dots continue
 * at up to 60 Hz in their separate Draw-only clock. This cuts repeated TV
 * Compose work under simultaneous video + map + timing tower load.
 */
internal const val MAP_RENDER_INTERVAL_MS = 100L
// Only flag/hit-target state uses this interval. Animated car markers retain
// their independent draw-phase clock on both phone and TV.

/** Sample immutable overlay metadata at most 10 times/second. Recover from seeks. */
internal fun isOverlaySampleDue(frameMs: Long, lastFrameMs: Long): Boolean =
    lastFrameMs == Long.MIN_VALUE || frameMs < lastFrameMs || frameMs - lastFrameMs >= MAP_RENDER_INTERVAL_MS

/**
 * Recompute map layout, flags and clickable targets at most 10 times per
 * second. Car dots do NOT use this clock: their Canvas draw updates continue
 * at display-vsync cadence, independently of Compose. That separation is
 * required for an Android TV video decoder alongside map and tower.
 */
internal const val TV_MAP_FRAME_INTERVAL_NS = MAP_RENDER_INTERVAL_MS * 1_000_000L

internal fun localMapMotionIntervalNs(app: AppState): Long =
    thermalMarkerInterval(app.thermal,
        if (app.isTv && app.bakedCastSession == null && !app.castingActive && !app.castPlaybackHandedOff)
            app.tvHudPacing.localMarkerNs(OVERLAY_DRAW_INTERVAL_NS, app.constrainedTv, app.towerOpen || app.tiles.size > 1)
        else OVERLAY_DRAW_INTERVAL_NS,
        busyHud = (app.tiles.size > 4 || app.pendingLocalScenePreparation) && app.towerOpen && !app.castingActive &&
            !app.castPlaybackHandedOff && app.bakedCastSession == null && !app.externalDisplayActive)

internal fun thermalMarkerInterval(thermal: Int, baseNs: Long, busyHud:Boolean=false): Long = when {
    thermal >= 4 -> maxOf(baseNs,64_000_000L)
    busyHud && thermal == 3 -> maxOf(baseNs,48_000_000L)
    busyHud && thermal == 2 -> maxOf(baseNs,32_000_000L)
    thermal == 3 -> maxOf(baseNs,32_000_000L)
    else -> baseNs
}

/** Legacy maps can mount outside the viewer's shared clock. For paused local
 * replays let one Media3 listener wake both marker and hit-target sampling on
 * seeks, clock changes and timeline updates. Keep independent active clocks
 * when the position may advance without a local player event. */
@Composable
private fun rememberMapClock(app: AppState, motionRequired: Boolean): HudMediaClock? {
    LocalHudMediaClock.current?.let { return it }
    if (app.playing || app.isLive || app.castingActive || app.castPlaybackHandedOff) return null
    val player = app.hudLocalClockPlayer ?: return null
    if (runCatching { player.playWhenReady }.getOrDefault(true)) return null
    return rememberHudMediaClock(app, coordinated = true, motionRequired = motionRequired)
}

@Composable
internal fun rememberMapRenderTime(app: AppState): Long = rememberMapTimeState(app).value

@Composable
private fun rememberMapRenderTimeState(app: AppState, clock: HudMediaClock?): State<Long> {
    if (clock != null) return clock.metadata
    val now = remember(app) { mutableLongStateOf(app.mapTimeMs() ?: 0L) }
    LaunchedEffect(app) {
        var lastPublishedAtMs = Long.MIN_VALUE
        while (true) {
            // Phone previously waited for a Choreographer frame then slept, adding
            // UI-thread wakeups under six-feed playback. Static map metadata needs
            // elapsed-time sampling, not a display-vsync callback. This does not
            // change the independent draw-only 60Hz car marker clock.
            val sampledAtMs = System.nanoTime() / 1_000_000L
            if (isOverlaySampleDue(sampledAtMs, lastPublishedAtMs)) {
                val sampledTime = app.mapTimeMs() ?: 0L
                if (sampledTime != now.longValue) now.longValue = sampledTime
                lastPublishedAtMs = sampledAtMs
            }
            val elapsedMs = System.nanoTime() / 1_000_000L
            val untilNextMs = (lastPublishedAtMs + MAP_RENDER_INTERVAL_MS - elapsedMs)
                .coerceAtLeast(1L)
            delay(untilNextMs)
        }
    }
    return now
}

internal class MapEventSample(val time: Long, val flags: FlagPicture, val positionNotice: String?)

/** In motion mode the marker layer reads its own media clock. Static map controls and layers
 * need a composition only when an event changes. TrackFlags retains the same picture between
 * changes. A safety car is positioned relative to the current leader and cannot be conflated. */
internal object MapEventPolicy : SnapshotMutationPolicy<MapEventSample> {
    override fun equivalent(a: MapEventSample, b: MapEventSample): Boolean {
        if (a.flags !== b.flags || a.positionNotice != b.positionNotice) return false
        if (a.time == b.time) return true
        if (a.flags.track.safetyCar) return false
        val restart = a.flags.resumption?.atUtc ?: return true
        // Same second rounding as FlagPicture.caption, without formatting the text twice.
        return (restart - a.time + 999) / 1000 == (restart - b.time + 999) / 1000
    }
}

@Composable
private fun rememberMapEventSample(app: AppState, timing: SessionTiming, metadata: State<Long>): MapEventSample {
    val native = app.settings.nativeRustStitching
    if (app.pitDriver != null || LocalBakedViewerRevisions.current != null) {
        val at = metadata.value
        return remember(timing, native, at) {
            MapEventSample(at, timing.flags.at(at, native), noPositionsLine(timing, at))
        }
    }
    return remember(metadata, timing, native) {
        derivedStateOf(MapEventPolicy) {
            val at = metadata.value
            MapEventSample(at, timing.flags.at(at, native), noPositionsLine(timing, at))
        }
    }.value
}

/** Every car on track at [now]; one out of the race (retired, or stopped) is left off every map. */
internal fun carsAt(timing: SessionTiming, now: Long) = if (timing.beforePositions(now)) emptyList() else timing.tracks.mapNotNull { (number, track) ->
    if (timing.laps[number]?.retiredAt(now) == true) return@mapNotNull null
    track.atOrFirst(now)?.let { (x, y) -> Car(number, x, y, timing.states[number]?.at(now) ?: LapState.UNKNOWN) }
}

internal fun TextMeasurer.label(text: String, size: TextUnit, bold: Boolean = true) =
    measure(text, TextStyle(color = Color.White, fontSize = size, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal))

/** Team-colored dot: a yellow ring on a flying lap in qualifying, small and faded in the pits. */
internal fun DrawScope.drawCar(timing: SessionTiming, car: Car, at: Offset, baseRadius: Float): Float =
    drawCar(timing, car.number, car.state, at, baseRadius)

/** Direct field draw avoids per-frame Car allocation for the 60Hz marker layer. */
internal fun DrawScope.drawCar(timing: SessionTiming, number: String, state: LapState,
    at: Offset, baseRadius: Float): Float {
    return drawCarVisual(Color(timing.drivers[number]?.color ?: android.graphics.Color.WHITE),
        timing.showsPushLaps, state, at, baseRadius)
}

/** Asset recording must never retain the entire timing archive via a painter closure. */
private fun DrawScope.drawCarVisual(color: Color, showsPushLaps: Boolean, state: LapState,
    at: Offset, baseRadius: Float, opacity: Float = 1f): Float {
    val dim = state == LapState.PIT || state == LapState.KNOCKED_OUT
    val push = showsPushLaps && state == LapState.PUSH
    val radius = when {
        push -> baseRadius * 1.3f
        dim -> baseRadius * 0.7f
        else -> baseRadius
    }
    val alpha = (if (dim) 0.4f else 1f) * opacity
    if (push) drawCircle(PUSH_RING, radius + 3.dp.toPx(), at, alpha = opacity)
    drawCircle(Color.Black.copy(alpha = alpha), radius + minOf(1.5.dp.toPx(), radius * .45f), at)
    drawCircle(color.copy(alpha = alpha), radius, at)
    return alpha
}

/**
 * Invisible 44dp hit targets that follow the dots. Android TV keeps one focusable target per
 * driver for D-pad navigation. Touch devices use one pointer node and hit-test the same 44dp
 * squares, avoiding a full set of clickable Compose layouts being recomposed on every map frame.
 * Tap still opens the onboard; long-press still toggles the pit-stop marker.
 */
@Composable
internal fun CarTargets(
    app: AppState,
    positions: List<Pair<String, Offset>>,
    onTap: (String) -> Unit = app::showOnboard,
    onHold: (String) -> Unit = { app.pitDriver = if (app.pitDriver == it) null else it },
    touchPositions: (() -> List<Pair<String, Offset>>)? = null,
    actions: DriverMapActions = DriverMapActions.LOCAL_TRACK,
) {
    if (!app.settings.mapDriverSelection) return
    val target = 44.dp
    val half = with(LocalDensity.current) { target.toPx() / 2 }
    if (app.isTv) {
        DriverFocusTargets(positions, half, onTap, onHold, drivers = app.timing?.drivers.orEmpty(), actions = actions)
    } else {
        val latestPositions = rememberUpdatedState(positions)
        val touch = rememberUpdatedState(touchPositions)
        val latestOnTap = rememberUpdatedState(onTap)
        val latestOnHold = rememberUpdatedState(onHold)
        Box(
            Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription =
                        "Driver tracker. Tap a driver marker to open that onboard. Long-press a marker to show its pit-stop position."
                }
                .pointerInput(half) {
                    detectTapGestures(
                        onTap = { point ->
                            carTargetAt(touch.value?.invoke() ?: latestPositions.value, point, half)?.let { latestOnTap.value(it) }
                        },
                        onLongPress = { point ->
                            carTargetAt(touch.value?.invoke() ?: latestPositions.value, point, half)?.let { latestOnHold.value(it) }
                        },
                    )
                }
        )
    }
}

/** Remote press state is event-local, not observable Compose UI state. */
internal class DriverRemotePress {
    private var pressed=false
    private var held=false
    fun down(longPress:Boolean):Boolean{
        if(!pressed){pressed=true;held=false}
        if(longPress&&!held){held=true;return true}
        return false
    }
    fun up(cancelled:Boolean):Boolean{
        val click=pressed&&!held&&!cancelled
        reset()
        return click
    }
    fun reset(){pressed=false;held=false}
}

private const val ONBOARD_ACTION = "Select onboard camera"
private const val PIT_ACTION = "Toggle pit-stop position"

/** A receiver sends the same selection for both gestures. A local track has two actions. */
internal enum class DriverMapActions(val tap: String, val hold: String) {
    LOCAL_TRACK(ONBOARD_ACTION, PIT_ACTION),
    RECEIVER_TRACK(ONBOARD_ACTION, ONBOARD_ACTION),
    PIT_CIRCLE(PIT_ACTION, PIT_ACTION),
}

internal fun mapDriverDescription(number: String, driver: DriverInfo?): String {
    val name = driver?.let { "${it.firstName} ${it.lastName}".trim().ifBlank { it.tla.trim() } }
    return if (name.isNullOrEmpty() || name == number) "Car $number" else "Car $number, $name"
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun DriverFocusTargets(
    positions: List<Pair<String, Offset>>,
    half: Float,
    onTap: (String) -> Unit,
    onHold: (String) -> Unit,
    proofFocus: androidx.compose.ui.focus.FocusRequester? = null,
    proofNumber: String? = null,
    drivers: Map<String, DriverInfo> = emptyMap(),
    actions: DriverMapActions? = null,
    proofFocused: ((Boolean) -> Unit)? = null,
) {
    val positionsState = rememberUpdatedState(positions)
    val membership = remember { DriverFocusMembership() }.update(positions)
    DriverFocusNodes(membership, positionsState, half, rememberUpdatedState(onTap), rememberUpdatedState(onHold),
        proofFocus, proofNumber, proofFocused, drivers, actions)
}

internal class DriverFocusMembership {
    private var numbers = emptyList<String>()
    fun update(positions: List<Pair<String, Offset>>): List<String> {
        if (numbers.size != positions.size || numbers.indices.any { numbers[it] != positions[it].first })
            numbers = positions.map { it.first }
        return numbers
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DriverFocusNodes(numbers: List<String>, positions: State<List<Pair<String, Offset>>>, half: Float,
    select: State<(String) -> Unit>, hold: State<(String) -> Unit>,
    proofFocus: androidx.compose.ui.focus.FocusRequester?, proofNumber: String?, proofFocused: ((Boolean) -> Unit)?,
    drivers: Map<String, DriverInfo>, actions: DriverMapActions?) {
    val target = with(LocalDensity.current) { (half * 2).toDp() }
    numbers.forEachIndexed { index, number ->
        key(number) {
            val driver = drivers[number]
            val identity = remember(number, driver?.firstName, driver?.lastName, driver?.tla) {
                val description = mapDriverDescription(number, driver)
                Modifier.semantics { contentDescription = description }
            }
            val interaction=rememberBakedInteractionSource("map-target:$number")
            val click=if(interaction==null)Modifier.combinedClickable(onClickLabel=actions?.tap,
                onLongClickLabel=actions?.hold,onLongClick={hold.value(number)}){select.value(number)}
                else Modifier.combinedClickable(interactionSource=interaction,indication=null,
                    onClickLabel=actions?.tap,onLongClickLabel=actions?.hold,onLongClick={hold.value(number)}){select.value(number)}
            val remote=remember(number){DriverRemotePress()}
            Box(Modifier.offset {
                val p = positions.value.getOrNull(index)?.takeIf { it.first == number }?.second ?: Offset.Zero
                IntOffset((p.x - half).roundToInt(), (p.y - half).roundToInt())
            }.size(target).then(
                if(proofFocus!=null&&number==proofNumber)Modifier.focusRequester(proofFocus) else Modifier
            ).onFocusChanged {
                if(!it.isFocused)remote.reset()
                if(number==proofNumber)proofFocused?.invoke(it.isFocused)
            }.onPreviewKeyEvent { event ->
                // A remote OK key is not consistently translated into a click by
                // all Android TV input devices. Consume precisely one gesture.
                if(event.key!=Key.DirectionCenter&&event.key!=Key.Enter&&event.key!=Key.NumPadEnter)return@onPreviewKeyEvent false
                when(event.type){
                    KeyEventType.KeyDown->{
                        if(remote.down(event.nativeKeyEvent.isLongPress))hold.value(number)
                        true
                    }
                    KeyEventType.KeyUp->{
                        if(remote.up(event.nativeKeyEvent.isCanceled))select.value(number)
                        true
                    }
                    else->false
                }
            }.tvFocusRing().focusable().focusProperties { canFocus=false }.then(identity).then(click).bakedFeedback("map-target:$number:feedback",interaction))
        }
    }
}

/** Matches the old square 44dp target and chooses the nearest marker if targets overlap. */
internal fun carTargetAt(
    positions: List<Pair<String, Offset>>,
    point: Offset,
    halfSizePx: Float,
): String? {
    if (!(halfSizePx > 0f)) return null
    var nearest: String? = null
    var distance = Float.POSITIVE_INFINITY
    for (i in positions.indices) {
        val (number, at) = positions[i]
        val dx = point.x - at.x
        val dy = point.y - at.y
        if (kotlin.math.abs(dx) <= halfSizePx && kotlin.math.abs(dy) <= halfSizePx) {
            val squared = dx * dx + dy * dy
            if (nearest == null || squared < distance) {
                nearest = number
                distance = squared
            }
        }
    }
    return nearest
}

private val MAP_MARGIN = 22.dp
/** START and FINISH labels sit as far in from the ribbon as the first row of car names. */
private const val MARK_LABEL_DP = 15

/**
 * True when a touch at ([x], [y]) on the canvas lands on the track map's line (within [reach]),
 * the only part of the map that can be grabbed, so feeds under the rest of its box stay usable.
 */
fun mapLineTouched(app: AppState, timing: SessionTiming, x: Float, y: Float, margin: Float, reach: Float): Boolean {
    val panel = app.activeMapPanel
    if (x < panel.x - reach || y < panel.y - reach || x > panel.x + panel.w + reach || y > panel.y + panel.h + reach) return false
    val fit = MapFit.published(timing.outline, panel.w, panel.h, margin, panel.rotation) ?: return false
    return fit.nearLine(timing.outline, x - panel.x, y - panel.y, reach)
}

fun mapMarginPx(density: androidx.compose.ui.unit.Density) = with(density) { MAP_MARGIN.toPx() }

internal fun exteriorMapMargin(density: androidx.compose.ui.unit.Density, width: Float, height: Float, labelSp: Float): Float =
    minOf(minOf(width, height) * 0.30f, maxOf(mapMarginPx(density), with(density) { labelSp.sp.toPx() * 3.4f }))

/** Keep the drawn circuit inside the viewport, not the transparent fitting margins.
 * The panel itself stays screen-sized or smaller; the control centers are independently
 * clamped by mapControlCenter. Null geometry retains the conservative panel fit.
 */
internal fun fitTrackPanelInside(
    panel: Area, screen: Area, outline: FloatArray, density: androidx.compose.ui.unit.Density,
    labelSp: Float, turn: Float,
): Area {
    val sized = Layouts.fitMapInside(panel, screen)
    val track = MapFit.published(outline, sized.w, sized.h,
        exteriorMapMargin(density, sized.w, sized.h, labelSp), turn)?.bounds(outline)
        ?: return sized
    return sized.copy(
        x = panel.x.coerceIn(screen.x - track.left,
            (screen.x + screen.w - track.right).coerceAtLeast(screen.x - track.left)),
        y = panel.y.coerceIn(screen.y - track.top,
            (screen.y + screen.h - track.bottom).coerceAtLeast(screen.y - track.top)),
    )
}

/**
 * Whether the track map should expose its lock/move/resize controls. On touch devices they appear
 * while arranging (or in a floating workspace). On TV they remain available in docked layouts too,
 * because the remote is the way to move and resize the map.
 */
internal fun shouldShowMapControls(
    isTv: Boolean,
    arranging: Boolean,
    floating: Boolean,
    docked: Boolean,
): Boolean = isTv || (!docked && (arranging || floating))

/** The locked-map control fades away after inactivity on touch devices. */
internal const val MAP_LOCK_CONTROL_AUTO_HIDE_MS = 5_000L

/** Keep the lock button visible while unlocked, temporarily revealed, or used with a TV remote. */
internal fun shouldShowMapLockControl(
    mapLocked: Boolean,
    isTv: Boolean,
    temporarilyVisible: Boolean,
    chromeVisible: Boolean = false,
    lockFocused: Boolean = false,
): Boolean = !mapLocked || temporarilyVisible || (isTv && (chromeVisible || lockFocused))

/**
 * The track map in its own window. While arranging it's moved, resized and turned by its track
 * line (see [mapLineTouched]) or by the move grip; the corner handle resizes it and the lock keeps
 * it still while the feeds under it are arranged. The controls sit at the corners of the track
 * itself, not of the window, which can be much bigger than the track and run off the screen.
 */
@Composable
fun MapPanelView(app: AppState, timing: SessionTiming) {
    key(LocalPlanJScene.current?.hudMountKey?:0L){MapPanelContents(app,timing)}
}
@Composable
private fun MapPanelContents(app:AppState,timing:SessionTiming){
    val panel = app.activeMapPanel
    val density = LocalDensity.current
    val keepControlsForLayout = app.isTv || app.layoutMode == LayoutMode.TV
    var mapInteractionGeneration by remember(app) { mutableLongStateOf(0L) }
    var lockControlTemporarilyVisible by remember(app) { mutableStateOf(true) }
    var lockFocused by remember(app) { mutableStateOf(false) }
    val deferLockReveal=LocalPlanJScene.current?.vector?.let{it.mapHosted||it.rawFor("map")}==true

    // Lock the map, then leave the unobtrusive lock affordance visible briefly. Any subsequent
    // touch anywhere in the map panel restarts the five-second window. TV reveals it with playback chrome and retains existing D-pad focus.
    LaunchedEffect(app.mapLocked, mapInteractionGeneration) {
        lockControlTemporarilyVisible = true
        if (app.mapLocked) {
            delay(MAP_LOCK_CONTROL_AUTO_HIDE_MS)
            lockControlTemporarilyVisible = false
        }
    }

    Box(
        Modifier
            .offset { IntOffset(panel.x.roundToInt(), panel.y.roundToInt()) }
            // requiredSize, not size: size() is capped at the screen width, while the track is
            // fitted to the full panel, so a panel wider than the screen lost its right side.
            .requiredSize(with(density) { panel.w.toDp() }, with(density) { panel.h.toDp() })
            .pointerInput(app.mapLocked, app.isTv,deferLockReveal) {
                if (app.mapLocked && !app.isTv) {
                    awaitPointerEventScope {
                        var gesture=false
                        while (true) {
                            val event = awaitPointerEvent(if(deferLockReveal)PointerEventPass.Final else PointerEventPass.Initial)
                            if (event.changes.any { it.pressed && !it.previousPressed }) {
                                if(deferLockReveal)gesture=true else mapInteractionGeneration++
                            }
                            if(deferLockReveal&&gesture&&event.changes.none{it.pressed}){
                                gesture=false;mapInteractionGeneration++
                            }
                        }
                    }
                }
            }
    ) {
        val showControls = shouldShowMapControls(
            keepControlsForLayout,
            app.arranging,
            app.combinedOverlaysFloating,
            app.combinedOverlaysDocked && !app.trackLogoAnchored,
        )
        val showLockControl = shouldShowMapLockControl(
            app.mapLocked,
            app.isTv,
            lockControlTemporarilyVisible || app.arranging,
            chromeVisible = app.chromeVisible,
            lockFocused = lockFocused,
        )
        val planJ=LocalPlanJScene.current
        val rawReason=if(planJ?.vector?.rawFor("map")==true)null else "RAW_NOT_REQUESTED"
        CompositionLocalProvider(LocalPlanJRawReason provides rawReason){
            PlanJMapHost(app,showControls&&showLockControl,onInteractionFinished={mapInteractionGeneration++}){TrackDrawing(app,timing,panel.w,panel.h,panel.rotation)}
        }
        if (showControls && showLockControl) {
            MapControls(app, timing) { lockFocused = it }
        }
    }
}

/** The track map filling whatever box it's given (laptop mode's lower half). */
@Composable
fun TrackMapFill(app: AppState, timing: SessionTiming) {
    key(LocalPlanJScene.current?.hudMountKey?:0L){TrackMapFillContents(app,timing)}
}
@Composable
private fun TrackMapFillContents(app:AppState,timing:SessionTiming){
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        TrackDrawing(app, timing, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), 0f)
    }
}

/** Keep the drawn affordance and the canvas-space gesture hit target identical. */
internal fun mapControlCenter(x: Float, y: Float, screenW: Float, screenH: Float, control: Float): Offset {
    val half = control / 2f
    return Offset(x.coerceIn(half, (screenW - half).coerceAtLeast(half)),
        y.coerceIn(half, (screenH - half).coerceAtLeast(half)))
}

internal enum class TrackControlHit { LOCK, MOVE, RESIZE }

internal fun trackControlHit(point: Offset, lock: Offset, move: Offset, resize: Offset,
    control: Float): TrackControlHit? {
    val half = control / 2f
    // Resize is drawn last; use its hit target first if controls overlap.
    fun hit(center: Offset) = abs(point.x - center.x) <= half && abs(point.y - center.y) <= half
    return when {
        hit(resize) -> TrackControlHit.RESIZE
        hit(move) -> TrackControlHit.MOVE
        hit(lock) -> TrackControlHit.LOCK
        else -> null
    }
}

/** Center-preserving scale from canvas-space finger travel, not moving-handle local coordinates. */
internal fun mapHandleScale(dx: Float, dy: Float, w: Float, h: Float): Float {
    if (!dx.isFinite() || !dy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) return 1f
    return (1f + 2f * (dx + dy) / (w + h)).coerceIn(0.5f, 1.5f)
}

internal fun trackControlAt(app: AppState, timing: SessionTiming, density: androidx.compose.ui.unit.Density,
    point: Offset): TrackControlHit? {
    val panel = app.activeMapPanel
    val bounds = MapFit.published(timing.outline, panel.w, panel.h,
        exteriorMapMargin(density, panel.w, panel.h, app.mapLabelSizeSp), panel.rotation)?.bounds(timing.outline)
        ?: return null
    val control = with(density) { 44.dp.toPx() }
    val (screenW, screenH) = app.canvasSize
    fun center(x: Float, y: Float) = mapControlCenter(panel.x + x, panel.y + y, screenW, screenH, control)
    return trackControlHit(point, center(bounds.right, bounds.top),
        center(bounds.right - control, bounds.top), center(bounds.right, bounds.bottom), control)
}

/** Lock, move grip and resize handle, at the corners of the drawn track. */
@Composable
private fun MapControls(app: AppState, timing: SessionTiming, onLockFocus: (Boolean) -> Unit) {
    val panel = app.activeMapPanel
    val density = LocalDensity.current
    val bounds = remember(timing.outline, panel.w, panel.h, panel.rotation, density, app.mapLabelSizeSp) {
        MapFit.published(timing.outline, panel.w, panel.h,
            exteriorMapMargin(density, panel.w, panel.h, app.mapLabelSizeSp), panel.rotation)?.bounds(timing.outline)
    } ?: return
    Box(Modifier.fillMaxSize()) {
        val control = with(density) { 44.dp.toPx() }
        // Each control stays on screen even if that corner of the track is off it.
        val (screenW, screenH) = app.canvasSize
        fun at(x: Float, y: Float) = Modifier.offset {
            val center = mapControlCenter(panel.x + x, panel.y + y, screenW, screenH, control)
            IntOffset((center.x - panel.x - control / 2).roundToInt(),
                (center.y - panel.y - control / 2).roundToInt())
        }

        // Top-right of the track: lock, and the move grip beside it.
        MapControl("map-lock",listOf(app.mapLocked),at(bounds.right, bounds.top).onFocusChanged { onLockFocus(it.isFocused) }.pressable(scaleTo = 1f, onClick = app::toggleMapLock).tvFocusRing()) {
            Icon(
                if (app.mapLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                if (app.mapLocked) "Unlock the map" else "Lock the map",
                tint = Color.White,
                modifier = Modifier.size(18.dp),
            )
        }
        var remoteEdit by remember { mutableStateOf<String?>(null) }
        if (!app.mapLocked) MapControl("map-move",listOf(remoteEdit),
            at(bounds.right - control, bounds.top)
                .onKeyEvent { event ->
                    if (remoteEdit != "move") return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown -> {
                            if (event.type == KeyEventType.KeyDown) {
                                val step = with(density) { 18.dp.toPx() }
                                val dx = when (event.key) { Key.DirectionLeft -> -step; Key.DirectionRight -> step; else -> 0f }
                                val dy = when (event.key) { Key.DirectionUp -> -step; Key.DirectionDown -> step; else -> 0f }
                                app.arrangeMap(Offset(dx, dy), 1f, 0f)
                            } else if (event.type == KeyEventType.KeyUp) app.storeMapPanel()
                            true
                        }
                        else -> false
                    }
                }
                .onFocusChanged { if (!it.isFocused && remoteEdit == "move") remoteEdit = null }
                .pressable(scaleTo = 1f) { remoteEdit = if (remoteEdit == "move") null else "move" }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { app.mapGrabbed = true },
                        onDragEnd = { app.mapGrabbed = false; app.storeMapPanel() },
                        onDragCancel = { app.mapGrabbed = false },
                    ) { change, drag ->
                        change.consume()
                        app.arrangeMap(drag, 1f, 0f)
                    }
                }
        ) {
            Icon(Icons.Rounded.OpenWith, "Move the map", tint = Color.White, modifier = Modifier.size(18.dp))
        }
        // Bottom-right of the track: resize, keeping the track's shape and centre.
        if (!app.mapLocked) MapControl("map-resize",listOf(remoteEdit),
            at(bounds.right, bounds.bottom)
                .onKeyEvent { event ->
                    if (remoteEdit != "resize") return@onKeyEvent false
                    when (event.key) {
                        Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown -> {
                            if (event.type == KeyEventType.KeyDown) {
                                val factor = when (event.key) {
                                    Key.DirectionRight, Key.DirectionDown -> 1.035f
                                    else -> 0.965f
                                }
                                app.arrangeMap(Offset.Zero, factor, 0f)
                            } else if (event.type == KeyEventType.KeyUp) app.storeMapPanel()
                            true
                        }
                        else -> false
                    }
                }
                .onFocusChanged { if (!it.isFocused && remoteEdit == "resize") remoteEdit = null }
                .semantics { contentDescription = "Resize the map" }
                .pressable(scaleTo = 1f) { remoteEdit = if (remoteEdit == "resize") null else "resize" }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { app.mapGrabbed = true },
                        onDragEnd = { app.mapGrabbed = false; app.storeMapPanel() },
                        onDragCancel = { app.mapGrabbed = false },
                    ) { change, drag ->
                        change.consume()
                        // Fallback for hosts without the canvas gesture owner.
                        val live = app.activeMapPanel
                        app.arrangeMap(Offset.Zero, mapHandleScale(drag.x, drag.y, live.w, live.h), 0f)
                    }
                }
        ) {
            Canvas(Modifier.size(14.dp)) {
                val stroke = 2.dp.toPx()
                drawLine(Color.White, Offset(size.width, 0f), Offset(0f, size.height), stroke)
                drawLine(Color.White, Offset(size.width, size.height / 2), Offset(size.width / 2, size.height), stroke)
            }
        }
    }
}

/** A 44dp target with a small dark disc behind its icon, so it reads over any picture. */
@Composable
private fun MapControl(role:String,key:List<Any?>,modifier: Modifier, icon: @Composable () -> Unit) {
    Box(modifier.size(44.dp).bakedVisual(role,key), contentAlignment = Alignment.Center) {
        Box(Modifier.size(30.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape), contentAlignment = Alignment.Center) { icon() }
    }
}

/**
 * A line across the track at [p]: [across] runs over the track, [along] with it. The finish is
 * chequered, the start plain white.
 */
private fun DrawScope.drawLineMark(p: Offset, across: Offset, along: Offset, half: Float, chequered: Boolean, modulation:Float=1f) {
    if (!chequered) {
        drawLine(Color.Black, p - across * (half + 1.5f), p + across * (half + 1.5f), 5.dp.toPx(),alpha=modulation)
        drawLine(Color.White, p - across * half, p + across * half, 3.dp.toPx(),alpha=modulation)
        return
    }
    val s = 3.dp.toPx()
    val count = (2 * half / s).roundToInt().coerceAtLeast(2)
    val start = p - across * (count * s / 2) - along * s
    for (i in 0 until count) for (row in 0..1) {
        val corner = start + across * (i * s) + along * (row * s)
        val square = Path().apply {
            moveTo(corner.x, corner.y)
            (corner + across * s).let { lineTo(it.x, it.y) }
            (corner + across * s + along * s).let { lineTo(it.x, it.y) }
            (corner + along * s).let { lineTo(it.x, it.y) }
            close()
        }
        drawPath(square, if ((i + row) % 2 == 0) Color.White else Color.Black,alpha=modulation)
    }
}

/** Start and finish as fractions of a lap, merged into one when they're within 15 m. */
private class LineMarks(timing: SessionTiming) {
    val start = timing.startLine?.takeIf { timing.hasStartFinish }
    val together = start != null && minOf(start, 1f - start) * timing.geometry.length < 150f
    val finishLabel = if (together) "START · FINISH" else "FINISH"
}

/** TV hit-target history sampling is serialized on a worker, with latest
 * clock coalescing. Moving markers retain their own draw/GL clock. Never
 * move Compose measurement, View operations or a shared mutable cursor off main. */
@Composable
private fun rememberTvMapHitCars(app:AppState,timing:SessionTiming,metadata:State<Long>,owner:String):State<List<Car>>{
    val session=timingOverlayKey(app.timingOverlayOwner,timing,timing.radioBase,timing.live,timing.startUtcMs)
    val epoch=app.hudClockEpoch
    val native=app.settings.nativeRustStitching
    val cars=remember(app,session,epoch,owner){mutableStateOf<List<Car>>(emptyList())}
    LaunchedEffect(timing,session,epoch,native,owner,metadata){
        var acquired: OverlayPositionSampler? = null
        try {
            val sampler = withContext(Dispatchers.Default) {
                OverlayPositionSampler(timing,OverlayPerformanceProbe(owner),native).also { acquired = it }
            }
            snapshotFlow{metadata.value}.conflate().collect{clock->
                val next = withContext(Dispatchers.Default) {
                    timing.sharedSamples.cars.read(epoch, clock, if (native) 1 else 0,
                        if (timing.beforePositions(clock)) 1L else 0L, null) { sampler.sample(clock) }
                }
                if (app.hudClockEpoch == epoch && app.timing === timing && app.settings.nativeRustStitching == native &&
                    currentTimingOverlayKey(app.timingOverlayOwner, app.timing) == session) cars.value = next
            }
        } finally {
            // Cancellation can win the dispatcher hop after construction.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Default) { acquired?.close() }
        }
    }
    return cars
}

/** TV car motion must not invalidate the circuit or the player controls. */
@Composable
private fun TvMapCarTargets(app: AppState, cars: State<List<Car>>,
                            project: (List<Car>) -> List<Pair<String, Offset>>) {
    CarTargets(app, project(cars.value))
}

/** Circuit outline, start and finish, turn numbers and the cars, fitted into a w x h box. */
@Composable
private fun TrackDrawing(app: AppState, timing: SessionTiming, width: Float, height: Float, turn: Float) {
    val sharedMotionClock = rememberMapClock(app, motionRequired = true)
    val metadata = rememberMapRenderTimeState(app, sharedMotionClock)
    val sample = rememberMapEventSample(app, timing, metadata)
    val now = sample.time
    val flags = sample.flags
    // Hit targets and 60 Hz drawing use separate chronological cursors.
    // Alternating their clocks in one cursor caused unnecessary seek resets.
    val drawSampler = remember(timing, app.settings.nativeRustStitching) {
        OverlayPositionSampler(timing, OverlayPerformanceProbe("phone-track-draw-position"), app.settings.nativeRustStitching)
    }
    val needsHits=app.settings.mapDriverSelection||app.pitDriver!=null
    val hitSampler=if(needsHits&&!app.isTv)remember(timing,app.settings.nativeRustStitching){
        OverlayPositionSampler(timing,OverlayPerformanceProbe("phone-track-position"),app.settings.nativeRustStitching)
    }else null
    DisposableEffect(drawSampler) { onDispose { drawSampler.close() } }
    DisposableEffect(hitSampler) { onDispose { hitSampler?.close() } }
    val tvHitCars = if (needsHits && app.isTv) rememberTvMapHitCars(app,timing,metadata,"tv-track-hit-position") else null
    val cars = if(needsHits){
        if (app.pitDriver == null && !flags.track.safetyCar) emptyList()
        else if (tvHitCars != null) tvHitCars.value
        else {
            val sampler=checkNotNull(hitSampler)
            remember(timing,now,sampler,drawSampler,app.hudClockEpoch){
                android.os.Trace.beginSection("PitwallMapCars")
                try {
                    timing.sharedSamples.cars.read(app.hudClockEpoch, now, if (app.settings.nativeRustStitching) 1 else 0,
                        if (timing.beforePositions(now)) 1L else 0L, null) { sampler.sample(now,drawSampler) }
                } finally{android.os.Trace.endSection()}
            }
        }
    }else emptyList()
    // The foreground Canvas subscribes during drawing. Gesture handlers can
    // also sample it once without subscribing composition to frame updates.
    // Live snapshots replace coordinate/state data, not the animation clock owner.
    // Keep the clock mounted; the per-snapshot sampler above still sees new data.
    val motionOwner = timingOverlayKey(app.timingOverlayOwner, timing, timing.radioBase,
        timing.live, timing.startUtcMs)
    val drawClock = sharedMotionClock?.motion ?: rememberOverlayDrawClock(motionOwner, { app.mapTimeMs() ?: 0L },
        "phone-map-motion-clock", intervalNs = localMapMotionIntervalNs(app), television = app.isTv)
    // Only a gesture needs a phone hit snapshot. Read the independent marker clock on demand
    // so pausing, seeking and reusing a static flag layer cannot freeze the touch coordinates.
    val touchCars: (() -> List<Car>)? = if (app.settings.mapDriverSelection && hitSampler != null) {
        { hitSampler.sample(sharedMotionClock?.current ?: drawClock.value, drawSampler) }
    } else null
    val motion = remember(timing, drawSampler, drawClock,hitSampler) {
        OverlayMotionSource(drawClock,{at->
            // Reuse an exact immutable hit sample, never a nearby timestamp.
            hitSampler?.cachedSnapshot(at)?:drawSampler.sampleForDraw(at)
        },{at,candidate,epoch,lag,present->
            drawSampler.drawForNativePose(at,candidate,epoch,lag,present)
        })
    }
    val stop = app.pitDriver?.let { driver ->
        val projection = remember(timing.geometry, app.settings.nativeRustStitching) {
            if (app.settings.nativeRustStitching) NativeCircuitProjection(timing.geometry) else null
        }
        val projected = projection?.project(cars) == true
        pitStopNow(rememberPitBasis(app, timing, now), driver, cars.mapIndexed { i, car ->
            car.number to if (projected) requireNotNull(projection).fractions[i]
                else timing.geometry.progress(car.x, car.y)
        })
    }
    val planJ=LocalPlanJScene.current
    val vector=planJ?.vector
    // The existing retained map profile can use its full native path on an
    // eligible ordinary replay. A3 factor arms still select pose independently.
    val retainedReplayPose = app.ordinaryNativeHud
    val rawMode=vector?.map?.rendererMode() ?: hudPanelMode(app.settings.overlayRendererMode,app.mapOpacity,
        interactive=(app.isTv&&app.settings.mapDriverSelection)||app.arranging||
            shouldShowMapControls(app.isTv||app.layoutMode==LayoutMode.TV,app.arranging,
                app.combinedOverlaysFloating,app.combinedOverlaysDocked&&!app.trackLogoAnchored))
    TrackDrawingContent(timing, width, height, turn, app.mapOpacity, app.mapDotSizeDp, app.mapLabelSizeSp,
        now, cars, stop, flags, positionNotice = sample.positionNotice, touchTargets = when {
            tvHitCars != null && app.settings.mapDriverSelection -> { project -> TvMapCarTargets(app, tvHitCars, project) }
            touchCars != null -> { project -> CarTargets(app, emptyList(), touchPositions = { project(touchCars()) }) }
            else -> null
        }, motion = motion, sharedClock = sharedMotionClock, nativeRequested = app.settings.nativeRustStitching,
        nativePoseRequested = app.rustMapPoseEnabled || retainedReplayPose, rendererMode = rawMode,
        foregroundMode=if(vector?.map==PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE ||
            (app.isTv && vector==null && rawMode==OverlayRendererMode.COMPOSE &&
                LocalBakedViewerRevisions.current==null))
            TrackForegroundMode.RETAINED else TrackForegroundMode.FULL)
}

/** Diagnostic ablations are internal only; FULL remains the shipping control. */
internal enum class TrackForegroundMode { FULL, STATIC_ONLY, DOTS_ONLY, RETAINED, SAMPLE_ONLY }

/** Pure current-state rendering, shared with the LAN receiver without replay-history parsing. */
@Composable
internal fun TrackDrawingContent(timing: SessionTiming, width: Float, height: Float, turn: Float,
    opacity: Float, dotSizeDp: Float, labelSizeSp: Float, now: Long, currentCars: List<Car>,
    stop: PitStopNow?, flags: FlagPicture, leader: String? = null,
    motion: OverlayMotionSource? = null,
    nativeRequested: Boolean = false,
    nativePoseRequested: Boolean = false,
    rendererMode: OverlayRendererMode = OverlayRendererMode.COMPOSE,
    foregroundMode: TrackForegroundMode = TrackForegroundMode.FULL,
    sharedClock: HudMediaClock? = LocalHudMediaClock.current,
    positionNotice: String? = noPositionsLine(timing, now),
    touchTargets: (@Composable ((List<Car>) -> List<Pair<String, Offset>>) -> Unit)? = null,
    targets: (@Composable (List<Pair<String, Offset>>) -> Unit)? = null,
) {
    val density = LocalDensity.current
    if (width <= 0f || height <= 0f) return
    val fit = remember(timing.outline, width, height, turn, density, labelSizeSp) {
        MapFit.published(timing.outline, width, height, margin = exteriorMapMargin(density, width, height, labelSizeSp), turn = turn)
    } ?: return
    val nativeGeometry = remember(timing.geometry, nativeRequested) {
        if (nativeRequested) NativeCircuitProjection(timing.geometry) else null
    }
    fun progress(x: Float, y: Float) = nativeGeometry?.progress(x, y) ?: timing.geometry.progress(x, y)
    val circuitGeometry = timing.geometry
    fun geometryPoint(f: Float) = nativeGeometry?.pointAt(f) ?: circuitGeometry.pointAt(f)
    val path = remember(fit, nativeGeometry) {
        // One exact structural projection, retained by the path until geometry
        // or fit changes. Reference work is invoked only on native rejection.
        val projected = nativeGeometry?.projectOutline(fit.nativeProjection())
        Path().apply {
            val o = timing.outline
            for (i in o.indices step 2) {
                val p = if(projected != null) Offset(projected[i], projected[i+1]) else fit.map(o[i], o[i+1])
                if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
            }
            close()
        }
    }
    val measurer = rememberTextMeasurer()
    val clearance = with(density) { maxOf(5.dp.toPx(), dotSizeDp.dp.toPx() + 1.dp.toPx()) }
    val turnLabels = remember(timing.corners, measurer) { timing.corners.associate { it.number to measurer.label("${it.number}", 9.sp, bold = false) } }
    val lineMarks = remember(timing.geometry, timing.hasStartFinish, timing.startLine) { LineMarks(timing) }
    val finishText = remember(lineMarks, measurer) { measurer.label(lineMarks.finishLabel, 8.sp) }
    val startText = remember(measurer) { measurer.label("START", 8.sp) }
    val underlinePadding = with(density) { 2.dp.toPx() }
    val underlineInset = with(density) { 1.dp.toPx() }
    val diagonalMinimum = with(density) { dotSizeDp.dp.toPx() + 2.dp.toPx() }
    val (names, exteriorLabels) = remember(timing.outline, timing.drivers, labelSizeSp, measurer, clearance, width, height, underlinePadding, underlineInset, diagonalMinimum) {
        val names = timing.drivers.mapValues { measurer.label(it.value.tla, labelSizeSp.sp) }
        val labelWidth = (names.values.maxOfOrNull { it.size.width } ?: 1).toFloat()
        val labelHeight = (names.values.maxOfOrNull { it.size.height } ?: 1).toFloat() + underlinePadding
        val cells = CircuitLabels(timing.outline, width, height, labelWidth, labelHeight, clearance,
            diagonalX = maxOf(diagonalMinimum, labelHeight * 0.65f),
            diagonalY = maxOf(clearance + underlineInset, labelHeight * 0.55f),
            underlineInset = underlineInset)
        names to cells
    }
    // Project only during opted-in measurement, never on the normal path.
    val auditOutline = remember(fit,timing.outline) { lazy {
        val raw=timing.outline
        FloatArray(raw.size).also { result ->
            for(i in raw.indices step 2){
                val p=fit.map(raw[i],raw[i+1])
                result[i]=p.x;result[i+1]=p.y
            }
        }
    } }
    val labelPaint = remember { DriverLabelPaintBuffer() }
    val dotMotion = remember(fit, timing.radioBase, timing.startUtcMs) { MapDotMotion() }
    val rustPose = remember(fit,timing.radioBase,timing.startUtcMs,timing.drivers.keys,nativePoseRequested) {
        if(nativePoseRequested)NativeMapPoseCandidate(fit.nativeProjection(),timing.drivers.keys) else null
    }
    DisposableEffect(rustPose) { onDispose { rustPose?.close() } }
    val turns = turnLabels
    val marks = lineMarks
    val finishLabel = finishText
    val startLabel = startText
    fun lapPoint(f: Float) = geometryPoint(f).let { g -> fit.map(g[0], g[1]) }
    val sectors = rememberSectorPaths(fit, timing.geometry, timing.marshalSectors, nativeGeometry, flags, ::lapPoint)
    val scLabel = remember(measurer) { measurer.label("SC", 8.sp) }
    val direction = LocalLayoutDirection.current
    val planJ=LocalPlanJScene.current
    var nativeMarkerFailed by remember(rendererMode, fit,planJ?.generation) { mutableStateOf(false) }
    val bakedOwned=LocalBakedViewerRevisions.current!=null
    val retainedCompose = rendererMode == OverlayRendererMode.COMPOSE && foregroundMode == TrackForegroundMode.RETAINED
    val rawReason=LocalPlanJRawReason.current
    val hostedProof=LocalPlanJHostedDrawProof.current
    val requestedRaw=planJ?.vector?.rawFor("map")==true
    val fullRawRequested=rendererMode==OverlayRendererMode.GLES&&(if(planJ!=null)requestedRaw&&rawReason==null&&planJ.vector?.fullRawMap==true else OverlayAtlasExperiment.rawSurface&&OverlayAtlasExperiment.completeRawMap)
    val rawFits=!LocalHudRawSuppressed.current&&hudMapBackgroundFits(width.roundToInt(),height.roundToInt(),flags.track.ending)&&opacity.isFinite()&&opacity in 0f..1f&&foregroundMode==TrackForegroundMode.FULL
    val rawMarkers=requestedRaw&&rawReason==null&&!fullRawRequested
    if(requestedRaw&&(rawReason!=null||(fullRawRequested&&!rawFits)))androidx.compose.runtime.SideEffect{planJ?.unavailable("map",rawReason?:"FULL_RAW_MAP_BUDGET")}
    val markerScene = if ((rendererMode != OverlayRendererMode.COMPOSE || retainedCompose || bakedOwned) && !nativeMarkerFailed && (!fullRawRequested||rawFits||bakedOwned)) {
        remember(timing.drivers, timing.showsPushLaps, names, exteriorLabels, dotSizeDp, density, direction, scLabel, opacity) {
            RetainedMapMarkerScene(timing.drivers.mapValues { it.value.color }, timing.showsPushLaps,
                names, exteriorLabels, dotSizeDp, density, direction, scLabel, opacity)
        }
    } else null
    // Same Compose window and existing sprite painter: no extra View, EGL
    // context, full-map bitmap or TextureView buffer. Cache is disposed with
    // the scene and bounded by the existing sprite budget.
    val composeNodes = if (retainedCompose) remember(markerScene) { OverlayNativeSpriteCache() } else null
    DisposableEffect(composeNodes) { onDispose { composeNodes?.clear() } }
    val staticProbe = remember(fit) { OverlayPerformanceProbe("track-static-displaylist") }
    val dynamicProbe = remember(fit) { OverlayPerformanceProbe("track-car-flag-draw") }
    val stopStroke = remember(density) { Stroke(with(density) { 2.dp.toPx() }) }
    val staticLayer = rememberGraphicsLayer()
    val staticValidity = remember(staticLayer) { OverlayRecordingValidity() }
    val eventLayer = rememberGraphicsLayer()
    val eventValidity = remember(eventLayer) { OverlayRecordingValidity() }
    // The motion renderer supplies its own projected poses. Compute this
    // metadata snapshot only for its fallback or explicit hit targets.
    val cars by remember(fit, currentCars) { lazyProjectedSnapshot(currentCars) { it to fit.map(it.x, it.y) } }
    val pitLabel = remember(measurer) { measurer.label("PIT", 8.sp) }
    val stopLine = stop?.let { pitStopLine(timing, it) } ?: positionNotice
    val stopText = remember(stopLine, measurer) { stopLine?.let { measurer.label(it, 13.sp) } }
    val pulse = rememberOverlayFlagPulse(flags.track.ending)
    val caption = rememberCaption(measurer, flags, now)
    // Leader and flags are part of the 10Hz metadata sample. Never redo 24
    // driver lap lookups on the 60Hz draw thread in either map style.
    val currentSafetyLeader = remember(timing, now, leader, flags.track.safetyCar) {
        if (flags.track.safetyCar) leader ?: leaderAt(timing, now) else null
    }
    val safetyCar = if (!flags.track.safetyCar) null else currentSafetyLeader
        ?.let { leader -> currentCars.firstOrNull { it.number == leader } }
        ?.let { lapPoint(progress(it.x, it.y) + SAFETY_CAR_AHEAD) }
    // Only a changed event/flag/pit marker re-records this middle layer.
    val eventKey = remember(fit, nativeGeometry, measurer, sectors, flags.track, flags.yellow,
        flags.resumption?.announcedUtc, flags.resumption?.atUtc, flags.resumption?.what,
        caption, stop?.number, stop?.let { timing.drivers[it.number]?.color }, stop?.carProgress, stop?.ghostProgress,
        stop?.outBehind, stopText) { Any() }
    val eventProbe = remember(fit) { OverlayPerformanceProbe("track-event-displaylist") }

    // Keep the circuit and its labels in their own recorded layer. Moving cars only redraw
    // the foreground, with no offscreen alpha buffer around the entire track map.
    val corners = timing.corners
    val showFinish = timing.hasStartFinish && timing.outline.size >= 4
    val circuit: DrawScope.(Float) -> Unit = remember(fit, path, corners, turns, marks.start, nativeGeometry,
        showFinish, finishLabel, startLabel) {
        { modulation ->
            drawPath(path, Color.Black.copy(alpha = 0.45f), style = Stroke(7.dp.toPx()), alpha=modulation)
            drawPath(path, Color.White.copy(alpha = 0.6f), style = Stroke(3.dp.toPx()), alpha=modulation)
            val center = Offset(width / 2, height / 2)

            fun mark(f: Float, chequered: Boolean, label: TextLayoutResult) {
                val g = geometryPoint(f)
                val p = fit.map(g[0], g[1])
                val ahead = fit.map(g[0] + g[2] * 10f, g[1] + g[3] * 10f)
                val len = hypot(ahead.x - p.x, ahead.y - p.y).coerceAtLeast(0.001f)
                val along = Offset((ahead.x - p.x) / len, (ahead.y - p.y) / len)
                val across = Offset(-along.y, along.x)
                drawLineMark(p, across, along, 9.dp.toPx(), chequered,modulation)
                val out = outward(p, center) * 20.dp.toPx()
                drawText(label, topLeft = p + out - Offset(label.size.width / 2f, label.size.height / 2f), alpha=modulation)
            }
            if (showFinish) {
                mark(0f, chequered = true, finishLabel)
                marks.start?.takeIf { !marks.together }?.let { mark(it, chequered = false, startLabel) }
            }

            corners.forEach { corner ->
                val label = turns[corner.number] ?: return@forEach
                val p = fit.map(corner.x, corner.y)
                val at = p + outward(p, center) * 14.dp.toPx()
                drawText(label, topLeft = at - Offset(label.size.width / 2f, label.size.height / 2f), alpha = 0.75f*modulation)
            }
        }
    }
    // Both paths use the same painters. Raw rasters multiply every primitive
    // before compositing, never fade a precomposited map bitmap.
    val pitArc = remember(fit, timing.geometry, nativeGeometry, stop?.carProgress, stop?.ghostProgress) {
        stop?.let { lazy { HeldPitArc.project(it.ghostProgress, it.carProgress, ::lapPoint) } }
    }
    val events: DrawScope.(Float) -> Unit = remember(eventKey, pitArc) {
        { modulation ->
            if (!flags.track.ending) drawFlags(flags, path, sectors, 3.5.dp.toPx(), 1f,modulation)
            drawSectorGlyphs(flags, sectors, 14.dp.toPx(),modulation) { f ->
                lapPoint(f).let { p ->
                    p + outward(p, Offset(width / 2, height / 2)) * 18.dp.toPx()
                }
            }
            if (!flags.track.ending) drawCaption(flags, caption, width / 2, height - 4.dp.toPx(), 1f,modulation)
            stopText?.let { text ->
                val above = caption?.let { it.size.height + 6.dp.toPx() } ?: 0f
                drawText(text, topLeft = Offset(width / 2 - text.size.width / 2f,
                    height - 4.dp.toPx() - above - text.size.height),alpha=modulation)
            }
            stop?.let {
                pitArc?.let { arc -> drawPitStop(arc.value, Color(timing.drivers[it.number]?.color
                    ?: android.graphics.Color.WHITE), pitLabel, modulation) }
            }
        }
    }
    val rasterWidth=width.roundToInt()
    val rasterHeight=height.roundToInt()
    // Full raw preserves static -> ending flag -> events -> markers -> labels,
    // with exact per-primitive modulation including fractional opacity.
    val completeRaw=!bakedOwned && fullRawRequested &&
        markerScene!=null && foregroundMode==TrackForegroundMode.FULL && opacity.isFinite() && opacity in 0f..1f &&
        hudMapBackgroundFits(rasterWidth,rasterHeight,flags.track.ending)
    var rawPresented by remember(completeRaw,rawMarkers,LocalHudCombinedRaw.current){mutableStateOf(false)}
    val fullVisible=completeRaw&&rawPresented
    HudDrawSubscription(sharedClock?.takeIf { motion?.positionMs === it.motion },
        foregroundMode != TrackForegroundMode.STATIC_ONLY && (markerScene == null || composeNodes != null ||
            bakedOwned || LocalHudCombinedRaw.current != null || (completeRaw || rawMarkers) && !rawPresented))
    val pendingMotion=if((completeRaw||rawMarkers)&&!rawPresented)remember{MapDotMotion()}else dotMotion
    if(bakedOwned&&(markerScene==null||foregroundMode!=TrackForegroundMode.FULL))BakedUnknownLayer()
    val background=if(completeRaw) remember(circuit,events,eventKey,rasterWidth,rasterHeight,density,direction,flags.track.ending,opacity) {
        HudMapBackground(rasterWidth,rasterHeight,density,direction,{circuit(opacity)},{events(opacity)},flags.track.ending) { alpha ->
            drawFlags(flags,path,sectors,3.5.dp.toPx(),alpha,opacity)
            drawCaption(flags,caption,width/2,height-4.dp.toPx(),alpha,opacity)
        }
    }else null
    Box(Modifier.fillMaxSize()) {
        val layer = Modifier.fillMaxSize().graphicsLayer {
            alpha = opacity
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }
        if(!fullVisible) Canvas(if(bakedOwned)layer.bakedVisual("map-track-static",listOf(circuit,opacity,width,height))else layer) {
            val start = System.nanoTime()
            val pixelWidth = size.width.toInt().coerceAtLeast(1)
            val pixelHeight = size.height.toInt().coerceAtLeast(1)
            var changed = 0
            if(planJ?.vector?.retainCircuit==false){circuit(1f);changed=1}
            else{
                if (staticValidity.needsRecord(circuit, pixelWidth, pixelHeight)) {
                    staticLayer.record(density = this, layoutDirection = layoutDirection,
                        size = IntSize(pixelWidth, pixelHeight)) { circuit(1f) }
                    staticValidity.markRecorded(circuit, pixelWidth, pixelHeight)
                    changed = 1
                } else staticValidity.markReplayed()
                drawLayer(staticLayer)
            }
            staticProbe.record(System.nanoTime() - start, timing.corners.size, changed)
        }
        // The transient flag remains BELOW pit annotations and moving cars.
        // The retained circuit and event lists never re-record for a pulse frame.
        if (!fullVisible && flags.track.ending) {
            val pulseProbe = remember(fit) { OverlayPerformanceProbe("track-flag-pulse-draw") }
            Canvas(if(bakedOwned)layer.bakedVisual("map-track-pulse",listOf(eventKey,opacity,width,height),read={listOf(pulse.value)})else layer) {
                val started = System.nanoTime()
                val alpha = pulse.value
                drawFlags(flags, path, sectors, 3.5.dp.toPx(), alpha)
                drawCaption(flags, caption, width / 2, height - 4.dp.toPx(), alpha)
                pulseProbe.record(System.nanoTime() - started, 1, 1)
            }
        }
        if(!fullVisible) Canvas(if(bakedOwned)layer.bakedVisual("map-track-events",listOf(eventKey,opacity,width,height))else layer) {
            val start = System.nanoTime()
            val w = size.width.toInt().coerceAtLeast(1)
            val h = size.height.toInt().coerceAtLeast(1)
            var changed = 0
            if(planJ?.vector?.retainMapEvents==false){events(1f);changed=1}
            else{
            if (eventValidity.needsRecord(eventKey, w, h)) {
                eventLayer.record(density = this, layoutDirection = layoutDirection,
                    size = IntSize(w, h)) {
                    events(1f)
                }
                eventValidity.markRecorded(eventKey, w, h)
                changed = 1
            } else eventValidity.markReplayed()
            drawLayer(eventLayer)
            }
            eventProbe.record(System.nanoTime() - start, timing.marshalSectors.size, changed)
        }
        if (foregroundMode != TrackForegroundMode.STATIC_ONLY && markerScene != null) {
            // Retain the owner across hit-target-only metadata updates.
            val source = remember(markerScene,motion,fit,dotMotion,rustPose,density,background,pulse,sharedClock,
                names,exteriorLabels,auditOutline,timing.geometry,nativeGeometry,stop?.number,
                flags.track.safetyCar,currentSafetyLeader,
                if(motion==null)now else null,if(motion==null)cars else null,
                if(motion==null)safetyCar else null) {
            mapSpriteSource({ motion?.positionMs?.value ?: now }, background?.let { layers ->
                { sprites -> layers.prepend(sprites, pulse.value) }
            }) { mediaTime, markers, labels ->
                val epoch=sharedClock?.epoch?.value?:0L
                dotMotion.beginFrame(mediaTime,epoch)
                val tracing=PlanIHudTrace.enabled()
                val auditLabels=tracing && mediaTime%320L<40L
                val maxLag = with(density) { 1.5.dp.toPx() }
                fun present(number:String,state:LapState,x:Float,y:Float) {
                    if(auditLabels){
                        val label=names[number]
                        if(label!=null)exteriorLabels.audit(number,x,y,label.size.width,label.size.height,
                            with(density){0.5.dp.toPx()},auditOutline.value)
                        else PlanIHudTrace.quality("map-label-present",0.0,true)
                    }
                    markerScene.add(number, state, Offset(x,y), number == stop?.number, markers, labels)
                }
                fun add(number: String, state: LapState, raw: Offset) {
                    val p = dotMotion.sample(number, raw.x, raw.y, maxLag)
                    present(number,state,p.x,p.y)
                }
                val moving=dispatchMapPose<List<OverlayMotionCar>>(
                    fused={
                        if (rustPose==null || tracing) null else
                            motion?.drawNativePose?.invoke(mediaTime,rustPose,epoch,maxLag){car,x,y->
                                present(car.number,car.state,x,y)
                            }
                    },
                    sample={motion?.carsAt(mediaTime)},
                    packet={ cars ->
                        if (rustPose==null) false else if (tracing) {
                            rustPose.qualityTraceControl()
                            false
                        } else rustPose.draw(cars,mediaTime,epoch,maxLag){car,x,y->
                            present(car.number,car.state,x,y)
                        }
                    },
                    reference={ cars ->
                        cars.forEach { car -> add(car.number, car.state, fit.map(car.x, car.y)) }
                    })
                if (moving != null) {
                    if (flags.track.safetyCar) moving.firstOrNull { it.number == currentSafetyLeader }?.let { car ->
                        markerScene.safety(lapPoint(progress(car.x, car.y) + SAFETY_CAR_AHEAD), markers)
                    }
                } else {
                    cars.forEach { (car, raw) -> add(car.number, car.state, raw) }
                    safetyCar?.let { markerScene.safety(it, markers) }
                }
            }.withRevision{
                // Independent animation changes must wake a paused playhead.
                // Epoch and exact pulse value are tracked structurally.
                background?.revision(sharedClock?.epoch?.value?:0L,pulse.value)
                    ?: (sharedClock?.epoch?.value?:0L)
            }.withMediaTime{it}.withFrameClock(sharedClock?.takeIf { motion?.positionMs === it.motion },
                independentMotion = background != null && flags.track.ending)
            }
            // Alpha is recorded per primitive in the alternate assets, matching
            // the original ModulateAlpha ordering instead of fading a flattened
            // TextureView (which changes overlap transparency).
            if (composeNodes != null) {
                Canvas(Modifier.fillMaxSize()) {
                    val start = if (dynamicProbe.wantsSample()) System.nanoTime() else 0L
                    val mediaTime = source.clock()
                    val frame = source.build(mediaTime, size.width.toInt(), size.height.toInt())
                    val canvas = drawContext.canvas.nativeCanvas
                    val before = composeNodes.recordings
                    for (sprite in frame.sprites) {
                        val saved = canvas.save()
                        try {
                            sprite.transform(canvas)
                            if (canvas.isHardwareAccelerated) canvas.drawRenderNode(composeNodes.node(sprite.asset))
                            else sprite.asset.paint(canvas)
                        } finally { canvas.restoreToCount(saved) }
                    }
                    if (start != 0L) dynamicProbe.record(System.nanoTime() - start, frame.sprites.size,
                        (composeNodes.recordings - before).toInt(),mediaTimeMs=mediaTime)
                    if(frame.sprites.isNotEmpty()&&canvas.isHardwareAccelerated)hostedProof?.drawn("map")
                    if(frame.sprites.isNotEmpty() && planJ?.vector?.map==PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE){
                        if(canvas.isHardwareAccelerated)planJ.activate("map","RETAINED_COMPOSE","rendernode_draw")
                        else planJ.unavailable("map","RETAINED_COMPOSE_SOFTWARE_CANVAS")
                    }
                }
            } else if(bakedOwned){
                BakedOwnedSpriteCanvas("map",Modifier.fillMaxSize(),source,allowEmpty=true){nativeMarkerFailed=true}
            } else key(completeRaw) {
                OverlayMarkerHost(rendererMode, Modifier.fillMaxSize(), source, role = if(completeRaw)"track-full-raw" else "track",
                    rawRequired=completeRaw,onRawPresented={rawPresented=it}) { rawPresented=false;nativeMarkerFailed = true }
            }
        }
        if ((markerScene==null||((completeRaw||rawMarkers)&&!rawPresented)) && foregroundMode != TrackForegroundMode.STATIC_ONLY) Canvas(layer) {
            val start = if (dynamicProbe.wantsSample()) System.nanoTime() else 0L
            // Dynamic car motion reads the video clock in Draw, never Composition.
            val mediaTime = motion?.positionMs?.value ?: now
            val epoch = sharedClock?.epoch?.value ?: 0L
            pendingMotion.beginFrame(mediaTime,epoch)
            val maxDotLag = 1.5.dp.toPx()
            fun smoothDot(number: String, p: Offset): Offset {
                val point = pendingMotion.sample(number, p.x, p.y, maxDotLag)
                return Offset(point.x, point.y)
            }
            if (foregroundMode == TrackForegroundMode.SAMPLE_ONLY) {
                // Exercise the exact media-time sampler, projection and motion
                // damping with no foreground draw commands. Canvas invalidation
                // still occurs; this is not a no-composition experiment.
                val movingCars = motion?.carsAt(mediaTime)
                movingCars?.forEach { car -> smoothDot(car.number, fit.map(car.x, car.y)) }
                if (start != 0L) dynamicProbe.record(System.nanoTime() - start, movingCars?.size ?: 0, 0, mediaTimeMs = mediaTime)
                return@Canvas
            }
            labelPaint.clear()
            val radius = dotSizeDp.dp.toPx()
            val textPadding = 0.5.dp.toPx()
            fun driverLabel(number: String, p: Offset, alpha: Float) {
                if (foregroundMode == TrackForegroundMode.DOTS_ONLY) return
                val label = names[number]
                if(PlanIHudTrace.enabled() && mediaTime%320L<40L){
                    if(label!=null)exteriorLabels.audit(number,p.x,p.y,label.size.width,label.size.height,
                        0.5.dp.toPx(),auditOutline.value)
                    else PlanIHudTrace.quality("map-label-present",0.0,true)
                }
                if(label==null)return
                exteriorLabels.withPlacement(p.x,p.y) { left,top,w,h ->
                    val underlineY = top+h-exteriorLabels.underlineInset
                    val at = Offset(left,underlineY-label.size.height-textPadding)
                    drawFixedMapCallout(p,left,underlineY,w,exteriorLabels,radius,
                        Color(timing.drivers[number]?.color ?: android.graphics.Color.WHITE),alpha)
                    labelPaint.add(label,at,alpha)
                }
            }
            val stopRadius = radius + 4.dp.toPx()
            fun presentMarker(car: OverlayMotionCar, p: Offset) {
                val alpha = drawCar(timing, car.number, car.state, p, radius)
                if (car.number == stop?.number) drawCircle(Color.White, stopRadius, p, style = stopStroke)
                driverLabel(car.number, p, alpha)
            }
            // The phone default is a Compose Canvas, not the retained sprite
            // host. Consume native positions directly in the same painter.
            // Never advance the pose owner twice during a raw surface handoff.
            val pose = rustPose?.takeIf { markerScene == null && rendererMode == OverlayRendererMode.COMPOSE &&
                foregroundMode == TrackForegroundMode.FULL && !PlanIHudTrace.enabled() }
            val movingCars = dispatchMapPose<List<OverlayMotionCar>>(
                fused = {
                    if (pose == null) null else motion?.drawNativePose?.invoke(mediaTime,pose,epoch,maxDotLag) { car,x,y ->
                        presentMarker(car, Offset(x,y))
                    }
                },
                sample = { motion?.carsAt(mediaTime) },
                packet = { sample ->
                    pose?.draw(sample,mediaTime,epoch,maxDotLag) { car,x,y ->
                        presentMarker(car, Offset(x,y))
                    } == true
                },
                reference = { sample ->
                    for (car in sample) presentMarker(car,smoothDot(car.number, fit.map(car.x, car.y)))
                })
            if (movingCars != null) {
                if (flags.track.safetyCar) {
                    val safetyLeader = currentSafetyLeader
                    movingCars.firstOrNull { it.number == safetyLeader }?.let { car ->
                        val point = lapPoint(progress(car.x, car.y) + SAFETY_CAR_AHEAD)
                        drawSafetyCar(point, 10.dp.toPx(), scLabel)
                    }
                }
            } else {
                for (index in cars.indices) {
                    val (car, rawPoint) = cars[index]
                    val p = smoothDot(car.number, rawPoint)
                    val alpha = drawCar(timing, car, p, radius)
                    if (car.number == stop?.number) drawCircle(Color.White, stopRadius, p,
                        style = stopStroke)
                    driverLabel(car.number, p, alpha)
                }
                safetyCar?.let { drawSafetyCar(it, 10.dp.toPx(), scLabel) }
            }
            for (i in 0 until labelPaint.size) {
                val label = labelPaint.labels[i] ?: continue
                drawText(label, topLeft = Offset(labelPaint.x[i], labelPaint.y[i]), alpha = labelPaint.alpha[i])
            }
            if (start != 0L) dynamicProbe.record(System.nanoTime() - start, movingCars?.size ?: cars.size,
                movingCars?.size ?: cars.size,mediaTimeMs=mediaTime)
            if((movingCars?.size ?: cars.size)>0 && drawContext.canvas.nativeCanvas.isHardwareAccelerated && !retainedCompose)hostedProof?.drawn("map")
            if((movingCars?.size ?: cars.size)>0 && planJ?.vector!=null){
                if(planJ.vector?.map==PlanJProfileRegistry.MapBackend.COMPOSE)planJ.activate("map","COMPOSE","canvas_draw")
                else if(nativeMarkerFailed)planJ.fail("map","MARKER_RENDER_FAILURE")
                else if(retainedCompose)planJ.unavailable("map","RETAINED_MARKER_SCENE_UNAVAILABLE")
            }
        }
    }
    if (touchTargets != null) touchTargets { snapshot ->
        snapshot.map { car -> car.number to fit.map(car.x, car.y) }
    }
    if (targets != null) targets(remember(cars) { cars.map { (car, p) -> car.number to p } })
}

/** Shared control/retained callout painter. The cell is already translated
 * to the destination, so the exact same diagonal and underline are recorded. */
private fun DrawScope.drawFixedMapCallout(point: Offset, cell: LabelCell, cells: CircuitLabels,
    radius: Float, color: Color, alpha: Float) {
    drawFixedMapCallout(point,cell.x,cell.y+cell.h-cells.underlineInset,cell.w,cells,radius,color,alpha)
}

private fun DrawScope.drawFixedMapCallout(point:Offset,x:Float,y:Float,width:Float,cells:CircuitLabels,
    radius:Float,color:Color,alpha:Float) {
    val left = Offset(x, y)
    val right = Offset(x + width, y)
    val dx = -cells.diagonalX; val dy = -cells.diagonalY
    val distance = cells.diagonalLength
    if (distance > radius && distance > 0f) {
        drawLine(Color.White, point + Offset(dx * radius / distance, dy * radius / distance),
            right, strokeWidth = 1.dp.toPx(), alpha = alpha)
    }
    drawLine(color, left, right, strokeWidth = 1.dp.toPx(), alpha = alpha)
}

/** Exact existing marker geometry, split into marker and final label passes.
 * Only positions change in normal animation; style assets have bounded ownership. */
internal class RetainedMapMarkerScene(
    private val colors: Map<String, Int>,
    private val showsPushLaps: Boolean,
    private val names: Map<String, TextLayoutResult>,
    private val cells: CircuitLabels,
    dotSizeDp: Float,
    private val density: Density,
    private val direction: LayoutDirection,
    private val scLabel: TextLayoutResult,
    private val opacity: Float = 1f,
) {
    private data class Key(val number: String, val state: LapState, val stop: Boolean)
    private data class Mark(val asset: OverlaySpriteAsset, val left: Float, val top: Float)
    private data class Parts(val marker: Mark, val label: Mark?)
    private val sharedLabels=MapLabelCache<Mark> { it.asset.bytes }
    private val radius = with(density) { dotSizeDp.dp.toPx() }
    private val px = with(density) { 1.dp.toPx() }
    private val assets = LinkedHashMap<Key, Parts>(96, .75f, true)
    private var bytes = 0L
    // Active visual key per driver, bounded by the same LRU ownership as the rasters.
    private val currentKeys = HashMap<String, Key>()
    private fun asset(w: Int, h: Int, painter: DrawScope.() -> Unit) =
        OverlaySpriteAsset(w, h, density, direction, painter)
    private fun parts(number: String, state: LapState, stopped: Boolean): Parts {
        val current = currentKeys[number]
        val key = if (current != null && current.state == state && current.stop == stopped) current
            else Key(number, state, stopped).also { currentKeys[number] = it }
        assets[key]?.let { return it }
        val text = names[number]
        val cell = text?.let { cells.place(number, 0f, 0f) }
        val pad = maxOf(radius * 1.3f + 4.5f * px, radius + 6f * px)
        val left = floor(minOf(-pad, cell?.x?.minus(px) ?: 0f))
        val top = floor(minOf(-pad, -cells.diagonalY - px))
        val w = (ceil(pad) - left).toInt().coerceAtLeast(1)
        val h = (ceil(pad) - top).toInt().coerceAtLeast(1)
        val origin = Offset(-left, -top)
        val color = Color(colors[number] ?: android.graphics.Color.WHITE)
        val alpha = (if (mapLabelDimmed(state)) .4f else 1f) * opacity
        val marker = Mark(asset(w, h) {
            drawCarVisual(color, showsPushLaps, state, origin, radius, opacity)
            if (stopped) drawCircle(Color.White, radius + 4.dp.toPx(), origin, alpha = opacity, style = Stroke(2.dp.toPx()))
            if (cell != null) drawFixedMapCallout(origin, cell.copy(x = cell.x + origin.x, y = cell.y + origin.y),
                cells, radius, color, alpha)
        }, left, top)
        // Label pixels are independent of push-lap state and pit ring.
        val label = if (cell != null && text != null) sharedLabels.acquire(number,state) {
            val padding = ceil(px).toInt().coerceAtLeast(1)
            val y = cell.y + cell.h - cells.underlineInset - text.size.height - .5f * px
            Mark(asset(text.size.width + padding * 2, text.size.height + padding * 2) {
                drawText(text, topLeft = Offset(padding.toFloat(), padding.toFloat()), alpha = alpha)
            }, cell.x - padding, y - padding)
        } else null
        return Parts(marker, label).also {
            assets[key] = it; bytes += marker.asset.bytes
            while (assets.size > 96 || (assets.size > 1 && bytes + sharedLabels.bytes > OVERLAY_SPRITE_BYTE_BUDGET)) {
                val iter = assets.entries.iterator()
                val evicted = iter.next()
                bytes -= evicted.value.marker.asset.bytes
                evicted.value.label?.let { sharedLabels.release(evicted.key.number,evicted.key.state,it) }
                if (currentKeys[evicted.key.number] == evicted.key) currentKeys.remove(evicted.key.number)
                iter.remove()
            }
        }
    }
    private val safetyMarker by lazy {
        val r = 10f * px
        val pad = ceil(maxOf(r + 2f * px, scLabel.size.width / 2f + px, scLabel.size.height / 2f + px))
        Mark(asset((pad * 2).toInt(), (pad * 2).toInt()) {
            drawSafetyCar(Offset(pad, pad), r, scLabel, opacity)
        }, -pad, -pad)
    }
    fun add(number: String, state: LapState, point: Offset, stopped: Boolean,
        markers: OverlayPoseSink, labels: OverlayPoseSink) {
        if (!point.x.isFinite() || !point.y.isFinite()) return
        val p = parts(number, state, stopped)
        markers.place(p.marker.asset, point.x + p.marker.left, point.y + p.marker.top)
        p.label?.let { labels.place(it.asset, point.x + it.left, point.y + it.top) }
    }
    fun safety(point: Offset, markers: OverlayPoseSink) {
        if (!point.x.isFinite() || !point.y.isFinite()) return
        val m = safetyMarker
        markers.place(m.asset, point.x + m.left, point.y + m.top)
    }
}

private class DriverLabelPaintBuffer {
    val labels = arrayOfNulls<TextLayoutResult>(32)
    val x = FloatArray(labels.size)
    val y = FloatArray(labels.size)
    val alpha = FloatArray(labels.size)
    var size = 0
        private set
    fun clear() {
        for (i in 0 until size) labels[i] = null
        size = 0
    }
    fun add(label: TextLayoutResult, at: Offset, opacity: Float) {
        if (size >= labels.size) return
        labels[size] = label; x[size] = at.x; y[size] = at.y; alpha[size] = opacity
        size++
    }
}

private val FlagYellow = Color(0xFFFFD60A)
private val FlagRed = Color(0xFFFF3B30)
/** How far ahead of the leader the safety car is drawn, as a fraction of the lap. */
private const val SAFETY_CAR_AHEAD = 0.015f

/** One marshal sector's stretch of the lap, and where it starts (as a lap fraction). */
private class SectorShape(val path: Path, val from: Float) {
    val glyph = FlagGlyph()
}

/** One entry at most per known sector. A clear lap or whole-track flag
 * needs no sector paths. Each local yellow uses the next marshal post in
 * the complete circuit order, even when that post has no flag. */
internal class MapSectorCache<T : Any>(
    posts: List<Corner>,
    progress: (Float, Float) -> Float,
    private val build: (Float, Float) -> T,
) {
    private val starts by lazy(LazyThreadSafetyMode.NONE) {
        posts.sortedBy { it.number }.map { it.number to progress(it.x, it.y) }
    }
    private val paths = mutableMapOf<Int, T>()

    fun visible(flags: FlagPicture): Map<Int, T> {
        if (flags.track != TrackCondition.CLEAR || flags.yellow.isEmpty() || starts.size < 2) return emptyMap()
        return buildMap {
            for (number in flags.yellow.keys) {
                val index = starts.indexOfLast { it.first == number }
                if (index < 0) continue
                put(number, paths.getOrPut(number) {
                    val from = starts[index].second
                    var to = starts[(index + 1) % starts.size].second
                    if (to <= from) to += 1f
                    build(from, to)
                })
            }
        }
    }
}

/** Materialize on the composition owner. Draw callbacks receive only the
 * selected paths, with no deferred JNI calls or mutable cache access. */
@Composable
private fun rememberSectorPaths(fit: Any, geometry: TrackGeometry, posts: List<Corner>,
    native: NativeCircuitProjection?, flags: FlagPicture, point: (Float) -> Offset): Map<Int, SectorShape> {
    val cache = remember(fit, geometry, posts, native) {
        MapSectorCache(posts, { x, y -> native?.progress(x, y) ?: geometry.progress(x, y) }) { from, to ->
            val steps = ((to - from) * 400).toInt().coerceAtLeast(6)
            val path = Path().apply {
                for (k in 0..steps) {
                    val p = point(from + (to - from) * k / steps)
                    if (k == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                }
            }
            SectorShape(path, from)
        }
    }
    return remember(cache, flags.track, flags.yellow) { cache.visible(flags) }
}

/**
 * Race control's flags over the drawn track: all of it red under a red flag, yellow under the
 * safety car or VSC (pulsing once it's coming in), otherwise just the yellow sectors (double
 * yellows thicker).
 */
private fun DrawScope.drawFlags(flags: FlagPicture, whole: Path, sectors: Map<Int, SectorShape>, width: Float, pulse: Float,modulation:Float=1f) {
    when (flags.track) {
        TrackCondition.RED -> drawPath(whole, FlagRed, style = Stroke(width),alpha=modulation)
        TrackCondition.CLEAR -> flags.yellow.forEach { (sector, level) ->
            sectors[sector]?.let {
                drawPath(it.path, FlagYellow, style = Stroke(if (level >= 2) width * 1.6f else width, cap = androidx.compose.ui.graphics.StrokeCap.Round),alpha=modulation)
            }
        }
        else -> drawPath(whole, FlagYellow, style = Stroke(width), alpha = (if (flags.track.ending) pulse else 1f)*modulation)
    }
}

/** One exact screen-space path per caption or sector. Publish a replacement
 * on geometry changes so an in-flight recording never sees a mutated Path. */
private class FlagGlyph {
    val outline = Stroke(3f)
    private class Cloth(val left: Float, val top: Float, val size: Float, val path: Path)
    @Volatile private var last: Cloth? = null

    fun cloth(left: Float, top: Float, size: Float): Path {
        val prior = last
        if (prior != null && prior.left.toRawBits() == left.toRawBits() &&
            prior.top.toRawBits() == top.toRawBits() && prior.size.toRawBits() == size.toRawBits())
            return prior.path
        val w = size * 0.62f
        val path = Path().apply {
            moveTo(left, top)
            cubicTo(left + w * 0.35f, top - size * 0.08f, left + w * 0.65f, top + size * 0.1f, left + w, top)
            lineTo(left + w, top + size * 0.45f)
            cubicTo(left + w * 0.65f, top + size * 0.55f, left + w * 0.35f, top + size * 0.37f, left, top + size * 0.45f)
            close()
        }
        last = Cloth(left, top, size, path)
        return path
    }
}

/** A small flag on a pole, [size] tall, centred on [at]. */
private fun DrawScope.drawFlagGlyph(glyph: FlagGlyph, at: Offset, size: Float, color: Color, alpha: Float = 1f) {
    val w = size * 0.62f
    val left = at.x - w / 2
    val top = at.y - size / 2
    val cloth = glyph.cloth(left, top, size)
    val shade = Color.Black.copy(alpha = 0.7f * alpha)
    val pole = size * 0.11f
    drawLine(shade, Offset(left, top), Offset(left, top + size), strokeWidth = pole + 3f)
    drawPath(cloth, shade, style = glyph.outline)
    drawLine(color, Offset(left, top), Offset(left, top + size), strokeWidth = pole, alpha = alpha)
    drawPath(cloth, color, alpha = alpha)
}

/** A yellow flag where each yellow sector starts; [place] puts a lap fraction's flag on screen. */
private fun DrawScope.drawSectorGlyphs(flags: FlagPicture, sectors: Map<Int, SectorShape>, size: Float, modulation:Float=1f, place: (Float) -> Offset) {
    if (flags.track != TrackCondition.CLEAR) return
    flags.yellow.keys.forEach { sector -> sectors[sector]?.let { drawFlagGlyph(it.glyph, place(it.from), size, FlagYellow, modulation) } }
}

/**
 * The line at the foot of the map ("Red flag · Q3 resumes in 4:12"), centred on [x] with its foot
 * at [bottom], after a flag in the condition's colour. Pulses with the yellow when it's ending.
 */
private fun DrawScope.drawCaption(flags: FlagPicture, caption: MapCaption?, x: Float, bottom: Float, pulse: Float,modulation:Float=1f) {
    caption ?: return
    val color = when (flags.track) {
        TrackCondition.RED -> FlagRed
        TrackCondition.CLEAR -> Color.White
        else -> FlagYellow
    }
    val alpha = (if (flags.track.ending) pulse else 1f)*modulation
    val glyph = if (flags.track != TrackCondition.CLEAR) caption.size.height * 0.9f else 0f
    val gap = if (glyph > 0f) 7.dp.toPx() else 0f
    val left = x - (glyph * 0.62f + gap + caption.size.width) / 2
    if (glyph > 0f) drawFlagGlyph(caption.flag, Offset(left + glyph * 0.31f, bottom - caption.size.height / 2f), glyph, color, alpha)
    drawText(
        caption.text,
        color = color,
        topLeft = Offset(left + glyph * 0.62f + gap, bottom - caption.size.height),
        alpha = alpha,
        shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.8f), blurRadius = 8f),
    )
}

/** The safety car: a yellow dot marked SC. F1 doesn't send its position, so it rides just ahead of the leader. */
private fun DrawScope.drawSafetyCar(at: Offset, radius: Float, label: TextLayoutResult, opacity: Float = 1f) {
    drawCircle(Color.Black, radius + minOf(1.5.dp.toPx(), radius * .45f), at, alpha = opacity)
    drawCircle(FlagYellow, radius, at, alpha = opacity)
    drawText(label, color = Color.Black, topLeft = at - Offset(label.size.width / 2f, label.size.height / 2f), alpha = opacity)
}

/** The race leader's car number at [now], from the timing cards. */
internal fun leaderAt(timing: SessionTiming, now: Long): String? {
    // Use the same lap interval as DriverLaps.at(), but read only the required
    // position: full CardState construction also calculates unrelated lap,
    // sector and running-time fields. Preserve first-in-map tie breaking.
    var first: String? = null
    var minPosition = 0
    for ((number, laps) in timing.laps) {
        val index = laps.snapshotTimeline.floorIndex(now)
        if (index < 0) continue
        val position = laps.states[index].position ?: continue
        if (first == null || position < minPosition) {
            first = number
            minPosition = position
        }
    }
    return first
}

private class MapCaption(val text: TextLayoutResult) {
    val size get() = text.size
    val flag = FlagGlyph()
}

/** The caption for [flags] at [now], measured once per change (the countdown ticks each second). */
@Composable
private fun rememberCaption(measurer: TextMeasurer, flags: FlagPicture, now: Long): MapCaption? {
    val text = flags.caption(now)
    return remember(measurer, text) { text?.let { MapCaption(measurer.label(it, 15.sp)) } }
}

private fun outward(p: Offset, center: Offset): Offset {
    val d = p - center
    val len = hypot(d.x, d.y)
    return if (len < 1f) Offset(0f, -1f) else d / len
}

/**
 * The lap unrolled onto a loop just inside the screen's edge, clockwise from start/finish at the
 * top center. The loop's corners follow the screen's own rounded corners. Shows running order,
 * gaps and overtakes without covering the feeds.
 */
internal class Ribbon(
    private val l: Float,
    private val t: Float,
    private val r: Float,
    private val b: Float,
    radius: Float,
    /** Which way cars travel round the loop; set to match the track map's direction. */
    private val clockwise: Boolean = true,
) {
    private val rr = radius.coerceIn(0f, minOf(r - l, b - t) / 2)
    private val top = (r - l) - 2 * rr
    private val side = (b - t) - 2 * rr
    private val arc = (Math.PI * rr / 2).toFloat()
    val perimeter = 2 * top + 2 * side + 4 * arc
    /** Start/finish sits at the middle of the top edge. */
    private val shift = top / 2

    /** Preserve the old exact ribbon geometry without allocating a Pair on every
     * marker and every inward-label lookup (24 drivers at up to 60 Hz). */
    private fun distance(f: Float): Float =
        ((if (clockwise) f else -f) * perimeter + shift).mod(perimeter)

    private inline fun corner(cx: Float, cy: Float, startDeg: Float, distance: Float,
        result: (Offset, Offset) -> Offset): Offset {
        val angle = Math.toRadians((startDeg + 90f * distance / arc).toDouble())
        val p = Offset(cx + rr * kotlin.math.cos(angle).toFloat(),
            cy + rr * kotlin.math.sin(angle).toFloat())
        // Preserve the original subtraction after rounding to screen coordinates.
        val normal = Offset(cx - p.x, cy - p.y)
        return result(p, if (rr > 0f) normal / rr else normal)
    }

    private inline fun project(f: Float, result: (Offset, Offset) -> Offset): Offset {
        var d = distance(f)
        if (d < top) return result(Offset(l + rr + d, t), Offset(0f, 1f))
        d -= top
        if (d < arc) return corner(r - rr, t + rr, -90f, d, result)
        d -= arc
        if (d < side) return result(Offset(r, t + rr + d), Offset(-1f, 0f))
        d -= side
        if (d < arc) return corner(r - rr, b - rr, 0f, d, result)
        d -= arc
        if (d < top) return result(Offset(r - rr - d, b), Offset(0f, -1f))
        d -= top
        if (d < arc) return corner(l + rr, b - rr, 90f, d, result)
        d -= arc
        if (d < side) return result(Offset(l, b - rr - d), Offset(1f, 0f))
        d -= side
        return corner(l + rr, t + rr, 180f, d, result)
    }

    fun point(f: Float): Offset = project(f) { p, _ -> p }
    fun inward(f: Float): Offset = project(f) { _, normal -> normal }

    /** Caller-owned scratch. A marker and its label share a single segment
     * traversal and corner projection without allocating a Pair per car. */
    class Normal { var inward = Offset.Zero }
    fun pointWithNormal(f: Float, out: Normal): Offset = project(f) { p, normal ->
        out.inward = normal
        p
    }

    fun path() = Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(l, t, r, b, androidx.compose.ui.geometry.CornerRadius(rr, rr)))
    }
}

@Composable
fun EdgeMap(app: AppState, timing: SessionTiming, width: Float, height: Float, inset: Float, screenCornerRadius: Float) {
    key(LocalPlanJScene.current?.hudMountKey?:0L){EdgeMapContents(app,timing,width,height,inset,screenCornerRadius)}
}
@Composable
private fun EdgeMapContents(app:AppState,timing:SessionTiming,width:Float,height:Float,inset:Float,screenCornerRadius:Float){
    val sharedMotionClock = rememberMapClock(app, motionRequired = true)
    val metadata = rememberMapRenderTimeState(app, sharedMotionClock)
    val sample = rememberMapEventSample(app, timing, metadata)
    val now = sample.time
    val flags = sample.flags
    val drawSampler = remember(timing, app.settings.nativeRustStitching) {
        OverlayPositionSampler(timing, OverlayPerformanceProbe("phone-edge-draw-position"), app.settings.nativeRustStitching)
    }
    val needsHits=app.settings.mapDriverSelection||app.pitDriver!=null
    val hitSampler=if(needsHits&&!app.isTv)remember(timing,app.settings.nativeRustStitching){
        OverlayPositionSampler(timing,OverlayPerformanceProbe("phone-edge-position"),app.settings.nativeRustStitching)
    }else null
    DisposableEffect(drawSampler) { onDispose { drawSampler.close() } }
    DisposableEffect(hitSampler) { onDispose { hitSampler?.close() } }
    val tvHitCars = if (needsHits && app.isTv) rememberTvMapHitCars(app,timing,metadata,"tv-edge-hit-position") else null
    val cars = if(needsHits){
        if (app.pitDriver == null && !flags.track.safetyCar) emptyList()
        else if (tvHitCars != null) tvHitCars.value
        else {
            val sampler=checkNotNull(hitSampler)
            remember(timing,now,sampler,drawSampler,app.hudClockEpoch){
                android.os.Trace.beginSection("PitwallEdgeCars")
                try {
                    timing.sharedSamples.cars.read(app.hudClockEpoch, now, if (app.settings.nativeRustStitching) 1 else 0,
                        if (timing.beforePositions(now)) 1L else 0L, null) { sampler.sample(now,drawSampler) }
                } finally{android.os.Trace.endSection()}
            }
        }
    }else emptyList()
    // Live snapshots replace coordinate/state data, not the animation clock owner.
    // Keep the clock mounted; the per-snapshot sampler above still sees new data.
    val motionOwner = timingOverlayKey(app.timingOverlayOwner, timing, timing.radioBase,
        timing.live, timing.startUtcMs)
    val drawClock = sharedMotionClock?.motion ?: rememberOverlayDrawClock(motionOwner, { app.mapTimeMs() ?: 0L },
        "phone-map-motion-clock", intervalNs = localMapMotionIntervalNs(app), television = app.isTv)
    // Only a gesture needs a phone hit snapshot. Read the independent marker clock on demand
    // so pausing, seeking and reusing a static flag layer cannot freeze the touch coordinates.
    val touchCars: (() -> List<Car>)? = if (app.settings.mapDriverSelection && hitSampler != null) {
        { hitSampler.sample(sharedMotionClock?.current ?: drawClock.value, drawSampler) }
    } else null
    val motion = remember(timing, drawSampler, drawClock,hitSampler) {
        OverlayMotionSource(drawClock,carsAt={at->
            // Reuse an exact immutable hit sample, never a nearby timestamp.
            hitSampler?.cachedSnapshot(at)?:drawSampler.sampleForDraw(at)
        })
    }
    val stop = app.pitDriver?.let { driver ->
        val projection = remember(timing.geometry, app.settings.nativeRustStitching) {
            if (app.settings.nativeRustStitching) NativeCircuitProjection(timing.geometry) else null
        }
        val projected = projection?.project(cars) == true
        pitStopNow(rememberPitBasis(app, timing, now), driver, cars.mapIndexed { i, car ->
            car.number to if (projected) requireNotNull(projection).fractions[i]
                else timing.geometry.progress(car.x, car.y)
        })
    }
    val planJ=LocalPlanJScene.current
    val vector=planJ?.vector
    val rawMode=vector?.map?.rendererMode() ?: hudPanelMode(app.settings.overlayRendererMode,app.mapOpacity,
        interactive=app.isTv&&app.settings.mapDriverSelection)
    val content:@Composable ()->Unit={
        EdgeDrawingContent(timing, width, height, inset, screenCornerRadius, app.mapOpacity, now,
            cars, stop, flags, dotSizeDp = app.mapDotSizeDp, labelSizeSp = app.mapLabelSizeSp,
            positionNotice = sample.positionNotice,
            touchTargets = when {
                tvHitCars != null && app.settings.mapDriverSelection -> { project -> TvMapCarTargets(app, tvHitCars, project) }
                touchCars != null -> { project -> CarTargets(app, emptyList(), touchPositions = { project(touchCars()) }) }
                else -> null
            }, motion = motion, sharedClock = sharedMotionClock, nativeRequested = app.settings.nativeRustStitching,
            rendererMode = rawMode)
    }
    CompositionLocalProvider(LocalPlanJRawReason provides if(vector?.rawFor("map")==true)null else "RAW_NOT_REQUESTED"){
        if(planJ!=null&&vector?.mapHosted==true)
            PlanJEmbeddedHwui("map",planJ,"HWUI_MAP","edge painter=${vector.map}",content=content)
        else content()
    }
}

@Composable
internal fun EdgeDrawingContent(timing: SessionTiming, width: Float, height: Float, inset: Float,
    screenCornerRadius: Float, opacity: Float, now: Long, currentCars: List<Car>,
    stop: PitStopNow?, flags: FlagPicture, leader: String? = null,
    dotSizeDp: Float, labelSizeSp: Float,
    motion: OverlayMotionSource? = null,
    nativeRequested: Boolean = false,
    rendererMode: OverlayRendererMode = OverlayRendererMode.COMPOSE,
    sharedClock: HudMediaClock? = LocalHudMediaClock.current,
    positionNotice: String? = noPositionsLine(timing, now),
    touchTargets: (@Composable ((List<Car>) -> List<Pair<String, Offset>>) -> Unit)? = null,
    targets: (@Composable (List<Pair<String, Offset>>) -> Unit)? = null,
) {
    // The host can briefly measure below the edge inset during a resize.
    // Wait for a usable perimeter before sampling or positioning drivers.
    if (!width.isFinite() || !height.isFinite() || !inset.isFinite() ||
        inset < 0f || minOf(width, height) <= inset) return
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val planJ=LocalPlanJScene.current
    val fallback = with(density) { 24.dp.toPx() }
    // The screen's own corner radius. Up to 0.15 it was concentric (half the inset smaller),
    // which read as a tighter curve than the glass.
    val ribbon = remember(width, height, inset, screenCornerRadius, fallback, timing.geometry.counterClockwise) {
        Ribbon(
            inset / 2, inset / 2, width - inset / 2, height - inset / 2,
            if (screenCornerRadius > 0f) screenCornerRadius else fallback,
            // Same direction the cars travel on the track map, whichever way the circuit runs.
            clockwise = !timing.geometry.counterClockwise,
        )
    }
    val nativeGeometry = remember(timing.geometry, nativeRequested) {
        if (nativeRequested) NativeCircuitProjection(timing.geometry) else null
    }
    fun progress(x: Float, y: Float) = nativeGeometry?.progress(x, y) ?: timing.geometry.progress(x, y)
    val measurer = rememberTextMeasurer()
    val names = remember(timing.drivers, labelSizeSp, measurer) {
        timing.drivers.mapValues { measurer.label(it.value.tla, labelSizeSp.sp) }
    }
    val turns = remember(timing.corners, timing.geometry, measurer, nativeGeometry) {
        timing.corners.map { progress(it.x, it.y) to measurer.label("T${it.number}", 8.sp, bold = false) }
    }
    val marks = remember(timing.geometry, timing.hasStartFinish, timing.startLine) { LineMarks(timing) }
    val finishLabel = remember(marks, measurer) { measurer.label(marks.finishLabel, 8.sp) }
    val startLabel = remember(measurer) { measurer.label("START", 8.sp) }
    val sectors = rememberSectorPaths(ribbon, timing.geometry, timing.marshalSectors, nativeGeometry, flags, ribbon::point)
    val scLabel = remember(measurer) { measurer.label("SC", 7.sp) }
    val hitProjection = remember(timing.geometry, nativeRequested) { OverlayEdgeProjection(nativeRequested) }
    val cars = remember(timing.geometry, currentCars, hitProjection) {
        val count = hitProjection.update(currentCars, timing.geometry)
        List(count) { i -> hitProjection.car(i) to hitProjection.fraction(i) }
    }
    val pulse = rememberOverlayFlagPulse(flags.track.ending)
    val caption = rememberCaption(measurer, flags, now)
    // Leader and flags are part of the 10Hz metadata sample. Never redo 24
    // driver lap lookups on the 60Hz draw thread in either map style.
    val currentSafetyLeader = remember(timing, now, leader, flags.track.safetyCar) {
        if (flags.track.safetyCar) leader ?: leaderAt(timing, now) else null
    }
    val safetyCar = if (!flags.track.safetyCar) null else currentSafetyLeader
        ?.let { leader -> cars.firstOrNull { it.first.number == leader }?.second }
        ?.let { it + SAFETY_CAR_AHEAD }
    val pitLabel = remember(measurer) { measurer.label("PIT", 7.sp) }
    val stopLine = stop?.let { pitStopLine(timing, it) } ?: positionNotice
    val stopText = remember(stopLine, measurer) { stopLine?.let { measurer.label(it, 13.sp) } }
    val eventKey = remember(ribbon, nativeGeometry, measurer, sectors, flags.track, flags.yellow,
        flags.resumption?.announcedUtc, flags.resumption?.atUtc, flags.resumption?.what,
        caption, stop?.number, stop?.let { timing.drivers[it.number]?.color }, stop?.carProgress, stop?.ghostProgress,
        stop?.outBehind, stopText) { Any() }
    val eventProbe = remember(ribbon) { OverlayPerformanceProbe("edge-event-displaylist") }

    val line = remember(ribbon) { ribbon.path() }
    val staticProbe = remember(ribbon) { OverlayPerformanceProbe("edge-static-displaylist") }
    val dynamicProbe = remember(ribbon) { OverlayPerformanceProbe("edge-car-flag-draw") }
    val stopStroke = remember(density) { Stroke(with(density) { 2.dp.toPx() }) }
    val staticLayer = rememberGraphicsLayer()
    val staticValidity = remember(staticLayer) { OverlayRecordingValidity() }
    val eventLayer = rememberGraphicsLayer()
    val eventValidity = remember(eventLayer) { OverlayRecordingValidity() }
    val movingProjection = remember(ribbon, nativeRequested) { OverlayEdgeProjection(nativeRequested) }
    val reusedCollisionRows = remember(ribbon) { FloatArray(3) }
    val markerNormal = remember(ribbon) { Ribbon.Normal() }
    // Track outline, turn glyphs and start/finish marks are independent of the moving cars.
    // Give them a separate retained Compose draw layer, as the regular map already does.
    val taken = remember(ribbon, marks, finishLabel, startLabel, timing.hasStartFinish) {
        val marksTaken = mutableListOf<Pair<Float, Float>>()
        if (timing.hasStartFinish) {
            marksTaken += 0f to finishLabel.size.width.toFloat()
            marks.start?.takeIf { !marks.together }?.let {
                marksTaken += it * ribbon.perimeter to startLabel.size.width.toFloat()
            }
        }
        marksTaken
    }
    val circuit: DrawScope.(Float) -> Unit = remember(ribbon, line, turns, marks, finishLabel,
        startLabel, timing.hasStartFinish) {
        { modulation ->
            drawPath(line, Color.Black.copy(alpha = 0.5f), style = Stroke(6.dp.toPx()), alpha=modulation)
            drawPath(line, Color.White.copy(alpha = 0.5f), style = Stroke(2.dp.toPx()), alpha=modulation)

            fun mark(f: Float, chequered: Boolean, label: TextLayoutResult) {
                val p = ribbon.point(f)
                val n = ribbon.inward(f)
                drawLineMark(p, n, Offset(-n.y, n.x), 8.dp.toPx(), chequered,modulation)
                val at = p + n * MARK_LABEL_DP.dp.toPx()
                drawText(label, topLeft = at - Offset(label.size.width / 2f, label.size.height / 2f), alpha=modulation)
            }
            if (timing.hasStartFinish) {
                mark(0f, chequered = true, finishLabel)
                marks.start?.takeIf { !marks.together }?.let { mark(it, chequered = false, startLabel) }
            }
            turns.forEach { (f, label) ->
                val p = ribbon.point(f)
                val n = ribbon.inward(f)
                drawLine(Color.White, p - n * 4.dp.toPx(), p + n * 4.dp.toPx(), 1.dp.toPx(),alpha=modulation)
                val at = p + n * 13.dp.toPx()
                drawText(label, topLeft = at - Offset(label.size.width / 2f, label.size.height / 2f), alpha = 0.7f*modulation)
            }
        }
    }
    // Layout/projection and draw ordering are identical for all three backends.
    // The retained assets contain only local glyphs, never the timing archive.
    fun foreground(mediaTime: Long,
        marker: (String, LapState, Offset, Boolean) -> Unit,
        labelAt: (String, LapState, TextLayoutResult, Offset) -> Unit,
        safety: (Offset) -> Unit): Int = with(density) {
            val movingCars = motion?.let { it.carsAt(mediaTime) }
            // Labels step further inward when cars bunch up, so a pack stays readable.
            reusedCollisionRows.fill(-Float.MAX_VALUE)
            val lastAt = reusedCollisionRows
            val motionCount = if (movingCars == null) 0
                else movingProjection.updateForDraw(movingCars, timing.geometry)
            val count = if (movingCars == null) cars.size else motionCount
            val labelGap = 6.dp.toPx()
            val markGap = 4.dp.toPx()
            for (index in 0 until count) {
                val car = if (movingCars == null) cars[index].first
                    else movingCars[movingProjection.drawIndex(index)]
                val number = car.number
                val state = car.state
                val f = if (movingCars == null) cars[index].second
                    else movingProjection.fraction(index)
                val p = ribbon.pointWithNormal(f, markerNormal)
                val inward = markerNormal.inward
                marker(number, state, p, number == stop?.number)
                val label = names[number] ?: continue
                val along = f * ribbon.perimeter
                val gap = label.size.width + labelGap
                var nearMark = false
                for (i in taken.indices) {
                    val mark = taken[i]
                    val distance = abs(along - mark.first)
                    if (minOf(distance, ribbon.perimeter - distance) <
                        (mark.second + label.size.width) / 2 + markGap) {
                        nearMark = true
                        break
                    }
                }
                var level = 2
                for (row in 0..2) {
                    if ((row > 0 || !nearMark) && along - lastAt[row] > gap) {
                        level = row
                        break
                    }
                }
                lastAt[level] = along
                val at = p + inward * (14 + level * 13).dp.toPx()
                labelAt(number, state, label, at - Offset(label.size.width / 2f,
                    label.size.height / 2f))
            }
            if (movingCars != null && flags.track.safetyCar) {
                val safetyLeader = currentSafetyLeader
                movingCars.firstOrNull { it.number == safetyLeader }?.let { car ->
                    val f = progress(car.x, car.y) + SAFETY_CAR_AHEAD
                    safety(ribbon.point(f))
                }
            } else safetyCar?.let { safety(ribbon.point(it)) }
        count
    }
    var nativeMarkerFailed by remember(rendererMode, ribbon) { mutableStateOf(false) }
    val bakedOwned=LocalBakedViewerRevisions.current!=null
    val rawReason=LocalPlanJRawReason.current
    val requestedRaw=planJ?.vector?.rawFor("map")==true
    val fullRawRequested=rendererMode==OverlayRendererMode.GLES&&(if(planJ!=null)requestedRaw&&rawReason==null&&planJ.vector?.fullRawMap==true else OverlayAtlasExperiment.rawSurface&&OverlayAtlasExperiment.completeRawMap)
    val rawFits=!LocalHudRawSuppressed.current&&hudMapBackgroundFits(width.roundToInt(),height.roundToInt(),flags.track.ending)&&opacity.isFinite()&&opacity in 0f..1f
    val rawMarkers=requestedRaw&&rawReason==null&&!fullRawRequested
    if(requestedRaw&&(rawReason!=null||(fullRawRequested&&!rawFits)))SideEffect{planJ?.unavailable("map",rawReason?:"FULL_RAW_MAP_BUDGET")}
    val hostedProof=LocalPlanJHostedDrawProof.current
    val retainedEdge=rendererMode==OverlayRendererMode.COMPOSE && planJ?.vector?.map==PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE
    val markerScene = if ((rendererMode != OverlayRendererMode.COMPOSE || retainedEdge || bakedOwned) && !nativeMarkerFailed && (!fullRawRequested||rawFits||bakedOwned)) {
        remember(timing.drivers, timing.showsPushLaps, names, dotSizeDp, density, direction, scLabel, opacity) {
            RetainedEdgeMarkerScene(timing.drivers.mapValues { it.value.color }, timing.showsPushLaps,
                names, dotSizeDp, density, direction, scLabel, opacity)
        }
    } else null
    val edgeNodes=if(retainedEdge)remember(markerScene){OverlayNativeSpriteCache()}else null
    DisposableEffect(edgeNodes){onDispose{edgeNodes?.clear()}}
    val pitArc = remember(ribbon, stop?.carProgress, stop?.ghostProgress) {
        stop?.let { lazy { HeldPitArc.project(it.ghostProgress, it.carProgress, ribbon::point) } }
    }
    val events: DrawScope.(Float) -> Unit = remember(eventKey, pitArc) {
        { modulation ->
        if (!flags.track.ending) drawFlags(flags, line, sectors, 2.5.dp.toPx(), 1f,modulation)
        drawSectorGlyphs(flags, sectors, 12.dp.toPx(),modulation) { f ->
            ribbon.point(f) + ribbon.inward(f) * 12.dp.toPx()
        }
        if (!flags.track.ending) drawCaption(flags, caption, width / 2,
            height - inset / 2 - 56.dp.toPx(), 1f,modulation)
        stopText?.let { text ->
            val above = caption?.let { it.size.height + 6.dp.toPx() } ?: 0f
            drawText(text, topLeft = Offset(width / 2 - text.size.width / 2f,
                height - inset / 2 - 56.dp.toPx() - above - text.size.height),alpha=modulation)
        }
        stop?.let {
            pitArc?.let { arc -> drawPitStop(arc.value, Color(timing.drivers[it.number]?.color
                ?: android.graphics.Color.WHITE), pitLabel, modulation) }
        }
        }
    }
    val rasterWidth=width.roundToInt()
    val rasterHeight=height.roundToInt()
    // Per-primitive modulation preserves painter order. Oversized panels
    // cannot acquire a raw raster and retain the original painter.
    val completeRaw=!bakedOwned&&fullRawRequested&&markerScene!=null&&rawFits
    var rawPresented by remember(completeRaw,rawMarkers,LocalHudCombinedRaw.current){mutableStateOf(false)}
    val fullVisible=completeRaw&&rawPresented
    HudDrawSubscription(sharedClock?.takeIf { motion?.positionMs === it.motion },
        markerScene == null || edgeNodes != null || bakedOwned || LocalHudCombinedRaw.current != null ||
            (completeRaw || rawMarkers) && !rawPresented)
    if(bakedOwned&&markerScene==null)BakedUnknownLayer()
    val background=if(completeRaw)remember(circuit,events,eventKey,rasterWidth,rasterHeight,density,direction,flags.track.ending,opacity){
        HudMapBackground(rasterWidth,rasterHeight,density,direction,{circuit(opacity)},{events(opacity)},flags.track.ending){alpha->
            drawFlags(flags,line,sectors,2.5.dp.toPx(),alpha,opacity)
            drawCaption(flags,caption,width/2,height-inset/2-56.dp.toPx(),alpha,opacity)
        }
    }else null
    Box(Modifier.fillMaxSize()) {
        val layer = Modifier.fillMaxSize().graphicsLayer {
            alpha = opacity
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }
        if(!fullVisible) Canvas(if(bakedOwned)layer.bakedVisual("map-edge-static",listOf(circuit,opacity,width,height))else layer) {
            val start = System.nanoTime()
            val pixelWidth = size.width.toInt().coerceAtLeast(1)
            val pixelHeight = size.height.toInt().coerceAtLeast(1)
            var changed = 0
            if(planJ?.vector?.retainCircuit==false){circuit(1f);changed=1}
            else{
                if (staticValidity.needsRecord(circuit, pixelWidth, pixelHeight)) {
                    staticLayer.record(density = this, layoutDirection = layoutDirection,
                        size = IntSize(pixelWidth, pixelHeight)) { circuit(1f) }
                    staticValidity.markRecorded(circuit, pixelWidth, pixelHeight)
                    changed = 1
                } else staticValidity.markReplayed()
                drawLayer(staticLayer)
            }
            staticProbe.record(System.nanoTime() - start, timing.corners.size, changed)
        }
        if (!fullVisible && flags.track.ending) {
            val pulseProbe = remember(ribbon) { OverlayPerformanceProbe("edge-flag-pulse-draw") }
            Canvas(if(bakedOwned)layer.bakedVisual("map-edge-pulse",listOf(eventKey,opacity,width,height),read={listOf(pulse.value)})else layer) {
                val started = System.nanoTime()
                val alpha = pulse.value
                drawFlags(flags, line, sectors, 2.5.dp.toPx(), alpha)
                drawCaption(flags, caption, width / 2,
                    height - inset / 2 - 56.dp.toPx(), alpha)
                pulseProbe.record(System.nanoTime() - started, 1, 1)
            }
        }
        if(!fullVisible) Canvas(if(bakedOwned)layer.bakedVisual("map-edge-events",listOf(eventKey,opacity,width,height))else layer) {
            val start = System.nanoTime()
            val w = size.width.toInt().coerceAtLeast(1)
            val h = size.height.toInt().coerceAtLeast(1)
            var changed = 0
            if(planJ?.vector?.retainMapEvents==false){events(1f);changed=1}
            else{
            if (eventValidity.needsRecord(eventKey, w, h)) {
                eventLayer.record(density = this, layoutDirection = layoutDirection,
                    size = IntSize(w, h)) {
                    events(1f)
                }
                eventValidity.markRecorded(eventKey, w, h)
                changed = 1
            } else eventValidity.markReplayed()
            drawLayer(eventLayer)
            }
            eventProbe.record(System.nanoTime() - start, timing.marshalSectors.size, changed)
        }
        if (markerScene != null) {
            // Retain the source while only hit-target metadata changes.
            val source = remember(markerScene,motion,ribbon,density,background,pulse,sharedClock,
                names,timing.geometry,nativeGeometry,taken,movingProjection,reusedCollisionRows,
                stop?.number,flags.track.safetyCar,currentSafetyLeader,if(motion==null)safetyCar else null,
                if(motion==null)now else null,if(motion==null)cars else null) {
            mapSpriteSource({ motion?.positionMs?.value ?: now }, background?.let { layers ->
                { sprites -> layers.prepend(sprites, pulse.value) }
            }) { mediaTime, sprites, _ ->
                foreground(mediaTime,
                    { number, state, point, stopped -> markerScene.marker(number, state, point, stopped, sprites) },
                    { number, state, _, point -> markerScene.label(number, state, point, sprites) },
                    { point -> markerScene.safety(point, sprites) })
            }.withRevision{
                // Independent animation changes must wake a paused playhead.
                // Epoch and exact pulse value are tracked structurally.
                background?.revision(sharedClock?.epoch?.value?:0L,pulse.value)
                    ?: (sharedClock?.epoch?.value?:0L)
            }.withMediaTime{it}.withFrameClock(sharedClock?.takeIf { motion?.positionMs === it.motion },
                independentMotion = background != null && flags.track.ending)
            }
            if(edgeNodes!=null){
                Canvas(Modifier.fillMaxSize()){
                    val start=if (dynamicProbe.wantsSample()) System.nanoTime() else 0L;val media=source.clock()
                    val frame=source.build(media,size.width.toInt(),size.height.toInt())
                    val canvas=drawContext.canvas.nativeCanvas
                    val before=edgeNodes.recordings
                    for(sprite in frame.sprites)sprite.draw(canvas,edgeNodes.takeIf{canvas.isHardwareAccelerated})
                    if (start != 0L) dynamicProbe.record(System.nanoTime()-start,frame.sprites.size,(edgeNodes.recordings-before).toInt(),mediaTimeMs=media)
                    if(frame.sprites.isNotEmpty()){
                        if(canvas.isHardwareAccelerated){hostedProof?.drawn("map");planJ?.activate("map","RETAINED_COMPOSE","edge_rendernode_draw")}
                        else planJ?.unavailable("map","EDGE_SOFTWARE_CANVAS")
                    }
                }
            }else if(bakedOwned)BakedOwnedSpriteCanvas("map",Modifier.fillMaxSize(),source,allowEmpty=true){nativeMarkerFailed=true}
            else key(completeRaw){
                OverlayMarkerHost(rendererMode, Modifier.fillMaxSize(), source,
                    role=if(completeRaw)"edge-full-raw" else "edge",rawRequired=completeRaw,onRawPresented={rawPresented=it}){rawPresented=false;nativeMarkerFailed=true}
            }
        }
        if(markerScene==null||((completeRaw||rawMarkers)&&!rawPresented)) Canvas(layer) {
            val start = if (dynamicProbe.wantsSample()) System.nanoTime() else 0L
            val mediaTime = motion?.positionMs?.value ?: now
            val radius = dotSizeDp.dp.toPx()
            val count = foreground(mediaTime,
                { number, state, point, stopped ->
                    drawCar(timing, number, state, point, radius)
                    if (stopped) drawCircle(Color.White, radius + 4.dp.toPx(), point, style = stopStroke)
                },
                { _, state, label, point -> drawText(label, topLeft = point,
                    alpha = if (state == LapState.PIT || state == LapState.KNOCKED_OUT) .4f else 1f) },
                { point -> drawSafetyCar(point, 7.5.dp.toPx(), scLabel) })
            if (start != 0L) dynamicProbe.record(System.nanoTime() - start, count, count, mediaTimeMs = mediaTime)
            if(count>0&&drawContext.canvas.nativeCanvas.isHardwareAccelerated)hostedProof?.drawn("map")
            if(count>0 && planJ?.vector?.map==PlanJProfileRegistry.MapBackend.COMPOSE)planJ.activate("map","COMPOSE","edge_canvas_draw")
        }
    }
    if (touchTargets != null) touchTargets { snapshot ->
        val count = hitProjection.update(snapshot, timing.geometry)
        List(count) { i -> hitProjection.car(i).number to ribbon.point(hitProjection.fraction(i)) }
    }
    if (targets != null) targets(remember(cars, ribbon) { cars.map { (car, f) -> car.number to ribbon.point(f) } })
}

/** Label identity is independent of marker state except for dimming. */
internal fun mapLabelDimmed(state:LapState)=state==LapState.PIT||state==LapState.KNOCKED_OUT
internal fun mapLabelVisualState(state:LapState)=if(mapLabelDimmed(state))LapState.PIT else LapState.UNKNOWN

/** Translation-only Edge glyphs. Cache keys are visible style fields, never position. */
internal class RetainedEdgeMarkerScene(
    private val colors: Map<String, Int>, private val showsPushLaps: Boolean,
    private val names: Map<String, TextLayoutResult>, dotSizeDp: Float,
    private val density: Density, private val direction: LayoutDirection,
    private val scLabel: TextLayoutResult, private val opacity: Float,
) {
    private data class Key(val number: String, val state: LapState, val stopped: Boolean, val label: Boolean)
    private val assets = LinkedHashMap<Key, OverlaySpriteAsset>(96, .75f, true)
    private var bytes = 0L
    private val px = with(density) { 1.dp.toPx() }
    private val radius = dotSizeDp * px
    private val pad = ceil(maxOf(radius * 1.3f + 4.5f * px, radius + 6f * px)).toInt().coerceAtLeast(1)
    private val textPad = ceil(px).toInt().coerceAtLeast(1)
    private val markerKeys = HashMap<String, Key>()
    private val labelKeys = HashMap<String, Key>()
    private inline fun cached(number: String, state: LapState, stopped: Boolean, label: Boolean,
                              create: () -> OverlaySpriteAsset): OverlaySpriteAsset {
        val keys = if (label) labelKeys else markerKeys
        val previous = keys[number]
        val key = if (previous != null && previous.state == state && previous.stopped == stopped) previous
            else Key(number, state, stopped, label).also { keys[number] = it }
        assets[key]?.let { return it }
        val asset = create()
        assets[key] = asset
        bytes += asset.bytes
        while (assets.size > 96 || (assets.size > 1 && bytes > OVERLAY_SPRITE_BYTE_BUDGET)) {
            val iterator = assets.entries.iterator()
            val evicted = iterator.next()
            bytes -= evicted.value.bytes
            val index = if (evicted.key.label) labelKeys else markerKeys
            if (index[evicted.key.number] == evicted.key) index.remove(evicted.key.number)
            iterator.remove()
        }
        return asset
    }
    fun marker(number: String, state: LapState, point: Offset, stopped: Boolean, out: OverlayPoseSink) {
        if (!point.x.isFinite() || !point.y.isFinite()) return
        val asset = cached(number, state, stopped, false) {
            val color = Color(colors[number] ?: android.graphics.Color.WHITE)
            val origin = Offset(pad.toFloat(), pad.toFloat())
            OverlaySpriteAsset(pad * 2, pad * 2, density, direction) {
                drawCarVisual(color, showsPushLaps, state, origin, radius, opacity)
                if (stopped) drawCircle(Color.White, radius + 4.dp.toPx(), origin, alpha = opacity, style = Stroke(2.dp.toPx()))
            }
        }
        out.place(asset, point.x - pad, point.y - pad)
    }
    fun label(number: String, state: LapState, point: Offset, out: OverlayPoseSink) {
        if (!point.x.isFinite() || !point.y.isFinite()) return
        val text = names[number] ?: return
        val asset = cached(number, mapLabelVisualState(state), false, true) {
            val alpha = (if (mapLabelDimmed(state)) .4f else 1f) * opacity
            OverlaySpriteAsset(text.size.width + textPad * 2, text.size.height + textPad * 2, density, direction) {
                drawText(text, topLeft = Offset(textPad.toFloat(), textPad.toFloat()), alpha = alpha)
            }
        }
        out.place(asset, point.x - textPad, point.y - textPad)
    }
    private val safetyPad = ceil(maxOf(9.5f * px, scLabel.size.width / 2f + px, scLabel.size.height / 2f + px)).toInt().coerceAtLeast(1)
    private val safetyAsset by lazy {
        OverlaySpriteAsset(safetyPad * 2, safetyPad * 2, density, direction) {
            drawSafetyCar(Offset(safetyPad.toFloat(), safetyPad.toFloat()), 7.5.dp.toPx(), scLabel, opacity)
        }
    }
    fun safety(point: Offset, out: OverlayPoseSink) {
        if (!point.x.isFinite() || !point.y.isFinite()) return
        out.place(safetyAsset, point.x - safetyPad, point.y - safetyPad)
    }
}

/** Immutable projected arc for the current pit prediction. Its strip, caption
 * and marker can be recorded or rasterized repeatedly without projecting the lap again. */
internal class HeldPitArc(val path: Path, val ghost: Offset) {
    companion object {
        fun project(start: Float, finish: Float, point: (Float) -> Offset): HeldPitArc {
            val span = (finish - start).mod(1f)
            val path = Path()
            val ghost = point(start)
            path.moveTo(ghost.x, ghost.y)
            for (i in 1..PIT_STEPS) {
                val p = point(start + span * i / PIT_STEPS)
                path.lineTo(p.x, p.y)
            }
            return HeldPitArc(path, ghost)
        }
    }
}
private fun DrawScope.drawPitStop(arc: HeldPitArc, color: Color, label: TextLayoutResult, modulation: Float) {
    drawPath(arc.path, PIT_PURPLE.copy(alpha = 0.6f), style = Stroke(10.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round),alpha=modulation)
    val out = arc.ghost
    drawCircle(Color.Black.copy(alpha = 0.6f), 8.dp.toPx(), out,alpha=modulation)
    drawCircle(color, 7.dp.toPx(), out, style = Stroke(2.5.dp.toPx()),alpha=modulation)
    drawText(label, topLeft = out - Offset(label.size.width / 2f, label.size.height + 10.dp.toPx()),alpha=modulation)
}

/** "If HAM stops now, out 2.1 s behind NOR": the line under a map while a car is held. */
/**
 * Live, before the first car positions: F1's live timing only sends what happens from the moment
 * GrandVisor joins, and F1 publishes the earlier part once the session is over.
 */
internal fun noPositionsLine(timing: SessionTiming, now: Long): String? {
    if (timing.archivePartial && timing.firstTrackUtc != null &&
        (now < timing.firstTrackUtc || now > requireNotNull(timing.lastTrackUtc))) {
        return "Loading driver positions for this replay point…"
    }
    if (!timing.beforePositions(now)) return null
    val minutes = ((timing.positionsFromUtc!! - now) / 60_000L).coerceAtLeast(1)
    return "No car positions for the next $minutes min, until GrandVisor joined live timing"
}

internal fun pitStopLine(timing: SessionTiming, stop: PitStopNow): String {
    fun tla(number: String) = timing.drivers[number]?.tla ?: number
    return "If ${tla(stop.number)} stops now" + (stop.outBehind?.let { (n, ms) -> ", out %.1f s behind %s".format(ms / 1000f, tla(n)) } ?: "")
}

private const val PIT_STEPS = 48
internal val PIT_PURPLE = Color(0xFF7A3E9D)
