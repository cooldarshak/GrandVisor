package app.grandvisor

import app.grandvisor.scene.LocalBakedViewerRevisions
import app.grandvisor.scene.BakedUnknownLayer
import app.grandvisor.scene.bakedVisual

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil
import kotlin.math.atan2
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The circle of doom in the map's window, after MultiViewer's: the lap as a circle laid out in
 * time at the leader's pace, the finish at the top, the pit lane as an arc inside it. Each car's
 * label carries its gap, to the car ahead on track or to the leader. Tapping a car measures every
 * gap to it and shows its pit window: the stretch a stop now would drop it back.
 */
@Composable
fun PitCircleView(app: AppState, timing: SessionTiming) {
    val panel = app.activeMapPanel
    val density = LocalDensity.current
    Box(
        Modifier
            .offset { IntOffset(panel.x.roundToInt(), panel.y.roundToInt()) }
            .requiredSize(with(density) { panel.w.toDp() }, with(density) { panel.h.toDp() })
    ) {
        PitCircle(app, timing, panel.w, panel.h)
        Row(Modifier.align(Alignment.TopEnd).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GlyphButton(
                Icons.Rounded.SwapHoriz,
                if (app.pitGapsToLeader) "Show gaps to the car ahead on track" else "Show gaps to the leader",
            ) { app.pitGapsToLeader = !app.pitGapsToLeader }
            GlyphButton(Icons.Rounded.Sync, "Flip the direction of travel") { app.pitCircleFlipped = !app.pitCircleFlipped }
        }
    }
}

/**
 * What every map needs to show a pit stop: the reference lap and the lap laid out in time (see
 * [LapProfile]), and what a stop costs here.
 */
internal class PitBasis(
    val leader: String?,
    /** The leader's last few green laps, as (start, end) UTC ms. */
    val green: List<Pair<Long, Long>>,
    /** Null until the leader has finished a lap. */
    val referenceMs: Long?,
    val profile: LapProfile,
    val lane: PitWindow.GrandVisor?,
    /** What a stop cost last time it was measured at this circuit. */
    val saved: Long?,
    val lossMs: Long,
)

@Composable
internal fun rememberPitBasis(app: AppState, timing: SessionTiming, now: Long): PitBasis {
    val native = app.settings.nativeRustStitching
    val epoch = app.hudClockEpoch
    val leader = leaderAt(timing, now)
    val laps = leader?.let(timing.laps::get)
    val crossing = laps?.crossingTimeline?.floorIndex(now) ?: -1
    val saved = remember(timing.circuitKey) { app.savedPitLoss(timing.circuitKey) }
    // Discovering completed visits can build each driver's lazy history.
    // Never trigger that work, or a full lap projection, in composition.
    var index by remember(timing) { mutableStateOf<PitWindow.ExitIndex?>(null) }
    LaunchedEffect(timing) {
        index = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { PitWindow.ExitIndex(timing) }
    }
    val through = index?.through(now)
    var measured by remember(timing, native, epoch, leader, crossing, through) { mutableStateOf<PitBasis?>(null) }
    LaunchedEffect(timing, native, epoch, leader, crossing, through) {
        if (through == null) return@LaunchedEffect
        val basis = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            sampledPitBasis(timing, now, leader, crossing, native, saved, through)
        }
        if (app.timing !== timing || app.hudClockEpoch != epoch || app.settings.nativeRustStitching != native)
            return@LaunchedEffect
        measured = basis
        // A replay seek must not read back the later stop it just left.
        if (timing.live) basis.lane?.let { app.rememberPitLoss(timing.circuitKey, it.lossMs) }
    }
    val basis = measured
    if (basis?.referenceMs != null) return basis
    // A partial live history can receive its first lap time before another
    // crossing. Keep this field on the current clock until a profile exists.
    val reference = laps?.at(now, includeRunningTime = false)?.lastLap?.time?.let(PitWindow::lapTimeMs)
    return PitBasis(leader, basis?.green.orEmpty(), reference, basis?.profile ?: LapProfile.EVEN,
        basis?.lane, saved, basis?.lossMs ?: saved ?: PitWindow.TYPICAL_LOSS_MS)
}

internal fun sampledPitBasis(timing: SessionTiming, now: Long, leader: String?, completedIndex: Int,
                             native: Boolean, saved: Long?, through: Long): PitBasis {
    val projection = if (native) NativeCircuitProjection(timing.geometry) else null
    fun progress(x: Float, y: Float) = projection?.progress(x, y) ?: timing.geometry.progress(x, y)
    val laps = leader?.let(timing.laps::get)
    val green = laps?.recentLapWindows(completedIndex, PitWindow.REFERENCE_LAPS) { start, end ->
        laps.pitStops.none { (inUtc, outUtc) -> inUtc < end && outUtc > start } &&
            timing.flags.at((start + end) / 2, native).track == TrackCondition.CLEAR
    }.orEmpty()
    val reference = if (green.isNotEmpty()) green.sumOf { (start, end) -> end - start } / green.size
        else laps?.typicalLapMs(now)
    val profileLap = green.lastOrNull()
    val track = leader?.let(timing.tracks::get)
    val profile = if (track == null || profileLap == null) null else LapProfile.from(
        (profileLap.first..profileLap.second step SAMPLE_MS).mapNotNull { t ->
            track.at(t)?.let { (x, y) -> (t - profileLap.first) to progress(x, y) }
        }, profileLap.second - profileLap.first)
    val lane = if (through == Long.MIN_VALUE) null else PitWindow.GrandVisor(timing, ::progress, minOf(through, now))
    return PitBasis(leader, green, reference, profile ?: LapProfile.EVEN, lane, saved,
        lane?.lossMs ?: saved ?: PitWindow.TYPICAL_LOSS_MS)
}

