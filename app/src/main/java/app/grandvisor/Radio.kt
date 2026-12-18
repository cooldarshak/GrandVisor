package app.grandvisor

import app.grandvisor.scene.BakedUnknownLayer
import app.grandvisor.scene.bakedVisual


import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlin.math.roundToInt

/** Short and wide, to sit in the strip of space under or between the feeds: two clips tall. */
private val PANEL_MAX_WIDTH = 560.dp
private val ROW_HEIGHT = 50.dp
private val HEADER_HEIGHT = 36.dp
private val PANEL_MAX_HEIGHT = HEADER_HEIGHT + ROW_HEIGHT * 2 + 4.dp
/** The smallest the panel can be made: its title and one clip, and narrow enough to tuck aside. */
private val PANEL_MIN_WIDTH = 220.dp
private val PANEL_MIN_HEIGHT = HEADER_HEIGHT + ROW_HEIGHT + 4.dp
/** Edges this close to another edge (the screen's, a feed's, the hinge) pull onto it, as feeds do. */
private val SNAP = 12.dp

/**
 * The edges the panel's edges pull toward: the screen's, the feeds' (where they are on screen,
 * shrunk under the controls by [feedScale]) and the hinge in laptop mode.
 */
private fun snapLines(app: AppState, width: Float, height: Float, feedScale: Float): Pair<List<Float>, List<Float>> {
    val feeds = app.tiles.map { t ->
        onScreen(androidx.compose.ui.geometry.Rect(t.x, t.y, t.x + t.w, t.y + t.h), width, height, feedScale)
    }.filter { it.left < width && it.right > 0f }
    val xs = listOf(0f, width) + feeds.flatMap { listOf(it.left, it.right) }
    val ys = listOf(0f, height) + feeds.flatMap { listOf(it.top, it.bottom) } +
        (app.hinge?.takeIf { app.laptopActive }?.toList() ?: emptyList())
    return xs to ys
}

/** How far to move so the nearest of [edges] lands on a line within [reach]; 0 if none is close. */
private fun pull(edges: List<Float>, lines: List<Float>, reach: Float): Float {
    var best = 0f
    var bestDistance = reach
    for (e in edges) for (l in lines) {
        val d = l - e
        if (kotlin.math.abs(d) <= bestDistance) {
            bestDistance = kotlin.math.abs(d)
            best = d
        }
    }
    return best
}
/** A clip this new (by the picture's clock) flashes once as it arrives. */
private const val FRESH_MS = 3_000L

/**
 * Team radio as it comes in, newest at the top. Each clip is marked with the lap the driver was on. Follows
 * the picture like the map does, so nothing shows before it's happened on screen. Tap a clip to
 * hear it over the feeds; drag the title to move the panel and the corner to resize it. With
 * Snap on (Layout), its edges pull onto the screen's, the feeds' and the hinge, as the feeds do.
 */
