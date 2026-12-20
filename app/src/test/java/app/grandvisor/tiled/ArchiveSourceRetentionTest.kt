package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchiveSourceRetentionTest {
    private fun key(n:Int) = FiniteArchiveMetadataReuse.FragmentKey(
        "source$n",0,1,"init",n*5_760_000L,5_760_000L,0)

    @Test fun build30ProgrammeAdmissionPreservesCompanionsBeforeSpentOnboards() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { 100L }
        val scope = cache.scope("ua","auth","ent")
        val ticket = scope.fragmentTicket()!!
        scope.playbackPosition(key(258).startUs - 100_000L)
        fun put(k:FiniteArchiveMetadataReuse.FragmentKey, programme:Boolean=false) =
            scope.rememberReplayFragment(k,byteArrayOf(1),30_000L,4L,ticket,"wifi",false,programme=programme)
        val companion = key(259)
        val broadcast = key(300).copy(startUs=companion.startUs)
        assertTrue(put(key(256)))
        assertTrue(put(key(257),true))
        assertTrue(put(key(258)))
        assertTrue(put(companion))
        assertTrue(put(broadcast,true))
        assertTrue(scope.hasFragments(listOf(key(257),key(258),companion,broadcast),4L,"wifi"))
        assertNull(scope.fragment(key(256),4L,"wifi"))
        cache.clear()
    }

    @Test fun recordedRewindTargetsSurviveClockSampleGapAndCommitOnDemand() {
        // #27 evicted both programme bodies while retaining later, promoted
        // groups. A committed seek runs on the prefetch thread after rebasing.
        for ((group,targetMs) in listOf(16 to 97_495L,448 to 2_581_988L)) {
            var now=0L
            val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
            val scope=cache.scope("ua","auth","ent")
            val ticket=scope.fragmentTicket()!!
            val target=targetMs*1000
            val before=target+10_000_000
            scope.playbackPosition(before)
            fun put(n:Int) = scope.rememberReplayFragment(key(n),byteArrayOf(n.toByte()),
                60_000L,3L,ticket,"wifi",false,programme=true)
            for (n in group..group+2) assertTrue(put(n))
            assertNotNull(scope.fragment(key(group+2),4,"wifi"))
            now=2_500L
            assertFalse(put(group+7))
            assertFalse(scope.canWarmDistant(1))
            val old=scope.previousPlaybackPositionUs()
            scope.playbackPosition(target)
            assertNull(scope.fragmentHit(key(group),3,"mobile",rewindFromUs=old))
            val hit=scope.fragmentHit(key(group),3,"wifi",rewindFromUs=old)!!
            assertEquals(group.toByte(),hit.bytes.single())
            assertTrue(scope.sourceStats().contains("rewindHits=1"))
            assertTrue(scope.sourceStats().contains("usefulBytes=0"))
            scope.consumedSources(arrayOf(hit.usage))
            scope.consumedSources(arrayOf(scope.fragmentHit(key(group),3,"wifi")!!.usage))
            assertTrue(scope.sourceStats().contains("storedBytes=3 usefulBytes=1 reusedBytes=2"))
            now+=8_001L
            assertNull(scope.previousPlaybackPositionUs())
            assertNotNull(scope.fragment(key(group),4,"wifi"))
            assertTrue(scope.canWarmDistant(1))
            scope.trimFragments()
            scope.consumedSources(arrayOf(hit.usage))
            assertTrue(scope.sourceStats().contains("storedBytes=0 usefulBytes=0 reusedBytes=0"))
            cache.clear()
        }
    }

    @Test fun previouslyFundedWideTierFollowsEditBrieflyAndNeverOverridesPressure() {
        var now=0L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=cache.scope("ua","auth","ent")
        val mib=1024L*1024
        fun budget(heap:Long=420,wide:Boolean=false)=scope.sourceBudget(2048*mib,heap*mib,true,wide)/mib
        assertEquals(32L,budget())
        assertEquals(64L,budget(wide=true))
        val bytes=ByteArray((7*mib).toInt())
        for (i in 1..5) assertTrue(scope.rememberReplayFragment(key(i),bytes,60_000L,64*mib,
            scope.fragmentTicket()!!,"wifi",false))
        now=7_990L
        assertEquals(64L,budget())
        assertEquals(8L,budget(heap=128))
        now=8_001L
        assertEquals(32L,budget())
        cache.clear()
        assertEquals(0L,budget())
    }

    @Test fun activeCameraAndUndoReservationsSurviveOpportunisticReadsButExpire() {
        var now=0L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=cache.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        fun put(i:Int) = scope.rememberReplayFragment(key(i),byteArrayOf(1),
            10_000L,3,ticket,"wifi",false)
        for (i in 0..2) assertTrue(put(i))
        assertEquals(1,scope.retainForUndo(listOf(key(0)),"wifi"))
        assertEquals(setOf(0),scope.prioritizeCamera(listOf(key(1)),3,"wifi"))
        assertNotNull(scope.fragment(key(2),3,"wifi"))
        assertTrue(put(3))
        assertNull(scope.fragment(key(2),3,"wifi"))
        assertTrue(scope.hasFragments(listOf(key(0),key(1)),3,"wifi"))
        now=2_501L
        assertTrue(put(4))
        assertNull(scope.fragment(key(1),3,"wifi"))
        assertNotNull(scope.fragment(key(0),3,"wifi"))
        cache.clear()
    }

    @Test fun composedRewindProofRequiresSameBackingAndDoesNotPinReplacement() {
        val cache=BoundedArchiveFragmentCache(maxEntries=1,maxBytes=4)
        cache.put(16,byteArrayOf(1))
        val identity=cache.identityAt(16)!!
        cache.readLease(16)!!.use { assertSame(identity.get(),it.storageIdentity) }
        cache.put(16,byteArrayOf(2))
        cache.readLease(16)!!.use { assertNotSame(identity.get(),it.storageIdentity) }
        cache.clear()
        assertEquals(0L,cache.leasedBytes)
    }
}
