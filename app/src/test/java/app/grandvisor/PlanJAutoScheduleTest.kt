package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJAutoScheduleTest {
    @Test fun rejectsOldPositionUntilDeferredSeekCommits(){
        val anchor=3_600_000L
        assertFalse(PlanJAutoSchedule.seekCommitted(1,1,true,anchor+13_298,anchor,true))
        assertFalse(PlanJAutoSchedule.seekCommitted(1,1,false,anchor+13_298,anchor,true))
        assertFalse(PlanJAutoSchedule.seekCommitted(1,2,false,anchor,anchor,false))
        assertTrue(PlanJAutoSchedule.seekCommitted(1,2,false,anchor+500,anchor,true))
        assertFalse(PlanJAutoSchedule.progressed(anchor+500,anchor+3500,100,100))
        assertTrue(PlanJAutoSchedule.progressed(anchor+500,anchor+3500,100,250))
    }
    @Test fun eightNamedProfilesAndSevenStagesInExactOrder(){
        assertEquals(((0..6).map{"J-MOB-0$it"}+"J-MOB-08"),PlanJAutoSchedule.profiles.map{it.id})
        assertEquals(listOf("NATIVE","JAVA","SYSTEM","FUNCTIONAL","PERFORMANCE","ENDURANCE","SEEK"),PlanJAutoSchedule.steps.map{it.name})
        assertEquals(listOf(90,25,60,30,120,300,120),PlanJAutoSchedule.steps.map{it.seconds})
        assertEquals(56,PlanJAutoSchedule.profiles.size*PlanJAutoSchedule.steps.size)
        assertEquals(3_600_000L,PlanJAutoSchedule.ANCHOR_MS)
        assertEquals(3_990_000L,PlanJAutoSchedule.minimumReplayMs)
    }
    @Test fun tvSchedulesEveryDistinctFixedMenuVectorWithoutChangingPhone(){
        val registry=PlanJProfileRegistry
        val expected=(registry.tv+registry.mobile).filter{it.kind==PlanJProfileRegistry.Kind.LEGACY||it.kind==PlanJProfileRegistry.Kind.FIXED}.map{it.canonical}.toSet()
        val tv=PlanJAutoSchedule.profilesFor(true)
        assertEquals(expected,tv.map{it.canonical}.toSet())
        assertEquals(10,tv.size)
        assertEquals(tv.size,tv.map{it.id}.distinct().size)
        assertTrue(tv.all{PlanJSelection(it.id).canonicalized().id==it.id})
        assertEquals(70,tv.size*PlanJAutoSchedule.steps.size)
        assertEquals(PlanJAutoSchedule.profiles,PlanJAutoSchedule.profilesFor(false))
    }
}
