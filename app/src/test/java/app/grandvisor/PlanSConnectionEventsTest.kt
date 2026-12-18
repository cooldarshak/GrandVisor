package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanSConnectionEventsTest {
    @Test fun countsActualAcquisitionsNotRequestedProtocolOrRequestCount() {
        val events=PlanSConnectionEvents()
        events.dnsStarted();events.connectStarted();events.tlsCompleted()
        events.connectCompleted();events.acquired()
        events.acquired() // reused or multiplexed connection; no connection made by this call
        events.connectStarted() // failed attempt does not establish a new acquisition
        events.acquired()
        val snapshot=events.snapshot()
        assertEquals(1L,snapshot.dnsStarted)
        assertEquals(2L,snapshot.connectsStarted)
        assertEquals(1L,snapshot.tlsHandshakes)
        assertEquals(1L,snapshot.acquiredAfterConnect)
        assertEquals(2L,snapshot.acquiredWithoutConnect)
        val trial=PlanRProduction.Trial(1,PlanRProductionProfile.HTTP2)
        trial.recordConnectionEvents(snapshot)
        assertEquals(1L,trial.snapshot().getJSONObject("okHttpConnectionEvents").getLong("callsObserved"))
    }
}
