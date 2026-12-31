package app.grandvisor

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Trace
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.clickable
import app.grandvisor.scene.rememberBakedInteractionSource
import app.grandvisor.scene.bakedFeedback
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.abs

/** Rank slots can change occupants between DOWN and UP. Never send a
 * stale click to a different driver. Native key repeats do not allocate UI state. */
internal class TowerRemoteSelection {
    private var pressed:String?=null
    fun down(number:String){if(pressed==null)pressed=number}
    fun up(number:String,cancelled:Boolean):Boolean {
        val valid=!cancelled&&pressed==number
        reset()
        return valid
    }
    fun reset(){pressed=null}
}

/** Diagnostic-only stamp. It is not observed by composition/draw invalidation.
 * A change in one driver's row must not invalidate every other Canvas merely
 * to carry the tower sample's timestamp. */
internal class TowerRowDrawClock(initial:Long?){
    // All rows draw on one panel's UI thread. Share its histograms so
    // twenty drivers cannot flush forty separate reports in the same frame.
    val recordProbe = OverlayPerformanceProbe("tower-region-record")
    val replayProbe = OverlayPerformanceProbe("tower-region-replay")
    @Volatile private var stamp=initial
    fun update(value:Long?){stamp=value}
    fun read():Long?=stamp
}

/** A single draw surface and one remote focus target per driver on Android TV. */
internal fun towerStripeColor(slot: Int): Color =
    if (slot % 2 == 0) Color(0xFF202020) else Color.Black

// The worker publishes immutable text. Keep the row's focus target, click
// action and accessibility node mounted during speed and gear updates.
@Composable
private fun TowerRowSurface(
    driver: DriverInfo?, number: String, state: CardState, tyre: Tyre?, highlight: Boolean, rowHeight: Dp,
    drawProbe: OverlayPerformanceProbe?, rowOffscreen: Boolean, onVisualInteraction: (() -> Unit)?,
    sampleMediaTimeMs: Long?, drawClock: TowerRowDrawClock?, stripeSlot: Int?, widthCache: TowerTextWidthCache,
    television: Boolean, bakedOwned: Boolean, onClick: () -> Unit,
    text: androidx.compose.runtime.State<TowerRowText>?,
) {
    val visualInteraction=rememberUpdatedState(onVisualInteraction)
    val latestClick=rememberUpdatedState(onClick)
    val remote=remember{TowerRemoteSelection()}
    val remoteKeys = remember(television, number) {
        if (!television) Modifier else Modifier
            .onFocusChanged { if (!it.isFocused) remote.reset() }
            .onPreviewKeyEvent { event ->
                if (event.key != Key.DirectionCenter && event.key != Key.Enter &&
                    event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                when (event.type) {
                    KeyEventType.KeyDown -> { remote.down(number); true }
                    KeyEventType.KeyUp -> {
                        if (remote.up(number,event.nativeKeyEvent.isCanceled)) latestClick.value()
                        true
                    }
                    else -> false
                }
            }
    }
    val watch = remember(onVisualInteraction != null) {
        if (onVisualInteraction == null) Modifier else Modifier
            .onFocusChanged { if (it.isFocused) visualInteraction.value?.invoke() }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    while (awaitPointerEvent(PointerEventPass.Final).changes.any { it.pressed }) {}
                    visualInteraction.value?.invoke()
                }
            }
    }
    val summary = remember(driver?.tla, number, state.position, state.inPit, state.retired, state.stopped,
        state.lastLap?.time, state.bestLap?.time, state.ahead, state.toLeader, tyre?.compound, tyre?.laps) {
        TowerAccessibilitySummary.prepare(driver?.tla ?: number, state, tyre)
    }
    // Gear/speed and short sector snapshots can change many times without altering
    // the action or spoken text. Don't invalidate TalkBack/content capture for each one.
    val accessibility = remember(summary) { Modifier.semantics { contentDescription = summary } }
    val role = if (bakedOwned) remember(number) { "tower-row:$number" } else null
    val interaction = if (bakedOwned) rememberBakedInteractionSource(role) else null
    val click = remember(number, interaction) {
        if (interaction == null) Modifier.clickable { latestClick.value() }
        else Modifier.clickable(interactionSource = interaction, indication = null) { latestClick.value() }
    }
    // Keep the same semantic, focus and clickable node when the raw plane
    // gives way to Compose, including during the first DOWN event.
    val focusControls = Modifier.fillMaxWidth().height(rowHeight).then(watch).then(remoteKeys).tvFocusRing().then(click)
    val feedback = if (role != null) focusControls.bakedFeedback(remember(role) { "$role:feedback" }, interaction)
        else focusControls
    // Use the existing clipped focus target as the drawing surface. Keeping
    // the draw modifier after the feedback preserves its painter order.
    val drawing = if (text == null) Modifier else towerRowDrawing(driver, number, state, tyre,
        highlight, drawProbe, rowOffscreen, sampleMediaTimeMs, drawClock, stripeSlot, widthCache,
        television, bakedOwned, text)
    Box(feedback.then(accessibility).clipToBounds().then(drawing))
}

