package app.grandvisor

import app.grandvisor.scene.LocalBakedViewerRevisions
import app.grandvisor.scene.BakedUnknownLayer
import app.grandvisor.scene.BakedVisualText
import app.grandvisor.scene.bakedVisual

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private val ROW_HEIGHT = 34.dp
internal val TYRE_COLORS = mapOf(
    "SOFT" to Color(0xFFFF3B30),
    "MEDIUM" to Color(0xFFFFD60A),
    "HARD" to Color(0xFFF2F2F2),
    "INTERMEDIATE" to Color(0xFF34C759),
    "WET" to Color(0xFF0A84FF),
)
private val cell = TextStyle(color = Color.White, fontSize = 13.sp, fontFeatureSettings = "tnum")

/**
 * The half of the screen below the hinge in laptop mode: the timing tower on the left. The track
 * map on the right is its own window, movable when the layout is unlocked. Both follow the
 * picture's clock, like the map and cards everywhere else.
 */
@Composable
fun LaptopPanel(app: AppState, timing: SessionTiming?, modifier: Modifier) {
    // The tower takes the left; the map is a window of its own over the right (see Viewer).
    Row(modifier.bakedVisual("laptop-backdrop",listOf(Ink.background,AppState.LAPTOP_TOWER_SHARE)).background(Ink.background)) {
        Column(Modifier.weight(AppState.LAPTOP_TOWER_SHARE).fillMaxHeight()) {
            Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                // An onboard is up top: one tap back to the broadcast it replaced.
                app.laptopReturnChannel?.let { channel ->
                    Row(
                        Modifier.bakedVisual("laptop-return",listOf(broadcastName(channel))).pressable { app.returnToBroadcast() }.padding(start = 16.dp, top = 12.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Icon(
                            androidx.compose.material.icons.Icons.Rounded.ArrowBackIosNew, null,
                            tint = Ink.primary, modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        BakedVisualText("laptop-return-text","Back to ${broadcastName(channel)}", style = Type.headline)
                    }
                }
                Spacer(Modifier.weight(1f))
                timing?.let { SessionCountdown(app, it, Type.title2, Modifier.padding(top = 8.dp),bakedRole="laptop-countdown") }
            }
            if (timing != null && timing.laps.isNotEmpty()) TowerTextScale(app) { TimingTower(app, timing) }
            else BakedVisualText("laptop-status",app.mapStatus ?: "No timing for this session.", style = Type.footnote, modifier = Modifier.padding(20.dp))
        }
        Spacer(Modifier.weight(1f - AppState.LAPTOP_TOWER_SHARE))
    }
}

/**
 * The time left in a session that runs on time, as "Q2 12:34", following the picture's clock. Dims
 * while the clock is stopped, and goes at the chequered flag. Races have laps, not a countdown.
 */
@Composable
fun SessionCountdown(app: AppState, timing: SessionTiming, style: TextStyle, modifier: Modifier = Modifier,
    bakedRole:String?=null) {
    if (timing.isRace) return
    // The picture clock has sub-second precision, but the visible countdown changes only
    // once per second (or when a flag pauses it). Do the cheap clock lookup frequently
    // without invalidating Compose and its accessibility tree four times per second.
    val owner = timingOverlayKey(app.timingOverlayOwner, timing, timing.radioBase,
        timing.live, timing.startUtcMs)
    val currentTiming by rememberUpdatedState(timing)
    var display by remember(app, owner) { mutableStateOf<CountdownDisplay?>(null) }
    LaunchedEffect(app, owner) {
        while (true) {
            display = countdownDisplay(currentTiming, app.mapTimeMs())
            delay(250)
        }
    }
    val shown = display ?: return
    BakedVisualText(
        role=bakedRole,text=shown.text,
        style = style.copy(color = if (shown.running) Ink.primary else Ink.secondary, fontFeatureSettings = "tnum"),
        maxLines = 1,
        modifier = modifier,
    )
}

/** Immutable display state: identical quarter-second samples do not trigger recomposition. */
internal data class CountdownDisplay(val text: String, val running: Boolean)

internal fun countdownDisplay(timing: SessionTiming, now: Long?): CountdownDisplay? {
    if (timing.isRace || now == null || now == 0L) return null
    val reading = timing.clock.at(now) ?: return null
    val flag = timing.finishedUtc
    if (reading.remainingMs == 0L && flag != null && now >= flag) return null
    val seconds = (reading.remainingMs + 999) / 1000
    val time = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
    val part = reading.part?.takeIf { timing.showsPushLaps }?.let { (if (timing.name.contains("Sprint", ignoreCase = true)) "SQ" else "Q") + it + " " }.orEmpty()
    return CountdownDisplay(part + time, reading.running)
}

/**
 * The timing tower over the feeds, for when the phone isn't in laptop mode: the same table, in a
 * panel that moves and resizes like the radio's.
 */
@Composable
fun TowerPanel(app: AppState, timing: SessionTiming, width: Float, height: Float) {
    val density = LocalDensity.current
    val bounds = app.towerHeightBounds()
    val widthRange = app.towerWidthRange(width)
    val maxTowerWidth = with(density) { (if ((app.towerColumnActive || app.tvLandscapeLayout)) bounds?.w ?: width else widthRange.endInclusive).toDp() }
    val minTowerWidth = with(density) { widthRange.start.toDp().coerceAtMost(maxTowerWidth) }
    val heightRange = app.towerHeightRange(height)
    val maxTowerHeight = with(density) { heightRange.endInclusive.toDp() }
    val scene=LocalPlanJScene.current
    val combined=LocalPlanJCombinedHwui.current
    val wantsHost=scene?.vector?.tower==PlanJProfileRegistry.TowerBackend.HWUI && !combined
    // Named HWUI profiles use the same embedded transport on every layout.
    // The explicit combined-window experiment retains its separate admission.
    val embedded=wantsHost
    val hostReason:String?=null
    val ownsBackdrop=false
    val rawReason=if(scene?.vector?.rawFor("tower")==true)null else "RAW_NOT_REQUESTED"
    TowerTextScale(app) {
        FloatingPanel(
            app, app.towerSpot, "", "Hide timing tower", app::toggleTower, width, height,
            maxWidth = maxTowerWidth, maxHeight = maxTowerHeight,
            minWidth = minTowerWidth,
            minHeight = with(density) { heightRange.start.toDp() },
            bounds = bounds,
            tower = true,
            opacity = app.towerOpacity,
            locked = app.towerLocked,
            onResizeFinished = app::finishTowerResize,
            contentOwnsBackdrop=ownsBackdrop,
        ) {
            CompositionLocalProvider(LocalPlanJRawReason provides rawReason){TimingTower(app, timing,hostReason,ownsBackdrop)}
        }
    }
}

@Composable
private fun TowerTextScale(app: AppState, content: @Composable () -> Unit) {
    val baseDensity = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(baseDensity.density, baseDensity.fontScale * app.towerFontScale),
        content = content,
    )
}

