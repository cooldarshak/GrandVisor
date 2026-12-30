package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchiveSourceRetentionTest {
    private fun key(n:Int) = FiniteArchiveMetadataReuse.FragmentKey(
        "source$n",0,1,"init",n*5_760_000L,5_760_000L,0)

    @Test fun build195MainOnlyCanReplaceRetiredOnboardsButNeverUndoOrSelectedCameras() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { 100L }
        val scope = cache.scope("ua","auth","ent")
        val ticket = scope.fragmentTicket()!!
        val main = (420..421).map(::key)
        val cameras = (0..5).map { key(421+it%2).copy(uri="driver$it") }
        val cap = (main.size+cameras.size).toLong()
        for (k in main+cameras) assertTrue(scope.rememberReplayFragment(k,byteArrayOf(1),
            30_000L,cap,ticket,"wifi",false,programme=k in main))
        scope.playbackPosition(key(421).startUs+500_000L)
        scope.noteCameraEdit()
        assertEquals(1,scope.retainForUndo(listOf(cameras[0]),"wifi"))
        assertEquals(setOf(0),scope.prioritizeCamera(listOf(cameras[1]),cap,"wifi"))
        val target = key(425).copy(length=4)
        fun store(proof: () -> Boolean) = scope.rememberReplayFragment(target,ByteArray(4),
            30_000L,cap,ticket,"wifi",false,programme=true,committedMainOnly=proof)
        assertFalse(store { false })
        var current=true
        assertFalse(store { current.also { current=false } })
        assertTrue(scope.hasFragments(main+cameras,cap,"wifi"))
        assertTrue(store { true })
        assertEquals(cap,scope.retainedBytes())
        assertTrue(scope.hasFragments(main+cameras.take(2)+target,cap,"wifi"))
        assertNull(scope.fragment(cameras.last(),cap,"wifi"))
        cache.clear()
    }

    @Test fun mainOnlyBypassIsAtomicAcrossStaleClockForeignTimelineAndInsufficientVictims() {
        for (reason in listOf("paused","stale","foreign","discontinuity","unaligned","expiredEdit",
            "overLimit","undo","optional","staleTicket")) {
            var now=0L
            val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
            val scope = cache.scope("ua","auth","ent")
            val ticket = scope.fragmentTicket()!!
            val cameras = (0..4).map { key(421).copy(uri="driver$it") }
            for (k in cameras) assertTrue(scope.rememberReplayFragment(k,byteArrayOf(1),
                30_000L,5L,ticket,"wifi",reason=="optional"))
            scope.noteCameraEdit()
            if (reason=="expiredEdit") now=10_001L
            scope.playbackPosition(key(421).startUs,reason!="paused")
            if (reason=="stale") now=2_001L
            if (reason=="undo") assertEquals(2,scope.retainForUndo(cameras.take(2),"wifi"))
            val size = if (reason=="overLimit") 5 else 4
            val target = key(425).copy(length=size.toLong(),
                discontinuity=if (reason=="discontinuity") 1 else 0,
                startUs=key(425).startUs+if (reason=="unaligned") 1 else 0)
            assertFalse(reason,scope.rememberReplayFragment(target,ByteArray(size),
                30_000L,5L,if (reason=="staleTicket") ticket+1 else ticket,
                if (reason=="foreign") "other" else "wifi",false,programme=true,committedMainOnly={true}))
            assertTrue(reason,scope.hasFragments(cameras,5L,"wifi"))
            cache.clear()
        }
    }

    @Test fun borrowedCopyCannotFundAnotherEvictionDuringPreflight() {
        var check: (() -> Unit)? = null
        var reads=0
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true) {
            if (++reads==2) check?.invoke()
            0L
        }
        val scope=cache.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        val cameras=listOf(key(421),key(422))
        for (k in cameras) assertTrue(scope.rememberReplayFragment(k,byteArrayOf(1),
            30_000L,2L,ticket,"wifi",false))
        scope.noteCameraEdit()
        scope.playbackPosition(key(421).startUs)
        var ran=false
        check={
            ran=true
            assertFalse(scope.rememberReplayFragment(key(425).copy(length=2),ByteArray(2),
                30_000L,2L,ticket,"wifi",false,programme=true,committedMainOnly={true}))
        }
        reads=0
        val window=PrebuiltCameraCut.Window(ticket,"wifi",key(421).startUs,key(421).durationUs)
        assertNotNull(scope.prebuiltInputs(cameras.take(1),window))
        assertTrue(ran)
        assertTrue(scope.hasFragments(cameras,2L,"wifi"))
        cache.clear()
    }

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
