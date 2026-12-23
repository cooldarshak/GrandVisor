package app.grandvisor

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PipHintTest {
    private val initial = PipHint(true, true, IntRect(100, 200, 300, 400))

    @Test fun initialPlaybackAndEligibilityUpdatesAreImmediate() {
        assertEquals(PipHint.Update.IMMEDIATE, initial.updateFrom(null))
        assertEquals(PipHint.Update.IMMEDIATE, initial.copy(playing = false).updateFrom(initial))
        val browsing = initial.copy(autoEnter = false, bounds = null)
        assertEquals(PipHint.Update.IMMEDIATE, browsing.updateFrom(initial))
        assertEquals(PipHint.Update.IMMEDIATE, initial.updateFrom(browsing))
    }

    @Test fun coalescesOnlyGeometryChangesIncludingHeightWithoutRepublishingEqualBounds() {
        assertEquals(PipHint.Update.UNCHANGED, initial.copy(bounds = IntRect(100, 200, 300, 400)).updateFrom(initial))
        val dragged = initial.copy(bounds = IntRect(112, 200, 312, 400))
        val resized = initial.copy(bounds = IntRect(100, 200, 300, 445))
        assertEquals(PipHint.Update.GEOMETRY, dragged.updateFrom(initial))
        assertEquals(PipHint.Update.GEOMETRY, resized.updateFrom(initial))
        assertEquals(PipHint.Update.IMMEDIATE, resized.copy(playing = false).updateFrom(initial))
    }
}
