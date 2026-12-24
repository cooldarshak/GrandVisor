package app.grandvisor.cast.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject

class RemotePlaybackClockTest {
    @Test fun retainedProgrammePublishesOnlyForTheCurrentPairAndFreshReceiverClock() {
        var now = 0L
        val retained = RetainedCastProgrammeClock("old", "next", 3L) { now }
        fun status(candidateId: String = "next", previousId: String = "old", epoch: Long = 3L,
                   state: Int = 1, buffering: Boolean = false) =
            JSONObject().put("playbackId", candidateId)
                .put("retainedProgramme", JSONObject().put("playbackId", previousId).put("clockEpoch", epoch)
                    .put("state", state).put("time", 12.0).put("duration", 42.0).put("speed", 1.0)
                    .put("buffering", buffering))

        assertNull(retained.positionForPublishing())
        retained.accept(status(previousId = "elsewhere"))
        retained.accept(status(epoch = 2L))
        assertNull(retained.positionForPublishing())
        retained.accept(status())
        now = 500L
        retained.accept(status(candidateId = "other"))
        assertEquals(12_500L, retained.positionForPublishing())
        retained.accept(status(buffering = true))
        now += 1_000L
        assertEquals(12_000L, retained.positionForPublishing())
        retained.accept(status(state = 2))
        assertNull(retained.positionForPublishing())
        retained.accept(status())
        now += 2_001L
        assertNull(retained.positionForPublishing())
        retained.accept(status())
        retained.accept(JSONObject().put("playbackId", "next"))
        assertNull(retained.positionForPublishing())
    }

    @Test fun rejectedReceiverLoadKeepsTheIncumbentPositionAndAppliesExplicitTransportControls() {
        val previous = PendingReceiverLoad.Transport(true, 1.5f, 0.6f)
        val candidate = PendingReceiverLoad("replacement", 50_000L, false, 1f, 1f)
        assertEquals(previous, candidate.retainedTransport(previous))
        candidate.seek(88_000L)
        assertEquals(previous, candidate.retainedTransport(previous))

        candidate.playing = false
        candidate.speed = 1.25f
        candidate.volume = 0f
        assertEquals(PendingReceiverLoad.Transport(false, 1.25f, 0f), candidate.retainedTransport(previous))
        candidate.playing = true
        assertEquals(PendingReceiverLoad.Transport(true, 1.25f, 0f), candidate.retainedTransport(previous))
        assertEquals(88_000L, candidate.snapshot().positionMs)
    }

    @Test fun explicitSeekOverridesTheRetainedReplayPosition() {
        val candidate = PendingReceiverLoad("replacement", 50_000L, true, 1f, 1f)
        assertEquals(54_000L, candidate.snapshot(54_000L).positionMs)
        candidate.seek(32_000L)
        assertEquals(32_000L, candidate.snapshot(54_000L).positionMs)
    }

    @org.junit.Test fun pendingReceiverControlsDoNotMutatePreviousLoad() {
        val old=PendingReceiverLoad("old",42_000L,true,1f,1f)
        val next=PendingReceiverLoad("new",50_000L,true,1f,1f)
        next.seek(60_000L)
        next.playing=false
        next.speed=1.25f
        next.volume=0f
        org.junit.Assert.assertEquals(PendingReceiverLoad.Snapshot(42_000L,true,1f,1f),old.snapshot())
        org.junit.Assert.assertEquals(PendingReceiverLoad.Snapshot(60_000L,false,1.25f,0f),next.snapshot())
        next.seek(Long.MAX_VALUE)
        org.junit.Assert.assertEquals(604_800_000L,next.snapshot().positionMs)
    }

    @Test fun controllerClockAdvancesWithoutAnyPhonePlayerAndCorrectsForPauseSeekSpeedAndBuffering() {
        var now = 100L
        val clock = RemotePlaybackClock { now }
        clock.update(10_000, true, 1f, 100_000)
        now += 2500
        assertEquals(12_500, clock.positionMs())
        clock.update(clock.positionMs(), false, 1f)
        now += 10_000
        assertEquals(12_500, clock.positionMs())
        clock.update(40_000, true, 2f)
        now += 5000
        assertEquals(50_000, clock.positionMs())
        clock.update(48_000, false, 2f) // Receiver buffered; no imaginary advancement.
        now += 5000
        assertEquals(48_000, clock.positionMs())
        clock.update(99_000, true, 1f)
        now += 5000
        assertEquals(100_000, clock.positionMs())
    }
    @Test fun noisyOneSecondCastHeartbeatsDoNotMoveThePlayheadBackwards() {
        var now = 0L
        val clock = RemotePlaybackClock { now }
        clock.update(5_000, true, 1f, 90_000)
        var previous = clock.positionMs()
        repeat(16) { index ->
            now += 1_000
            // Alternating 90ms of reported network/decoder clock variation.
            clock.reconcile(5_000L + now + if (index % 2 == 0) 90 else -90, true, 1f, 90_000)
            val next = clock.positionMs()
            assertEquals("source cursor should never jump backwards", true, next >= previous)
            assertEquals("bounded correction must stay close to the TV", true,
                kotlin.math.abs(next - (5_000 + now)) < 250)
            previous = next
        }
    }

    @Test fun seeksBufferingPausesAndSpeedChangesStillTakeEffectImmediately() {
        var now = 1_000L
        val clock = RemotePlaybackClock { now }
        clock.update(30_000, true, 1f)
        now += 1_000
        clock.reconcile(31_120, true, 1f)
        now += 250
        assertEquals(true, clock.positionMs() >= 31_250)
        clock.reconcile(10_000, true, 1f) // A real backward seek is not smoothed.
        assertEquals(10_000L, clock.positionMs())
        clock.reconcile(10_000, false, 1f) // Buffering freezes right away.
        now += 4_000
        assertEquals(10_000L, clock.positionMs())
        clock.reconcile(10_000, true, 1.5f)
        now += 1_000
        assertEquals(11_500L, clock.positionMs())
        clock.reconcile(11_500, false, 1.5f)
        now += 1_000
        assertEquals(11_500L, clock.positionMs())
    }
}
