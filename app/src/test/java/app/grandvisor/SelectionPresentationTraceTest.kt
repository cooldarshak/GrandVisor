package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.SceneCodecTimestampCorrelation.FrameIdentity
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionPresentationTraceTest {
    @Test fun lostOrRegressedLaneMustAdvanceAgainBeforeFinalScene() {
        val atlas=InstalledAtlasDescriptor(Any(),listOf("main","onboard"),128,64,128,64,
            2,64,64,64,64,emptyList(),50.0,"format")
        val windows=(0..1).map { VideoWindow(it,it,it*64f,0f,64f,64f,0f) }
        val trace=SelectionPresentationTrace(1,42,100,setOf("main","onboard"),null)
        trace.bindWindowIdentities(mapOf(0 to "main",1 to "onboard"))
        fun show(lane:Int,time:Long,pts:Long) {
            val scene=atlas.scene(128f,64f,listOf(windows[lane]))
            trace.presented(atlas,scene,FrameIdentity(1,time,pts,time,"format"),time)
        }
        fun receipts()=trace.report("IN_PROGRESS").getJSONObject("firstMovingFrameByFeed")
        show(1,101,10)
        show(1,102,30)
        assertTrue(receipts().has("onboard"))
        show(1,103,20)
        assertFalse(receipts().has("onboard"))
        show(1,104,40)
        assertEquals(103L,receipts().getJSONObject("onboard").getLong("firstNs"))
        show(0,105,50)
        show(1,106,60)
        assertFalse(receipts().has("onboard"))
        show(1,107,70)
        assertEquals(106L,receipts().getJSONObject("onboard").getLong("firstNs"))
    }

    @Test fun singleAvcRequiresRetainedProjectionAndFreshSwaps() {
        val labels = setOf("programme")
        val trace = SelectionPresentationTrace(7, 42, 100_000_000L, labels, null)
        val proof = AvcSwapPair.PairProof(115_000_000L, 135_000_000L, 0, 20_000, 95_000_000L)
        trace.avcMotion(labels, 5, proof, 140_000_000L)
        assertFalse(trace.observedMovement())
        trace.avcMotion(labels, 5, proof, 140_000_000L, projected = true)
        val report = trace.report("IN_PROGRESS")
        assertEquals("REMOVE", report.getString("operation"))
        assertTrue(report.getJSONObject("avcMotion").getBoolean("retainedProjection"))
        assertEquals(20.0, report.getDouble("longestObservedEglGapWithinInteractionMs"), 0.0)
        assertEquals(15.0, report.getDouble("firstMatchingLayoutMs"), 0.0)
    }

    @Test fun rapidAvcEditNeedsTheRequestedCamerasAndAdvancingSwapsBeforeTheTextureUpdate() {
        val labels = setOf("main", "left", "right")
        val trace = SelectionPresentationTrace(7, 42, 100_000_000L, labels, null)
        val proof = AvcSwapPair.PairProof(110_000_000L, 130_000_000L, 0, 20_000)
        trace.avcMotion(labels - "left", 2, proof, 140_000_000)
        trace.avcMotion(labels, 0, proof, 140_000_000)
        trace.avcMotion(labels, 2, proof.copy(firstNs = 99_999_999), 140_000_000)
        trace.avcMotion(labels, 2, proof.copy(firstUs = proof.confirmedUs), 140_000_000)
        trace.avcMotion(labels, 2, proof, proof.confirmedNs - 1)
        assertFalse(trace.observedMovement())

        trace.avcMotion(labels, 2, proof, 140_000_000)
        trace.avcMotion(labels, 3, proof, 150_000_000)
        assertEquals("MOVING_REQUESTED_AVC", trace.motionOutcome())
        val report = trace.report(requireNotNull(trace.motionOutcome()))
        assertTrue(report.isNull("firstMovingRequestedAtlasEglMs"))
        assertTrue(report.isNull("firstMovingCodecEpoch"))
        assertEquals("UNKNOWN", report.getString("physicalPictureVerdict"))
        val motion = report.getJSONObject("avcMotion")
        assertEquals(2L, motion.getLong("generation"))
        assertEquals(30.0, motion.getDouble("confirmedMs"), 0.0)
        assertEquals(40.0, motion.getDouble("textureMs"), 0.0)

        fun rapid(id: Long) = org.json.JSONObject().put("traceId", id).put("feeds", labels.size).also {
            PlanA401.rapidEvidence(it, report, true)
        }
        assertTrue(rapid(6).isNull("motionMs"))
        val event = rapid(7)
        assertEquals("MATCHED_MOTION", event.getString("motionEvidence"))
        assertEquals(10.0, event.getDouble("motionMs"), 0.0)
        motion.put("textureMs", 29.0)
        assertTrue(rapid(7).isNull("motionMs"))
        motion.put("textureMs", 40.0).getJSONArray("sources").put(1, "retired")
        assertTrue(rapid(7).isNull("motionMs"))
    }

    @Test fun rollingCommandIsFirstOnlyAndDoesNotProveAudioOrPicture() {
        val trace = SelectionPresentationTrace(1,42,100,setOf("main","onboard"),null)
        trace.rollingPause("OLD",99)
        assertTrue(trace.report("IN_PROGRESS").isNull("firstRollingPauseCommand"))
        trace.rollingPause("RELEASE_TIMEOUT",2_000_100)
        val snapshot = trace.report("IN_PROGRESS")
        trace.rollingPause("INSTALL_HOLD",4_000_100)
        for (row in listOf(snapshot, trace.report("SUPERSEDED"))) {
            assertEquals("RELEASE_TIMEOUT",row.getString("firstRollingPauseCommand"))
            assertEquals(2.0,row.getDouble("firstRollingPauseCommandMs"),0.0)
            assertTrue(row.isNull("firstMovingRequestedAtlasEglMs"))
        }
        assertFalse(trace.observedMovement())
    }

    @Test fun requiresTwoAdvancingFramesOfTheRequestedSourcesInTheSameCodecEpoch() {
        val atlas = InstalledAtlasDescriptor(Any(), listOf("main","onboard"), 128,64,128,64,
            2,64,64,64,64, emptyList(), 50.0, "new")
        val windows = (0..1).map { VideoWindow(it,it,it*64f,0f,64f,64f,0f) }
        val scene = atlas.scene(128f,64f,windows)
        val incomplete = scene.copy(windows = windows.map { it.copy(source = 0) })
        val trace = SelectionPresentationTrace(1,42,100,setOf("main","onboard"),null)
        fun frame(epoch: Long, pts: Long, clock: Long, complete: Boolean = true, format: String = "new") {
            trace.presented(atlas, if (complete) scene else incomplete, FrameIdentity(epoch,clock,pts,clock,format),clock)
        }
        trace.bindWindowIdentities(mapOf(0 to "main", 1 to "onboard"))
        val swapped = scene.copy(windows = windows.map { it.copy(source = 1 - it.source) })
        for (pts in 90L..91L)
            trace.presented(atlas, swapped, FrameIdentity(1,pts,pts,pts,"new"),pts+10)
        assertFalse(trace.observedMovement())
        frame(1,1,99)
        frame(1,2,100,format="retired")
        frame(1,3,101,complete=false)
        frame(1,4,102)
        frame(1,4,103)
        frame(2,5,104)
        assertFalse(trace.observedMovement())
        frame(2,6,105)
        assertTrue(trace.observedMovement())
        val receipt=trace.report("moving")
        assertEquals(2L,receipt.getLong("firstMovingCodecEpoch"))
        assertEquals(5L,receipt.getLong("firstMovingCodecPtsUs"))
        assertEquals("UNKNOWN",receipt.getString("physicalPictureVerdict"))
    }

    @Test fun cameraLeasesAndPickerHitsStaySeparateAcrossRetries() {
        val trace=SelectionPresentationTrace(1,42,100_000,setOf("main"),null)
        trace.recordCameraGroup(1,false,false,90_000,110_000,3000,"READY")
        trace.recordCameraGroup(2,true,false,110_000,115_000,3500,"BOUNDARY_MOVED")
        val first=trace.report("IN_PROGRESS")
        trace.recordCameraGroup(3,false,true,120_000,142_000,3000,"READY")
        assertEquals(1,first.getJSONArray("cameraPreparation").length())
        val report=trace.report("IN_PROGRESS")
        val rows=report.getJSONArray("cameraPreparation")
        assertTrue(rows.getJSONObject(0).getBoolean("retainedCacheHit"))
        assertEquals(22L,rows.getJSONObject(1).getLong("elapsedUs"))
        assertTrue(rows.getJSONObject(1).getBoolean("unclaimedRearm"))
        assertTrue(report.isNull("warmedMetadataConsumption"))
    }

    @Test fun directCodecReceiptNeverClaimsMovingOrPhysicalPicture() {
        val trace=SelectionPresentationTrace(1,42,100_000_000,setOf("main"),null,100)
        val good=DirectSelectionFrameReceipt("main",1,2,3,4,110,112_000_000)
        assertFalse(trace.directRendered(good.copy(sourceLabel="wrong")))
        assertFalse(trace.directRendered(good.copy(renderedElapsedMs=99)))
        assertTrue(trace.directRendered(good))
        assertFalse(trace.observedMovement())
        val result=trace.report("DIRECT_CODEC_FRAME_PIXEL_TIMING_UNVERIFIED")
        assertEquals(12.0,result.getDouble("firstRequestedDirectCodecCallbackMs"),0.0)
        assertEquals(10L,result.getLong("firstRequestedDirectCodecRenderElapsedMs"))
        assertEquals("UNKNOWN",result.getString("physicalPictureVerdict"))
        assertTrue(result.isNull("firstMovingRequestedAtlasEglMs"))
    }

    @Test fun codecReceiptRequiresCurrentSourceExactAttachedAtlasAndMatchingMetadata() {
        val owner=Any()
        val surface=Any()
        val correlation=app.grandvisor.scene.SceneCodecTimestampCorrelation { 0L }
        val trace=SelectionPresentationTrace(1,42,System.nanoTime(),setOf("main"),null)
        fun atlas(id:String)=InstalledAtlasDescriptor(owner,listOf("main"),320,180,320,184,
            1,320,184,320,180,emptyList(),25.0,id)
        val next=atlas("rolling")
        var current=true
        trace.expectCodec(atlas("old")) { true }
        trace.expectCodec(next) { current }
        fun frame(host:Any=owner,id:String="rolling",height:Int=184,pts:Long=0L) =
            trace.codecFrame(host,correlation,id,320,height,pts)
        fun stages()=trace.report("IN_PROGRESS").getJSONObject("actionStages")
        correlation.atlasFence.install(next)
        frame()
        assertTrue(stages().isNull("owner"))
        assertTrue(correlation.atlasFence.attach(surface,next.generation))
        correlation.attach(surface)
        frame(Any())
        frame(id="old")
        frame(height=182)
        frame(pts=-1)
        current=false
        frame()
        assertTrue(stages().isNull("owner"))
        current=true
        frame()
        frame(height=180)
        assertEquals(next.generation,stages().getLong("atlas"))
        val spans=stages().getJSONArray("spans")
        assertEquals(2,spans.length())
        assertEquals("MISSED",spans.getJSONObject(0).getString("result"))
        assertEquals("COMPLETE",spans.getJSONObject(1).getString("result"))
        assertFalse(trace.observedMovement())
    }

    @Test fun ownerBindingIsExactAndCannotBeRebound(){
        val trace=SelectionPresentationTrace(1,42,System.nanoTime(),setOf("main"),null)
        val owner=Any()
        assertFalse(trace.bindInstalledOwner(owner,-1,1))
        assertTrue(trace.bindInstalledOwner(owner,2,3))
        assertTrue(trace.bindInstalledOwner(owner,2,3))
        assertFalse(trace.bindInstalledOwner(Any(),2,3))
        assertFalse(trace.bindInstalledOwner(owner,4,3))
        val stages=trace.report("IN_PROGRESS").getJSONObject("actionStages")
        assertTrue(stages.getLong("owner")>0);assertEquals(2L,stages.getLong("atlas"));assertEquals(3L,stages.getLong("epoch"))
        trace.report("SUPERSEDED")
        assertFalse(trace.bindInstalledOwner(owner,2,3))
    }

    @Test fun retainedCameraMeasuresMotionBeforeBindingAndRequiresNewEpochConfirmation() {
        val atlas = InstalledAtlasDescriptor(Any(),listOf("main","board"),128,64,128,64,
            2,64,64,64,64,emptyList(),50.0,"rolling")
        val trace=SelectionPresentationTrace(7,42,1L,setOf("main","next"),null,
            retainedAtTap=mapOf(2 to "main",3 to "board"))
        fun frame(ms:Long,pts:Long,epoch:Long=1L,slot:Int=0) {
            val scene=atlas.scene(128f,64f,listOf(VideoWindow(2,slot,0f,0f,64f,64f,0f)))
            val time=ms*1_000_000L
            trace.presented(atlas,scene,FrameIdentity(epoch,time,pts,time,"rolling"),time)
        }
        fun rows()=trace.report("IN_PROGRESS").getJSONObject("retainedEglByFeed")
        frame(10,42)
        frame(30,42)
        assertTrue(rows().getJSONObject("main").isNull("longestObservedGapMs"))
        frame(50,62)
        frame(70,82,slot=1)
        frame(90,102)
        frame(210,1,epoch=2)
        assertEquals(1L,rows().getJSONObject("main").getLong("advancingPairs"))
        frame(230,21,epoch=2)
        val record=rows().getJSONObject("main")
        assertEquals(160.0,record.getDouble("longestObservedGapMs"),0.0)
        assertEquals(2,record.getInt("confirmedSegments"))
        assertFalse(rows().has("board"))
        assertFalse(trace.observedMovement())
    }

    @Test fun oldPartialAtlasCannotSupplyTheFinalCameraTimestamp() {
        fun atlas(id:String)=InstalledAtlasDescriptor(Any(),listOf("main","board"),128,64,128,64,
            2,64,64,64,64,emptyList(),50.0,id)
        val trace=SelectionPresentationTrace(7,42,1L,setOf("main","board"),null)
        trace.bindWindowIdentities(mapOf(2 to "main",3 to "board"))
        val main=VideoWindow(2,0,0f,0f,64f,64f,0f)
        val board=VideoWindow(3,1,64f,0f,64f,64f,0f)
        val old=atlas("old")
        val next=atlas("next")
        fun pair(a:InstalledAtlasDescriptor,epoch:Long,windows:List<VideoWindow>) {
            val scene=a.scene(128f,64f,windows)
            for (time in epoch*10..epoch*10+1)
                trace.presented(a,scene,FrameIdentity(epoch,time,time,time,a.codecFormatId),time)
        }
        pair(old,1,listOf(main))
        pair(next,2,listOf(main,board))
        pair(old,3,listOf(main))
        val result=trace.report("MOVING_REQUESTED_ATLAS").getJSONObject("firstMovingFrameByFeed")
        for (label in listOf("main","board")) {
            assertEquals(next.generation,result.getJSONObject(label).getLong("atlasGeneration"))
            assertEquals(2L,result.getJSONObject(label).getLong("codecEpoch"))
        }
    }

    @Test fun removalQualifiesOnlyRequestedVisibleSurvivorOnStillInstalledAtlas() {
        val atlas = InstalledAtlasDescriptor(Any(), listOf("board","main"), 128,64,128,64,
            2,64,64,64,64, emptyList(), 50.0, "incumbent")
        val full = atlas.scene(128f,64f,listOf(VideoWindow(8,0,0f,0f,64f,64f,0f),
            VideoWindow(2,1,64f,0f,64f,64f,0f)))
        val survivor = full.copy(windows = listOf(VideoWindow(2,1,0f,0f,128f,64f,0f)))
        val wrong = survivor.copy(windows = listOf(survivor.windows.single().copy(source = 0)))
        val trace = SelectionPresentationTrace(7,42,100,setOf("main"),null)
        trace.bindWindowIdentities(mapOf(2 to "main"))
        fun frame(scene: app.grandvisor.scene.VideoScene, clock: Long) =
            trace.presented(atlas, scene, FrameIdentity(1,clock,clock,clock,"incumbent"),clock)
        frame(full, 101)
        frame(wrong, 102)
        frame(survivor, 103)
        assertFalse(trace.observedMovement())
        frame(survivor, 104)
        assertTrue(trace.observedMovement())
        assertEquals(0.000002,trace.report("removed").getDouble("lastOutgoingEglRelativeToTapMs"),1e-12)
    }

    @Test fun rawGapKeepsOutgoingHistoryWhileInteractionEndsAtFirstConfirmedMovingPicture() {
        val atlas = InstalledAtlasDescriptor(Any(), listOf("main"), 64,64,64,64,1,64,64,64,64,
            emptyList(), 50.0, "main")
        val scene = atlas.scene(64f,64f,listOf(VideoWindow(0,0,0f,0f,64f,64f,0f)))
        val old = app.grandvisor.scene.SceneCodecTimestampCorrelation.Presented(
            FrameIdentity(1,100,1,100,"old"),1,1,100_000_000)
        val trace = SelectionPresentationTrace(1,42,300_000_000,setOf("main"),old)
        trace.bindWindowIdentities(mapOf(0 to "main"))
        trace.presented(atlas,scene,FrameIdentity(2,1,1,1,"main"),340_000_000)
        trace.presented(atlas,scene,FrameIdentity(2,2,2,2,"main"),400_000_000)
        val result = trace.report("captured")
        assertTrue(result.getBoolean("hasTapEglEdge"))
        assertTrue(result.getBoolean("hasMovingRequestedEglEdge"))
        assertEquals(240.0,result.getDouble("longestObservedEglGapMs"),0.0)
        assertEquals(40.0,result.getDouble("longestObservedEglGapWithinInteractionMs"),0.0)
        val unknown = SelectionPresentationTrace(2,42,300_000_000,setOf("main"),null).report("superseded")
        assertFalse(unknown.getBoolean("hasTapEglEdge"))
        assertFalse(unknown.getBoolean("hasMovingRequestedEglEdge"))
        assertTrue(unknown.isNull("longestObservedEglGapWithinInteractionMs"))
    }
    @Test fun directPrepareSpanKeepsPreTapAndCallbackClocksSeparate(){
        val trace=SelectionPresentationTrace(4,1,10_000_000L,setOf("main"),null,100)
        val receipt=DirectSelectionFrameReceipt("main",1,2,3,4,120,30_000_000L,5_000_000L,7_000_000L)
        assertTrue(trace.directRendered(receipt))
        val report=trace.report("DIRECT_CODEC_FRAME_PIXEL_TIMING_UNVERIFIED")
        assertEquals(-5.0,report.getDouble("directPrepareDispatchRelativeToTapMs"),0.0)
        assertEquals(25.0,report.getDouble("directPrepareToCodecCallbackMs"),0.0)
        assertTrue(report.getBoolean("directPrepareBeforeTap"))
        assertEquals("DIRECT_CODEC_CALLBACK_NOT_PHYSICAL",report.getString("scope"))
        assertEquals("UNKNOWN",report.getString("physicalPictureVerdict"))
    }

    @Test fun textureViewSwapsQualifyWithoutASecondBenchmarkProbeOrDisplayTimestamps() {
        val owner=Any()
        val surface=Any()
        val timing=app.grandvisor.scene.SceneCodecTimestampCorrelation { 0L }
        val trace=SelectionPresentationTrace(17,1000010464,100,setOf("main"),null)
        val atlas=InstalledAtlasDescriptor(owner,listOf("main","removed"),128,64,128,64,
            2,64,64,64,64,emptyList(),50.0,"grid")
        val scene=atlas.scene(128f,64f,listOf(VideoWindow(1,0,0f,0f,128f,64f,0f)))
        trace.bindWindowIdentities(mapOf(1 to "main"))
        timing.atlasFence.install(atlas)
        assertTrue(timing.atlasFence.attach(surface,atlas.generation))
        timing.attach(surface)
        timing.selectionTrace=trace
        fun submit(n:Long, target:Any=surface, texture:Boolean=true) {
            val ns=n*1_000_000L
            timing.onCodecFrame(n*1000,ns+100_000,ns-100_000,"grid")
            timing.onTextureLatched(surface,ns+100_000,ns+200_000)
            timing.observeSelectionSubmission(scene,1,ns+300_000,target,ns+200_000,texture,trackSwap=true)
        }
        submit(1,Any())
        submit(2,texture=false)
        assertTrue(timing.latestTextureSubmission()==null)
        submit(3)
        assertFalse(trace.observedMovement())
        submit(4)
        val row=trace.report("MOVING_REQUESTED_ATLAS")
        assertTrue(trace.observedMovement())
        assertEquals("TEXTURE_VIEW_SWAP_SUBMISSION",row.getString("frameEvidenceScope"))
        assertEquals(3.2999,row.getDouble("firstMatchingLayoutMs"),0.001)
        assertEquals("UNKNOWN",row.getString("physicalPictureVerdict"))
        assertTrue(timing.latestPresentation()==null)
        timing.selectionTrace=null
        submit(5)
        assertEquals(5_300_000L,timing.latestTextureSubmission())
        val next=SelectionPresentationTrace(18,1000010464,5_500_000,setOf("main"),null,
            outgoingTextureSwapNs=timing.latestTextureSubmission())
        next.bindWindowIdentities(mapOf(1 to "main"))
        timing.selectionTrace=next
        submit(6)
        submit(7)
        assertEquals(0.8,next.report("MOVING_REQUESTED_ATLAS")
            .getDouble("longestObservedEglGapWithinInteractionMs"),0.001)
        timing.reset()
        assertTrue(timing.latestTextureSubmission()==null)
    }

    @Test fun distinguishStagedRetainedVideoFromDelayedPublicationWithoutCountingItAsMotion() {
        val atlas = InstalledAtlasDescriptor(Any(),listOf("main"),128,64,128,64,
            1,128,64,128,64,emptyList(),50.0,"new")
        val scene = atlas.scene(128f,64f,listOf(VideoWindow(0,0,0f,0f,128f,64f,0f)))
        fun frame(i:Long) = FrameIdentity(1,100+i*1_000_000L,i,100,"new")
        for (id in 0..1) {
            val trace = SelectionPresentationTrace(1,42,100,setOf("main"),null,
                retainedAtTap=mapOf(id to "main"),outgoingTextureSwapNs=100)
            trace.bindWindowIdentities(mapOf(0 to "main"))
            for (i in listOf(30L,50L,80L,110L,140L))
                trace.stagedSwap(scene.sourceRevision,frame(i),frame(i).latchNs,atlas,scene)
            assertFalse(trace.observedMovement())
            trace.presented(atlas,scene,frame(155),frame(155).latchNs,textureSwap=true)
            val evidence = trace.report("IN_PROGRESS").getJSONObject("stagedEgl")
            assertEquals(id == 0, evidence.getBoolean("retainedMoving"))
            if (id == 0) assertEquals(30.0,evidence.getDouble("maxBridgedSwapGapMs"),0.0)
            else assertTrue(evidence.isNull("maxBridgedSwapGapMs"))
            assertFalse(trace.observedMovement())
        }
    }

    @Test fun stagedTextureSubmissionsDoNotQualifyAnUnpublishedSwitch() {
        val atlas = InstalledAtlasDescriptor(Any(),listOf("main"),128,64,128,64,
            1,128,64,128,64,emptyList(),50.0,"new")
        val scene = atlas.scene(128f,64f,listOf(VideoWindow(0,0,0f,0f,128f,64f,0f)))
        val trace = SelectionPresentationTrace(1,42,100,setOf("main"),null)
        trace.bindWindowIdentities(mapOf(0 to "main"))
        fun frame(i:Long) = FrameIdentity(1,100+i*1_000_000L,i,100,"new")
        for (i in listOf(1L,21L,21L,41L))
            trace.stagedSwap(scene.sourceRevision,frame(i),frame(i).latchNs)
        val before = trace.report("IN_PROGRESS")
        assertEquals(0L,before.getLong("qualifiedEglFrames"))
        assertTrue(before.isNull("firstMovingFrameTiming"))
        val info = before.getJSONObject("stagedEgl")
        assertEquals(3,info.getInt("uniqueFrames"))
        assertEquals(20.0,info.getDouble("maxGapMs"),0.0)
        assertTrue(info.isNull("firstToPublishedSwapMs"))
        trace.presented(atlas,scene,frame(61),frame(61).latchNs,textureSwap=true)
        assertFalse(trace.observedMovement())
        trace.presented(atlas,scene,frame(81),frame(81).latchNs,textureSwap=true)
        assertTrue(trace.observedMovement())
        val after = trace.report("MOVING_REQUESTED_ATLAS")
        assertEquals(61.0,after.getDouble("firstMovingRequestedAtlasEglMs"),0.0)
        assertEquals(81.0,after.getDouble("confirmedMovingRequestedAtlasEglMs"),0.0)
        val timing = after.getJSONObject("firstMovingFrameTiming")
        assertTrue(timing.isNull("tapToArmMs"))
        assertTrue(timing.isNull("armToCodecCallbackMs"))
        assertEquals(61.0,timing.getDouble("callbackToLatchMs"),0.0)
        assertEquals(0.0,timing.getDouble("latchToPresentationMs"),0.0)
        assertEquals(20.0,timing.getDouble("presentationToConfirmationMs"),0.0)
        assertFalse(timing.getBoolean("codecBeforeInput"))
        assertEquals(60.0,after.getJSONObject("stagedEgl").getDouble("firstToPublishedSwapMs"),0.0)
    }
}