@Composable
internal fun TvTowerRow(
    driver: DriverInfo?, number: String, state: CardState, tyre: Tyre?, kmh: Int?, gear: Int?,
    speedUnit: String, highlight: Boolean, rowHeight: Dp,
    drawProbe: OverlayPerformanceProbe? = null, normalizedSectors: List<SectorCell?>? = null,
    renderContent: Boolean = true, rowOffscreen: Boolean = true, onVisualInteraction:(()->Unit)?=null, sampleMediaTimeMs:Long?=null, showPitInLast:Boolean=true, preparedText:TowerRowText?=null, drawClock:TowerRowDrawClock?=null, stripeSlot: Int? = null,
    widthCache: TowerTextWidthCache, television: Boolean, bakedOwned: Boolean,
    onClick: () -> Unit,
) {
    val text = when {
        !renderContent -> null
        preparedText != null -> {
            // The tower worker reuses the same instance for equal visible rows.
            remember { mutableStateOf(preparedText, referentialEqualityPolicy()) }.apply {
                value = preparedText
            }
        }
        else -> {
            val sectorsForDraw = normalizedSectors ?: remember(state.sectors, state.lapSectors) {
                List(3, state::towerSector)
            }
            val content = remember(number, driver?.tla, state.position, state.positionChange, state.retired, state.stopped,
                state.inPit, state.lastLap?.time, state.bestLap?.time, state.ahead, state.toLeader,
                kmh, gear, speedUnit, sectorsForDraw, showPitInLast) {
                Trace.beginSection("PitwallTowerTextPrepare")
                try { TowerRowText.prepare(driver?.tla ?: number, state, kmh, gear, speedUnit, sectorsForDraw, showPitInLast) }
                finally { Trace.endSection() }
            }
            rememberUpdatedState(content)
        }
    }
    TowerRowSurface(driver, number, state, tyre, highlight, rowHeight, drawProbe, rowOffscreen,
        onVisualInteraction, sampleMediaTimeMs, drawClock, stripeSlot, widthCache, television, bakedOwned,
        onClick, text)
}

