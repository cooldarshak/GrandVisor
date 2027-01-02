package app.grandvisor

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.grandvisor.scene.BakedLiveLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel as ForecastChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Composable
internal fun OvertakeSettingsPanel(app:AppState){
    PlayerSwitchRow("Overtake predictor", app.settings.overtakeAlertsEnabled,
        Modifier.tvFocusReceipt(app, "Overtake predictor"), app.settings::updateOvertakeAlertsEnabled)
    if (app.settings.overtakeAlertsEnabled) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp)) { OvertakeAlertOptions(app) }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    PlayerSwitchRow("Smart Director", app.settings.directorMode != DirectorMode.OFF,
        Modifier.tvFocusReceipt(app, "Smart Director")) { enabled ->
        app.setDirectorMode(if (enabled) DirectorMode.AUTO else DirectorMode.OFF)
    }
    if (app.settings.directorMode != DirectorMode.OFF) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp)) { SmartDirectorOptions(app) }
    }
}

@Composable
private fun OvertakeAlertOptions(app: AppState) {
    val o=app.settings.overtakeOptions
    fun update(v:OvertakeOptions)=app.settings.updateOvertakeOptions(v)
    PlayerSwitchRow("Predicted pass alerts", o.predictor) {
        update(o.copy(predictor = it))
    }
    if(o.predictor){
        PredictionInterval(app)
    }
    PlayerSwitchRow("Confirmed pass alerts",o.confirmed){update(o.copy(confirmed=it))}
    Text("Popup duration: "+OvertakeDuration.label(o.durationMs),style=Type.subhead,modifier=Modifier.padding(top=10.dp))
    AppleSlider((o.durationMs/OvertakeDuration.STEP).toFloat(),{value->
        update(app.settings.overtakeOptions.copy(durationMs=OvertakeDuration.fromSlider(value)))
    },modifier=Modifier.fillMaxWidth().semantics{contentDescription="Popup duration, "+OvertakeDuration.label(o.durationMs)},
        valueRange=(OvertakeDuration.MIN/OvertakeDuration.STEP).toFloat()..(OvertakeDuration.MAX/OvertakeDuration.STEP).toFloat(),
        steps=(OvertakeDuration.MAX-OvertakeDuration.MIN)/OvertakeDuration.STEP-1)
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
        Text("1 sec",style=Type.caption);Text("3 sec",style=Type.caption)
    }
    PlayerSwitchRow("Include safety car",o.sc){update(o.copy(sc=it))}
    PlayerSwitchRow("Include virtual safety car",o.vsc){update(o.copy(vsc=it))}
    PlayerSwitchRow("Favourite drivers only",o.favouriteOnly){update(o.copy(favouriteOnly=it))}
    if(o.favouriteOnly){
        val drivers=app.timing?.drivers.orEmpty()
        if(drivers.isEmpty())Text("Driver selection becomes available when timing loads.",style=Type.footnote)
        if(o.favourites.isEmpty())Text("Select at least one driver to receive alerts.",style=Type.footnote)
        drivers.values.sortedBy{it.tla}.forEach{d->
            PlayerSwitchRow(d.tla+" · "+d.number,d.number in o.favourites){
                update(o.copy(favourites=if(it)o.favourites+d.number else o.favourites-d.number))}
        }
    }
    PlayerSwitchRow("Notification sound",o.sound){update(o.copy(sound=it))}
    Text("Size: "+o.size+"%",style=Type.subhead,modifier=Modifier.padding(top=10.dp))
    AppleSlider(o.size.toFloat(),{update(o.copy(size=it.toInt()))},valueRange=60f..150f)
    Text("Opacity: "+o.opacity+"%",style=Type.subhead)
    AppleSlider(o.opacity.toFloat(),{update(o.copy(opacity=it.toInt()))},valueRange=30f..100f)
    Text(OvertakeDuration.label(o.durationMs)+" · Top centre · Backmarker passes always excluded",style=Type.footnote,
        modifier=Modifier.padding(vertical=8.dp))
    if(o.enabled){
        val example=OvertakeEvent(if(o.predictor)OvertakeKind.PREDICTION else OvertakeKind.CONFIRMED,
            "VER","HAM",0,gap=o.thresholdMs,fromRank=4,toRank=3)
        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){
            OvertakeStrip(listOf(OvertakeQueue.Visible(0,example,0,o.durationMs)),emptyMap(),o,true)
        }
        Text("Appearance preview",style=Type.caption)
    }
}
private data class OvertakeTick(val timing:SessionTiming?,val utc:Long,val epoch:Long,val ready:Boolean)
/** Keep the 100 ms sampler heartbeat separate from event records. Race
 * control and pit visits can produce a shot without an overtake alert. */
