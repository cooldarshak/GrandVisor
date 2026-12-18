package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJWorkloadKeyTest {
    @Test fun equalityIsOrderIndependentButTracksEveryScopeAndWorkload() {
        val rect = PlanJRect(1f, 2f, 3f, 4f)
        val workload = PlanJWorkload(4,4,4,DecoderMode.SINGLE,DecoderMode.SINGLE,VideoQuality.AUTO,
            false,LayoutMode.FEATURED,MapMode.OFF,1f,true,false,false,1f,1f,rect,rect,
            false,OverlayRendererMode.COMPOSE,"en",false,7L)
        val key = PlanJWorkloadKey(setOf("map", "tower"), setOf("map", "tower"), emptySet(), workload)
        assertTrue(key.matches(linkedSetOf("tower", "map"), setOf("map", "tower"), emptySet(), workload))
        assertFalse(key.matches(setOf("map"), key.requested, key.excluded, key.workload))
        assertFalse(key.matches(key.roles, setOf("map"), key.excluded, key.workload))
        assertFalse(key.matches(key.roles, key.requested, setOf("tower"), key.workload))
        assertFalse(key.matches(key.roles, key.requested, key.excluded, workload.copy(feeds=8)))
        assertFalse(key.matches(key.roles,key.requested,key.excluded,PlanJReceiverWorkload))
        assertEquals("route=pitwall_receiver",PlanJReceiverWorkload.diagnostic())
        assertEquals("feeds=4 visibleTiles=4 requestedFeeds=4 decoder=SINGLE requestedDecoder=SINGLE " +
            "requestedQuality=AUTO softwareDrm=false layout=FEATURED map=OFF speed=1.0 playing=true " +
            "chrome=false towerRequested=false mapOpacity=1.0 towerOpacity=1.0 mapGeometry=1.0,2.0,3.0,4.0 " +
            "towerGeometry=1.0,2.0,3.0,4.0 rustRequested=false legacy=COMPOSE audio=en captions=false epoch=7",
            workload.diagnostic())
    }
}