/** A stop now for [number]: where on the lap it'd come out (track progress), and who'd be just ahead. */
internal class PitStopNow(val number: String, val carProgress: Float, val ghostProgress: Float, val outBehind: Pair<String, Long>?)

/** [cars] are each car's progress round the track; null when [number] isn't among them or there's no reference lap yet. */
internal fun pitStopNow(basis: PitBasis, number: String?, cars: List<Pair<String, Float>>): PitStopNow? {
    val referenceMs = basis.referenceMs ?: return null
    val progress = cars.firstOrNull { it.first == number }?.second ?: return null
    val at = basis.profile.timeFraction(progress)
    val ghost = PitWindow.ghost(at, basis.lossMs, referenceMs)
    val others = cars.filter { it.first != number }.map { (n, p) -> n to basis.profile.timeFraction(p) }
    return PitStopNow(number!!, progress, basis.profile.progressAt(ghost), PitWindow.neighbours(ghost, others, referenceMs).ahead)
}

/** One car on the circle: how far into the lap (in time) and through the race (in laps). */
internal class OnCircle(val car: Car, val at: Float, val distance: Float)

internal class PitCircleData(val referenceMs: Long, val ring: List<OnCircle>, val inLane: Map<String, Float>,
    val gaps: Map<String, String>, val chosenNumber: String?, val ghost: Float?, val neighbour: Pair<String, Long>?,
    val turn: Float, val laneStart: Float?, val laneSweep: Float?, val corners: List<Pair<Int, Float>>,
    val lap: Int?, val greenCount: Int, val lossMs: Long, val laneStops: Int?, val hasSavedLoss: Boolean,
    val gapsToLeader: Boolean, val condition: TrackCondition)

internal data class PitCircleOptions(
    val driver: String?,
    val flipped: Boolean,
    val gapsToLeader: Boolean,
    val nativeRequested: Boolean,
) {
    companion object {
        fun capture(app: AppState) = PitCircleOptions(
            app.pitDriver, app.pitCircleFlipped, app.pitGapsToLeader, app.settings.nativeRustStitching,
        )
    }
}

internal fun pitCircleData(timing: SessionTiming, now: Long, basis: PitBasis, options: PitCircleOptions,
    positionedCars: List<Car>? = null,
    projection: NativeCircuitProjection? = null,
    cornerFractions: List<Pair<Int, Float>>? = null,
    carFractions: FloatArray? = null,
): PitCircleData? {
    val flags = timing.flags.at(now, options.nativeRequested)
    val leader = basis.leader
    val leaderLaps = leader?.let { timing.laps[it] }
    val green = basis.green
    val referenceMs = basis.referenceMs
    val profile = basis.profile
    val lane = basis.lane
    val saved = basis.saved
    val lossMs = basis.lossMs

    if (referenceMs == null) return null

    // Cars in the pit lane ride the inner arc; one there far longer than a stop has stopped.
    val inLane = mutableMapOf<String, Float>()
    val ring = mutableListOf<OnCircle>()
    val placed = positionedCars ?: carsAt(timing, now)
    val fractions = carFractions ?: projection?.takeIf { it.project(placed) }?.fractions
    placed.forEachIndexed { index, car ->
        val laps = timing.laps[car.number]
        val since = laps?.inPitSince(now)
        if (since != null && lane != null) {
            if (now - since <= lane.laneMs * 2) inLane[car.number] = ((now - since).toFloat() / lane.laneMs).coerceIn(0f, 1f)
            return@forEachIndexed
        }
        val fraction = fractions?.get(index) ?: timing.geometry.progress(car.x, car.y)
        val at = profile.timeFraction(fraction)
        val crossed = laps?.lastCrossing(now)?.let { (now - it).toFloat() / referenceMs }
        ring += OnCircle(car, at, PitWindow.raceDistance(laps?.lapAt(now) ?: 0, at, crossed))
    }
    // F1's positions can stop before the timing does (the 2026 Mexico race's ran out on lap 57).
    // Cars without one go where their gap puts them, the way MultiViewer lays out its circle:
    // the leader by the time since it crossed the line, everyone else that far behind it.
    if (placed.size < timing.laps.size) {
        val present = placed.mapTo(HashSet(placed.size)) { it.number }
        val missing = timing.laps.filter { (number, laps) ->
            number !in present && !laps.retiredAt(now) && laps.inPitSince(now) == null
        }
        val leaderAt = leader?.let { number ->
            ring.firstOrNull { it.car.number == number }?.at
                ?: timing.laps[number]?.lastCrossing(now)?.let { ((now - it).toFloat() / referenceMs).mod(1f) }
        }
        if (leaderAt != null) missing.forEach { (number, laps) ->
            val behind = if (number == leader) 0f else PitWindow.gapSeconds(laps.at(now)?.toLeader) ?: return@forEach
            val at = (leaderAt - behind * 1000f / referenceMs).mod(1f)
            val crossed = laps.lastCrossing(now)?.let { (now - it).toFloat() / referenceMs }
            ring += OnCircle(Car(number, 0f, 0f, LapState.UNKNOWN), at, PitWindow.raceDistance(laps.lapAt(now) ?: 0, at, crossed))
        }
    }
    val chosen = options.driver?.let { n -> ring.firstOrNull { it.car.number == n } }
    val front = ring.maxByOrNull { it.distance }

    fun tla(number: String) = timing.drivers[number]?.tla ?: number
    fun signed(laps: Float) = "%+.1f".format(laps * referenceMs / 1000f)
    // Only the ahead-on-track mode needs a cyclic neighbour. One sort replaces
    // a full ring scan per driver; selected/leader distance semantics stay unchanged.
    val aheadGaps = if (chosen == null && !options.gapsToLeader) pitAheadGaps(ring.map { it.at }) else emptyList()
    val gaps = ring.mapIndexed { index, c ->
        c.car.number to when {
            chosen != null -> if (c === chosen) "" else signed(chosen.distance - c.distance)
            options.gapsToLeader -> if (c === front) "Leader" else front?.let { signed(it.distance - c.distance) }.orEmpty()
            else -> aheadGaps[index]?.let { signed(it) }.orEmpty()
        }
    }.toMap()
    val ghost = chosen?.let { PitWindow.ghost(it.at, lossMs, referenceMs) }
    val near = ghost?.let { g -> PitWindow.neighbours(g, ring.filter { it !== chosen }.map { it.car.number to it.at }, referenceMs) }

    // The way round matches the circuit's, unless flipped.
    val turn = if (timing.geometry.counterClockwise != options.flipped) -1f else 1f
    return PitCircleData(referenceMs, ring, inLane, gaps, chosen?.car?.number, ghost, near?.ahead,
        turn, lane?.let { profile.timeFraction(it.entry) },
        lane?.let { (profile.timeFraction(it.exit) - profile.timeFraction(it.entry)).mod(1f) },
        cornerFractions ?: timing.corners.map { it.number to profile.timeFraction(projection?.progress(it.x, it.y) ?: timing.geometry.progress(it.x, it.y)) },
        leaderLaps?.lapAt(now), green.size, lossMs, lane?.stops, saved != null, options.gapsToLeader, flags.track)
}

