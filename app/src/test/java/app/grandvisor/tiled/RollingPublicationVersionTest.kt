package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class RollingPublicationVersionTest {
    @Test fun restoredIncumbentKeepsItsTimingAndSkipsTheSameRejectedOutput() {
        val gate = RollingPublicationVersion()
        val incumbent = CmafWindowTiming(1_000_000L, 4_000_000L)
        gate.published(10L, incumbent)
        assertTrue(gate.shouldPublish(11L))
        gate.rolledBack(11L)
        assertFalse(gate.shouldPublish(10L))
        assertFalse(gate.shouldPublish(11L))
        assertTrue(gate.shouldPublish(12L))
        assertSame(incumbent, gate.installedTiming)
    }

    @Test fun liveProbeIsSingleUseAndOnlyNewUnpublishedMediaCanAccelerateOnce() {
        val gate=RollingPublicationVersion()
        assertTrue(gate.claimFirstLookup())
        assertFalse(gate.claimFirstLookup())
        assertEquals(1000L,gate.nextRefreshMs(false,true,2,false))
        assertEquals(1000L,gate.nextRefreshMs(false,false,0,false))
        assertEquals(1000L,gate.nextRefreshMs(false,false,2,true))
        assertEquals(150L,gate.nextRefreshMs(false,false,2,false))
        assertEquals(1000L,gate.nextRefreshMs(false,false,2,false))
        val installed=RollingPublicationVersion()
        installed.published(1)
        assertEquals(1000L,installed.nextRefreshMs(false,false,2,false))
        assertEquals(1000L,RollingPublicationVersion().nextRefreshMs(true,false,2,false))
    }

    @Test fun duplicatesAndMissingOutputNeverRebuildProtectedDashPackage() {
        val gate = RollingPublicationVersion()
        assertFalse(gate.shouldPublish(null))
        assertTrue(gate.shouldPublish(1L))
        assertTrue(gate.shouldPublish(1L)) // failure must remain retryable
        gate.published(1L)
        assertFalse(gate.shouldPublish(1L))
        assertTrue(gate.shouldPublish(2L))
        gate.published(2L)
        assertFalse(gate.shouldPublish(2L))
    }

    @Test fun installedLeadCanReleaseStartupBeforePollingButUnpublishedLeadCannot() {
        val gate = RollingPublicationVersion()
        val window = CmafWindowTiming(1_000_000L,4_000_000L)
        assertFalse(gate.coversProgramme(1000,-1,2_000_000))
        gate.published(1,window)
        assertTrue(gate.coversProgramme(1000,-1,2_000_000))
        assertTrue(gate.coversProgramme(2000,-1,2_000_000))
        assertFalse(gate.coversProgramme(999,-1,2_000_000))
        assertFalse(gate.coversProgramme(2001,-1,2_000_000))
        assertTrue(gate.shouldPublish(2))
        assertFalse(gate.coversProgramme(4000,-1,1))
        assertTrue(gate.coversProgramme(3900,4000,2_000_000))
        assertFalse(gate.coversProgramme(Long.MAX_VALUE,-1,1))
        gate.published(2,null)
        assertFalse(gate.coversProgramme(1000,-1,1))
    }

    @Test fun explicitSessionOrSeekResetStartsWithIndependentVersion() {
        val first = RollingPublicationVersion()
        first.published(2L)
        val nextSession = RollingPublicationVersion()
        assertTrue(nextSession.shouldPublish(1L))
        assertThrows(IllegalArgumentException::class.java) { nextSession.published(0L) }
        // A fragment's timestamp may rebase, but a new composed output has
        // a fresh publication version and is never silently skipped.
        nextSession.published(1L)
        assertTrue(nextSession.shouldPublish(2L))
    }
}
