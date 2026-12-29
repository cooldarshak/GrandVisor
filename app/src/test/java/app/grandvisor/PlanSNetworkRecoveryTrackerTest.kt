package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanSNetworkRecoveryTrackerTest {
    @Test fun diagnosticTagsObserveReconnectionWithoutClassifyingNetworks() {
        val routes = DefaultNetworkEpochReducer()
        assertNull(routes.snapshot().diagnosticTag())
        val first = routes.observed(123456789L).diagnosticTag()
        assertNotNull(first)
        assertEquals(first, routes.observed(123456789L).diagnosticTag())
        routes.unknown()
        assertNotEquals(first, routes.observed(123456789L).diagnosticTag())
        assertNotEquals(first, routes.observed(42L).diagnosticTag())
    }
    @Test fun capturesSameTransportRouteReplacementWithoutExposingRouteId() {
        val tracker=PlanSNetworkRecoveryTracker()
        val owner=Any()
        fun playback(position:Long,buffering:Boolean=false)=PlanSNetworkRecoveryTracker.Playback("fixture",owner,1,true,buffering,position)
        val first=PlanSProgressiveNetwork("WIFI",true,13)
        val second=PlanSProgressiveNetwork("WIFI",true,14)
        tracker.observe(100,first,playback(1000))
        tracker.observe(500,second,playback(1000,true))
        tracker.observe(1000,second,playback(1000))
        tracker.observe(1500,second,playback(1500))
        tracker.observe(2000,second,playback(2000))
        val e=tracker.snapshot(3000).getJSONArray("episodes").getJSONObject(0)
        assertEquals("BUFFERING_THEN_ADVANCING_OBSERVED",e.getString("status"))
        assertEquals(1500L,e.getLong("observedDurationMs"))
        val to=e.getJSONArray("changes").getJSONObject(0).getJSONObject("to")
        assertEquals("WIFI",to.getString("transport"))
        assertEquals(2,to.length())
    }
    @Test fun seekAndOwnerChangesCannotMasqueradeAsRecovery() {
        val t=PlanSNetworkRecoveryTracker()
        val owner=Any()
        val p=PlanSNetworkRecoveryTracker.Playback("fixture",owner,1,true,false,1000)
        val a=PlanSProgressiveNetwork("WIFI",true,1)
        val b=PlanSProgressiveNetwork("CELLULAR",true,2)
        t.observe(0,a,p);t.observe(500,b,p)
        t.observe(1000,b,p.copy(seekDispatch=2,positionMs=5000))
        assertEquals("WORKLOAD_OWNER_OR_PLAY_STATE_CHANGED",t.snapshot(1500)
            .getJSONArray("episodes").getJSONObject(0).getString("status"))
    }
}