@Composable
private fun PitCircle(app: AppState, timing: SessionTiming, width: Float, height: Float) {
    val now = rememberMapTime(app)
    // The pit circle is still paced by its 30 Hz business/timing clock, not
    // interpolated beyond source data. Reuse the same parity-tested
    // chronological cursor as the track and edge maps.
    val sampler = remember(timing, app.settings.nativeRustStitching) {
        OverlayPositionSampler(timing, OverlayPerformanceProbe("phone-pit-circle-position"), app.settings.nativeRustStitching)
    }
    androidx.compose.runtime.DisposableEffect(sampler) { onDispose { sampler.close() } }
    val positionedCars = remember(timing, now, sampler) { sampler.sample(now) }
    val projection = remember(timing.geometry, app.settings.nativeRustStitching) {
        if (app.settings.nativeRustStitching) NativeCircuitProjection(timing.geometry) else null
    }
    val basis = rememberPitBasis(app, timing, now)
    val corners = remember(timing.geometry, timing.corners, basis.profile, projection) {
        timing.corners.map { corner ->
            corner.number to basis.profile.timeFraction(projection?.progress(corner.x, corner.y)
                ?: timing.geometry.progress(corner.x, corner.y))
        }
    }
    val data = pitCircleData(timing, now, basis, PitCircleOptions.capture(app), positionedCars, projection, corners)
    val (centre, radius) = pitCircleFrame(app, with(LocalDensity.current) { LABEL_ROOM.toPx() })
    val planJ=LocalPlanJScene.current
    if(planJ?.vector!=null)androidx.compose.runtime.SideEffect{planJ.unavailable("map","PIT_CIRCLE_ORIGINAL_PRESERVED")}
    PitCircleDrawing(timing, data, width, height, centre, radius, app.mapOpacity, rendererMode = hudPanelMode(app.settings.overlayRendererMode,app.mapOpacity,interactive=true), mediaTimeMs = now) { targets ->
        CarTargets(app, targets, onTap = { number -> app.pitDriver = if (app.pitDriver == number) null else number },
            actions = DriverMapActions.PIT_CIRCLE)
    }
}

