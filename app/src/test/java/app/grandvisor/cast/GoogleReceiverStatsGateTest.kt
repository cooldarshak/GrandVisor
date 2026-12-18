package app.grandvisor.cast

import org.junit.Assert.*
import org.junit.Test

class GoogleReceiverStatsGateTest {
    @Test fun samplesAreBoundedAndOwnedByCurrentLoad() {
        val gate = GoogleReceiverStatsGate()
        val s = GoogleReceiverStatsGate.Sample(1, 1000, 10_000, 5000, 2, 0, 0, 250, 3)
        assertFalse(gate.accept("new", "old", 100, s))
        assertTrue(gate.accept("new", "new", 100, s))
        assertFalse(gate.accept("new", "new", 2000, s))
        assertFalse(gate.accept("new", "new", 200, s.copy(sequence=2, receiverElapsedMs=6000)))
        assertFalse(gate.accept("new", "new", 2000, s.copy(sequence=2, receiverElapsedMs=6000, droppedFrames=251)))
        assertTrue(gate.accept("new", "new", 2000, s.copy(sequence=2, receiverElapsedMs=6000,
            bufferedAheadMs=-1, totalFrames=-1, droppedFrames=-1)))
        assertTrue(gate.accept("next", "next", 2100, s))
        assertFalse(gate.accept("next", "new", 3000, s.copy(sequence=3, receiverElapsedMs=9000)))
        assertNull(gate.latest("new",3000))
        assertNull(gate.latest("next",2099))
        assertEquals(GoogleReceiverStatsGate.Receipt(s,2100),gate.latest("next",14100))
        assertNull(gate.latest("next",14101))
    }
}
