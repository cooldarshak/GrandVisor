package app.grandvisor.cast.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairedArchiveHandoffTest {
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

    private fun status(id: String, epoch: Long, state: Int = 1, buffering: Boolean = false) =
        FcastProtocol.Packet(FcastProtocol.PLAYBACK_UPDATE, JSONObject().put("playbackId", id)
            .put("clockEpoch", epoch).put("time", 5.0).put("duration", 120.0).put("speed", 1.0)
            .put("state", state).put("buffering", buffering))
}
