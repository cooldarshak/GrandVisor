package app.grandvisor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicLong

/** Immutable local scene selection. UI, views and worker constructors receive
 * explicit flags. No production write to OverlayAtlasExperiment. */
internal val LocalPlanJScene = compositionLocalOf<PlanJScene?> { null }
internal val LocalPlanJSurfaceStable=compositionLocalOf{false}
internal val LocalPlanJCombinedHwui=compositionLocalOf{false}
/** Null means raw has passed the actual panel admission. Default denies it. */
internal val LocalPlanJRawReason=compositionLocalOf<String?>{"RAW_PANEL_NOT_ADMITTED"}
internal object PlanJRuntimeSnapshot {
    @Volatile var line: String = "PLAN_J_SCENE inactive=true"
        private set
    private var owner = 0L
    @Synchronized fun publish(id:Long,value:String){if(id>=owner){owner=id;line=value}}
    @Synchronized fun retire(id:Long){if(owner==id)line="PLAN_J_SCENE generation=$id inactive=true"}
}
internal data class PlanJWorkloadKey(val roles: Set<String>, val requested: Set<String>,
                                     val excluded: Set<String>, val workload: PlanJWorkloadIdentity) {
    fun matches(roles: Set<String>, requested: Set<String>, excluded: Set<String>, workload: PlanJWorkloadIdentity): Boolean =
        this.roles == roles && this.requested == requested && this.excluded == excluded && this.workload == workload
}
internal class PlanJScene(val selection:PlanJSelection,private val settings:Settings,private val transition:Boolean=false,
    private val attempt:Long=settings.planJRequestEpoch) {
    val generation=nextGeneration.incrementAndGet()
    private val main=Handler(Looper.getMainLooper())
    private var active=false
    private var configured=false
    private var expected=emptySet<String>()
    private var requestedRoles=emptySet<String>()
    private var excludedRoles=emptySet<String>()
    private val evidence=LinkedHashMap<String,String>()
    private var stateKey=""
    private var workloadKey: PlanJWorkloadKey? = null
    private var published=""
    private val leases=HashMap<String,Long>()
    private var leaseSequence=0L
    private val watchdog=PlanJFirstDrawWatchdog()
    private var proofReady:(String)->Boolean={true}
    private val timeout=Runnable {
        timeoutArmed=false
        if(active && !transition && rollback==null && selection.vector!=null){
            val missing=expected.filterTo(mutableSetOf()){it !in evidence&&it !in pending}
            val ready=missing.filterTo(mutableSetOf()){proofReady(it)}
            val overdue=watchdog.check(missing,ready,SystemClock.elapsedRealtime())
            if(overdue!=null){
                Log.w("PitwallOverlayPerf","PLAN_J_FIRST_DRAW_TIMEOUT generation=$generation profile=${selection.id} role=$overdue expected=$expected evidence=$evidence pending=$pending leases=$leases ready=$ready")
                fail(overdue,"FIRST_DRAW_TIMEOUT",leases[overdue])
            }else{
                if(pending.isNotEmpty())scheduleProof()
                armTimeout()
            }
        }
    }
    val hudMountKey:Long get()=if(selection.vector!=null||transition)generation else 0L
    private var timeoutArmed=false
    private fun armTimeout(){
        val waiting=active && !transition && rollback==null && selection.vector!=null && expected.any{it !in evidence}
        if(!waiting){main.removeCallbacks(timeout);timeoutArmed=false;watchdog.clear()}
        else if(!timeoutArmed){timeoutArmed=true;main.postDelayed(timeout,500L)}
    }
    fun attachPanel(role:String):Long {
        val id=++leaseSequence;leases[role]=id
        watchdog.reset(role);evidence.remove(role);pending.remove(role);publish();armTimeout()
        return id
    }
    fun ownsPanel(role:String,id:Long)=active && leases[role]==id
    fun retirePanel(role:String,id:Long){
        if(leases[role]!=id)return
        leases.remove(role);watchdog.reset(role);evidence.remove(role);pending.remove(role)
        publish();armTimeout()
    }
    var rollback by mutableStateOf<String?>(null)
        private set
    private var legacyRestored by mutableStateOf(false)
    val vector get()=if(rollback==null)selection.vector else if(legacyRestored)null else PlanJProfileRegistry.Vector()
    fun restoreAfterRetirement(retired:Boolean){
        if(!active || rollback==null)return
        legacyRestored=retired
        publish()
        if(!retired)settings.recordPlanJSwitchFailure(selection,attempt,"FAILED_RENDERER_OWNER_NOT_RETIRED")
    }
    val options get()=vector?.let { PlanIHudOptions(it.plainMap,it.plainTower,it.fullTowerRedraw) }
    fun attach(){active=true;publish()}
    fun close(){active=false;main.removeCallbacksAndMessages(null);timeoutArmed=false;pending.clear();pendingFailure=null;failureLease=null;scheduled=false;leases.clear();PlanJRuntimeSnapshot.retire(generation)}
    fun configure(roles:Set<String>, workload:PlanJWorkloadIdentity,requested:Set<String> = roles,excluded:Set<String> = emptySet(),ready:(String)->Boolean={true}){
        if(!active)return
        proofReady=ready
        if(configured && workloadKey?.matches(roles, requested, excluded, workload) == true)return
        configured=true
        workloadKey=PlanJWorkloadKey(roles.toSet(),requested.toSet(),excluded.toSet(),workload)
        if(roles!=expected){
            // Disabled panel activation cannot qualify later re-enable.
            evidence.keys.retainAll(roles);pending.keys.retainAll(roles);expected=checkNotNull(workloadKey).roles
            armTimeout()
        }
        requestedRoles=checkNotNull(workloadKey).requested;excludedRoles=checkNotNull(workloadKey).excluded
        stateKey=roles.sorted().joinToString(",")+" requestedScope="+requested.sorted().joinToString("+").ifEmpty{"OFF"}+" excludedScope="+excluded.sorted().joinToString("+").ifEmpty{"NONE"}+" "+workload.diagnostic()
        if(pending.isNotEmpty()||pendingFailure!=null)scheduleProof()
        publish();armTimeout()
    }
    // UI-thread callbacks are coalesced per role before posting. Never
    // enqueue one runnable per frame on an already-qualified canvas.
    private val pending=LinkedHashMap<String,String>()
    private var scheduled=false
    private var pendingFailure:String?=null
    private var failureLease:Pair<String,Long>?=null
    private fun scheduleProof(){
        if(scheduled)return
        scheduled=true
        main.post{
            scheduled=false
            if(!active || rollback!=null){pending.clear();pendingFailure=null;failureLease=null;return@post}
            if(!configured)return@post
            val failure=pendingFailure?.takeIf{failureLease?.let{(role,id)->ownsPanel(role,id)}!=false}
            pendingFailure=null;failureLease=null
            if(failure!=null){
                rollback=failure
                evidence.clear();pending.clear();main.removeCallbacks(timeout)
                publish()
                return@post
            }
            for((role,value) in pending){
                if(role !in expected)continue
                evidence[role]=value
            }
            pending.clear()
            publish();armTimeout()
        }
    }
    private fun offer(role:String,value:String){
        if(!active || rollback!=null || (configured&&role !in expected) || role !in setOf("map","tower"))return
        if((pending[role] ?: evidence[role])==value)return
        pending[role]=value
        scheduleProof()
    }
    fun activate(role:String,backend:String,detail:String=""){
        // Interim inline painters cannot satisfy a different requested backend.
        // A mismatch remains unqualified and keeps the watchdog armed rather
        // than leaving a permanently pending activation with wrong evidence.
        if(selection.vector!=null&&expectedBackend(role)!=backend)return
        offer(role,"$backend:$detail")
    }
    fun invalidatePanel(role:String,id:Long){
        if(!ownsPanel(role,id)||rollback!=null)return
        // A new surface/size generation must receive its own complete proof window,
        // even when the previous generation had not produced its first frame.
        evidence.remove(role);watchdog.reset(role)
        pending.remove(role);publish();armTimeout()
    }
    fun unavailable(role:String,reason:String){
        if(!active || rollback!=null || (configured&&role !in expected))return
        offer(role,"FALLBACK:$reason")
    }
    fun fail(role:String,reason:String,lease:Long?=null){
        if(!active || rollback!=null || pendingFailure!=null || (lease!=null&&!ownsPanel(role,lease)))return
        failureLease=lease?.let{role to it}
        pendingFailure="$role:$reason"
        scheduleProof()
    }
    private fun expectedBackend(role:String):String? {
        val v=selection.vector?:return null
        return if(v.rawFor(role))"RAW_GLES" else if(role=="map")if(v.mapHosted)"HWUI_MAP" else v.map.name else v.tower.name
    }
    private fun publish(){
        if(!active)return
        val incomplete=evidence.values.any{it.startsWith("FALLBACK:")}
        val qualified=!transition && selection.vector!=null && expected.isNotEmpty() && expected==requestedRoles && !incomplete && rollback==null &&
            expected.all { role -> evidence[role]?.substringBefore(':')==expectedBackend(role) }
        val status=when {
            transition -> "SWITCHING_INLINE"
            !configured -> "AWAITING_WORKLOAD"
            rollback!=null -> if(legacyRestored)"ROLLBACK_ORIGINAL" else "ROLLBACK_SAFE_INLINE"
            excludedRoles.isNotEmpty() -> "INACTIVE_UNCHANGED_HUD"
            expected!=requestedRoles -> "WAITING_TIMING"
            selection.vector==null -> "ORIGINAL"
            expected.isEmpty() -> "NO_ACTIVE_HUD"
            qualified -> "ACTIVATED"
            incomplete -> "FALLBACK_OR_INCONCLUSIVE"
            else -> "AWAITING_FIRST_DRAW"
        }
        val customCase=if(selection.entry.kind==PlanJProfileRegistry.Kind.CUSTOM)PlanJProfileRegistry.representativeCustom.firstOrNull{it.second==selection.vector}?.first?:"user-defined" else "named"
        val value="PLAN_J_SCENE generation=$generation requested=${selection.id} canonical=${selection.entry.canonical} customCase=$customCase "+
            "status=$status scope=${expected.sorted().joinToString("+").ifEmpty{"OFF"}} "+
            "requestedVector=${selection.vector} actual=${evidence.entries.joinToString(","){it.key+"="+it.value}} "+
            "reason=${rollback ?: "none"} legacyRenderer=${settings.overlayRendererMode.name} workload=$stateKey"
        PlanJRuntimeSnapshot.publish(generation,value)
        if(value!=published){
            published=value
            if(DiagnosticLogs.recording)Log.i("PitwallPlanJ",value)
            if(!transition)settings.recordPlanJRuntime(selection,attempt,"$status · ${evidence.entries.joinToString { it.key+" "+it.value }}"+
                (rollback?.let{" · $it"}?:""),qualified)
        }
    }
    companion object { private val nextGeneration=AtomicLong() }
}