internal data class TowerSample(
    val rows: List<Pair<String, CardState>>,
    val header: TowerSessionHeaderData,
    val tyres: Map<String, Tyre?>,
    val speeds: Map<String, Pair<Int?, Int?>>,
    val normalizedSectors: Map<String, List<SectorCell?>> = emptyMap(),
    val preparedText: Map<String,TowerRowText> = emptyMap(),
) {
    /** Header/tyre-only changes do not alter the prepared row text inputs.
     * Identity is safe because the sampler publishes immutable components. */
    fun samePreparedTextInputs(other:TowerSample):Boolean =
        rows===other.rows && speeds===other.speeds && normalizedSectors===other.normalizedSectors

    /** A new polling epoch should not invalidate every visible row if the pixels are unchanged. */
    fun visuallyEquals(other: TowerSample): Boolean = rows == other.rows &&
        header == other.header && speeds == other.speeds && preparedText==other.preparedText &&
        normalizedSectors == other.normalizedSectors &&
        tyres.size == other.tyres.size && tyres.all { (number, tyre) ->
            val candidate = other.tyres[number]
            other.tyres.containsKey(number) && tyre?.compound == candidate?.compound &&
                tyre?.laps == candidate?.laps
        }
}

/** The timing card also tracks an onboard lap clock and gap. The tower has its own
 * interval/leader columns and never renders those two fields. Preserve unchanged row
 * identities on the worker so Compose can skip the row even when a neighbour changes.
 * Never feed these presentation snapshots back to the timing sampler or Cast producer. */
internal fun TowerSample.withStableTowerRows(prior: TowerSample?): TowerSample {
    if (prior == null || prior.rows === rows || prior.rows.size != rows.size) return this
    // Most ticks update onboard lap clocks only. Avoid allocating a whole
    // replacement row list unless at least one tower row actually changed.
    fun sameRow(slot: Int): Boolean {
        val old = prior.rows[slot]
        val next = rows[slot]
        if (old === next) return true
        val before = old.second
        val after = next.second
        return old.first == next.first && before.position == after.position &&
            before.positionChange == after.positionChange && before.retired == after.retired &&
            before.inPit == after.inPit && before.stopped == after.stopped &&
            before.ahead == after.ahead && before.toLeader == after.toLeader &&
            before.lastLap == after.lastLap && before.bestLap == after.bestLap &&
            before.sectors == after.sectors && before.lapSectors == after.lapSectors
    }
    val firstChange = rows.indices.firstOrNull { !sameRow(it) }
    val allSame = firstChange == null
    if (allSame && prior.header == header && prior.tyres === tyres &&
        prior.speeds === speeds && prior.normalizedSectors === normalizedSectors &&
        prior.preparedText == preparedText) return prior
    if (firstChange == null) return copy(rows = prior.rows)
    if (firstChange == 0 && (1 until rows.size).none(::sameRow)) return this
    return copy(rows = List(rows.size) { slot ->
        if (slot != firstChange && (slot < firstChange || sameRow(slot))) prior.rows[slot] else rows[slot]
    })
}

/** Live running order. The screen follows the same delayed picture clock as the map. */
@Composable
private fun TimingTower(app: AppState, timing: SessionTiming,admissionReason:String?="LAPTOP_HOST_NOT_ADMITTED",ownsBackdrop:Boolean=false) {
    androidx.compose.runtime.key(LocalPlanJScene.current?.hudMountKey?:0L){TimingTowerMounted(app,timing,admissionReason,ownsBackdrop)}
}

/** Observe the sampled inputs, including changes that landed during the worker
 * dispatch. A seek can change the epoch without moving the media timestamp. */
internal suspend fun HudMediaClock.awaitTowerChange(sampleEpoch: Long, mediaTime: Long,
    inputsChanged: () -> Boolean) {
    snapshotFlow {
        epoch.longValue != sampleEpoch || metadata.longValue != mediaTime || inputsChanged()
    }.first { it }
}

