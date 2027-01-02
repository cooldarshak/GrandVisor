package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.async

class ArchiveVideoSpliceTest {
    @Test fun lostProgressiveProofCannotClaimTheIncumbentQueue() {
        val incumbent = Any()
        val candidate = Any()
        val route = ArchiveVideoSplice<Any>()
        val cut = ArchiveVideoSplice.Spec(candidate, 8, 8_000_000L, 9_000_000L, setOf(0),
            adaptive = true, progressiveEpoch = 42L)
        assertTrue(route.arm(cut))
        assertNull(route.discardFrom { spec -> spec.progressiveEpoch == 43L })
        assertNull(route.claimBoundary(8) { spec -> spec.progressiveEpoch == 43L })
        assertTrue(route.acceptsReader(incumbent, incumbent, 8))
        assertFalse(route.acceptsReader(incumbent, candidate, 8))
        assertTrue(route.cancelBeforeRead(candidate))
        assertTrue(route.arm(cut))
        assertSame(candidate, route.claimBoundary(8) { spec -> spec.progressiveEpoch == 42L })
        assertFalse(route.acceptsReader(incumbent, incumbent, 8))
    }


    @Test fun shortParentOnlyAdvancesAnUnreadQueuedNormalSpeedBoundary() {
        fun eligible(pos:Long=7_750_000,read:Long=7_900_000,speed:Float=1f,queued:List<Long> = listOf(8_000_000L)) =
            ArchiveCameraChange.shortParentWindow(8_000_000,pos,speed,read,queued)
        assertTrue(eligible())
        assertFalse(eligible(pos=7_775_000))
        assertFalse(eligible(pos=7_649_999))
        assertFalse(eligible(read=-1))
        assertFalse(eligible(read=7_940_000))
        assertFalse(eligible(speed=1.5f))
        assertFalse(eligible(queued=emptyList()))
        val target=spec.copy(adaptive=true,pinnedParent=true)
        assertFalse(ArchiveCameraChange.canArmAt(spec.copy(adaptive=true),7750,1f))
        assertTrue(ArchiveCameraChange.canArmAt(target,7750,1f))
        assertFalse(ArchiveCameraChange.canArmAt(target,7775,1f))
        val route=ArchiveVideoSplice<Any>()
        assertTrue(route.arm(target))
        assertNull(route.claimBoundary(8,8_000_000L))
        assertSame(candidate,route.claimBoundary(8))
    }

    private val candidate = Any()
    private val spec = ArchiveVideoSplice.Spec(candidate, 8, 8_000_000L, 9_000_000L, setOf(0, 2))

    @Test fun irreversibleClaimRetiresOldPicturesWithoutRevokingPrefixOrPublishingEarly() {
        val route=ArchiveVideoSplice<Any>()
        val original=Any()
        val cache=BoundedArchiveFragmentCache()
        cache.put(7,byteArrayOf(1,2))
        cache.put(8,byteArrayOf(3,4))
        val prefix=checkNotNull(cache.readLease(7))
        val target=spec.copy(adaptive=true,internalCut=true,startUs=8_500_000L)
        assertTrue(route.arm(target))
        assertNull(route.claimBoundary(8,8_400_000L))
        assertTrue(route.acceptsReader(original,original))
        assertFalse(route.acceptsReader(original,candidate,8))
        assertSame(candidate,route.claimBoundary(8,8_500_000L))
        assertFalse(route.acceptsReader(original,original))
        assertTrue(route.acceptsReader(original,candidate,8))
        assertNull(route.publish(candidate))
        cache.clear()
        assertEquals(2L,cache.memorySnapshot().retiredPinned)
        assertNull(cache.readLease(8))
        val bytes=ByteArray(2)
        prefix.readInto(bytes,0,0,2)
        assertArrayEquals(byteArrayOf(1,2),bytes)
        prefix.close()
        assertEquals(0L,cache.memorySnapshot().unique)
        route.opened(candidate,8,200)
        assertTrue(route.submitted(8_510_000L,201))
        assertNotNull(route.publish(candidate))
    }

