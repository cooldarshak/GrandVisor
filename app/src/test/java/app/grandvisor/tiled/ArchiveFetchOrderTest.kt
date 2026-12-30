package app.grandvisor.tiled

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.*
import org.junit.Test
class ArchiveFetchOrderTest{
    @Test fun admissionComparisonSeparatesMissingEvidenceFromRefusal(){
        fun sample(reserve:Long=12000,read:Long?=300L,heat:Int=2,pressure:Boolean?=false,
                   programme:Int=0,workers:Int=1,speed:Float=1f,available:Long=400)=
            CameraAdmissionComparison.evaluate(reserve,speed,read,available,true,heat,pressure,programme,workers,1)
        for ((i,threshold) in listOf(4000L,6000L,8000L,9000L,12000L).withIndex()) {
            assertEquals((1L shl i)-1,sample(threshold-1).passedFloors)
            assertEquals((2L shl i)-1,sample(threshold).passedFloors)
        }
        assertEquals(1L,sample().verdict)
        assertEquals(1300L,sample(speed=2f).consumedMs)
        assertEquals(-1L,sample(read=null).verdict)
        assertEquals(-1L,sample(pressure=null).verdict)
        for (case in listOf(sample(heat=3),sample(pressure=true),sample(programme=1),
                sample(workers=0),sample(available=300),sample(reserve=1)))
            assertEquals(0L,case.verdict)
    }

    @Test fun unseenCameraNeedsThreeComparableRecentTransfersInThisNetwork() {
        val history=ArchiveOriginRunway()
        for (ms in listOf(100L,150L,125L)) history.observe("cdn","route",1000,ms,100)
        assertEquals(150L,history.estimate("cdn","route",800,100))
        assertEquals(225L,history.estimate("cdn","route",1500,100))
        assertNull(history.estimate("other","route",1000,100))
        assertNull(history.estimate("cdn","other",1000,100))
        assertNull(history.estimate("cdn","route",1000,99))
        assertNull(history.estimate("cdn","route",1000,12101))
        assertNull(history.estimate("cdn","route",2001,100))
        repeat(22) { history.observe("other","route",500,50,101) }
        assertNull(history.estimate("cdn","route",1000,102))
    }
    @Test fun measuredDeadlineUsesMissingLanesAndAvailableWorkers() {
        val forecast = ArchiveFetchOrder(3)
        val sizes = longArrayOf(900,300,250)
        val rates = intArrayOf(800,800,800)
        fun predict(local: Set<Int>, workers: Int) =
            forecast.upperForecastMs(sizes,rates,1_000_000L,local,workers)
        assertNull(predict(setOf(0),2))
        repeat(3) {
            forecast.observe(1,300,120)
            forecast.observe(2,250,100)
        }
        assertEquals(220L,predict(setOf(0),2))
        assertEquals(320L,predict(setOf(0),1))
        assertNull(predict(emptySet(),3))
        forecast.observe(2,250,250)
        assertEquals(350L,predict(setOf(0),2))
        assertEquals(0L,predict(setOf(0,1,2),2))
    }

    @Test fun fixedSingleLanePreservesOrderAndDoesNotStartWorkAfterCancellation() = runBlocking<Unit> {
        val unseen = listOf(2, 0, 1)
        assertEquals(listOf(4, 0, 2), mapArchiveFeedsBounded(unseen, concurrency = 1) { it * 2 })
        val started = mutableListOf<Int>()
        try {
            mapArchiveFeedsBounded(unseen, concurrency = 1) { index ->
                started += index
                if (index == 0) throw CancellationException("replacement superseded")
            }
            fail("Superseded work must not complete")
        } catch (_: CancellationException) {
            assertEquals(listOf(2, 0), started)
        }
    }

    @Test fun metadataObservationCannotFreezeOrChooseTheLiveWorkerLimit() {
        val shadow = ArchiveMetadataSchedulerShadow()
        val ordinary = ArchiveMetadataWorkers(8, 8, true, true, 12_000L, null)
        val observed = ArchiveMetadataWorkers(8, 8, true, true, 12_000L, shadow)
        fun expect(reserve: Long, competing: Int, workers: Int) {
            assertTrue(observed.dynamic && observed.adaptive)
            assertEquals(workers, ordinary.limit(reserve, competing))
            assertEquals(workers, observed.limit(reserve, competing))
            assertEquals(ArchiveMetadataSchedulerShadow.Observation.OFF, ordinary.observation)
        }
        expect(12_000L, 2, 4)
        expect(3_000L, 2, 1)
        assertEquals(ArchiveMetadataSchedulerShadow.Observation.UNOPENED, observed.observation)
        shadow.close()
        expect(6_000L, 1, 2)
        expect(12_000L, 2, 4)
        assertEquals(ArchiveMetadataSchedulerShadow.Observation.RETIRED, observed.observation)
        val fixed = ArchiveMetadataWorkers(8, 8, false, false, -1L, shadow)
        assertFalse(fixed.dynamic || fixed.adaptive)
        assertEquals(8, fixed.limit(-1L, 0))
    }

