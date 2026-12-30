package app.grandvisor.cast.local

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedArchiveHandoffTest {
    @Test fun `baked clock binds the actual playlist sequence to the current load`() {
        val staged = PairedArchiveHandoff("candidate") { 1_000L }
        val packet = status("candidate", epoch = 2)
        val body = requireNotNull(packet.body)
        val rolling = JSONObject().put("id", "baked-producer").put("mediaSequence", 37L)
        body.put("bakedClock", rolling)
        staged.accept(packet)
        assertEquals(PairedArchiveHandoff.BakedClock("baked-producer", 37), staged.status?.bakedClock)
        body.put("playbackId", "old")
        rolling.put("mediaSequence", 38L)
        staged.accept(packet)
        assertEquals(37L, staged.status?.bakedClock?.mediaSequence)
        body.put("playbackId", "candidate")
        rolling.put("mediaSequence", -1L)
        staged.accept(packet)
        assertNull(staged.status?.bakedClock)
    }

    @Test fun `requires current picture and fresh ready clock`() {
        var now = 200L
        val staged = PairedArchiveHandoff("candidate") { now }
        staged.accept(status("candidate", epoch = 3L))
        staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "old")))
        assertNull(staged.playingPosition(true, 1f, 2_000L))
        staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "candidate")))
        now += 150L
        assertEquals(5_150L, staged.playingPosition(true, 1f, 2_000L))
        assertNull(staged.playingPosition(true, 2f, 2_000L))
        now += 2_000L
        assertNull(staged.playingPosition(true, 1f, 2_000L))
    }

    @Test fun `an older epoch cannot revive an ended candidate`() {
        val staged = PairedArchiveHandoff("candidate") { 500L }
        staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "candidate")))
        staged.accept(status("candidate", epoch = 4L, state = 0))
        staged.accept(status("candidate", epoch = 3L))
        assertNull(staged.playingPosition(true, 1f, 2_000L))
        staged.accept(status("candidate", epoch = 4L, buffering = true))
        assertNull(staged.playingPosition(true, 1f, 2_000L))
    }

    @Test fun `live window origin requires an advertised seekable window`() {
        val staged = PairedArchiveHandoff("candidate") { 500L }
        val advertisedWallClock = 1_700_000_005_000L
        val packet = status("candidate", epoch = 1L)
        requireNotNull(packet.body).put("wallClockMs", advertisedWallClock)
        staged.accept(packet)
        assertNull(staged.status?.liveWindowUtcMs)
        requireNotNull(packet.body).put("seekableLiveWindow", true)
        staged.accept(packet)
        assertEquals(advertisedWallClock - 5_000L, staged.status?.liveWindowUtcMs)
    }

    @Test fun `timing readiness requires the issued sequence and every requested panel`() {
        val staged = PairedArchiveHandoff("candidate") { 0L }
        staged.accept(status("candidate", epoch = 5L))
        staged.timingSent(5L, 8L)
        staged.timingSent(5L, 10L)
        staged.accept(drawn(5L, 9L, rows = 20, cars = 20))
        assertFalse(staged.timingReady(map = true, tower = true))
        staged.accept(drawn(5L, 10L, rows = 20, cars = 0))
        assertTrue(staged.timingReady(map = false, tower = true))
        assertFalse(staged.timingReady(map = true, tower = true))
        staged.accept(drawn(5L, 10L, rows = 20, cars = 20))
        assertTrue(staged.timingReady(map = true, tower = true))
        staged.accept(status("candidate", epoch = 6L))
        assertFalse(staged.timingReady(map = true, tower = true))
    }

    @Test fun `rolling atlas has a bounded handoff window even when media duration is unknown`() {
        var now = 500L
        val staged = PairedArchiveHandoff("candidate") { now }
        staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "candidate")))
        val packet = status("candidate", epoch = 1L)
        val body = requireNotNull(packet.body).put("duration", 0.0)
        staged.accept(packet)
        assertNull(staged.playingPosition(true, 1f, 2_000L))
        body.put("handoffNativeWindow", JSONObject().put("startMs", 4_000L).put("endMs", 6_000L))
        staged.accept(packet)
        assertEquals(4_000L until 6_000L, staged.status?.nativeWindow)
        now += 250L
        assertEquals(5_250L, staged.playingPosition(true, 1f, 2_000L))
        body.put("handoffNativeWindow", JSONObject().put("startMs", 6_000L).put("endMs", 7_000L))
        staged.accept(packet)
        assertNull(staged.playingPosition(true, 1f, 2_000L))
    }

    @Test fun handoffWakesOnlyForEligibleClockAndDrawWithoutWaitingForWatchdog() = runBlocking<Unit> {
        val staged = PairedArchiveHandoff("candidate") { 500L }
        withTimeout(2_500L) {
            val motion = async(start = CoroutineStart.UNDISPATCHED) {
                staged.awaitEvidence(60_000L) { staged.playingPosition(true, 1f, 2_000L) != null }
            }
            staged.accept(status("candidate", epoch = 3L))
            staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "old")))
            yield()
            assertFalse(motion.isCompleted)
            staged.accept(FcastProtocol.Packet(FcastProtocol.RENDERING, JSONObject().put("playbackId", "candidate")))
            motion.await()
            staged.timingSent(3L, 5L)
            val panels = async(start = CoroutineStart.UNDISPATCHED) {
                staged.awaitEvidence(60_000L) { staged.timingReady(true, true) }
            }
            staged.accept(drawn(3L, 5L, rows = 20, cars = 0))
            staged.accept(drawn(2L, 5L, rows = 20, cars = 20))
            yield()
            assertFalse(panels.isCompleted)
            staged.accept(drawn(3L, 5L, rows = 20, cars = 20))
            panels.await()
            // Evidence delivered before registration must be observed as well.
            staged.awaitEvidence(60_000L) { staged.timingReady(true, true) }
        }
    }

    private fun status(id: String, epoch: Long, state: Int = 1, buffering: Boolean = false) =
        FcastProtocol.Packet(FcastProtocol.PLAYBACK_UPDATE, JSONObject().put("playbackId", id)
            .put("clockEpoch", epoch).put("time", 5.0).put("duration", 120.0).put("speed", 1.0)
            .put("state", state).put("buffering", buffering))

    private fun drawn(epoch: Long, sequence: Long, rows: Int, cars: Int) =
        FcastProtocol.Packet(FcastProtocol.TIMING, JSONObject().put("playbackId", "candidate")
            .put("kind", "handoffDrawn").put("clockEpoch", epoch).put("sequence", sequence).put("rows", rows).put("cars", cars))
}
