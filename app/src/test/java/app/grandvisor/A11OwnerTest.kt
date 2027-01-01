package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A11OwnerTest {
    @Test fun silentObservationPreservesDetectionAndRejectsAmbiguousTiming() {
        val coverage = DirectorEventCoverage()
        val key = DirectorEventCoverage.Key(DirectorView.PIT_STOPS, 100, listOf("44"))
        val output = CameraOutput(CameraOutput.Route.PHONE, false, false, false)
        fun sample(at: Long, vararg keys: DirectorEventCoverage.Key) =
            coverage.sample(1, output, at, keys.toSet(), emptySet()) {}
        val now = System.nanoTime() + 30_000_000_000L
        fun waitMs() = coverage.waitMillis(1, output, "PIT_STOPS", setOf("44"), now)
        sample(100, key)
        val original = requireNotNull(waitMs())
        sample(200, key)
        assertEquals(original, requireNotNull(waitMs()), 0.0)
        sample(300, key, key.copy(utc = 300))
        assertNull(waitMs())
        sample(400, key)
        assertEquals(original, requireNotNull(waitMs()), 0.0)
        sample(500)
        assertNull(waitMs())
    }

    @Test fun predictorCoverageNeverCreditsTheDefenderBeforeThePassOrAnotherRoute() {
        for (route in CameraOutput.Route.values()) for (secure in listOf(true,false)) for (live in listOf(true,false)) {
            val receiver = route in setOf(CameraOutput.Route.GOOGLE,CameraOutput.Route.GRANDVISOR)
            val output = CameraOutput(route,secure,live,receiver)
            val coverage = DirectorEventCoverage()
            val results = mutableListOf<DirectorEventCoverage.Result>()
            val chaser = DirectorEventCoverage.Key(DirectorView.PREDICTOR,100,listOf("16"))
            val after = DirectorEventCoverage.Key(DirectorView.PREDICTOR,500,listOf("4"))
            coverage.sample(3,output,100,setOf(chaser),setOf("4"),results::add)
            coverage.sample(3,output,300,setOf(chaser),setOf("16"),results::add)
            coverage.sample(3,output,500,setOf(chaser,after),setOf("16"),results::add)
            coverage.sample(3,output,600,setOf(chaser,after),setOf("16","4"),results::add)
            coverage.sample(3,output.copy(live=!live),800,emptySet(),emptySet(),results::add)
            assertEquals(300L,results.single { it.key==chaser }.first)
            assertEquals(600L,results.single { it.key==after }.first)
            assertTrue(results.all { it.reason=="DISCONTINUITY" })
        }
    }

    @Test fun registeredReceiverTracksEachPredictorLaneAndResetsOnLoadReplacement() {
        val connection = Any()
        val output = CameraOutput(CameraOutput.Route.GOOGLE,false,false,true)
        val replay = DirectorEventCoverage.ReceiverOwner(connection,"load-a")
        val replacement = DirectorEventCoverage.ReceiverOwner(connection,"load-b")
        val coverage = DirectorEventCoverage()
        val event = DirectorEventCoverage.Key(DirectorView.PREDICTOR,100,listOf("16","4"))
        val ended = mutableListOf<DirectorEventCoverage.Result>()
        val draw = DirectorEventCoverage.Evidence.RECEIVER_DRAW
        coverage.sampleOwned(3,output,100,setOf(event),emptySet(),draw,replay,report = ended::add)
        coverage.sampleOwned(3,output,250,setOf(event),setOf("16"),draw,replay,report = ended::add)
        coverage.sampleOwned(3,output,380,setOf(event),setOf("16","4"),draw,replay,report = ended::add)
        coverage.sampleOwned(3,output,450,setOf(event),setOf("4"),draw,replacement,report = ended::add)
        coverage.sampleOwned(3,output,600,emptySet(),emptySet(),draw,replacement,report = ended::add)
        assertEquals(mapOf("16" to 250L, "4" to 380L), ended[0].firstByDriver)
        assertEquals(380L, ended[0].first)
        assertEquals("DISCONTINUITY", ended[0].reason)
        assertEquals(mapOf("4" to 450L), ended[1].firstByDriver)
        assertNull(ended[1].first)
        assertTrue(ended.all { it.evidence == draw })
    }

    @Test fun compositeAndUnclaimedReceiverObservationsNeverCreditCameraLanes() {
        val coverage = DirectorEventCoverage()
        val output = CameraOutput(CameraOutput.Route.GRANDVISOR,true,true,true)
        val event = DirectorEventCoverage.Key(DirectorView.PREDICTOR,100,listOf("16"))
        for (scope in listOf(DirectorEventCoverage.Evidence.OBSERVE_ONLY, DirectorEventCoverage.Evidence.RECEIVER_DRAW)) {
            coverage.sampleOwned(1,output,100,setOf(event),setOf("16"),scope,null) {}
            coverage.sampleOwned(1,output,200,emptySet(),emptySet(),scope,null) {
                assertTrue(it.firstByDriver.isEmpty())
                assertNull(it.first)
            }
        }
    }

    @Test fun independentRetriesAcrossAllOwners() {
        for (route in CameraOutput.Route.values()) for (secure in listOf(true,false)) for (live in listOf(true,false)) {
            val output = CameraOutput(route, secure, live, route in listOf(CameraOutput.Route.GRANDVISOR,CameraOutput.Route.GOOGLE))
            val logs = mutableListOf<String>()
            val ledger = DirectorLaneLedger(1500, { true }) { logs.add(it) }
            val shot = DirectorShot(DirectorView.OVERTAKES,listOf("1","2"),500)
            val events = setOf(DirectorEventCoverage.Key(shot.view,shot.utc,shot.drivers))
            ledger.observe(1,output,10,events,emptySet())
            ledger.request(shot,"1",20)
            ledger.request(shot,"2",30)
            ledger.observe(1,output,1529,events,setOf("1"))
            assertFalse(ledger.pending(shot,"1"))
            assertTrue(ledger.pending(shot.copy(detail="new rank"),"2"))
            ledger.observe(1,output,1530,events,setOf("1"))
            assertFalse(ledger.pending(shot,"2"))
            ledger.request(shot,"2",1531)
            assertTrue(logs.last().contains("attempt=2 elapsedMs=1521"))
            ledger.observe(2,output,1532,events,emptySet())
            assertEquals(0,ledger.size)
            ledger.request(shot,"1",1533)
            ledger.observe(2,output.copy(live=!live),1534,events,emptySet())
            assertEquals(0,ledger.size)
            ledger.observe(2,output,1535, emptySet(), emptySet())
            ledger.request(shot,"2",1536)
            assertEquals(0,ledger.size)
        }
    }

    @Test fun staleTransfersAndOldMotionCannotCompleteALaterRequest() {
        val logs = mutableListOf<String>()
        val ledger = DirectorLaneLedger(1500, { true }) { logs.add(it) }
        val output = CameraOutput(CameraOutput.Route.TV,false,false,false)
        val event = DirectorEventCoverage.Key(DirectorView.PIT_STOPS,1,listOf("44"))
        ledger.observe(1,output,10,setOf(event),emptySet())
        ledger.transfer(1,"44","old","WAITING",11)
        ledger.transfer(1,"44","current","WAITING",12)
        ledger.transfer(1,"44","old","FAILED",13)
        assertFalse(logs.any { it.contains("FAILED") })
        ledger.bind(1,setOf("44"),5,14)
        ledger.bind(1,setOf("44"),6,15)
        ledger.motion(1,output,5,"44",16)
        ledger.motion(1,output.copy(live=true),6,"44",17)
        ledger.motion(1,output,6,"2",18)
        assertFalse(logs.any { it.contains("MOVING") })
        ledger.motion(1,output,6,"44",19)
        ledger.motion(1,output,6,"44",20)
        assertEquals(1,logs.count { it.contains("MOVING") })
    }

    @Test fun transportWrappersCorrelateWithoutMessagesOrUrls() {
        val cause = java.net.SocketTimeoutException("secret=https://example.invalid/private")
        val first = CameraFailureEvidence.describe(java.io.IOException("token",cause))
        val second = CameraFailureEvidence.describe(cause)
        assertEquals(first,second)
        assertFalse(first.contains("secret") || first.contains("token") || first.contains("private"))
        assertNotEquals(first,CameraFailureEvidence.describe(java.net.SocketTimeoutException()))
    }

    @Test fun snapshotsRequireSameClockSourceModeAndRevision() {
        val slot = SharedTimingSamples.Latest<Int>()
        var count = 0
        val source = mutableListOf<Int>()
        fun read(epoch: Long=1, utc: Long=2, mode: Int=0, revision: Long=1, owner: Any=source) =
            slot.read(epoch,utc,mode,revision,owner) { ++count }
        assertEquals(1,read())
        assertEquals(1,read())
        assertEquals(2,read(epoch=2))
        assertEquals(3,read(epoch=2,utc=3))
        assertEquals(4,read(epoch=2,utc=3,mode=1))
        assertEquals(5,read(epoch=2,utc=3,mode=1,revision=2))
        assertEquals(6,read(2,3,1,2,mutableListOf<Int>()))
    }
}