    @Test fun exactBackSeekBeforeIndexedHeadResetsOnlyVideoMapping() {
        for (head in listOf(null, -1L, 8_000_000L, 6_000_000L)) {
            for (target in listOf(-1L, 0L, 5_999_000L, 5_999_001L, 6_000_000L, 7_000_000L)) {
                val route = ArchiveVideoSplice<Any>()
                assertTrue(route.arm(spec.copy(adaptive=true)))
                assertSame(candidate,route.claimBoundary(8,indexedHeadUs=head))
                route.opened(candidate,8,200)
                assertTrue(route.submitted(8_050_000,201))
                assertNotNull(route.publish(candidate))
                assertFalse(route.rebaseForSeek(Any(),target))
                val eligible = head == 6_000_000L && target in 0L..5_999_000L
                assertEquals(eligible,route.rebaseForSeek(candidate,target))
                if (eligible) {
                    assertNull(route.sourceForSeekReset(target))
                    assertSame(candidate,route.sourceFor(0))
                } else {
                    route.invalidateQueueEvidence()
                    assertFalse(route.rebaseForSeek(candidate,0L))
                }
            }
        }
    }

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
        clock = 520L
        assertTrue(route.submitted(8_050_000,500))
        assertNull(route.timing(Any()))
        assertEquals(ArchiveVideoSplice.Timing(8,100,150,200,500,8_050_000,520),route.timing(candidate))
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

