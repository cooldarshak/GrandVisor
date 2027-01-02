package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorLaneLedgerTest {
    private val pit = DirectorEventCoverage.Key(DirectorView.PIT_STOPS,1796564137001L,listOf("16"))
    private val prediction = DirectorEventCoverage.Key(DirectorView.PREDICTOR,1796564143194L,listOf("51"))
    private val local = CameraOutput(CameraOutput.Route.PHONE,false,false,false)
    private val events = setOf(pit,prediction)

    @Test fun idleEditorReopensOnlyAnAbandonedCurrentLaneOnce() {
        val ledger = DirectorLaneLedger(1500, { false }) {}
        val shot = DirectorShot(DirectorView.PREDICTOR, listOf("51"), prediction.utc)
        ledger.observe(1, local, 0, events, emptySet())
        ledger.request(shot, "51", 1)
        ledger.retryAbandoned(2, local, emptySet(), 2)
        ledger.retryAbandoned(1, local, setOf("51"), 3)
        assertTrue(ledger.pending(shot, "51"))
        ledger.transfer(1, "51", "offer", "WAITING", 4)
        ledger.retryAbandoned(1, local, emptySet(), 5)
        assertTrue(ledger.pending(shot, "51"))
        ledger.transfer(1, "51", "offer", "RETURNED", 6)
        ledger.retryAbandoned(1, local, emptySet(), 7)
        assertFalse(ledger.pending(shot, "51"))
        ledger.request(shot, "51", 8)
        ledger.retryAbandoned(1, local, emptySet(), 9)
        assertTrue(ledger.pending(shot, "51"))
        ledger.observe(1, local, 10, emptySet(), emptySet())
        assertFalse(ledger.pending(shot, "51"))
    }

    @Test fun onlyTheFirstFailedCurrentReadCanReopenARequestedLaneEarly() {
        val ledger = DirectorLaneLedger(1500, { false }) {}
        val shot = DirectorShot(DirectorView.PREDICTOR, listOf("51"), 1796564143194L)
        ledger.observe(1, local, 0, events, emptySet())
        ledger.request(shot, "51", 1)
        ledger.transfer(1, "51", "active", "WAITING", 2)
        ledger.transfer(1, "51", "old", "FAILED", 3)
        assertTrue(ledger.pending(shot, "51"))
        ledger.transfer(1, "51", "active", "FAILED", 4)
        assertFalse(ledger.pending(shot, "51"))
        ledger.request(shot, "51", 5)
        ledger.transfer(1, "51", "retry", "WAITING", 6)
        ledger.transfer(1, "51", "retry", "TIMEOUT", 7)
        assertTrue(ledger.pending(shot, "51"))
        ledger.observe(1, local, 1505, events, emptySet())
        assertFalse(ledger.pending(shot, "51"))
    }

    @Test fun draftTileDoesNotDiscardTheExactReadJoinedAtApply() {
        for (logging in listOf(false,true)) {
            val ledger = DirectorLaneLedger(1500,{ logging }) {}
            ledger.observe(1,local,0,setOf(pit),emptySet())
            ledger.transfer(1,"16","old","WAITING",1957)
            ledger.transfer(1,"16","old","RETURNED",3361)
            ledger.observe(1,local,6207,events,emptySet())
            ledger.transfer(1,"16","pit","WAITING",13345)
            ledger.transfer(1,"16","pit","GRANTED",13345)
            if (logging) ledger.bind(1,setOf("16"),27,13354)
            ledger.transfer(1,"16","pit","JOINED",13355)
            ledger.observe(1,local,13444,events,emptySet())
            assertTrue(ledger.publishing("16","pit"))
            assertFalse(ledger.publishing("16","old"))
            assertFalse(ledger.publishing("51","pit"))
            ledger.transfer(1,"51","next","WAITING",13445)
            ledger.observe(1,local,13448,events,setOf("16"))
            assertFalse(ledger.publishing("16","pit"))
            assertTrue(ledger.publishing("51","next"))
            ledger.observe(1,local,13450,events,emptySet())
            assertFalse(ledger.publishing("16","pit"))
            ledger.observe(1,local,13451,setOf(pit),emptySet())
            assertFalse(ledger.publishing("51","next"))
        }
    }

    @Test fun workerLifetimeIsBoundedByTheInitialTransferAndPlaybackOwner() {
        for (route in CameraOutput.Route.entries) for (secure in listOf(true,false)) for (live in listOf(true,false)) {
            val output = CameraOutput(route,secure,live,route !in setOf(CameraOutput.Route.PHONE,CameraOutput.Route.TV))
            val ledger = DirectorLaneLedger(1500,{ false }) {}
            ledger.observe(1,output,1,events,emptySet())
            ledger.transfer(1,"51","next","WAITING",2)
            ledger.transfer(1,"51","next","JOINED",2000)
            ledger.observe(1,output,2+PickerWarmSelectionPolicy.PICKER_BUDGET_MS,events,emptySet())
            assertFalse(ledger.publishing("51","next"))
            ledger.transfer(1,"51","fresh","WAITING",3000)
            ledger.observe(2,output,3100,events,emptySet())
            assertFalse(ledger.publishing("51","fresh"))
            ledger.transfer(2,"51","new","WAITING",3200)
            ledger.observe(2,output.copy(live=!live),3300,events,emptySet())
            assertFalse(ledger.publishing("51","new"))
        }
    }

    @Test fun completedOrAbandonedWorkCannotRetainAnotherTransfer() {
        for (terminal in listOf("RETURNED","RESIDENT","FAILED","TIMEOUT","CANCELLED")) {
            val ledger = DirectorLaneLedger(1500,{ false }) {}
            ledger.observe(1,local,0,events,emptySet())
            ledger.transfer(1,"51","first","WAITING",1)
            ledger.transfer(1,"51","second","WAITING",2)
            ledger.transfer(1,"51","first","FAILED",3)
            assertTrue(ledger.publishing("51","second",3))
            ledger.transfer(1,"51","second",terminal,4)
            assertFalse(ledger.publishing("51","second",4))
        }
    }
}
