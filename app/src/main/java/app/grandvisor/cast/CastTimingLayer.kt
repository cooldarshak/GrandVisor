package app.grandvisor.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.grandvisor.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import kotlin.math.min
import kotlin.math.roundToInt

/** Native UI overlays share the source window canvas and the receiver's playback clock. */
@Composable
internal fun CastTimingLayer(state: CastTimingReceiver, canvasWidth: Float, canvasHeight: Float, positionMs: () -> Long,
                             onDriver: (String, String) -> Unit, onDrawn: (Int, Int) -> Unit,
                             nativeRequested: Boolean = false, playbackReady: () -> Boolean = { true },
                             receiverSettings:Settings?=null) {
    // Counts are read in draw, not composition. Pitwall Cast's packet/UI contract
    // is unchanged; this records receiver-specific render costs every five seconds.
    val drawProbe = remember(state) {
        app.grandvisor.OverlayPerformanceProbe("pitwall-cast-receiver-overlay-draw")
    }
    val counts by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) {
            val frame = state.frame
            val geometry = state.geometry
            val tower = state.towerFrame
            val rows = if (tower?.tower != null && state.towerGeometry != null)
                (state.currentTable ?: tower.table).rows.size else 0
            val cars = when {
                frame == null || geometry == null || frame.geometryId != geometry.id -> 0
                frame.mapMode == MapMode.OFF -> 0
                frame.mapMode.inWindow && frame.map == null -> 0
                frame.mapMode == MapMode.PIT -> frame.circle?.ring?.size ?: 0
                geometry.timing.outline.size < 4 -> 0
                else -> frame.cars.size
            }
            rows to cars
        }
    }
    // Only the native Pitwall receiver supplies its own device Settings.
    // External displays continue using their existing independently owned route.
    val mount=if(receiverSettings!=null)rememberPlanJMount(receiverSettings,true)else null
    val scene=if(mount!=null&&receiverSettings!=null){
        var retry by remember(mount){mutableStateOf(0)}
        val owner=remember(receiverSettings,mount,retry){PlanJScene(mount.selection,receiverSettings,mount.transitional,mount.attempt)}
        DisposableEffect(owner){owner.attach();onDispose{owner.close()}}
        LaunchedEffect(owner,owner.rollback){
            val failure=owner.rollback
            if(failure!=null){
                val retired=awaitPlanJHudRetirement()
                owner.restoreAfterRetirement(retired)
                if(retired&&!mount.transitional&&retry<2&&
                    (failure.endsWith("FIRST_DRAW_TIMEOUT")||failure.endsWith("GL_WORKER_FAILURE")||failure.endsWith("RAW_TEXTURE_FAILURE"))){
                    delay(250)
                    if(receiverSettings.planJRequestEpoch==mount.attempt&&receiverSettings.planJSelection==mount.selection)retry++
                }
            }
        }
        val requested by remember(state){
            derivedStateOf{
                buildSet<String>{
                    if(state.frame?.mapMode?.let{it!=MapMode.OFF}==true)add("map")
                    if(state.towerFrame?.tower!=null)add("tower")
                }
            }
        }
        val ready by remember(state){
            derivedStateOf{buildSet<String>{
                val f=state.frame
                if(f!=null&&f.mapMode!=MapMode.OFF&&state.geometry?.id==f.geometryId&&
                    (!f.mapMode.inWindow||f.map!=null)&&f.cars.isNotEmpty())add("map")
                val tower=state.towerFrame
                if(tower?.tower!=null&&state.towerGeometry?.id==tower.geometryId&&
                    (state.currentTable?:tower.table).rows.isNotEmpty())add("tower")
            }}
        }
        val excluded by remember(state,mount){
            derivedStateOf{receiverExcludedRoles(mount.selection.vector,state.frame?.mapMode,requested)}
        }
        SideEffect{
            owner.configure(ready-excluded,app.grandvisor.PlanJReceiverWorkload,requested,excluded)
        }
        owner
    }else null
    CompositionLocalProvider(LocalPlanJScene provides scene,LocalPlanIHudOptions provides (scene?.options?:LocalPlanIHudOptions.current),
        LocalPlanJRawReason provides "RAW_NOT_REQUESTED"){
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = constraints.maxWidth / canvasWidth
        Box(Modifier.fillMaxSize().drawWithContent {
            val sampled = drawProbe.wantsSample()
            val startedNs = if (sampled) System.nanoTime() else 0L
            drawContent()
            val (rows, cars) = counts
            if (sampled) drawProbe.record(System.nanoTime() - startedNs, rows + cars, rows + cars)
            onDrawn(rows, cars)
        }) {
            key(scene?.hudMountKey?:0L,scene?.vector){
                ReceiverTower(state, scale, onDriver)
                ReceiverTrack(state, canvasWidth, canvasHeight, scale, positionMs, onDriver, nativeRequested)
            }
        }
        // This layer fills the fitted picture, including when the display letterboxes it.
        ReceiverOvertakes(state, positionMs, playbackReady, Modifier.align(Alignment.TopCenter)
            .padding(top = maxOf(12.dp, maxHeight * 0.03f), start = maxWidth * 0.05f, end = maxWidth * 0.05f)
            .fillMaxWidth())
    }
    }
}

