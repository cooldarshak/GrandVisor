package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class CameraRecoveryTest {
    @Test fun noPromotionFromOneGoodFrameOrAStaleClock() {
        val gate = CameraRecovery()
        fun step(ms: Long, pressure: String? = null, cap: CameraLevel = CameraLevel.MOVING) =
            gate.sample(ms,pressure,cap)
        assertEquals(CameraLevel.OFF,step(0L))
        assertEquals(CameraLevel.METADATA,step(1_000L))
        assertEquals(CameraLevel.COMPRESSED,step(2_000L))
        assertEquals(CameraLevel.MOVING,step(3_000L))
        assertEquals(CameraLevel.OFF,step(3_100L,"AUDIO"))
        assertEquals(CameraLevel.OFF,step(4_100L))
        assertEquals(CameraLevel.OFF,step(5_100L))
        assertEquals(CameraLevel.METADATA,step(6_100L))
        assertEquals(CameraLevel.METADATA,step(9_100L))
        assertEquals(CameraLevel.COMPRESSED,step(10_100L))
        assertEquals(CameraLevel.METADATA,step(10_500L,cap=CameraLevel.METADATA))
        assertEquals(CameraLevel.OFF,step(11_000L,cap=CameraLevel.OFF))
    }

    @Test fun aHundredWithdrawalAndReadmissionCyclesCannotOscillateOrStackSlots() {
        val gate = CameraRecovery()
        val signals = listOf("AUDIO","BUFFERING","INPUT","CPU","RESOURCE","IDENTITY","PRESENTATION")
        repeat(100) { i ->
            val at = i*8_000L
            assertEquals(CameraLevel.OFF,gate.sample(at,signals[i%signals.size],CameraLevel.MOVING))
            for (n in 1..5) assertEquals(CameraLevel.OFF,gate.sample(at+n*500,null,CameraLevel.MOVING))
            for (n in 1..3) assertEquals(CameraLevel.entries[n],
                gate.sample(at+2_000+n*1_000,null,CameraLevel.MOVING))
        }
    }
}