@Composable
internal fun PitCircleDrawing(timing: SessionTiming, data: PitCircleData?, width: Float, height: Float,
    centre: Offset, radius: Float, opacity: Float,
    rendererMode: OverlayRendererMode = OverlayRendererMode.COMPOSE,
    mediaTimeMs: Long? = null,
    targets: @Composable (List<Pair<String, Offset>>) -> Unit = {},
) {
    if (data == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("The circle starts once the leader has finished a lap.", style = Type.footnote, textAlign = TextAlign.Center)
        }
        return
    }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val referenceMs = data.referenceMs
    val ring = data.ring
    val inLane = data.inLane
    val gaps = data.gaps
    val chosen = ring.firstOrNull { it.car.number == data.chosenNumber }
    val ghost = data.ghost
    val turn = data.turn
    val laneStart = data.laneStart
    val laneSweep = data.laneSweep
    val lossMs = data.lossMs
    fun tla(number: String) = timing.drivers[number]?.tla ?: number
    val laneRadius = radius * LANE_RADIUS
    fun degrees(f: Float) = -90f + turn * f * 360f
    fun direction(f: Float) = Math.toRadians(degrees(f).toDouble()).let { Offset(cos(it).toFloat(), sin(it).toFloat()) }
    fun point(f: Float, r: Float = radius) = centre + direction(f) * r

    val names = remember(timing) {
        timing.drivers.mapValues { (_, d) ->
            val ink = if (Color(d.color).luminance() > 0.6f) Color.Black else Color.White
            measurer.measure(d.tla, TextStyle(color = ink, fontSize = 11.sp, fontWeight = FontWeight.Bold))
        }
    }
    val turns = remember(data.corners) {
        data.corners.map { (number, at) -> at to measurer.label("$number", 8.sp, bold = false) }
    }
    val baseLayer = rememberGraphicsLayer()
    val baseValidity = remember(baseLayer) { OverlayRecordingValidity() }
    val geometryLayer = rememberGraphicsLayer()
    val geometryValidity = remember(geometryLayer) { OverlayRecordingValidity() }
    val baseKey = remember(centre, radius) { Any() }
    val geometryKey = remember(centre, radius, data.corners, laneStart, laneSweep,
        turn, density.density, density.fontScale) { Any() }
    val staticProbe = remember(timing) { OverlayPerformanceProbe("pit-circle-displaylist") }
    val dynamicProbe = remember(timing) { OverlayPerformanceProbe("pit-circle-vehicles") }
    val ringSize = Size(radius * 2, radius * 2)
    val ringCorner = centre - Offset(radius, radius)
    // Re-measure gap/tyre labels only when their visible text actually changes.
    val laneLabels = remember(timing.drivers, measurer) {
        timing.drivers.mapValues { (_, driver) -> measurer.label(driver.tla, 8.sp) }
    }
    val measuredGaps = remember(gaps, names, measurer) {
        gaps.mapNotNull { (number, value) ->
            value.takeIf { it.isNotEmpty() }?.let { gap ->
                val name = names[number] ?: return@let null
                number to measurer.measure(gap, TextStyle(
                    color = name.layoutInput.style.color.copy(alpha = 0.85f),
                    fontSize = 8.sp))
            }
        }.toMap()
    }
    val sortedRing = remember(ring) { ring.sortedBy { it.at } }
    val taken = remember { ArrayList<Rect>(24) }

    val layoutDirection = LocalLayoutDirection.current
    val spriteCache = remember(density, layoutDirection) { PitSpriteCache(density, layoutDirection) }
    var nativeFailed by remember(rendererMode) { mutableStateOf(false) }
    fun foreground(lane: (Color, Offset, TextLayoutResult, Offset) -> Unit,
        marker: (Color, Offset, Boolean) -> Unit, connector: (Color, Offset, Offset) -> Unit,
        labelBox: (Color, Rect, TextLayoutResult, TextLayoutResult?, Boolean) -> Unit,
        ghostMarker: (Offset) -> Unit) = with(density) {
        // Moving pit-lane dots and labels must not be captured in static geometry.
        if (laneStart != null && laneSweep != null) {
            inLane.forEach { (number, along) ->
                val p = point(laneStart + laneSweep * along, laneRadius)
                val color = Color(timing.drivers[number]?.color ?: android.graphics.Color.WHITE)
                val label = laneLabels[number] ?: measurer.label(tla(number), 8.sp)
                lane(color, p, label, p + Offset(-label.size.width / 2f, 6.dp.toPx()))
            }
        }

        // Labels sit outside the ring, stepping further out where they'd overlap, with a line back
        // to the dot when they do.
        taken.clear()
        val pad = 4.dp.toPx()
        sortedRing.forEach { c ->
            val p = point(c.at)
            val mine = c === chosen
            val color = Color(timing.drivers[c.car.number]?.color ?: android.graphics.Color.WHITE)
            marker(color, p, mine)

            val name = names[c.car.number] ?: return@forEach
            val gap = measuredGaps[c.car.number]
            val w = maxOf(name.size.width, gap?.size?.width ?: 0) + pad * 2
            val h = name.size.height + (gap?.size?.height ?: 0) + pad
            val u = direction(c.at)
            val extent = abs(u.x) * w / 2 + abs(u.y) * h / 2
            var box = Rect.Zero
            for (level in 0..4) {
                val middle = p + u * (12.dp.toPx() + level * h * 0.8f + extent)
                box = Rect(middle - Offset(w / 2, h / 2), Size(w, h))
                if (taken.none { it.inflate(2.dp.toPx()).overlaps(box) }) break
            }
            taken += box
            if ((box.center - p).getDistance() > 12.dp.toPx() + extent + 1f) connector(color, p, box.center - u * extent)
            labelBox(color, box, name, gap, mine)
        }

        ghost?.let { g ->
            val p = point(g)
            ghostMarker(p)
        }

    }

    val rasterWidth=width.roundToInt()
    val rasterHeight=height.roundToInt()
    // Exact painter order with a bounded background/arc/geometry budget.
    val bakedOwned=LocalBakedViewerRevisions.current!=null
    val completeRaw=(!bakedOwned && !LocalHudRawSuppressed.current && (OverlayAtlasExperiment.completeRawMap && OverlayAtlasExperiment.rawSurface &&
        rendererMode==OverlayRendererMode.GLES)) && !nativeFailed && opacity.isFinite() && opacity in 0f..1f &&
        rasterWidth in 1..1022 && rasterHeight in 1..1022 &&
        rasterWidth.toLong()*rasterHeight*4L*(if(opacity==1f&&chosen!=null&&ghost!=null)3L else 1L)<=OVERLAY_SPRITE_BYTE_BUDGET/2L
    if(bakedOwned&&nativeFailed)BakedUnknownLayer()
    var rawPresented by remember(completeRaw,LocalHudCombinedRaw.current){mutableStateOf(false)}
    val fullVisible=completeRaw&&rawPresented
    val textCapture=if(completeRaw)remember(density,layoutDirection){HudTowerTextCapture(density,layoutDirection)}else null
    androidx.compose.runtime.SideEffect{textCapture?.suppressVisuals=fullVisible}
    val geometryPaint:DrawScope.()->Unit=remember(geometryKey){
        {
                drawCircle(Color.White.copy(alpha = 0.35f), radius, centre,
                    style = Stroke(1.5.dp.toPx()))
                turns.forEach { (f, label) ->
            drawLine(Color.White.copy(alpha = 0.5f), point(f, radius - 3.dp.toPx()), point(f, radius - 8.dp.toPx()), 1.dp.toPx())
            val at = point(f, radius - 16.dp.toPx())
            drawText(label, topLeft = at - Offset(label.size.width / 2f, label.size.height / 2f), alpha = 0.6f)
        }
                drawChequer(point(0f), 10.dp.toPx())
                // Record only the immutable inner-lane arc and joining lines.
                if (laneStart != null && laneSweep != null) {
                    val laneSize = Size(laneRadius * 2, laneRadius * 2)
                    val laneCorner = centre - Offset(laneRadius, laneRadius)
                    val grey = Color.White.copy(alpha = 0.3f)
                    drawArc(grey, degrees(laneStart), turn * laneSweep * 360f,
                        false, laneCorner, laneSize, style = Stroke(1.5.dp.toPx()))
                    drawLine(grey, point(laneStart), point(laneStart, laneRadius),
                        1.dp.toPx())
                    drawLine(grey, point(laneStart + laneSweep),
                        point(laneStart + laneSweep, laneRadius), 1.dp.toPx())
                }
        }
    }
    val arcPaint:DrawScope.()->Unit=remember(chosen?.at,ghost,turn,ringCorner,ringSize){
        {
        if (chosen != null && ghost != null) {
            drawArc(PIT_PURPLE.copy(alpha = 0.55f), degrees(ghost),
                turn * (chosen.at - ghost).mod(1f) * 360f, false,
                ringCorner, ringSize, style = Stroke(14.dp.toPx()))
        }
        }
    }
    val groupedRaw=completeRaw&&opacity!=1f
    val groupedCircle=if(groupedRaw)remember(baseKey,geometryKey,arcPaint,sortedRing,inLane,measuredGaps,ghost,
        chosen,data.turn,data.laneStart,data.laneSweep,opacity,rasterWidth,rasterHeight,density,layoutDirection,timing.drivers){
        // Circle and its overlapping annotations blend as ONE isolated
        // premultiplied image. Center labels remain separate and fully opaque.
        OverlaySpriteAsset.grouped(rasterWidth,rasterHeight,density,layoutDirection,opacity){
            drawCircle(Color.Black.copy(alpha=.6f),radius,centre)
            arcPaint();geometryPaint()
            foreground(
                {color,p,label,at->drawCircle(color,4.dp.toPx(),p);drawText(label,topLeft=at)},
                {color,p,mine->pitRingMarker(color,p,mine)},
                {color,a,b->drawLine(color,a,b,1.dp.toPx())},
                {color,box,name,gap,mine->pitLabelBox(color,box,name,gap,mine)},
                {p->pitGhostMarker(p)})
        }
    }else null
    val rawBase=if(completeRaw&&!groupedRaw)remember(baseKey,geometryKey,chosen!=null&&ghost!=null,rasterWidth,rasterHeight,density,layoutDirection){
        val split=chosen!=null&&ghost!=null
        OverlaySpriteAsset(rasterWidth,rasterHeight,density,layoutDirection){
            drawCircle(Color.Black.copy(alpha=.6f),radius,centre)
            if(!split)geometryPaint()
        }
    }else null
    val rawArc=if(completeRaw&&!groupedRaw&&chosen!=null&&ghost!=null)remember(arcPaint,rasterWidth,rasterHeight,density,layoutDirection){
        OverlaySpriteAsset(rasterWidth,rasterHeight,density,layoutDirection){arcPaint()}
    }else null
    val rawGeometry=if(rawArc!=null)remember(geometryPaint,rasterWidth,rasterHeight,density,layoutDirection){
        OverlaySpriteAsset(rasterWidth,rasterHeight,density,layoutDirection){geometryPaint()}
    }else null
    Box(Modifier.fillMaxSize().then(if(textCapture!=null)Modifier.onGloballyPositioned{textCapture.origin(it)}else Modifier)){
    // Apply alpha ONCE to the complete composed circle. Applying it to each
    // retained sublayer would change overlapping colours and create multiple
    // full-panel offscreen buffers. Preserve the original single-group blend.
    if(!fullVisible) Box(Modifier.fillMaxSize().graphicsLayer(alpha = opacity)) {
    val layer = Modifier.fillMaxSize()
    Canvas(if(bakedOwned)layer.bakedVisual("pit-base",listOf(baseKey,opacity,width,height))else layer) {
        val w = size.width.toInt().coerceAtLeast(1)
        val h = size.height.toInt().coerceAtLeast(1)
        val started = System.nanoTime()
        var changed = 0
        if (baseValidity.needsRecord(baseKey, w, h)) {
            baseLayer.record(density = this, layoutDirection = layoutDirection,
                size = IntSize(w, h)) {
                drawCircle(Color.Black.copy(alpha = 0.6f), radius, centre)
            }
            baseValidity.markRecorded(baseKey, w, h)
            changed = 1
        } else baseValidity.markReplayed()
        drawLayer(baseLayer)
        staticProbe.record(System.nanoTime() - started, 1, changed)
    }
    Canvas(if(bakedOwned)layer.bakedVisual("pit-arc",listOf(arcPaint,opacity,width,height))else layer) {
        // The pit-stop arc is dynamic, and must remain UNDER the static outline.
        arcPaint()
    }
    Canvas(if(bakedOwned)layer.bakedVisual("pit-geometry",listOf(geometryKey,opacity,width,height))else layer) {
        val w = size.width.toInt().coerceAtLeast(1)
        val h = size.height.toInt().coerceAtLeast(1)
        val started = System.nanoTime()
        var changed = 0
        if (geometryValidity.needsRecord(geometryKey, w, h)) {
            geometryLayer.record(density = this, layoutDirection = layoutDirection,
                size = IntSize(w, h)) {
                geometryPaint()
            }
            geometryValidity.markRecorded(geometryKey, w, h)
            changed = 1
        } else geometryValidity.markReplayed()
        drawLayer(geometryLayer)
        staticProbe.record(System.nanoTime() - started, 1, changed)
    }
    if ((!bakedOwned && rendererMode == OverlayRendererMode.COMPOSE) || nativeFailed || completeRaw ||
        (!bakedOwned&&rendererMode==OverlayRendererMode.GLES&&OverlayAtlasExperiment.rawSurface)) {
        Canvas(layer) {
            val started = System.nanoTime()
            foreground(
                { color, p, label, at -> drawCircle(color, 4.dp.toPx(), p); drawText(label, topLeft = at) },
                { color, p, mine -> pitRingMarker(color, p, mine) },
                { color, a, b -> drawLine(color, a, b, 1.dp.toPx()) },
                { color, box, name, gap, mine -> pitLabelBox(color, box, name, gap, mine) },
                { p -> pitGhostMarker(p) })
            dynamicProbe.record(System.nanoTime() - started, ring.size, ring.size, mediaTimeMs = mediaTimeMs)
        }
    } else {
        val source = OverlaySpriteSource({ referenceMs }) { _, w, h ->
            val sprites = ArrayList<OverlaySpritePlacement>(ring.size * 3 + inLane.size * 2 + 1)
            with(spriteCache) {
                foreground(
                    { color, p, label, at -> dot(sprites, color, p); laneLabel(sprites, label, at) },
                    { color, p, mine -> marker(sprites, color, p, mine) },
                    { color, a, b -> connector(sprites, color, a, b) },
                    { color, box, name, gap, mine -> label(sprites, color, box, name, gap, mine) },
                    { p -> ghost(sprites, p) })
            }
            OverlaySpriteFrame(w, h, sprites)
        }.withMediaTime{mediaTimeMs}
        if(bakedOwned)BakedOwnedSpriteCanvas("map",layer,source,allowEmpty=true){nativeFailed=true}
        else OverlayMarkerHost(rendererMode, layer, source, role = "pit") { nativeFailed = true }
    }
    }
    // On the circle a tap chooses the car, as holding does on the other maps.
    targets(ring.map { it.car.number to point(it.at) })

    fun seconds(ms: Long) = "%.1f s".format(ms / 1000f)
    val (status,statusColor)=when(data.condition){
        TrackCondition.CLEAR->"Green" to GREEN
        TrackCondition.RED->"Red flag" to Ink.live
        else->(data.condition.label?:"") to YELLOW
    }
    val textKeys=listOf("lap","status","reference","reference-note","gap")+
        if(chosen!=null)listOf("stop","loss")else emptyList()
    Box(
        Modifier
            .offset { IntOffset((centre.x - width / 2).roundToInt(), (centre.y - height / 2).roundToInt()) }
            .fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(with(density) { (radius * 1.5f).toDp() })
                 .then(if(bakedOwned)Modifier.bakedVisual("pit-text-group",listOf(statusColor,radius,centre))else Modifier),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val lap = data.lap
            TowerCapturedText(
                when {
                    lap == null -> ""
                    timing.totalLaps != null -> "$lap/${timing.totalLaps}"
                    else -> "Lap $lap"
                },
                style = Type.largeTitle,modifier=if(bakedOwned)Modifier.widthIn(min=1.dp)else Modifier,
                maxLines=Int.MAX_VALUE,capture=textCapture,captureKey="lap",bakedNamespace="pit",
            )
            TowerCapturedText(
                status,
                style = Type.caption.copy(color = if (statusColor == YELLOW) Color.Black else Color.White, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.padding(top = 2.dp)
                    .then(if(!fullVisible)Modifier.background(statusColor,RoundedCornerShape(3.dp))else Modifier)
                    .padding(horizontal = 8.dp, vertical = 1.dp),
                capture=textCapture,captureKey="status",bakedNamespace="pit",maxLines=Int.MAX_VALUE,
            )
            TowerCapturedText(
                "Reference lap " + "%d:%06.3f".format(referenceMs / 60_000, referenceMs % 60_000 / 1000f),
                style = Type.footnote.copy(color = Ink.primary, textAlign = TextAlign.Center),
                modifier = Modifier.padding(top = 6.dp),capture=textCapture,captureKey="reference",bakedNamespace="pit",maxLines=Int.MAX_VALUE,
            )
            TowerCapturedText(
                if (data.greenCount == 0) "the leader's usual lap so far" else "avg. of last ${data.greenCount} green lap" + if (data.greenCount == 1) "" else "s",
                style = Type.caption.copy(textAlign = TextAlign.Center),capture=textCapture,captureKey="reference-note",bakedNamespace="pit",maxLines=Int.MAX_VALUE,
            )
            TowerCapturedText(
                when {
                    chosen != null -> "gap to ${tla(chosen.car.number)}"
                    data.gapsToLeader -> "gap to the leader"
                    else -> "gap to the car ahead"
                },
                style = Type.footnote.copy(color = Ink.primary, textAlign = TextAlign.Center),
                modifier = Modifier.padding(top = 6.dp),capture=textCapture,captureKey="gap",bakedNamespace="pit",maxLines=Int.MAX_VALUE,
            )
            if (chosen != null) {
                val out = data.neighbour?.let { (number, ms) -> "Stop now: out ${seconds(ms)} behind ${tla(number)}" } ?: "Stop now"
                TowerCapturedText(out, style = Type.footnote.copy(color = Ink.primary, textAlign = TextAlign.Center),
                    modifier = Modifier.padding(top = 6.dp),capture=textCapture,captureKey="stop",bakedNamespace="pit",maxLines=Int.MAX_VALUE)
                TowerCapturedText(
                    "Pit loss ${seconds(lossMs)}, " + when {
                        data.laneStops != null -> "measured from ${data.laneStops} stop" + if (data.laneStops == 1) "" else "s"
                        data.hasSavedLoss -> "as measured last time here"
                        else -> "a typical stop until someone pits"
                    } + if (data.condition != TrackCondition.CLEAR) ". Less under a safety car." else "",
                    style = Type.caption.copy(textAlign = TextAlign.Center),capture=textCapture,captureKey="loss",bakedNamespace="pit",maxLines=Int.MAX_VALUE,
                )
            }
        }
    }
    if(textCapture!=null&&(rawBase!=null||groupedCircle!=null)){
        val padX=with(density){8.dp.roundToPx()}
        val padY=with(density){1.dp.roundToPx()}
        val round=with(density){3.dp.toPx()}
        val source=OverlaySpriteSource({referenceMs}){_,w,h->
            val out=ArrayList<OverlaySpritePlacement>(128)
            val labels=ArrayList<OverlaySpritePlacement>(8)
            if(textCapture.appendBackdrop("status",statusColor,padX,padY,round,labels)&&textCapture.append(textKeys,labels)){
                if(groupedCircle!=null)out+=OverlaySpritePlacement(groupedCircle,0f,0f)
                else {
                out+=OverlaySpritePlacement(checkNotNull(rawBase),0f,0f)
                rawArc?.let{out+=OverlaySpritePlacement(it,0f,0f)}
                rawGeometry?.let{out+=OverlaySpritePlacement(it,0f,0f)}
                with(spriteCache){
                    foreground(
                        {color,p,label,at->dot(out,color,p);laneLabel(out,label,at)},
                        {color,p,mine->marker(out,color,p,mine)},
                        {color,x,y->connector(out,color,x,y)},
                        {color,box,name,gap,mine->label(out,color,box,name,gap,mine)},
                        {p->ghost(out,p)})
                }
                }
                out.addAll(labels)
            }
            OverlaySpriteFrame(w,h,out,ready=out.isNotEmpty())
        }.withRevision{textCapture.revision}.withMediaTime{mediaTimeMs}
        OverlayMarkerHost(rendererMode,Modifier.fillMaxSize(),source,role="pit-full-raw",rawRequired=true,onRawPresented={rawPresented=it}){rawPresented=false;nativeFailed=true}
    }
    }
}