@Composable
private fun TimingTowerMounted(app:AppState,timing:SessionTiming,admissionReason:String?,ownsBackdrop:Boolean){
    LaunchedEffect(timing) { app.loadSpeeds(timing) }
    // Session-scoped worker owns the immutable display snapshots. Keep heavy
    // sampling off main, and do not publish unchanged frames to Compose.
    val nativeRequested = app.settings.nativeRustStitching
    val nativeTowerOrderCandidate = app.ordinaryNativeHud ||
        LocalPlanJScene.current?.vector?.nativeRetainedTowerCandidate == true
    // LiveTimingFeed publishes a NEW SessionTiming wrapper every two seconds.
    // A data revision is not a new viewer session. Keep the current rows and
    // LazyColumn mounted until the worker has a replacement from the same owner.
    val sessionOwner = timingOverlayKey(app.timingOverlayOwner, timing, timing.radioBase,
        timing.live, timing.startUtcMs)
    var sample by remember(app, sessionOwner) { mutableStateOf<TowerSample?>(null, androidx.compose.runtime.referentialEqualityPolicy()) }
    val mediaDrawClock = remember(app, sessionOwner) { TowerRowDrawClock(null) }
    // Retain old rows locally while sampling, but never certify them as the
    // new seek epoch in a baked Cast frame. Even visually equal rows must
    // acknowledge the current generation and timing source.
    var sampledEpoch by remember(app,sessionOwner){mutableStateOf<Long?>(null)}
    var sampledSource by remember(app,sessionOwner){mutableStateOf<SessionTiming?>(null)}
    val bakedTree=LocalBakedViewerRevisions.current
    if(bakedTree!=null){
        val token=remember(bakedTree,sessionOwner){Any()}
        val requiredTiming=rememberUpdatedState(timing)
        val ready={sampledEpoch==app.hudClockEpoch&&sampledSource===requiredTiming.value&&sample!=null}
        DisposableEffect(bakedTree,token){
            val role=bakedTree.allocateRole("tower-sample-epoch")
            val admitted=bakedTree.addSupplementalFrameOwner(token,role,{sampledEpoch.takeIf{ready()}},ready)
            onDispose{bakedTree.remove(token,admitted)}
        }
        LaunchedEffect(bakedTree,sampledEpoch,sampledSource){bakedTree.childChanged()}
    }
    val currentTiming by rememberUpdatedState(timing)
    val sharedHudClock=LocalHudMediaClock.current
    val sampleInterval = when {
        app.thermal >= 4 -> 1_000L
        app.thermal == 3 -> 650L
        app.constrainedTv && bakedTree == null -> 500L
        app.isTv -> 250L
        else -> 500L
    }
    LaunchedEffect(app, sessionOwner, nativeRequested,nativeTowerOrderCandidate,sharedHudClock,app.settings.speedUnit,timing.isRace,sampleInterval) {
        val probe = OverlayPerformanceProbe("phone-tv-tower-sample")
        var sampler = OverlayTowerSampler(currentTiming, probe, nativeRequested, nativeTowerOrderCandidate)
        val tvText=TowerVisibleTextCache(showPitInLast=currentTiming.isRace)
        val unit=app.settings.speedUnit
        var previousRaw:TowerSample?=null
        var previousPrepared:TowerSample?=null
        var previousDrivers:Map<String,DriverInfo>?=null
        try { while (true) {
            val sampleEpoch=app.hudClockEpoch
            if (sharedHudClock != null && sharedHudClock.epoch.longValue != sampleEpoch) {
                snapshotFlow { sharedHudClock.epoch.longValue == app.hudClockEpoch }.first { it }
                continue
            }
            val now = sharedHudClock?.metadata?.value ?: app.mapTimeMs() ?: 0L
            // Capture mutable Compose state on main before entering the worker.
            // Newly loaded speed data must still appear at a paused playhead.
            val source = currentTiming
            val speeds = source.speeds
            val next = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                android.os.Trace.beginSection("PitwallTowerSampleBuild")
                try {
                    val refreshed = !sampler.updateSource(source)
                    if (refreshed) {
                        sampler.close()
                        sampler = OverlayTowerSampler(source, probe, nativeRequested, nativeTowerOrderCandidate)
                    }
                    val mode = (if (nativeRequested) 1 else 0) + (if (nativeTowerOrderCandidate) 2 else 0)
                    val raw = source.sharedSamples.tower.read(sampleEpoch, now, mode, source.towerThroughUtc, speeds) {
                        sampler.sample(now, speeds)
                    }
                    if(raw===previousRaw && source.drivers===previousDrivers) checkNotNull(previousPrepared) else {
                        val prepared=if(previousRaw?.let(raw::samePreparedTextInputs)==true && source.drivers===previousDrivers) {
                            checkNotNull(previousPrepared).preparedText
                        } else {
                            tvText.beginFrame()
                            val text = buildMap(raw.rows.size) {
                                for ((number, state) in raw.rows) {
                                    val values = raw.speeds[number]
                                    put(number, tvText.prepare(number, source.drivers[number]?.tla ?: number, state,
                                        values?.first, values?.second, unit, raw.normalizedSectors[number]))
                                }
                            }
                            tvText.endFrame()
                            text
                        }
                        val prior = previousPrepared
                        val candidate = raw.copy(preparedText=prepared).withStableTowerRows(prior)
                        val result = when {
                            prior == null -> candidate
                            raw === previousRaw && prior.preparedText == prepared -> prior
                            refreshed && prior.visuallyEquals(candidate) -> prior
                            else -> candidate
                        }
                        previousRaw=raw;previousPrepared=result;previousDrivers=source.drivers
                        result
                    }
                }
                finally { android.os.Trace.endSection() }
            }
            // If a newer immutable timing publication arrived during sampling,
            // do not publish the superseded result over its current state.
            // The existing display survives until the next complete sample.
            if (app.hudClockEpoch==sampleEpoch && (sharedHudClock==null || sharedHudClock.epoch.value==sampleEpoch) &&
                currentTiming === source && (sample !== next || sampledEpoch != sampleEpoch || sampledSource !== source)) {
                // Source/epoch acknowledgement can change independently of displayed rows.
                mediaDrawClock.update(now)
                androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                    sample = next
                    sampledEpoch=sampleEpoch;sampledSource=source
                }
            }
            // Keep the existing rate cap, including during rapid paused seeks.
            delay(if (app.isTv && bakedTree == null && !app.castPlaybackHandedOff && !app.castingActive)
                app.tvHudPacing.towerMs(sampleInterval, System.nanoTime(),
                    app.constrainedTv && (app.mapMode != MapMode.OFF || app.tiles.size > 1)) else sampleInterval)
            if (sharedHudClock != null && !app.playing) {
                sharedHudClock.awaitTowerChange(sampleEpoch, now) {
                    app.playing || app.hudClockEpoch != sampleEpoch ||
                        currentTiming !== source || source.speeds !== speeds
                }
            }
        } } finally { sampler.close() }
    }
    val visible = sample ?: return
    val onTop = app.tiles.firstOrNull { it.id == app.bigTileIdForUi }?.channel?.racingNumber?.toString()
    val scene=LocalPlanJScene.current
    val vector=scene?.vector
    val backend=vector?.tower
    val wantsHost=backend==PlanJProfileRegistry.TowerBackend.HWUI&&!LocalPlanJCombinedHwui.current
    val embedded=wantsHost
    val hostReason=if(wantsHost&&!embedded)admissionReason else null
    if(wantsHost && hostReason!=null)androidx.compose.runtime.SideEffect{scene?.unavailable("tower",hostReason)}
    val rowsContent:@Composable ()->Unit={
        TimingTowerContents(timing.drivers, timing.isRace, visible.rows, visible.header, visible.tyres, visible.speeds,
            onTop, app.settings.speedUnit, app.layoutMode == LayoutMode.TV,
            normalizedSectors = visible.normalizedSectors, preparedText=visible.preparedText,
            rendererMode = backend?.rendererMode() ?: hudPanelMode(app.settings.overlayRendererMode,app.towerOpacity,interactive=app.arranging||app.isTv||app.towerOpacity!=1f),
            rowOffscreen=vector?.rowOffscreen?:true,publishedDrawClock = mediaDrawClock, onDriver = app::showOnboard)
    }
    // Both the embedded painter and the inline startup/failure painter use
    // the same complete group. Applying alpha to only the child SurfaceView
    // would otherwise produce a different blend from the original tower.
    val content:@Composable ()->Unit={
        if(ownsBackdrop)Box(Modifier.fillMaxSize().graphicsLayer{alpha=app.towerOpacity.coerceIn(0f,1f)}
            .clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha=.72f))){rowsContent()}
        else rowsContent()
    }
    if(embedded&&scene!=null){
        PlanJEmbeddedHwui("tower",scene,"HWUI","composition=${if(vector?.panel==PlanJProfileRegistry.PanelStrategy.COMBINED)"shared_window_layers" else "embedded_panel"} rowOffscreen=${vector?.rowOffscreen} fineTower=${if(vector?.fineTower==true)"INACTIVE_HWUI" else "OFF"}",content=content)
    }else content()
}

