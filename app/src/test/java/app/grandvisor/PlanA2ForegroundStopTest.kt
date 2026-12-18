package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA2ForegroundStopTest {
    @Test fun backgroundPauseIsNotMisreportedAsPlaybackFailure() {
        val reason=PlanA2ForegroundStop.reason(false,true,false,false,false)
        assertTrue(reason!!.startsWith("App left foreground"))
        assertTrue(PlanA2ForegroundStop.reason(false,false,true,true,true)!!.startsWith("App left foreground"))
        assertEquals("Playback paused or changed",PlanA2ForegroundStop.reason(false,true,true,true,false))
        assertEquals("Stopped by user",PlanA2ForegroundStop.reason(true,false,false,false,false))
        assertNull(PlanA2ForegroundStop.reason(false,true,true,true,true))
    }
}
