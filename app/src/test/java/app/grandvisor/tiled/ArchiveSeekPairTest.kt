package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchiveSeekPairTest {
    private val durationUs=5_760_000L
    private fun key(group:Int,source:String="F1")=FiniteArchiveMetadataReuse.FragmentKey(
        "segment/$source/$group",0,-1,source,group*durationUs,durationUs,0)

    @Test fun pausedProgrammeRetains384OverDistantReloadButDoesNotAuthorizeWork() {
        var now = 1L
        val owner = FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
        val scope = owner.scope("agent","auth","entitlement")
        val ticket = scope.fragmentTicket()!!
        fun put(group:Int)=scope.rememberReplayFragment(key(group), byteArrayOf(42),60_000L,2,
            ticket,"wifi",false,programme=true)
        assertTrue(put(384))
        assertTrue(put(385))
        scope.playbackPosition(2_198_681_000L, advancing=false)
        now += 22_000
        assertFalse(put(390))
        assertTrue(scope.hasFragments(listOf(key(384),key(385)),2,"wifi"))
        assertFalse(scope.hasFragments(listOf(key(384)),2,"cellular"))
        scope.playbackPosition(key(390).startUs)
        assertTrue(put(390))
        assertNotNull(scope.fragment(key(390),2,"wifi"))
        owner.clear()
    }

    @Test fun retirementKeeps455Alongside454ThroughCameraPressureAndRewind() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){0L}
        val scope=owner.scope("agent","auth","entitlement")
        val ticket=scope.fragmentTicket()!!
        // #28, cache just before line 14786. KiB-scaled to reproduce the
        // exact admission order without holding 32 MiB in this host test.
        val cap=32_768L
        fun put(group:Int,source:String,size:Int)=scope.rememberReplayFragment(key(group,source),
            ByteArray(size/1024),60_000L,cap,ticket,"wifi",false,programme=source=="F1")
        assertTrue(put(452,"F1",4_186_056))
        assertTrue(put(454,"A",1_192_586))
        assertTrue(put(455,"A",1_200_495))
        assertTrue(put(455,"B",1_168_163))
        assertTrue(put(455,"F1",3_693_673))
        assertTrue(put(453,"C",4_057_684))
        assertTrue(put(455,"D",1_212_275))
        assertTrue(put(453,"F1",3_953_085))
        assertTrue(put(453,"E",3_937_676))
        assertTrue(put(454,"F",4_060_035))
        scope.playbackPosition(2_613_204_000L)
        assertTrue(put(454,"F1",4_366_808))
        assertTrue(put(454,"G",4_116_890))
        val pair=listOf(key(454),key(455))
        assertTrue(scope.hasFragments(pair,cap,"wifi"))
        assertFalse(scope.hasFragments(pair,cap,"mobile"))
        scope.playbackPosition(2_626_552_000L)
        assertTrue(put(463,"F1",7_000_000)) // Can reclaim 452 and 453 now.
        assertTrue(scope.hasFragments(pair,cap,"wifi"))
        scope.playbackPosition(2_616_552_000L)
        assertNotNull(scope.fragment(key(454),cap,"wifi"))
        assertNotNull(scope.fragment(key(455),cap,"wifi"))
        assertTrue(scope.retainedBytes()<=cap)
        owner.constrainMedia(true)
        assertFalse(scope.hasFragments(pair,cap,"wifi"))
        owner.clear()
    }

    @Test fun imminentProgrammeReplacesUnreservedCameraButNeverConsumesUndoOrPlaybackPair() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){0L}
        val scope=owner.scope("agent","auth","entitlement")
        val ticket=scope.fragmentTicket()!!
        fun put(group:Int,source:String)=scope.rememberReplayFragment(key(group,source),
            byteArrayOf(42),60_000L,4,ticket,"wifi",false,programme=source=="F1")
        scope.playbackPosition(2_613_204_000L)
        assertTrue(put(453,"F1"))
        assertTrue(put(454,"F1"))
        assertTrue(put(454,"undo"))
        assertTrue(put(454,"other"))
        assertEquals(1,scope.retainForUndo(listOf(key(454,"undo")),"wifi"))
        assertTrue(put(455,"F1"))
        assertTrue(scope.hasFragments(listOf(key(453),key(454),key(455),key(454,"undo")),4,"wifi"))
        assertFalse(put(456,"F1"))
        assertNull(scope.fragment(key(454,"other"),4,"wifi"))
        owner.clear()
    }

    @Test fun tierReductionKeepsBothRewindGroupsAndTheProgrammeThroughItsNextParent() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
        val scope=owner.scope("agent","auth","entitlement")
        val ticket=scope.fragmentTicket()!!
        scope.playbackPosition(key(452).startUs+3_840_000L)
        for (group in 450..454) assertTrue(scope.rememberReplayFragment(key(group),
            byteArrayOf(42),60_000L,8,ticket,"wifi",false,programme=true))
        assertNotNull(scope.fragment(key(452),4,"wifi"))
        assertTrue(scope.hasFragments((450..453).map { key(it) },4,"wifi"))
        assertNull(scope.fragment(key(454),4,"wifi"))
        assertEquals(4L,scope.retainedBytes())
        owner.clear()
    }

    @Test fun pairSurvivesTransientFourthOutputEvenWithoutRecentDeliveryCallbacks() {
        val cache=BoundedArchiveFragmentCache(maxEntries=3)
        cache.reserveRewindPair(454)
        for (group in 454..457) cache.put(group,ByteArray(4*1024*1024+1))
        assertTrue(cache.contains(454))
        assertTrue(cache.contains(455))
        assertFalse(cache.contains(456))
        assertTrue(cache.contains(457))
        for (group in listOf(454,455,457))
            cache.readLease(group)!!.use { cache.completeLocalDelivery(group,it,1) }
        assertTrue(cache.contains(454))
        assertTrue(cache.contains(455))
        assertEquals(3,cache.size)
        assertTrue(cache.trimBehind(456)>0)
        assertFalse(cache.contains(454))
        assertFalse(cache.contains(455))
        cache.clear()
    }

    @Test fun urgentNearEndRestorationAndRewindOnlyRequestExactSuccessor() {
        fun next(group:Int,positionMs:Long,rewind:Boolean=false,speed:Float=1f,last:Int=1301) =
            ArchiveBufferPolicy.seekSuccessor(group,last,positionMs*1000,group*durationUs,durationUs,speed,rewind)
        // 1,508 ms remained in group 488. The group 489 download took
        // 1,668 ms when started only after reading the target.
        assertEquals(489,next(488,2_815_132))
        assertEquals(455,next(454,2_616_552,rewind=true))
        assertNull(next(454,2_616_552))
        assertEquals(455,next(454,2_616_552,speed=2f))
        assertNull(next(488,2_815_132,last=488))
        assertNull(next(488,2_816_640,rewind=true))
        assertNull(next(488,2_810_879,rewind=true))
        assertNull(next(488,2_815_132,speed=Float.NaN))
    }

    @Test fun wideAtlasKeepsTheExactRewindTargetWhenThePairExceedsItsAllowance() {
        val mebibyte = 1024 * 1024
        val limit = 32L * mebibyte
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = limit)
        cache.reserveRewindPair(8)
        for (group in 8..11) {
            cache.put(group, ByteArray(9 * mebibyte))
            cache.readLease(group)!!.use { cache.completeLocalDelivery(group, it, 1) }
        }
        cache.retirePlayed(8, 1)
        assertNotNull(cache.identityAt(8))
        assertFalse(cache.contains(9))
        assertTrue(cache.contains(11))
        assertTrue(cache.bytesRetained <= limit)
        cache.retirePlayed(9, 1)
        assertFalse(cache.contains(8))
        cache.invalidateLocalDelivery()
        cache.clear()
    }
}