internal fun PlanJProfileRegistry.MapBackend.rendererMode()=when(this){
    PlanJProfileRegistry.MapBackend.COMPOSE,PlanJProfileRegistry.MapBackend.RETAINED_COMPOSE -> OverlayRendererMode.COMPOSE
    PlanJProfileRegistry.MapBackend.NATIVE -> OverlayRendererMode.NATIVE
    PlanJProfileRegistry.MapBackend.GLES -> OverlayRendererMode.GLES
}
internal fun PlanJProfileRegistry.TowerBackend.rendererMode()=when(this){
    PlanJProfileRegistry.TowerBackend.COMPOSE,PlanJProfileRegistry.TowerBackend.HWUI -> OverlayRendererMode.COMPOSE
    PlanJProfileRegistry.TowerBackend.NATIVE -> OverlayRendererMode.NATIVE
    PlanJProfileRegistry.TowerBackend.GLES -> OverlayRendererMode.GLES
}

/** Conservative admission for a topmost, independently hosted HWUI surface.
 * No video capture/readback, no permission bypass. Ineligible layouts retain
 * the original inline painter and are NOT candidate passes. */
internal fun planJTowerHostReason(app:AppState):String? {
    if(app.castingActive||app.castPlaybackHandedOff||app.externalDisplayActive||app.bakedCastSession!=null)return "CAST_OR_EXTERNAL"
    if(!app.towerLocked||app.laptopActive||app.trackLogoAnchored)return "REQUIRES_LOCKED_UNANCHORED_TOWER"
    if(!app.towerOpacity.isFinite()||app.towerOpacity !in 0f..1f)return "INVALID_ALPHA"
    // Pre-34 cannot hide the child package until its first frame. Keep the
    // previously admitted opaque, docked path on those versions.
    if(android.os.Build.VERSION.SDK_INT<34 && (app.towerOpacity!=1f || !app.combinedOverlaysDocked))return "LEGACY_SURFACE_REQUIRES_OPAQUE_DOCKED_TOWER"
    if(app.arranging||app.chromeVisible||app.inPip||app.helpOpen||app.votePromptOpen||app.voteSheetOpen||
        app.message!=null||(app.countdownOverScreen&&app.timing?.isRace!=true)||app.replayClipRunning||
        app.mapSheetOpen||app.layoutSheetOpen||app.speedSheetOpen||app.qualitySheetOpen||
        app.captionsSheetOpen||app.tvCastingMenuOpen||app.castPickerOpen||app.picker!=null)
        return "INTERACTIVE_OR_OVERLAPPING_UI"
    if(app.settings.subtitles)return "CAPTION_Z_ORDER_UNVERIFIED"
    val tower=app.towerSpot
    val (canvasWidth,canvasHeight)=app.canvasSize
    if(!planJPanelFits(PlanJRect(tower.x,tower.y,tower.w,tower.h),canvasWidth,canvasHeight,1920L*1080L))return "INVALID_GEOMETRY"
    fun intersects(x:Float,y:Float,w:Float,h:Float)=
        x<tower.x+tower.w && x+w>tower.x && y<tower.y+tower.h && y+h>tower.y
    if(app.tiles.any{!it.protectedCompositionHidden && intersects(it.x,it.y,it.w,it.h)})return "VIDEO_OVERLAP"
    if(planJRadioObstacle(app)?.let{!it.valid||intersects(it.x,it.y,it.w,it.h)}==true)return "RADIO_OVERLAP_OR_UNKNOWN_GEOMETRY"
    if(app.mapMode==MapMode.EDGE||app.mapMode==MapMode.PIT)return "MAP_LAYER_OVERLAP_UNVERIFIED"
    if(app.mapMode==MapMode.TRACK){
        val map=app.activeMapPanel
        if(intersects(map.x,map.y,map.w,map.h))return "MAP_OVERLAP"
    }
    return null
}
