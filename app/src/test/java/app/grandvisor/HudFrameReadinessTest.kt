package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class HudFrameReadinessTest {
    @Test fun firstFrameWaitIsBounded() {
        val gate=HudFrameReadiness()
        assertFalse(gate.observe(false,100))
        assertFalse(gate.observe(false,2099))
        try {gate.observe(false,2100);fail("expected fallback")}catch(_:IllegalStateException){}
    }
    @Test fun replacementWaitIsBoundedAndRecovers() {
        val gate=HudFrameReadiness()
        assertTrue(gate.observe(true,100))
        assertFalse(gate.observe(false,110))
        assertTrue(gate.observe(true,600))
        assertFalse(gate.observe(false,700))
        assertFalse(gate.observe(false,1199))
        try {gate.observe(false,1200);fail("expected fallback")}catch(_:IllegalStateException){}
        gate.reset()
        assertFalse(gate.observe(false,1201))
        assertFalse(gate.observe(false,2000))
    }
}
