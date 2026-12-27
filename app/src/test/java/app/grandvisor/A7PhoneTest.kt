package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.tiled.ArchiveVideoSplice
import app.grandvisor.tiled.PlanRRangeReader
import app.grandvisor.tiled.progressiveMovingParentEligible
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class A7PhoneTest {
    @Test fun slotsRespectProgrammeHeadroomAndVisibleLimit() {
        fun slots(ms: Long, visible: Int = 1, stable: Boolean = true, pressure: Boolean = false) =
            A7PreviewPool.slots(8, visible, ms, stable, pressure)
        assertEquals(0, slots(11_999))
        assertEquals(2, slots(12_000))
        assertEquals(4, slots(24_000))
        assertEquals(1, slots(24_000, visible = 9))
        assertEquals(0, slots(24_000, visible = 10))
        assertEquals(0, slots(24_000, stable = false))
        assertEquals(0, slots(24_000, pressure = true))
        assertEquals(3, A7PreviewPool.slots(3, 1, 24_000, true, false))
    }

    @Test fun onlyRequestedPoolMembersArePromotable() {
        val pool = listOf(1, 2, 3, 4)
        assertTrue(A7PreviewPool.covers(pool, listOf(3)))
        assertTrue(A7PreviewPool.covers(pool, listOf(2, 1)))
        assertFalse(A7PreviewPool.covers(pool, listOf(2, 5)))
        assertFalse(A7PreviewPool.covers(pool, listOf(4, 4)))
        assertFalse(A7PreviewPool.covers(pool, emptyList()))
        assertEquals(3_000L, A7PreviewPool.horizonMs(0L))
        assertEquals(3_800L, A7PreviewPool.horizonMs(1300L))
        assertEquals(5_000L, A7PreviewPool.horizonMs(Long.MAX_VALUE))
    }

    @Test fun suffixRequiresExactIdentityAndOneStrongValidator() {
        val base = mapOf("Content-Length" to listOf("123"), "etag" to listOf("\"v1\""))
        assertEquals("\"v1\"", PlanRRangeReader.suffixIdentity(base, 123, 200))
        assertNull(PlanRRangeReader.suffixIdentity(base, 124, 200))
        assertNull(PlanRRangeReader.suffixIdentity(base, 123, 206))
        for ((key, value) in listOf("ETag" to "\"duplicate\"", "etag" to "W/\"v1\"",
            "Accept-Ranges" to "none", "Content-Encoding" to "gzip", "Content-Range" to "bytes 0-122/123"))
            assertNull(PlanRRangeReader.suffixIdentity(base + (key to listOf(value)), 123, 200))
    }

    @Test fun lateChoiceStillNeedsPreparedEpochAndAnUnreadParent() {
        val spec = ArchiveVideoSplice.Spec("next", 1, 1_300_000L, 2_000_000L, setOf(0),
            adaptive = true, progressiveEpoch = 1L, lateProgressive = true)
        assertTrue(ArchiveCameraChange.canArmAt(spec, 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec.copy(lateProgressive = false), 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec.copy(progressiveEpoch = null), 1000, 1f))
        assertFalse(ArchiveCameraChange.canArmAt(spec, 1075, 1f))
        val clock = ArchiveStartupClock(1000, 1f, true, true, programmeBufferMs = 12_000,
            rendererReadUs = 1_220_000, queuedParentsUs = listOf(spec.startUs))
        assertTrue(progressiveMovingParentEligible(clock, spec.startUs, spec.endUs, true))
        assertFalse(progressiveMovingParentEligible(clock, spec.startUs, spec.endUs))
        assertFalse(progressiveMovingParentEligible(clock.copy(rendererReadUs = 1_240_000), spec.startUs, spec.endUs, true))
        assertFalse(progressiveMovingParentEligible(clock.copy(advancing = false), spec.startUs, spec.endUs, true))
    }

    @Test fun readAheadStopsDeferringWhenReserveFallsOrPlaybackResets() {
        val gate = ArchiveCameraReadAhead()
        fun tick(time: Long) {
            gate.output(time)
            gate.begin(time, time, 2000, true, 1_220_000, 1_300_000, true)
        }
        tick(980_000)
        assertFalse(gate.deferInput())
        tick(1_000_000)
        assertTrue(gate.deferInput())
        assertTrue(gate.deferInput())
        assertEquals(1L, gate.lateRenders)
        tick(1_076_000)
        assertFalse(gate.deferInput())
        gate.reset()
        assertFalse(gate.deferInput())
    }

    @Test fun evidenceCountsApplyTimeAndDoesNotTreatReplacementAsContinuity() {
        fun endpoint(id: Long, events: Long) = JSONObject().put("id", id)
            .put("videoEvents", events).put("audioUnderruns", events)
        val start = JSONObject().put("video", endpoint(1, 4)).put("programme", endpoint(2, 3))
        val end = JSONObject().put("video", endpoint(1, 6)).put("programme", endpoint(3, 3))
        val report = JSONObject().put("outputCallbacksBefore",start).put("outputCallbacksAfter",end)
            .put("outcome","MOVING_REQUESTED_ATLAS").put("hasMovingRequestedEglEdge", true)
            .put("eglMotionEvidence","MATCHED_ATLAS_MOTION")
            .put("switchTiming", JSONObject().put("pickerActivation", JSONObject().put("applyToTraceMs", 10)))
        assertTrue(A7PhoneEvidence.summarize(report).isNull("under700"))
        val evidence = A7PhoneEvidence.summarize(report.put("confirmedMovingRequestedAtlasEglMs", 690))
        assertFalse(evidence.getBoolean("under700"))
        assertEquals(700.0, evidence.getDouble("confirmedMs"), 0.0)
        assertEquals(2L, evidence.getLong("videoDecoderEvents"))
        assertFalse(evidence.getBoolean("sameProgramme"))
        assertTrue(evidence.isNull("audioUnderruns"))
        assertTrue(A7PhoneEvidence.summarize(report.put("confirmedMovingRequestedAtlasEglMs", 689)).getBoolean("under700"))
        assertTrue(A7PhoneEvidence.summarize(report.put("outcome","SUPERSEDED")).isNull("confirmedMs"))
    }
}