/** The phone and TV receiver use this same table; receiver data is already sampled on the phone. */
@Composable
internal fun TimingTowerContents(
    drivers: Map<String, DriverInfo>, isRace: Boolean, rows: List<Pair<String, CardState>>, header: TowerSessionHeaderData,
    tyres: Map<String, Tyre?>, speeds: Map<String, Pair<Int?, Int?>>, onTop: String?,
    speedUnit: String, tvLayout: Boolean, normalizedSectors: Map<String, List<SectorCell?>> = emptyMap(),
    rendererMode: OverlayRendererMode = OverlayRendererMode.COMPOSE,
    preparedText: Map<String,TowerRowText> = emptyMap(),
    rowOffscreen: Boolean = true,
    sampleMediaTimeMs: Long? = null,
    publishedDrawClock: TowerRowDrawClock? = null,
    proofScrollIdle: ((Boolean)->Unit)? = null,
    onDriver: (String) -> Unit,
) {
    val television = rememberControlTv()
    val currentOnDriver = rememberUpdatedState(onDriver)
    // Sort driver controls within their panel. Map updates and the video
    // chrome no longer share the same accessibility traversal group.
    BoxWithConstraints(Modifier.fillMaxSize().semantics { isTraversalGroup = true }) {
        // The table is 361dp wide, plus its 18dp side padding. Scale its layout with the panel
        // so S1/S2/S3 and the tyre column remain inside the visible window when it is narrowed.
        // Let the 1/3 landscape sidebar shrink the complete table rather than clip its last columns.
        // The text-size setting remains available when the sidebar is especially narrow.
        val baseDensity = LocalDensity.current
        val contentScale = (maxWidth.value / 379f).coerceIn(0.25f, if (television) 1.75f else 1.25f)
        CompositionLocalProvider(
            LocalDensity provides remember(baseDensity, contentScale) {
                Density(baseDensity.density * contentScale, baseDensity.fontScale)
            }
        ) {
            val listState = rememberLazyListState()
            val rowDrawClock = publishedDrawClock ?: remember { TowerRowDrawClock(sampleMediaTimeMs) }
            if (publishedDrawClock == null) androidx.compose.runtime.SideEffect { rowDrawClock.update(sampleMediaTimeMs) }
            if(proofScrollIdle!=null){
                val idle=!listState.isScrollInProgress
                androidx.compose.runtime.SideEffect{proofScrollIdle(idle)}
            }
            // One bounded histogram for the entire visible tower, not one log per row.
            // Same renderer and probe contract on phone and Pitwall Cast receiver.
            val rowDrawProbe = remember(television) {
                OverlayPerformanceProbe(if (television) "tv-tower-row-draw" else "phone-tower-row-draw")
            }
            val rowCount = rows.size
            val scrollHint by remember(listState, rowCount) {
                derivedStateOf {
                    val visible = listState.layoutInfo.visibleItemsInfo
                    val first = visible.firstOrNull()?.index?.plus(1) ?: 0
                    val last = visible.lastOrNull()?.index?.plus(1) ?: 0
                    when {
                        first == 0 -> "${rowCount} DRIVERS"
                        first == 1 && last >= rowCount -> "${rowCount} DRIVERS"
                        first > 1 && last < rowCount -> "↑↓ $first–$last / ${rowCount} · SCROLL"
                        first > 1 -> "↑ $first–$last / ${rowCount} · SCROLL"
                        last < rowCount -> "↓ $first–$last / ${rowCount} · SCROLL"
                        else -> "${rowCount} DRIVERS"
                    }
                }
            }
            val minimumRowHeight = if (tvLayout) 16f else 20f
            val rowHeight = if (rows.isEmpty()) ROW_HEIGHT else {
                // The TV preset uses a compact broadcast tower so more of the field is visible.
                // On other layouts preserve the existing minimum for touch readability.
                ((maxHeight.value / contentScale - 67f) / rows.size)
                    .coerceIn((minimumRowHeight / contentScale).coerceAtMost(ROW_HEIGHT.value), ROW_HEIGHT.value).dp
            }
            val planJ=LocalPlanJScene.current
            var nativeFailed by remember(rendererMode,planJ?.generation) { mutableStateOf(false) }
            var rawInteraction by remember(rendererMode,planJ?.generation) { mutableStateOf(false) }
            // Production raw surfaces yield to the normal clickable/scrollable
            // tower during interaction and may return once scrolling settles.
            // Do not change the historical research-only path.
            if(planJ==null && OverlayAtlasExperiment.rawSurface){
                LaunchedEffect(rawInteraction,listState.isScrollInProgress){
                    if(rawInteraction&&!listState.isScrollInProgress){delay(500L);rawInteraction=false}
                }
            }
            val bakedOwned=LocalBakedViewerRevisions.current!=null
            // The actual panel backdrop and each visible row's interaction
            // owner are now registered separately; no blanket unknown layer.
            val alternate = (rendererMode != OverlayRendererMode.COMPOSE || bakedOwned) && !nativeFailed && !rawInteraction && !LocalHudRawSuppressed.current
            val density=LocalDensity.current
            val direction=LocalLayoutDirection.current
            val fine=planJ?.vector?.fineTower?:OverlayAtlasExperiment.fineTower
            val cache=if(alternate)remember(density,direction,fine,isRace){TowerSpriteCache(density,direction,fine,isRace)}else null
            val rowTextWidths=remember(density,direction) { TowerTextWidthCache(capacity=512) }
            val panelWidth=with(baseDensity){maxWidth.toPx()}
            val panelHeight=with(baseDensity){maxHeight.toPx()}
            val rawReason=LocalPlanJRawReason.current
            val requestedRaw=planJ?.vector?.rawFor("tower")==true
            val requestedFull=if(planJ!=null)requestedRaw&&rawReason==null&&planJ.vector?.fullRawTower==true else OverlayAtlasExperiment.rawSurface&&OverlayAtlasExperiment.completeRawTower
            val rawFits=panelWidth>0f && panelHeight>0f && panelWidth*panelHeight<=1024f*1024f
            val rawComplete=alternate && (bakedOwned || (rendererMode==OverlayRendererMode.GLES && requestedFull)) && rawFits
            val rawMarkers=requestedRaw&&rawReason==null&&!requestedFull&&rawFits&&!rawInteraction
            if(requestedRaw&&(rawReason!=null||!rawFits||rawInteraction))androidx.compose.runtime.SideEffect{planJ?.unavailable("tower",rawReason?:if(rawInteraction)"RAW_TOWER_INTERACTION" else "RAW_TOWER_BUDGET")}
            if(bakedOwned&&!rawComplete)BakedUnknownLayer()
            var rawPresented by remember(rawComplete,rawMarkers,LocalHudCombinedRaw.current){mutableStateOf(false)}
            val fullVisible=rawComplete&&rawPresented
            val capture=if(rawComplete)remember(density,direction){HudTowerTextCapture(density,direction)}else null
            androidx.compose.runtime.SideEffect{capture?.suppressVisuals=fullVisible}
            Box(Modifier.fillMaxSize().then(if(capture!=null)Modifier.onGloballyPositioned{capture.origin(it)}else Modifier)
                .then(if(rawComplete&&!bakedOwned&&planJ==null)Modifier.pointerInput(Unit){
                    awaitEachGesture{
                        awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                        while(awaitPointerEvent(PointerEventPass.Final).changes.any{it.pressed}){}
                        rawInteraction=true
                    }
                }else Modifier)) {
            Column(Modifier.fillMaxSize().padding(start = 12.dp, end = 6.dp)) {
                TowerSessionHeader(header,capture)
                TowerHeader(capture)
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().then(
                    if(capture!=null)Modifier.onGloballyPositioned{capture.rows(it)}else Modifier)) {
                    if (alternate && !rawComplete && cache!=null) {
                        // Header-only and unrelated recompositions must not dirty all rows.
                        val source = remember(cache, listState, drivers, rows, tyres, speeds,
                            speedUnit, onTop, normalizedSectors, preparedText, rowHeight, rowDrawClock) {
                            val layout = OverlayLayoutRevision()
                            OverlaySpriteSource({ layout.observe(listState.layoutInfo) }) { _, width, height ->
                            val out = ArrayList<OverlaySpritePlacement>()
                            cache.beginFrame()
                            for (item in listState.layoutInfo.visibleItemsInfo) {
                                val (number, state) = rows.getOrNull(item.index) ?: continue
                                if (item.key != item.index) continue
                                cache.append(out, width, item.size, item.offset, drivers[number], number,
                                    state, tyres[number], speeds[number]?.first, speeds[number]?.second,
                                    speedUnit, number == onTop, normalizedSectors[number], preparedText[number], stripeSlot = item.index)
                            }
                            cache.endFrame()
                                OverlaySpriteFrame(width, height, out)
                            }.withMediaTime{rowDrawClock.read()}
                        }
                        OverlayMarkerHost(rendererMode, Modifier.fillMaxSize(), source, role = "tower",onRawPresented={rawPresented=it}) { rawPresented=false;nativeFailed = true }
                    }
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    // Anchor the viewport to classification slots, never driver identity.
                    // A lead change must replace P1 in place, not scroll to the old leader.
                    items(count = rows.size, key = { it }) { slot ->
                        val (number, state) = rows[slot]
                        val telemetry = speeds[number]
                        val kmh = telemetry?.first
                        val gear = telemetry?.second
                        // Use the same single-Canvas row on phone and TV. The previous phone
                        // branch built hundreds of nested Text/Row/Canvas layout nodes on each
                        // timing sample. The native row preserves the broadcast columns,
                        // clickable driver, tyre and sectors, and one TalkBack semantics node.
                        val openOnboard = remember(number) { { currentOnDriver.value(number) } }
                        TvTowerRow(drivers[number], number, state, tyres[number], kmh, gear,
                            speedUnit, number == onTop, rowHeight, rowDrawProbe, normalizedSectors[number], renderContent = !alternate||((rawComplete||rawMarkers)&&!rawPresented), rowOffscreen = rowOffscreen, showPitInLast=isRace, preparedText=preparedText[number],
                            onVisualInteraction=if(rawComplete&&!bakedOwned&&planJ==null)({rawInteraction=true})else null,
                            drawClock=rowDrawClock, stripeSlot=slot, widthCache=rowTextWidths,
                            television = television, bakedOwned = bakedOwned, onClick = openOnboard)
                    }
                }
                }
                if (rows.isNotEmpty()) {
                    TowerCapturedText(
                        scrollHint,
                        style = cell.copy(fontSize = 6.sp, color = Ink.secondary),
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth().padding(end = 6.dp, top = 2.dp, bottom = 2.dp),
                        capture=capture,captureKey="scroll",
                    )
                }
            }
            if(capture!=null && cache!=null) {
                val keys=remember(header.weather.size,rows.isNotEmpty()) {
                    listOf("session","track","counter")+header.weather.indices.map{"weather-$it"}+
                        (0..7).map{"heading-$it"}+(if(rows.isNotEmpty())listOf("scroll")else emptyList())
                }
                val source=remember(cache,capture,listState,drivers,rows,tyres,speeds,speedUnit,onTop,
                    normalizedSectors,preparedText,rowHeight,keys,rowDrawClock) {
                    val layout=OverlayLayoutRevision()
                    var lastLayout=-1L;var lastText=-1L;var revision=0L
                    OverlaySpriteSource({
                        val current=layout.observe(listState.layoutInfo)
                        if(current!=lastLayout||capture.revision!=lastText){
                            lastLayout=current;lastText=capture.revision;revision++
                        }
                        revision
                    }) {_,width,height ->
                        val out=ArrayList<OverlaySpritePlacement>()
                        val bounds=capture.rowsBounds()
                        if(bounds!=null && capture.append(keys,out)) {
                            val rowStart=out.size
                            cache.beginFrame()
                            for(item in listState.layoutInfo.visibleItemsInfo) {
                                val (number,state)=rows.getOrNull(item.index)?:continue
                                if(item.key!=item.index)continue
                                cache.append(out,(bounds.right-bounds.left).toInt().coerceAtLeast(1),
                                    item.size,item.offset,drivers[number],number,state,tyres[number],
                                    speeds[number]?.first,speeds[number]?.second,speedUnit,number==onTop,
                                    normalizedSectors[number],preparedText[number], stripeSlot = item.index)
                            }
                            cache.endFrame()
                            for (index in rowStart until out.size) {
                                val placement=out[index]
                                out[index]=placement.copy(x=placement.x+bounds.left,y=placement.y+bounds.top,clip=bounds)
                            }
                        }
                        OverlaySpriteFrame(width,height,out,ready=out.isNotEmpty())
                    }.withMediaTime{rowDrawClock.read()}
                }
                if(bakedOwned)BakedOwnedSpriteCanvas("tower",Modifier.fillMaxSize(),source,visible=fullVisible,onReady={rawPresented=it}){rawPresented=false;nativeFailed=true}
                else OverlayMarkerHost(rendererMode,Modifier.fillMaxSize().zIndex(-1f),source,role="tower-full-raw",rawRequired=true,onRawPresented={rawPresented=it}){
                    rawPresented=false;nativeFailed=true
                }
            }
            }
        }
    }
}

