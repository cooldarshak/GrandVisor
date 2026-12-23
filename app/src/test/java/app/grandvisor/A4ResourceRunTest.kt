package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A4ResourceRunTest {
    @Test fun resourceCyclesRequireNewAddAndRemoveAndSeparateMemoryOwners() {
        assertTrue(A4ResourceRun.completedPair(0,1,2))
        assertTrue(A4ResourceRun.completedPair(2,4,6))
        assertFalse(A4ResourceRun.completedPair(2,2,3))
        assertFalse(A4ResourceRun.completedPair(2,3,3))
        assertFalse(A4ResourceRun.completedPair(2,4,3))
        val budget = app.grandvisor.tiled.SpeculativeMemoryAdmission.process
        val baseline = budget.budgetSnapshot()
        budget.beginForeground(15).use {
            checkNotNull(budget.tryReserve(21, Long.MAX_VALUE)).use {
                val active = A4ResourceRun.cycleMemory()
                assertEquals(baseline.optional + 21, active.getLong("optionalReservedBytes"))
                assertEquals(baseline.mandatory + 15, active.getLong("mandatoryReservedBytes"))
            }
        }
        val counters=A4ResourceRun.cycleMemory()
        assertEquals(baseline.optional, counters.getLong("optionalReservedBytes"))
        assertEquals(baseline.mandatory, counters.getLong("mandatoryReservedBytes"))
        for (field in listOf("graphicsPending","allocatorUsedBytes","allocatorFreeBytes",
                "ARCHIVE_CACHEOwnedBytes","SHARED_FRAGMENTPinnedBytes"))
            assertTrue(counters.getLong(field)>=0L)
    }


    @Test fun matchedSteadyRunsUseIdenticalSectionsAcrossFeeds() {
        for(speed in listOf(1f,1.5f)) {
            val anchors=(0..17).map { checkNotNull(A4ResourceRun.steadyAnchorMs(it,600_000L,speed)) }
            assertEquals(3,anchors.distinct().size)
            for(block in anchors.chunked(6))assertEquals(1,block.distinct().size)
            assertNull(A4ResourceRun.steadyAnchorMs(0,60_000L,speed))
            assertTrue(anchors.last()+60_000L*speed<600_000L)
        }
    }

    @Test fun retirementRequiresTwoConsecutiveEmptySamplesInOneGeneration() {
        val empty=PlanA31Retirement.OwnerFence(2,0,0,0,0,false,false,false,false)
        val confirmation=PlanA31Retirement.Confirmation(2)
        fun zero()=org.json.JSONObject().put("result","ZERO_OBSERVED")
        val first=zero()
        assertFalse(confirmation.accept(first,empty))
        assertEquals("UNVERIFIED",first.getString("result"))
        assertFalse(confirmation.accept(zero(),empty.copy(videoDecoders=1)))
        assertFalse(confirmation.accept(zero(),empty))
        assertTrue(confirmation.accept(zero(),empty))
        val changed=zero()
        assertTrue(confirmation.accept(changed,empty.copy(generation=3)))
        assertEquals("OWNERSHIP_CHANGED",changed.getString("result"))
    }

    @Test fun resourceScreenRejectsMissingCountersAndKeepsEnergyIndependent() {
        for ((feeds,limit,mb) in listOf(Triple(1,110,400), Triple(4,130,475), Triple(8,130,575))) {
            fun sample(cpu:Long=limit*10L, pss:Long=mb*1024L, frames:Long=50, stable:Boolean=true)=
                A4ResourceRun.assessment(feeds,1000,cpu,pss,frames,null,stable)
            assertEquals("WITHIN_LIMITS",sample().getString("resourceScreen"))
            assertTrue(sample().isNull("batteryNwhPerFrame"))
            assertEquals("OVER_LIMIT",sample(cpu=limit*10L+1).getString("resourceScreen"))
            assertEquals("OVER_LIMIT",sample(pss=mb*1024L+1).getString("resourceScreen"))
            for (row in listOf(sample(-1),sample(pss=0),sample(frames=0),sample(stable=false)))
                assertEquals("UNVERIFIED",row.getString("resourceScreen"))
        }
    }

    @Test fun balancedWindowsRepeatThreeTimesInEachDirection() {
        val windows=A4ResourceRun.STEADY.windows(43)
        assertEquals(18,windows.size)
        windows.chunked(6).forEach {
            assertEquals(listOf(1,4,8),it.take(3).sorted())
            assertEquals(it.take(3),it.takeLast(3).reversed())
        }
    }
}
