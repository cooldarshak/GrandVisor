package app.grandvisor

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import app.grandvisor.tiled.NativeStitchingSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual clear video and production viewer, using the existing independently
 * verified HEVC fixture. All named and representative Custom vectors x all
 * scopes on one continuous decoder owner. DRM/audio/physical proof separate. */
@RunWith(AndroidJUnit4::class)
class PlanJPlaybackMatrixAndroidTest {
    @Test fun oneDecoderSurvivesEveryProfileAndScope(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val n=checkNotNull(InstrumentationRegistry.getArguments().getString("planJFeeds")).toInt()
        require(n in 1..8)
        val tv=InstrumentationRegistry.getArguments().getString("planJDevice")=="tv"
        val fixture=RustFeedBenchmarkFixture.open(inst,n,25,"sd576")
        val activity=inst.startActivitySync(Intent(inst.targetContext,SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
        val prefs=activity.getSharedPreferences("f1mv",Context.MODE_PRIVATE)
        val keys=listOf("planJSelectionV1","planJLastWorkingV1","planJCustomV1","planJSelectionMobileV2","planJLastWorkingMobileV2","planJCustomMobileV2","planJSelectionTvV2","planJLastWorkingTvV2","planJCustomTvV2","mapDriverSelection","decoderMode","nativeRustStitching","subtitles","radioOpen","helpSeen")
        val before=prefs.all.filterKeys{it in keys}
        var state:AppState?=null;var view:ComposeView?=null;var feed:FeedPlayer?=null
        var previousLogging=false
        val output = ViewerOutput()
        val width=800f;val height=600f
        try{
            inst.runOnMainSync{
                val a=AppState(activity,scope,"PitwallOfflineProof","0"){};state=a
                check(a.isTv==tv){"Wrong device class for playback proof"}
                previousLogging=a.settings.diagnosticLogging
                a.settings.updateDiagnosticLogging(false)
                a.settings.updateMapDriverSelection(true)
                a.settings.updateDecoderMode(DecoderMode.SINGLE)
                assertTrue(a.settings.nativeRustStitching)
                a.settings.updateSubtitles(false)
                if(a.radioOpen)a.toggleRadio()
                // Complete real first-use onboarding before a steady-state playback proof.
                // Never weaken the production interaction guard or persist test preferences.
                a.showHelp();assertTrue(a.helpOpen);a.closeHelp()
                assertTrue(a.helpSeen);assertFalse(a.helpOpen)
                assertTrue(a.settings.applyPlanJSelection(PlanJSelection("J-MOB-02")))
                feed=a.installOfflinePlanJArchiveProof(fixture.archive,offlineHudTiming(sessionName="Race"),width,height)
                assertTrue(a.timing?.isRace==true)
                assertTrue(a.tiles.all{it.hasLayoutSlot})
                assertTrue(a.combinedOverlaysDocked)
                assertTrue(a.towerHeightBounds()?.h==a.towerSpot.h)
                a.setOfflinePlanJArchiveScope(false,false)
                val v=ComposeView(activity).apply{setContent{AppTheme{Box(Modifier.fillMaxSize()){
                    PlaybackVideoCanvas(a,width,height,viewerOutput = output)
                    ViewerLayers(a,width,height,Modifier,0f,0f,0f,0f,0,0,emptyList(),false,false,null,false,viewerOutput = output)
                }}}}
                view=v;activity.root.addView(v,FrameLayout.LayoutParams(width.toInt(),height.toInt()))
            }
            val a=checkNotNull(state);val f=checkNotNull(feed);val player=f.player
            fun await(label:String,timeout:Long=20_000L,condition:()->Boolean){
                val until=SystemClock.elapsedRealtime()+timeout
                while(SystemClock.elapsedRealtime()<until){
                    var ready=false
                    inst.runOnMainSync{check(player.playerError==null){player.playerError.toString()};ready=condition()}
                    if(ready)return
                    SystemClock.sleep(60L)
                }
                var detail=""
                inst.runOnMainSync{detail="help=${a.helpOpen} chrome=${a.chromeVisible} tower=${planJTowerHostReason(a)} map=${planJMapHostReason(a,false)} docked=${a.combinedOverlaysDocked} messagePresent=${a.message!=null}"}
                fail("$label status=${a.settings.planJRuntimeStatus} snapshot=${PlanJRuntimeSnapshot.line} $detail")
            }
            await("real first decoder frame",45_000L){f.hasRenderedFirstFrame&&a.observedActiveVideoDecoders==1&&player.isPlaying&&player.currentPosition>250L}
            if (n > 1) await("production atlas generation submitted by GLES") {
                val installed = a.installedAtlasFor(f)
                installed != null && f.sceneCodecCorrelation.atlasFence.submittedGeneration() == installed.generation &&
                    a.observedActiveVideoDecoders == 1
            }
            // Reproduce the physical benchmark bug: the old playing position
            // is still within the permitted target range when a rewind is queued.
            // The actual production seek must dispatch before taking the baseline.
            inst.runOnMainSync{f.seekFromControls(21_000L)}
            await("benchmark rewind setup"){player.isPlaying&&player.currentPosition>=21_000L}
            var seekBefore=0L
            inst.runOnMainSync{
                seekBefore=a.benchmarkSeekDispatch
                a.seekTo(8_000L)
                if(a.benchmarkSeekPending)assertFalse(PlanJAutoSchedule.seekCommitted(
                    seekBefore,a.benchmarkSeekDispatch,true,player.currentPosition,8_000L,player.isPlaying))
            }
            await("benchmark committed rewind"){
                PlanJAutoSchedule.seekCommitted(seekBefore,a.benchmarkSeekDispatch,a.benchmarkSeekPending,
                    a.castFramePositionMs,8_000L,player.isPlaying&&a.observedActiveVideoDecoders==1)
            }
            var settledPosition=0L;var settledFrames=0
            inst.runOnMainSync{
                assertSame(f,a.benchmarkPlaybackOwner)
                settledPosition=a.castFramePositionMs
                settledFrames=checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount
                a.chromeVisible=false
            }
            await("benchmark actual post-rewind progression"){
                PlanJAutoSchedule.progressed(settledPosition,a.castFramePositionMs,settledFrames,
                    checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount)&&player.isPlaying
            }
            if (n > 1) await("all installed camera windows reached the viewer") {
                val atlas = a.installedAtlasFor(f)
                val presented = output.submitted
                atlas != null && presented != null && presented.atlasGeneration == atlas.generation &&
                    presented.windows.size == n && a.tiles.all { tile ->
                        presented.windows.any { it.id == tile.id &&
                            atlas.sourceLabels[it.source] == tile.feed.sourceStream.profileLabel }
                    }
            }
            val owner=app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.toSet()
            var initCount=0
            inst.runOnMainSync{initCount=checkNotNull(player.videoDecoderCounters).decoderInitCount}
            val registry=PlanJProfileRegistry
            val choices=if(tv)PlanJAutoSchedule.profilesFor(true).map{PlanJSelection(it.id)} else listOf(PlanJSelection())+(registry.mobile+registry.tv).filter{it.kind==PlanJProfileRegistry.Kind.FIXED}
                .distinctBy{it.canonical}.map{PlanJSelection(it.id)}+
                registry.representativeCustom.map{(_,v)->PlanJSelection("J-MOB-07",v)}
            val capabilityReasons=setOf("GL_FLAG_NOT_OBSERVED","RAW_GL_FLAGS_NOT_OBSERVED",
                "NATIVE_RENDER_NODE_UNAVAILABLE","RETAINED_COMPOSE_SOFTWARE_CANVAS")
            var executed=0
            for((index,selection) in choices.withIndex()){
                for((map,tower) in listOf(false to false,true to false,false to true,true to true)){
                    val name=when{map&&tower->"map+tower";map->"map";tower->"tower";else->"OFF"}
                    var beforeFrames=0;var beforePosition=0L;var currentAttempt=0L
                    inst.runOnMainSync{
                        // The 120s fixture is finite. Rewind the same player
                        // outside each observed activation, never create a decoder.
                        if(player.currentPosition>80_000L)f.seekFromControls(8_000L)
                        beforePosition=player.currentPosition
                        beforeFrames=checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount
                        a.setOfflinePlanJArchiveScope(map,tower)
                        assertFalse("Onboarding leaked into steady-state proof",a.helpOpen)
                        if(map&&tower){
                            val m=a.activeMapPanel;val t=a.towerSpot
                            assertFalse("Reserved HUD panels overlap",PlanJRect(m.x,m.y,m.w,m.h).intersects(PlanJRect(t.x,t.y,t.w,t.h)))
                        }
                        assertTrue(selection.id,a.settings.applyPlanJSelection(selection))
                        a.settings.reopenPlanJHud()
                        currentAttempt=a.settings.planJRequestEpoch
                    }
                    var outcome=""
                    await("feeds=$n profile=${selection.id} vector=$index scope=$name"){
                        val status=a.settings.planJRuntimeStatus
                        val scene=PlanJRuntimeSnapshot.line
                        val matches=if(selection.vector==null)status.startsWith("ORIGINAL") else
                            scene.contains("requested=${selection.canonicalized().id} ")&&scene.contains(" scope=$name ")&&
                            scene.contains("requestedVector=${selection.vector} ")
                        val active=if(selection.vector==null)status.startsWith("ORIGINAL") else if(name=="OFF")status.startsWith("NO_ACTIVE_HUD") else status.startsWith("ACTIVATED")
                        val unsupported=status.startsWith("FALLBACK_OR_INCONCLUSIVE")&&capabilityReasons.any{status.contains(it)}&&
                            !status.contains("VIEWER_TRANSITION")&&!status.contains("SURFACE_RETIRED")
                        outcome=if(matches&&active)"ACTIVE_OR_OFF" else if(matches&&unsupported)"CAPABILITY_FALLBACK" else ""
                        matches&&outcome.isNotEmpty()&&a.settings.planJRequestEpoch==currentAttempt&&player.isPlaying&&
                            checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount>=beforeFrames+2
                    }
                    inst.runOnMainSync{
                        assertSame(player,f.player);assertSame(fixture.archive,f.archiveSceneSession)
                        assertEquals(n,a.tiles.size);assertEquals(1,a.observedActiveVideoDecoders)
                        assertEquals(initCount,checkNotNull(player.videoDecoderCounters).decoderInitCount)
                        assertTrue(player.currentPosition>=beforePosition||beforePosition>80_000L)
                        if(n>1){
                            assertEquals(NativeStitchingSelection.Route.RUST,fixture.archive.nativeStitchingDecision.actual)
                            assertEquals(n,a.videoScene(width,height)?.windows?.size)
                        }else assertNull(a.videoScene(width,height))
                    }
                    if(n>1)assertEquals("video output owner changed",owner,app.grandvisor.scene.SceneGraphicsOwners.process.snapshot().keys.toSet().intersect(owner))
                    val customCase=if(selection.vector!=null&&selection.id=="J-MOB-07")registry.representativeCustom.single{it.second==selection.vector}.first else "named"
                    android.util.Log.i("PitwallPlanJ","PLAN_J_PLAYBACK_CASE feeds=$n index=$index profile=${selection.canonicalized().id} customCase=$customCase scope=$name outcome=$outcome fixtureSha256=${fixture.fixtureSha} qualification=CLEAR_ACTUAL_DECODER_NOT_PHYSICAL device=${if(tv)"tv" else "phone"}")
                    executed++
                    // The four physical-failure HWUI profiles and other fixed
                    // named candidates must remain active with overlapping video,
                    // unlocked panels, translucency and visible player controls.
                    if(map&&tower&&selection.vector!=null&&!tv){
                        val vector=checkNotNull(selection.vector)
                        val extras=customCase=="gl-extras"
                        var overlapOutcome=""
                        var frames=0
                        inst.runOnMainSync{frames=checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount;a.setOfflinePlanJArchiveOverlap(true)}
                        await("overlap feeds=$n profile=${selection.id}"){
                            val m=a.activeMapPanel;val t=a.towerSpot
                            val overlap=PlanJRect(m.x,m.y,m.w,m.h).intersects(PlanJRect(t.x,t.y,t.w,t.h))
                            val status=a.settings.planJRuntimeStatus
                            val overVideo=a.tiles.any{tile->PlanJRect(tile.x,tile.y,tile.w,tile.h).intersects(PlanJRect(m.x,m.y,m.w,m.h))}
                            val actual=PlanJRuntimeSnapshot.line
                            val active=status.startsWith("ACTIVATED")&&
                                (vector.tower!=PlanJProfileRegistry.TowerBackend.HWUI||status.contains("embedded_hwui_frame_commit"))&&
                                (!vector.raw||status.contains("texture_acquired"))
                            val hardwareOnly=extras&&status.startsWith("FALLBACK_OR_INCONCLUSIVE")&&status.contains("GL_FLAG_NOT_OBSERVED")
                            overlapOutcome=if(active)"ACTIVE" else if(hardwareOnly)"CAPABILITY_FALLBACK" else ""
                            overlap&&overVideo&&!a.mapLocked&&!a.towerLocked&&a.towerOpacity<1f&&a.chromeVisible&&
                                actual.contains("layout=FEATURED ")&&actual.contains(" towerOpacity=0.65 ")&&actual.contains(" chrome=true ")&&
                                overlapOutcome.isNotEmpty()&&
                                player.isPlaying&&a.observedActiveVideoDecoders==1&&
                                checkNotNull(player.videoDecoderCounters).renderedOutputBufferCount>=frames+2
                        }
                        inst.runOnMainSync{
                            assertSame(player,f.player)
                            assertEquals(initCount,checkNotNull(player.videoDecoderCounters).decoderInitCount)
                            a.setOfflinePlanJArchiveOverlap(false)
                        }
                        android.util.Log.i("PitwallPlanJ","PLAN_J_OVERLAP_CASE feeds=$n profile=${selection.canonicalized().id} customCase=$customCase outcome=$overlapOutcome capability=${if(overlapOutcome=="CAPABILITY_FALLBACK")"GL_FLAG_NOT_OBSERVED" else "none"} unlocked=true alpha=true overlap=true videoOverlap=true decoderOwners=1 fixtureSha256=${fixture.fixtureSha}")
                    }
                }
                // Exercise pause and explicit seek with this candidate, not
                // a renderer switch that silently starts a second player.
                inst.runOnMainSync{assertTrue(a.playing);a.togglePlay();assertFalse(a.playing);f.seekFromControls(8_000L)}
                await("paused seek profile ${selection.id}"){!player.isPlaying&&kotlin.math.abs(player.currentPosition-8_000L)<500L&&player.playbackState==androidx.media3.common.Player.STATE_READY}
                inst.runOnMainSync{assertFalse(a.playing);a.togglePlay();assertTrue(a.playing)}
                await("resume profile ${selection.id}"){player.isPlaying&&player.currentPosition>8_100L}
            }
            assertEquals(choices.size*4,executed)
            inst.runOnMainSync{a.setOfflinePlanJArchiveScope(false,false);assertTrue(a.settings.applyPlanJSelection(PlanJSelection()))}
            await("restore original") { a.settings.planJRuntimeStatus.startsWith("ORIGINAL")&&a.observedActiveVideoDecoders==1 }
            val until=SystemClock.elapsedRealtime()+3000
            while((HudWorkerAdmission.count()!=0||HudRawSurfaceAdmission.count()!=0)&&SystemClock.elapsedRealtime()<until)SystemClock.sleep(25)
            assertEquals(0,HudWorkerAdmission.count());assertEquals(0,HudRawSurfaceAdmission.count())
            android.util.Log.i("PitwallPlanJ","PLAN_J_PLAYBACK_MATRIX_COMPLETE feeds=$n cases=$executed fixtureSha256=${fixture.fixtureSha} decoderOwners=1 device=${if(tv)"tv" else "phone"}")
        }finally{
            inst.runOnMainSync{
                view?.let{activity.root.removeView(it);it.disposeComposition()}
                state?.let{a->if(a.tiles.isNotEmpty())a.releaseOfflinePlanJArchiveProof();a.close();a.settings.updateDiagnosticLogging(previousLogging)}
                scope.cancel()
                val editor=prefs.edit()
                for(k in keys){when(val value=before[k]){null->editor.remove(k);is String->editor.putString(k,value);is Boolean->editor.putBoolean(k,value);else->error("Unexpected preference type")}}
                editor.commit();activity.finish()
            }
            assertTrue(activity.awaitDestroyed())
            fixture.close()
        }
    }
}
