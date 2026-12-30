package app.grandvisor

import app.grandvisor.tiled.ArchiveStartupClock
import org.junit.Assert.*
import org.junit.Test

class CameraDecisionTest {
    @Test fun concurrentProgrammeReadNeverAdmitsASecondCameraWorker() {
        fun slots(reads:Int, reserve:Long=12000, constrained:Boolean=false, thermal:Int=2) =
            CameraDemand.foregroundLimit(3,reserve,reads,constrained,thermal)
        assertEquals(3,slots(0))
        assertEquals(1,slots(1))
        assertEquals(0,slots(2))
        assertEquals(0,slots(1,11999))
        assertEquals(0,slots(1,constrained=true))
        assertEquals(0,slots(1,thermal=3))
        assertEquals(0,CameraDemand.foregroundLimit(0,12000,1,false,1))
    }

    private val owner=CameraDecision()
    private val request=owner.run { begin(77,8,1_000_000L,2); requireNotNull(current(77,8)) }
    private val snapshot=request.snapshot(8,true,1,0,false)
    private val clock=ArchiveStartupClock(1000,1f,true,true,
        queuedCutsUs=listOf(2_000_000L,1_100_000L,1_800_000L,1_800_000L),
        queuedParentsUs=listOf(1_500_000L),reservedThroughUs=1_200_000L,
        rendererReadUs=1_450_000L,programmeBufferMs=10000)
    private fun reply(input:LongArray,out:LongArray):Int {
        longArrayOf(input[1],input[2],input[3],input[8],input[10],input[19],1_800_000L,64).copyInto(out)
        return 0
    }
    @Test fun liveProofExcludesReservedReadAndAdjacentParent() {
        repeat(2) {
            val plan=snapshot.plan(clock,1_000_000,2_000_000,1,false,60) { input,out ->
                assertArrayEquals(longArrayOf(1_800_000),input.drop(24).toLongArray())
                assertEquals(701_000_000L,input[8])
                assertEquals(410L,input[22])
                reply(input,out)
            }
            assertEquals(CameraDecision.Result(4,1_800_000,64),plan)
        }
    }
    @Test fun outOfOrderParentsAndCutsRetainEarliest28UniqueEntries() {
        val times=(0L..100L).map { 1_800_000L+it*1000 }
        val mixed=clock.copy(queuedParentsUs=times.reversed(),queuedCutsUs=times)
        val plan=snapshot.plan(mixed,0,2_000_000,1,true,0) { input,out ->
            assertArrayEquals(times.take(28).toLongArray(),input.drop(24).toLongArray())
            reply(input,out)
        }
        assertEquals(1_800_000L,plan?.entryUs)
    }

    @Test fun sharedQueueMatchesSortedUnionAcrossCapacityAndNativePlan() {
        // Fill the prefix with late parents. Earlier cuts have to displace
        // them even after the buffer is full. Include cross-queue duplicates.
        for (size in listOf(0,1,27,28,29,4096)) {
            val parents=List(size) { 1_900_000L-it }
            val cuts=List(size) { 1_800_000L+it%35 } + parents.take(5)
            val expected=(parents+cuts).distinct().sorted().take(28).toLongArray()
            val mixed=clock.copy(queuedParentsUs=parents,queuedCutsUs=cuts)
            assertArrayEquals(expected,cameraEntryTimes(mixed,1_000_000,2_000_000))
            assertArrayEquals(expected,cameraEntryTimes(
                mixed.copy(queuedParentsUs=cuts,queuedCutsUs=parents),1_000_000,2_000_000))
            val plan=snapshot.plan(mixed,1_000_000,2_000_000,1,true,0) { input,out ->
                assertArrayEquals(expected,input.copyOfRange(24,input.size))
                reply(input,out)
                out[6]=expected.firstOrNull() ?: -1L
                0
            }
            assertEquals(expected.firstOrNull() ?: -1L,requireNotNull(plan).entryUs)
        }
    }

    @Test fun sharedQueueHonoursHalfOpenIntervalReservationsAndStrictReadMargin() {
        val mixed=clock.copy(queuedParentsUs=listOf(1_510_000L,1_510_001L,1_510_002L),
            queuedCutsUs=listOf(1_510_003L,1_510_001L,1_510_000L))
        assertArrayEquals(longArrayOf(1_510_001L,1_510_002L),cameraEntryTimes(mixed,0,1_510_003L))
        assertArrayEquals(longArrayOf(1_510_002L),cameraEntryTimes(
            mixed.copy(reservedThroughUs=1_510_001L),0,1_510_003L))
        assertArrayEquals(longArrayOf(1_510_002L),cameraEntryTimes(mixed,1_510_002L,1_510_003L))
        assertTrue(cameraEntryTimes(mixed,1_510_002L,1_510_002L).isEmpty())
    }

    @Test fun earlyUnreadCutsCannotCrowdOutTheFirstReachableEntry() {
        val early=List(50) { 1_510_001L + it*1_000L }
        val mixed=clock.copy(queuedParentsUs=early,queuedCutsUs=listOf(1_800_000L,1_700_000L))
        val result=snapshot.plan(mixed,0,2_000_000,1,false,350) { input,out ->
            assertArrayEquals(longArrayOf(1_800_000L),input.copyOfRange(24,input.size))
            reply(input,out)
        }
        assertEquals(1_800_000L,result?.entryUs)
        assertTrue(cameraEntryTimes(mixed,0,2_000_000,400,2000).isEmpty())
        assertTrue(cameraEntryTimes(mixed.copy(positionMs=Long.MAX_VALUE),0,Long.MAX_VALUE,400,2000).isEmpty())
    }

    @Test fun shadowDeadlineUsesTheSameFirstChoiceAsProduction() {
        assertEquals(100L,CameraCoordinator.pickerSignal(100L,300L,400L))
        assertEquals(300L,CameraCoordinator.pickerSignal(350L,300L,400L))
        assertEquals(100L,CameraCoordinator.pickerSignal(100L,null,400L))
        assertNull(CameraCoordinator.pickerSignal(null,null,400L))
    }

    @Test fun staleReturnAndSeekAreRejectedWithoutReissuing() {
        assertNull(owner.current(77,9))
        assertNull(snapshot.plan(clock,0,2_000_000,1,true,0) { input,out ->
            owner.begin(77,8,2_000_000L,3)
            reply(input,out)
        })
        assertNull(snapshot.plan(clock,0,2_000_000,1,true,0) { _,_ -> error("stale") })
    }
    @Test fun unauthorisedOrWrongEpochCannotEnter() {
        for (s in listOf(request.snapshot(9,true,1,0,false),request.snapshot(8,false,1,0,false)))
            assertNull(s.plan(clock,0,2_000_000,1,true,0) { _,_ -> error("unexpected call") })
    }
    @Test fun invalidResultOrLibraryAbsenceCannotSelectAnEntry() {
        assertNull(snapshot.plan(clock,0,2_000_000,1,false,0) { _,_ -> throw UnsatisfiedLinkError() })
        for (index in 0..6) assertNull(snapshot.plan(clock,0,2_000_000,1,false,0) { input,out ->
            reply(input,out)
            out[index]++
            0
        })
    }
}