@Composable
private fun towerRowDrawing(
    driver: DriverInfo?, number: String, state: CardState, tyre: Tyre?, highlight: Boolean,
    drawProbe: OverlayPerformanceProbe?, rowOffscreen: Boolean, sampleMediaTimeMs: Long?,
    drawClock: TowerRowDrawClock?, stripeSlot: Int?, widthCache: TowerTextWidthCache,
    television: Boolean, bakedOwned: Boolean, text: androidx.compose.runtime.State<TowerRowText>,
): Modifier {
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    // Speed/gear changes invalidate only two labels on the retained row,
    // including when the row is hosted by the embedded HWUI tower.
    val fullRedraw = LocalPlanIHudOptions.current.fullTowerRedraw
    val split = OverlayAtlasExperiment.splitTowerCommands ||
        retainTowerFieldCommands(television, rowOffscreen, bakedOwned, fullRedraw)
    val retained = remember(number, split) { RetainedTowerRowLayers(split) }
    val panel = drawClock ?: remember { TowerRowDrawClock(null) }
    val recordProbe = panel.recordProbe
    val replayProbe = panel.replayProbe
    DisposableEffect(retained) { onDispose { retained.discard() } }
    val commands = remember(split) { TowerRowCommands(split) }
    // The decoder TextureView refreshes around 50 fps, but the tower state changes only
    // a few times per second. Rasterize each visible row to its own bounded hardware
    // layer so an unchanged row is composited instead of replaying dozens of drawing ops.
    // Restore Offscreen after the Build 583 ModulateAlpha experiment coincided with
    // 86.8% tower-only app deadline misses (43.5% in the Build 582 baseline) and
    // substantially longer RenderThread command flushing. Recheck on device.
    // Retain the independent snapshot-deduplication fix from Build 583.
    val planJ=LocalPlanJScene.current
    val hostedProof=LocalPlanJHostedDrawProof.current
    val layer = if (rowOffscreen) Modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen) else Modifier
    return layer.drawBehind {
        val content = text.value
        val fieldKeys = commands.keys(driver, state, content, tyre, highlight, density, fontScale)
        val traceActive = PlanIHudTrace.enabled()
        val drawSample = drawProbe?.wantsSample() == true
        val recordSample = recordProbe.wantsSample()
        val replaySample = replayProbe.wantsSample()
        val startedNs = if (drawSample || traceActive) System.nanoTime() else 0L
        stripeSlot?.let { drawRect(towerStripeColor(it)) }
        val destination = drawContext.canvas.nativeCanvas
        val pixelWidth = size.width.toInt().coerceAtLeast(1)
        val pixelHeight = size.height.toInt().coerceAtLeast(1)
        val unit = minOf(density, size.width / 361f)
        if (unit <= 0f || size.height <= 0f) return@drawBehind
        val hardware = destination.isHardwareAccelerated && !fullRedraw
        val tracing = Trace.isEnabled()
        var changedRegions = 0

        // One node spans x0..200, one x202..329 and one tyre column.
        // The base region paints the full-width highlight FIRST, preserving the
        // existing alpha, text placement and row state. Each following region
        // only contains its own column commands.
        for (slot in fieldKeys.indices) {
            val region = if (split) (slot - 3).coerceAtLeast(0) else slot
            val basePart = if (split && slot < 4) slot else -1
            val retainedRegion = retained.regions[slot]
            val recorded = if (hardware)
                retainedRegion.beginIfChanged(fieldKeys[slot], pixelWidth, pixelHeight,
                    region, unit)
            else destination
            if (recorded != null) {
                val recordingStarted = if (recordSample) System.nanoTime() else 0L
                changedRegions++
                val canvas = recorded
                val saved = canvas.save()
                if (tracing) Trace.beginSection("PitwallTowerRowRecord")
                try {
                    drawTowerRegion(canvas, paint, widthCache, region, size.width, size.height,
                        unit, fontScale, driver, state, tyre, highlight, content, basePart)
                } finally {
                    canvas.restoreToCount(saved)
                    if (hardware) retainedRegion.finish(
                        fieldKeys[slot], pixelWidth, pixelHeight
                    )
                    if (tracing) Trace.endSection()
                }
                if (recordSample) {
                    val end = System.nanoTime()
                    recordProbe.record(end - recordingStarted, 1, 1, measuredEndNs = end)
                }
            }
            if (hardware) {
                val replayStarted = if (replaySample) System.nanoTime() else 0L
                destination.drawRenderNode(retainedRegion.node)
                if (replaySample) {
                    val end = System.nanoTime()
                    replayProbe.record(end - replayStarted, 1, 0, measuredEndNs = end)
                }
            }
        }
        // On hardware, changedRegions=0 means all RenderNodes were
        // replayed with NO Kotlin text measuring or per-sector draw commands.
        val endNs = if (drawSample || traceActive) System.nanoTime() else 0L
        val elapsed = endNs - startedNs
        val mediaStamp=if(drawSample || traceActive)drawClock?.read()?:sampleMediaTimeMs else null
        if(drawSample)drawProbe?.record(elapsed, fieldKeys.size, changedRegions, mediaTimeMs=mediaStamp, measuredEndNs=endNs)
        if(destination.isHardwareAccelerated)hostedProof?.drawn("tower")
        if(planJ?.vector?.tower==PlanJProfileRegistry.TowerBackend.COMPOSE)
            planJ.activate("tower","COMPOSE",if(hardware)"retained_regions" else "direct_draw")
        if(traceActive){
            PlanIHudTrace.quality("tower-row-dirty-regions",changedRegions.toDouble())
            PlanIHudTrace.quality("tower-row-idle-replay",if(changedRegions==0)1.0 else 0.0)
            if(changedRegions>0)PlanIHudTrace.record("tower-dirty-row",elapsed,fieldKeys.size,changedRegions,mediaStamp)
        }
    }
}

