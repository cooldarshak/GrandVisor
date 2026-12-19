package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.async

class ArchiveVideoSpliceTest {
    private val candidate = Any()
    private val spec = ArchiveVideoSplice.Spec(candidate, 8, 8_000_000L, 9_000_000L, setOf(0, 2))

    @Test fun seekReuseStartsExactlyWhenTheLastOldPrefixLeaves() {
        for (target in listOf(0L,8_499_999L,8_500_000L,8_510_000L)) {
            val route=ArchiveVideoSplice<Any>()
            assertTrue(route.arm(spec.copy(adaptive=true,internalCut=true,startUs=8_500_000L)))
            assertSame(candidate,route.claimBoundary(8,8_500_000L))
            route.opened(candidate,8,200)
            assertTrue(route.submitted(8_510_000L,201))
            assertNotNull(route.publish(candidate))
            route.observeQueueHead(candidate,8,8_000_000)
            assertFalse(route.rebaseForSeek(candidate,target))
            route.observeQueueHead(candidate,8,8_500_000)
            assertTrue(route.rebaseForSeek(candidate,target))
            assertSame(candidate,route.sourceFor(0))
            route.closeExcept(null)
            assertFalse(route.rebaseForSeek(candidate,target))
        }
    }

    @Test fun rebaseRequiresCleanQueueAndExactPublishedReader() {
        val route = ArchiveVideoSplice<Any>()
        assertTrue(route.arm(spec.copy(adaptive=true)))
        route.claimBoundary(8)
        route.opened(candidate,8,200)
        assertTrue(route.submitted(8_050_000,201))
        route.observeQueueHead(candidate,9,9_000_000)
        assertNotNull(route.publish(candidate))
        assertFalse(route.rebaseForSeek(candidate,1))
        route.observeQueueHead(Any(),9,9_000_000)
        route.observeQueueHead(candidate,8,7_999_999)
        assertFalse(route.rebaseForSeek(candidate,1))
        assertSame(candidate,route.sourceForSeekReset(1))
        route.observeQueueHead(candidate,9,9_000_000)
        assertFalse(route.rebaseForSeek(Any(),1))
        assertFalse(route.rebaseForSeek(candidate,8_050_001))
        assertTrue(route.rebaseForSeek(candidate,1))
        assertNull(route.sourceForSeekReset(1))
        assertSame(candidate,route.sourceFor(0))
        assertTrue(route.acceptsReader(Any(),candidate,0))
        assertTrue(route.arm(spec.copy(source=Any(),adaptive=true,group=2,startUs=2_000_000,endUs=3_000_000)))
        assertFalse(route.rebaseForSeek(candidate,1))
    }