private val TOWER_WIND_DIRECTIONS = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")

/** Compact session/track strip, like the header on the F1 timing screen. */
internal fun towerSessionHeader(timing: SessionTiming, now: Long,
    nativeRequested: Boolean = false, sampledLap: Int? = null,
    sampledWeather: WeatherReading? = null, sampledHeader: Boolean = false,
    textCache:TowerHeaderTextCache?=null): TowerSessionHeaderData {
    val flag = timing.flags.at(now, nativeRequested)
    val trackLabel = flag.caption(now) ?: "Track clear"
    val trackColor = when {
        flag.track == TrackCondition.RED -> Color(0xFFFF453A)
        flag.track.safetyCar || flag.track == TrackCondition.VSC || flag.track == TrackCondition.VSC_ENDING -> Color(0xFFFFD60A)
        else -> Color(0xFF30D158)
    }
    val currentLap = timing.currentLap ?: if (sampledHeader) sampledLap else timing.laps.values.maxOfOrNull { it.lapAt(now) ?: -1 }?.takeIf { it >= 0 }
    val counter = if (timing.isRace && currentLap != null) {
        textCache?.raceCounter(currentLap,timing.totalLaps) ?: "L${currentLap}/${timing.totalLaps ?: "–"}"
    } else {
        timing.clock.at(now)?.let { reading ->
            val seconds = (reading.remainingMs + 999) / 1000
            val clock = textCache?.clock(seconds) ?: "%02d:%02d".format(seconds / 60, seconds % 60)
            val part = reading.part?.takeIf { timing.showsPushLaps }
                ?.let { (if (timing.name.contains("Sprint", ignoreCase = true)) "SQ" else "Q") + it + " " }
                .orEmpty()
            part + clock
        }.orEmpty()
    }
    val weather = if (sampledHeader) sampledWeather else timing.weather.at(now)
    return TowerSessionHeaderData(timing.name.uppercase(), trackLabel.uppercase(), trackColor,
        counter,textCache?.weather(weather)?:formatTowerWeather(weather))
}