/** Immutable text work shared by the drawing and accessibility passes. */
internal data class TowerRowText(
    val name: String, val lastLap: String, val bestLap: String, val position: String,
    val interval: String, val leader: String, val gearText: String, val speed: String,
    val sectors: List<SectorCell?>,
    val positionChange:Int?=null,
) {
    companion object {
        fun prepare(name: String, state: CardState, kmh: Int?, gear: Int?, speedUnit: String,
            normalizedSectors: List<SectorCell?>? = null, showPitInLast:Boolean=true): TowerRowText {
            val lastLap = TowerTimedLapPolicy.display(state,showPitInLast)
            val bestLap = state.bestLap?.time?.ifBlank { "–" } ?: "–"
            val position = state.position?.toString() ?: "–"
            val interval = state.ahead ?: "–"
            val leader = state.toLeader ?: "–"
            val gearText = gear?.let { if (it == 0) "N" else it.toString() } ?: "–"
            val speed = kmh?.let { speedIn(it, speedUnit).toString() } ?: "–"
            val sectors = normalizedSectors ?: (0..2).map(state::towerSector)
            // The live TalkBack summary is prepared separately from stable row fields.
            return TowerRowText(name, lastLap, bestLap, position, interval, leader, gearText, speed, sectors,state.positionChange.takeIf{showPitInLast})
        }
    }
}

/** One bounded preparation per visible driver. Recreated timing snapshots
 * and running-lap milliseconds do not change the actual tower text. */
internal class TowerVisibleTextCache(private val maxRows: Int = 32, private val showPitInLast:Boolean=true) {
    init { require(maxRows > 0) }
    private data class Input(val name: String, val position: Int?, val positionChange:Int?, val retired: Boolean,
        val stopped: Boolean, val inPit: Boolean, val lastLap: String?, val bestLap: String?,
        val ahead: String?, val leader: String?, val kmh: Int?, val gear: Int?, val speedUnit: String,
        val normalized: List<SectorCell?>?, val current: List<SectorCell?>?, val previous: List<SectorCell?>?)
    private data class Prepared(val input: Input, val text: TowerRowText)
    private val rows = LinkedHashMap<String, Prepared>(32, .75f, true)
    private val visible = HashSet<String>(32)
    fun beginFrame() { visible.clear() }
    fun endFrame() { rows.keys.retainAll(visible) }
    fun prepare(number: String, name: String, state: CardState, kmh: Int?, gear: Int?,
        speedUnit: String, normalized: List<SectorCell?>?): TowerRowText {
        visible.add(number)
        val previous = rows[number]
        val old = previous?.input
        val positionChange=state.positionChange.takeIf{showPitInLast}
        val current=if(normalized==null)state.sectors else null
        val previousSectors=if(normalized==null)state.lapSectors else null
        // The common unchanged-row path allocates no new Input/Prepared or
        // formatted strings; compare the exact existing visual dependencies.
        if(old!=null && old.name==name && old.position==state.position &&
            old.positionChange==positionChange && old.retired==state.retired &&
            old.stopped==state.stopped && old.inPit==state.inPit &&
            old.lastLap==state.lastLap?.time && old.bestLap==state.bestLap?.time &&
            old.ahead==state.ahead && old.leader==state.toLeader && old.kmh==kmh &&
            old.gear==gear && old.speedUnit==speedUnit && old.normalized==normalized &&
            old.current==current && old.previous==previousSectors)
            return checkNotNull(previous).text
        val input = Input(name,state.position,positionChange,state.retired,state.stopped,state.inPit,
            state.lastLap?.time,state.bestLap?.time,state.ahead,state.toLeader,kmh,gear,
            speedUnit,normalized,current,previousSectors)
        val text = if (previous == null || old == null) {
            TowerRowText.prepare(name, state, kmh, gear, speedUnit, normalized, showPitInLast)
        } else {
            val prior = previous.text
            val lap = if (old.lastLap == input.lastLap && old.retired == input.retired &&
                old.stopped == input.stopped && old.inPit == input.inPit) prior.lastLap else TowerTimedLapPolicy.display(state, showPitInLast)
            val position = if (old.position == input.position) prior.position else input.position?.toString() ?: "–"
            val gearText = if (old.gear == gear) prior.gearText else gear?.let { if (it == 0) "N" else it.toString() } ?: "–"
            val speed = if (old.kmh == kmh && old.speedUnit == speedUnit) prior.speed
                else kmh?.let { speedIn(it, speedUnit).toString() } ?: "–"
            val sectors = normalized ?: if (old.normalized == null && old.current == input.current &&
                old.previous == input.previous) prior.sectors else (0..2).map(state::towerSector)
            TowerRowText(name, lap, input.bestLap?.ifBlank { "–" } ?: "–", position,
                input.ahead ?: "–", input.leader ?: "–", gearText, speed, sectors, input.positionChange)
        }
        val published = previous?.text?.takeIf { it == text } ?: text
        rows[number] = Prepared(input, published)
        while (rows.size > maxRows) {
            val iterator = rows.entries.iterator(); iterator.next(); iterator.remove()
        }
        return published
    }
}