    @Test fun predecessorLeaseSurvivesEvictionUntilTheExactLoaderClaimsItsClosedGop() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 1)
        val bytes = parent()
        val index = cuts(bytes)
        cache.put(2, bytes)
        val predecessor = app.grandvisor.RecoveryPredecessor { 0L }
        val lease = requireNotNull(cache.readLease(2))
        val network = Any()
        val cutUs = 5_760_000L
        assertTrue(predecessor.install(3, cutUs, 4, network, lease, index))
        assertNull(predecessor.take(3, cutUs + 20_000L, 4, network))
        assertNull(predecessor.take(4, cutUs, 4, network))
        cache.clear()
        assertNull(cache.readLease(2))
        assertTrue(cache.memorySnapshot().retiredPinned > 0)
        assertSame(lease.storageIdentity, predecessor.identity(3, cutUs, 4, network))
        requireNotNull(predecessor.take(3, cutUs, 4, network)).use { prior ->
            assertSame(lease, prior.lease)
            assertSame(index, prior.index)
            val last = prior.index.last()
            val output = ByteArray(last.size)
            last.read(prior.lease, output, 0, 0, output.size)
            assertTrue(output.any { it != 0.toByte() })
            assertNull(predecessor.take(3, cutUs, 4, network))
        }
        assertEquals(0L, cache.memorySnapshot().retiredPinned)
    }

    @Test fun proofWorkerCanBorrowEvictedPredecessorWithoutConsumingTheLoaderClaim() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 1, maxReaders = 2)
        val bytes = parent()
        val index = cuts(bytes)
        val network = Any()
        val cutUs = 5_760_000L
        val predecessor = app.grandvisor.RecoveryPredecessor { 0L }
        cache.put(2, bytes)
        val pinned = requireNotNull(cache.readLease(2))
        assertTrue(predecessor.install(3, cutUs, 4, network, pinned, index))
        cache.clear()
        assertNull(cache.readLease(2))
        assertNull(predecessor.borrow(3, cutUs + 20_000L, 4, network, cache::borrowPinned))
        requireNotNull(predecessor.borrow(3, cutUs, 4, network, cache::borrowPinned)).use { worker ->
            assertSame(pinned.storageIdentity, worker.lease.storageIdentity)
            assertSame(index, worker.index)
            assertThrows(ArchiveVodMediaException::class.java) { cache.borrowPinned(pinned.storageIdentity) }
            requireNotNull(predecessor.take(3, cutUs, 4, network)).use { assertSame(pinned, it.lease) }
            assertTrue(cache.memorySnapshot().retiredPinned > 0)
        }
        assertEquals(0L, cache.memorySnapshot().retiredPinned)
        assertNull(cache.borrowPinned(pinned.storageIdentity))
    }

    @Test fun movingTheFinalCutPinsItsResidentPredecessorBeforeCacheEviction() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 1, maxReaders = 1)
        val bytes = parent()
        val nextCut = 5_760_000L
        val earlier = nextCut - 1_920_000L
        val network = Any()
        var released = 0
        val holder = app.grandvisor.RecoveryPredecessor { 0L }
        assertTrue(holder.install(3, earlier, 4, network,
            ArchiveFragmentLease(bytes.copyOf()) { released++ }, cuts(bytes)))
        cache.put(3, bytes)
        assertTrue(holder.claimOrPin(4, nextCut, 4, network) {
            assertEquals(1, released)
            app.grandvisor.RecoveryPredecessor.Proof(requireNotNull(cache.readLease(3)), cuts(bytes))
        })
        // A second attempt may only reuse the same proof.
        assertTrue(holder.claimOrPin(4, nextCut, 4, network) { error("duplicate read") })
        cache.clear()
        assertNull(holder.take(3, earlier, 4, network))
        requireNotNull(holder.take(4, nextCut, 4, network)).close()
        assertEquals(0L, cache.memorySnapshot().retiredPinned)
    }

    @Test fun matchingCommitExtendsTheExactLiveLeaseOnceOnly() {
        val bytes = parent()
        val index = cuts(bytes)
        val network = Any()
        var now = 0L
        var releases = 0
        val held = app.grandvisor.RecoveryPredecessor { now }
        val lease = ArchiveFragmentLease(bytes) { releases++ }
        assertTrue(held.install(3,5_760_000L,4,network,lease,index))
        now = 3_990L
        assertFalse(held.claim(4,5_760_000L,4,network))
        assertTrue(held.claim(3,5_760_000L,4,network))
        now = 4_001L
        assertSame(lease.storageIdentity,held.identity(3,5_760_000L,4,network))
        assertTrue(held.claim(3,5_760_000L,4,network))
        now = 7_990L
        assertFalse(held.claim(3,5_760_000L,4,network))
        assertEquals(1,releases)
    }

    @Test fun predecessorLeaseExpiresOnSeekNetworkChangeTimeoutAndReplacement() {
        val bytes = parent()
        val index = cuts(bytes)
        val network = Any()
        var nowMs = 0L
        var releases = 0
        val predecessor = app.grandvisor.RecoveryPredecessor { nowMs }
        fun lease() = ArchiveFragmentLease(bytes.copyOf()) { releases++ }
        fun hold() = assertTrue(predecessor.install(3, 5_760_000L, 4, network, lease(), index))
        hold()
        assertNull(predecessor.take(3, 5_760_000L, 5, network))
        hold()
        assertNull(predecessor.take(3, 5_760_000L, 4, Any()))
        hold()
        nowMs = 4_000L
        predecessor.expire(4, network)
        hold()
        hold()
        predecessor.clear()
        assertEquals(5, releases)
        assertFalse(predecessor.holding)
        lease().use { assertFalse(predecessor.install(3, 5_760_000L, 4, network, it, emptyList())) }
        assertEquals(6, releases)
    }

    @Test fun lawsonEarlySwapReservesParentButAlbonCanUseBothFollowingCuts() {
        val first = 2_183_040_000L
        val end = first + 5_760_000L
        val parent = parent()
        val pieces = ArchiveGop.inspect(parent.size, 1000, first, end-first, 4) { offset, n ->
            parent.copyOfRange(offset, offset+n)
        }
        val lawson = Any()
        val albon = Any()
        val route = ArchiveVideoSplice<Any> { 12L }
        val spec = ArchiveVideoSplice.Spec(lawson, 379, first, end, setOf(0), adaptive = true)
        assertTrue(route.arm(spec))
        assertSame(lawson, route.claimBoundary(379, indexedHeadUs = first-5_760_000L))
        route.opened(lawson, 379, 13L)
        assertTrue(route.allowCatchUp(lawson, first, 2_181_200_000L))
        assertTrue(route.submitted(2_181_200_000L, 14L))
        assertNotNull(route.publish(lawson))
        assertFalse(route.arm(spec.copy(source = albon)))
        val raw = HevcArchiveVodSession.QueueEvidence(listOf(first, end),
            listOf(first-1_920_000L, first+1_920_000L, first+3_840_000L))
        val eligible = raw.after(route.reservedThroughUs)
        assertEquals(listOf(end), eligible.parents)
        assertSame(eligible, raw.after(first))
        fun cut(read: Long) = ArchiveCameraChange.retainedCut(2_181_821_000L, 1f, read,
            first, end, eligible.parents, eligible.cuts, pieces)?.positionUs
        assertEquals(2_184_960_000L, cut(2_182_440_000L))
        assertEquals(2_186_880_000L, cut(2_184_960_000L))
        assertNull(cut(2_186_880_000L))
        assertSame(lawson, route.sourceForSeekReset(first))
        assertTrue(route.arm(spec.copy(source = albon, startUs = first+1_920_000L, internalCut = true)))
        assertTrue(route.cancelBeforeRead(albon))
        assertTrue(route.rebaseForSeek(lawson, first-6_000_000L))
        assertSame(raw, raw.after(route.reservedThroughUs))
    }

    @Test fun oneClosedIdrProvesOnlyTheParentAndRejectsDamagedInput() {
        val bytes=parent()
        val table=java.nio.ByteBuffer.wrap(bytes)
        for(i in listOf(2,4)) {
            table.putInt(92+16*i+8,65536)
            for(j in listOf(0,6)) bytes[196+i*12+j+4]=2
        }
        fun verified():Boolean {
            var valid=false
            val parts=ArchiveGop.inspect(bytes.size,1000,0,5760000,4,{valid=true}) { at,n ->
                bytes.copyOfRange(at,at+n)
            }
            assertTrue(parts.isEmpty())
            return valid
        }
        assertTrue(verified())
        bytes[200]=42
        assertFalse(verified())
    }

    @Test fun build24Group274UsesEarlierDualIdrOnlyWhilePinned() {
        val parts=cuts(parent())
        val queue=listOf(3_840_000L,1_920_000L)
        fun cut(head:Long,pin:Boolean,starts:List<ArchiveGop>?=parts,speed:Float=1f)=
            ArchiveCameraChange.indexedCut(queue,starts,head,0,5_760_000,speed,pin)
        val now=1_677_000L // 243 ms to the first independent cut.
        assertEquals(1_920_000L,cut(now,true))
        assertEquals(3_840_000L,cut(now,false))
        assertEquals(3_840_000L,cut(now,true,null))
        assertEquals(3_840_000L,cut(now,true,parts.drop(2)))
        assertEquals(3_840_000L,cut(now,true,parts,2f))
        assertNull(cut(now,true,emptyList()))
        assertEquals(3_840_000L,cut(1_695_000L,true))
        val pin=ArchiveVideoSplice.Spec(Any(),0,1_920_000L,5_760_000L,setOf(0),true,true,true)
        assertTrue(ArchiveCameraChange.canArmAt(pin,1677L,1f))
        assertFalse(ArchiveCameraChange.canArmAt(pin,1695L,1f))
        assertFalse(ArchiveCameraChange.canArmAt(pin.copy(internalCut=false),1677L,1f))
        assertFalse(ArchiveCameraChange.canArmAt(pin.copy(pinnedIdr=false),1677L,1f))
    }

    @Test fun lookaheadAdmissionRequiresFreshAdvancingReserveAtCurrentSpeed() {
        val sample=ArchiveBufferPolicy.NativeDemand(1000,13_000,1f,true,2000)
        assertFalse(ArchiveCameraChange.spareLookahead(null,3000))
        assertTrue(ArchiveCameraChange.spareLookahead(sample,3000))
        assertFalse(ArchiveCameraChange.spareLookahead(sample,3001))
        assertFalse(ArchiveCameraChange.spareLookahead(sample.copy(advancing=false),3000))
        assertFalse(ArchiveCameraChange.spareLookahead(sample.copy(speed=2f),3000))
        assertFalse(ArchiveCameraChange.spareLookahead(sample.copy(bufferedMs=60_000),4001))
    }

    @Test fun publishedVideoCleanupIsBoundedAndRejectionFallsBackExactlyOnce() {
        val tasks=mutableListOf<Runnable>()
        val cleanup=ArchiveSpliceCleanup { tasks.add(it) }
        val order=mutableListOf<Pair<Int,Boolean>>()
        cleanup.retire { order.add(1 to it) }
        cleanup.retire { order.add(2 to it) }
        assertEquals(listOf(2 to false),order)
        tasks.single().run()
        cleanup.retire { order.add(3 to it) }
        assertEquals(2,tasks.size)
        tasks.last().run()
        ArchiveSpliceCleanup { throw java.util.concurrent.RejectedExecutionException() }
            .retire { order.add(4 to it) }
        assertEquals(listOf(2 to false,1 to true,3 to true,4 to false),order)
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
