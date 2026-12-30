package app.grandvisor

import app.grandvisor.tiled.ArchiveStartupClock
import org.junit.Assert.*
import org.junit.Test

class CameraDecisionTest {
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
