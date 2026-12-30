package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class CameraRecoveryTest {
    @Test fun onlyLateInputCanRetainAnAlreadyRequestedHealthyTransfer() {
        val recovery=CameraRecovery()
        assertTrue(recovery.retainRequested("INPUT",4000,true,2))
        assertFalse(recovery.retainRequested("INPUT",3999,true,2))
        assertFalse(recovery.retainRequested("INPUT",4000,false,2))
        assertFalse(recovery.retainRequested("INPUT",4000,true,3))
        for (why in listOf("IDENTITY","AUDIO","RESOURCE","BUFFERING","CLOCK","PRESENTATION","CPU"))
            assertFalse(recovery.retainRequested(why,12000,true,1))
    }

    @Test fun badgeOnlyInvalidatesWhenTheDisplayedValuesChange() {
        val state = CardState(3, emptyList(), emptyList(), 3100L, null, "0.2", false)
        val all = OnboardMetric.entries.toSet()
        val first = badgeSample(state,all,123)
        assertEquals(first,badgeSample(state.copy(runningMs=3199L),all,123))
        assertNotEquals(first,badgeSample(state.copy(runningMs=3200L),all,123))
        assertEquals("PIT",badgeSample(state.copy(inPit=true),all,123).lapClock?.first)
        val position = setOf(OnboardMetric.POSITION)
        assertEquals(badgeSample(state,position,123),badgeSample(state.copy(runningMs=4500L,gap="2.1"),position,238))
        assertNotEquals(first,badgeSample(state,all,124))
    }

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

    @Test fun aCapacityDropRequiresAnotherStableWindowBeforeMovingPreparation() {
        val gate = CameraRecovery()
        for (second in 0L..3L) gate.sample(second * 1_000L, null, CameraLevel.MOVING)
        assertEquals(CameraLevel.MOVING, gate.level)
        assertEquals(CameraLevel.COMPRESSED, gate.sample(3_500L, null, CameraLevel.COMPRESSED))
        assertEquals(CameraLevel.COMPRESSED, gate.sample(4_500L, null, CameraLevel.MOVING))
        assertEquals(CameraLevel.COMPRESSED, gate.sample(5_500L, null, CameraLevel.MOVING))
        assertEquals(CameraLevel.MOVING, gate.sample(6_500L, null, CameraLevel.MOVING))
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
