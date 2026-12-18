package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRScenarioScheduleTest {
    @Test fun coversEachRealOverlayAndFeedCountExactlyOnce(){
        val cells=PlanRScenarioSchedule.cells
        assertEquals(12,cells.size)
        assertEquals(12,cells.map{it.id}.distinct().size)
        assertEquals(setOf(true to true,true to false,false to true,false to false),
            cells.map{it.overlay.map to it.overlay.tower}.toSet())
        PlanRScenarioSchedule.overlays.forEach { overlay ->
            assertEquals(listOf(1,4,8),cells.filter{it.overlay==overlay}.map{it.count})
        }
    }

    @Test fun directedCountSweepTraversesEverySupportedPairExactlyOnce(){
        for(max in 1..8){
            val path=PlanRScenarioSchedule.transitionCounts(max)
            val edges=path.zipWithNext()
            assertEquals(1,path.first())
            assertEquals(1,path.last())
            assertEquals(max*(max-1),edges.size)
            assertEquals((1..max).flatMap{from->(1..max).filter{it!=from}.map{from to it}}.toSet(),edges.toSet())
        }
    }
}
