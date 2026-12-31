package app.grandvisor.cast

import org.junit.Assert.*
import org.junit.Test

class CastSessionCoordinatorTest {
    @Test fun selectionRetryWindowDoesNotDelayAChangedLineupOrReceiver() {
        val coordinator = CastSessionCoordinator()
        val receiver = Any()
        val start = 1_000L
        val programme = Triple(1, "programme", true)
        val driver = Triple(2, "driver", false)
        val original = linkedSetOf(programme, driver)
        coordinator.noteSelectionAttempt(receiver, 10L, original, start)

        assertFalse(coordinator.canPrepareSelection(receiver, 10L, linkedSetOf(driver, programme), start + 100L))
        val newLineup = setOf(programme, driver, Triple(3, "another driver", false))
        assertTrue(coordinator.canPrepareSelection(receiver, 10L, newLineup, start + 100L))
        assertTrue(coordinator.canPrepareSelection(receiver, 10L, setOf(programme), start + 100L))
        assertTrue(coordinator.canPrepareSelection(receiver, 10L,
            setOf(programme.copy(third = false), driver.copy(third = true)), start + 100L))
        assertTrue(coordinator.canPrepareSelection(Any(), 10L, original, start + 100L))
        assertTrue(coordinator.canPrepareSelection(receiver, 20L, original, start + 100L))

        assertFalse(coordinator.canPrepareSelection(receiver, 10L, original, start + 4_999L))
        assertTrue(coordinator.canPrepareSelection(receiver, 10L, original, start + 5_000L))
        coordinator.noteSelectionAttempt(receiver, 10L, newLineup, start + 5_000L)
        assertFalse(coordinator.canPrepareSelection(receiver, 10L, newLineup, start + 5_100L))
        coordinator.endLoad()
        assertTrue(coordinator.canPrepareSelection(receiver, 10L, newLineup, start + 5_100L))
    }

    @Test fun onlyTheCurrentFirstPictureReleasesHeldReceiverAudio() {
        val owner = CastSessionCoordinator()
        owner.beginConnection()
        owner.beginLoad("pending", holdAudio = true)

        assertEquals(0, owner.localReceiverVolume(muted = false))
        assertFalse(owner.finishAudioHandoff("obsolete"))
        assertEquals(0, owner.localReceiverVolume(muted = false))
        assertTrue(owner.finishAudioHandoff("pending"))
        assertEquals(0, owner.localReceiverVolume(muted = true))
        assertEquals(1, owner.localReceiverVolume(muted = false))
        assertFalse(owner.finishAudioHandoff("pending"))
    }

    @Test fun aRetiredAudioHoldCannotSilenceTheReceiverAfterRecovery() {
        val owner = CastSessionCoordinator()
        owner.beginLoad("failed", holdAudio = true)
        owner.endLoad()
        assertEquals(1, owner.localReceiverVolume(muted = false))
        assertFalse(owner.finishAudioHandoff("failed"))

        owner.beginLoad("discarded", holdAudio = true)
        assertTrue(owner.restoreLoad("discarded", "incumbent", 1))
        assertEquals(1, owner.localReceiverVolume(muted = false))
        assertFalse(owner.finishAudioHandoff("discarded"))

        owner.beginLoad("disconnected", holdAudio = true)
        owner.beginConnection()
        owner.beginLoad("reconnected")
        assertEquals(1, owner.localReceiverVolume(muted = false))
        assertFalse(owner.finishAudioHandoff("disconnected"))
    }

    @Test fun googleConnectionOnlyFinishesTheExactPendingSdkSession() {
        data class FakeSession(val id: String)
        val coordinator = CastSessionCoordinator()
        val connection = coordinator.beginConnection()
        coordinator.beginLoad("incumbent")
        assertTrue(coordinator.acceptClock("incumbent", 3))
        val old = FakeSession("receiver")
        val current = old.copy()

        assertFalse(coordinator.finishGoogleSessionStart(old))
        coordinator.startGoogleSession(old)
        coordinator.startGoogleSession(current)
        assertFalse(coordinator.finishGoogleSessionStart(old))
        assertTrue(coordinator.isStartingGoogleSession(current))
        assertTrue(coordinator.finishGoogleSessionStart(current))
        assertFalse(coordinator.finishGoogleSessionStart(current))
        assertEquals(connection, coordinator.connection)
        assertEquals("incumbent", coordinator.playbackId)
        assertEquals(3L, coordinator.clockEpoch)
    }

    @Test fun explicitDestinationStopDiscardsLateGoogleConnection() {
        val coordinator = CastSessionCoordinator()
        val session = Any()
        coordinator.startGoogleSession(session)
        coordinator.cancelGoogleSessionStart()
        assertFalse(coordinator.isStartingGoogleSession(session))
        assertFalse(coordinator.finishGoogleSessionStart(session))
    }

    @Test fun restoredLoadKeepsItsClockEpochAndRejectsPacketsFromTheRefusedCandidate() {
        val owner = CastSessionCoordinator()
        val connection = owner.beginConnection()
        owner.beginLoad("replacement")
        assertTrue(owner.acceptClock("replacement", 2))
        assertFalse(owner.restoreLoad("obsolete", "playing", 7))
        assertFalse(owner.restoreLoad("replacement", "", 7))
        assertFalse(owner.restoreLoad("replacement", "playing", -1))
        assertEquals(2L, owner.clockEpoch)

        assertTrue(owner.restoreLoad("replacement", "playing", 7))
        assertEquals(connection, owner.connection)
        assertEquals(7L, owner.clockEpoch)
        assertFalse(owner.acceptClock("replacement", 12))
        assertFalse(owner.acceptClock("playing", 6))
        assertTrue(owner.acceptClock("playing", 8))
    }

    @Test fun loadAndPreparationHaveIndependentOwnershipAndClockCannotGoBackwards() {
        val owner = CastSessionCoordinator()
        val connection = owner.beginConnection()
        val first = owner.beginPreparation()
        owner.beginLoad("old")
        assertTrue(owner.acceptClock(null, 0))
        assertFalse(owner.acceptClock(null, 9))
        assertTrue(owner.acceptClock("old", 3))
        assertFalse(owner.acceptClock(null, 3))
        assertFalse(owner.acceptClock(null, 5))
        assertFalse(owner.acceptClock("old", 2))
        assertFalse(owner.acceptClock("wrong", 100))
        assertEquals(3L, owner.clockEpoch)
        owner.beginLoad("new")
        assertEquals(connection, owner.connection)
        assertEquals(first, owner.preparation)
        assertFalse(owner.accepts("old"))
        assertTrue(owner.acceptClock("new", 0))
        assertFalse(owner.acceptClock("new", -1))
        assertTrue(owner.beginPreparation() > first)
        owner.endLoad()
        assertFalse(owner.accepts(""))
        assertFalse(owner.acceptClock(null, 0))
    }
}
