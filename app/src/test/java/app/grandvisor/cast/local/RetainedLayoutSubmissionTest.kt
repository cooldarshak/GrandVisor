package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetainedLayoutSubmissionTest {
    @Test fun changingTheSelectionOrLoadImmediatelyEndsTheReceiptWait() {
        val edit = RetainedLayoutSubmission("incumbent", 7L, 2)
        fun wait(load: String, sameSelection: Boolean, nowMs: Long) =
            edit.waitState(load, sameSelection, 1000L, nowMs, 650L)
        assertEquals(RetainedLayoutSubmission.Wait.CURRENT, wait("incumbent", true, 1000L))
        assertEquals(RetainedLayoutSubmission.Wait.CURRENT, wait("incumbent", true, 1649L))
        assertEquals(RetainedLayoutSubmission.Wait.SUPERSEDED, wait("incumbent", false, 1001L))
        assertEquals(RetainedLayoutSubmission.Wait.SUPERSEDED, wait("replacement", true, 1001L))
        assertEquals(RetainedLayoutSubmission.Wait.EXPIRED, wait("incumbent", true, 1650L))
        assertEquals(RetainedLayoutSubmission.Wait.EXPIRED, wait("incumbent", true, 999L))
    }

    @Test fun swappedFormatCannotCompleteMotionForAnotherInstalledSource() {
        val scene = app.grandvisor.scene.VideoScene(800f,450f,800,450,1,
            listOf(app.grandvisor.scene.VideoWindow(0,0,0f,0f,800f,450f,1f)))
        val window = RetainedEditWindow(10L,Any(),7,8L,4L,2L,null,null)
        assertEquals(true, window.matchesSample(scene,"atlas","atlas",800,450))
        assertEquals(false, window.matchesSample(scene,"atlas","atlas",400,225))
        assertEquals(false, window.matchesSample(scene,null,null,800,450))
        val native = scene.copy(atlasGeneration=4,codecFormatId="atlas",sourceRevision=8)
        assertEquals(false, window.matchesSample(native,"atlas","old",800,450))
        assertEquals(false, window.matchesSample(native,"old","old",800,450))
        assertEquals(true, window.matchesSample(native,"atlas","atlas",800,450))
    }

    @Test fun repeatedLayoutNeedsANewDrawButPreservesTheCodecInput() {
        val first = app.grandvisor.scene.VideoScene(800f,450f,800,450,1,
            listOf(app.grandvisor.scene.VideoWindow(0,0,0f,0f,800f,450f,1f)),
            atlasGeneration=4, sourceRevision=8, submissionRevision=13)
        val next = first.copy(submissionRevision=14)
        assertNotEquals(first,next)
        assertEquals(true,first.sameEncodedAtlasAs(next))
        assertEquals(false,next.visibilityChangeFrom(first))
        assertEquals(first.sourceRevision,next.sourceRevision)
    }

    @Test fun roundTripsOnlyTheExactLoadRevisionAndVisibleWindowCount() {
        val pending = RetainedLayoutSubmission("incumbent", 3_000_000_000, 2)
        assertEquals(pending, RetainedLayoutSubmission.decode(pending.packet()))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 3)))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("playbackId", "replacement")))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 1)))
    }

    @Test fun revisionCannotRollBackOrDowngradeAnActiveLoad() {
        val packet = JSONObject()
        assertEquals(true, RetainedLayoutSubmission.acceptsRevision(packet, 0))
        assertEquals(false, RetainedLayoutSubmission.acceptsRevision(packet, 2))
        for (value in listOf(1, 2, "3", JSONObject.NULL, 3.0))
            assertEquals(false, RetainedLayoutSubmission.acceptsRevision(packet.put("layoutRevision", value), 2))
        assertEquals(true, RetainedLayoutSubmission.acceptsRevision(packet.put("layoutRevision", 3L), 2))
    }

    @Test fun malformedReceiptsCannotBeCoercedIntoAValidRevision() {
        val pending = RetainedLayoutSubmission("incumbent", 3, 2)
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", "3")))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 3.1)))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 0)))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 0)))
        assertEquals(8, RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 8))?.visibleWindows)
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 9)))
    }

    @Test fun receiptCountsFailuresBeforeLayoutSubmissionAndRejectsReplacedOwners() {
        val peer=Any()
        val counters=Any()
        val begin=RetainedEditWindow(15L,peer,7,8L,4L,2L,counters,3)
        assertEquals(true,begin.ownedBy(peer,7))
        assertEquals(false,begin.ownedBy(Any(),7))
        assertEquals(false,begin.ownedBy(peer,8))
        val receipt=RetainedLayoutSubmission("load",1,2)
        val packet=begin.addContinuity(receipt.packet(),4L,4L,counters,8)
        assertEquals(2L,packet.getLong("underruns"))
        assertEquals(5,packet.getInt("drops"))
        assertEquals(true,packet.getBoolean("sameDecoder"))
        val replacement=begin.addContinuity(receipt.packet(),5L,4L,counters,8)
        assertEquals(false,replacement.getBoolean("sameDecoder"))
        assertEquals(-1,replacement.getInt("drops"))
        assertEquals(-1,begin.addContinuity(receipt.packet(),4L,4L,Any(),8).getInt("drops"))
        val reset=begin.addContinuity(receipt.packet(),4L,1L,counters,0)
        assertEquals(-1,reset.getInt("drops"))
        assertEquals(-1L,reset.getLong("underruns"))
    }

    @Test fun sinkEvidenceRequiresBothEndpointSamplesAndKeepsOwnerChanges() {
        fun sink(owner: Long, progress: Long) = JSONObject().put("owner",owner)
            .put("acceptedBytes",progress).put("sampledNs",progress).put("positionUs",progress)
            .put("pauses",0).put("flushes",0).put("discontinuities",0).put("regressions",0)
        val edit = RetainedEditWindow(15L,Any(),7,8L,4L,0L,null,null,sink(10,1))
        fun packet(after: JSONObject?) = edit.addContinuity(JSONObject(),4L,0L,null,null,after)
        assertEquals("RECEIVER_SINK",packet(sink(10,2)).getString("audioEvidence"))
        assertEquals("ADVANCING",packet(sink(10,2)).getString("audioSinkProgress"))
        assertEquals("OWNER_CHANGED",packet(sink(11,2)).getString("audioSinkProgress"))
        assertEquals(false,packet(null).has("audioEvidence"))
    }
}