/** One painter for the control and both panel-level candidates. */
private fun drawTowerRegion(canvas: android.graphics.Canvas, paint: Paint, widthCache: TowerTextWidthCache,
    region: Int, pixelWidth: Float, pixelHeight: Float, unit: Float, fontScale: Float,
    driver: DriverInfo?, state: CardState, tyre: Tyre?, highlight: Boolean, content: TowerRowText,
    basePart:Int=-1) {
    val (name, lastLap, bestLap, position, interval, leader, gearText, speed, sectors) = content
    val rowVisualHeight = pixelHeight / unit
    val mid = rowVisualHeight / 2f
    val upper = rowVisualHeight * .29f
    val lower = rowVisualHeight * .75f
    val radius = minOf(7f, rowVisualHeight * .21f)
    val secondary = Ink.secondary
    canvas.scale(unit, unit)

    fun label(
        text: String, x: Float, y: Float, fontSize: Float, width: Float,
        color: Color = Color.White, bold: Boolean = false,
        centered: Boolean = false
    ) {
        paint.color = color.toArgb()
        paint.style = Paint.Style.FILL
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.textSize = minOf(fontSize * fontScale, rowVisualHeight * .61f)
        paint.textAlign = if (centered) Paint.Align.CENTER else Paint.Align.LEFT
        paint.textScaleX = 1f
        val measured = widthCache.width(text, paint.textSize, bold) {
            paint.measureText(text)
        }
        if (measured > width) paint.textScaleX = width / measured
        val baseline = widthCache.baseline(paint.textSize, bold, paint.textScaleX) {
            (paint.ascent() + paint.descent()) / 2f
        }
        val start = PlanA2ActivationEvidence.boundaryStart()
        canvas.drawText(text, x, y - baseline, paint)
        if (start != 0L) {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_TEXT_DRAW_NS, System.nanoTime()-start)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_TEXT_DRAW_CALLS)
        }
    }
    fun ring(x: Float, y: Float, r: Float, color: Color) {
        paint.color = color.toArgb()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.3f
        canvas.drawCircle(x, y, r, paint)
        paint.style = Paint.Style.FILL
    }

    when (region) {
        0 -> {
            if ((basePart==-1 || basePart==0) && (highlight || state.retired)) {
                paint.color = Color.White.copy(
                    alpha = if (highlight) .12f else .025f
                ).toArgb()
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(
                    0f, 0f, pixelWidth / unit,
                    rowVisualHeight, 3f, 3f, paint
                )
            }
            if(basePart==-1 || basePart==1) {
            val delta = content.positionChange ?: 0
            label(position, 9f, if (delta == 0) mid else upper,
                12f, 18f, bold = true, centered = true)
            if (delta != 0) {
                label((if (delta > 0) "▲" else "▼") + abs(delta),
                    9f, lower, 6f, 18f,
                    if (delta > 0) Color(0xFF30D158) else Ink.live,
                    centered = true)
            }
            val badge = minOf(11.5f, mid - 1f).coerceAtLeast(0f)
            paint.color = driver?.color ?: Color.DarkGray.toArgb()
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(
                22f, mid - badge, 64f, mid + badge, 3f, 3f, paint
            )
            label(name, 43f, mid, 10f, 40f, bold = true, centered = true)
            }
            if(basePart==-1 || basePart==2) {
            ring(79f, upper, radius, Color(0xFF28A8F8))
            label(gearText, 79f, upper, 8f, radius * 2,
                bold = true, centered = true)
            label(speed, 79f, lower, 8f, 29f, secondary, centered = true)
            }
            if(basePart==-1 || basePart==3) {
            label("LAST", 96f, upper, 6f, 18f, secondary)
            label("BEST", 96f, lower, 6f, 18f, secondary)
            label(lastLap, 115f, upper, 9f, 40f,
                if (lastLap=="PIT") Ink.live else lapColor(state.lastLap?.pace),
                bold = true)
            label(bestLap, 115f, lower, 9f, 40f, lapColor(state.bestLap?.pace))
            label("INT", 158f, upper, 6f, 13f, secondary)
            label("LDR", 158f, lower, 6f, 13f, secondary)
            label(interval, 172f, upper, 8f, 29f)
            label(leader, 172f, lower, 8f, 29f, secondary)
            }
        }
        1 -> {
            sectors.forEachIndexed { index, sector ->
                val left = 202f + index * 43f
                val values = sector?.segments.orEmpty()
                val count = if (values.isEmpty()) 5 else values.size
                val step = 42f / count
                val gap = minOf(step / 2f, 1f)
                val halfBar = minOf(3f, upper * .7f)
                repeat(count) { i ->
                    paint.color = segmentColor(
                        values.getOrNull(i) ?: 0
                    ).toArgb()
                    paint.style = Paint.Style.FILL
                    canvas.drawRect(
                        left + i * step, upper - halfBar,
                        left + (i + 1) * step - gap,
                        upper + halfBar, paint
                    )
                }
                label(
                    sector?.time?.ifBlank { "–" } ?: "–",
                    left + 21f, lower, 8f, 41f,
                    lapColor(sector?.pace), centered = true
                )
            }
        }
        2 -> {
            if (tyre == null) {
                label("–", 346f, mid, 9f, 29f, secondary,
                    centered = true)
            } else {
                val colour = TYRE_COLORS[tyre.compound] ?: secondary
                ring(346f, upper, radius, colour)
                label(tyre.compound.take(1), 346f, upper,
                    8f, radius * 2, colour, bold = true,
                    centered = true)
                label(tyre.laps.toString(), 346f, lower,
                    7f, 29f, secondary, centered = true)
            }
        }
    }
}

