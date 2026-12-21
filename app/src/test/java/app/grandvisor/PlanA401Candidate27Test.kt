package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA401Candidate27Test {
    @Test fun protectOnlyKnownUnreadCutsBeforeTheyReachTheRendererFence() {
        assertFalse(CameraPacing.nearCut(-1,listOf(100000),emptyList()))
        assertFalse(CameraPacing.nearCut(100000,listOf(160000),listOf(281000)))
        assertTrue(CameraPacing.nearCut(100000,listOf(180000),emptyList()))
        assertTrue(CameraPacing.nearCut(100000,emptyList(),listOf(280000)))
    }

    @Test fun anotherHideCanShortenInstalledReuseWithoutSpendingProgrammeReserve() {
        val result=RetainedArchiveProjection.adaptiveRetention(1000,8000,5500,1f,1,4,2,
            listOf(4),emptyList(),outgoingCount=1)
        assertEquals(2000L,result?.retireAtMs)
    }

    @Test fun eightInstalledWindowsCanReturnTogetherWithoutRenewingTheirBudget() {
        val r = RetainedArchiveProjection
        val start = 1_000L
        val first = r.adaptiveRetention(start,null,11_300,1f,0,8,4,emptyList(),emptyList(),outgoingCount=4)
        val second = r.adaptiveRetention(start+217,first!!.retireAtMs,14_739,1f,0,8,2,
            listOf(4,5,6,7),emptyList(),outgoingCount=2)
        assertEquals(first.retireAtMs, second!!.retireAtMs)
        val last = r.adaptiveRetention(start+386,second.retireAtMs,16_678,1f,0,8,1,
            (2..7).toList(),emptyList(),outgoingCount=1)
        val retirement = r.retirementDeadline(start+386,last!!.retireAtMs,1)
        assertEquals(start+386,retirement)
        val hidden=(1..7).toList()
        val restore=r.adaptiveRetention(start+467,retirement,16_592,1f,0,8,8,hidden,hidden)
        assertNotNull(restore)
        assertNull(restore!!.retireAtMs)
        assertNull(r.adaptiveRetention(start+467,retirement,16_592,1f,0,8,8,hidden,hidden.drop(1)+9))
    }

    @Test fun batchExchangesRetainOrderAndCannotInventCameraSlots() {
        val r=RetainedArchiveProjection
        fun slots(drop:List<Int>,show:List<Int>) = r.exchangeSlot(
            listOf(1,2,3,4,5),listOf(6,7,8),drop,show,8)
        assertEquals(listOf(3,1),slots(listOf(5,3,2),listOf(8,7)))
        assertEquals(listOf(1,3),slots(listOf(2,4),listOf(6,7,8)))
        assertNull(slots(listOf(1,1),listOf(6,7)))
        assertNull(slots(listOf(1,2),listOf(6,6)))
        assertNull(slots(listOf(1,2),listOf(6,9)))
        assertNull(slots(listOf(6),listOf(7)))
        assertNull(slots((1..5).toList(),listOf(7)))
        val mixed=r.adaptiveRetention(500,900,12_000,1f,0,8,5,
            listOf(6,7,8),listOf(6,8),verifiedPartialReveal=true,outgoingCount=2)
        assertEquals(900L,mixed!!.retireAtMs)
        assertNull(r.adaptiveRetention(500,900,12_000,1f,0,8,6,
            listOf(6,7,8),listOf(6,8),verifiedPartialReveal=true,outgoingCount=2))
    }

    @Test fun pickerCannotKeepSingleSurvivorRetiringForever() {
        val r=RetainedArchiveProjection
        assertTrue(r.holdForPicker(1077,1000,1000,16_000,false))
        assertFalse(r.holdForPicker(1500,1000,1000,16_000,false))
        assertFalse(r.holdForPicker(1200,1000,1000,4_499,false))
        assertFalse(r.holdForPicker(1200,1000,1000,16_000,true))
        assertFalse(r.holdForPicker(1200,1000,700,16_000,false))
    }

    @Test fun audioRecoveryOverridesSpeculationAndProductionPacingIsOff() {
        assertFalse(CameraPacing.enabled)
        val recovery=ProgrammeRecovery()
        assertFalse(recovery.active(1000))
        repeat(6) { recovery.underrun(1000L + it * 40L) }
        assertTrue(recovery.active(3699))
        assertFalse(recovery.active(3700))
        assertFalse(ProgrammeRecovery().active(1201))
    }
}