    @Test fun onlyAcceptedSubmissionWakesThePendingGraph() = kotlinx.coroutines.runBlocking {
        val route = ArchiveVideoSplice<Any>()
        assertTrue(route.arm(spec.copy(adaptive=true)))
        route.claimBoundary(8)
        route.opened(candidate,8,200)
        val waiter = async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            route.waitForSubmission(candidate,1000)
        }
        assertFalse(route.submitted(8_050_000,199))
        assertFalse(waiter.isCompleted)
        assertTrue(route.submitted(8_050_000,201))
        assertTrue(waiter.await())
        route.invalidateSubmission(candidate)
        assertFalse(route.waitForSubmission(candidate,1))
    }

    @Test fun queueIntervalsRequireTheSameArmedGroupAndOrderedClocks() {
        var clock = 100L
        val route = ArchiveVideoSplice<Any> { clock }
        assertTrue(route.arm(spec.copy(adaptive=true)))
        clock = 150L
        assertSame(candidate,route.claimBoundary(8))
        route.opened(candidate,8,200)
        assertNull(route.timing(candidate))
        assertTrue(route.submitted(8_050_000,500))
        assertNull(route.timing(Any()))
        assertEquals(ArchiveVideoSplice.Timing(8,100,150,200,500,8_050_000),route.timing(candidate))
        route.publish(candidate)
        assertNull(route.timing(candidate))
    }

    @Test fun failedClaimFencesLateFramesAndKeepsBothSourcesUntilRetirement() {
        val route = ArchiveVideoSplice<Any>()
        val installed = Any()
        assertTrue(route.arm(spec.copy(source=installed,group=5,startUs=5_000_000,endUs=6_000_000)))
        assertSame(installed,route.sourceFor(5))
        route.opened(installed,5,1)
        assertTrue(route.submitted(5_000_000,2))
        assertNotNull(route.publish(installed))
        assertTrue(route.arm(spec.copy(adaptive=true)))
        assertFalse(route.rejectClaim(candidate))
        assertSame(candidate,route.claimBoundary(8))
        assertFalse(route.rejectClaim(installed))
        route.opened(candidate,8,3)
        assertTrue(route.submitted(8_000_000,4))
        assertTrue(route.rejectClaim(candidate))
        assertNull(route.firstSubmission(candidate))
        assertNull(route.publish(candidate))
        assertFalse(route.submitted(8_001_000,5))
        assertNull(route.sourceForSeekReset(0))
        assertThrows(java.io.IOException::class.java) { route.sourceFor(9) }
        assertEquals(listOf(installed,candidate),route.closeExcept(null))
        assertTrue(route.closeExcept(null).isEmpty())
    }

    @Test fun decoderClaimFailureTriggersRecoveryEvenWithoutDecoderRelease() = kotlinx.coroutines.runBlocking<Unit> {
        for (afterClaim in listOf(false,true)) {
            val route = ArchiveVideoSplice<Any>()
            val boundary = ClearHandoffBoundary()
            var recovery = 0
            try {
                ArchiveCompositionStartup().start(preflight={ candidate },releaseSources={
                    assertTrue(route.arm(spec))
                    if(afterClaim) route.sourceFor(8)
                    if(!route.cancelBeforeRead(candidate)) assertTrue(afterClaim)
                    throw java.io.IOException("injected output timeout")
                },replaceHost={ fail("late publication") },restoreSources={
                    if(route.rejectClaim(candidate)) boundary.rejectClaim()
                    if(boundary.requiresRecovery) recovery++
                },dispose={})
                fail("did not throw")
            } catch (e:java.io.IOException) { assertEquals("injected output timeout",e.message) }
            assertEquals(if(afterClaim) 1 else 0,recovery)
            assertFalse(boundary.decoderReleaseStarted)
            if(!afterClaim) assertNull(route.sourceFor(9))
        }
    }

    @Test fun openedSegmentsCannotBeReassigned() {
        val route = ArchiveVideoSplice<Any>()
        assertNull(route.sourceFor(7))
        assertEquals(8, route.nextAfter(6))
        assertNull(route.sourceFor(8))
        assertFalse(route.arm(spec))
        assertEquals(9, route.nextAfter(6))
    }

    @Test fun onlyExactNewOutputCanPublishTheChangedSlots() {
        val route = ArchiveVideoSplice<Any>()
        assertTrue(route.arm(spec))
        assertEquals(setOf(0, 2), route.visibleOldSlots())
        assertNull(route.sourceFor(7))
        assertSame(candidate, route.sourceFor(8))
        assertFalse(route.cancelBeforeRead(candidate))
        assertSame(candidate, route.sourceForSeekReset(15_000_000L))
        route.opened(candidate, 8, 200)
        assertFalse(route.submitted(8_000_000L, 199))
        assertFalse(route.submitted(7_999_999L, 200))
        assertFalse(route.submitted(9_000_000L, 200))
        assertTrue(route.submitted(8_020_000L, 201))
        assertNotNull(route.publish(candidate))
        assertNull(route.visibleOldSlots())
        assertSame(candidate, route.active())
        assertSame(candidate, route.sourceForSeekReset(8_000_000L))
        assertSame(candidate, route.sourceForSeekReset(8_020_000L))
        assertNull(route.sourceForSeekReset(8_040_000L))
    }

    @Test fun consecutiveSwitchesKeepOnlyTheLatestPublishedCandidateAndFenceOlderGroups() {
        val route = ArchiveVideoSplice<Any>()
        assertTrue(route.arm(spec))
        assertSame(candidate, route.sourceFor(8))
        route.opened(candidate, 8, 200)
        assertTrue(route.submitted(8_020_000L, 201))
        assertNull(route.publish(candidate)?.retiredSource)

        val next = Any()
        val cutover = spec.copy(source = next, group = 10, startUs = 10_000_000, endUs = 11_000_000)
        assertEquals(10, route.nextAfter(9))
        assertTrue(route.arm(cutover))
        assertSame(candidate, route.sourceFor(9))
        assertSame(next, route.sourceFor(10))
        route.opened(next, 10, 300)
        assertFalse(route.submitted(10_020_000L, 299))
        assertTrue(route.submitted(10_020_000L, 301))
        assertSame(candidate, route.publish(next)?.retiredSource)
        assertSame(next, route.sourceFor(11))
        assertSame(next, route.sourceForSeekReset(9_000_000L))
        assertThrows(java.io.IOException::class.java) { route.sourceFor(9) }
        assertEquals(listOf(next), route.closeExcept(null))
    }

    @Test fun cancellationsBeforeReadLeaveTheOriginalGraphAvailable() {
        val route = ArchiveVideoSplice<Any>()
        assertTrue(route.arm(spec))
        assertTrue(route.cancelBeforeRead(candidate))
        assertNull(route.sourceFor(8))
        assertTrue(route.arm(spec.copy(group = 9)))
        assertTrue(route.closeExcept(candidate).isEmpty())
        assertNull(route.active())
        assertFalse(route.arm(spec.copy(group = 10)))
    }

    @Test fun preparedAdaptiveBoundaryReplacesOnlyTheExactUnreadGroup() {
        val route = ArchiveVideoSplice<Any>()
        route.sourceFor(19)
        assertTrue(route.arm(spec.copy(adaptive = true)))
        assertEquals(8, route.discardFrom())
        assertNull(route.claimBoundary(9))
        assertNull(route.claimBoundary(7))
        assertNull(route.visibleOldSlots())
        assertSame(candidate, route.claimBoundary(8))
        assertNull(route.discardFrom())
        assertFalse(route.cancelBeforeRead(candidate))
        assertFalse(route.submitted(8_000_000L, 100))
        route.opened(candidate, 8, 120)
        assertTrue(route.submitted(8_000_000L, 150))
        assertNotNull(route.publish(candidate))
        assertSame(candidate, route.active())
    }
}