/** Like the local viewer, combined profiles use independent panel layers
 * with one receiver video clock, never a topmost surface covering video.
 * Pit circle is a different workload and remains outside Track Map proof. */
internal fun receiverExcludedRoles(vector:PlanJProfileRegistry.Vector?,mode:MapMode?,requested:Set<String>):Set<String> =
    if(vector==null)emptySet() else requested.filterTo(mutableSetOf()){role->
        role=="map"&&mode==MapMode.PIT
    }

internal fun receiverRawReason(vector:PlanJProfileRegistry.Vector?,role:String):String? =
    if(vector?.rawFor(role)==true)null else "RAW_NOT_REQUESTED"

private data class TowerFrame(
    val panel: CastTimingProtocol.Panel, val geometryId: String,
    val table: CastTimingProtocol.Table, val header: TowerSessionHeaderData,
    val density: Float, val fontScale: Float, val towerFontScale: Float, val opacity: Float,
    val headerPx: Float, val onTop: String?, val speedUnit: String, val tvLayout: Boolean, val emptyMessage: String?, val explicitMapPolicy:Boolean,
)

private data class PreparedReceiverTower(val table:CastTimingProtocol.Table,val text:Map<String,TowerRowText>)

/** Conflate tables on a single worker-owned cache. A seek/geometry change
 * retires its owner. Publish text and table together; never mix driver text
 * from an old table with classification slots from a new one. */
@Composable
private fun rememberPreparedReceiverTower(timing:SessionTiming,table:CastTimingProtocol.Table,
    speedUnit:String,epoch:Long):PreparedReceiverTower? {
    val latest=rememberUpdatedState(table)
    var prepared by remember(timing,speedUnit,epoch){mutableStateOf<PreparedReceiverTower?>(null)}
    LaunchedEffect(timing,speedUnit,epoch){
        val cache=TowerVisibleTextCache(showPitInLast=timing.isRace)
        snapshotFlow{latest.value}.conflate().collect{next->
            val result=withContext(Dispatchers.Default){
                cache.beginFrame()
                try{
                    val text=next.rows.associate{(number,row)->
                        number to cache.prepare(number,timing.drivers[number]?.tla?:number,row,
                            next.speeds[number]?.first,next.speeds[number]?.second,speedUnit,null)
                    }
                    PreparedReceiverTower(next,text)
                }finally{cache.endFrame()}
            }
            prepared=result
        }
    }
    return prepared
}