    @Test fun cancelledEditDrainsBlockedProducersWithoutStartingRemainingFeeds() = kotlinx.coroutines.runBlocking<Unit> {
        val started = mutableListOf<Int>()
        val drained = mutableListOf<Int>()
        val admitted = kotlinx.coroutines.CompletableDeferred<Unit>()
        kotlinx.coroutines.withTimeout(2500L) {
            val edit = launch {
                mapArchiveFeedsBounded((0..7).toList(),1,setOf(4),refreshLimit={2}) { i ->
                    started += i
                    if (started.size == 2) admitted.complete(Unit)
                    try { kotlinx.coroutines.awaitCancellation() } finally { drained += i }
                }
            }
            admitted.await()
            edit.cancelAndJoin()
            assertTrue(edit.isCancelled)
        }
        assertEquals(listOf(4,0),started)
        assertEquals(started.sorted(),drained.sorted())
    }


    @Test fun blockedFirstReadDoesNotHideFreedCapacity() = kotlinx.coroutines.runBlocking<Unit> {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val result = kotlinx.coroutines.withTimeout(2500L) {
            mapArchiveFeedsBounded((0..4).toList(),1,setOf(4),refreshLimit={3}) { i ->
                if(i==4) gate.await() else if(i==0) gate.complete(Unit)
                i
            }
        }
        assertEquals((0..4).toList(),result)
    }

    @Test fun rapidSupersessionReturnsMetadataLanesAfterOldReadsDrain() = kotlinx.coroutines.runBlocking<Unit> {
        val started = mutableListOf<Int>()
        val barrier = kotlinx.coroutines.CompletableDeferred<Unit>()
        val ordered = kotlinx.coroutines.withTimeout(2000L) {
            mapArchiveFeedsBounded((0..5).toList(),1,setOf(4,5),refreshLimit={ 4 }) { index ->
                started += index
                if (started.size == 5) barrier.complete(Unit)
                if (index != 4) barrier.await()
                index
            }
        }
        assertEquals(listOf(4,5), started.take(2))
        assertEquals((0..5).toList(),ordered)
        assertEquals(6,started.size)
    }

    @Test fun group206DispatchesTheFifthCameraBeforeItsRecordedCancellation() {
        // Build 22, microseconds after Apply. Replay the observed worker
        // occupancy, without assuming the cancelled request would succeed.
        val onset=3514234L
        val existing=longArrayOf(6117890L,5466670L)
        val fifthStarted=5473106L
        val cancel=6686738L
        val order=ArchiveFetchOrder(5).order(longArrayOf(500,200,100,300,80),
            IntArray(5),5760000L,setOf(1,2),setOf(4))
        val start=when(order.indexOf(4)) {
            0,1 -> onset
            2 -> existing.minOrNull()!!
            else -> existing.maxOrNull()!!
        }
        assertEquals(1958872L,fifthStarted-start)
        assertTrue(cancel-start>3000000L)
    }

    @Test fun build22ConstrainedMetadataWorkerStartsSelectedCameraFirstAndPreservesAtlasOrder() = kotlinx.coroutines.runBlocking<Unit> {
        val reads=mutableListOf<Int>()
        val labels=mapArchiveFeedsBounded((0..4).toList(),1,setOf(4)) {
            reads+=it
            "camera-$it"
        }
        assertEquals(listOf(4,0,1,2,3),reads)
        assertEquals((0..4).map { "camera-$it" },labels)
    }
    @Test fun mixedSwitchStartsMissingVideoBeforeCachedHeavyLanes() {
        val order=ArchiveFetchOrder(4)
        assertEquals(listOf(2,1,0,3),order.order(longArrayOf(400,40,60,90),IntArray(4),
            5_760_000L,setOf(0,3)))
    }

    @Test fun largestDeclaredSourcesStartFirst(){
        val order=ArchiveFetchOrder(5)
        assertEquals(listOf(4,2,0,1,3),order.order(longArrayOf(100,50,200,0,400),
            intArrayOf(0,0,0,0,0),1_000_000))
    }
    @Test fun actualSlowSourceOutranksLargerFastSource(){
        val order=ArchiveFetchOrder(2)
        order.observe(0,100,1000)
        order.observe(1,400,100)
        assertEquals(listOf(0,1),order.order(longArrayOf(100,400),intArrayOf(0,0),1000000))
    }

    @Test fun newFifthOnboardCannotQueueBehindFourExistingLanes() {
        assertEquals(listOf(4,0,3,1,2), ArchiveFetchOrder(5).order(
            longArrayOf(500,200,100,300,80),IntArray(5),5760000L,setOf(1,2),setOf(4)))
    }

    @Test fun uncachedRetainedLaneCompetesWithNewLanesWhenAddingSeveralFeeds() {
        val order = ArchiveFetchOrder(8)
        order.observe(3, 100, 500)
        order.observe(5, 100, 50)
        assertEquals(listOf(3, 4, 6, 7, 5, 0, 1, 2), order.order(
            longArrayOf(150, 100, 100, 100, 100, 100, 100, 100), IntArray(8),
            5_760_000L, local = setOf(0, 1, 2), incoming = setOf(4, 5, 6, 7)))
    }

}