/** Ordinary base rows draw no full-width background. Keep a one-column guard
 * beyond the final 201dp text cell; selected/retired rows still cover the full width. */
internal fun towerSpriteBaseRight(width: Int, unit: Float, highlight: Boolean, retired: Boolean): Int =
    if (highlight || retired) width else ceil(203f * unit).toInt().coerceIn(0, width)

/** Bounded immutable visual regions for one visible tower panel, not one GL worker per driver. */
internal class TowerSpriteCache(private val density: Density, private val direction: LayoutDirection,
    private val fine:Boolean=OverlayAtlasExperiment.fineTower, private val showPitInLast:Boolean=true) {
    private data class Key(val visual: Any, val region: Int, val width: Int, val height: Int, val left: Int, val right: Int)
    private val assets = LinkedHashMap<Key, OverlaySpriteAsset>(128, .75f, true)
    // Reuse only the immutable placements of still-resident assets. Replay
    // touches the original LRU keys so a steady row cannot starve dirty rows.
    private data class Row(
        val text: TowerRowText,
        val visual: TowerRegionVisualKeys,
        val width: Int,
        val height: Int,
        val top: Int,
        val keys: List<Key>,
        val placements: List<OverlaySpritePlacement>,
    )
    private val rows = LinkedHashMap<String, Row>(32, .75f, true)
    private var eviction=0L
    private var bytes = 0L
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Share the same bounded working set as the Compose panel. At a
    // full grid, 96 widths evicted the first rows before the next frame.
    private val widthCache = TowerTextWidthCache(capacity = 512)
    private val textCache = TowerVisibleTextCache(showPitInLast=showPitInLast)
    private var stripeWidth = 0
    private var stripeHeight = 0
    // Only the common single-slice case is retained. Cache by display slot,
    // so a driver changing position does not move the stripe with the car.
    private val stripes = arrayOfNulls<OverlaySpritePlacement>(32)
    private val stripeAssets = mutableMapOf<Pair<Int, Int>, OverlaySpriteAsset>()

    private fun appendStripe(out: MutableList<OverlaySpritePlacement>, width: Int, height: Int, top: Int, slot: Int) {
        if (stripeWidth!=width || stripeHeight!=height) {
            stripeWidth=width
            stripeHeight=height
            stripeAssets.clear()
            stripes.fill(null)
        }
        val single=slot in stripes.indices && width<=1024
        if (single) stripes[slot]?.takeIf { it.y==top.toFloat() }?.let {
            out.add(it)
            return
        }
        val parity = slot % 2
        var left = 0
        while (left < width) {
            val slice = minOf(width - left, 1024)
            val asset = stripeAssets.getOrPut(slice to parity) {
                OverlaySpriteAsset(slice, height, density, direction) { drawRect(towerStripeColor(parity)) }
                    .also { it.markTowerRegion(0) }
            }
            // Native and legacy renderers can treat a stripe as a translated
            // shared asset during scrolling, just like the row text.
            val placement=OverlaySpritePlacement(asset, left.toFloat(), top.toFloat())
            if (single) stripes[slot]=placement
            out += placement
            left += slice
        }
    }
    fun beginFrame() = textCache.beginFrame()
    fun endFrame() = textCache.endFrame()

    fun append(out: MutableList<OverlaySpritePlacement>, width: Int, height: Int, top: Int,
        driver: DriverInfo?, number: String, state: CardState, tyre: Tyre?, kmh: Int?, gear: Int?,
        speedUnit: String, highlight: Boolean, normalizedSectors: List<SectorCell?>?, preparedText:TowerRowText?=null,
        stripeSlot: Int? = null) {
        if (width <= 0 || height <= 0) return
        if (stripeSlot != null && height <= 1024) appendStripe(out, width, height, top, stripeSlot)
        val unit = minOf(density.density, width / 361f)
        val towerFontScale = density.fontScale
        if (unit <= 0f) return
        val tracing=PlanIHudTrace.enabled()
        val startedNs=if(tracing)System.nanoTime() else 0L
        var newAssets=0; var assetsUsed=0
        val content = preparedText ?: textCache.prepare(number, driver?.tla ?: number, state, kmh, gear, speedUnit, normalizedSectors)
        val prior = rows[number]
        val sameTextAndStyle = prior != null && prior.text === content &&
            prior.visual.matchesStyle(driver, state, tyre, highlight, density.density, towerFontScale)
        val keys = if (sameTextAndStyle) {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_VISUAL_KEYS_REUSED)
            checkNotNull(prior).visual
        } else {
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_VISUAL_KEYS_BUILT)
            towerRegionVisualKeys(driver, state, content, tyre, highlight, density.density, towerFontScale)
        }
        if (prior!=null && prior.width==width && prior.height==height && prior.visual==keys) {
            for (key in prior.keys) checkNotNull(assets[key])
            if (prior.top==top) {
                for (placement in prior.placements) out.add(placement)
                if (prior.text !== content) rows[number] = prior.copy(text = content)
                PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ROW_REPLAY)
            } else {
                // Scrolling moves the clip and the sprite together. Reuse the
                // original assets and keys without reconstructing cell regions.
                val moved=prior.placements.map { p ->
                    p.copy(y=top.toFloat(),clip=p.clip?.copy(top=top.toFloat(),bottom=(top+height).toFloat()))
                }
                rows[number] = prior.copy(text = content, top = top, placements = moved)
                for (placement in moved) out.add(placement)
                PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ROW_REPOSITION)
            }
            if (tracing) {
                PlanIHudTrace.record("tower-sprite-visible-row",System.nanoTime()-startedNs,prior.placements.size,0,null)
                PlanIHudTrace.quality("tower-sprite-cell-cache-misses",0.0)
                PlanIHudTrace.quality("tower-sprite-cell-reuses",prior.placements.size.toDouble())
                PlanIHudTrace.quality("tower-sprite-idle-row",1.0)
            }
            return
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ROW_REBUILT)
        val rowStart=out.size
        val rowKeys=ArrayList<Key>(6)
        val generation=eviction
        fun appendRegion(region:Int,part:Int,visual:Any,left:Int,right:Int,paintPart:Int=part) {
            val boundedRight=right.coerceAtMost(width)
            // Split wide regions so asset dimensions stay bounded, including landscape resize.
            var x = left
            while (x < boundedRight) {
                val end = minOf(boundedRight, x + if(fine&&region==0&&part>=0)1016 else 1024)
                val key = Key(visual, region*8+part+1, width, height, x, end)
                rowKeys.add(key)
                val guard=if(fine&&region==0&&part>=0) 4 else 0
                val offset=(x-guard).coerceAtLeast(0)
                val rasterRight=(end+guard).coerceAtMost(width)
                val a = assets[key] ?: OverlaySpriteAsset(rasterRight - offset, height, density, direction) {
                    val canvas = drawContext.canvas.nativeCanvas
                    val saved = canvas.save()
                    try {
                        canvas.translate(-offset.toFloat(), 0f)
                        drawTowerRegion(canvas, paint, widthCache, region, width.toFloat(), height.toFloat(),
                            unit, towerFontScale, driver, state, tyre, highlight, content,paintPart)
                    } finally { canvas.restoreToCount(saved) }
                }.also {
                    it.markTowerRegion(region)
                    if(fine&&part>=0)it.markFineTowerRegion()
                    assets[key] = it
                    newAssets++
                    bytes += it.bytes
                    PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ASSET_CREATED_BYTES,it.bytes)
                    while (assets.size > 128 || bytes > OVERLAY_SPRITE_BYTE_BUDGET) {
                        val iterator = assets.entries.iterator()
                        val removed=iterator.next()
                        bytes -= removed.value.bytes
                        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_ASSET_EVICT_BYTES,removed.value.bytes)
                        rows.values.removeAll { row -> removed.key in row.keys }
                        eviction++
                        iterator.remove()
                    }
                }
                if(tracing)assetsUsed++
                out += OverlaySpritePlacement(a, offset.toFloat(), top.toFloat(),
                    clip=if(guard>0)OverlaySpriteClip(x.toFloat(),top.toFloat(),end.toFloat(),(top+height).toFloat()) else null)
                x = end
            }
        }
        val base=keys.base
        if(!fine) appendRegion(0,-1,base,0,towerSpriteBaseRight(width,unit,highlight,state.retired))
        else {
            // The base painter composites the translucent highlight and antialiased
            // glyph/badge pixels together. Separating those into overlapping bitmaps
            // changes premultiplied rounding (API36 parity failure at the badge edge).
            // Use disjoint pixel tiles with the ORIGINAL painter and exact key dependencies.
            val backdrop=listOf(highlight,state.retired)
            val identity=listOf(base.name,base.position,base.positionChange,base.teamColor)
            val telemetry=listOf(base.gear,base.speed)
            val lap=listOf(base.lastLap,base.bestLap,base.interval,base.leader,base.inPit,
                base.lastPace,base.bestPace)
            val identityEnd=floor(67f*unit).toInt().coerceIn(0,width)
            val telemetryEnd=floor(94f*unit).toInt().coerceIn(identityEnd,width)
            val baseEnd=ceil(203f*unit).toInt().coerceIn(telemetryEnd,width)
            // Fractional/small scale can put neighboring glyph coverage in a
            // boundary pixel. Conservatively invalidate adjacent tiles there.
            val fractional=unit!=1f
            appendRegion(0,1,listOf(backdrop,identity,if(fractional)telemetry else null),
                0,identityEnd,paintPart=-1)
            appendRegion(0,2,listOf(backdrop,telemetry,if(fractional)identity else null,if(fractional)lap else null),
                identityEnd,telemetryEnd,paintPart=-1)
            appendRegion(0,3,listOf(backdrop,lap,if(fractional)telemetry else null),
                telemetryEnd,baseEnd,paintPart=-1)
            if(highlight||state.retired) appendRegion(0,0,backdrop,baseEnd,width,paintPart=-1)
        }
        appendRegion(1,-1,keys.sectors,floor(200f*unit).toInt(),ceil(332f*unit).toInt())
        appendRegion(2,-1,keys.tyre,floor(330f*unit).toInt(),ceil(361f*unit).toInt())
        if (rowKeys.isNotEmpty() && (generation==eviction || rowKeys.all(assets::containsKey))) {
            rows[number] = Row(content,keys,width,height,top,rowKeys,out.subList(rowStart,out.size).toList())
            if (rows.size>32) rows.remove(rows.keys.first())
        }
        if(tracing){
            val elapsed=System.nanoTime()-startedNs
            PlanIHudTrace.record("tower-sprite-visible-row",elapsed,assetsUsed,newAssets,null)
            PlanIHudTrace.quality("tower-sprite-cell-cache-misses",newAssets.toDouble())
            PlanIHudTrace.quality("tower-sprite-cell-reuses",(assetsUsed-newAssets).toDouble())
            PlanIHudTrace.quality("tower-sprite-idle-row",if(newAssets==0)1.0 else 0.0)
            if(newAssets>0)PlanIHudTrace.record("tower-dirty-sprite-row",elapsed,assetsUsed,newAssets,null)
        }
    }
}