@Composable
fun RadioPanel(app: AppState, timing: SessionTiming, width: Float, height: Float, feedScale: Float) {
    // Twice a second is plenty for a list.
    var now by remember(timing.radioBase) { mutableLongStateOf(0L) }
    val sharedClock = LocalHudMediaClock.current
    LaunchedEffect(timing.radioBase, sharedClock, app.playing, app.mapOffsetMs) {
        if (!app.playing && sharedClock != null) {
            // Frozen replay: only a seek, offset or source change requires another clock reading.
            androidx.compose.runtime.snapshotFlow { sharedClock.metadata.longValue }.collect { now = it }
        } else while (true) {
            now = sharedClock?.metadata?.longValue ?: app.mapTimeMs() ?: 0L
            delay(500)
        }
    }
    // Transcribe while the panel is up.
    LaunchedEffect(timing.radioBase, app.radioTranscriptionEnabled) {
        if (app.radioTranscriptionEnabled) app.transcribeRadio(timing.radioBase)
    }
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) app.retryTranscripts() }
    val heard by remember(timing.radio) {
        derivedStateOf { RadioUiPolicy.heardCount(timing.radio, now) { it.utc } }
    }
    val list = androidx.compose.runtime.key(timing.radioBase) { androidx.compose.foundation.lazy.rememberLazyListState() }
    // Indexed access into timing-owned history. Preserve a user's older-list scroll position.
    var followLatest by remember(timing.radioBase) { mutableStateOf(true) }
    LaunchedEffect(list, timing.radioBase) {
        var wasScrolling = false
        androidx.compose.runtime.snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && wasScrolling) followLatest =
                list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
            wasScrolling = scrolling
        }
    }
    LaunchedEffect(timing.radioBase, heard, app.radioAutoScroll, followLatest) {
        if (app.radioAutoScroll && followLatest && heard > 0 && !list.isScrollInProgress) list.scrollToItem(0)
    }

    val dock = app.radioDockArea
    val density = LocalDensity.current
    val floatingMaxHeight = with(density) { (height * 0.85f).toDp() }.coerceAtLeast(PANEL_MIN_HEIGHT)
    val dockWidth = dock?.let { with(density) { it.w.toDp() } }
    val dockHeight = dock?.let { with(density) { it.h.toDp() } }
    FloatingPanel(app, if (dock != null) app.radioDockSpot else app.radioSpot, "Team radio",
        "Hide team radio", app::toggleRadio, width, height, feedScale, Modifier.helpAnchor(app, "radio"),
        maxWidth = dockWidth ?: PANEL_MAX_WIDTH, maxHeight = dockHeight ?: floatingMaxHeight,
        minWidth = dockWidth ?: PANEL_MIN_WIDTH, minHeight = dockHeight ?: PANEL_MIN_HEIGHT,
        initialHeight = dockHeight ?: PANEL_MAX_HEIGHT, bounds = dock, locked = dock != null,
        headerAction = {
            PlayerHint(if (app.radioDocked) "Float the radio over the video" else "Dock radio in its own resizable panel") { hint ->
                Text(if (app.radioDocked) "Float" else "Dock", style = Type.caption.copy(color = Ink.primary),
                    modifier = Modifier.then(hint).pressable { app.chooseRadioDock(!app.radioDocked) }
                        .padding(horizontal = 8.dp, vertical = 8.dp))
            }
        }) {
        if (app.radioTranscriptionAvailable && !app.radioTranscriptionEnabled) {
            Text("Enable automatic transcription in Team radio settings. The Android service may use the microphone if it cannot read file audio, or process audio online.",
                style = Type.caption, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
        }
        app.transcriptBlocked?.let { note ->
            Text(
                "$note Tap to allow.",
                style = Type.caption,
                modifier = Modifier
                    .pressable { ask.launch(android.Manifest.permission.RECORD_AUDIO) }
                    .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        if (heard == 0) {
            Text(
                if (timing.radio.isEmpty()) "No radio in this session yet." else "Radio shows up here as it happens.",
                style = Type.footnote,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            )
            return@FloatingPanel
        }
        LazyColumn(Modifier.padding(bottom = 4.dp), state = list) {
            items(count = heard, key = { timing.radio[RadioUiPolicy.newestIndex(heard, it)].path }, contentType = { dock != null }) { index ->
                val clip = timing.radio[RadioUiPolicy.newestIndex(heard, index)]
                val fresh by remember(clip) { derivedStateOf { now - clip.utc < FRESH_MS } }
                RadioRow(app, timing, clip, fresh = fresh, docked = dock != null)
            }
        }
    }
}

@Composable
private fun RadioRow(app: AppState, timing: SessionTiming, clip: RadioClip, fresh: Boolean, docked: Boolean) {
    val driver = timing.drivers[clip.number]
    val playing = app.radioPlaying?.path == clip.path
    val lap = timing.laps[clip.number]?.lapAt(clip.utc)
    val text = app.radioTranscriptValue(timing.radioBase, clip.path)
    val transcript = app.radioTranscriptText(timing.radioBase, clip.path)
    // A stable tint indicates recent clips, with no per-row animation object or coroutine.
    if (docked) {
            Column(Modifier.fillMaxWidth().pressable(scaleTo = 1f) { app.playRadio(clip) }
                .background(Ink.surface.copy(alpha = if (playing) 0.9f else 0.5f))
                .padding(horizontal = 10.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(4.dp, 18.dp).background(driver?.color?.let { Color(it) } ?: Ink.secondary))
                    Spacer(Modifier.width(6.dp))
                    Text(driver?.tla ?: clip.number, style = Type.subhead.copy(color = Ink.primary, fontWeight = FontWeight.SemiBold))
                    Spacer(Modifier.width(8.dp))
                    Text(lap?.let { "Lap $it" } ?: "", style = Type.caption, modifier = Modifier.weight(1f))
                    Icon(if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        if (playing) "Stop" else "Play", tint = Ink.primary, modifier = Modifier.size(18.dp))
                }
                Text(transcript, style = Type.footnote.copy(color = Ink.primary), modifier = Modifier.padding(top = 4.dp))
            }
        return
    }
    // Multiline floating transcript: who and when on the left, speech beside it.
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_HEIGHT)
            .pressable(scaleTo = 0.99f) { app.playRadio(clip) }
            .background(Color.White.copy(alpha = if (playing) 0.1f else if (fresh) 0.10f else 0f))
            .padding(start = 16.dp, end = 30.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(22.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(driver?.color?.let { Color(it) } ?: Color.White)
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.width(54.dp)) {
            Text(driver?.tla ?: clip.number, style = Type.subhead.copy(color = Ink.primary))
            Text(lap?.let { "Lap $it" } ?: "", style = Type.caption)
        }
        Text(
            transcript,
            style = Type.footnote.copy(color = if (text != null) Ink.primary else Ink.secondary),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp),
        )
        Icon(
            if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            if (playing) "Stop" else "Play",
            tint = Ink.primary,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * A panel over the feeds that stays where it's put: first in the biggest space the feeds leave,
 * then wherever its title is dragged, at whatever size its corner is dragged to. With Snap on
 * (Layout), its edges pull onto the screen's, the feeds' and the hinge, as the feeds do.
 */
@Composable
internal fun FloatingPanel(
    app: AppState,
    spot: FloatingSpot,
    title: String,
    closeLabel: String,
    onClose: () -> Unit,
    width: Float,
    height: Float,
    feedScale: Float,
    modifier: Modifier = Modifier,
    /** Its size until it's resized by hand. */
    maxWidth: androidx.compose.ui.unit.Dp = PANEL_MAX_WIDTH,
    maxHeight: androidx.compose.ui.unit.Dp = PANEL_MAX_HEIGHT,
    minWidth: androidx.compose.ui.unit.Dp = PANEL_MIN_WIDTH,
    minHeight: androidx.compose.ui.unit.Dp = PANEL_MIN_HEIGHT,
    initialHeight: androidx.compose.ui.unit.Dp = maxHeight,
    headerAction: @Composable () -> Unit = {},
    /** Optional reserved area that contains the complete panel and its resize gestures. */
    bounds: Area? = null,
    /** The tower uses edit handles over the table. */
    tower: Boolean = false,
    /** Opacity of the complete panel, including its contents. */
    opacity: Float = 1f,
    /** When locked, its header and resize grip no longer change the panel's place or size. */
    locked: Boolean = false,
    /** Called after a user finishes resizing, so any reserved feed space can be recalculated. */
    onResizeFinished: () -> Unit = {},
    /** Independent tower host paints the exact backdrop and group alpha itself. */
    contentOwnsBackdrop:Boolean=false,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val panelWidth = with(density) {
        minOf(maxWidth, bounds?.let { it.w.toDp() } ?: (width.toDp() - 32.dp)).coerceAtLeast(1.dp)
    }
    val panelHeight = with(density) { minOf(maxHeight, bounds?.let { it.h.toDp() } ?: height.toDp()).coerceAtLeast(1.dp) }
    val defaultPanelHeight = minOf(initialHeight, panelHeight).coerceAtLeast(1.dp)
    val defaultPanelWidth = if (tower) minOf(AppState.TOWER_DEFAULT_WIDTH_DP.dp, panelWidth) else panelWidth
    val effectiveMinWidth = minWidth.coerceAtMost(panelWidth)
    val effectiveMinHeight = minHeight.coerceAtMost(panelHeight)
    if (spot.x < 0f) {
        with(density) {
            val w = defaultPanelWidth.toPx()
            val h = defaultPanelHeight.toPx()
            val saved = spot.saved(width, height)
            if (saved != null && saved.size >= 4 && saved[2] > 0f && saved[3] > 0f) {
                spot.w = saved[2] * width
                spot.h = saved[3] * height
            }
            val gap = if (saved == null && bounds == null) Layouts.largestFree(app.tileSlots(), width, height)?.takeIf { it.h >= h } else null
            when {
                saved != null -> {
                    spot.x = saved[0] * width
                    spot.y = saved[1] * height
                }
                bounds != null -> {
                    spot.x = bounds.x + (bounds.w - w).coerceAtLeast(0f) / 2f
                    spot.y = bounds.y + (bounds.h - h).coerceAtLeast(0f) / 2f
                }
                gap != null -> {
                    spot.x = gap.x + (gap.w - w).coerceAtLeast(0f) / 2
                    spot.y = gap.y + (gap.h - h) / 2
                }
                else -> {
                    spot.x = (width - w) / 2
                    spot.y = height - h - 120.dp.toPx()
                }
            }
        }
    }
    val shownWidth = if (spot.w > 0f) with(density) {
        spot.w.toDp().coerceIn(effectiveMinWidth, panelWidth)
    } else defaultPanelWidth
    val shownHeight = if (spot.h > 0f) with(density) {
        spot.h.toDp().coerceIn(effectiveMinHeight, panelHeight)
    } else defaultPanelHeight
    val shownWidthPx = with(density) { shownWidth.toPx() }
    val shownHeightPx = with(density) { shownHeight.toPx() }
    if (spot === app.towerSpot) androidx.compose.runtime.SideEffect {
        app.reportCastTowerBounds(spot.x, spot.y, shownWidthPx, shownHeightPx)
    }
    if (tower || spot.w > 0f) spot.w = shownWidthPx
    if (tower || spot.h > 0f) spot.h = shownHeightPx
    val minX = bounds?.x ?: 0f
    val minY = bounds?.y ?: 0f
    spot.x = spot.x.coerceIn(minX, (bounds?.let { it.x + it.w - shownWidthPx } ?: (width - shownWidthPx)).coerceAtLeast(minX))
    spot.y = spot.y.coerceIn(minY, (bounds?.let { it.y + it.h - shownHeightPx } ?: (height - shownHeightPx)).coerceAtLeast(minY))
    val minWidthPx = with(density) { effectiveMinWidth.toPx() }
    // Where the finger has taken the panel (or its corner) since the gesture began, before
    // snapping: snapping works from this, so an edge can be pulled back off a line.
    var rawX by remember { mutableFloatStateOf(0f) }
    var rawY by remember { mutableFloatStateOf(0f) }
    var rawW by remember { mutableFloatStateOf(0f) }
    var rawH by remember { mutableFloatStateOf(0f) }
    var boxW by remember { mutableFloatStateOf(0f) }
    var boxH by remember { mutableFloatStateOf(0f) }
    // Tower backdrop is static, with exact size, position, clipping and
    // group opacity. Its content has independent owners. Editing handles
    // still retain their original animation/interaction and fail closed.
    val ownedTower=if(tower)Modifier.bakedVisual("tower-panel",
        listOf(spot.x,spot.y,shownWidthPx,shownHeightPx,opacity,locked,app.arranging,
            density.density,density.fontScale,Color.Black.copy(alpha=0.72f),16f))else Modifier
    Box(
        Modifier
            .offset { IntOffset(spot.x.roundToInt(), spot.y.roundToInt()) }
            .then(modifier)
            .then(if (!contentOwnsBackdrop && opacity < 1f) Modifier.graphicsLayer { alpha = opacity.coerceIn(0f, 1f) } else Modifier)
            .onSizeChanged { boxW = it.width.toFloat(); boxH = it.height.toFloat() }
            .then(ownedTower)
    ) {
        Column(
            Modifier
                .width(shownWidth)
                .height(shownHeight)
                .then(if(contentOwnsBackdrop)Modifier else Modifier.clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.72f)))
        ) {
            if (!tower) Row(
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (locked) Modifier else Modifier.pointerInput(width, height, feedScale, bounds) {
                            detectDragGestures(
                                onDragStart = { rawX = spot.x; rawY = spot.y },
                                onDragEnd = { spot.store(width, height) },
                            ) { change, drag ->
                                change.consume()
                                rawX += drag.x
                                rawY += drag.y
                                var x = rawX
                                var y = rawY
                                if (app.snapMode) {
                                    val (xs, ys) = snapLines(app, width, height, feedScale)
                                    x += pull(listOf(x, x + boxW), xs, SNAP.toPx())
                                    y += pull(listOf(y, y + boxH), ys, SNAP.toPx())
                                }
                                val minX = bounds?.x ?: 0f
                                val minY = bounds?.y ?: 0f
                                val maxX = bounds?.let { it.x + it.w - boxW } ?: (width - boxW)
                                val maxY = bounds?.let { it.y + it.h - boxH } ?: (height - boxH)
                                spot.x = x.coerceIn(minX, maxX.coerceAtLeast(minX))
                                spot.y = y.coerceIn(minY, maxY.coerceAtLeast(minY))
                            }
                        }
                    )
                    .height(HEADER_HEIGHT)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = Type.headline, modifier = Modifier.weight(1f), maxLines = 1)
                headerAction()
                Box(
                    Modifier.size(36.dp).pressable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, closeLabel, tint = Ink.secondary, modifier = Modifier.size(16.dp))
                }
            }
            content()
        }
        // The corner grip: drag to resize, edges snapping like the feeds'.
        if (tower && !locked && app.arranging && (app.towerColumnActive || app.tvLandscapeLayout)) {
            TowerEditHandle(Modifier.align(Alignment.CenterStart), minOf(54.dp, shownWidth / 3f),
                Icons.Rounded.ZoomOutMap, "Change timing tower width",
                { Area(spot.x, spot.y, spot.w, spot.h) },
                { start, delta -> app.updateTowerWidth(start.w - delta.x) }, app::finishTowerResize)
            TowerEditHandle(Modifier.align(Alignment.BottomCenter), minOf(54.dp, shownWidth / 3f),
                Icons.Rounded.SwapVert, "Change timing tower height",
                { Area(spot.x, spot.y, spot.w, spot.h) },
                { start, delta -> app.updateTowerHeight(start.h + delta.y) }, app::finishTowerResize)
        } else if (tower && !locked && app.arranging) {
            val region = bounds ?: Area(0f, 0f, width, height)
            val maximumWidth = with(density) { panelWidth.toPx() }
            val maximumHeight = with(density) { panelHeight.toPx() }
            fun update(original: Area, edit: TowerEdit, delta: Offset, snap: Boolean = false) {
                val adjusted = original.adjustTower(edit, delta.x, delta.y, region,
                    minWidthPx, with(density) { effectiveMinHeight.toPx() }, maximumWidth, maximumHeight)
                val area = if (snap && app.snapMode && edit == TowerEdit.MOVE) {
                    val (xs, ys) = snapLines(app, width, height, feedScale)
                    with(density) {
                        adjusted.adjustTower(edit, pull(listOf(adjusted.x, adjusted.x + adjusted.w), xs, SNAP.toPx()),
                            pull(listOf(adjusted.y, adjusted.y + adjusted.h), ys, SNAP.toPx()), region,
                            minWidthPx, effectiveMinHeight.toPx(), maximumWidth, maximumHeight)
                    }
                } else adjusted
                app.applyTowerEdit(area)
            }
            fun current() = Area(spot.x, spot.y, spot.w, spot.h)
            val target = minOf(54.dp, shownWidth / 3f)
            TowerEditHandle(Modifier.align(Alignment.CenterStart), target, Icons.Rounded.OpenWith, "Move timing tower",
                ::current, { original, delta -> update(original, TowerEdit.MOVE, delta) },
                { update(current(), TowerEdit.MOVE, Offset.Zero, snap = true); app.finishTowerResize() })
            TowerEditHandle(Modifier.align(Alignment.BottomCenter), target, Icons.Rounded.SwapVert, "Change timing tower height",
                ::current, { original, delta -> update(original, TowerEdit.HEIGHT, delta) }, app::finishTowerResize)
            TowerEditHandle(Modifier.align(Alignment.BottomEnd), target, Icons.Rounded.ZoomOutMap, "Resize timing tower",
                ::current, { original, delta -> update(original, TowerEdit.SIZE, delta) }, app::finishTowerResize)
        }
        if (!tower && !locked && app.isTv) {
            val region = bounds ?: Area(0f, 0f, width, height)
            val maxW = with(density) { panelWidth.toPx() }
            val maxH = with(density) { panelHeight.toPx() }
            val minH = with(density) { effectiveMinHeight.toPx() }
            fun currentRadio() = Area(spot.x, spot.y, shownWidthPx, shownHeightPx)
            TowerEditHandle(Modifier.align(Alignment.BottomEnd), 48.dp, Icons.Rounded.ZoomOutMap,
                "Resize team radio", ::currentRadio,
                { start, delta -> spot.place(start.adjustTower(TowerEdit.SIZE, delta.x, delta.y, region,
                    minWidthPx, minH, maxW, maxH)) }, { spot.store(width, height); onResizeFinished() })
            TowerEditHandle(Modifier.align(Alignment.CenterStart), 48.dp, Icons.Rounded.OpenWith,
                "Move team radio", ::currentRadio,
                { start, delta -> spot.place(start.adjustTower(TowerEdit.MOVE, delta.x, delta.y, region,
                    minWidthPx, minH, maxW, maxH)) }, { spot.store(width, height) })
        } else if (!tower && !locked) Box(
            Modifier
                .align(Alignment.BottomEnd)
                .size(36.dp)
                .pointerInput(width, height, feedScale, bounds) {
                    detectDragGestures(
                        onDragStart = { rawW = boxW; rawH = boxH },
                        onDragEnd = { spot.store(width, height); onResizeFinished() },
                    ) { change, drag ->
                        change.consume()
                        rawW += drag.x
                        rawH += drag.y
                        var w = rawW
                        var h = rawH
                        if (app.snapMode) {
                            val (xs, ys) = snapLines(app, width, height, feedScale)
                            w += pull(listOf(spot.x + w), xs, SNAP.toPx())
                            h += pull(listOf(spot.y + h), ys, SNAP.toPx())
                        }
                        val availableWidth = bounds?.let { it.x + it.w - spot.x } ?: (width - spot.x)
                        val availableHeight = bounds?.let { it.y + it.h - spot.y } ?: (height - spot.y)
                        spot.w = w.coerceIn(minWidthPx, minOf(availableWidth, panelWidth.toPx()).coerceAtLeast(minWidthPx))
                        spot.h = h.coerceIn(effectiveMinHeight.toPx(), minOf(availableHeight, panelHeight.toPx()).coerceAtLeast(effectiveMinHeight.toPx()))
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
                val stroke = 1.5.dp.toPx()
                val c = Color.White.copy(alpha = 0.45f)
                drawLine(c, androidx.compose.ui.geometry.Offset(size.width, 0f), androidx.compose.ui.geometry.Offset(0f, size.height), stroke)
                drawLine(c, androidx.compose.ui.geometry.Offset(size.width, size.height / 2), androidx.compose.ui.geometry.Offset(size.width / 2, size.height), stroke)
            }
        }
    }
}