/** The finish: a small chequered square on the ring. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawChequer(at: Offset, side: Float) {
    val cell = side / 3
    val corner = at - Offset(side / 2, side / 2)
    drawRect(Color.Black, corner - Offset(1f, 1f), Size(side + 2f, side + 2f))
    for (i in 0 until 3) for (j in 0 until 3) {
        drawRect(if ((i + j) % 2 == 0) Color.White else Color.Black, corner + Offset(i * cell, j * cell), Size(cell, cell))
    }
}

/**
 * The circle's centre (within its window) and radius. It sits in the part of the window that's on
 * screen: a window carried over from the track map can run off the edge, and the circle with it.
 */
internal fun pitCircleFrame(app: AppState, labelRoom: Float): Pair<Offset, Float> {
    val panel = app.activeMapPanel
    val (screenW, screenH) = app.canvasSize
    val left = (-panel.x).coerceIn(0f, panel.w)
    val top = (-panel.y).coerceIn(0f, panel.h)
    val right = if (screenW > 0f) (screenW - panel.x).coerceIn(left, panel.w) else panel.w
    val bottom = if (screenH > 0f) (screenH - panel.y).coerceIn(top, panel.h) else panel.h
    val radius = (min(right - left, bottom - top) / 2 - labelRoom).coerceAtLeast(1f)
    return Offset((left + right) / 2, (top + bottom) / 2) to radius
}