internal fun formatTowerWeather(weather:WeatherReading?):List<String> {
    val directions = TOWER_WIND_DIRECTIONS
    val windDirection = weather?.windDirectionDegrees?.let {
        directions[((it / 22.5 + 0.5).toInt()).mod(16)]
    }.orEmpty()
    val wind = weather?.windSpeedMps?.let { "W ${"%.1f".format(it * 3.6)} ${windDirection}" } ?: "W –"
    val trackTemp = weather?.trackTempC?.let { "T ${"%.1f".format(it)}°" } ?: "T –"
    val airTemp = weather?.airTempC?.let { "A ${"%.1f".format(it)}°" } ?: "A –"
    val humidity = weather?.humidityPct?.let { "H ${"%.1f".format(it)}%" } ?: "H –"
    val pressure = weather?.pressureHpa?.let { "P ${"%.1f".format(it)}" } ?: "P –"
    val rain = when (weather?.raining) {
        true -> "RAIN"
        false -> "DRY"
        null -> "RAIN –"
    }
    return listOf(wind, trackTemp, airTemp, humidity, pressure, rain)
}

internal data class TowerSessionHeaderData(val name: String, val track: String,
    val color: Color, val counter: String, val weather: List<String>)

@Composable
internal fun TowerSessionHeader(header: TowerSessionHeaderData,capture:HudTowerTextCapture?=null) {
    Column(Modifier.fillMaxWidth().height(36.dp)) {
        Row(
            Modifier.fillMaxWidth().height(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TowerCapturedText(
                header.name,
                capture=capture,captureKey="session",
                style = cell.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Ink.secondary),
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            TowerCapturedText(
                header.track,
                capture=capture,captureKey="track",
                style = cell.copy(fontSize = 8.sp, fontWeight = FontWeight.Bold, color = header.color),
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 5.dp),
            )
            TowerCapturedText(
                header.counter,
                capture=capture,captureKey="counter",
                style = cell.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                textAlign = TextAlign.End,
                maxLines = 1,
            )
        }
        Row(
            Modifier.fillMaxWidth().height(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            header.weather.forEachIndexed { index,value ->
                TowerCapturedText(
                    value,capture=capture,captureKey="weather-$index",
                    style = cell.copy(fontSize = 7.sp, color = Ink.secondary),
                    maxLines = 1,
                )
            }
        }
    }
}

/** Narrow headings aligned to the broadcast-style row columns. */
@Composable
internal fun TowerHeader(capture:HudTowerTextCapture?=null) {
    Row(
        Modifier.fillMaxWidth().height(19.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Header("POS / DRV", 64.dp, TextAlign.Start,capture=capture,captureKey="heading-0")
        Header("GEAR", 30.dp,capture=capture,captureKey="heading-1")
        Header("LAST / BEST", 62.dp,capture=capture,captureKey="heading-2")
        Header("INT / LDR", 46.dp,capture=capture,captureKey="heading-3")
        Header("S1", 43.dp,capture=capture,captureKey="heading-4")
        Header("S2", 43.dp,capture=capture,captureKey="heading-5")
        Header("S3", 43.dp,capture=capture,captureKey="heading-6")
        Header("TYR", 30.dp,capture=capture,captureKey="heading-7")
    }
}

/** One dense live row: order, gear/speed, lap times, gaps, three sector strips and tyre age. */
@Composable
fun TowerRow(
    timing: SessionTiming,
    number: String,
    state: CardState,
    tyre: Tyre?,
    kmh: Int? = null,
    gear: Int? = null,
    speedUnit: String = Settings.KMH,
    highlight: Boolean,
    rowHeight: Dp = ROW_HEIGHT,
    onClick: () -> Unit,
) {
    val driver = timing.drivers[number]
    val teamColor = driver?.color?.let { Color(it) } ?: Color.White
    val last = state.lastLap
    val best = state.bestLap
    // Hundreds of fast-changing Text semantics nodes previously forced a full
    // accessibility-tree diff on nearly every timing sample. Keep one actionable
    // row summary; do not recompute it for speed, gear or micro-sector changes.
    val summary = remember(driver?.tla, number, state.position, state.inPit, state.retired, state.stopped,
        last?.time, best?.time, state.ahead, state.toLeader, tyre?.compound, tyre?.laps) {
        TowerAccessibilitySummary.prepare(driver?.tla ?: number, state, tyre)
    }
    Row(
        Modifier
            .height(rowHeight)
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(
                when {
                    highlight -> Color.White.copy(alpha = 0.12f)
                    state.retired -> Color.White.copy(alpha = 0.025f)
                    else -> Color.Transparent
                }
            )
            .pressable(scaleTo = 0.99f, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = summary
                role = Role.Button
                onClick(label = "Open driver details") { onClick(); true }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.width(64.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.width(18.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    state.position?.toString() ?: "–",
                    style = cell.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                    textAlign = TextAlign.End,
                )
                state.positionChange?.takeIf { timing.isRace && it != 0 }?.let { change ->
                    val gained = change > 0
                    Text(
                        "${if (gained) "▲" else "▼"}${if (gained) change else -change}",
                        style = cell.copy(fontSize = 6.sp, color = if (gained) Color(0xFF30D158) else Color(0xFFFF453A)),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier.width(42.dp).height(23.dp).clip(RoundedCornerShape(3.dp)).background(teamColor),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    driver?.tla ?: number,
                    style = cell.copy(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Black),
                    maxLines = 1,
                )
            }
        }
        Column(
            Modifier.width(30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(19.dp).border(1.5.dp, Color(0xFF28A8F8), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    gear?.let { if (it == 0) "N" else it.toString() } ?: "–",
                    style = cell.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                )
            }
            Text(
                kmh?.let { speedIn(it, speedUnit) }?.toString() ?: "–",
                style = cell.copy(fontSize = 8.sp, color = Ink.secondary),
                maxLines = 1,
            )
        }
        Column(
            Modifier.width(62.dp).padding(start = 2.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("LAST", style = cell.copy(fontSize = 6.sp, color = Ink.secondary), modifier = Modifier.width(19.dp))
                Text(
                    TowerTimedLapPolicy.display(state,timing.isRace),
                    style = cell.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = if (state.inPit && timing.isRace) Color(0xFFFF453A) else lapColor(last?.pace)),
                    maxLines = 1,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("BEST", style = cell.copy(fontSize = 6.sp, color = Ink.secondary), modifier = Modifier.width(19.dp))
                Text(
                    best?.time?.ifBlank { "–" } ?: "–",
                    style = cell.copy(fontSize = 9.sp, color = lapColor(best?.pace)),
                    maxLines = 1,
                )
            }
        }
        Column(
            Modifier.width(46.dp).padding(start = 2.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("INT", style = cell.copy(fontSize = 6.sp, color = Ink.secondary), modifier = Modifier.width(14.dp))
                Text(state.ahead ?: "–", style = cell.copy(fontSize = 8.sp), maxLines = 1)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("LDR", style = cell.copy(fontSize = 6.sp, color = Ink.secondary), modifier = Modifier.width(14.dp))
                Text(state.toLeader ?: "–", style = cell.copy(fontSize = 8.sp, color = Ink.secondary), maxLines = 1)
            }
        }
        repeat(3) { index ->
            val sector = state.towerSector(index)
            TowerSector(sector)
        }
        Column(
            Modifier.width(30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (tyre != null) {
                TyreMark(tyre.compound)
                Text(tyre.laps.toString(), style = cell.copy(fontSize = 7.sp, color = Ink.secondary), maxLines = 1)
            } else {
                Text("–", style = cell.copy(fontSize = 9.sp, color = Ink.tertiary))
            }
        }
    }
}

/** A sector value with its official purple/green/yellow comparison and live micro-sector strip. */
@Composable
private fun TowerSector(sector: SectorCell?) {
    Column(
        Modifier.width(43.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val segments = sector?.segments.orEmpty()
        Canvas(Modifier.fillMaxWidth().height(8.dp)) {
            val count = segments.size.takeIf { it > 0 } ?: 5
            val gap = minOf(1.dp.toPx(), size.width / (2 * count))
            val width = (size.width - (count - 1) * gap) / count
            val height = if (segments.isEmpty()) 6.dp.toPx() else size.height
            val radius = CornerRadius(minOf(1.dp.toPx(), width / 2))
            repeat(count) { index ->
                drawRoundRect(
                    color = segmentColor(segments.getOrNull(index) ?: 0),
                    topLeft = Offset(index * (width + gap), size.height - height),
                    size = Size(width, height),
                    cornerRadius = radius,
                )
            }
        }
        Text(
            sector?.time?.ifBlank { "–" } ?: "–",
            style = cell.copy(fontSize = 8.sp, color = lapColor(sector?.pace)),
            maxLines = 1,
        )
    }
}

internal fun segmentColor(status: Int) = when (status) {
    2048, 2052 -> Color(0xFFFFD60A) // Yellow
    2049 -> Color(0xFF30D158) // Personal best
    2051 -> Color(0xFFBF5AF2) // Session best
    2064 -> Color(0xFF28A8F8) // Pit lane
    else -> Color.White.copy(alpha = 0.10f)
}

/** The tyre as on the broadcast: a ring in the compound's colour with its letter. */
@Composable
private fun TyreMark(compound: String) {
    val color = TYRE_COLORS[compound] ?: Ink.secondary
    Box(
        Modifier.size(16.dp).border(1.5.dp, color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(compound.take(1), style = cell.copy(color = color, fontSize = 8.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun Header(text: String, width: Dp, align: TextAlign = TextAlign.End,
    capture:HudTowerTextCapture?=null,captureKey:String="") {
    TowerCapturedText(text, style = Type.caption.copy(fontSize = 7.sp), textAlign = align,
        maxLines = 1, modifier = Modifier.width(width),capture=capture,captureKey=captureKey)
}

internal fun lapColor(pace: Pace?) = when (pace) {
    Pace.PURPLE -> Color(0xFFBF5AF2)
    Pace.GREEN -> Color(0xFF30D158)
    else -> Color.White
}

/** The one-time question when the phone is first held half-open like a laptop. */
@Composable
fun LaptopPrompt(app: AppState) {
    if (!app.laptopPromptOpen) return
    Dialog(onDismissRequest = { app.answerLaptopPrompt(false) }) {
        Column(
            Modifier
                .widthIn(max = 440.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .padding(24.dp)
        ) {
            Text("Laptop mode?", style = Type.title2)
            Text(
                "With the phone half-open like this, the stream can sit on the top half and the timing tower and track map on the bottom half. You can turn this on or off any time in Layout.",
                style = Type.subhead,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                SecondaryButton("No thanks") { app.answerLaptopPrompt(false) }
                PrimaryButton("Use laptop mode") { app.answerLaptopPrompt(true) }
            }
        }
    }
}

/** "F1 LIVE" as "F1 Live", "INTERNATIONAL" as "International". */
private fun broadcastName(channel: Channel) = channel.title.split(" ").joinToString(" ") { word ->
    if (word.length <= 2) word.uppercase() else word.lowercase().replaceFirstChar { it.uppercase() }
}

/** The floating tower's size until it's resized: every column, and about ten drivers. */
private val TOWER_HEIGHT = 720.dp