internal class DirectorSignalLog {
    private var lastEpoch = -1L
    private var previousShots = emptyList<DirectorShot>()
    private var previousVisits = emptyList<DirectorPitVisit>()

    fun reason(epoch: Long, mode: DirectorMode, observeOnly: Boolean, alerts: Int, moments: Int,
               shots: List<DirectorShot>, visits: List<DirectorPitVisit>): String? {
        val changed = epoch != lastEpoch || previousVisits != visits || previousShots.size != shots.size ||
            shots.indices.any { !shots[it].sameEvent(previousShots[it]) }
        lastEpoch = epoch
        previousShots = shots
        previousVisits = visits
        val hasView = shots.isNotEmpty() || visits.isNotEmpty()
        if (alerts == 0 && moments == 0 && (!hasView || !changed)) return null
        return when {
            mode != DirectorMode.AUTO -> mode.name
            observeOnly -> "OBSERVE_ONLY"
            hasView -> "EVALUATED"
            moments > 0 -> "NO_ELIGIBLE_SHOT"
            else -> "ALERT_ONLY"
        }
    }
}

private data class DirectorOvertakeSample(
    val batch: OvertakeFrameSampler.Batch?,
    val moments: List<DirectorMoment>,
    val shots: List<DirectorShot>,
    val pits: DirectorPitFrame?,
    val yellow: Boolean,
)

private data class ForecastRequest(val timing: SessionTiming, val displayed: Long, val through: Long,
                                   val epoch: Long, val native: Boolean)

/** Submit, invalidate and consume on the overlay's main scope. Only the
 * prediction worker touches its private sampler and mutable projection scratch.
 * Never cancel-and-restart a native call while it is still using that scratch. */
internal class DirectorForecastWorker<T : Any, R>(
    scope: CoroutineScope,
    sample: (T) -> R,
    deliver: (T, R) -> Unit,
) {
    private val pending = ForecastChannel<T>(ForecastChannel.CONFLATED)
    private var latest: T? = null
    private val job = scope.launch {
        for (request in pending) {
            if (latest !== request) continue
            val result = withContext(Dispatchers.Default) { sample(request) }
            if (latest === request) {
                latest = null
                deliver(request, result)
            }
        }
    }

    fun submit(request: T) {
        latest = request
        pending.trySend(request)
    }

    fun invalidate() { latest = null }

    fun close() {
        invalidate()
        pending.cancel()
        job.cancel()
    }
}

/** A paired TV owns its decoder after handoff. The parked phone's
 * independent-player capability cannot qualify or veto that receiver. */
internal fun directorObservesOnly(live: Boolean, independentLive: Boolean, protectedRolling: Boolean,
                                  editableProtected: Boolean, castController: Boolean,
                                  pairedAtlas: Boolean, bakedProgramme: Boolean): Boolean = when {
    protectedRolling && !editableProtected -> true
    castController -> !pairedAtlas && (live || !bakedProgramme)
    else -> live && !independentLive && !editableProtected
}

/** Compose hardware layers in the existing HWUI viewer. No GL context, decoder,
 * or map/tower invalidation is created. Only active cells animate. */
