package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.widget.FrameLayout
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Full-fixture gate: production AppState batch removal and ordinary direct
 * handoff from a moving, distinct five-source clear atlas. Local HLS fixtures
 * have the same exact programme-date-time origin; no network or DRM shortcut.
 * Run on both phone and TV full-fixture harnesses (not the small APK smoke).
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class A1ComposedRelayoutAndroidTest {
    @Test fun fiveToOneKeepsMapAndTowerAndRestoresCorrectDirectPicture() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = inst.targetContext
        val prefsName = "a1_composed_relayout"
        target.deleteSharedPreferences(prefsName)
        val fixture = RustFeedBenchmarkFixture.open(inst,5,25,"sd576",directFixture=true)
        val activity = inst.startActivitySync(Intent(target,SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val context = object:ContextWrapper(activity) {
            override fun getSharedPreferences(name:String,mode:Int) =
                super.getSharedPreferences(if(name=="f1mv")prefsName else name,mode)
        }
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
        val output = ViewerOutput()
        val width = 800f
        val height = 600f
        var app:AppState? = null
        lateinit var survivor:Tile
        var oldWidth = 0f
        lateinit var compose:ComposeView
        var incumbent:FeedPlayer? = null
        val failureImage=File(target.cacheDir,"a1-relayout-last.png")
        failureImage.delete()
        var lastScreenshot:Bitmap?=null
        try {
            inst.runOnMainSync {
                val state=AppState(context,scope,"PitwallOfflineProof","0"){}
                app=state
                state.settings.updateDecoderMode(DecoderMode.SINGLE)
                state.settings.updateDiagnosticLogging(false)
                state.settings.updateSubtitles(false)
                state.showHelp();state.closeHelp()
                incumbent=state.installOfflinePlanJArchiveProof(fixture.archive,
                    offlineHudTiming(sessionName="Race",compactPositions=true),width,height,
                    directFixtureSources=fixture.directFixtureSources())
                // The generic offline HUD fixture starts in CUSTOM with snap off.
                // A free/unsaved layout can already give camera 0 the full width
                // with the four onboards below it. Reproduce the real reported
                // reserved timing-column layout through ordinary viewer controls.
                state.chooseLayout(LayoutMode.FEATURED)
                state.setOfflinePlanJArchiveScope(true,true)
                state.chooseSnap(true)
                state.layoutIfRequested(width,height)
                survivor=state.tiles.first()
                survivor.audible=true // the fixture has no audio stream
                oldWidth=survivor.w
                compose=ComposeView(activity).apply {
                    setContent { AppTheme { Box(Modifier.fillMaxSize()) {
                        OrdinaryReplayOwners(state)
                        PlaybackVideoCanvas(state,width,height,viewerOutput=output)
                        ViewerLayers(state,width,height,Modifier,0f,0f,0f,0f,0,0,emptyList(),
                            false,false,null,false,viewerOutput=output)
                    } } }
                }
                activity.root.addView(compose,FrameLayout.LayoutParams(width.toInt(),height.toInt()))
            }
            val state=checkNotNull(app)
            fun await(label:String, condition:()->Boolean) {
                val until=SystemClock.elapsedRealtime()+45_000L
                do {
                    var ready=false
                    inst.runOnMainSync {
                        state.layoutIfRequested(width,height)
                        assertTrue("No parallel decoder during $label",state.observedActiveVideoDecoders<=1)
                        ready=condition()
                    }
                    if(ready)return
                    SystemClock.sleep(50)
                } while(SystemClock.elapsedRealtime()<until)
                fail("Timed out: $label")
            }
            await("moving installed five-source atlas") {
                val owner=checkNotNull(incumbent)
                owner.hasRenderedFirstFrame && owner.player.isPlaying &&
                    owner.player.currentPosition>250 && state.observedActiveVideoDecoders==1
            }
            await("ordinary Rust authority with diagnostics off") {
                state.ordinaryNativeReplay && state.rustSelectionCandidateEnabled &&
                    !state.manualSelectionCandidate && !state.settings.diagnosticLogging
            }
            inst.runOnMainSync {
                // Observe ordinary idempotent controls without enabling any
                // experimental route, diagnostic profile or benchmark.
                val audit = PlanA2ActivationEvidence.begin()
                try {
                    val host = checkNotNull(incumbent)
                    val installed = host.player
                    val label = survivor.feed.sourceStream.profileLabel
                    state.chooseSpeed(state.playbackSpeed)
                    state.chooseLayout(state.layoutMode)
                    state.chooseFeedVideoQuality(survivor.id, state.settings.videoQualityForFeed(label))
                    assertSame(installed, host.playerOrNull)
                    assertTrue(installed.isPlaying)
                    assertEquals(1, state.observedActiveVideoDecoders)
                    assertEquals(3L, audit.counts.get(PlanA2ActivationEvidence.Event.CONTROL_CANDIDATE_MATCH.ordinal))
                    assertEquals(1L, audit.metrics.get(PlanA2ActivationEvidence.Metric.CONTROL_QUALITY_SKIPPED.ordinal))
                    assertEquals(1L, audit.metrics.get(PlanA2ActivationEvidence.Metric.CONTROL_SPEED_SKIPPED.ordinal))
                    assertEquals(1L, audit.metrics.get(PlanA2ActivationEvidence.Metric.CONTROL_LAYOUT_SKIPPED.ordinal))
                    assertEquals(0L, audit.metrics.get(PlanA2ActivationEvidence.Metric.CONTROL_REFERENCE_DECISION.ordinal))
                    assertEquals(0L, audit.counts.get(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK.ordinal))
                } finally { PlanA2ActivationEvidence.end(audit) }
            }
            // Watch the actual ViewerLayers painters with developer options
            // and logging off. No direct calls to a native draw entry point.
            val hudAudit = PlanA2ActivationEvidence.begin()
            try {
                fun events(key: PlanA2ActivationEvidence.Event) = hudAudit.counts.get(key.ordinal)
                fun metric(key: PlanA2ActivationEvidence.Metric) = hudAudit.metrics.get(key.ordinal)
                await("ordinary Rust map poses and tower rank") {
                    state.ordinaryNativeHud && !state.settings.diagnosticLogging &&
                        metric(PlanA2ActivationEvidence.Metric.MAP_POSE_FUSED_FRAME) >= 2L &&
                        events(PlanA2ActivationEvidence.Event.MAP_FUSED_DRAW) >= 2L &&
                        events(PlanA2ActivationEvidence.Event.TOWER_ORDER_APPLIED) > 0L
                }
                assertEquals(0L, metric(PlanA2ActivationEvidence.Metric.MAP_POSE_PACKET_FRAME))
                assertEquals(0L, metric(PlanA2ActivationEvidence.Metric.MAP_POSE_REFERENCE_FRAME))
                assertEquals(0L, metric(PlanA2ActivationEvidence.Metric.TOWER_REFERENCE_SORT))
                assertEquals(0L, events(PlanA2ActivationEvidence.Event.TOWER_ORDER_FALLBACK))
            } finally { PlanA2ActivationEvidence.end(hudAudit) }
            var expectedWidth=0f
            var expectedLeft=0f
            var expectedTop=0f
            var towerLeft=0f
            inst.runOnMainSync {
                assertEquals(5,state.tiles.size)
                assertTrue("Installed finite atlas must be eligible despite the shared composition host field",
                    state.nativeSelectionCandidateEligible())
                assertTrue(state.towerOpen && state.mapMode == MapMode.TRACK)
                assertTrue("Timing column must reserve real video space",state.towerColumnActive)
                towerLeft=state.towerSpot.x
                assertTrue("Tower must occupy a separate right column",towerLeft>0f && towerLeft<width)
                expectedWidth=minOf(towerLeft,height*16f/9f)
                expectedLeft=(towerLeft-expectedWidth)/2f
                expectedTop=(height-expectedWidth*9f/16f)/2f
                oldWidth=survivor.w
                assertTrue("Five-feed precondition: onboards must reserve space beside broadcast (old=$oldWidth target=$expectedWidth)",
                    oldWidth < expectedWidth-1f)
                // Count only the synchronous request, while the finite scene
                // is eligible. Direct playback after publication is Android-owned.
                val selection = PlanA2ActivationEvidence.begin()
                try {
                    state.applyPickedFeedBatch(survivor.contentId,state.tiles.filter { it!==survivor },
                        emptyList(),false)
                    assertEquals(1L,selection.metrics.get(PlanA2ActivationEvidence.Metric.SELECTION_NATIVE_DECISION.ordinal))
                    assertEquals(0L,selection.metrics.get(PlanA2ActivationEvidence.Metric.SELECTION_REFERENCE_DECISION.ordinal))
                    assertEquals(0L,selection.counts.get(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK.ordinal))
                    assertFalse(state.settings.diagnosticLogging)
                } finally { PlanA2ActivationEvidence.end(selection) }
            }
            await("ordinary composed-to-direct handoff") {
                state.tiles.singleOrNull()===survivor && !survivor.feed.isArchiveVodPlayback &&
                    survivor.feed.hasRenderedFirstFrame && survivor.feed.player.isPlaying &&
                    state.observedActiveVideoDecoders==1
            }
            await("ordinary authority retired on direct handoff") {
                !state.rustSelectionCandidateEnabled && !state.ordinaryNativeReplay
            }
            inst.runOnMainSync {
                assertFalse("Direct survivor must not be eligible for finite-atlas authority",
                    state.nativeSelectionCandidateEligible())
                assertTrue(state.towerOpen)
                assertEquals(MapMode.TRACK,state.mapMode)
                assertTrue(survivor.hasLayoutSlot)
                assertTrue("Main video must expand without a tower toggle (old=$oldWidth actual=${survivor.w} target=$expectedWidth)",
                    survivor.w>oldWidth)
                assertEquals("Tower reservation must remain fixed",towerLeft,state.towerSpot.x,1f)
                assertEquals("Broadcast must fill the reserved video region",expectedWidth,survivor.w,1f)
                assertEquals(expectedLeft,survivor.x,1f)
                assertEquals(expectedTop,survivor.y,1f)
                assertEquals(survivor.w*9f/16f,survivor.h,.1f)
                assertEquals("camera-0",survivor.feed.sourceStream.profileLabel)
                assertNotSame(incumbent,survivor.feed)
                // Batch removal deliberately shows chrome. This isolated host
                // mounts ViewerLayers, not ViewerScreen's normal auto-hide
                // effect; leave the same idle viewing state as that effect.
                // The gradient in TileHeader would otherwise darken the white
                // marker at the top left of the video. Never toggle the tower.
                state.chromeVisible=false
                assertTrue(state.towerOpen && state.mapMode==MapMode.TRACK)
            }
            // Witness actual screen pixels in the direct PlayerView's
            // displayed surface. A single decoder callback is not a witness.
            fun findBoundPlayer(view:View):PlayerView? {
                if(view is PlayerView && view.player===survivor.feed.player)return view
                if(view is ViewGroup)for(i in 0 until view.childCount){
                    findBoundPlayer(view.getChildAt(i))?.let{return it}
                }
                return null
            }
            data class Picture(val colors:List<Int>,val markerWhite:Boolean,val position:Long)
            var lastWitness=""
            var bestWhiteCount=0
            var maximumDifference=0.0
            fun sample():Picture? {
                val expected=FloatArray(4)
                val actual=IntArray(4)
                var position=0L
                var match=false
                inst.runOnMainSync {
                    val origin=IntArray(2)
                    compose.getLocationOnScreen(origin)
                    expected[0]=origin[0]+survivor.x;expected[1]=origin[1]+survivor.y
                    expected[2]=survivor.w;expected[3]=survivor.h
                    val surface=findBoundPlayer(activity.root)?.videoSurfaceView
                    if(surface!=null && surface.isShown && surface.width>0 && surface.height>0){
                        val location=IntArray(2)
                        surface.getLocationOnScreen(location)
                        actual[0]=location[0];actual[1]=location[1]
                        actual[2]=surface.width;actual[3]=surface.height
                        // Accept only the actual fitted survivor bounds (integer
                        // pixel rounding and the Media3 aspect fit may differ by
                        // a couple of pixels), not a search for white elsewhere.
                        match=actual.indices.all{abs(actual[it]-expected[it])<=3f}
                    }
                    position=survivor.feed.player.currentPosition
                    assertTrue("Map/tower must stay on throughout pixel proof",state.towerOpen&&state.mapMode==MapMode.TRACK)
                    assertFalse("Idle viewer header must be hidden",state.chromeVisible)
                    assertTrue("No parallel decoder during pixel proof",state.observedActiveVideoDecoders<=1)
                    lastWitness="actual=${actual.toList()} expected=${expected.toList()} bound=$match position=$position playing=${survivor.feed.player.isPlaying}"
                    match=match && survivor.feed.player.isPlaying
                }
                val bitmap=inst.uiAutomation.takeScreenshot()?:return null
                lastScreenshot?.recycle()
                lastScreenshot=bitmap
                if(!match || actual[0]<0 || actual[1]<0 ||
                    actual[0]+actual[2]>bitmap.width || actual[1]+actual[3]>bitmap.height)return null
                fun point(fx:Float,fy:Float)=bitmap.getPixel(
                    actual[0]+(actual[2]*fx).roundToInt(),
                    actual[1]+(actual[3]*fy).roundToInt())
                // The independently generated camera-0 marker is a 32x32
                // white box at source (16,16). Sample its interior rather than
                // one potentially aliased pixel. Do not count the moving map:
                // all motion samples are in the lower two thirds of the video.
                val marker=(24..40 step 8).flatMap{y->
                    (24..40 step 8).map{x->point(x/1024f,y/576f)}
                }
                val whites=marker.count{Color.red(it)>205&&Color.green(it)>205&&Color.blue(it)>205}
                bestWhiteCount=maxOf(bestWhiteCount,whites)
                lastWitness+=" markerRGB=${marker.map{Integer.toHexString(it)}} white=$whites/9"
                val colors=(4..7).flatMap{row->(1..10).map{col->point(col/11f,row/9f)}}
                return Picture(colors,whites>=7,position)
            }
            var first:Picture?=null
            var moving=false
            val until=SystemClock.elapsedRealtime()+20_000L
            while(SystemClock.elapsedRealtime()<until&&!moving) {
                val result=sample()
                if(result!=null&&result.markerWhite) {
                    val prior=first
                    if(prior==null)first=result
                    else {
                        val difference=prior.colors.zip(result.colors).map{(a,b)->
                            (abs(Color.red(a)-Color.red(b))+abs(Color.green(a)-Color.green(b))+
                                abs(Color.blue(a)-Color.blue(b)))/3.0
                        }.average()
                        maximumDifference=maxOf(maximumDifference,difference)
                        moving=result.position!=prior.position && difference>4.0
                    }
                }
                if(!moving)SystemClock.sleep(150)
            }
            if(!moving)lastScreenshot?.let{bitmap->
                runCatching{failureImage.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}}
            }
            assertTrue("Expected marked moving direct picture, not decoder callback alone: $lastWitness bestWhite=$bestWhiteCount/9 maximumDifference=$maximumDifference",moving)
        } finally {
            lastScreenshot?.recycle()
            inst.runOnMainSync {
                activity.root.removeAllViews()
                app?.releaseOfflinePlanJArchiveProof()
                scope.cancel()
                activity.finish()
            }
            check(activity.awaitDestroyed())
            fixture.close()
            target.deleteSharedPreferences(prefsName)
        }
    }
}
