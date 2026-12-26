package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OvertakeEngineTest {
    @Test fun alertFiltersDoNotChangeDirectorCoverageOnTheSameRaceFrames() {
        val alerts = OvertakeOptions(confirmed = false, thresholdMs = 100,
            favouriteOnly = true, favourites = setOf("LEC"), sc = false, size = 145).detectionOptions()
        val alertEngine = OvertakeEngine(alerts)
        val director = OvertakeEngine(OvertakeOptions(confirmed = false))
        val before = frame(1000, 300)
        val crossing = frame(1100, 199)
        alertEngine.advance(before)
        director.advance(before)
        assertTrue(alertEngine.advance(crossing).isEmpty())
        assertEquals(DirectorReason.BATTLE, directorOvertakeMoments(director.advance(crossing)).single().reason)
        assertEquals(OvertakeOptions().size, alerts.size)
    }
    @Test fun indexedWindowPreservesDuplicateBoundariesAndSourceReplacement() {
        val index = OvertakeEventWindow<Long> { it }
        val source = listOf(0L, 10L, 10L, 20L, 40L, Long.MAX_VALUE)
        val selected = index.at(source, 15L, 5L)
        assertEquals(listOf(10L, 10L, 20L), selected)
        assertSame(selected, index.at(source, 15L, 5L))
        assertEquals(listOf(0L, 10L, 10L), index.at(source, 5L, 5L))
        assertEquals(listOf(Long.MAX_VALUE), index.at(source, Long.MAX_VALUE, 5L))
        assertEquals(listOf(20L, 10L, 10L), index.at(listOf(20L, 10L, 10L, 0L), 15L, 5L))
        assertEquals(emptyList<Long>(), index.at(emptyList(), 15L, 5L))
        assertEquals(listOf(10L, 10L, 20L), selected)
    }

    private fun car(id:String,rank:Int,d:Double,t:Long,gap:Int?=null,active:Boolean=true)=OvertakeCar(id,rank,d,gap,t,active)
    private fun frame(t:Long,gap:Int,a:Double=4.101,b:Double=4.105,c:OvertakeCondition=OvertakeCondition.CLEAR,active:Boolean=true)=
        OvertakeFrame(t,listOf(car("VER",4,a,t,gap,active),car("HAM",3,b,t)),c)
    @Test fun threshold(){
        assertEquals(200,OvertakeGap.setting("0.200"));assertEquals(200,OvertakeGap.setting("0,200"))
        assertEquals(199,OvertakeGap.feed("+0.199"));assertEquals(201,OvertakeGap.feed("0.201"))
        listOf("0","-1","0.2001","NaN","5.001","1e-3").forEach{assertNull(OvertakeGap.setting(it))}
        listOf("+1 LAP","PIT","","NaN").forEach{assertNull(OvertakeGap.feed(it))}
    }
    @Test fun boundaryRearm(){
        val e=OvertakeEngine(OvertakeOptions())
        assertTrue(e.advance(frame(1000,300)).isEmpty());assertTrue(e.advance(frame(1100,201)).isEmpty())
        assertEquals(OvertakeKind.PREDICTION,e.advance(frame(1200,200)).single().kind)
        assertTrue(e.advance(frame(1300,199)).isEmpty())
        e.advance(frame(1400,260));e.advance(frame(2400,260))
        assertEquals(OvertakeKind.PREDICTION,e.advance(frame(2500,199)).single().kind)
    }
    @Test fun suppressBackmarkersPitAndInitial(){
        val e=OvertakeEngine(OvertakeOptions())
        assertTrue(e.advance(frame(1000,199)).isEmpty());assertTrue(e.advance(frame(1100,199)).isEmpty())
        e.reset();e.advance(frame(1200,300))
        assertTrue(e.advance(frame(1300,199,a=3.101)).isEmpty())
        assertTrue(e.advance(frame(1400,199,active=false)).isEmpty())
        assertTrue(e.advance(frame(1500,199,c=OvertakeCondition.RED)).isEmpty())
    }
    @Test fun flags(){
        for(c in listOf(OvertakeCondition.SC,OvertakeCondition.VSC)){
            val e=OvertakeEngine(OvertakeOptions());e.advance(frame(1000,300,c=c))
            assertEquals(OvertakeKind.PREDICTION,e.advance(frame(1100,199,c=c)).single().kind)
            val off=OvertakeEngine(OvertakeOptions(sc=false,vsc=false));off.advance(frame(1000,300,c=c))
            assertTrue(off.advance(frame(1100,199,c=c)).isEmpty())
        }
    }
    @Test fun duplicatePredictionRankRemainsAmbiguousAfterThirdCar(){
        val e=OvertakeEngine(OvertakeOptions(confirmed=false))
        e.advance(frame(1000,300))
        val ambiguous=OvertakeFrame(1100,listOf(car("VER",4,4.101,1100,199),
            car("HAM",3,4.105,1100),car("LEC",3,4.106,1100),car("RUS",3,4.107,1100)),
            OvertakeCondition.CLEAR)
        assertTrue(e.advance(ambiguous).isEmpty())
    }
    @Test fun confirmedRequiresPhysicalOrder(){
        val e=OvertakeEngine(OvertakeOptions(predictor=false))
        e.advance(frame(1000,300));e.advance(frame(1100,199))
        val swap=OvertakeFrame(1200,listOf(car("VER",3,4.107,1200),car("HAM",4,4.105,1200)),
            OvertakeCondition.CLEAR,listOf(OvertakeHint("VER",1200,1)))
        val v=e.advance(swap).single()
        assertEquals(OvertakeKind.CONFIRMED,v.kind);assertEquals("HAM",v.opponent)
        assertEquals(4,v.fromRank);assertEquals(3,v.toRank);assertTrue(v.provider)
        assertTrue(e.advance(swap.copy(utc=1300)).isEmpty())
        val other=OvertakeEngine(OvertakeOptions(predictor=false));other.advance(frame(1000,300))
        assertTrue(other.advance(swap.copy(cars=listOf(car("VER",3,4.101,1200),car("HAM",4,4.105,1200)))).isEmpty())
    }
    @Test fun favouritesSeek(){
        val e=OvertakeEngine(OvertakeOptions(favouriteOnly=true,favourites=setOf("LEC")))
        e.advance(frame(1000,300));assertTrue(e.advance(frame(1100,199)).isEmpty())
        val x=OvertakeEngine(OvertakeOptions());x.advance(frame(1000,300))
        assertTrue(x.advance(frame(5000,199)).isEmpty())
    }
    @Test fun queueIndependentLifetimes(){
        val q=OvertakeQueue(2)
        fun event(id:String,t:Long,k:OvertakeKind=OvertakeKind.PREDICTION)=OvertakeEvent(k,id,"HAM",t)
        q.offer(listOf(event("VER",1000)));val first=q.advance(1000,0).single()
        q.offer(listOf(event("LEC",1300),event("ALO",1300,OvertakeKind.CONFIRMED)))
        val pair=q.advance(1300,300);assertEquals(first,pair.first());assertEquals("ALO",pair[1].event.driver)
        assertEquals(listOf("ALO","LEC"),q.advance(2000,1000).map{it.event.driver})
        assertEquals(listOf("LEC"),q.advance(2300,1300).map{it.event.driver})
        assertTrue(q.advance(3000,2000).isEmpty())
    }

    @Test fun rankBeforePhysicalAndDuplicateRanks(){
        val e=OvertakeEngine(OvertakeOptions(predictor=false))
        e.advance(frame(1000,300))
        assertTrue(e.advance(OvertakeFrame(1100,listOf(car("VER",3,4.102,1100),car("HAM",3,4.105,1100)),OvertakeCondition.CLEAR)).isEmpty())
        assertTrue(e.advance(OvertakeFrame(1200,listOf(car("VER",3,4.103,1200),car("HAM",4,4.105,1200)),OvertakeCondition.CLEAR)).isEmpty())
        val events=e.advance(OvertakeFrame(1300,listOf(car("VER",3,4.107,1300),car("HAM",4,4.105,1300)),OvertakeCondition.CLEAR))
        assertEquals("VER",events.single().driver)
        assertEquals("HAM",events.single().opponent)
    }
    @Test fun physicalBeforeRank(){
        val e=OvertakeEngine(OvertakeOptions(predictor=false))
        e.advance(frame(1000,300))
        assertTrue(e.advance(frame(1100,199,a=4.107)).isEmpty())
        val v=e.advance(OvertakeFrame(1200,listOf(car("VER",3,4.109,1200),car("HAM",4,4.105,1200)),OvertakeCondition.CLEAR)).single()
        assertEquals(OvertakeKind.CONFIRMED,v.kind)
    }
    @Test fun freshPositionOnlyCannotTriggerStaleGap(){
        val e=OvertakeEngine(OvertakeOptions())
        e.advance(frame(1000,300))
        val stale=frame(1100,199).copy(cars=listOf(car("VER",4,4.101,1000,199),car("HAM",3,4.105,1100)))
        assertTrue(e.advance(stale).isEmpty())
    }
    @Test fun threeSimultaneousPredictions(){
        val e=OvertakeEngine(OvertakeOptions())
        fun input(t:Long,gap:Int)=OvertakeFrame(t,listOf(
            car("HAM",1,5.20,t),car("VER",2,5.196,t,gap),
            car("RUS",3,5.10,t),car("LEC",4,5.096,t,gap),
            car("SAI",5,5.00,t),car("ALO",6,4.996,t,gap)),OvertakeCondition.CLEAR)
        e.advance(input(1000,300))
        val events=e.advance(input(1100,199))
        assertEquals(3,events.size)
        val queue=OvertakeQueue(3);queue.offer(events)
        assertEquals(3,queue.advance(1100,0).size)
        assertTrue(queue.advance(2100,1000).isEmpty())
    }

    @Test fun gapFreshnessAndReconnectBaseline(){
        val e=OvertakeEngine(OvertakeOptions())
        e.advance(frame(1000,300))
        val stale=frame(1100,199).copy(cars=listOf(car("VER",4,4.101,1100,199).copy(gapUtc=1000),car("HAM",3,4.105,1100)))
        assertTrue(e.advance(stale).isEmpty())
        val fresh=frame(1200,199)
        assertEquals(OvertakeKind.PREDICTION,e.advance(fresh).single().kind)
        e.reset()
        val opening=frame(2000,199).copy(cars=listOf(car("VER",4,4.101,2000,199).copy(gapUtc=null),car("HAM",3,4.105,2000)))
        assertTrue(e.advance(opening).isEmpty())
        assertTrue(e.advance(frame(2100,199)).isEmpty())
    }
    @Test fun missingSampleDoesNotRearm(){
        val e=OvertakeEngine(OvertakeOptions())
        e.advance(frame(1000,300))
        assertEquals(1,e.advance(frame(1100,199)).size)
        assertTrue(e.advance(frame(1200,199).copy(cars=emptyList())).isEmpty())
        assertTrue(e.advance(frame(1300,199)).isEmpty())
    }
    @Test fun queuedPredictionRespectsConfiguredThreshold(){
        val event=OvertakeEvent(OvertakeKind.PREDICTION,"VER","HAM",1000,gap=10)
        assertTrue(overtakeStillBattling(event,frame(1100,190),200))
        assertFalse(overtakeStillBattling(event,frame(1100,201),200))
        val queue=OvertakeQueue(1,300)
        queue.offer(listOf(event))
        assertEquals(1,queue.advance(1100,0,frame(1100,250)).size)
    }
    @Test fun reconnectCannotConfirmSnapshotRankSwap(){
        val e=OvertakeEngine(OvertakeOptions(predictor=false))
        e.advance(frame(1000,300).copy(subscriptionUtc=500))
        val swap=OvertakeFrame(1100,listOf(car("VER",3,4.107,1100),car("HAM",4,4.105,1100)),
            OvertakeCondition.CLEAR,subscriptionUtc=1100)
        assertTrue(e.advance(swap).isEmpty())
        assertTrue(e.advance(swap.copy(utc=1200)).isEmpty())
    }
    @Test fun selectablePopupDurationsPreserveIndependentExpiry(){
        assertEquals(1000,OvertakeOptions().durationMs)
        assertEquals(2500,OvertakeDuration.normalize(2500))
        assertEquals(1000,OvertakeDuration.normalize(2550))
        assertEquals(21,OvertakeDuration.choices.size)
        assertEquals(1200,OvertakeDuration.fromSlider(12f))
        assertEquals(1300,OvertakeDuration.fromSlider(13f))
        assertEquals(2400,OvertakeDuration.fromSlider(24f))
        assertEquals(3000,OvertakeDuration.fromSlider(40f))
        assertEquals(1000,OvertakeDuration.fromSlider(Float.NaN))
        assertEquals("2.4 sec",OvertakeDuration.label(2400))
        for(ms in OvertakeDuration.choices){
            assertEquals(ms,OvertakeDuration.ENTER+OvertakeDuration.hold(ms)+OvertakeDuration.EXIT)
            val q=OvertakeQueue(2)
            val a=OvertakeEvent(OvertakeKind.PREDICTION,"VER","HAM",1000,gap=100)
            q.offer(listOf(a))
            val first=q.advance(1000,0,durationMs=ms).single()
            assertEquals(ms,first.durationMs)
            assertEquals(first,q.advance(1100,ms.toLong()-1,durationMs=1000).single())
            assertTrue(q.advance(1200,ms.toLong()).isEmpty())
        }
    }
    @Test fun delayedClassificationStillConfirmsPhysicalPass(){
        val e=OvertakeEngine(OvertakeOptions(predictor=false))
        e.advance(frame(1000,300))
        e.advance(frame(1100,100,a=4.107))
        for(utc in 1200L..6000L step 100L)e.advance(frame(utc,100,a=4.107+(utc-1100)*.000014,b=4.105+(utc-1100)*.000002))
        val events=e.advance(OvertakeFrame(6100,listOf(car("VER",3,4.177,6100),car("HAM",4,4.115,6100)),OvertakeCondition.CLEAR))
        assertEquals(1,events.size);assertEquals(1100L,events.single().physicalUtc)
    }
    @Test fun confirmedPreemptsPredictionEvenAtFullCapacity(){
        val q=OvertakeQueue(1)
        q.offer(listOf(OvertakeEvent(OvertakeKind.PREDICTION,"VER","HAM",1000,gap=100)))
        q.advance(1000,0,durationMs=3000)
        val pass=OvertakeEvent(OvertakeKind.CONFIRMED,"VER","HAM",1100,fromRank=4,toRank=3)
        q.offer(listOf(pass))
        assertEquals(pass,q.advance(1100,100,durationMs=3000).single().event)
    }
}
