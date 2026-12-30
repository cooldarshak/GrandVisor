package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OvertakeLiveHistoryTest {
    private fun delta(s:String)=JSONObject("""{"Lines":{"1":$s}}""")
    @Test fun pitAndStopWakeOnlyOnTransitionsAfterOpening() {
        val history = OvertakeLiveHistory()
        history.accept(delta("""{"InPit":false}"""),1000,true,true)
        assertEquals(0L,history.incidentRevision)
        history.accept(delta("""{"InPit":true}"""),1010,false,true)
        history.accept(delta("""{"InPit":true}"""),1020,false,true)
        assertEquals(1L,history.incidentRevision)
        history.accept(delta("""{"PitOut":true}"""),1030,false,true)
        assertEquals(2L,history.incidentRevision)
        assertEquals(true,OvertakeLiveHistory.at(history.snapshot()["1"],1025)?.inPit)
    }
    @Test fun classificationWakeAndUnchangedDriverPublication(){
        val h=OvertakeLiveHistory()
        assertFalse(h.accept(JSONObject("""{"Lines":{"1":{"Position":"4"},"2":{"Position":"3"}}}"""),1000,true,true))
        val first=h.snapshot()
        assertFalse(h.accept(delta("""{"Position":"4"}"""),1100,false,true))
        val second=h.snapshot()
        assertSame(first["2"],second["2"])
        assertNotSame(first["1"],second["1"])
        assertTrue(h.accept(delta("""{"Position":"2"}"""),1200,false,true))
        assertFalse(h.accept(delta("""{"Position":"1"}"""),1300,true,true))
        assertEquals(4,first["1"]!!.last().rank)
    }

    @Test fun configuredGapCrossingWakesOnceAndPrimaryWinsTheSameUtc() {
        val h = OvertakeLiveHistory().apply { thresholdMs = 450 }
        assertFalse(h.accept(delta("""{"TimeDiffToPositionAhead":"+0.800"}"""),1000,true,true))
        assertTrue(h.accept(delta("""{"TimeDiffToPositionAhead":"+0.400"}"""),1200,false,true))
        assertFalse(h.accept(delta("""{"TimeDiffToPositionAhead":"+0.900"}"""),1200,false,false))
        assertEquals(400, h.snapshot()["1"]?.last()?.gap)
        assertFalse(h.accept(delta("""{"TimeDiffToPositionAhead":"+0.300"}"""),1300,false,true))
        assertTrue(h.accept(delta("""{"TimeDiffToPositionAhead":"+0.900"}"""),1400,false,true))
    }
    @Test fun rawGapTimestampDoesNotMoveOnUnrelatedUpdate(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"Position":"4","NumberOfLaps":5,"InPit":false,"IntervalToPositionAhead":{"Value":"+0.200"}}"""),1000,false,true)
        h.accept(delta("""{"Position":"3","NumberOfLaps":5}"""),1300,false,true)
        val row=OvertakeLiveHistory.at(h.snapshot()["1"],1300)!!
        assertEquals(200,row.gap)
        assertEquals(1000L,row.gapUtc)
        assertEquals(3,row.rank)
        assertEquals(6,row.lap)
        h.accept(delta("""{"IntervalToPositionAhead":{"Value":"+0.200"}}"""),1400,false,true)
        assertEquals(1400L,OvertakeLiveHistory.at(h.snapshot()["1"],1400)!!.gapUtc)
    }
    @Test fun openingAndInvalidIntervalsAreNotFreshNumericGaps(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"IntervalToPositionAhead":{"Value":"+0.100"}}"""),1000,true,true)
        assertNull(OvertakeLiveHistory.at(h.snapshot()["1"],1000)!!.gapUtc)
        h.accept(delta("""{"IntervalToPositionAhead":{"Value":"+1 LAP"}}"""),1200,false,true)
        assertNull(OvertakeLiveHistory.at(h.snapshot()["1"],1200)!!.gap)
    }
    @Test fun lifecycleAndOutOfOrder(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"Position":"4","InPit":true,"NumberOfLaps":5}"""),1000,false,true)
        h.accept(delta("""{"PitOut":true}"""),1300,false,true)
        h.accept(delta("""{"InPit":true,"Position":"5"}"""),1200,false,true)
        val row=OvertakeLiveHistory.at(h.snapshot()["1"],1300)!!
        assertEquals(false,row.inPit)
        assertEquals(1300L,row.pitChangedUtc)
        assertEquals(4,row.rank)
    }
    @Test fun boundedImmutablePublications(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"Position":"4"}"""),1000,false,true)
        val first=h.snapshot()
        repeat(1000){h.accept(delta("""{"Position":"4"}"""),1100L+100L*it,false,true)}
        assertEquals(1,first["1"]!!.size)
        assertTrue(h.snapshot()["1"]!!.size<=OvertakeLiveHistory.MAX_ROWS)
        h.clear();assertTrue(h.snapshot().isEmpty())
    }
    @Test fun finishLineCounterSkew(){
        val d=OvertakeDistance()
        assertEquals(5.95,d.at("1",1000,6,.95)!!,0.00001)
        assertEquals(6.01,d.at("1",1200,6,.01)!!,0.00001)
        assertEquals(6.03,d.at("1",1400,7,.03)!!,0.00001)
        assertNull(d.at("1",1500,9,.4))
        assertNull(d.at("2",1000,5,.99))
    }
    @Test fun sameTimestampSupplementFillsMissingGapButNotLifecycle(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"Position":"4","InPit":true,"NumberOfLaps":5}"""),1000,false,true)
        h.accept(delta("""{"InPit":false,"NumberOfLaps":6,"TimeDiffToPositionAhead":"+0.200"}"""),1000,false,false)
        val row=OvertakeLiveHistory.at(h.snapshot()["1"],1000)!!
        assertEquals(true,row.inPit)
        assertEquals(6,row.lap)
        assertEquals(200,row.gap)
        assertEquals(1000L,row.gapUtc)
    }
    @Test fun reconnectInvalidatesRetainedGapEvenIfSnapshotOmitsIt(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"IntervalToPositionAhead":{"Value":"+0.200"}}"""),1000,false,true)
        h.accept(delta("""{"Position":"4"}"""),1200,true,true)
        val row=OvertakeLiveHistory.at(h.snapshot()["1"],1200)!!
        assertNull(row.gapUtc)
        assertEquals(1200L,row.subscriptionUtc)
    }
    @Test fun supplementalRankCannotOverwritePrimaryAtSameTimestamp(){
        val h=OvertakeLiveHistory()
        h.accept(delta("""{"Position":"4"}"""),1000,false,true)
        h.accept(delta("""{"Position":"5","TimeDiffToPositionAhead":"+0.100"}"""),1000,false,false)
        assertEquals(4,OvertakeLiveHistory.at(h.snapshot()["1"],1000)!!.rank)
        assertEquals(100,OvertakeLiveHistory.at(h.snapshot()["1"],1000)!!.gap)
        h.accept(delta("""{"Position":"3"}"""),1200,false,false)
        assertEquals(3,OvertakeLiveHistory.at(h.snapshot()["1"],1200)!!.rank)
        h.accept(delta("""{"Position":"2"}"""),1200,false,true)
        assertEquals(2,OvertakeLiveHistory.at(h.snapshot()["1"],1200)!!.rank)
    }
}