/** True when a touch at ([x], [y]) on the canvas lands on the circle or its labels: what moves it. */
internal fun pitCircleTouched(app: AppState, x: Float, y: Float, labelRoom: Float): Boolean {
    val (centre, radius) = pitCircleFrame(app, labelRoom)
    val panel = app.activeMapPanel
    return (Offset(x - panel.x, y - panel.y) - centre).getDistance() <= radius + labelRoom
}

/** Room outside the ring for the labels. */
internal val LABEL_ROOM = 56.dp
/** The pit lane's arc, as a share of the ring's radius. */
private const val LANE_RADIUS = 0.62f
/** How often the leader's lap is sampled to lay the circle out in time. */
private const val SAMPLE_MS = 250L
private val GREEN = Color(0xFF3DAA4F)
private val YELLOW = Color(0xFFF5C518)

private fun DrawScope.pitRingMarker(color: Color, p: Offset, mine: Boolean) {
    drawCircle(Color.Black, 6.5.dp.toPx(), p)
    drawCircle(color, 5.dp.toPx(), p)
    if (mine) drawCircle(Color.White, 10.dp.toPx(), p, style = Stroke(2.dp.toPx()))
}
private fun DrawScope.pitGhostMarker(p: Offset) {
    drawCircle(Color.Black.copy(alpha = 0.6f), 8.dp.toPx(), p)
    drawCircle(Color.White, 7.dp.toPx(), p, style = Stroke(2.dp.toPx()))
}
private fun DrawScope.pitLabelBox(color: Color, box: Rect, name: TextLayoutResult, gap: TextLayoutResult?, mine: Boolean) {
    val pad = 4.dp.toPx()
    drawRoundRect(color, box.topLeft, box.size, CornerRadius(4.dp.toPx()))
    if (mine) drawRoundRect(Color.White, box.topLeft, box.size, CornerRadius(4.dp.toPx()), style = Stroke(1.5.dp.toPx()))
    drawText(name, topLeft = Offset(box.center.x - name.size.width / 2f, box.top + pad / 2))
    gap?.let { drawText(it, topLeft = Offset(box.center.x - it.size.width / 2f, box.top + pad / 2 + name.size.height)) }
}