@Composable
internal fun OvertakeOverlay(app: AppState, modifier: Modifier = Modifier, baked: Boolean = false,
                             castController: Boolean = false, presentationDirector: Boolean = false,
                             directorNoticeAtStart: Boolean = false) {
    val editableProtectedComposition = app.canEvaluateProtectedDirector()
    val observeOnly = directorObservesOnly(app.isLive, app.isLive && !castController && app.canDirectLiveOutput(),
        app.protectedRollingSceneActive, editableProtectedComposition, castController,
        pairedAtlas = castController && app.canDirectPairedAtlas(requireLive = app.isLive),
        bakedProgramme = castController && app.canDirectBakedOutput())
    val setting = app.settings.activeOvertakeOptions
    val o = if (castController || presentationDirector) setting.copy(predictor = false, confirmed = false) else setting
    val director = !baked && app.settings.directorMode != DirectorMode.OFF
    val pitDirector = !observeOnly && (director || !baked && app.directorHasTemporaryOnboards)
    val views = app.settings.directorViews
    val observePitStops = observeOnly && director && DirectorView.PIT_STOPS in views
    val currentViews by rememberUpdatedState(views)
    if((!o.enabled && !pitDirector && !director)||app.inPip||app.timing==null||!LocalView.current.isHardwareAccelerated)return
    BoxWithConstraints(modifier,contentAlignment=Alignment.TopCenter){
        val fit=overtakeStripFit(maxWidth.value,o.size,LocalDensity.current.fontScale)
        val effective=o.copy(size=fit.size)
        val capacity=fit.capacity
        val clock=rememberMapTimeState(app)
        val owner=app.timing?.let{timingOverlayKey(app.timingOverlayOwner,it,it.radioBase,it.live,it.startUtcMs)}
        var visible by remember(owner){mutableStateOf(emptyList<OvertakeQueue.Visible>())}
        var observedShot by remember(owner, observeOnly) { mutableStateOf<DirectorShot?>(null) }
        var observedYellow by remember(owner, observeOnly) { mutableStateOf(false) }
        val directorPredictor = director && DirectorView.PREDICTOR in views
        val directorConfirmed = director && (DirectorView.OVERTAKES in views || directorPredictor)
        val alertOptions = o.detectionOptions()
        val directorOptions = OvertakeOptions(predictor = directorPredictor, confirmed = directorConfirmed, thresholdMs = setting.thresholdMs)
        val currentAlerts by rememberUpdatedState(alertOptions)
        val currentCapacity by rememberUpdatedState(capacity)
        val currentSound by rememberUpdatedState(o.sound)
        val currentDuration by rememberUpdatedState(o.durationMs)
        LaunchedEffect(owner, directorOptions, baked, director, pitDirector, views, observeOnly){
            // Keep the Director's evidence and anticipated cuts through popup
            // preferences, screen resizes and changes to favourite drivers.
            val directorEngine = directorOptions.takeIf { it.enabled }?.let { OvertakeEngine(it) }
            var alerts = currentAlerts
            var slots = currentCapacity
            var engine = if (directorEngine != null && directorOptions == alerts) directorEngine else OvertakeEngine(alerts)
            var queue = OvertakeQueue(slots,alerts.thresholdMs)
            val sampler = OvertakeFrameSampler()
            val coverage = DirectorCoverage()
            val signals = DirectorSignalLog()
            var sampledProgress: OvertakeFrameSampler.Progress? = null
            var forecastChecks = 0L
            var stalePublications = 0L
            val forecastViews = views.toSet()
            val predictions = if (!pitDirector || !director) null else {
                var forecast = CameraPrediction(directorOptions)
                DirectorForecastWorker(this, sample = { request: ForecastRequest ->
                    try {
                        val shot = forecast.sample(request.timing, request.displayed, request.through,
                            request.epoch, forecastViews, request.native)
                        shot to forecast.others
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // A failed hint must not stop actual event detection or
                        // withdraw an existing warm transfer as a false correction.
                        forecast = CameraPrediction(directorOptions)
                        android.util.Log.w("PitwallOvertake", "Forecast skipped: " + failure.javaClass.simpleName)
                        null
                    }
                }) { request, result ->
                    val now = clock.value
                    val current = app.timing
                    if (DiagnosticLogs.recording && result != null) {
                        forecastChecks++
                        if (current !== request.timing) stalePublications++
                        if (forecastChecks % 20L == 0L)
                            android.util.Log.i("GrandVisorDirector", "DIRECTOR_FORECAST live=${request.timing.live} " +
                                "epoch=${request.epoch} checked=$forecastChecks stalePublication=$stalePublications")
                    }
                    if (result != null && current === request.timing &&
                        currentTimingOverlayKey(app.timingOverlayOwner, current) == owner &&
                        app.hudClockEpoch == request.epoch && app.overtakePlaybackReady() &&
                        now - request.displayed in 0L until 300L && now < request.through &&
                        app.settings.directorViews == forecastViews &&
                        app.settings.activeOvertakeOptions.thresholdMs == directorOptions.thresholdMs &&
                        app.settings.nativeRustStitching == request.native && app.predictionLeadMs(now) > 0L) {
                        val (shot, others) = result
                        if (shot == null || shot.preparationUtc > now)
                            app.preparePredictedCamera(request.epoch,now,shot,others)
                    }
                }
            }
            var epoch:Long?=null
            var lastSound:Long?=null
            var tone:ToneGenerator?=null
            var last=emptyList<OvertakeQueue.Visible>()
            var lastDiagnostic=0L
            var lastProcessedUtc=Long.MIN_VALUE
            var lastTiming:SessionTiming?=null
            var directorUtc: Long? = null
            var priorPits: DirectorPitFrame? = null
            var lastForecastUtc: Long? = null
            var lastForecastMs: Long? = null
            var forecastVisits = emptyList<DirectorPitVisit>()
            var crossingPending = false
            try{
                snapshotFlow{OvertakeTick(app.timing,clock.value,app.hudClockEpoch,app.overtakePlaybackReady())}.collect{tick->
                    if (!tick.ready || tick.timing == null || tick.utc <= 0 || epoch != tick.epoch)
                        predictions?.invalidate()
                    // A transient stall is not a seek. Keep the same detector
                    // history until the clock resumes or the epoch changes.
                    if (!tick.ready && tick.timing != null && tick.utc > 0 && epoch == tick.epoch) {
                        visible = emptyList()
                        lastTiming = null // process resume even if the displayed timestamp is unchanged
                        return@collect
                    }
                    if(!tick.ready||tick.timing==null||tick.utc<=0||epoch!=tick.epoch){
                        engine.reset();directorEngine?.takeUnless { it === engine }?.reset()
                        sampler.reset();queue.reset();visible=emptyList();last=emptyList();epoch=tick.epoch
                        coverage.reset()
                        observedShot = null
                        observedYellow = false
                        lastProcessedUtc=Long.MIN_VALUE;lastTiming=null
                        directorUtc=null
                        priorPits=null
                        sampledProgress=null
                        forecastChecks=0L
                        stalePublications=0L
                        lastForecastUtc=null
                        lastForecastMs=null
                        forecastVisits=emptyList()
                        crossingPending=false
                        if(director && !observeOnly)app.clearDirectorSuggestion()
                        if(!tick.ready||tick.timing==null||tick.utc<=0)return@collect
                    }
                    if (alerts != currentAlerts || slots != currentCapacity) {
                        if (alerts != currentAlerts) {
                            alerts = currentAlerts
                            engine = if (directorEngine != null && directorOptions == alerts) directorEngine else OvertakeEngine(alerts)
                        }
                        slots = currentCapacity
                        queue = OvertakeQueue(slots,alerts.thresholdMs)
                        visible = emptyList()
                        last = emptyList()
                    }
                    val t=tick.timing?:return@collect
                    val native=app.settings.nativeRustStitching
                    val sampleDue=lastTiming!==t||lastProcessedUtc==Long.MIN_VALUE||tick.utc<lastProcessedUtc||tick.utc/100L!=lastProcessedUtc/100L
                    if(!sampleDue)return@collect
                    lastProcessedUtc=tick.utc;lastTiming=t
                    val forDirector = director
                    if (!alerts.enabled && !forDirector && !pitDirector) {
                        directorUtc = null
                        if (!observeOnly) app.clearDirectorSuggestion()
                        return@collect
                    }
                    val priorDirectorUtc = directorUtc
                    val held = if (directorPredictor) app.heldPredictionDrivers() else emptySet()
                    val (batch, moments, shots, pits, yellow) = withContext(Dispatchers.Default) {
                        val result = if (alerts.enabled || directorEngine != null)
                            sampler.through(t, tick.utc, native, engine, directorEngine) else null
                        val events = if (!director) emptyList() else buildList {
                            result?.let { addAll(directorOvertakeMoments(it.directorEvents)) }
                            val through = tick.utc
                            if (priorDirectorUtc != null && through - priorDirectorUtc in 1..2_500L) {
                                t.laps.forEach { (driver, laps) ->
                                    addAll(directorTimingMoments(laps, driver, priorDirectorUtc, through))
                                }
                            }
                        }
                        val shots = if (director && views.isNotEmpty())
                            coverage.sample(t, tick.utc, result?.frame, events, views, held) else emptyList()
                        val pits = if (pitDirector || observePitStops) directorPitFrame(t.laps, tick.utc, priorDirectorUtc, priorPits) else null
                        val yellow = (pitDirector || observeOnly && director && DirectorView.INCIDENT in views) &&
                            t.flags.at(tick.utc, native).yellow.isNotEmpty()
                        DirectorOvertakeSample(result, events, shots, pits, yellow)
                    }
                    // The worker advanced the ordered detector. Dropping this
                    // batch on a buffering edge would consume the crossing.
                    if (!app.overtakePlaybackReady() && app.hudClockEpoch == tick.epoch) {
                        predictions?.invalidate()
                        visible = emptyList()
                        snapshotFlow {
                            app.overtakePlaybackReady() || app.hudClockEpoch != tick.epoch ||
                                currentTimingOverlayKey(app.timingOverlayOwner, app.timing) != owner ||
                                currentViews != views
                        }.first { it }
                    }
                    if(app.hudClockEpoch!=tick.epoch||!app.overtakePlaybackReady()||
                        currentTimingOverlayKey(app.timingOverlayOwner, app.timing) != owner ||
                        currentViews!=views)return@collect
                    if (!baked && DiagnosticLogs.recording && sampledProgress != sampler.progress &&
                        (alerts.enabled || directorEngine != null)) {
                        sampledProgress = sampler.progress
                        android.util.Log.i("GrandVisorDirector", "DIRECTOR_SAMPLE live=${t.live} epoch=${tick.epoch} " +
                            "utc=${tick.utc} latestPosition=${t.lastTrackUtc} state=$sampledProgress")
                    }
                    if (!baked && DiagnosticLogs.recording) app.recordDirectorSignals(tick.epoch,
                        batch?.events?.size ?: 0, moments.size, shots, pits, observeOnly, signals)
                    if (pitDirector) app.directorCoverageTick(tick.epoch, tick.utc, shots, yellow, pits)
                    else if (observeOnly && director) app.observeDirectorCoverageTick(tick.epoch, tick.utc, shots, pits)
                    if (observeOnly && director) {
                        val coverageShot = shots.firstOrNull()
                        val pitShot = pits?.visits?.takeIf { it.isNotEmpty() }?.let { visits ->
                            DirectorShot(DirectorView.PIT_STOPS, visits.map { it.driver }, visits.first().enteredUtc, "In the pits")
                        }
                        val shot = if (coverageShot == null || pitShot != null && pitShot.priority > coverageShot.priority)
                            pitShot else coverageShot
                        observedShot = shot
                        observedYellow = shot == null && DirectorView.INCIDENT in views && yellow
                        if (shot != null) app.observeDirectorOnOutput(shot)
                    }
                    priorPits = pits
                    if (pitDirector && pits != null) app.directorPitTick(tick.epoch, pits)
                    if(director){
                        directorUtc = tick.utc
                        if (forDirector && !observeOnly && app.settings.directorMode != DirectorMode.AUTO)
                            app.directorTick(tick.epoch,tick.utc,moments.filter { DirectorView.from(it.reason) in views })
                    }
                    // A forecast can never delay a real event, including the
                    // next tick. Do not withdraw warm work on a skipped sample.
                    if (predictions != null) {
                        val visits = pits?.visits.orEmpty()
                        if (visits != forecastVisits || !pits?.crossed.isNullOrEmpty() || moments.any { it.reason == DirectorReason.BATTLE })
                            crossingPending = true
                        forecastVisits = visits
                    }
                    val scanMs = SystemClock.elapsedRealtime()
                    val scanInterval = if (crossingPending) 150L else 300L
                    if (predictions != null && lastForecastUtc?.let { tick.utc - it in 0L until scanInterval } != true &&
                        lastForecastMs?.let { scanMs - it in 0L until 150L } != true) {
                        val ahead = app.predictionLeadMs(tick.utc)
                        if (ahead > 0L) {
                            lastForecastUtc = tick.utc
                            lastForecastMs = scanMs
                            crossingPending = false
                            predictions.submit(ForecastRequest(t,tick.utc,tick.utc+ahead,tick.epoch,native))
                        } else predictions.invalidate()
                    }
                    if(!alerts.enabled || alerts != currentAlerts || slots != currentCapacity)return@collect
                    if(batch==null||!engine.allowed(batch.frame.condition)){
                        engine.reset();queue.reset();visible=emptyList();last=emptyList();return@collect
                    }
                    val frame=batch.frame
                    queue.offer(batch.events)
                    val now=SystemClock.elapsedRealtime()
                    val next=queue.advance(tick.utc,now,frame,currentDuration)
                    if(DiagnosticLogs.recording&&now-lastDiagnostic>=5000L){
                        lastDiagnostic=now
                        android.util.Log.i("PitwallOvertake","PLAN_O_PROOF predictor=${alerts.predictor} confirmedEnabled=${alerts.confirmed} hints=${t.overtakeHints.size} cars=${frame.cars.size} physical=${engine.physicalReversals} ranks=${engine.rankReversals} expiredEvidence=${engine.evidenceExpired} blockedEvidence=${engine.evidenceBlocked} pairChecks=${engine.pairChecks} confirmed=${engine.confirmations}")
                    }
                    val newly=next.filter{v->last.none{it.id==v.id}}
                    // A stall hides active cells but preserves their sound history.
                    if (next != visible) visible = next
                    last = next
                    if(newly.isNotEmpty()){
                        android.util.Log.i("PitwallOvertake","PLAN_O shown="+newly.size+" predicted="+engine.predictions+
                            " confirmed="+engine.confirmations+" provider="+engine.providerMatches+
                            " suppressed="+engine.suppressed+" expired="+queue.expired+" overflow="+queue.overflow+
                            " mediaUtc="+tick.utc+" eventAgeMs="+newly.maxOf{tick.utc-it.event.utc}+" physicalToPopupMs="+newly.mapNotNull{it.event.physicalUtc?.let{p->tick.utc-p}}.maxOrNull()+" renderer=HWUI")
                        if(currentSound&&!baked&&!app.externalDisplayActive&&(lastSound?.let{now-it>=250}!=false)){
                            lastSound=now
                            runCatching{val generator=tone?:ToneGenerator(AudioManager.STREAM_MUSIC,20).also{tone=it}
                                generator.startTone(ToneGenerator.TONE_PROP_BEEP,70)}
                        }
                    }
                }
            }finally{
                predictions?.close()
                if(director && !observeOnly)app.clearDirectorSuggestion()
                tone?.release();visible=emptyList()
                android.util.Log.i("PitwallOvertake","PLAN_O retire predicted="+engine.predictions+
                    " confirmed="+engine.confirmations+" provider="+engine.providerMatches+
                    " expired="+queue.expired+" overflow="+queue.overflow)
            }
        }
        visible.forEach{item->key(item.id){
            LaunchedEffect(item.id,item.since){
                delay((item.durationMs-(SystemClock.elapsedRealtime()-item.since)).coerceAtLeast(0))
                val lifetime=SystemClock.elapsedRealtime()-item.since
                visible=visible.filterNot{it.id==item.id}
                android.util.Log.i("PitwallOvertake","PLAN_O expiry id="+item.id+" lifetimeMs="+lifetime+" durationMs="+item.durationMs)
            }
        }}
        val showOvertakes = o.enabled && visible.isNotEmpty() && app.overtakePlaybackReady()
        val showDirector = director && !app.mapSheetOpen && app.picker == null &&
            !app.layoutSheetOpen && !app.helpOpen &&
            (if (observeOnly || editableProtectedComposition) app.settings.directorMode == DirectorMode.AUTO && app.overtakePlaybackReady()
             else app.directorPlaybackReady())
        if (showOvertakes || showDirector) {
            val directorWidth = maxWidth * 0.46f
            Column(if (directorNoticeAtStart) Modifier.fillMaxWidth() else Modifier,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (showOvertakes) {
                    if (baked) BakedLiveLayer("overtake-strip")
                    OvertakeStrip(visible, app.timing?.drivers.orEmpty(), effective, false)
                }
                if (showDirector) {
                    val spacing = Modifier.padding(top = if (showOvertakes) 4.dp else 0.dp)
                    val noticePosition = if (directorNoticeAtStart)
                        Modifier.align(Alignment.Start).padding(start = 32.dp)
                            .widthIn(max = directorWidth).then(spacing)
                    else spacing
                    if (observeOnly) {
                        val shot = observedShot
                        if (shot != null) {
                            val drivers = app.timing?.drivers.orEmpty()
                            DirectorNotice(shot.detail + " · " + shot.drivers.joinToString(" / ") { drivers[it]?.tla ?: it }, noticePosition)
                        } else if (observedYellow) DirectorNotice("Sector yellow", noticePosition)
                    } else {
                        SmartDirectorCoverageStatus(app, noticePosition)
                        SmartDirectorPitStatus(app, Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}
@Composable
internal fun OvertakeStrip(items:List<OvertakeQueue.Visible>,drivers:Map<String,DriverInfo>,
    o:OvertakeOptions,preview:Boolean){
    val f=o.size/100f
    val heading=when{
        items.all{it.event.kind==OvertakeKind.PREDICTION}->"OVERTAKE PREDICTOR"
        items.all{it.event.kind==OvertakeKind.CONFIRMED}->"OVERTAKE CONFIRMED"
        else->"OVERTAKES & BATTLES"
    }
    Column(Modifier.graphicsLayer().background(Color(0xff16191f).copy(alpha=o.opacity/100f),RoundedCornerShape(8.dp))
        .padding(horizontal=7.dp,vertical=4.dp),horizontalAlignment=Alignment.CenterHorizontally){
        Text(heading,fontSize=(9f*f).sp,color=Color(0xffc6cbd4),fontWeight=FontWeight.SemiBold,maxLines=1)
        Row(verticalAlignment=Alignment.CenterVertically){
            items.forEachIndexed{i,item->
                key(item.id){
                    if(i>0)Box(Modifier.padding(horizontal=3.dp).width(1.dp).height((30f*f).dp)
                        .background(Color.White.copy(alpha=.2f)))
                    val alpha=remember{Animatable(if(preview)1f else 0f)}
                    LaunchedEffect(item.id,preview,item.durationMs){
                        if(!preview){alpha.animateTo(1f,tween(OvertakeDuration.ENTER));delay(OvertakeDuration.hold(item.durationMs).toLong());alpha.animateTo(0f,tween(OvertakeDuration.EXIT))}
                    }
                    val e=item.event;val confirmed=e.kind==OvertakeKind.CONFIRMED
                    val accent=if(confirmed)Color(0xff80dda2)else Color(0xfff5c16a)
                    val first=drivers[e.driver];val second=drivers[e.opponent]
                    val a=first?.tla?:e.driver;val b=second?.tla?:e.opponent
                    val detail=if(confirmed){if(e.fromRank!=null&&e.toRank!=null)"P"+e.fromRank+" → P"+e.toRank else "Pass"}
                        else e.gap?.let{OvertakeGap.format(it)+"s"}.orEmpty()
                    val status=when(e.condition){OvertakeCondition.SC->" · SC";OvertakeCondition.VSC->" · VSC";else->""}
                    val description=(if(confirmed)"Overtake confirmed" else "Overtake predictor")+" "+a+" to "+b+" "+detail+status
                    Column(Modifier.graphicsLayer{this.alpha=alpha.value;translationY=(1-alpha.value)*-4.dp.toPx()}
                        .padding(horizontal=(5*f).dp).semantics{contentDescription=description},
                        horizontalAlignment=Alignment.CenterHorizontally){
                        Row(verticalAlignment=Alignment.CenterVertically){
                            Box(Modifier.width(2.dp).height((12*f).dp).background(first?.let{Color(it.color)}?:Color(0xff7295ef)))
                            Text(a,color=Color.White,fontWeight=FontWeight.Bold,fontSize=(14*f).sp,modifier=Modifier.padding(horizontal=3.dp),maxLines=1)
                            Text("→",color=accent,fontSize=(13*f).sp)
                            Text(b,color=Color.White,fontWeight=FontWeight.Bold,fontSize=(14*f).sp,modifier=Modifier.padding(horizontal=3.dp),maxLines=1)
                            Box(Modifier.width(2.dp).height((12*f).dp).background(second?.let{Color(it.color)}?:Color(0xffe87177)))
                        }
                        Text((if(items.size>1)if(confirmed)"PASS · "else"GAP · "else"")+detail+status,color=accent,fontSize=(10*f).sp,maxLines=1)
                    }
                }
            }
        }
    }
}


@Composable
internal fun PredictionInterval(app: AppState) {
    val o = app.settings.overtakeOptions
    fun update(v: OvertakeOptions) = app.settings.updateOvertakeOptions(v)
    var input by remember(o.thresholdMs){mutableStateOf(OvertakeGap.format(o.thresholdMs))}
    val value=OvertakeGap.setting(input)
    OutlinedTextField(value=input,onValueChange={input=it},label={Text("Prediction interval (seconds)")},
        singleLine=true,isError=value==null,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),
        supportingText={Text("0.001–5.000 seconds. Current: "+OvertakeGap.format(o.thresholdMs)+"s")})
    TextButton(onClick={value?.let{update(o.copy(thresholdMs=it));input=OvertakeGap.format(it)}},
        enabled=value!=null){Text("Apply interval")}
    if(app.isTv){
        // DPAD-only editing can reach every integer millisecond without IME.
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
            listOf(-10,-1,1,10).forEach{step->
                val candidate=(value?:o.thresholdMs)+step
                TextButton(onClick={input=OvertakeGap.format(candidate)},enabled=candidate in 1..5000){
                    Text((if(step>0)"+" else "")+step+" ms")
                }
            }
        }
    }
}