/** Car motion packets update the map independently of table publication. */
@Composable
private fun ReceiverTower(state: CastTimingReceiver, scale: Float, onDriver: (String, String) -> Unit) {
    val tower by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) {
            val f = state.towerFrame ?: return@derivedStateOf null
            val p = f.tower ?: return@derivedStateOf null
            val updatedTable = state.currentTable ?: f.table
            TowerFrame(p, f.geometryId, updatedTable, f.header, f.density, f.fontScale, f.towerFontScale, f.towerOpacity,
                f.towerHeaderPx, f.onTop, f.speedUnit, f.tvLayout, f.message.takeIf { updatedTable.rows.isEmpty() },f.mapDriverSelection!=null)
        }
    }
    val f = tower ?: return
    val timing = state.towerGeometry?.takeIf { it.id == f.geometryId }?.timing ?: return
    // Never paint last generation's ranks beneath the latest draw receipt.
    // Use ordinary current-row formatting until the matching cache is ready.
    val prepared=rememberPreparedReceiverTower(timing,f.table,f.speedUnit,state.clockEpoch)
        ?.takeIf { it.table == f.table }
    val visibleTable=f.table
    val density = Density(f.density * scale, f.fontScale * f.towerFontScale)
    CompositionLocalProvider(LocalDensity provides density) {
        Box(Modifier.offset { IntOffset((f.panel.x * scale).roundToInt(), (f.panel.y * scale).roundToInt()) }
            .requiredSize((f.panel.width / f.density).dp, (f.panel.height / f.density).dp)
            .graphicsLayer {
                alpha = f.opacity
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = .72f))
            .padding(top = (f.headerPx / f.density).dp)) {
            if (f.table.rows.isEmpty()) {
                Text(f.emptyMessage ?: "Waiting for timing rows…", style = Type.footnote, modifier = Modifier.padding(12.dp))
            } else {
                val scene=LocalPlanJScene.current
                val vector=scene?.vector
                val backend=vector?.tower
                val legacy=OverlayRendererMode.fromPreference(receiverRendererPreference(LocalContext.current))
                val content:@Composable ()->Unit={
                    TimingTowerContents(timing.drivers,timing.isRace, visibleTable.rows, f.header, visibleTable.tyres, visibleTable.speeds,
                        f.onTop, f.speedUnit, f.tvLayout, rendererMode=backend?.rendererMode()?:legacy,
                        preparedText=prepared?.text.orEmpty(),rowOffscreen=vector?.rowOffscreen?:true) { onDriver(it, if(f.explicitMapPolicy)CastDriverSelectionPolicy.TOWER else CastDriverSelectionPolicy.LEGACY) }
                }
                CompositionLocalProvider(LocalPlanJRawReason provides receiverRawReason(vector,"tower")){
                    if(scene!=null&&backend==PlanJProfileRegistry.TowerBackend.HWUI){
                        PlanJEmbeddedHwui("tower",scene,"HWUI","pitwall_receiver rowOffscreen=${vector?.rowOffscreen}",content=content)
                    }else content()
                }
            }
        }
    }
}

@Composable
private fun BoxScope.ReceiverTrack(state: CastTimingReceiver, canvasWidth: Float, canvasHeight: Float,
                                   scale: Float, positionMs: () -> Long, onDriver: (String, String) -> Unit,
                                   nativeRequested: Boolean) {
    val frame = state.frame ?: return
    val timing = state.geometry?.takeIf { it.id == frame.geometryId }?.timing
    if (timing == null) {
        frame.message?.let { Text(it, style = Type.footnote, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) }
        return
    }
    if (frame.mapMode != MapMode.OFF) {
        val density = Density(frame.density * scale, frame.fontScale)
        CompositionLocalProvider(LocalDensity provides density) {
            ReceiverMap(timing, frame, canvasWidth, canvasHeight, scale, density, positionMs, onDriver,
                frame.nativeOverlayRequested ?: nativeRequested)
        }
    }
}