@Composable
private fun TowerEditHandle(
    modifier: Modifier,
    target: androidx.compose.ui.unit.Dp,
    icon: ImageVector,
    label: String,
    current: () -> Area,
    adjust: (Area, Offset) -> Unit,
    finish: () -> Unit,
) {
    var adjusting by remember { mutableStateOf(false) }
    val currentArea by rememberUpdatedState(current)
    val adjustArea by rememberUpdatedState(adjust)
    val finishEdit by rememberUpdatedState(finish)
    val step = with(LocalDensity.current) { 16.dp.toPx() }
    Box(
        modifier.size(target).bakedVisual("tower-edit:$label",listOf(icon,label,adjusting,target))
            .onFocusChanged {
                if (!it.isFocused && adjusting) {
                    adjusting = false
                    finishEdit()
                }
            }
            .onKeyEvent { event ->
                if (!adjusting) return@onKeyEvent false
                val delta = when (event.key) {
                    Key.DirectionLeft -> Offset(-step, 0f)
                    Key.DirectionRight -> Offset(step, 0f)
                    Key.DirectionUp -> Offset(0f, -step)
                    Key.DirectionDown -> Offset(0f, step)
                    else -> return@onKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) adjustArea(currentArea(), delta)
                true
            }
            .pointerInput(Unit) {
                var start: Area? = null
                var total = Offset.Zero
                detectDragGestures(
                    onDragStart = { start = currentArea(); total = Offset.Zero },
                    onDragEnd = { finishEdit() },
                    onDragCancel = { finishEdit() },
                ) { change, drag ->
                    change.consume()
                    total += drag
                    start?.let { adjustArea(it, total) }
                }
            }
            .pressable(scaleTo = 1f) {
                adjusting = !adjusting
                if (!adjusting) finishEdit()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                .background(if (adjusting) Color(0xFF168BFF) else Color.Black.copy(alpha = 0.86f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (adjusting) "$label, press OK to finish" else label, tint = Color.White, modifier = Modifier.size(22.dp))
        }
    }
}
