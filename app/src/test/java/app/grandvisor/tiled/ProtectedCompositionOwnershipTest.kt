package app.grandvisor.tiled

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProtectedCompositionOwnershipTest {
    @After fun clear() { ProtectedHevcLiveComposition.clearAll() }
    @Test fun stoppingPhoneCompositionDoesNotDeleteTheIndependentlyOwnedTvProducer() {
        ProtectedHevcLiveComposition.selectFeeds("phone", listOf("main", "onboard"))
        ProtectedHevcLiveComposition.selectFeeds("cast", listOf("main", "onboard"), fullPictures = true)
        val castState = ProtectedHevcLiveComposition.status("cast")
        ProtectedHevcLiveComposition.clearAll(retainGroups = setOf("cast"))
        assertEquals("PROTECTED_COMPOSITION_NOT_SELECTED", ProtectedHevcLiveComposition.status("phone"))
        assertEquals(castState, ProtectedHevcLiveComposition.status("cast"))
        ProtectedHevcLiveComposition.clearSelection("cast", discardInitialization = true)
        assertEquals("PROTECTED_COMPOSITION_NOT_SELECTED", ProtectedHevcLiveComposition.status("cast"))
    }

    @Test fun nativeCastReplacementAtCapacityKeepsTheTwoInstalledProducers() {
        val existing = listOf("phone", "tv")
        val labels = listOf("main", "onboard")
        for (group in existing) ProtectedHevcLiveComposition.selectFeeds(group, labels, fullPictures = true)
        val states = existing.map(ProtectedHevcLiveComposition::status)
        assertFalse(ProtectedHevcLiveComposition.hasSpareSession())

        assertThrows(IllegalStateException::class.java) {
            ProtectedHevcLiveComposition.selectProductionFeeds("candidate", labels,
                nativeContext = RuntimeEnvironment.getApplication(), fullPictures = true,
                castNativeHeader = true, requireFreeSlot = true)
        }
        assertEquals(states, existing.map(ProtectedHevcLiveComposition::status))
        assertEquals("PROTECTED_COMPOSITION_NOT_SELECTED", ProtectedHevcLiveComposition.status("candidate"))
    }
}
