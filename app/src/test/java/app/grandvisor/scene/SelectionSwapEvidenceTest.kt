package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class SelectionSwapEvidenceTest {
    private val scene = VideoScene(1f,1f,8,4,2,
        listOf(VideoWindow(7,0,0f,0f,1f,1f,0f),VideoWindow(8,1,0f,0f,1f,1f,1f)),atlasGeneration=3,sourceRevision=1)

    @Test fun journalFramesRefreshBaselineButRealStallsRemainVisible() {
        fun gap(observeJournal:Boolean, firstAfter:Long):Long {
            val probe = SelectionSwapEvidence(0)
            val target = SelectionSwapEvidence.Target(1,mapOf(7 to 0,8 to 1))
            fun submit(ms:Long,revision:Long) {
                val ns=ms*1_000_000
                probe.observe(scene.copy(sourceRevision=revision),4,ns,
                    SceneCodecTimestampCorrelation.FrameIdentity(1,ns-1,ms*1000,ns-2))
            }
            submit(15,1)
            if (observeJournal) for (ms in 35L..95L step 20) submit(ms,1)
            probe.beginCommand(101_000_000,target)
            submit(firstAfter,1)
            submit(firstAfter+20,2)
            submit(firstAfter+40,2)
            return probe.report(target.copy(revision=2),mapOf(7 to 7))
                .getJSONArray("windows").getJSONObject(0).getLong("maxAdvancingGapUs")
        }
        assertEquals(110_000L,gap(false,125))
        assertEquals(30_000L,gap(true,125))
        assertEquals(110_000L,gap(true,205))
    }

    @Test fun submittedTimingRequiresExactSurfaceAndRepresentationWithoutPixelAccess() {
        val correlation=SceneCodecTimestampCorrelation { 100L }
        val owner=Any()
        correlation.attach(owner)
        val probe=SelectionSwapEvidence(1000)
        correlation.selectionEvidence=probe
        val target=SelectionSwapEvidence.Target(1,mapOf(7 to 0,8 to 1))
        fun submit(n:Long, input:Any, model:VideoScene) {
            val time=n*20_000_000L
            correlation.onCodecFrame(n*20_000L,time+100_000L,time-100_000L)
            correlation.onTextureLatched(owner,time,time+200_000L)
            correlation.observeSelectionSubmission(model,4,time+300_000L,input,time+200_000L)
        }
        submit(1,Any(),scene)
        submit(2,owner,scene.copy(codecFormatId="unrelated"))
        submit(3,owner,scene)
        assertFalse(probe.advanced(target))
        submit(4,owner,scene)
        assertTrue(probe.advanced(target))
    }

    @Test fun sameDecoderAndSameSlotRequireTwoFreshSubmissionsAfterReplacement() {
        val probe = SelectionSwapEvidence(1000)
        val target = SelectionSwapEvidence.Target(2,mapOf(7 to 0,8 to 1))
        fun submit(model:VideoScene,n:Long) {
            val time=n*20_000_000
            probe.observe(model,4,time+100,SceneCodecTimestampCorrelation.FrameIdentity(1,time,n*20_000,time-10))
        }
        submit(scene,1)
        submit(scene,2)
        assertFalse(probe.advanced(target))
        val next=scene.copy(sourceRevision=2)
        submit(next,3)
        assertFalse(probe.advanced(target))
        submit(next,4)
        assertTrue(probe.advanced(target))
        assertFalse(probe.advanced(target.copy(slots=mapOf(7 to 1,8 to 0))))
        val rows=probe.report(target,mapOf(7 to 7)).getJSONArray("windows")
        assertEquals(20_000,rows.getJSONObject(0).getLong("retainedSwitchGapUs"))
        assertEquals(60_000,rows.getJSONObject(1).getLong("firstPtsUs"))
        val smaller=next.copy(windows=listOf(next.windows.first()))
        val projected=target.copy(slots=mapOf(7 to 0))
        assertFalse(probe.advanced(projected))
        submit(smaller,5)
        assertFalse(probe.advanced(projected))
        submit(smaller,6)
        assertTrue(probe.advanced(projected))
        submit(scene,7)
        assertFalse(probe.advanced(projected))
    }

    @Test fun everyRetainedWindowBridgesDispatchEvenOnImmediateSwitchOrProjection() {
        for (revision in listOf(1L,2L)) {
            val probe=SelectionSwapEvidence(1)
            val old=SelectionSwapEvidence.Target(1,mapOf(7 to 0,8 to 1))
            fun submit(scene:VideoScene,ms:Long) {
                val t=ms*1_000_000
                probe.observe(scene,1,t+100,SceneCodecTimestampCorrelation.FrameIdentity(1,t,ms*1000,t-10))
            }
            submit(scene,10)
            assertTrue(probe.hasBaseline(old))
            probe.beginCommand(20_000_100,old)
            val next=scene.copy(sourceRevision=revision,windows=scene.windows.take(1))
            submit(next,30)
            submit(next,50)
            val target=SelectionSwapEvidence.Target(revision,mapOf(7 to 0))
            val row=probe.report(target,mapOf(7 to 7)).getJSONArray("windows").getJSONObject(0)
            assertEquals(-10_000,row.getLong("preCommandSwapUs"))
            assertEquals(20_000,row.getLong("retainedSwitchGapUs"))
            assertTrue(row.getBoolean("retainedPtsAdvanced"))
        }
    }

    @Test fun incumbentFreezeBeforeFastSwitchStillCounts() {
        val probe=SelectionSwapEvidence(1)
        fun submit(revision:Long,ms:Long) {
            val t=ms*1_000_000
            probe.observe(scene.copy(sourceRevision=revision),1,t+100,
                SceneCodecTimestampCorrelation.FrameIdentity(1,t,ms*1000,t-10))
        }
        val old=SelectionSwapEvidence.Target(1,mapOf(7 to 0,8 to 1))
        submit(1,10)
        probe.beginCommand(20_000_100,old)
        submit(1,160)
        submit(2,180)
        submit(2,200)
        val row=probe.report(old.copy(revision=2),mapOf(7 to 7)).getJSONArray("windows").getJSONObject(0)
        assertEquals(20_000,row.getLong("retainedSwitchGapUs"))
        assertEquals(150_000,row.getLong("maxAdvancingGapUs"))
    }

    @Test fun staleRepeatedAndForeignFramesCannotProveVideo() {
        val probe = SelectionSwapEvidence(1000)
        val ids = SelectionSwapEvidence.Target(1,mapOf(7 to 0,8 to 1))
        fun submit(epoch:Long, time:Long, pts:Long) {
            probe.observe(scene,epoch,time+100, SceneCodecTimestampCorrelation.FrameIdentity(1,time,pts,time-10))
        }
        submit(4,950,0)
        submit(4,2000,20)
        submit(4,3000,20)
        assertFalse(probe.advanced(ids))
        submit(4,4000,40)
        assertTrue(probe.advanced(ids))
        assertFalse(probe.advanced(ids.copy(slots=ids.slots + (9 to 2))))
        val row = probe.report(ids,mapOf(7 to 7)).getJSONArray("windows").getJSONObject(1)
        assertFalse(row.getBoolean("retained"))
        assertEquals(1L,row.getLong("firstSwapUs"))
        assertEquals(3L,row.getLong("secondSwapUs"))
        submit(5,5000,60)
        assertFalse(probe.advanced(ids))
    }

    @Test fun codecResetReportsRecoveryWithoutQualifyingContinuity() {
        val probe = SelectionSwapEvidence(1)
        val baseline = SelectionSwapEvidence.Target(1, mapOf(7 to 0, 8 to 1))
        val target = baseline.copy(revision = 2)
        fun submit(model: VideoScene, ageMs: Long, epoch: Long, surface: Long = 4) {
            val now = ageMs * 1_000_000
            probe.observe(model, surface, now + 100,
                SceneCodecTimestampCorrelation.FrameIdentity(epoch, now, ageMs * 1000, now - 10))
        }
        submit(scene, 10, 1)
        probe.beginCommand(20_000_000, baseline)
        val next = scene.copy(sourceRevision = 2)
        submit(next, 30, 2)
        submit(next, 40, 3)
        submit(next, 50, 2)
        submit(next, 55, 3, surface = 5)
        assertFalse(probe.postCodecEpochAdvanced(target))
        submit(next, 60, 3)
        assertTrue(probe.postCodecEpochAdvanced(target))
        assertFalse(probe.advanced(target))
        val original = probe.report(target, mapOf(7 to 7, 8 to 8))
        assertEquals("OWNER_OR_SURFACE_CHANGED", original.getString("result"))
        val recovery = checkNotNull(probe.postCodecEpochReport(target))
        assertEquals(3L, recovery.getLong("codecGeneration"))
        val first = recovery.getJSONArray("windows").getJSONObject(0)
        assertEquals(2, first.getInt("submittedFrames"))
        assertFalse(first.has("retainedSwitchGapUs"))
    }
}
