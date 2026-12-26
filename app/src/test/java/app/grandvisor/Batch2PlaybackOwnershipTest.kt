package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class Batch2PlaybackOwnershipTest {
    @Test fun rapidRequestsUseOneFixedWindowAndLatestExactTarget() {
        val seeks = ControlSeekBatch()
        assertTrue(seeks.offer(10_000))
        repeat(20) { assertFalse(seeks.offer(20_000L + it)) }
        assertEquals(20_019L, seeks.take())
        assertNull(seeks.take())
        assertTrue(seeks.offer(50_000))
        seeks.clear()
        assertNull(seeks.targetMs)
    }

    @Test fun bufferingPhasesAreDistinctAndDoNotAssumeNetworkCause() {
        val episodes = PlaybackBufferEpisodes()
        assertNull(episodes.onState(0, true, false, true))
        assertEquals(PlaybackBufferEpisodes.Episode(PlaybackBufferEpisodes.Phase.STARTUP, 500),
            episodes.onState(500, false, true, true))
        episodes.onSeek(590)
        assertNull(episodes.onState(600, true, false, true))
        assertEquals(PlaybackBufferEpisodes.Episode(PlaybackBufferEpisodes.Phase.SEEK, 125),
            episodes.onState(725, false, true, true))
        assertNull(episodes.onState(800, true, false, true))
        assertEquals(PlaybackBufferEpisodes.Episode(PlaybackBufferEpisodes.Phase.REBUFFER, 50),
            episodes.onState(850, false, true, true))
        assertNull(episodes.onState(900, true, false, false))
        assertEquals(PlaybackBufferEpisodes.Phase.PAUSED_BUFFERING,
            episodes.onState(950, false, true, false)?.phase)
    }

    @Test fun delayedSeekRemainsAssociatedUntilSettled() {
        val episodes = PlaybackBufferEpisodes()
        episodes.onState(0, false, true, true)
        episodes.onSeek(100)
        episodes.onState(4_000, true, false, true)
        assertEquals(PlaybackBufferEpisodes.Phase.SEEK,
            episodes.onState(4_100, false, true, true)?.phase)
    }

    @Test fun firstArchiveInstallAfterOrdinaryReadyIsStartupAndLaterStallsAreRebuffering() {
        val episodes = PlaybackBufferEpisodes()
        episodes.onState(0, false, true, true)
        episodes.onState(20, true, false, true, startingArchive = true)
        assertEquals(PlaybackBufferEpisodes.Phase.STARTUP, episodes.onState(900, false, true, true)?.phase)
        episodes.onState(1000, true, false, true)
        assertEquals(PlaybackBufferEpisodes.Phase.REBUFFER, episodes.onState(1050, false, true, true)?.phase)
    }

    @Test fun qualityAssociationNeedsActualNewInputAndStillCountsBuffering() {
        val episodes = PlaybackBufferEpisodes()
        episodes.onState(0, false, true, true)
        episodes.onQualityIntent(100, 540, 1080)
        episodes.onState(4_000, true, false, true)
        episodes.onQualityInput(4_100, 1080, false)
        assertFalse(episodes.qualityAssociated())
        episodes.onQualityInput(4_200, 1080, true)
        assertTrue(episodes.qualityAssociated())
        assertEquals(PlaybackBufferEpisodes.QualityFrame(4_900, 1080),
            episodes.onQualityFrame(5_000, 1080))
        assertEquals(PlaybackBufferEpisodes.Phase.REBUFFER,
            episodes.onState(5_100, false, true, true)?.phase)
        assertTrue(episodes.qualityAssociated())
        episodes.onState(6_000, true, false, true)
        assertFalse(episodes.qualityAssociated())
    }

    @Test fun onlyOneOwnerCanReleasePlayerAndItsDrmManager() {
        val gate = PlaybackReleaseGate()
        assertTrue(gate.beginRelease())
        repeat(100) { assertFalse(gate.beginRelease()) }
    }
    @Test fun bufferedSeekDoesNotMislabelLaterUnrelatedRebuffer() {
        val episodes = PlaybackBufferEpisodes()
        episodes.onState(0, false, true, true)
        episodes.onSeek(100)
        episodes.onSeekSettled()
        episodes.onState(4000, true, false, true)
        assertEquals(PlaybackBufferEpisodes.Phase.REBUFFER,
            episodes.onState(4100, false, true, true)?.phase)
    }
}