@Composable
private fun ReceiverMap(timing: SessionTiming, frame: CastTimingProtocol.Frame, canvasWidth: Float,
                        canvasHeight: Float, scale: Float, density: Density, positionMs: () -> Long,
                        onDriver: (String, String) -> Unit, nativeRequested: Boolean) {
    // The last validated packet supplies static hit-target locations. The 60Hz
    // draw-only clock below animates actual car markers using receiver video time.
    // Previously rememberTvMapTime(positionMs) recomposed the entire Map subtree
    // at 30Hz *in addition* to this draw clock, causing avoidable TV UI jank.
    val position = frame.positionMs
    // Only the edge and visible track consume interpolated motion. The pit
    // circle already receives its own full snapshot with each timing packet.
    val useTrackMotion = frame.mapMode == MapMode.EDGE || (frame.mapMode == MapMode.TRACK && frame.map != null)
    val motion = if (useTrackMotion) {
        val drawClock = rememberOverlayDrawClock(timing, positionMs, "pitwall-cast-map-motion-clock")
        val diagnostics = remember { ReceiverMotionDiagnostics() }
        val sampler = remember(frame, nativeRequested) { ReceiverMotionSampler(frame, nativeRequested, diagnostics) }
        remember(sampler, drawClock) { OverlayMotionSource(drawClock, sampler::sample) }
    } else null
    fun panel(p: CastTimingProtocol.Panel) = Modifier
        .offset { IntOffset((p.x * scale).roundToInt(), (p.y * scale).roundToInt()) }
        .requiredSize((p.width / frame.density).dp, (p.height / frame.density).dp)
    val context=LocalContext.current
    val prefs=remember(context){context.getSharedPreferences("f1mv",android.content.Context.MODE_PRIVATE)}
    var localSelection by remember(prefs){mutableStateOf(prefs.getBoolean("mapDriverSelection",true))}
    DisposableEffect(prefs){
        val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->
            if(key=="mapDriverSelection")localSelection=prefs.getBoolean("mapDriverSelection",true)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        localSelection=prefs.getBoolean("mapDriverSelection",true)
        onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    val allowMap=CastDriverSelectionPolicy.mapEnabled(frame.mapDriverSelection,localSelection)
    val latestAllow=rememberUpdatedState(allowMap)
    val cars = if (useTrackMotion && (allowMap || frame.stop != null)) {
        remember(frame) { frame.carsAt(position) }
    } else emptyList()
    val mapTargets:(@Composable (List<Pair<String,Offset>>)->Unit)?=if(allowMap){{ targets ->
        DriverTargets(targets, timing.drivers, DriverMapActions.RECEIVER_TRACK) {
            if (latestAllow.value) onDriver(it, CastDriverSelectionPolicy.MAP)
        }
    }}else null
    val scene=LocalPlanJScene.current
    val vector=scene?.vector
    val legacy=OverlayRendererMode.fromPreference(receiverRendererPreference(context))
    val rendererMode=vector?.map?.rendererMode()?:legacy
    if (frame.mapMode == MapMode.EDGE) {
        val content:@Composable ()->Unit={
            EdgeDrawingContent(timing, canvasWidth * scale, canvasHeight * scale,
                with(density) { 30.dp.toPx() }, 0f, frame.mapOpacity, frame.utcMs + position - frame.positionMs,
                cars, frame.stop, frame.flags, frame.leader, frame.dotSize, frame.labelSize,
                motion = motion, nativeRequested = nativeRequested, rendererMode = rendererMode,targets=mapTargets)
        }
        CompositionLocalProvider(LocalPlanJRawReason provides receiverRawReason(vector,"map")){
            if(scene!=null&&vector?.mapHosted==true)
                PlanJEmbeddedHwui("map",scene,"HWUI_MAP","pitwall_receiver edge painter=${vector.map}",content=content)
            else content()
        }
    }
    if (frame.mapMode.inWindow) frame.map?.let { p ->
        Box(panel(p)) {
            if (frame.mapMode == MapMode.PIT) {
                val left = (-p.x).coerceIn(0f, p.width); val top = (-p.y).coerceIn(0f, p.height)
                val right = (canvasWidth - p.x).coerceIn(left, p.width)
                val bottom = (canvasHeight - p.y).coerceIn(top, p.height)
                val centre = Offset((left + right) / 2 * scale, (top + bottom) / 2 * scale)
                val radius = (min(right - left, bottom - top) / 2 - LABEL_ROOM.value * frame.density).coerceAtLeast(1f) * scale
                PitCircleDrawing(timing, frame.circle, p.width * scale, p.height * scale, centre, radius,
                    frame.mapOpacity, rendererMode = legacy) { targets ->
                    if (allowMap) DriverTargets(targets, timing.drivers, DriverMapActions.PIT_CIRCLE) {
                        if (latestAllow.value) onDriver(it, CastDriverSelectionPolicy.PIT)
                    }
                }
            } else {
                val content:@Composable ()->Unit={
                    TrackDrawingContent(timing, p.width * scale, p.height * scale, frame.mapRotation,
                        frame.mapOpacity, frame.dotSize, frame.labelSize, frame.utcMs + position - frame.positionMs,
                        cars, frame.stop, frame.flags, frame.leader,
                        motion = motion, nativeRequested = nativeRequested,
                        rendererMode = rendererMode,
                        foregroundMode=if(vector?.map==PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE)TrackForegroundMode.RETAINED else TrackForegroundMode.FULL,
                        targets=mapTargets)
                }
                CompositionLocalProvider(LocalPlanJRawReason provides receiverRawReason(vector,"map")){
                    if(scene!=null&&vector?.mapHosted==true){
                        PlanJEmbeddedHwui("map",scene,"HWUI_MAP","pitwall_receiver painter=${vector.map}",content=content)
                    }else content()
                }
            }
            if (frame.cars.isEmpty() && frame.message != null) {
                Text(frame.message, style = Type.footnote, modifier = Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
private fun DriverTargets(targets: List<Pair<String, Offset>>, drivers: Map<String, DriverInfo>,
    actions: DriverMapActions, selected: (String) -> Unit) {
    DriverFocusTargets(targets, with(LocalDensity.current) { 12.dp.toPx() }, selected, selected,
        drivers = drivers, actions = actions)
}

private fun receiverRendererPreference(context:android.content.Context):String? {
    val prefs=context.getSharedPreferences("f1mv",android.content.Context.MODE_PRIVATE)
    return prefs.getString(PlanJDevicePolicy.key("overlayRendererMode",isTvDevice(context)),prefs.getString("overlayRendererMode",null))
}
