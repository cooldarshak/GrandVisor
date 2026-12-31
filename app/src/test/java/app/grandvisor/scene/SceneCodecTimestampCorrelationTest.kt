package app.grandvisor.scene

import app.grandvisor.CameraDecision
import app.grandvisor.CameraPlaybackOwner
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

class SceneCodecTimestampCorrelationTest {
    @Test fun localDirectorNeedsTwoAdvancingDrawsForTheExactInstalledScene() {
        val correlation = SceneCodecTimestampCorrelation { 0L }
        val surface = Any()
        val atlas = InstalledAtlasDescriptor(Any(),listOf("main","driver"),640,180,640,184,
            2,320,184,320,180,emptyList(),50.0,"programme")
        val scene = atlas.scene(640f,180f,listOf(
            VideoWindow(1,0,0f,0f,320f,180f,0f),
            VideoWindow(2,1,320f,0f,320f,180f,0f)))
        val fence = correlation.atlasFence
        correlation.attach(surface)
        fence.install(atlas)
        assertTrue(fence.attach(surface,atlas.generation))
        assertTrue(fence.acknowledgeOutput(surface))

        fun draw(ptsUs: Long, sampled: VideoScene = scene): Long {
            val release = ptsUs * 1_000L
            val latch = release + 2L
            val swap = release + 3L
            fence.codecFrame(atlas.codecFormatId,640,184,ptsUs,release,release - 1L)
            correlation.onCodecFrame(ptsUs,release,release - 1L,atlas.codecFormatId)
            correlation.onTextureLatched(surface,release,latch)
            assertTrue(fence.allows(surface,atlas.generation,release,latch))
            assertTrue(fence.recordSubmission(surface,atlas.generation,latch))
            correlation.observeSelectionSubmission(sampled,1L,swap,surface,latch)
            return swap
        }

        assertFalse(correlation.directorSceneAdvancing(atlas,scene,5L,draw(20_000L)))
        val first = draw(40_000L)
        correlation.observeSelectionSubmission(scene,1L,first+1L,surface,first-1L)
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,5L,first+1L))
        val second = draw(60_000L)
        assertTrue(correlation.directorSceneAdvancing(atlas,scene,5L,second))
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,5L,second+251_000_000L))
        val wrongWindow = scene.copy(windows = scene.windows.take(1))
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,5L,draw(80_000L,wrongWindow)))
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,5L,draw(100_000L)))
        assertTrue(correlation.directorSceneAdvancing(atlas,scene,5L,draw(120_000L)))
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,6L,120_000_004L))
        correlation.detach(surface)
        assertFalse(correlation.directorSceneAdvancing(atlas,scene,6L,120_000_005L))
    }

    @Test fun latchRetriesRequireExactCorrelationsFromTheActiveCodecWindow() {
        val pacing = SceneFramePacing()
        val metrics = pacing.snapshotAndReset().copy(latched = 251L, presented = 251L, unavailableDraws = 2L)
        val now = 10_000_000_000L
        val interval = 5_014_937_758L
        for (complete in listOf(true, false)) {
            val correlation = SceneCodecTimestampCorrelation { 0L }
            val surface = Any()
            correlation.attach(surface)
            val revision = correlation.pipelineWindowRevision(surface)
            repeat(251) { frame ->
                val ptsUs = 1_000_000L + frame * 20_000L
                val releaseNs = 2_000_000_000L + frame * 20_000_000L
                correlation.onCodecFrame(ptsUs, releaseNs, releaseNs - 1L)
                if (complete || frame != 250)
                    correlation.onTextureLatched(surface, releaseNs, releaseNs + 1L)
            }
            correlation.recordPipelineWindow(surface, now, interval, 50f, metrics, revision,
                latchContentionDraws = 2L)
            assertEquals(!complete, correlation.underPressure(now))
            assertFalse(correlation.allowsAcceleratedOutput(now))
        }
    }

    @Test fun resetAndTimeoutRetireOnlyTheExactCommittedCameraWatch() {
        val correlation = SceneCodecTimestampCorrelation { 0L }
        val input = Any()
        val otherInput = Any()
        val decision = CameraDecision { _, _ -> -1 }
        val atlas = InstalledAtlasDescriptor(Any(), listOf("main"), 320, 180, 320, 184,
            1, 320, 184, 320, 180, emptyList(), 50.0, "programme")
        fun committed(): CameraDecision.Request {
            assertTrue(decision.begin(4L, 0L, System.nanoTime(), 3, route = CameraPlaybackOwner.CLEAR_ATLAS))
            return requireNotNull(decision.current(4L, 0L)).also { it.noteCommit() }
        }
        correlation.attach(input)
        val first = committed()
        val firstWatch = requireNotNull(correlation.watchCamera(first, atlas, mapOf(1 to "main")))
        correlation.reset(otherInput)
        assertFalse(firstWatch.isCompleted)
        assertTrue(first.current())
        correlation.reset(input)
        assertTrue(firstWatch.isCompleted)
        assertFalse(first.current())
        assertTrue(correlation.active)

        val replacement = committed()
        val replacementWatch = requireNotNull(correlation.watchCamera(replacement, atlas, mapOf(1 to "main")))
        correlation.retireCameraWatch(firstWatch)
        assertFalse(first.finishSubmission(first.signal, System.nanoTime()))
        assertFalse(replacementWatch.isCompleted)
        assertTrue(replacement.current())
        correlation.retireCameraWatch(replacementWatch)
        assertTrue(replacementWatch.isCompleted)
        assertFalse(replacement.current())
        assertTrue(correlation.active)
        assertTrue(decision.begin(4L, 0L, System.nanoTime(), 2,
            route = CameraPlaybackOwner.CLEAR_ATLAS, layoutOnly = true))
    }

    @Test fun committedCameraWatchEndsAfterTwoExactAdvancingSwaps() {
        val correlation = SceneCodecTimestampCorrelation { 0L }
        val input = Any()
        val decision = CameraDecision { state, event ->
            if (event[0] == 1L) {
                state[1] = event[2]
                state[2] = event[3]
                state[3] = event[5]
                state[4] = event[5] + 700_000_000L
            }
            0
        }
        val atlas = InstalledAtlasDescriptor(Any(), listOf("main"), 320, 180, 320, 184,
            1, 320, 184, 320, 180, emptyList(), 50.0, "programme")
        val scene = atlas.scene(320f, 180f, listOf(VideoWindow(1, 0, 0f, 0f, 320f, 180f, 0f)))
        correlation.atlasFence.install(atlas)
        correlation.attach(input)
        assertTrue(correlation.atlasFence.attach(input, atlas.generation))
        assertTrue(correlation.atlasFence.acknowledgeOutput(input))
        val start = System.nanoTime() - 100_000_000L
        assertTrue(decision.begin(4L, 0L, start, 3, route = CameraPlaybackOwner.CLEAR_ATLAS))
        val request = requireNotNull(decision.current(4L, 0L)).also { it.noteCommit() }
        val watch = requireNotNull(correlation.watchCamera(request, atlas, mapOf(1 to "main")))
        for (ptsUs in listOf(1_000L, 2_000L)) {
            val release = start + ptsUs * 1_000L
            correlation.onCodecFrame(ptsUs, release, release - 1L, "programme")
            correlation.onTextureLatched(input, release, release + 1L)
            correlation.observeSelectionSubmission(scene, 1L, release + 2L, input, release + 1L)
            assertEquals(ptsUs == 2_000L, watch.isCompleted)
        }
        correlation.retireCameraWatch(watch)
        assertFalse(request.current())
        assertTrue(correlation.active)
        assertEquals(true, decision.lastTerminal?.submitted)
    }

    @Test fun submissionRequiresExactLatchAndSurvivesOneDepartingObserver() = runBlocking<Unit> {
        val c = SceneCodecTimestampCorrelation { 10L }
        val owner = Any()
        c.attach(owner)
        val generation = c.presentationGeneration
        coroutineScope {
            fun waiter(last:Long) = async(start=CoroutineStart.UNDISPATCHED) {
                c.awaitTimedSubmissionAfter(last,generation)
            }
            val cancelled = waiter(0)
            val active = waiter(0)
            cancelled.cancelAndJoin()
            c.onCodecFrame(1000,1_999_900,1_999_800)
            c.onTextureLatched(owner,1_000_000,2_000_000)
            c.onSwapSubmitted(Any(),2_100_000)
            yield()
            assertTrue(active.isActive)
            c.onSwapSubmitted(owner,2_100_000)
            yield()
            assertTrue(active.isCompleted)
            assertEquals(1000L,active.await()?.identity?.ptsUs)
            assertEquals(2_100_000L,active.await()?.swapNs)
            val cached = waiter(0)
            assertTrue(cached.isCompleted)
            assertEquals(1000L,cached.await()?.identity?.ptsUs)
            assertEquals(2_100_000L,cached.await()?.swapNs)
            val next = waiter(2_000_000)
            c.onSampledSwapSubmitted(owner,2_500_000,2_000_000)
            assertTrue(next.isActive)
            c.onCodecFrame(2000,2_999_900,2_999_800)
            c.onTextureLatched(owner,2_000_000,3_000_000)
            c.onSampledSwapSubmitted(owner,3_100_000,3_000_000)
            yield()
            assertTrue(next.isCompleted)
            assertEquals(2000L,next.await()?.identity?.ptsUs)
            assertEquals(3_100_000L,next.await()?.swapNs)
            val stale = waiter(3_000_000)
            c.reset(owner)
            yield()
            assertTrue(stale.isCompleted)
            assertNull(stale.await())
        }
    }

    @Test fun queuedPictureMatchesOnlyItsExactCodecTagOrPlannedRelease() {
        for (early in listOf(false,true)) for (stamp in listOf(1_000_000L,1_001_000L,1_002_000L,1_999_900L)) {
            val c=SceneCodecTimestampCorrelation { 10L }
            val owner=Any()
            c.attach(owner)
            if (early) c.onTextureLatched(owner,stamp,2_000_000)
            c.onCodecFrame(1000,1_999_900,1_999_800,codecTimeUs=1002)
            if (!early) c.onTextureLatched(owner,stamp,2_000_000)
            assertEquals(if(stamp==1_002_000L || stamp==1_999_900L) 1L else 0L,c.snapshotAndReset().matchedLatches)
        }
    }

    @Test fun aSwapPublishedDuringTheRecoverySampleIsFreshButNeverFutureProof() {
        var clock = 10L
        val correlation = SceneCodecTimestampCorrelation { clock }
        val owner = Any()
        correlation.attach(owner)
        val before = 15L
        correlation.onSampledSwapSubmitted(owner,21L,20L)
        assertFalse(correlation.recentSwap(before))
        clock = 23L
        assertTrue(correlation.recentSwap(before))
        assertFalse(correlation.recentSwap(100_000_022L))
        correlation.detach(owner)
        assertFalse(correlation.recentSwap(clock))
    }

    @Test fun seekPreservesUnsampledReversalOnItsOriginalEpoch() {
        val c=SceneCodecTimestampCorrelation { 10L }
        val owner=Any()
        c.attach(owner)
        val generation=c.snapshotAndReset().generation
        c.onCodecFrame(1000,1_999_900,1_999_800)
        c.onTextureLatched(owner,1_000_000,2_000_000)
        c.onCodecFrame(900,2_999_900,2_999_800)
        c.onTextureLatched(owner,900_000,3_000_000)
        c.reset(owner)
        val prior=checkNotNull(c.lastRetiredAnomaly)
        assertEquals(generation,prior.generation)
        assertEquals(1L,prior.backwardsPts)
        assertEquals(0L,c.snapshotAndReset().backwardsPts)
    }

    @Test fun codecEpochRequiresTheExactAttachedAtlasAndOwner() {
        val correlation=SceneCodecTimestampCorrelation { 0L }
        val owner=Any()
        fun atlas(id:String)=InstalledAtlasDescriptor(Any(),listOf("camera"),320,180,320,184,
            1,320,184,320,180,emptyList(),25.0,id)
        val old=atlas("old")
        val next=atlas("new")
        correlation.atlasFence.install(old)
        assertNull(correlation.activeEpochFor(old))
        assertTrue(correlation.atlasFence.attach(owner,old.generation))
        correlation.attach(owner)
        val oldEpoch=requireNotNull(correlation.activeEpochFor(old))
        assertNull(correlation.activeEpochFor(next))
        correlation.atlasFence.install(next)
        assertNull(correlation.activeEpochFor(old))
        assertNull(correlation.activeEpochFor(next))
        correlation.detach(owner)
        correlation.atlasFence.detach(owner)
        assertTrue(correlation.atlasFence.attach(owner,next.generation))
        correlation.attach(owner)
        assertTrue(requireNotNull(correlation.activeEpochFor(next)) > oldEpoch)
    }
    @Test fun ptsHistorySurvivesSamplingButEndsAtSeek() {
        val c=SceneCodecTimestampCorrelation { 10L }
        val owner=Any()
        c.attach(owner)
        fun frame(pts:Long, now:Long) {
            c.onCodecFrame(pts,now-100L,now-200L)
            c.onTextureLatched(owner,pts*1000L,now)
        }
        frame(1000L,2_000_000L)
        val start=c.snapshotAndReset()
        assertEquals(1L,start.matchedLatches)
        frame(900L,3_000_000L)
        assertEquals(1L,c.snapshotAndReset().backwardsPts)
        c.reset(owner)
        frame(800L,4_000_000L)
        val after=c.snapshotAndReset()
        assertTrue(after.generation>start.generation)
        assertEquals(1L,after.matchedLatches)
        assertEquals(0L,after.backwardsPts)
    }

    @Test fun qualifiedPresentationRejectsWrongOwnerStaleEpochAndDuplicate() {
        var now=100L
        val correlation=SceneCodecTimestampCorrelation { now }
        val owner=Any()
        correlation.attach(owner)
        correlation.onCodecFrame(1000L,1_100_000L,900_000L)
        correlation.onTextureLatched(owner,1_000_000L,1_200_000L)
        val identity=requireNotNull(correlation.frameIdentity(owner,1_200_000L))
        assertEquals(1000L,identity.ptsUs)
        assertFalse(correlation.recordPresentation(Any(),identity,5L,1_300_000L))
        assertFalse(correlation.recordPresentation(owner,identity,5L,1_100_000L))
        assertTrue(correlation.recordPresentation(owner,identity,5L,1_300_000L))
        assertEquals(1_300_000L,correlation.latestPresentation()!!.presentNs)
        assertFalse(correlation.recordPresentation(owner,identity,5L,1_400_000L))
        now=2_000_000L
        correlation.reset(owner)
        assertNull(correlation.latestPresentation())
        assertNull(correlation.frameIdentity(owner,1_200_000L))
        assertFalse(correlation.recordPresentation(owner,identity,6L,2_200_000L))
    }

    @Test fun reorderedCallbacksStillRevealBackwardPtsInLatchOrder() {
        val correlation = SceneCodecTimestampCorrelation { 0L }
        val owner = Any()
        correlation.attach(owner)
        correlation.onTextureLatched(owner, 1_000_000L, 2_000_000L)
        correlation.onCodecFrame(900L, 2_999_900L, 2_999_800L)
        correlation.onTextureLatched(owner, 900_000L, 3_000_000L)
        correlation.onCodecFrame(1000L, 1_999_900L, 3_100_000L)
        val observed = correlation.snapshotAndReset()
        assertEquals(1L, observed.reorderedMatches)
        assertEquals(1L, observed.backwardsPts)
    }

    @Test fun backwardPtsCannotQualifyPresentationInsideAnEpoch() {
        var now = 0L
        val correlation = SceneCodecTimestampCorrelation { now }
        val owner = Any()
        correlation.attach(owner)
        fun present(ptsUs: Long, latchNs: Long): Boolean {
            correlation.onCodecFrame(ptsUs, latchNs - 100L, latchNs - 200L)
            correlation.onTextureLatched(owner, ptsUs * 1000L, latchNs)
            return correlation.recordPresentation(owner,
                requireNotNull(correlation.frameIdentity(owner, latchNs)), 1L, latchNs + 100L)
        }
        assertTrue(present(1000L, 2_000_000L))
        assertFalse(present(900L, 3_000_000L))
        assertEquals(1000L, correlation.latestPresentation()?.identity?.ptsUs)
        now = 3_500_000L
        correlation.reset(owner)
        assertTrue(present(900L, 4_000_000L))
    }

    @Test fun frameIdentityRetainsCodecFormatAcrossReorderedCallbacks() {
        val owner = Any()
        val timing = SceneCodecTimestampCorrelation { 0L }
        timing.attach(owner)
        timing.onCodecFrame(1000L, 1100000L, 900000L, "archive-grid-1")
        timing.onTextureLatched(owner, 1100000L, 1200000L)
        assertEquals("archive-grid-1", timing.frameIdentity(owner, 1200000L)?.formatId)
        assertTrue(timing.matchesFrameFormat(owner, 1200000L, "archive-grid-1"))
        assertFalse(timing.matchesFrameFormat(owner, 1200000L, "archive-grid-2"))
        assertFalse(timing.matchesFrameFormat(Any(), 1200000L, "archive-grid-1"))
        timing.onTextureLatched(owner, 2100000L, 2200000L)
        assertNull(timing.frameIdentity(owner, 2200000L))
        timing.onCodecFrame(2000L, 2100000L, 2300000L, "archive-grid-2")
        assertEquals("archive-grid-2", timing.frameIdentity(owner, 2200000L)?.formatId)
        timing.reset(owner)
        assertNull(timing.frameIdentity(owner, 2200000L))
    }

    @Test fun adaptiveSwapEvidenceUsesTheDrawnAtlasWhileComposeStillHasTheOldScene() {
        val correlation = SceneCodecTimestampCorrelation { 0L }
        val surface = Any()
        val atlasOwner = Any()
        val old = InstalledAtlasDescriptor(atlasOwner, listOf("main", "camera"), 640, 180, 640, 184,
            2, 320, 184, 320, 180, emptyList(), 50.0, "old")
        val next = InstalledAtlasDescriptor(atlasOwner, listOf("main"), 320, 180, 320, 184,
            1, 320, 184, 320, 180, emptyList(), 50.0, "new", old.generation)
        val main = VideoWindow(1, 0, 0f, 0f, 320f, 180f, 0f)
        val oldScene = old.scene(640f, 180f, listOf(main, VideoWindow(2, 1, 320f, 0f, 320f, 180f, 0f)))
        val nextScene = next.scene(640f, 180f, listOf(main))
        val fence = correlation.atlasFence
        fence.install(old)
        assertTrue(fence.attach(surface, old.generation))
        assertTrue(fence.acknowledgeOutput(surface))
        correlation.attach(surface)
        assertTrue(fence.stageAdaptive(old, next, nextScene, 20_000L))
        val evidence = SelectionSwapEvidence(1L)
        correlation.selectionEvidence = evidence
        val target = SelectionSwapEvidence.Target(next.sourceRevision, mapOf(1 to 0))

        for (ptsUs in listOf(20_000L, 40_000L)) {
            val release = ptsUs * 1_000L
            val callback = release - 1_000L
            val latch = release + 1_000L
            val swap = latch + 1_000L
            correlation.onCodecFrame(ptsUs, release, callback, "new")
            fence.codecFrame("new", 320, 180, ptsUs, release, callback)
            correlation.onTextureLatched(surface, release, latch)
            assertTrue(fence.allows(surface, old.generation, release, latch))
            assertTrue(fence.recordSubmission(surface, old.generation, latch))
            correlation.observeSelectionSubmission(oldScene, 1L, swap, surface, latch)
            assertFalse(evidence.advanced(target))
            correlation.observeSelectionSubmission(fence.sceneForSample(oldScene), 1L, swap, surface, latch)
        }
        assertTrue(evidence.advanced(target))
    }

    @Test fun correlatesCodecPtsToLatchAndEglSubmissionOnly() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(1_000_000, 1_001_000_000, 1_000_000_000)
        timing.onTextureLatched(1_000_000_000, 1_003_000_000)
        timing.onSwapSubmitted(1_007_000_000)
        val snapshot = timing.snapshotAndReset()
        assertEquals(1L, snapshot.codecFrames)
        assertEquals(1L, snapshot.matchedLatches)
        assertEquals(0L, snapshot.unmatchedLatches)
        assertEquals(1L, snapshot.swapsAfterLatch)
        assertEquals(2.0, snapshot.releaseToLatch.maxMs, 0.001)
        assertEquals(3.0, snapshot.callbackToLatch.maxMs, 0.001)
        assertEquals(4.0, snapshot.latchToSwap.maxMs, 0.001)
        assertEquals(0L, timing.snapshotAndReset().matchedLatches)
    }

    @Test fun oemTimestampMismatchAndCoalescingDoNotFabricateMatches() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(1_000_000, 1_000_000_000, 1_000_000_000)
        timing.onCodecFrame(1_020_000, 1_020_000_000, 1_020_000_000)
        timing.onTextureLatched(777, 1_030_000_000)
        timing.onTextureLatched(1_020_000_000, 1_035_000_000)
        timing.onSwapSubmitted(1_038_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.matchedLatches)
        assertEquals(1L, report.unmatchedLatches)
        assertEquals(3.0, report.latchToSwap.maxMs, 0.001)
    }

    @Test fun seekAndSurfaceRecreationDiscardOldCodecReleases() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(500_000, 800_000_000, 800_000_000)
        timing.reset()
        timing.onTextureLatched(500_000_000, 850_000_000)
        assertEquals(1L, timing.snapshotAndReset().unmatchedLatches)
        timing.onCodecFrame(500_000, 900_000_000, 900_000_000)
        timing.onTextureLatched(500_000_000, 905_000_000)
        timing.onTextureLatched(500_000_000, 906_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.matchedLatches)
        assertEquals(1L, report.unmatchedLatches)
        timing.active = false
        timing.onCodecFrame(100, 100, 100)
        assertEquals(0L, timing.snapshotAndReset().codecFrames)
    }

    @Test fun fixedRingEvictsOldFramesButPreservesAcrossLogWindows() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        repeat(256) { i -> timing.onCodecFrame(1_000_000L + i * 20_000L, 1_000_000_000L, 1_000_000_000L) }
        assertEquals(256L, timing.snapshotAndReset().codecFrames)
        // 1,000,000us is evicted by the 128-entry ring. The last frame
        // (6,100,000us) must still correlate across the logging boundary.
        timing.onTextureLatched(1_000_000_000L, 9_000_000_000L)
        timing.onTextureLatched(6_100_000_000L, 9_200_000_000L)
        val result = timing.snapshotAndReset()
        assertEquals("evicted first PTS stays unattributed", 1L, result.unmatchedLatches)
        assertEquals("retained final PTS matches", 1L, result.matchedLatches)
        timing.reset()
        assertEquals(0L, timing.snapshotAndReset().swapsAfterLatch)
    }
    @Test fun lateMetadataMatchesOnlyExactEarlierTexturePtsWithoutNegativeLatency() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(1_000_000_000L, 1_004_000_000L)
        timing.onSwapSubmitted(1_005_000_000L)
        // Metadata arrived after EGL latched the frame. The planned release
        // can precede latch, but callback arrival may follow it.
        timing.onCodecFrame(1_000_000L, 1_002_000_000L, 1_006_000_000L)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.codecFrames)
        assertEquals(1L, report.matchedLatches)
        assertEquals(1L, report.lateMatchedLatches)
        assertEquals(1L, report.unmatchedLatches) // missing only AT latch time
        assertEquals(0, report.outstandingLatches)
        assertEquals(2.0, report.releaseToLatch.maxMs, 0.001)
        assertEquals(0L, report.callbackToLatch.count) // never fabricate negative latency
        assertEquals(1.0, report.latchToSwap.maxMs, 0.001)
    }

    @Test fun lateMetadataNeverCrossesSeekEpochOrMatchesAnUnrelatedPts() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(400_000_000L, 401_000_000L)
        assertEquals(1, timing.snapshotAndReset().outstandingLatches)
        timing.onCodecFrame(500_000L, 410_000_000L, 401_000_000L)
        var report = timing.snapshotAndReset()
        assertEquals(0L, report.lateMatchedLatches)
        assertEquals(1, report.outstandingLatches)
        timing.reset()
        timing.onCodecFrame(400_000L, 600_000_000L, 600_000_000L)
        report = timing.snapshotAndReset()
        assertEquals(0L, report.lateMatchedLatches)
        assertEquals(0L, report.matchedLatches)
        assertEquals(0, report.outstandingLatches)
        timing.onTextureLatched(400_000_000L, 605_000_000L)
        assertEquals(1L, timing.snapshotAndReset().matchedLatches)
    }

    @Test fun pendingLatchCorrelationIsBoundedAndSurvivesFiveSecondLogReset() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        repeat(256) { i ->
            timing.onTextureLatched((1_000_000L + i * 20_000L) * 1000L, 9_000_000_000L)
        }
        assertEquals(128, timing.snapshotAndReset().outstandingLatches)
        timing.onCodecFrame(6_100_000L, 8_000_000_000L, 9_100_000_000L)
        timing.onCodecFrame(1_000_000L, 8_000_000_000L, 9_100_000_000L)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.lateMatchedLatches)
        assertEquals(127, report.outstandingLatches)
    }

    @Test fun reusedPtsNeverBackfillsAFrameWithReleaseScheduledTooFarInTheFuture() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(900_000_000L, 950_000_000L)
        // The next rendition/decoder frame uses the same PTS but was only
        // scheduled 50ms later: it must not claim the earlier image.
        timing.onCodecFrame(900_000L, 1_000_000_000L, 1_000_000_000L)
        var metrics = timing.snapshotAndReset()
        assertEquals(0L, metrics.lateMatchedLatches)
        assertEquals(0L, metrics.matchedLatches)
        assertEquals(1, metrics.outstandingLatches)
        timing.onTextureLatched(900_000_000L, 1_005_000_000L)
        metrics = timing.snapshotAndReset()
        assertEquals(1L, metrics.matchedLatches)
        assertEquals(0L, metrics.lateMatchedLatches)
    }

    @Test fun boundedClockSchedulingLeadStillAllowsExactLateMetadataMatch() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(2_000_000_000L, 2_020_000_000L)
        timing.onCodecFrame(2_000_000L, 2_040_000_000L, 2_041_000_000L)
        val metrics = timing.snapshotAndReset()
        assertEquals(1L, metrics.lateMatchedLatches)
        assertEquals(0, metrics.outstandingLatches)
        // Planned release and callback both follow the latch, so neither is
        // a valid positive latency sample.
        assertEquals(0L, metrics.releaseToLatch.count)
        assertEquals(0L, metrics.callbackToLatch.count)
    }


    @Test fun matchesExactReleaseTimeWithoutAssumingMediaPts() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(1_000_000, 50_000_000_000, 49_998_000_000)
        timing.onTextureLatched(50_000_000_000, 50_002_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.releaseOnlyMatches)
        assertEquals(0L, report.ptsOnlyMatches)
        assertEquals(1L, report.matchedLatches)
        assertEquals(2.0, report.releaseToLatch.maxMs, 0.001)
    }

    @Test fun distinctFramesMatchingDifferentDomainsAreNotAttributed() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(1_000_000, 1_010_000_000, 1_000_000_000)
        timing.onCodecFrame(2_000_000, 1_000_000_000, 1_000_000_000)
        timing.onTextureLatched(1_000_000_000, 1_020_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(0L, report.matchedLatches)
        assertEquals(1L, report.ambiguousMatches)
        assertEquals(0, report.outstandingLatches)
    }

    @Test fun ambiguousFramesCannotReappearAsUniqueInTheOtherTimestampDomain() {
        val c = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        c.onCodecFrame(1000, 2_000_000, 900_000)
        c.onCodecFrame(3000, 1_000_000, 900_000)
        c.onTextureLatched(1_000_000, 4_000_000)
        c.onTextureLatched(2_000_000, 5_000_000)
        c.onTextureLatched(3_000_000, 6_000_000)
        val first = c.snapshotAndReset()
        assertEquals(1L,first.ambiguousMatches)
        assertEquals(0L,first.matchedLatches)
        c.onCodecFrame(2000, 3_000_000, 7_000_000)
        val late = c.snapshotAndReset()
        assertEquals(1L,late.ambiguousMatches)
        assertEquals(0,late.outstandingLatches)
        c.onTextureLatched(2_000_000, 8_000_000)
        assertEquals(0L,c.snapshotAndReset().matchedLatches)
    }

    @Test fun lateExactReleaseTimestampIsAttributedOnce() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(20_000_000_000, 20_001_000_000)
        timing.onCodecFrame(800_000, 20_000_000_000, 20_002_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.releaseOnlyMatches)
        assertEquals(1L, report.lateMatchedLatches)
        assertEquals(0L, report.callbackToLatch.count)
    }

    @Test fun retiredSurfaceCannotConsumeDisableOrResetNewSurfaceDiagnostics() {
        val timing = SceneCodecTimestampCorrelation { 0L }
        val old = Any()
        val current = Any()
        timing.attach(old)
        timing.onCodecFrame(100, 10_000_000, 9_000_000)
        timing.attach(current)
        timing.onCodecFrame(200, 20_000_000, 19_000_000)
        timing.reset(old)
        timing.detach(old)
        timing.onTextureLatched(old, 20_000_000, 21_000_000)
        assertNull(timing.snapshotAndReset(old))
        timing.onTextureLatched(current, 20_000_000, 22_000_000)
        timing.onSwapSubmitted(old, 23_000_000)
        timing.onSwapSubmitted(current, 24_000_000)
        val report = requireNotNull(timing.snapshotAndReset(current))
        assertEquals(1L, report.codecFrames)
        assertEquals(1L, report.releaseOnlyMatches)
        assertEquals(1L, report.swapsAfterLatch)
        timing.detach(current)
        assertNull(timing.snapshotAndReset(current))
        assertFalse(timing.active)
    }

    @Test fun repeatedMatchedTextureDoesNotClaimSecondCodecFrame() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onCodecFrame(1_000_000, 10_000_000_000, 9_999_000_000)
        timing.onTextureLatched(10_000_000_000, 10_001_000_000)
        timing.onCodecFrame(2_000_000, 10_000_000_000, 10_002_000_000)
        timing.onTextureLatched(10_000_000_000, 10_003_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.matchedLatches)
        assertEquals(1L, report.duplicateLatches)
    }

    @Test fun repeatedTextureAfterLateMetadataDoesNotCreateSecondMatchOrSwapSample() {
        val timing = SceneCodecTimestampCorrelation { 0L }.apply { active = true }
        timing.onTextureLatched(20_000_000_000, 20_001_000_000)
        timing.onSwapSubmitted(20_002_000_000)
        timing.onCodecFrame(800_000, 20_000_000_000, 20_003_000_000)
        timing.onCodecFrame(900_000, 20_000_000_000, 20_004_000_000)
        timing.onTextureLatched(20_000_000_000, 20_005_000_000)
        timing.onSwapSubmitted(20_006_000_000)
        val report = timing.snapshotAndReset()
        assertEquals(1L, report.matchedLatches)
        assertEquals(1L, report.duplicateLatches)
        assertEquals(1L, report.swapsAfterLatch)
    }

    @Test fun delayedPreSeekCallbackLatchAndSampledSwapCannotEnterNewEpoch() {
        var now=100L
        val owner=Any()
        val timing=SceneCodecTimestampCorrelation { now }
        timing.attach(owner)
        now=200L
        timing.reset(owner)
        timing.onCodecFrame(1, 120, 130)
        timing.onTextureLatched(owner, 1000, 150)
        timing.onSampledSwapSubmitted(owner, 220, 150)
        val stale=timing.snapshotAndReset(owner)!!
        assertEquals(0L,stale.codecFrames)
        assertEquals(0L,stale.unmatchedLatches)
        assertEquals(0L,stale.swapsAfterLatch)
        timing.onCodecFrame(2,210,205)
        timing.onTextureLatched(owner,2000,220)
        timing.onSampledSwapSubmitted(owner,230,220)
        val current=timing.snapshotAndReset(owner)!!
        assertEquals(1L,current.matchedLatches)
        assertEquals(1L,current.swapsAfterLatch)
    }

    @Test fun independentSwapUsesSampledImageDespiteNewerLatch() {
        val timing = SceneCodecTimestampCorrelation { 0L }
        val owner = Any()
        timing.attach(owner)
        timing.onTextureLatched(owner, 1_000_000_000L, 1_010_000_000L)
        timing.onTextureLatched(owner, 1_020_000_000L, 1_030_000_000L)
        timing.onSampledSwapSubmitted(owner, 1_035_000_000L, 1_010_000_000L)
        timing.onSampledSwapSubmitted(owner, 1_036_000_000L, 1_010_000_000L)
        timing.onSampledSwapSubmitted(Any(), 1_037_000_000L, 1_030_000_000L)
        val first = requireNotNull(timing.snapshotAndReset(owner))
        assertEquals(1L, first.swapsAfterLatch)
        assertEquals(25.0, first.latchToSwap.maxMs, 0.001)
        timing.onSampledSwapSubmitted(owner, 1_038_000_000L, 1_030_000_000L)
        val second = requireNotNull(timing.snapshotAndReset(owner))
        assertEquals(1L, second.swapsAfterLatch)
        assertEquals(8.0, second.latchToSwap.maxMs, 0.001)
    }

    @Test fun terminalSurfaceIsTakenOnceAndStaleViewDoesNotClearTheNewOne() {
        val scene=SceneCodecTimestampCorrelation()
        val old=Any()
        val current=Any()
        scene.attach(old)
        scene.attach(current)
        scene.detach(old)
        assertSame(current,scene.takeTerminalOutput())
        assertNull(scene.takeTerminalOutput())
        scene.attach(old)
        assertTrue(scene.terminal)
        assertFalse(scene.active)
        assertNull(scene.takeTerminalOutput())
    }

}