/** Main-thread bounded glyph cache; only placements change with car motion. */
private class PitSpriteCache(private val density: Density, private val direction: LayoutDirection) {
    private val cache = LinkedHashMap<List<Any?>, OverlaySpriteAsset>(128, .75f, true)
    private var bytes = 0L
    private fun asset(key: List<Any?>, w: Int, h: Int, paint: DrawScope.() -> Unit): OverlaySpriteAsset {
        cache[key]?.let { return it }
        val a = OverlaySpriteAsset(w, h, density, direction, paint)
        cache[key] = a
        bytes += a.bytes
        while (cache.size > 128 || bytes > OVERLAY_SPRITE_BYTE_BUDGET) {
            val iterator = cache.entries.iterator()
            bytes -= iterator.next().value.bytes
            iterator.remove()
        }
        return a
    }
    private fun px(dp: Float) = with(density) { dp.dp.toPx() }
    private fun centred(out: MutableList<OverlaySpritePlacement>, key: List<Any?>, p: Offset, radius: Float,
        paint: DrawScope.(Offset) -> Unit) {
        val side = ceil(radius * 2 + 4).toInt().coerceAtLeast(1)
        val local = Offset(side / 2f, side / 2f)
        val a = asset(key, side, side) { paint(local) }
        out += OverlaySpritePlacement(a, p.x - local.x, p.y - local.y)
    }
    fun dot(out: MutableList<OverlaySpritePlacement>, color: Color, p: Offset) =
        centred(out, listOf("dot", color), p, px(4f)) { drawCircle(color, 4.dp.toPx(), it) }
    fun marker(out: MutableList<OverlaySpritePlacement>, color: Color, p: Offset, mine: Boolean) =
        centred(out, listOf("marker", color, mine), p, px(11f)) { pitRingMarker(color, it, mine) }
    fun ghost(out: MutableList<OverlaySpritePlacement>, p: Offset) =
        centred(out, listOf("ghost"), p, px(9f)) { pitGhostMarker(it) }
    fun laneLabel(out: MutableList<OverlaySpritePlacement>, label: TextLayoutResult, at: Offset) {
        val a = asset(listOf("lane", label), label.size.width.coerceAtLeast(1), label.size.height.coerceAtLeast(1)) {
            drawText(label, topLeft = Offset.Zero)
        }
        out += OverlaySpritePlacement(a, at.x, at.y)
    }
    fun connector(out: MutableList<OverlaySpritePlacement>, color: Color, a: Offset, b: Offset) {
        val d = b - a
        val length = d.getDistance()
        if (!length.isFinite() || length <= 0f) return
        val h = ceil(px(1f) + 4).toInt().coerceAtLeast(1)
        val sprite = asset(listOf("line", color), 8, h) {
            drawLine(color, Offset(0f, h / 2f), Offset(8f, h / 2f), 1.dp.toPx())
        }
        val normal = Offset(-d.y / length, d.x / length)
        val origin = a - normal * (h / 2f)
        out += OverlaySpritePlacement(sprite, origin.x, origin.y, length / 8f, 1f,
            Math.toDegrees(atan2(d.y, d.x).toDouble()).toFloat())
    }
    fun label(out: MutableList<OverlaySpritePlacement>, color: Color, box: Rect, name: TextLayoutResult, gap: TextLayoutResult?, mine: Boolean) {
        val dimensions = box.size
        val pad = ceil(px(1f) + 2).toInt()
        val origin = Offset(pad.toFloat(), pad.toFloat())
        val a = asset(listOf("box", color, dimensions, name, gap, mine),
            ceil(dimensions.width).toInt() + pad * 2, ceil(dimensions.height).toInt() + pad * 2) {
            pitLabelBox(color, Rect(origin, dimensions), name, gap, mine)
        }
        out += OverlaySpritePlacement(a, box.left - pad, box.top - pad)
    }
}
