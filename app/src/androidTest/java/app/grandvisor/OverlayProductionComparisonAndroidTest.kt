package app.grandvisor

import android.content.Context
import android.content.Intent
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import app.grandvisor.scene.ProtectedDecoderSceneView
import app.grandvisor.scene.SceneCodecTimestampCorrelation
import app.grandvisor.scene.HudVideoFlow
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import app.grandvisor.tiled.HevcComposedPlayback
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import android.media.MediaCodecList
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import androidx.media3.common.Format
import android.media.MediaFormat
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Matched production map + native tower row comparison, with the existing
 * clear synthetic two-tile HEVC decoder fixture. No F1 account or DRM data.
 * Software emulator timings are relative evidence, never physical TV FPS.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class OverlayProductionComparisonAndroidTest {
    private enum class MapTrial { TRACK, EDGE, PIT }
    private enum class OverlayScope(val map: Boolean, val tower: Boolean) {
        BOTH(true, true), MAP(true, false), TOWER(false, true), OFF(false, false);
        val panels: Int get() = (if (map) 1 else 0) + (if (tower) 1 else 0)
    }
    private data class Trial(val mode: OverlayRendererMode, val hints: Boolean, val ordinal: Int,
        val map: MapTrial = MapTrial.TRACK, val towerMode: OverlayRendererMode = mode,
        val foreground: TrackForegroundMode = TrackForegroundMode.FULL, val rowOffscreen: Boolean = true,
        val intervalNs: Long = 15_000_000L, val frozen: Boolean = false, val atlas: Boolean = false, val instancing: Boolean = false, val damage: Boolean = false, val coordinated:Boolean=false, val rawSurface:Boolean=false, val swappy:Boolean=false, val panelStrategy:Int=0, val fineTower:Boolean=false, val fullRaw:Boolean=false, val combinedRaw:Boolean=false, val research:PlanIHudOptions=PlanIHudOptions()) {
        fun expected(scope: OverlayScope, backend: OverlayRendererMode): Int =
            (if (scope.map && mode == backend) 1 else 0) + (if (scope.tower && towerMode == backend) 1 else 0)
    }
    private data class FrameSample(val total: Long, val deadline: Long, val gpu: Long)
    private class Measurements(private val sampleLimit:Int=4096) {
        private val values = ArrayList<FrameSample>(512)
        private var droppedReports = 0
        @Synchronized fun add(sample: FrameSample, dropped: Int) {
            if (values.size < sampleLimit) values.add(sample) else droppedReports++
            droppedReports += dropped
        }
        @Synchronized fun snapshot(): Pair<List<FrameSample>, Int> = values.toList() to droppedReports
    }

    @Test fun pairedProductionMapAndTowerTrialsWithClearVideo() {
        if(InstrumentationRegistry.getArguments().getString("planIHudOnly")=="true"){planIHudWithoutVideo();return}
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var scope = OverlayScope.valueOf(InstrumentationRegistry.getArguments().getString("overlayScope") ?: "BOTH")
        val args=InstrumentationRegistry.getArguments()
        val expectedHz=args.getString("overlayExpectedHz")?.let { raw ->
            requireNotNull(raw.toFloatOrNull()).also { require(it in setOf(50f,60f,120f)) }
        }
        val proof = args.getString("overlayProof") ?: "smoke25"
        val feedProof=proof in setOf("feeds25","feeds50")
        val feedCount=args.getString("feedCount")?.toIntOrNull()?:0
        val feedQuality=args.getString("feedQuality")?:"sd576"
        var feedCase=args.getString("feedCase")?:""
        // Explicit warm-session benchmark. Each entry is a complete HUD state;
        // one decoder/player stays attached for this fixed source geometry.
        val sequence=args.getString("planISequence")?.split(',')?.map { entry ->
            val parts=entry.split(':')
            require(parts.size==2)
            OverlayScope.valueOf(parts[0]) to parts[1]
        }.orEmpty()
        val continuous=sequence.isNotEmpty()
        if(continuous){
            require(feedProof&&sequence.size<=24&&sequence.distinct().size==sequence.size)
            scope=sequence.first().first;feedCase=sequence.first().second
        }
        if(args.getString("planISourceAdmission")=="true"){
            require(feedProof&&continuous&&feedQuality=="mixed")
            if(!RustFeedBenchmarkFixture.mixedAdmission(instrumentation,feedCount,if(proof.endsWith("25"))25 else 50))return
        }
        val traceHud=args.getString("planIHudMetrics")=="true"
        args.getString("planIIndependentBlock")?.let { raw ->
            val b=raw.toInt()
            require(traceHud && !continuous && feedProof && b in 0..6)
            Log.i("PitwallPlanI","PLAN_I_CASE_CONTEXT block=$b case=b$b-$feedCase scope=${scope.name}")
        }
        require(!feedProof || (feedCount in 1..8 && feedCase.isNotBlank()))
        val runKind=args.getString("overlayRunKind")?:"screen"
        require(runKind in setOf("screen","repeat","thermal","endurance"))
        val block=args.getString("overlayBlock")?.toIntOrNull()?:0
        val chosen=args.getString("overlayCandidate")?.toIntOrNull()?:0
        require(when(runKind){"repeat"->block in 1..6 && chosen>=2;"thermal"->block in 1..2;else->block==0})
        require(runKind=="screen" || (feedProof && runKind=="endurance") || (runKind=="repeat" && proof in setOf("full25","full50")) || proof in setOf("atlas50","coord50","surface50","raw50",
            "atlas25","coord25","surface25","raw25"))
        val sustained=runKind=="thermal"||runKind=="endurance"
        require(!continuous || (runKind=="screen" && traceHud))
        require(runKind!="thermal" || (proof in setOf("atlas50", "atlas25") && scope==OverlayScope.MAP && chosen==5))
        require(runKind!="endurance" || feedProof || scope==OverlayScope.BOTH)
        val screenPhase=args.getString("feedScreenPhaseMs")?.toLongOrNull()
        require(screenPhase==null||(feedProof&&!sustained&&screenPhase==10_000L))
        val shortProtocol=args.getString("planIShortProtocol")=="true"
        require(!shortProtocol||(feedProof&&traceHud&&runKind in setOf("screen","endurance")))
        val focusDuration=args.getString("planIFocusPhaseMs")?.toLongOrNull()
        require(args.getString("planIFocusPhaseMs")==null || (focusDuration==120_000L &&
            shortProtocol && continuous && feedProof && traceHud && runKind=="screen" &&
            feedCount==4 && feedQuality=="sd576" && proof=="feeds50"))
        val releaseCadence=args.getString("planJReleaseCadence")=="true"
        require(!releaseCadence || (proof=="cadence50" && runKind=="screen" && !shortProtocol))
        val phaseMs=if(releaseCadence)10_000L else if(shortProtocol){if(runKind=="endurance")120_000L else focusDuration?:10_000L}else when(runKind){"thermal"->300_000L;"endurance"->300_000L;else->screenPhase?:30_000L}
        require(proof in setOf("smoke25", "long50", "full50", "full25", "history50", "cadence50", "atlas50", "coord50", "surface50",
            "atlas25", "coord25", "surface25","raw25","raw50","feeds25","feeds50"))
        val sourceFps=if(proof=="smoke25")0 else if(proof.endsWith("25"))25 else 50
        val rawProof=proof=="raw50"||proof=="raw25"
        require(!rawProof || scope!=OverlayScope.OFF)
        val coordProof=proof=="coord50" || proof=="coord25"
        val surfaceProof=proof=="surface50" || proof=="surface25"
        require(!surfaceProof || scope!=OverlayScope.OFF)
        val atlasProof = proof == "atlas50" || proof=="atlas25" || coordProof
        require(if(coordProof) scope==OverlayScope.BOTH else !atlasProof || scope == OverlayScope.MAP || scope == OverlayScope.TOWER)
        val cadenceProof = proof == "cadence50"
        val historyProof = proof == "history50" || cadenceProof || feedProof
        require(feedProof || !historyProof || scope == OverlayScope.BOTH)
        val motionAdmission = args.getString("overlayMotionAdmission") == "true"
        val recordOverlayProof=atlasProof||rawProof||feedProof||motionAdmission
        val longProof = proof != "smoke25"
        val fixtureName = if (longProof) "pitwall_overlay_${sourceFps}fps.mp4" else "hevc_tizen_cmaf_grid.mp4"
        val fixtureLabel = if (longProof) "22drivers_22rows_clear_atlas$sourceFps" else "22drivers_22rows_clear2tile"
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val preferences = activity.getSharedPreferences("f1mv", Context.MODE_PRIVATE)
        val oldHints = preferences.getBoolean("overlayPerformanceHints", false)
        val selectedFeedTrial=if(feedProof)readFeedTrial(instrumentation,scope,feedCase)else null
        val trial = mutableStateOf(selectedFeedTrial?:Trial(OverlayRendererMode.COMPOSE, false, 0))
        val activeScope=mutableStateOf(if(continuous)OverlayScope.OFF else scope)
        val sharedTiming=if(continuous)offlineHudTiming(historyProof)else null
        if(feedProof && args.getString("planIHudMetrics")=="true"){
            planITraceCalibration()
            if(scope.map || sequence.any{it.first.map})planIMapOracle(sharedTiming?:offlineHudTiming(true))
        }
        val measurement = AtomicReference<Measurements?>(null)
        val metricsThread = HandlerThread("OverlayComparisonMetrics").apply { start() }
        val frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            measurement.get()?.add(FrameSample(metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                metrics.getMetric(FrameMetrics.DEADLINE), metrics.getMetric(FrameMetrics.GPU_DURATION)), dropped)
        }
        val failure = AtomicReference<String?>(null)
        val ready = CountDownLatch(1)
        val codecCallbacks = AtomicLong()
        val videoSubmissions = AtomicLong()
        val latched = AtomicLong()
        val activeFlow=AtomicReference<HudVideoFlow?>()
        val lastLatchTimestamp = AtomicLong(Long.MIN_VALUE)
        val correlation = if (longProof) SceneCodecTimestampCorrelation() else null
        var proofStartedMs = 0L
        var proofLatchBaseline = 0L
        var videoScene: VideoScene? = null
        var playback: HevcComposedPlayback? = null
        var activePlayer:ExoPlayer?=null
        var rustFixture:RustFeedBenchmarkFixture?=null
        val activeDecoders=AtomicInteger()
        val peakDecoders=AtomicInteger()
        val decoderInitializations=AtomicInteger()
        val decoderReleases=AtomicInteger()
        val decoderName=AtomicReference<String?>()
        val bufferCount=AtomicLong()
        val bufferMs=AtomicLong()
        val bufferStarted=AtomicLong(-1L)
        val droppedFrameEvents=AtomicLong()
        val firstFrameMs=AtomicLong(-1L)
        val prepareStarted=AtomicLong(-1L)
        val decoderStartFrameMs=AtomicLong(-1L)
        val seekCodecStarted=AtomicLong(0L)
        val seekCodecTarget=AtomicLong(-1L)
        val seekCodecSamples=java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val coldStarted=SystemClock.elapsedRealtime()
        var archivePrepareMs=0L
        var video: ProtectedDecoderSceneView? = null
        var overlay: ComposeView? = null
        val initialGraphics=app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys
        val initialAllocatorCount=Media3MemoryOwners.snapshot().first
        val initialRetirementFailures=app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount()
        val replayRoot=if(runKind=="endurance")java.io.File(activity.cacheDir,"r4-soak-"+java.util.UUID.randomUUID()).apply{check(mkdirs())} else null
        val replayFixture=if(replayRoot!=null)offlineHudTiming(archiveProof=true) else null
        val replayCache=replayRoot?.let{ReplayCoreCache(it,987654321L)}
        if(replayFixture!=null)check(replayFixture.radioBase.startsWith(LiveTimingArchive.BASE)&&!replayFixture.live)
        try {
            OverlayAtlasExperiment.recording = recordOverlayProof
            OverlayAtlasExperiment.motionAdmission = motionAdmission
            Log.i("PitwallOverlayTrial", "MOTION_ADMISSION_REQUESTED value=$motionAdmission scope=$scope proof=$proof")
            if(feedProof){
                Log.i("PitwallFeedBench","FEED_BASELINE case=$feedCase feeds=$feedCount quality=$feedQuality fps=$sourceFps "+memory(activity).fields)
                val c=checkNotNull(selectedFeedTrial)
                preferences.edit().putBoolean("overlayPerformanceHints",c.hints).apply()
                OverlayAtlasExperiment.requested=c.atlas
                OverlayAtlasExperiment.instancing=c.instancing
                OverlayAtlasExperiment.damage=c.damage
                OverlayAtlasExperiment.coordinated=c.coordinated
                OverlayAtlasExperiment.rawSurface=c.rawSurface
                OverlayAtlasExperiment.completeRawMap=c.fullRaw
                OverlayAtlasExperiment.completeRawTower=c.fullRaw
                OverlayAtlasExperiment.swappy=c.swappy
                OverlayAtlasExperiment.fineTower=c.fineTower
                val preparing=SystemClock.elapsedRealtime()
                rustFixture=RustFeedBenchmarkFixture.open(instrumentation,feedCount,sourceFps,feedQuality,
                    logicalSeconds=if(focusDuration!=null)150 else 120)
                archivePrepareMs=SystemClock.elapsedRealtime()-preparing
            }
            val full = if(feedProof) ByteArray(0) else instrumentation.context.assets.open(fixtureName).use { it.readBytes() }
            val fixtureSha=rustFixture?.fixtureSha?:java.security.MessageDigest.getInstance("SHA-256").digest(full).joinToString(""){"%02x".format(it.toInt() and 255)}
            val boxes = splitBoxes(full)
            val firstMoof = boxes.firstOrNull { it.first == "moof" }?.second?:0
            val media = boxes.filter { it.second >= firstMoof }.chunked(2).map {
                require(it.size == 2 && it[0].first == "moof" && it[1].first == "mdat")
                full.copyOfRange(it[0].second, it[1].third)
            }
            instrumentation.runOnMainSync {
                activity.window.addOnFrameMetricsAvailableListener(frameListener, Handler(metricsThread.looper))
                val fixture=rustFixture
                val player=if(fixture!=null) fixture.createPlayer(activity) else {
                    val source=HevcComposedPlayback(activity,full.copyOfRange(0,firstMoof),media)
                    playback=source
                    if(longProof){
                        assertEquals("Verified $sourceFps fps fixture sample count",52*sourceFps,source.sampleCount)
                        assertEquals(1920,source.outputWidth)
                        assertEquals(540,source.outputHeight)
                    }
                    source.player
                }
                activePlayer=player
                player.repeatMode = if (longProof && !sustained) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
                if(feedProof){
                    player.addAnalyticsListener(object:AnalyticsListener{
                        override fun onVideoDecoderInitialized(eventTime:AnalyticsListener.EventTime,name:String,
                            initializedTimestampMs:Long,initializationDurationMs:Long){
                            decoderName.set(name);decoderInitializations.incrementAndGet()
                            val count=activeDecoders.incrementAndGet()
                            peakDecoders.updateAndGet{maxOf(it,count)}
                        }
                        override fun onVideoDecoderReleased(eventTime:AnalyticsListener.EventTime,decoderName:String){
                            decoderReleases.incrementAndGet();activeDecoders.decrementAndGet()
                        }
                        override fun onDroppedVideoFrames(eventTime:AnalyticsListener.EventTime,droppedFrames:Int,elapsedMs:Long){
                            // Independent callback count, not a display scanout measurement.
                            droppedFrameEvents.addAndGet(droppedFrames.toLong())
                        }
                    })
                }
                // Media3 DecoderCounters can be replaced at a loop/seek. Count
                // real codec callbacks and successful new-image EGL submissions
                // independently across the entire fixture lifetime.
                player.setVideoFrameMetadataListener(object : VideoFrameMetadataListener {
                    override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long,
                        releaseTimeNs: Long, format: Format, mediaFormat: MediaFormat?) {
                        correlation?.onCodecFrame(presentationTimeUs, releaseTimeNs, System.nanoTime())
                        codecCallbacks.incrementAndGet()
                        if(feedProof){
                            val target=seekCodecTarget.get()
                            val request=seekCodecStarted.get()
                            if(target>=0L&&request>0L&&kotlin.math.abs(presentationTimeUs-target)<=1_000_000L&&
                                seekCodecStarted.compareAndSet(request,0L)){
                                seekCodecSamples.add((System.nanoTime()-request).coerceAtLeast(0L)/1_000_000L)
                            }
                        }
                    }
                })
                player.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState:Int){
                        if(!feedProof)return
                        if(playbackState==Player.STATE_BUFFERING){
                            if(bufferStarted.compareAndSet(-1L,SystemClock.elapsedRealtime())) bufferCount.incrementAndGet()
                        }else{
                            val previous=bufferStarted.getAndSet(-1L)
                            if(previous>=0L) bufferMs.addAndGet(SystemClock.elapsedRealtime()-previous)
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        failure.set(error.errorCodeName); ready.countDown()
                    }
                })
                video = ProtectedDecoderSceneView(activity, protectedOutput = false).apply {
                    onFirstFrame = {
                        val now=SystemClock.elapsedRealtime()
                        firstFrameMs.compareAndSet(-1L,now-coldStarted)
                        val begin=prepareStarted.get()
                        if(begin>=0)decoderStartFrameMs.compareAndSet(-1L,now-begin)
                        ready.countDown()
                    }
                    onClearVideoSubmittedForTest = { videoSubmissions.incrementAndGet() }
                    onClearVideoFlowForTest={outcome,ns,hz->activeFlow.get()?.observe(outcome,ns,hz)}
                    onClearVideoPresentedForTest={submit,present->activeFlow.get()?.observePresentation(submit,present)}
                    if (longProof) onClearVideoLatchedForTest = { timestamp ->
                        if (timestamp > 0 && lastLatchTimestamp.getAndSet(timestamp) != timestamp) latched.incrementAndGet()
                    }
                    onFailure = { failure.set(it); ready.countDown() }
                }
                activity.root.addView(video, FrameLayout.LayoutParams(-1, -1))
                videoScene = fixture?.scene()?:VideoScene(800f, 600f, checkNotNull(playback).outputWidth,
                    checkNotNull(playback).outputHeight, 2, listOf(VideoWindow(10, 0, 0f, 0f, 400f, 225f, 0f),
                        VideoWindow(11, 1, 400f, 300f, 400f, 225f, 1f)),
                    sourceFrameRate = sourceFps.toDouble())
                video!!.bind(player, requireNotNull(videoScene), correlation = correlation)
                overlay = ComposeView(activity).apply {
                    setContent { AppTheme { val selection = trial.value; val scope=activeScope.value; key(selection,scope) { CompositionLocalProvider(LocalPlanIHudOptions provides selection.research){if(!feedProof||scope!=OverlayScope.OFF)Fixture(selection.mode, selection.map, scope, selection.towerMode,
                        if (longProof) ({ player.currentPosition.coerceAtLeast(0L).let{if(feedProof)it%52_000L else it} }) else null,
                        selection.foreground, selection.rowOffscreen, historyProof, cadenceProof,
                        selection.intervalNs, selection.frozen,selection.panelStrategy,rawProof||feedProof,selection.combinedRaw,sharedTiming) } } } }
                }
                activity.root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
                prepareStarted.set(SystemClock.elapsedRealtime())
                player.prepare()
                player.play()
            }
            assertTrue("Clear video never presented", ready.await(30, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError(it) }
            fun startPhase(positionMs: Long, speed: Float): Pair<Long, Long> {
                var before = 0L to 0L
                instrumentation.runOnMainSync {
                    val player = requireNotNull(activePlayer)
                    player.pause()
                    before = codecCallbacks.get() to videoSubmissions.get()
                    if(feedProof){
                        rustFixture?.archive?.prioritizeSeek(positionMs)
                        seekCodecTarget.set(positionMs*1000L);seekCodecStarted.set(System.nanoTime())
                    }
                    player.seekTo(positionMs)
                    player.setPlaybackSpeed(speed)
                    requireNotNull(video).bind(player, requireNotNull(videoScene), speed, correlation)
                    if (longProof) {
                        before = codecCallbacks.get() to videoSubmissions.get()
                        proofLatchBaseline = latched.get()
                        proofStartedMs = SystemClock.elapsedRealtime()
                    }
                    activeFlow.set(HudVideoFlow(System.nanoTime(),activity.display?.refreshRate?:-1f))
                    player.play()
                }
                return before
            }
            fun requireFreshOutput(candidate: Trial, phase: String, before: Pair<Long, Long>): Pair<Long, Long> {
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                var codec: Long
                var submitted: Long
                do {
                    failure.get()?.let { throw AssertionError(it) }
                    codec = codecCallbacks.get() - before.first
                    submitted = videoSubmissions.get() - before.second
                    if (codec >= 2L && submitted >= 2L) return codec to submitted
                    SystemClock.sleep(50L)
                } while (SystemClock.elapsedRealtime() < deadline)
                var state = ""
                instrumentation.runOnMainSync {
                    val player = requireNotNull(activePlayer)
                    state = "state=${player.playbackState} playing=${player.isPlaying} " +
                        "positionMs=${player.currentPosition} durationMs=${player.duration} speed=${player.playbackParameters.speed}"
                }
                val detail = "backend=${candidate.mode} map=${candidate.map} trial=${candidate.ordinal} " +
                    "phase=$phase codecCallbacks=$codec newVideoSubmissions=$submitted $state"
                Log.e("PitwallOverlayTrial", "OUTPUT_FAILURE $detail")
                throw AssertionError("No fresh decoded video submitted during playback phase: $detail")
            }
            // Reverse the candidate order on the second pass to reduce warm-cache bias.
            val trials = listOf(Trial(OverlayRendererMode.COMPOSE, false, 1),
                Trial(OverlayRendererMode.NATIVE, false, 2), Trial(OverlayRendererMode.GLES, false, 3),
                Trial(OverlayRendererMode.GLES, true, 4), Trial(OverlayRendererMode.NATIVE, false, 5),
                Trial(OverlayRendererMode.COMPOSE, false, 6))
            val candidatesForProof = if(feedProof){
                if(continuous)sequence.mapIndexed{index,(sc,name)->readFeedTrial(instrumentation,sc,name).copy(ordinal=index+1)}else listOf(checkNotNull(selectedFeedTrial))
            } else if(rawProof) {
                val control=Trial(OverlayRendererMode.GLES,false,1)
                listOf(control,control.copy(ordinal=2,rawSurface=true,fullRaw=true))+
                    (if(scope==OverlayScope.BOTH)listOf(control.copy(ordinal=3,rawSurface=true,fullRaw=true,combinedRaw=true))else emptyList())
            } else if(surfaceProof) {
                val control=Trial(OverlayRendererMode.COMPOSE,false,1)
                listOf(control,control.copy(ordinal=2,panelStrategy=1)) +
                    if(scope==OverlayScope.BOTH)listOf(control.copy(ordinal=3,panelStrategy=2))else emptyList()
            } else if(coordProof) listOf(
                Trial(OverlayRendererMode.GLES,false,1,atlas=true),
                Trial(OverlayRendererMode.GLES,false,2,atlas=true,coordinated=true),
                // Same guest/fixture/scope: integrated game-engine candidate vs native.
                Trial(OverlayRendererMode.GLES,false,3,atlas=true,coordinated=true,instancing=true,fineTower=true),
                Trial(OverlayRendererMode.NATIVE,false,4)
            ) else if (atlasProof) listOf(
                Trial(OverlayRendererMode.GLES, false, 1),
                Trial(OverlayRendererMode.GLES, false, 2, atlas = true),
                Trial(OverlayRendererMode.GLES, false, 3, atlas = true, instancing = true),
                Trial(OverlayRendererMode.GLES, false, 4, atlas = true, damage = true),
                Trial(OverlayRendererMode.GLES, true, 5, atlas = true),
                Trial(OverlayRendererMode.GLES,false,6,atlas=true,rawSurface=true),
                Trial(OverlayRendererMode.GLES,false,7,atlas=true,swappy=true)
            ) + (if(scope==OverlayScope.TOWER)listOf(Trial(OverlayRendererMode.GLES,false,8,atlas=true,fineTower=true))else emptyList())
            else if (cadenceProof) listOf(
                Trial(OverlayRendererMode.COMPOSE, false, 1),
                Trial(OverlayRendererMode.COMPOSE, false, 2, intervalNs = 30_000_000L),
                Trial(OverlayRendererMode.COMPOSE, false, 3, intervalNs = 45_000_000L),
                Trial(OverlayRendererMode.COMPOSE, false, 4, foreground = TrackForegroundMode.SAMPLE_ONLY),
                Trial(OverlayRendererMode.COMPOSE, false, 5, frozen = true)
            ) else if (historyProof) listOf(
                Trial(OverlayRendererMode.COMPOSE, false, 1),
                Trial(OverlayRendererMode.COMPOSE, false, 2, foreground = TrackForegroundMode.RETAINED,
                    rowOffscreen = false)
            ) else if (longProof) {
                val candidates = listOf(Trial(OverlayRendererMode.COMPOSE, false, 1),
                    Trial(OverlayRendererMode.COMPOSE, false, 2, towerMode = OverlayRendererMode.NATIVE),
                    Trial(OverlayRendererMode.NATIVE, false, 3, towerMode = OverlayRendererMode.COMPOSE),
                    Trial(OverlayRendererMode.NATIVE, false, 4), Trial(OverlayRendererMode.GLES, false, 5))
                when (scope) {
                    OverlayScope.OFF -> listOf(candidates.first())
                    OverlayScope.BOTH -> if (proof == "long50") candidates.take(3) else
                        MapTrial.entries.flatMapIndexed { i, map -> candidates.map { it.copy(map = map, ordinal = i * candidates.size + it.ordinal) } }
                    OverlayScope.MAP -> if (proof == "long50") listOf(TrackForegroundMode.FULL, TrackForegroundMode.STATIC_ONLY,
                        TrackForegroundMode.DOTS_ONLY, TrackForegroundMode.RETAINED).mapIndexed { index, foreground ->
                        candidates.first().copy(ordinal = index + 1, foreground = foreground)
                    } else MapTrial.entries.flatMapIndexed { i, map -> candidates.filter { it.mode == it.towerMode }.map { it.copy(map = map, ordinal = i * candidates.size + it.ordinal) } }
                    OverlayScope.TOWER -> if (proof == "long50") listOf(candidates.first(), candidates.first().copy(ordinal = 2, rowOffscreen = false)) else
                        MapTrial.entries.flatMapIndexed { i, map -> candidates.filter { it.mode == it.towerMode }.map { it.copy(map = map, ordinal = i * candidates.size + it.ordinal) } }
                }
            } else when (scope) {
                OverlayScope.BOTH, OverlayScope.MAP -> MapTrial.entries.flatMapIndexed { i, map ->
                    trials.map { it.copy(ordinal = it.ordinal + i * trials.size, map = map) }
                }
                OverlayScope.TOWER -> trials
                OverlayScope.OFF -> listOf(trials.first(), trials.last())
            }
            val selectedTrials=when(runKind) {
                "screen"->candidatesForProof
                "endurance"->if(feedProof)candidatesForProof else listOf(candidatesForProof.single{it.ordinal==chosen})
                else->{
                    val controlOrdinal=if(proof in setOf("full25","full50"))((chosen-1)/5)*5+1 else if(coordProof && chosen==3)4 else if(proof in setOf("atlas50", "atlas25") && chosen>2)2 else 1
                    val pair=listOf(candidatesForProof.single{it.ordinal==controlOrdinal},
                        candidatesForProof.single{it.ordinal==chosen})
                    if(block%2==0&&runKind in setOf("repeat","thermal"))pair.reversed()else pair
                }
            }
            for ((index,candidate) in selectedTrials.withIndex()) {
                if(continuous){
                    scope=sequence[index].first
                    feedCase=sequence[index].second
                    Log.i("PitwallPlanI","PLAN_I_WINDOW_BEGIN index=$index scope=$scope variant=$feedCase")
                    // Retire the preceding HUD owners, retaining the video
                    // scene/decoder and bounded unpinned caches. Do not compare
                    // a new HUD while the preceding worker is still draining.
                    instrumentation.runOnMainSync {
                        activePlayer?.pause()
                        activeScope.value=OverlayScope.OFF
                    }
                    instrumentation.waitForIdleSync()
                    val hudDeadline=SystemClock.elapsedRealtime()+15_000L
                    fun hudIdle():Boolean {
                        val owners=HudWorkerAdmission.fields()+OverlayRasterOwnership.fields()+OverlayGpuAdmission.fields()
                        val values=owners.trim().split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
                        return listOf("hudWorkers","hudQuarantinedWorkers","hudRasterPinnedBytes","hudGpuReservedBytes").all { values[it]?.toLongOrNull()==0L }
                    }
                    while(!hudIdle()&&SystemClock.elapsedRealtime()<hudDeadline)SystemClock.sleep(50)
                    assertTrue("Previous HUD owners did not retire",hudIdle())
                    assertEquals("Retirement failure between HUD windows",initialRetirementFailures,app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount())
                    Log.i("PitwallPlanI","PLAN_I_TRANSITION_READY index=$index scope=$scope variant=$feedCase activeDecoders=${activeDecoders.get()}")
                    assertEquals("Continuous decoder lost",1,activeDecoders.get())
                    // Seek samples are scoped to this window, not the session.
                    seekCodecSamples.clear()
                }
                instrumentation.runOnMainSync {
                    preferences.edit().putBoolean("overlayPerformanceHints", candidate.hints).apply()
                    activePlayer?.pause()
                    OverlayAtlasExperiment.requested = candidate.atlas
                    OverlayAtlasExperiment.instancing = candidate.instancing
                    OverlayAtlasExperiment.damage = candidate.damage
                    OverlayAtlasExperiment.coordinated = candidate.coordinated
                    OverlayAtlasExperiment.rawSurface=candidate.rawSurface
                    OverlayAtlasExperiment.completeRawMap=candidate.fullRaw
                    OverlayAtlasExperiment.completeRawTower=candidate.fullRaw
                    OverlayAtlasExperiment.swappy=candidate.swappy
                    OverlayAtlasExperiment.fineTower=candidate.fineTower
                    activeScope.value=scope
                    trial.value = candidate
                }
                SystemClock.sleep(2_000)
                // Plan I is research, not a minimum-FPS acceptance test.
                // Static/sampler-only ablations, independently owned surfaces,
                // and retained/dirty rendering need their own phase evidence.
                // The host revalidates sealed per-panel trace and owner records.
                // This applies to independent repeats/stress as well as warm
                // windows; legacy correctness trials retain the old gate.
                val researchLiveness=feedProof && traceHud && shortProtocol
                instrumentation.runOnMainSync {
                    val root = requireNotNull(overlay)
                    assertEquals("Native map + tower selection or fallback", candidate.expected(scope, OverlayRendererMode.NATIVE),
                        countViews(root, OverlayNativeMarkerView::class.java))
                    assertEquals("GLES map + tower selection or fallback", if(candidate.combinedRaw)1 else candidate.expected(scope, OverlayRendererMode.GLES),
                        countViews(root, OverlayGlMarkerView::class.java)+countViews(root,OverlayRawMarkerView::class.java))
                }
                // Keep the entire run, including the faster second phase. At 120 Hz
                // the old 4096-entry prefix ended after only 34 seconds.
                val measuredMs = if (longProof) phaseMs * (if (shortProtocol) 1 else 2) else 5500L
                val samples = Measurements(((measuredMs + 5000L) * 144 / 1000)
                    .coerceIn(4096L, 100_000L).toInt())
                val gcBefore=Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
                val gcTimeBefore=Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull()
                val allocationBefore=Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
                val droppedBefore=droppedFrameEvents.get()
                val buffersBefore=bufferCount.get()
                val bufferTimeBefore=bufferMs.get()
                val cpu = Process.getElapsedCpuTime()
                val started = SystemClock.elapsedRealtime()
                val memoryBefore = memory(activity)
                var peakMemory=memoryBefore
                var peakPss=memoryBefore.first
                val power=activity.getSystemService(android.os.PowerManager::class.java)
                val battery=activity.getSystemService(android.os.BatteryManager::class.java)
                val energyBefore=if(sustained||feedProof) battery?.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
                    ?:Long.MIN_VALUE else Long.MIN_VALUE
                var maxThermal=if(sustained||feedProof)power?.currentThermalStatus?:-1 else -1
                var seeks=0
                var minChunkSubmissions=Long.MAX_VALUE
                fun waitPhase(duration:Long,speed:Float) {
                    if(!sustained&&!feedProof){SystemClock.sleep(duration);return}
                    val start=SystemClock.elapsedRealtime()
                    val chunks=if(focusDuration!=null)20 else if(feedProof&&!sustained)6 else if(shortProtocol&&runKind=="endurance")20 else if(runKind=="endurance")50 else 60
                    var prior=videoSubmissions.get()
                    for(i in 1..chunks) {
                        val due=start+duration*i/chunks
                        SystemClock.sleep((due-SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        failure.get()?.let{throw AssertionError(it)}
                        val sampled=memory(activity)
                        if(sampled.first>peakPss){peakPss=sampled.first;peakMemory=sampled}
                        maxThermal=maxOf(maxThermal,power?.currentThermalStatus?:-1)
                        val fresh=videoSubmissions.get()-prior
                        minChunkSubmissions=minOf(minChunkSubmissions,fresh)
                        if(feedProof){
                            val archive=checkNotNull(rustFixture).archive
                            instrumentation.runOnMainSync{
                                val p=checkNotNull(activePlayer)
                                archive.updateNativePlaybackDemand(p.currentPosition,p.totalBufferedDuration,p.playbackParameters.speed,p.isPlaying)
                            }
                            Log.i("PitwallFeedBench","FEED_SAMPLE case=$feedCase feeds=$feedCount quality=$feedQuality speed=$speed chunk=$i fresh=$fresh "+sampled.fields)
                        }
                        if(sustained)assertTrue("Sustained playback stopped at chunk $i",fresh>=2)
                        prior=videoSubmissions.get()
                        if(runKind=="endurance") {
                            val target=if(seeks%2==0) ((seeks*7919L)%40_000L) else 100L
                            instrumentation.runOnMainSync {
                                val player=checkNotNull(activePlayer)
                                player.pause()
                                if(feedProof){
                                    rustFixture?.archive?.prioritizeSeek(target)
                                    seekCodecTarget.set(target*1000L);seekCodecStarted.set(System.nanoTime())
                                }
                                player.seekTo(target);player.setPlaybackSpeed(speed)
                                if(seeks%5==0) trial.value=candidate.copy(ordinal=1000+seeks)
                                player.play()
                            }
                            // Run production replay cache read/write on this instrumentation
                            // thread, not on Main or the rendering worker.
                            replayCache?.let { cache ->
                                val timing=checkNotNull(replayFixture)
                                if(seeks%10==0)assertTrue("Replay checkpoint write",cache.writePreview(timing,target,target){})
                                val restored=cache.readPreview(target,checkActive={})
                                if(seeks%10==0)assertNotNull("Fresh replay checkpoint unreadable",restored)
                            }
                            seeks++
                        }
                    }
                }
                measurement.set(samples)
                val normalLatchBefore = latched.get()
                val normalStarted = SystemClock.elapsedRealtime()
                if(feedProof)Log.i("PitwallFeedBench","FEED_PHASE_BEGIN case=$feedCase speed=1x")
                if(traceHud)PlanIHudTrace.begin("1x")
                val normalBefore = startPhase(0L, 1f)
                waitPhase(if(longProof)phaseMs else 1_500L,1f)
                val normal = if (longProof) {
                    (codecCallbacks.get() - normalBefore.first to videoSubmissions.get() - normalBefore.second).also {
                        assertTrue("50fps 1x liveness", it.first >= 2 && it.second >= 2)
                    }
                } else requireFreshOutput(candidate, "1x", normalBefore)
                val normalElapsed = SystemClock.elapsedRealtime() - (if (longProof) proofStartedMs else normalStarted)
                val normalLatched = latched.get() - (if (longProof) proofLatchBaseline else normalLatchBefore)
                val normalFlow=checkNotNull(activeFlow.getAndSet(null)).finish(System.nanoTime())
                if(traceHud)PlanIHudTrace.finish()
                if(feedProof)instrumentation.runOnMainSync{
                    val p=checkNotNull(activePlayer)
                    Log.i("PitwallFeedBench","FEED_PHASE_END case=$feedCase speed=1x positionMs=${p.currentPosition} bufferedMs=${p.totalBufferedDuration}")
                }
                var fast = 0L to 0L
                var fastElapsed = 0L
                var fastLatched = 0L
                var fastFlow = normalFlow
                if(!shortProtocol) {
                instrumentation.runOnMainSync { activePlayer?.pause() }
                SystemClock.sleep(500)
                val fastLatchBefore = latched.get()
                val fastStarted = SystemClock.elapsedRealtime()
                if(feedProof)Log.i("PitwallFeedBench","FEED_PHASE_BEGIN case=$feedCase speed=15x")
                if(traceHud)PlanIHudTrace.begin("15x")
                val fastBefore = startPhase(if(feedProof)58_100L else 100L, 1.5f)
                waitPhase(if(longProof)phaseMs else 4_000L,1.5f)
                    val fastResult = if (longProof) {
                    (codecCallbacks.get() - fastBefore.first to videoSubmissions.get() - fastBefore.second).also {
                        assertTrue("50fps 1.5x liveness", it.first >= 2 && it.second >= 2)
                    }
                } else requireFreshOutput(candidate, "seek_1.5x", fastBefore)
                val elapsedFast = SystemClock.elapsedRealtime() - (if (longProof) proofStartedMs else fastStarted)
                val latchedFast = latched.get() - (if (longProof) proofLatchBaseline else fastLatchBefore)
                val flowFast=checkNotNull(activeFlow.getAndSet(null)).finish(System.nanoTime())
                if(traceHud)PlanIHudTrace.finish()
                if(feedProof)instrumentation.runOnMainSync{
                    val p=checkNotNull(activePlayer)
                    Log.i("PitwallFeedBench","FEED_PHASE_END case=$feedCase speed=15x positionMs=${p.currentPosition} bufferedMs=${p.totalBufferedDuration}")
                }
                    fast=fastResult
                    fastElapsed=elapsedFast
                    fastLatched=latchedFast
                    fastFlow=flowFast
                }
                expectedHz?.let { hz ->
                    for (phase in if(shortProtocol)listOf(normalFlow)else listOf(normalFlow,fastFlow)) {
                        assertTrue("Requested display mode $hz Hz not held: "+phase.refreshMin+".."+phase.refreshMax,
                            kotlin.math.abs(phase.refreshMin-hz)<=0.5f && kotlin.math.abs(phase.refreshMax-hz)<=0.5f)
                    }
                }
                if (longProof) {
                    assertTrue("No distinct positive latch timestamps", normalLatched >= 2 && (shortProtocol || fastLatched >= 2))
                    instrumentation.runOnMainSync {
                        assertTrue("Non-looping proof unexpectedly ended", activePlayer?.playbackState != Player.STATE_ENDED)
                        assertTrue("No active correlation owner", correlation?.active == true)
                    }
                }
                measurement.set(null)
                val elapsed = SystemClock.elapsedRealtime() - started
                val cpuMs = Process.getElapsedCpuTime() - cpu
                val memoryAfter = memory(activity)
                if(memoryAfter.first>peakPss){peakPss=memoryAfter.first;peakMemory=memoryAfter}
                for((name,sample) in listOf("before" to memoryBefore,"after" to memoryAfter,"sampledPeak" to peakMemory)) {
                    Log.i("PitwallOverlayTrial","memorySchema=1 memoryTrial=${candidate.ordinal} memorySample=$name proof=$proof scope=$scope runKind=$runKind block=$block fixtureSha256=$fixtureSha "+sample.fields)
                }
                if(runKind=="endurance"){if(shortProtocol)assertEquals(20,seeks) else assertEquals(100,seeks)}
                val energyAfter=if(sustained||feedProof)battery?.getLongProperty(android.os.BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
                    ?:Long.MIN_VALUE else Long.MIN_VALUE
                val energyDelta=if(energyBefore!=Long.MIN_VALUE && energyAfter!=Long.MIN_VALUE)
                    (energyBefore-energyAfter).toString() else "UNAVAILABLE"
                val (frames, missed) = samples.snapshot()
                val durations = frames.map { it.total }.filter { it > 0L }.sorted()
                if (!researchLiveness && scope != OverlayScope.OFF && candidate.panelStrategy==0 && !candidate.fullRaw)
                    assertTrue("No actual window animation for ${candidate.mode} / $scope", durations.size >= 10)
                // Separate SurfaceView video can update without host-window FrameMetrics.
                val deadlineMisses = frames.count { it.deadline > 0L && it.total > it.deadline }
                val gpu = frames.map { it.gpu }.filter { it >= 0L }.sorted()
                instrumentation.runOnMainSync {
                    val root = requireNotNull(overlay)
                    assertEquals(candidate.expected(scope, OverlayRendererMode.NATIVE), countViews(root, OverlayNativeMarkerView::class.java))
                    assertEquals(if(candidate.combinedRaw)1 else candidate.expected(scope, OverlayRendererMode.GLES), countViews(root, OverlayGlMarkerView::class.java)+countViews(root,OverlayRawMarkerView::class.java))
                    val counters = activePlayer?.videoDecoderCounters
                    counters?.ensureUpdated()
                    // These generation-scoped counters remain diagnostic only.
                    // Both playback phases independently proved fresh codec and EGL output above.
                    assertNotNull("Missing decoder counters", counters)
                    val atlasStats = if (recordOverlayProof) atlasStats(root,traceHud) else OverlayAtlasProof()
                    if(researchLiveness){
                        // Report actual host samples without confusing a quiet
                        // HWUI window with a stalled independent HUD surface.
                        // Full raw ownership, renderer counts, codec activity,
                        // cache bounds and cleanup assertions below are intact.
                        Log.i("PitwallPlanI","PLAN_I_LIVENESS_V2 scope=$scope variant=$feedCase foreground=${candidate.foreground} "+
                            "rawOwners=${rawPresented(root)} hostFrames=${durations.size} swaps=${atlasStats.frames} "+
                            "qualification=PER_PANEL_PHASE_TRACE_NOT_SCANOUT")
                    }
                    if(rawProof||feedProof&&candidate.fullRaw) {
                        val expected=if(!candidate.fullRaw)0 else if(candidate.combinedRaw)1 else scope.panels
                        assertEquals("Complete raw panel not actually presented",expected,fullRawPresented(root))
                        assertTrue("No fresh overlay swaps",atlasStats.frames >= if(candidate.fullRaw) 10L else 1L)
                    }
                    val panels=panelStats(root)
                    val directNative=countDirectNative(root)
                    assertEquals("Wrong direct Native activation", (if(scope.map&&candidate.research.plainMap)1 else 0)+(if(scope.tower&&candidate.research.plainTower)1 else 0),directNative)
                    if(candidate.panelStrategy!=0) {
                        val expected=if(candidate.panelStrategy in 2..4)1 else scope.panels
                        assertEquals("Complete panel surface fallback",expected,panels.first)
                        assertTrue("No embedded panel draw",panels.second>0L)
                    }
                    if (recordOverlayProof) {
                        assertTrue("Logical GPU cache exceeds per-worker budget",
                            atlasStats.maxWorkerTextureBytes <= OVERLAY_SPRITE_BYTE_BUDGET)
                        assertTrue("Padded upload scratch exceeds per-worker budget",
                            atlasStats.maxWorkerUploadScratchBytes <= OVERLAY_SPRITE_BYTE_BUDGET)
                    }
                    if ((atlasProof||feedProof) && candidate.expected(scope,OverlayRendererMode.GLES)>0) {
                        assertTrue("No actual overlay swaps for atlas comparison", atlasStats.frames > 0)
                        if (!candidate.atlas) assertEquals(0L, atlasStats.atlasFrames)
                        if(candidate.coordinated) assertTrue("Coordinator never ran",atlasStats.coordinatedTicks>0)
                        else assertEquals(0L,atlasStats.coordinatedTicks)
                        // Fallback is retained evidence, not a performance win.
                        assertEquals(atlasStats.frames, if (candidate.atlas)
                            atlasStats.atlasFrames + atlasStats.fallbackFrames else atlasStats.frames)
                    } else if(coordProof||feedProof) {
                        assertEquals("Non-GLES reference cannot report GLES swaps",0L,atlasStats.frames)
                    }
                    if(feedProof){
                        assertEquals("Parallel decoders forbidden",1,peakDecoders.get())
                        assertEquals("Exactly one live video decoder",1,activeDecoders.get())
                        val decoder=checkNotNull(decoderName.get())
                        val codec=checkNotNull(MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull{it.name==decoder})
                        assertTrue("Unexpected software codec",codec.isHardwareAccelerated||app.grandvisor.tiled.ClearEmulatorCodecProof.permitted(codec))
                        val scene=checkNotNull(videoScene)
                        assertEquals(feedCount,scene.sources)
                        assertEquals(feedCount,scene.quads().size)
                        val pendingBuffer=bufferStarted.get().let{if(it>=0L)SystemClock.elapsedRealtime()-it else 0L}
                        fun delta(before:Long?,key:String):Long{
                            val after=Debug.getRuntimeStat(key)?.toLongOrNull()
                            return if(before!=null&&after!=null)(after-before).coerceAtLeast(0L) else -1L
                        }
                        val seekTimes=seekCodecSamples.toList().sorted()
                        Log.i("PitwallFeedBench","FEED_RESULT case=$feedCase feeds=$feedCount quality=$feedQuality fps=$sourceFps scope=$scope kind=$runKind requestedPhaseMs=$phaseMs "+
                            "fixtureSha256=$fixtureSha sourceWidth=${checkNotNull(rustFixture).archive.sourceDisplayWidth} sourceHeight=${checkNotNull(rustFixture).archive.sourceDisplayHeight} "+
                            "atlasWidth=${scene.atlasWidth} atlasHeight=${scene.atlasHeight} windows=${scene.windows.size} distinctSources=${scene.windows.map{it.source}.distinct().size} "+
                            "players=1 peakDecoders=${peakDecoders.get()} activeDecoders=${activeDecoders.get()} decoderInitializations=${decoderInitializations.get()} decoderReleases=${decoderReleases.get()} decoder=$decoder hardware=${codec.isHardwareAccelerated} "+
                            "archivePrepareMs=$archivePrepareMs startupMs=${firstFrameMs.get()} decoderStartupMs=${decoderStartFrameMs.get()} gcCount=${delta(gcBefore,"art.gc.gc-count")} gcMs=${delta(gcTimeBefore,"art.gc.gc-time")} allocatedBytes=${delta(allocationBefore,"art.gc.bytes-allocated")} "+
                            "bufferEpisodes=${bufferCount.get()-buffersBefore} bufferingMs=${(bufferMs.get()-bufferTimeBefore+pendingBuffer).coerceAtLeast(0L)} droppedEvents=${droppedFrameEvents.get()-droppedBefore} "+
                            "seekCodecSamples=${seekTimes.size} seekCodecP95Ms=${percentile(seekTimes,95)} minChunkFresh=$minChunkSubmissions")
                    }
                    Log.i("PitwallOverlayTrial", "backend=${candidate.mode} hints=${candidate.hints} trial=${candidate.ordinal} " +
                        "frames=${durations.size} elapsedMs=$elapsed cpuMs=$cpuMs p50Ns=${percentile(durations,50)} " +
                        "p95Ns=${percentile(durations,95)} p99Ns=${percentile(durations,99)} maxNs=${durations.lastOrNull() ?: -1L} deadlineMisses=$deadlineMisses " +
                        "gpuP95Ns=${percentile(gpu,95)} missedReports=$missed pssBeforeKiB=${memoryBefore.first} " +
                        "pssAfterKiB=${memoryAfter.first} graphicsBeforeKiB=${memoryBefore.second} graphicsAfterKiB=${memoryAfter.second} " +
                        "videoRenderedCumulative=${counters?.renderedOutputBufferCount ?: -1} " +
                        "videoDroppedCumulative=${counters?.droppedBufferCount ?: -1} " +
                        "videoCodecCallbacks1x=${normal.first} videoSubmitted1x=${normal.second} " +
                        (if(shortProtocol)"" else "videoCodecCallbacks15x=${fast.first} videoSubmitted15x=${fast.second} ") +
                        "videoPhase1xMs=$normalElapsed " + (if(shortProtocol)"" else "videoPhase15xMs=$fastElapsed ") +
                        "flowSchema=1 fixtureSha256=$fixtureSha ${normalFlow.fields("1x")} ${if(shortProtocol)"" else fastFlow.fields("15x")} " +
                        "map=${candidate.map} fixture=$fixtureLabel scope=$scope mapBackend=${candidate.mode} towerBackend=${candidate.towerMode} " +
                        "foreground=${candidate.foreground} rowOffscreen=${candidate.rowOffscreen} directNative=$directNative fullTowerRedraw=${candidate.research.fullTowerRedraw} intervalNs=${candidate.intervalNs} frozen=${candidate.frozen} proof=$proof sourceFps=$sourceFps latch1x=${if (longProof) normalLatched else -1} " +
                        (if(shortProtocol)"" else "latch15x=${if (longProof) fastLatched else -1} ") + "physicalPresentation=UNAVAILABLE releaseCadence=$releaseCadence " +
                        (if(researchLiveness)"livenessSchema=2 " else "") +
                        "correlationOwned=${correlation?.active == true} atlasRequested=${candidate.atlas} " +
                        "atlasFrames=${atlasStats.atlasFrames} atlasFallbackFrames=${atlasStats.fallbackFrames} " +
                        "overlaySwaps=${atlasStats.frames} overlayDrawCalls=${atlasStats.drawCalls} overlayUploads=${atlasStats.uploads} " +
                        "instancingRequested=${candidate.instancing} instancedFrames=${atlasStats.instancedFrames} " +
                        "damageRequested=${candidate.damage} damagedFrames=${atlasStats.damagedFrames} " +
                        "coordinatedRequested=${candidate.coordinated} coordinatedTicks=${atlasStats.coordinatedTicks} " +
                        "sharedTicks=${atlasStats.sharedTicks} hintedFrames=${atlasStats.hintedFrames} " +
                        "rawRequested=${candidate.rawSurface} rawViews=${rawPresented(root)} " +
                        "fullRawRequested=${candidate.fullRaw} combinedRaw=${candidate.combinedRaw} fullRawViews=${fullRawPresented(root)} " +
                        "swappyRequested=${candidate.swappy} swappyFrames=${atlasStats.swappyFrames} " +
                        "gpuFenceSupported=${atlasStats.gpuFenceSupported} gpuFenceCompleted=${atlasStats.gpuFenceCompleted} gpuFenceSkipped=${atlasStats.gpuFenceSkipped} gpuFenceFailed=${atlasStats.gpuFenceFailed} maxGpuFenceObservationNs=${atlasStats.maxGpuFenceObservationNs} " +
                        "hudPresentSupported=${atlasStats.presentSupported} hudPresentRequested=${atlasStats.presentRequested} hudPresentCompleted=${atlasStats.presentCompleted} hudPresentInvalid=${atlasStats.presentInvalid} hudPresentQueryFailed=${atlasStats.presentQueryFailed} hudPresentExpired=${atlasStats.presentExpired} hudPresentIdFailed=${atlasStats.presentIdFailed} hudPresentMaxDelayNs=${atlasStats.maxPresentDelayNs} " +
                        "fineTower=${candidate.fineTower} fineFrames=${atlasStats.fineFrames} incrementalUploads=${atlasStats.incrementalUploads} panelStrategy=${candidate.panelStrategy} panelActive=${panels.first} panelDraws=${panels.second} panelArea=${panels.third} " +
                        "maxWorkerTextureBytes=${if(recordOverlayProof)atlasStats.maxWorkerTextureBytes else -1L} " +
                        "maxWorkerUploadScratchBytes=${if(recordOverlayProof)atlasStats.maxWorkerUploadScratchBytes else -1L} " +
                        "runKind=$runKind block=$block chosen=$chosen peakPssKiB=$peakPss maxThermal=$maxThermal energyDeltaNWh=$energyDelta " +
                        "minChunkSubmissions=${if(sustained)minChunkSubmissions else -1L} seeks=$seeks displayHz=${activity.display?.refreshRate?:-1f}")
                }
                failure.get()?.let { throw AssertionError(it) }
                if(continuous){
                    instrumentation.runOnMainSync { activePlayer?.pause() }
                    Log.i("PitwallPlanI","PLAN_I_WINDOW_END index=$index scope=$scope variant=$feedCase")
                }
            }
        } finally {
            PlanIHudTrace.cancel()
            measurement.set(null)
            instrumentation.runOnMainSync {
                activity.window.removeOnFrameMetricsAvailableListener(frameListener)
                overlay?.let { it.disposeComposition(); activity.root.removeView(it) }
                video?.release()
                if(rustFixture!=null)rustFixture?.releasePlayer() else playback?.release()
                activePlayer=null
                preferences.edit().putBoolean("overlayPerformanceHints", oldHints).apply()
                activity.finish()
            }
            rustFixture?.close()
            if(feedProof)instrumentation.waitForIdleSync()
            OverlayAtlasExperiment.requested = false
            OverlayAtlasExperiment.instancing = false
            OverlayAtlasExperiment.damage = false
            OverlayAtlasExperiment.coordinated = false
            OverlayAtlasExperiment.rawSurface=false
            OverlayAtlasExperiment.completeRawMap=false
            OverlayAtlasExperiment.completeRawTower=false
            OverlayAtlasExperiment.swappy=false
            OverlayAtlasExperiment.fineTower=false
            OverlayAtlasExperiment.motionAdmission=false
            OverlayAtlasExperiment.recording = false
            metricsThread.quitSafely()
            metricsThread.join(2_000)
            if(replayRoot!=null){
                Log.i("PitwallOverlayTrial","soakReplayStorageSchema=1 "+ProcessMemoryDiagnostic.replayDiskFields(replayRoot))
                assertTrue("Replay soak cache cleanup",replayRoot.deleteRecursively())
            }
            if(sustained||feedProof){
                val deadline=SystemClock.elapsedRealtime()+15_000L
                fun nativeRetired(): Boolean {
                    if (!feedProof || feedCount <= 1) return true
                    val engine = app.grandvisor.tiled.NativeStitchingEngine.engineMemorySnapshot()
                    val fragments = app.grandvisor.tiled.NativeStitchingEngine.fragmentMemorySnapshot()
                    return engine != null && engine.size >= 10 && engine[9] == 0L &&
                        engine[1] == 0L && fragments != null && fragments.size >= 3 && fragments[1] == 0L
                }
                while(SystemClock.elapsedRealtime()<deadline &&
                    (app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.any{it !in initialGraphics} ||
                        Media3MemoryOwners.snapshot().first>initialAllocatorCount || !nativeRetired())) Thread.sleep(50)
                val settled=memory(instrumentation.targetContext)
                Log.i("PitwallOverlayTrial","memoryTerminalSchema=1 proof=$proof scope=$scope runKind=$runKind block=$block "+settled.fields)
                assertTrue("New graphics owners retained",app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.all{it in initialGraphics})
                assertTrue("New Media3 owners retained",Media3MemoryOwners.snapshot().first<=initialAllocatorCount)
                assertEquals(initialRetirementFailures,app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount())
                if(feedProof){
                    assertTrue("Native worker/fragment owner not retired within bounded wait", nativeRetired())
                    assertEquals("Decoder not retired",0,activeDecoders.get())
                    assertEquals("Unbalanced decoder lifecycle",decoderInitializations.get(),decoderReleases.get())
                    Log.i("PitwallFeedBench","FEED_RETIRED case=$feedCase feeds=$feedCount quality=$feedQuality fps=$sourceFps "+
                        "activeDecoders=${activeDecoders.get()} decoderInitializations=${decoderInitializations.get()} decoderReleases=${decoderReleases.get()} "+settled.fields)
                }
            }
        }
    }

    private fun readFeedTrial(instrumentation:android.app.Instrumentation,scope:OverlayScope,feedCase:String):Trial {
                val variants=JSONObject(instrumentation.context.assets.open("rust_feed_matrix_variants.json").bufferedReader().use{it.readText()}).getJSONArray("variants")
                val extra=JSONObject(instrumentation.context.assets.open("plan_i_variants.json").bufferedReader().use{it.readText()}).getJSONArray("variants")
                for(i in 0 until extra.length())variants.put(extra.getJSONObject(i))
                val selected=(0 until variants.length()).map{variants.getJSONObject(it)}.single{it.getString("id")==feedCase}
                require((0 until selected.getJSONArray("scopes").length()).any{selected.getJSONArray("scopes").getString(it)==scope.name})
                fun flag(name:String)=selected.optBoolean(name,false)
                return Trial(OverlayRendererMode.valueOf(selected.getString("mapBackend")),flag("hints"),1,
                    map=MapTrial.valueOf(selected.optString("map","TRACK")),
                    towerMode=OverlayRendererMode.valueOf(selected.getString("towerBackend")),
                    atlas=flag("atlas"),instancing=flag("instancing"),damage=flag("damage"),
                    coordinated=flag("coordinated"),rawSurface=flag("raw"),swappy=flag("swappy"),
                    panelStrategy=selected.optInt("panelStrategy",0),fineTower=flag("fineTower")&&scope.tower,
                    fullRaw=flag("fullRaw"),combinedRaw=flag("combinedRaw"),
                    foreground=TrackForegroundMode.valueOf(selected.optString("foreground","FULL")),
                    rowOffscreen=selected.optBoolean("rowOffscreen",true),research=PlanIHudOptions(flag("plainMap"),flag("plainTower"),flag("fullTowerRedraw")))
    }

    private fun planIMapOracle(oracleTiming:SessionTiming){
            val actual=OverlayPositionSampler(oracleTiming,nativeRequested=true)
            val reference=OverlayPositionSampler(oracleTiming,nativeRequested=false)
            var maxError=0f
            var points=0
            val timestamps=(0L..1000L step 40L).toList()+listOf(1000L,250L,250L,8000L,500L)
            for(at in timestamps){
                val a=actual.sampleForDraw(at)
                val b=reference.sampleForDraw(at)
                assertEquals("Map oracle driver inventory",b.map{it.number},a.map{it.number})
                for(i in a.indices){
                    assertEquals("Map oracle state",b[i].state,a[i].state)
                    val error=kotlin.math.max(kotlin.math.abs(a[i].x-b[i].x),kotlin.math.abs(a[i].y-b[i].y))
                    check(error.isFinite())
                    maxError=kotlin.math.max(maxError,error)
                    points++
                }
            }
            assertTrue("Map oracle sampled no driver coordinates",points>0)
            assertTrue("Map coordinate oracle mismatch $maxError",maxError<=0.05f)
            Log.i("PitwallPlanI","PLAN_I_MAP_ORACLE points=$points samples=${timestamps.size} maxCoordinateError=$maxError qualification=SOURCE_COORDINATES_NOT_SCREEN_PIXELS")
    }

    private fun planITraceCalibration(){
        PlanIHudTrace.cancel()
        val calls=2048
        fun sample(enabled:Boolean):Long{
            if(enabled)PlanIHudTrace.begin("calibration")
            val start=System.nanoTime()
            repeat(calls){PlanIHudTrace.record("calibration",1L,1,1,it.toLong())}
            val elapsed=System.nanoTime()-start
            PlanIHudTrace.cancel()
            return elapsed
        }
        sample(false);sample(true)
        repeat(3){block->
            val disabled:Long;val enabled:Long
            if(block%2==0){disabled=sample(false);enabled=sample(true)}
            else{enabled=sample(true);disabled=sample(false)}
            Log.i("PitwallPlanI","PLAN_I_CALIBRATION block=$block calls=$calls disabledNs=$disabled enabledNs=$enabled qualification=TRACE_CALL_MICROBENCHMARK_NOT_FRAME_OVERHEAD")
        }
    }

    internal fun planIHudWithoutVideo() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val args=InstrumentationRegistry.getArguments()
        val scope=OverlayScope.valueOf(checkNotNull(args.getString("overlayScope")))
        val name=checkNotNull(args.getString("feedCase"))
        val candidate=readFeedTrial(instrumentation,scope,name)
        val cadence=checkNotNull(args.getString("hudFps")).toInt()
        val hudPhaseMs=if(args.getString("planIShortProtocol")=="true")10_000L else 30_000L
        require(cadence in setOf(25,50))
        planITraceCalibration()
        if(scope.map)planIMapOracle(offlineHudTiming(true))
        val activity=instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val prefs=activity.getSharedPreferences("f1mv",Context.MODE_PRIVATE)
        val oldHints=prefs.getBoolean("overlayPerformanceHints",false)
        val graphics=app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys
        val allocators=Media3MemoryOwners.snapshot().first
        val failures=app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount()
        val anchor=AtomicLong(SystemClock.elapsedRealtime())
        val rate=AtomicLong(0L)
        var overlay:ComposeView?=null
        try {
            OverlayAtlasExperiment.recording=true
            instrumentation.runOnMainSync {
                prefs.edit().putBoolean("overlayPerformanceHints",candidate.hints).apply()
                OverlayAtlasExperiment.requested=candidate.atlas
                OverlayAtlasExperiment.instancing=candidate.instancing
                OverlayAtlasExperiment.damage=candidate.damage
                OverlayAtlasExperiment.coordinated=candidate.coordinated
                OverlayAtlasExperiment.rawSurface=candidate.rawSurface
                OverlayAtlasExperiment.completeRawMap=candidate.fullRaw
                OverlayAtlasExperiment.completeRawTower=candidate.fullRaw
                OverlayAtlasExperiment.swappy=candidate.swappy
                OverlayAtlasExperiment.fineTower=candidate.fineTower
                overlay=ComposeView(activity).apply {
                    setContent { AppTheme { CompositionLocalProvider(LocalPlanIHudOptions provides candidate.research) {
                        if(scope!=OverlayScope.OFF) Fixture(candidate.mode,candidate.map,scope,candidate.towerMode,
                            mediaPosition={((SystemClock.elapsedRealtime()-anchor.get()).coerceAtLeast(0L)*rate.get()/1000L / (1000/cadence))*(1000/cadence)%52_000L},
                            foreground=candidate.foreground,rowOffscreen=candidate.rowOffscreen,historyProof=true,
                            panelStrategy=candidate.panelStrategy,rawProof=true,combinedRaw=candidate.combinedRaw)
                    } } }
                }
                activity.root.addView(overlay,FrameLayout.LayoutParams(-1,-1))
            }
            SystemClock.sleep(2000)
            val before=memory(activity)
            val cpu=Process.getElapsedCpuTime()
            var peak=before.first
            for((phase,speed) in if(args.getString("planIShortProtocol")=="true")listOf("1x" to 1000L)else listOf("1x" to 1000L,"15x" to 1500L)){
                anchor.set(SystemClock.elapsedRealtime());rate.set(speed)
                PlanIHudTrace.begin(phase)
                val started=SystemClock.elapsedRealtime()
                repeat(6){i->
                    SystemClock.sleep((started+hudPhaseMs*(i+1)/6-SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    val sample=memory(activity)
                    peak=maxOf(peak,sample.first)
                    Log.i("PitwallPlanI","PLAN_I_HUD_MEMORY phase=$phase chunk=${i+1} "+sample.fields)
                }
                PlanIHudTrace.finish()
                rate.set(0)
            }
            instrumentation.runOnMainSync {
                val view=checkNotNull(overlay)
                val stats=atlasStats(view,true)
                val panels=panelStats(view)
                assertEquals(candidate.expected(scope,OverlayRendererMode.NATIVE),countViews(view,OverlayNativeMarkerView::class.java))
                assertEquals(if(candidate.combinedRaw)1 else candidate.expected(scope,OverlayRendererMode.GLES),
                    countViews(view,OverlayGlMarkerView::class.java)+countViews(view,OverlayRawMarkerView::class.java))
                val direct=countDirectNative(view)
                assertEquals((if(scope.map&&candidate.research.plainMap)1 else 0)+(if(scope.tower&&candidate.research.plainTower)1 else 0),direct)
                if(candidate.expected(scope,OverlayRendererMode.GLES)>0)assertTrue(stats.frames>0)
                if(candidate.panelStrategy!=0){assertEquals(if(candidate.panelStrategy in 2..4)1 else scope.panels,panels.first);assertTrue(panels.second>0)}
                Log.i("PitwallPlanI","PLAN_I_HUD_RESULT variant=$name scope=$scope fps=$cadence requestedPhaseMs=$hudPhaseMs players=0 decoders=0 video=NOT_APPLICABLE "+
                    "mapBackend=${candidate.mode} towerBackend=${candidate.towerMode} directNative=$direct panelActive=${panels.first} panelDraws=${panels.second} "+
                    "peakPssKiB=$peak baselinePssKiB=${before.first} cpuMs=${Process.getElapsedCpuTime()-cpu} displayHz=${activity.display?.refreshRate?:-1f} "+
                    "overlaySwaps=${stats.frames} atlasFrames=${stats.atlasFrames} atlasFallbackFrames=${stats.fallbackFrames} instancedFrames=${stats.instancedFrames} "+
                    "damagedFrames=${stats.damagedFrames} swappyFrames=${stats.swappyFrames} hintedFrames=${stats.hintedFrames} "+
                    "fineFrames=${stats.fineFrames} coordinatedTicks=${stats.coordinatedTicks} sharedTicks=${stats.sharedTicks} rawViews=${rawPresented(view)} fullRawViews=${fullRawPresented(view)} "+
                    "atlasRequested=${candidate.atlas} instancingRequested=${candidate.instancing} damageRequested=${candidate.damage} coordinatedRequested=${candidate.coordinated} hints=${candidate.hints} rawRequested=${candidate.rawSurface} swappyRequested=${candidate.swappy} fullRawRequested=${candidate.fullRaw} combinedRaw=${candidate.combinedRaw} fineTower=${candidate.fineTower} "+
                    "foreground=${candidate.foreground} rowOffscreen=${candidate.rowOffscreen} fullTowerRedraw=${candidate.research.fullTowerRedraw} panelStrategy=${candidate.panelStrategy} "+
                    "overlayDrawCalls=${stats.drawCalls} overlayUploads=${stats.uploads} incrementalUploads=${stats.incrementalUploads} maxWorkerTextureBytes=${stats.maxWorkerTextureBytes} maxWorkerUploadScratchBytes=${stats.maxWorkerUploadScratchBytes}")
            }
        } finally {
            PlanIHudTrace.cancel()
            instrumentation.runOnMainSync {
                overlay?.let { it.disposeComposition();activity.root.removeView(it) }
                prefs.edit().putBoolean("overlayPerformanceHints",oldHints).apply()
                activity.finish()
            }
            OverlayAtlasExperiment.requested=false
            OverlayAtlasExperiment.instancing=false
            OverlayAtlasExperiment.damage=false
            OverlayAtlasExperiment.coordinated=false
            OverlayAtlasExperiment.rawSurface=false
            OverlayAtlasExperiment.completeRawMap=false
            OverlayAtlasExperiment.completeRawTower=false
            OverlayAtlasExperiment.swappy=false
            OverlayAtlasExperiment.fineTower=false
            OverlayAtlasExperiment.recording=false
            instrumentation.waitForIdleSync()
            val deadline=SystemClock.elapsedRealtime()+15000
            while(SystemClock.elapsedRealtime()<deadline&&app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.any{it !in graphics})Thread.sleep(50)
            assertTrue(app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.all{it in graphics})
            assertEquals(failures,app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount())
            assertTrue(Media3MemoryOwners.snapshot().first<=allocators)
            Log.i("PitwallPlanI","PLAN_I_HUD_RETIRED "+memory(instrumentation.targetContext).fields)
        }
    }

    private data class ProofMemory(val first:Int,val second:String,val fields:String)
    private fun memory(context:android.content.Context):ProofMemory {
        // Reuse the production diagnostic owner inventory. These counters
        // overlap PSS; they are evidence, never additive process totals.
        val raw=ProcessMemoryDiagnostic.sample(context)
        val values=raw.split(' ').mapNotNull{token->
            val split=token.indexOf('=')
            if(split<=0)null else token.substring(0,split) to token.substring(split+1)
        }.toMap()
        val keys=listOf("pssKiB","rssKiB","jvmCommittedBytes","nativeHeapSizeBytes","osAvailableBytes","osThresholdBytes","platformPrivateOtherKiB","platformGraphicsKiB","platformNativeHeapKiB","platformJavaHeapKiB","jvmUsedBytes","nativeHeapAllocatedBytes","nativeEngineReservedBytes","nativeEngineOwnedRunning","nativeFragmentLivePayloadBytes","nativeFragmentCapacityBytes","nativeFragmentLiveCapacityBytes","nativeFragmentPeakCapacityBytes","nativeEnginePeakPayloadBytes","nativeCompactTimingBytes","nativeCompactCoordinateBytes","nativeCompactTelemetryBytes","nativeCompactDirectTimingBytes","nativeCompactWindowOwners","nativeCompactWindowIndexBytes","nativeCompactWindowLogicalSamples","nativeCompactWindowSpans","nativeCompactSnapshotDeltaBytes","nativeCompactSnapshotDeltaRows","nativeCompactRegistryPayloadBytes","nativePositionBindingOwners","nativePositionBindingVectorBytes","nativeFloorBindingOwners","nativeFloorBindingVectorBytes","nativeCircuitOwners","nativeCircuitPayloadBytes","nativeHudOwners","nativeHudResidentTextures","nativeHudTexturePayloadBytes","nativeHudCpuGeometryVectorBytes","nativeHudVboExtentBytes","media3AllocatorOwners","media3InUseBytes","media3FreePoolBytes","media3PendingRetirements","media3UnverifiedRetirements","sceneGraphicsOwners","scenePendingRetirements","sceneUnverifiedRetirements","sceneEglContexts","sceneEglWindows","sceneCaptureQueues","sceneDecoderTextures","sceneCaptureTextures","hudRasterBytes","hudRasterPinnedBytes","hudGpuReservedOwners","hudGpuReservedBytes","hudGeometryReservedBytes","hudWorkers","hudQuarantinedWorkers","replayCoreDiskFiles","replayCoreDiskBytes","replayPreviewDiskFiles","replayPreviewDiskBytes","externalCodecGpu")
        val pss=checkNotNull(values["pssKiB"]?.toIntOrNull()).also{check(it>0)}
        val graphics=values["platformGraphicsKiB"]?:"unavailable"
        return ProofMemory(pss,graphics,keys.joinToString(" "){key->"$key=${values[key]?:"UNAVAILABLE"}"})
    }

    private fun percentile(sorted: List<Long>, percent: Int): Long =
        if (sorted.isEmpty()) -1L else sorted[((sorted.size * percent + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]

    private fun atlasStats(view: View,logOwners:Boolean=false): OverlayAtlasProof {
        val role=when(view){is OverlayGlMarkerView->view.proofRole;is OverlayRawMarkerView->view.rawRole;else->null}
        var stats = when(view) {is OverlayGlMarkerView->view.atlasProof();is OverlayRawMarkerView->view.atlasProof();else->OverlayAtlasProof()}
        if(logOwners&&role!=null){
            val host=if(view is OverlayRawMarkerView)"RAW_SURFACE" else "TEXTURE"
            val s=stats
            Log.i("PitwallPlanI","PLAN_I_GPU_OWNER role=$role host=$host swaps=${s.frames} atlas=${s.atlasFrames} atlasFallback=${s.fallbackFrames} "+
                "instances=${s.instancedFrames} damage=${s.damagedFrames} hints=${s.hintedFrames} swappy=${s.swappyFrames} fine=${s.fineFrames} "+
                "drawCalls=${s.drawCalls} uploads=${s.uploads} incrementalUploads=${s.incrementalUploads} "+
                "coordinated=${s.coordinatedTicks} shared=${s.sharedTicks} textureBytes=${s.maxWorkerTextureBytes} scratchBytes=${s.maxWorkerUploadScratchBytes} "+
                "fenceSupported=${s.gpuFenceSupported} fenceCompleted=${s.gpuFenceCompleted} fenceSkipped=${s.gpuFenceSkipped} fenceFailed=${s.gpuFenceFailed} fenceMaxNs=${s.maxGpuFenceObservationNs} "+
                "presentSupported=${s.presentSupported} presentRequested=${s.presentRequested} presentCompleted=${s.presentCompleted} presentInvalid=${s.presentInvalid} presentQueryFailed=${s.presentQueryFailed} presentExpired=${s.presentExpired} presentIdFailed=${s.presentIdFailed} presentMaxNs=${s.maxPresentDelayNs}")
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) stats += atlasStats(view.getChildAt(i),logOwners)
        return stats
    }

    private fun fullRawPresented(view:View):Int=(if(view is OverlayRawMarkerView&&view.presented&&
        view.rawRole.endsWith("-full-raw"))1 else 0)+
        (if(view is ViewGroup)(0 until view.childCount).sumOf{fullRawPresented(view.getChildAt(it))}else 0)
    private fun rawPresented(view:View):Int = (if(view is OverlayRawMarkerView&&view.presented)1 else 0)+
        (if(view is ViewGroup)(0 until view.childCount).sumOf{rawPresented(view.getChildAt(it))}else 0)
    private fun panelStats(view:View):Triple<Int,Long,Long> {
        var n=0;var draws=0L;var area=0L
        if(view is HudPanelSurfaceView && view.active) {n++;draws+=view.draws;area+=view.area}
        if(view is ViewGroup)for(i in 0 until view.childCount){val p=panelStats(view.getChildAt(i));n+=p.first;draws+=p.second;area+=p.third}
        return Triple(n,draws,area)
    }
    private fun countDirectNative(view:View):Int=(if(view is OverlayNativeMarkerView&&!view.retainSprites)1 else 0)+
        (if(view is ViewGroup)(0 until view.childCount).sumOf{countDirectNative(view.getChildAt(it))}else 0)

    private fun countViews(view: View, type: Class<*>): Int =
        (if (type.isInstance(view)) 1 else 0) + (if (view is ViewGroup)
            (0 until view.childCount).sumOf { countViews(view.getChildAt(it), type) } else 0)

    private fun splitBoxes(bytes: ByteArray): List<Triple<String, Int, Int>> {
        val boxes = mutableListOf<Triple<String, Int, Int>>()
        var cursor = 0
        while (cursor < bytes.size) {
            require(cursor + 8 <= bytes.size)
            val size = ByteBuffer.wrap(bytes, cursor, 4).int
            require(size >= 8 && size <= bytes.size - cursor)
            boxes += Triple(String(bytes, cursor + 4, 4, Charsets.US_ASCII), cursor, cursor + size)
            cursor += size
        }
        return boxes
    }

    @Composable
    private fun Fixture(mode: OverlayRendererMode, map: MapTrial, scope: OverlayScope,
        towerMode: OverlayRendererMode = mode, mediaPosition: (() -> Long)? = null,
        foreground: TrackForegroundMode = TrackForegroundMode.FULL, rowOffscreen: Boolean = true,
        historyProof: Boolean = false, cadenceProof: Boolean = false,
        intervalNs: Long = 15_000_000L, frozen: Boolean = false, panelStrategy:Int=0,
        rawProof:Boolean=false,combinedRaw:Boolean=false,sharedTiming:SessionTiming?=null) {
        val timing = remember(sharedTiming) { sharedTiming ?: offlineHudTiming(historyProof) }
        val position = remember { mutableLongStateOf(0L) }
        var tick by remember { mutableIntStateOf(0) }
        val pitTick by remember { derivedStateOf { position.longValue / 33L } }
        if (scope != OverlayScope.OFF) LaunchedEffect(Unit) {
            var start = -1L
            while (true) withFrameNanos { nanos ->
                if (start < 0L) start = nanos
                val elapsed = (nanos - start) / 1_000_000L
                // The same seeded motion, speed change and one backward seek in every trial.
                val media = mediaPosition?.invoke()
                position.longValue = media ?: if (elapsed < 4_000) elapsed else 1_000L + (elapsed - 4_000) * 3 / 2
                tick = ((media ?: elapsed) / 200L).toInt()
            }
        }
        val motionClock = if (cadenceProof) rememberOverlayDrawClock(timing,
            { mediaPosition?.invoke() ?: position.longValue }, "cadence50-map-clock", intervalNs) else position
        val motion = remember(timing, motionClock) {
            if (historyProof) {
                val sampler = OverlayPositionSampler(timing, nativeRequested = true)
                return@remember OverlayMotionSource(motionClock, sampler::sampleForDraw)
            }
            val cars = timing.drivers.keys.map { OverlayDrawCar(it) }
            OverlayMotionSource(motionClock, carsAt = { time ->
                cars.forEachIndexed { index, car ->
                    val angle = index * Math.PI * 2 / 22 + time * .0004
                    car.x = (cos(angle) * 5000).toFloat(); car.y = (sin(angle) * 3500).toFloat()
                    car.state = if (index == 2) LapState.PIT else if (index == 4) LapState.PUSH else LapState.OUT_LAP
                }
                cars
            })
        }
        val initial = remember(motion) { motion.carsAt(0L).map { Car(it.number, it.x, it.y, it.state) } }
        var historyTower by remember(timing) { mutableStateOf<Pair<Long,TowerSample>?>(null) }
        if (historyProof && scope.tower) LaunchedEffect(timing) {
            val sampler = OverlayTowerSampler(timing, OverlayPerformanceProbe("history50-tower"), nativeRequested = true)
            val speeds = timing.speeds
            while (true) {
                val at = position.longValue
                val next = withContext(Dispatchers.Default) { sampler.sample(at, speeds) }
                if (historyTower?.second !== next) historyTower = at to next
                delay(250L)
            }
        }
        val mapContent: @Composable (Modifier)->Unit = { modifier ->
            BoxWithConstraints(modifier) {
                if (scope.map) {
                val flags = remember(tick / 5) {
                    when ((tick / 5) % 4) {
                        1 -> FlagPicture(TrackCondition.CLEAR, mapOf(2 to 2))
                        2 -> FlagPicture(TrackCondition.SAFETY_CAR, emptyMap())
                        3 -> FlagPicture(if(rawProof)TrackCondition.SAFETY_CAR else TrackCondition.SAFETY_CAR_ENDING, emptyMap())
                        else -> FlagPicture(TrackCondition.CLEAR, emptyMap())
                    }
                }
                val density = LocalDensity.current
                if (map == MapTrial.PIT) {
                    val w = with(density) { maxWidth.toPx() }; val h = with(density) { maxHeight.toPx() }
                    val f = (pitTick * .003f).mod(1f)
                    val data = PitCircleData(85_000L, initial.filter { it.number != "3" }.mapIndexed { i, car ->
                        OnCircle(car, (i / 21f + f).mod(1f), i.toFloat())
                    }, mapOf("3" to f), initial.associate { it.number to "+0.321" },
                        "1", (f + .35f).mod(1f), "4" to 500L, 1f, .1f, .2f,
                        listOf(1 to .2f, 2 to .6f), 15, 3, 22_000L, 2, true, false, flags.track)
                    PitCircleDrawing(timing, data, w, h, androidx.compose.ui.geometry.Offset(w / 2, h / 2),
                        (minOf(w, h) / 2 - with(density) { 56.dp.toPx() }).coerceAtLeast(1f),
                        if (tick >= 20) .7f else 1f, rendererMode = mode)
                } else if (map == MapTrial.EDGE) EdgeDrawingContent(timing, with(density) { maxWidth.toPx() },
                    with(density) { maxHeight.toPx() }, with(density) { 30.dp.toPx() }, 0f,
                    if (tick >= 20) .7f else 1f, tick * 200L, initial, null, flags, leader = "1",
                    dotSizeDp = 5f, labelSizeSp = 10f, motion = motion, rendererMode = mode)
                else TrackDrawingContent(timing, with(density) { maxWidth.toPx() },
                    with(density) { maxHeight.toPx() }, if (tick >= 25) 0.15f else 0f,
                    if (!rawProof && tick >= 20) .7f else 1f, 5f, 10f, tick * 200L, initial,
                    null, flags, leader = "1", motion = if (frozen) null else motion,
                    rendererMode = mode, foregroundMode = foreground)
                }
            }
        }
        val towerContent: @Composable (Modifier)->Unit = { modifier ->
            Column(modifier) {
                if (scope.tower && historyProof) {
                    historyTower?.let { (sampleTime,sample) ->
                        TimingTowerContents(timing.drivers,timing.isRace, sample.rows, sample.header, sample.tyres, sample.speeds,
                            "1", "km/h", true, normalizedSectors = sample.normalizedSectors,
                            rendererMode = towerMode, rowOffscreen = rowOffscreen, sampleMediaTimeMs=sampleTime) {}
                    }
                } else if (scope.tower) {
                val rows = timing.drivers.values.mapIndexed { index, driver ->
                    val sectors = remember(index, tick / 2) {
                        List(3) { sector -> SectorCell("28.123", Pace.entries[(sector + index) % Pace.entries.size],
                            List(6) { (it + sector + tick / 2) % 4 }) }
                    }
                    val state = CardState(index + 1, sectors, sectors, tick * 200L,
                        SectorCell("1:24.123", Pace.GREEN), "+0.321", index == 2,
                        toLeader = "+${index}.321", ahead = "+0.321", bestLap = SectorCell("1:23.123", Pace.PURPLE),
                        positionChange = index % 3 - 1, stopped = index == 3)
                    driver.number to state
                }
                val tyres = timing.drivers.keys.mapIndexed { index, number -> number to Tyre("SOFT", index + 1) }.toMap()
                val speeds = timing.drivers.keys.mapIndexed { index, number -> number to (250 + index + tick % 3 to 6) }.toMap()
                TimingTowerContents(timing.drivers,timing.isRace, rows, towerSessionHeader(timing, tick * 200L), tyres, speeds,
                    "1", "km/h", true, rendererMode = towerMode, rowOffscreen = rowOffscreen) {}
                }
            }
        }
        val panels: @Composable ()->Unit = {
            Row(Modifier.fillMaxSize()) {
                val mapModifier=if(rawProof && !scope.map)Modifier.width(0.dp).fillMaxHeight()
                    else Modifier.weight(if(rawProof&&scope.tower)1.5f else 1f).fillMaxHeight()
                val towerModifier=if(rawProof) {
                    if(scope.tower)Modifier.weight(1f).fillMaxHeight() else Modifier.width(0.dp).fillMaxHeight()
                }else Modifier.width(220.dp).fillMaxHeight()
                if(panelStrategy in setOf(1,3) && scope.map) HudPanelSurface(mapModifier,true) { mapContent(Modifier.fillMaxSize()) }
                else mapContent(mapModifier)
                if(panelStrategy in setOf(1,4) && scope.tower) HudPanelSurface(towerModifier,true) { towerContent(Modifier.fillMaxSize()) }
                else towerContent(towerModifier)
            }
        }
        if(rawProof) BoxWithConstraints(Modifier.fillMaxSize()) {
            val density=LocalDensity.current
            val w=with(density){minOf(maxWidth.toPx(),960f).toDp()}
            val h=with(density){minOf(maxHeight.toPx(),500f).toDp()}
            if(combinedRaw)HudCombinedRawSurface(Modifier.size(w,h),panels)
            else if(panelStrategy==2) HudPanelSurface(Modifier.size(w,h),true,panels)
            else Box(Modifier.size(w,h)){panels()}
        } else if(panelStrategy==2) HudPanelSurface(Modifier.fillMaxSize(),true,panels)
        else panels()
    }
}

/** Shared offline map/tower timing data for production renderer and clear cast proof. */
internal fun offlineHudTiming(historyProof:Boolean=true,fixtureFlags:TrackFlags=TrackFlags.NONE,archiveProof:Boolean=false,sessionName:String="Qualifying",compactPositions:Boolean=false):SessionTiming {
            val outline = FloatArray(600) { index ->
                val angle = (index / 2) * Math.PI * 2.0 / 300
                if (index % 2 == 0) (cos(angle) * 5000).toFloat() else (sin(angle) * 3500).toFloat()
            }
            val drivers = (1..22).associate { number ->
                number.toString() to DriverInfo(number.toString(), "D" + number.toString().padStart(2, '0'),
                    android.graphics.Color.HSVToColor(floatArrayOf(number * 15f, .8f, .95f)))
            }
            val historyTimes = LongArray(209) { it * 250L }
            val tracks = if (!historyProof) emptyMap() else drivers.keys.withIndex().associate { (index, number) ->
                val xs = FloatArray(historyTimes.size) { i ->
                    (cos(index * Math.PI * 2 / 22 + historyTimes[i] * .0004) * 5000).toFloat()
                }
                val ys = FloatArray(historyTimes.size) { i ->
                    (sin(index * Math.PI * 2 / 22 + historyTimes[i] * .0004) * 3500).toFloat()
                }
                // Use integral source coordinates like replay records. Leave
                // existing renderer comparison inputs byte-for-byte unchanged.
                if (compactPositions) {
                    for (i in xs.indices) {
                        xs[i] = kotlin.math.round(xs[i])
                        ys[i] = kotlin.math.round(ys[i])
                    }
                    val n = historyTimes.size
                    number to DriverTrack(checkNotNull(TimingTimestamps.packed(historyTimes,n)),
                        checkNotNull(TimingCoordinates.packed(xs,ys,n)),n)
                } else number to DriverTrack(historyTimes, xs, ys, historyTimes.size)
            }
            val states = if (!historyProof) emptyMap() else drivers.keys.withIndex().associate { (index, number) ->
                number to StateLog(longArrayOf(0L, 8_000L, 24_000L), arrayOf(
                    if (index == 2) LapState.PIT else LapState.OUT_LAP, LapState.PUSH, LapState.COOL_DOWN))
            }
            val laps = if (!historyProof) emptyMap() else drivers.keys.withIndex().associate { (index, number) ->
                val times = LongArray(105) { it * 500L }
                val snapshots = times.indices.map { sample ->
                    val sectors = List(3) { sector -> SectorCell("28.123",
                        Pace.entries[(sector + index) % Pace.entries.size],
                        List(6) { (it + sector + sample) % 4 }) }
                    DriverLaps.Snapshot(position = index + 1, sectors = sectors, lapSectors = sectors,
                        lastLap = SectorCell("1:24.123", Pace.GREEN), gap = "+0.321",
                        inPit = index == 2 && sample < 16, toLeader = "+${index}.321", ahead = "+0.321",
                        bestLap = SectorCell("1:23.123", Pace.PURPLE))
                }
                number to DriverLaps(times, snapshots, longArrayOf())
            }
            val tyres = if (!historyProof) emptyMap() else drivers.keys.withIndex().associate { (index, number) ->
                number to TyreLog(longArrayOf(0L, 25_000L), listOf(Tyre("SOFT", index + 1), Tyre("MEDIUM", 1)))
            }
            return SessionTiming(sessionName, drivers, tracks, states, outline, true,
                listOf(Corner(1, 5000f, 0f), Corner(2, 0f, 3500f)), 0L,
                laps = laps, tyres = tyres,flags=fixtureFlags,
                radioBase = if(archiveProof) LiveTimingArchive.BASE + "Offline/PitwallProof/" else "",
                marshalSectors = listOf(Corner(1, 5000f, 0f), Corner(2, 0f, 3500f), Corner(3, -5000f, 0f))).also {
                if (historyProof) it.speeds = drivers.keys.withIndex().associate { (index, number) ->
                    number to SpeedLog(historyTimes,
                        ShortArray(historyTimes.size) { i -> (250 + index + i % 3).toShort() },
                        historyTimes.size, ShortArray(historyTimes.size) { i -> (6 + i % 2).toShort() })
                }
            }
}

