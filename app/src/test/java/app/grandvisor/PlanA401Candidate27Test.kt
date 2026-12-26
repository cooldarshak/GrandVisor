package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA401Candidate27Test {
    @Test fun pickerGuardFollowsOnlyThePreparedUnreadCutInTheLiveQueue() {
        val queued = listOf(180_000L, 270_000L)
        assertEquals(270_000L, CameraPacing.unreadCut(100_000L, queued, emptyList(), 270_000L))
        assertEquals(180_000L, CameraPacing.unreadCut(100_000L, queued, emptyList(), 280_000L))
        assertNull(CameraPacing.unreadCut(211_000L, queued, emptyList(), 270_000L))
    }

    @Test fun repeatedRendererBurstsKeepTheSameUnreadBoundaryForAtMostOneFrame() {
        val gate = ArchiveCameraReadAhead()
        fun step(time: Long, wall: Long = time, cut: Long = 1_420_000L, read: Long = 1_300_000L): Boolean {
            gate.output(1_000_000L + wall)
            gate.begin(1_000_000L + time, 1_000_000L + wall, 2_000L, true, read, cut)
            return gate.deferInput()
        }
        assertFalse(step(-4_000L))
        assertTrue(step(0))
        assertTrue(step(4_000))
        assertTrue(step(8_000))
        assertEquals(1L, gate.guardedBursts)
        assertTrue(step(20_000))
        assertFalse(step(20_001))
        gate.reset()
        assertFalse(step(-4_000))
        assertTrue(step(0))
        assertTrue(step(4_000))
        assertFalse(step(8_000, wall = 20_001))
        gate.reset()
        assertFalse(step(-4_000))
        assertTrue(step(0))
        assertTrue(step(4_000))
        assertFalse(step(8_000, cut = 1_440_000L))
    }

    @Test fun guardOnlyOneRenderQuantumWhileNearAnUnreadCut() {
        fun guard(cut: Long?, advance: Long, read: Long): Boolean {
            val pacing = ArchiveCameraReadAhead()
            pacing.begin(1_000_000, 1_000_000, 2_000, true, read, cut)
            pacing.output(1_000_000)
            pacing.begin(1_000_000 + advance, 1_000_000 + advance, 2_000, true, read, cut)
            return pacing.deferInput()
        }
        assertTrue(guard(1_420_000, 7_000, 1_300_000))
        assertFalse(guard(1_420_000, 21_000, 1_300_000))
        assertFalse(guard(1_420_000, 7_000, 1_299_999))
        assertFalse(guard(1_360_000, 7_000, 1_300_000))
        assertFalse(guard(null, 7_000, 1_300_000))
    }

    @Test fun protectOnlyKnownUnreadCutsBeforeTheyReachTheRendererFence() {
        assertNull(CameraPacing.earliestUnreadCut(-1, listOf(100_000), emptyList()))
        assertEquals(281_000L, CameraPacing.earliestUnreadCut(100_000, listOf(160_000), listOf(281_000)))
        assertEquals(180_000L, CameraPacing.earliestUnreadCut(100_000, listOf(410_000, 180_000), listOf(280_000)))
        assertFalse(CameraPacing.nearUnreadCut(281_000, 100_000))
        assertTrue(CameraPacing.nearUnreadCut(280_000, 100_000))
    }

    @Test fun aCutCanEnterTheGuardDuringOneRenderWithoutPacingAStaleCodec() {
        val readAhead = ArchiveCameraReadAhead()
        readAhead.begin(1_000_000, 1_000_000, 2_200, true, 1_480_000, 1_700_000)
        readAhead.output(1_000_000)
        readAhead.begin(1_020_000, 1_020_000, 2_200, true, 1_500_000, 1_700_000)
        assertFalse(readAhead.deferInput())
        readAhead.queued(1_540_000)
        assertTrue(readAhead.deferInput())
        readAhead.begin(1_040_000, 1_100_000, 2_200, true, 1_540_000, 1_700_000)
        assertFalse(readAhead.deferInput())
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