class ArchiveVideoSpliceTestGop {
    private fun parent(): ByteArray {
        val b = java.nio.ByteBuffer.allocate(100+6*28)
        b.putInt(0,188).putInt(4,0x6d6f6f66).putInt(8,16).putInt(12,0x6d666864).putInt(20,1)
        b.putInt(24,164).putInt(28,0x74726166).putInt(32,20).putInt(36,0x74666864)
        b.putInt(40,0x20002).putInt(44,1).putInt(48,1).putInt(52,20).putInt(56,0x74666474)
        b.putInt(60,0x1000000).putLong(64,7000).putInt(72,116).putInt(76,0x7472756e)
        b.putInt(80,0x1000f01).putInt(84,6).putInt(88,196)
        b.position(92)
        repeat(6) { b.putInt(960).putInt(12).putInt(if (it%2==0) 0 else 65536).putInt(0) }
        b.putInt(80).putInt(0x6d646174)
        repeat(6) { i -> repeat(2) { b.putInt(2).put(if (i%2==0) 38 else 2).put((i+1).toByte()) } }
        return b.array()
    }
    private fun cuts(bytes:ByteArray) = ArchiveGop.inspect(bytes.size,1000,0,5760000,4) { offset,n ->
        bytes.copyOfRange(offset,offset+n)
    }

    @Test fun threeIndependentIdrsRetainEveryPayloadByteAndDecodeClockOnRangeRetries() {
        val bytes = parent()
        val parts = cuts(bytes)
        assertEquals(listOf(0L,1920000L,3840000L),parts.map { it.startUs })
        ArchiveFragmentLease(bytes) {}.use { lease ->
            parts.forEachIndexed { i,p ->
                assertEquals(i==2,p.last)
                assertEquals((i+1)*1920000L,p.endUs)
                val out = ByteArray(p.size)
                for (at in out.indices step 7) p.read(lease,out,at,at,minOf(7,out.size-at))
                val h = java.nio.ByteBuffer.wrap(out)
                assertEquals(7000L+i*1920,h.getLong(64))
                assertEquals(132,h.getInt(88))
                assertEquals(2,h.getInt(84))
                assertEquals(32,h.getInt(124))
                assertArrayEquals(bytes.copyOfRange(196+i*24,220+i*24),out.copyOfRange(132,out.size))
            }
        }
    }

    @Test fun mixedTileCraTruncationAndOverlappingPresentationKeepWholeParent() {
        assertTrue(cuts(parent().also { it[196+24+6+4]=42 }).isEmpty())
        assertTrue(cuts(parent().dropLast(1).toByteArray()).isEmpty())
        assertTrue(cuts(parent().also { java.nio.ByteBuffer.wrap(it).putInt(92+16+12,1) }).isEmpty())
        assertTrue(cuts(parent().also { java.nio.ByteBuffer.wrap(it).putInt(88,1) }).isEmpty())
    }

    @Test fun internalClaimRequiresExactPrefixAndRejectsStaleCallback() {
        val route = ArchiveVideoSplice<Any>()
        val target = Any()
        assertTrue(route.arm(ArchiveVideoSplice.Spec(target,173,1920000,5760000,setOf(1),true,true)))
        assertNull(route.claimBoundary(173))
        assertNull(route.claimBoundary(173,3840000))
        assertSame(target,route.claimBoundary(173,1920000))
        route.opened(target,173,1)
        assertFalse(route.submitted(1919999,2))
        assertTrue(route.submitted(1920000,3))
        assertNotNull(route.publish(target))
    }

    @Test fun onlyContinuousDeliveryOfTheSameParentCanRetireCacheEntries() {
        val delivery = ArchiveGopDelivery()
        val storage = Any()
        val pieces = cuts(parent())
        fun consume(i:Int, epoch:Long=1, id:Any=storage) = delivery.complete(id,epoch,i==0,pieces[i])
        assertFalse(consume(2))
        assertFalse(consume(0))
        assertFalse(consume(2))
        assertFalse(consume(0))
        assertFalse(consume(1))
        assertFalse(consume(2,2))
        assertFalse(consume(0))
        assertFalse(consume(1))
        assertFalse(consume(2,id=Any()))
        assertFalse(consume(0))
        assertFalse(consume(1))
        assertTrue(consume(2))
        assertFalse(consume(2))
    }
}
