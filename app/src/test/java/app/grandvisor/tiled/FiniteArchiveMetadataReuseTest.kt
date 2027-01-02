package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class FiniteArchiveMetadataReuseTest{
    @Test fun a13RollsOnlyItsUnusedInputsAndLeavesAdoptedMediaAlone() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }
        val scope = cache.scope("ua","token","entitlement")
        val ticket = requireNotNull(scope.fragmentTicket())
        val run = Any()
        fun key(start: Long) = FiniteArchiveMetadataReuse.FragmentKey("a$start",0,2,"init",start,1000L,0)
        fun put(start: Long, owner: Any) {
            val early = FiniteArchiveMetadataReuse.EarlyInput(ticket,2,a13Owner=owner,programmeStartUs=start)
            assertTrue(scope.rememberReplayFragment(key(start),byteArrayOf(1,2),1000,64,ticket,"net",true,early=early))
        }
        put(1000, run)
        put(2000, run)
        put(3000, run)
        put(4000, Any())
        assertEquals(4L,scope.retainA13(run,setOf(2000L,3000L)))
        assertNull(scope.fragment(key(1000),64,"net"))
        assertNotNull(scope.fragment(key(2000),64,"net"))
        assertEquals(0L,scope.retainA13(run,emptySet()))
        assertNotNull(scope.fragment(key(2000),64,"net"))
        assertNull(scope.fragment(key(3000),64,"net"))
        assertNotNull(scope.fragment(key(4000),64,"net"))
    }

    @Test fun prebuildPartialReceiptNeverInventsAMissingLaneOrChangesItsOwner() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua","token","entitlement")
        val ticket = requireNotNull(scope.fragmentTicket())
        val key = FiniteArchiveMetadataReuse.FragmentKey("a",0,2,"init",1000L,1000L,0)
        val keys = listOf(key,key.copy(uri="b"))
        val window = PrebuiltCameraCut.Window(ticket,"net",1000L,1000L,2)
        fun put(index: Int) = scope.rememberReplayFragment(keys[index],byteArrayOf(1,2),1000,64,ticket,"net",false)
        assertTrue(put(1))
        val lanes = requireNotNull(scope.prebuiltLanes(keys,window))
        assertNull(lanes.first())
        assertNotNull(lanes.last())
        assertNull(scope.prebuiltOwners(keys,window))
        assertTrue(put(0))
        assertSame(lanes.last(),scope.prebuiltOwners(keys,window)!!.last())
        assertNull(scope.prebuiltOwners(keys,window.copy(network="changed")))
        now = 1100
        assertNull(scope.prebuiltOwners(keys,window))
        cache.clear()
        assertNull(scope.prebuiltLanes(keys,window))
    }

    @Test fun prebuildCopiesArePrivateAndExpiryDuringTheCopyPreventsAdoption() {
        var reads = 0
        var expireOnRecheck = false
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) {
            if (expireOnRecheck && ++reads > 1) 150L else 100L
        }
        val scope = cache.scope("ua", "token", "entitlement")
        val ticket = requireNotNull(scope.fragmentTicket())
        val key = FiniteArchiveMetadataReuse.FragmentKey("fixture", 0, 2, "init", 1_000L, 1_000L, 0)
        val body = byteArrayOf(6, 7)
        assertTrue(scope.rememberReplayFragment(key, body, 50, 8, ticket, "network", false))
        val window = PrebuiltCameraCut.Window(ticket, "network", key.startUs, key.durationUs)
        val input = requireNotNull(scope.prebuiltInputs(listOf(key), window)).single()
        assertArrayEquals(body, input.bytes)
        input.bytes.fill(0)
        assertArrayEquals(body, scope.fragment(key, 8, "network"))
        expireOnRecheck = true
        assertNull(scope.prebuiltInputs(listOf(key), window))
        assertNull(scope.fragment(key, 8, "network"))
    }

    @Test fun strictVideoCopyRequiresScopedFreshExactBytesWithinWorkerReservation() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua", "token", "entitlement")
        val ticket = scope.fragmentTicket()!!
        val key = FiniteArchiveMetadataReuse.FragmentKey("https://fixture/video?q=1", 3, 2, "avc1:init:720", 0, 1000, 0)
        val bytes = byteArrayOf(1, 2)
        fun hit(request: FiniteArchiveMetadataReuse.FragmentKey = key, network: String? = "wifi", limit: Int = 2) =
            scope.fragmentHit(request, 8, network, requireNetworkScope = true, maxCopyBytes = limit)
        assertTrue(scope.rememberFragment(key, bytes, 500, 8, ticket))
        assertNull(hit())
        assertNotNull(scope.fragment(key, 8, "wifi"))
        assertTrue(scope.rememberReplayFragment(key, bytes, 500, 8, ticket, "wifi", false, expiresAtMs = 150))
        val snapshot = cache.lookupSnapshot()
        assertNull(hit(network = null))
        assertNull(hit(network = "mobile"))
        assertNull(hit(limit = 1))
        assertNull(hit(key.copy(uri = "https://fixture/video?q=2")))
        assertNull(hit(key.copy(offset = 4)))
        assertNull(hit(key.copy(length = 1)))
        assertNull(hit(key.copy(initDigest = "avc1:init:1080")))
        assertEquals(0L, cache.lookupTotals(snapshot)["FRAGMENT_COPY_OUT_BYTES"])
        hit()!!.bytes.fill(0)
        assertArrayEquals(bytes, hit()!!.bytes)
        now = 150
        assertNull(hit())
        assertFalse(scope.rememberReplayFragment(key, bytes, 500, 8, ticket, "wifi", false, expiresAtMs = 150))
        assertTrue(scope.rememberReplayFragment(key, bytes, 500, 8, ticket, "wifi", false, expiresAtMs = 200))
        cache.clear()
        assertNull(hit())
    }

    @Test fun wholeInitMustFitRemainingWindowBeforeCopyOrCredit() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }
        val scope = cache.scope("ua", "token", "entitlement")
        val key = FiniteArchiveMetadataReuse.InitKey("https://fixture/init", 0, -1)
        val bytes = byteArrayOf(1, 2, 3)
        assertTrue(scope.rememberInit(key, bytes, 100L, networkScope = "wifi"))
        val before = cache.lookupSnapshot()
        fun hit(cap: Int) = scope.initializationHit(key, networkScope = "wifi",
            requireNetworkScope = true, maxCopyBytes = cap)
        assertTrue(runCatching { hit(2) }.exceptionOrNull() is IllegalStateException)
        assertEquals(0L, cache.lookupTotals(before)["METADATA_COPY_OUT_BYTES"])
        assertEquals(0L, cache.lookupTotals(before)["INIT_HIT"])
        assertArrayEquals(bytes, hit(3)!!.bytes)
    }

    @Test fun strictInitializationRequiresExactNetworkRangeAndFreshOwner() {
        for (snapshots in listOf(false, true)) {
            var now = 100L
            val cache = FiniteArchiveMetadataReuse(replaySnapshots = snapshots) { now }
            val scope = cache.scope("ua","token","entitlement")
            val key = FiniteArchiveMetadataReuse.InitKey("https://fixture/init?q=1",4,3)
            val bytes = byteArrayOf(1,2,3)
            fun hit(request: FiniteArchiveMetadataReuse.InitKey = key, network: String? = "wifi") =
                scope.initializationHit(request, networkScope = network, requireNetworkScope = true)
            assertTrue(scope.rememberInitUntil(key,bytes,200L))
            assertNull(scope.scopedInitDigest(key, "wifi"))
            assertNull(hit())
            assertNull(hit(network = null))
            assertTrue(scope.rememberInitUntil(key,bytes,200L,networkScope = "wifi"))
            assertEquals(if (snapshots) ClearMediaDigest.digest(bytes) else null, scope.scopedInitDigest(key, "wifi"))
            assertNull(scope.scopedInitDigest(key, "mobile"))
            assertNull(hit(network = null))
            assertNull(hit(network = "mobile"))
            assertNull(hit(key.copy(offset = 5)))
            assertNull(hit(key.copy(length = 2)))
            assertNull(hit(key.copy(uri = "https://fixture/init?q=2")))
            hit()!!.bytes.fill(0)
            assertArrayEquals(bytes, hit()!!.bytes)
            now = 200L
            assertNull(scope.scopedInitDigest(key, "wifi"))
            assertNull(hit())
            assertTrue(scope.rememberInitUntil(key,bytes,300L,networkScope = "wifi"))
            cache.clear()
            assertNull(hit())
        }
    }

    @Test fun strictReceiptRequiresUnchangedBytesAndOriginalHolder() {
        val cache = FiniteArchiveMetadataReuse { 1L }
        val scope = cache.scope("ua","token","entitlement")
        val (warm, receipt) = scope.withWarmReceipt()
        val key = FiniteArchiveMetadataReuse.InitKey("fixture",0,3)
        val expected = scope.expectingReceipt(receipt)
        fun hit() = expected.initializationHit(key, networkScope = "wifi", requireNetworkScope = true)!!
        assertTrue(warm.rememberInit(key,byteArrayOf(1,2,3),100,true,"wifi"))
        val mutated = hit()
        mutated.bytes[2] = 4
        mutated.confirmValidated("wifi")
        assertEquals(0,receipt.consumedInitializations())
        val replaced = hit()
        assertTrue(warm.rememberInit(key,byteArrayOf(1,2,3),100,true,"wifi"))
        replaced.confirmValidated("wifi")
        assertEquals(0,receipt.consumedInitializations())
        hit().confirmValidated("wifi")
        assertEquals(1,receipt.consumedInitializations())
    }

    @Test fun slowInitStorageDoesNotBlockReadersOrSurviveAuthorityChange() {
        val blocked=java.util.concurrent.CountDownLatch(1)
        val resume=java.util.concurrent.CountDownLatch(1)
        val pause=java.util.concurrent.atomic.AtomicBoolean()
        lateinit var cache:FiniteArchiveMetadataReuse
        cache=FiniteArchiveMetadataReuse(indexMode={
            if (!Thread.holdsLock(cache) && pause.compareAndSet(true,false)) {
                blocked.countDown()
                check(resume.await(5,java.util.concurrent.TimeUnit.SECONDS))
            }
            FiniteArchiveMetadataReuse.IndexMode.OFF
        },nowMs={100L})
        val scope=cache.scope("ua","token","entitlement")
        val key=FiniteArchiveMetadataReuse.InitKey("fixture",0,1)
        assertTrue(scope.rememberInit(key,byteArrayOf(1),1000L))
        val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            pause.set(true)
            val copy=executor.submit<Boolean> { scope.rememberInit(key,byteArrayOf(2),1000L) }
            assertTrue(blocked.await(3,java.util.concurrent.TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(1),scope.initialization(key))
            assertFalse(scope.rememberInit(key,byteArrayOf(3),1000L))
            val replacement=cache.scope("ua","next-token","entitlement")
            resume.countDown()
            assertFalse(copy.get(3,java.util.concurrent.TimeUnit.SECONDS))
            assertNull(replacement.initialization(key))
            assertTrue(replacement.rememberInit(key,byteArrayOf(4),1000L))
            assertArrayEquals(byteArrayOf(4),replacement.initialization(key))
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun initializationMustRemainFreshThroughThePrivateCopy() {
        var now = 100L
        var advance = false
        val cache = FiniteArchiveMetadataReuse { now.also { if (advance) now += 10L } }
        val scope = cache.scope("ua","token","entitlement")
        val key = FiniteArchiveMetadataReuse.InitKey("fixture",0,1)
        assertTrue(scope.rememberInitUntil(key,byteArrayOf(1),110L))
        advance = true
        assertNull(scope.initializationHit(key))
        advance = false
        assertTrue(scope.rememberInitUntil(key,byteArrayOf(2),1000L))
        advance = true
        assertFalse(scope.rememberInitUntil(key,byteArrayOf(3),now+20L))
        assertArrayEquals(byteArrayOf(2),scope.initialization(key))
    }

    @Test fun expiryDuringCopyCannotBecomeAHit() {
        var now=100L
        var advance=false
        val cache=FiniteArchiveMetadataReuse { now.also { if (advance) now+=10 } }
        val scope=cache.scope("ua","auth","entitlement")
        val key=FiniteArchiveMetadataReuse.FragmentKey("https://fixture/one",0,4,"init-a",0,1000,0)
        assertTrue(scope.rememberFragment(key,byteArrayOf(4),10,8))
        advance=true
        assertNull(scope.fragment(key))
        assertNull(scope.fragment(key))
    }

    @Test fun fragmentLifetimeIncludesAdmissionWaitAndDoesNotDisplaceValidBytes() {
        var now=100L
        var stall=false
        val cache=FiniteArchiveMetadataReuse {
            now.also { if(stall) { now+=10; stall=false } }
        }
        val scope=cache.scope("ua","auth","entitlement")
        val key=FiniteArchiveMetadataReuse.FragmentKey("https://fixture/one",0,4,"init-a",0,1000,0)
        val ticket=scope.fragmentTicket()
        assertTrue(scope.rememberFragment(key,byteArrayOf(1),1000,8,ticket))
        stall=true
        assertFalse(scope.rememberFragment(key,byteArrayOf(2),10,8,ticket))
        assertArrayEquals(byteArrayOf(1),scope.fragment(key))
    }

    @Test fun exactTenSecondOnboardBeatsOtherPlayedBodiesAtCapacity() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
        val scope=owner.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        scope.playbackPosition(15_000_000)
        fun key(second:Int)=FiniteArchiveMetadataReuse.FragmentKey(
            "driver",0,1,"init",second*1_000_000L,1_000_000L,0)
        for (second in listOf(5,10,15)) assertTrue(scope.rememberReplayFragment(
            key(second),byteArrayOf(1),20_000,2,ticket,"wifi",false))
        assertNotNull(scope.fragment(key(5),2,"wifi"))
        assertNull(scope.fragment(key(10),2,"wifi"))
        assertNotNull(scope.fragment(key(15),2,"wifi"))
    }

    @Test fun countsPhysicalCopiesSeparatelyFromConsumptionAndMisses() {
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){0L}
        val scope=cache.scope("ua","auth","ent")
        val key=FiniteArchiveMetadataReuse.FragmentKey("driver",0,1,"init",0,1000,0)
        val snapshot=cache.lookupSnapshot()
        val bytes=byteArrayOf(1,2,3)
        val ticket=scope.fragmentTicket()!!
        assertFalse(scope.rememberReplayFragment(key,bytes,12000,2,ticket,"wifi",false))
        assertTrue(scope.rememberReplayFragment(key,bytes,12000,3,ticket,"wifi",false))
        assertNotNull(scope.fragment(key,3,"wifi"))
        assertNull(scope.fragment(key,3,"mobile"))
        val delta=cache.lookupTotals(snapshot)
        assertEquals(3L,delta["FRAGMENT_STORE_BYTES"])
        assertEquals(3L,delta["FRAGMENT_COPY_OUT_BYTES"])
        assertEquals(3L,delta["FRAGMENT_FOREGROUND_READ_BYTES"])
        assertEquals(0L,delta["FRAGMENT_TRANSFER_BYTES"])
    }

    @Test fun measuredCapacityPressureChargesOnlyIncrementalBytesAndRequiresHeadroom() {
        val mb = 1024L*1024
        fun cap(heap:Long,used:Long,full:Boolean=true,available:Long=2100) =
            FiniteArchiveMetadataReuse.replayBudget(available*mb,heap*mb,true,true,used*mb,full)/mb
        assertEquals(64L,cap(321,31))
        assertEquals(48L,cap(320,31))
        assertEquals(48L,cap(321,31,false))
        assertEquals(48L,cap(321,31,available=2047))
        assertEquals(48L,cap(340,0))
        assertEquals(8L,cap(128,64))
    }

    @Test fun removedInputsOutliveLruButNeverExpiryOrMemoryPressure() {
        var now=0L
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=owner.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        fun key(i:Int)=FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
        fun store(i:Int,optional:Boolean=false,position:Long?=null) =
            scope.rememberReplayFragment(key(i),byteArrayOf(i.toByte()),12_000,2,ticket,"wifi",optional,position)
        assertTrue(store(0,true))
        assertTrue(store(1))
        assertEquals(0,scope.retainForUndo(listOf(key(0)),"mobile"))
        assertEquals(1,scope.retainForUndo(listOf(key(0)),"wifi"))
        assertFalse(store(2,true))
        assertTrue(scope.recentlyFull())
        assertTrue(store(2))
        assertNull(scope.fragment(key(1),2,"wifi"))
        assertArrayEquals(byteArrayOf(0),scope.fragment(key(0),2,"wifi"))
        assertTrue(scope.sourceStats().contains("undoHits=1"))
        assertEquals(1,scope.retainForUndo(listOf(key(0)),"wifi"))
        now=8_001
        assertFalse(scope.recentlyFull())
        assertTrue(store(3))
        assertTrue(store(4))
        assertNull(scope.fragment(key(0),2,"wifi"))
        assertEquals(1,scope.retainForUndo(listOf(key(4)),"wifi"))
        owner.constrainMedia(true)
        assertNull(scope.fragment(key(4),2,"wifi"))
        owner.clear()
    }

    @Test fun rollingWindowReclaimsOnlyPassedDemandBeyondRewind() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
        val scope=owner.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        val key=FiniteArchiveMetadataReuse.FragmentKey("a",0,1,"init",0,1_000_000,0)
        assertTrue(scope.rememberReplayFragment(key,byteArrayOf(1),20_000,1,ticket,"wifi",false))
        val next=key.copy(startUs=15_000_000)
        fun push(k:FiniteArchiveMetadataReuse.FragmentKey,at:Long) =
            scope.rememberReplayFragment(k,byteArrayOf(2),20_000,1,ticket,"wifi",true,at)
        assertFalse(push(next,10_999_999))
        assertFalse(push(next.copy(discontinuity=1),11_000_000))
        assertFalse(push(next.copy(initDigest="other"),11_000_000))
        assertTrue(push(next,11_000_000))
        assertNull(scope.fragment(key,1,"wifi"))
        assertArrayEquals(byteArrayOf(2),scope.fragment(next,1,"wifi"))
        owner.clear()
    }

    @Test fun cachedBytesCanMaintainButCannotEnterTheNextTier(){
        val mb=1024L*1024
        fun cap(heap:Long,stored:Long,available:Long=2048,wide:Boolean=true) =
            FiniteArchiveMetadataReuse.replayBudget(available*mb,heap*mb,true,wide,stored*mb)/mb
        assertEquals(64L,cap(330,56))
        assertEquals(48L,cap(330,48))
        assertEquals(48L,cap(250,40))
        assertEquals(250*mb/16,FiniteArchiveMetadataReuse.replayBudget(2048*mb,250*mb,true,true,32*mb))
        assertEquals(32L,cap(299,24,wide=false))
        assertEquals(16L,cap(330,56,800))
        assertEquals(8L,cap(128,64))
    }

    @Test fun nearLookaheadCanReplaceOnlyMoreDistantSpeculationOnSameNetwork() {
        val owner = FiniteArchiveMetadataReuse(replaySnapshots=true) { 1L }
        val scope = owner.scope("ua","auth","ent")
        val ticket = scope.fragmentTicket()!!
        fun key(i:Int) = FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
        fun store(i:Int, optional:Boolean=true, network:String="n", position:Long?=0L) =
            scope.rememberReplayFragment(key(i),byteArrayOf(1),500,2L,ticket,network,optional,position)
        assertTrue(store(7,false))
        assertTrue(store(6))
        assertFalse(store(8))
        assertFalse(store(3,network="other"))
        assertFalse(store(3,position=null))
        assertTrue(store(3))
        assertNull(scope.fragment(key(6),2L,"n"))
        assertNotNull(scope.fragment(key(7),2L,"n"))
        assertNotNull(scope.fragment(key(3),2L,"n"))
        owner.clear()
    }

    @Test fun shrinkKeepsRequestedOldestReplayFragmentButStillEnforcesCap() {
        val owner = FiniteArchiveMetadataReuse(replaySnapshots=true) { 1L }
        val scope = owner.scope("ua","auth","ent")
        val ticket = scope.fragmentTicket()!!
        fun key(i:Int) = FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
        for (i in 0..1) assertTrue(scope.rememberReplayFragment(key(i),byteArrayOf(i.toByte()),500,
            2L,ticket,"wifi",true))
        assertArrayEquals(byteArrayOf(0),scope.fragment(key(0),1L,"wifi"))
        assertNull(scope.fragment(key(1),2L,"wifi"))
        assertNull(scope.fragment(key(0),1L,"other"))
        assertNull(scope.fragment(key(0),0L,"wifi"))
        owner.clear()
    }

    @Test fun aSmallerTierKeepsTheImminentProgrammeAheadOfAReservedCamera() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }
        val scope = cache.scope("ua", "auth", "ent")
        val ticket = checkNotNull(scope.fragmentTicket())
        val broadcast = FiniteArchiveMetadataReuse.FragmentKey("programme", 0, 2, "main", 7_000, 6_000, 0)
        val onboard = FiniteArchiveMetadataReuse.FragmentKey("onboard", 0, 2, "driver", 2_000, 6_000, 0)
        val payload = byteArrayOf(1, 2)
        assertTrue(scope.rememberReplayFragment(broadcast, payload, 500, 4, ticket, "wifi", false, programme = true))
        assertTrue(scope.rememberReplayFragment(onboard, payload, 500, 4, ticket, "wifi", false))
        scope.playbackPosition(1_000)
        assertEquals(setOf(0), scope.prioritizeCamera(listOf(onboard), 4, "wifi"))
        assertNull(scope.fragment(onboard.copy(uri = "not-resident"), 2, "wifi"))
        assertArrayEquals(payload, scope.fragment(broadcast, 2, "wifi"))
        assertNull(scope.fragment(onboard, 4, "wifi"))
        cache.clear()
    }

    @Test fun onlyForegroundReadPromotesLookaheadAfterPlayheadPasses() {
        for (background in listOf(false,true)) {
            val owner = FiniteArchiveMetadataReuse(replaySnapshots=true) { 1L }
            val scope = owner.scope("ua","auth","ent")
            val ticket = scope.fragmentTicket()!!
            fun key(i:Int) = FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
            fun store(i:Int) = scope.rememberReplayFragment(key(i),byteArrayOf(1),500,1L,ticket,"n",true,1000L)
            assertTrue(store(0))
            assertNotNull(scope.fragmentHit(key(0),1L,"n",optional=background))
            assertEquals(background,store(1))
            owner.clear()
        }
    }

    @Test fun onlyFirstDemandPromotesAnOptionalEntryAndDistantWorkHonorsCapacity() {
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){ 1L }
        val scope=owner.scope("ua","auth","ent")
        val key=FiniteArchiveMetadataReuse.FragmentKey("m",0,1,"init",0,1000,0)
        val cap=FiniteArchiveMetadataReuse.BASE_FRAGMENT_BYTES
        assertNull(scope.fragment(key,cap,"n"))
        assertTrue(scope.rememberReplayFragment(key,byteArrayOf(3,4),500,cap,scope.fragmentTicket()!!,"n",true,0L))
        assertTrue(scope.canWarmDistant(cap-2))
        assertFalse(scope.canWarmDistant(cap-1))
        assertNotNull(scope.fragmentHit(key,cap,"n",true))
        assertTrue(scope.sourceStats().contains("promotions=0"))
        repeat(2){assertNotNull(scope.fragment(key,cap,"n"))}
        assertTrue(scope.sourceStats().contains("promotedBytes=2 promotions=1 deferredGroups=1"))
        assertTrue(scope.sourceStats().contains("prefetchedStoredBytes=2 prefetchedInspectedBytes=0"))
        val first = checkNotNull(scope.fragmentHit(key, cap, "n")).usage
        val reread = checkNotNull(scope.fragmentHit(key, cap, "n")).usage
        scope.consumedSources(arrayOf(first, reread))
        assertTrue(scope.sourceStats().contains("prefetchedStoredBytes=2 prefetchedInspectedBytes=2"))
        val picker=scope.withWarmReceipt().first
        assertFalse(picker.canPreparePicker(key,100L))
        assertTrue(picker.canPreparePicker(key.copy(uri="new",length=-1L),100L))
        assertFalse(picker.canPreparePicker(key.copy(uri="large",length=101L),100L))
    }

    @Test fun expandedCacheRequiresBothMemoryMarginsAndWideGraphForLargestTier() {
        val mb=1024L*1024
        assertEquals(32*mb,FiniteArchiveMetadataReuse.replayBudget(1024*mb,320*mb,true))
        assertEquals(32*mb,FiniteArchiveMetadataReuse.replayBudget(1024*mb,320*mb,false))
        assertEquals(64*mb,FiniteArchiveMetadataReuse.replayBudget(2048*mb,448*mb,true,true))
        assertEquals(32*mb,FiniteArchiveMetadataReuse.replayBudget(2048*mb,448*mb,false,true))
        assertEquals(32*mb,FiniteArchiveMetadataReuse.replayBudget(2048*mb,448*mb,true,false))
        assertEquals(48,FiniteArchiveMetadataReuse.entryLimit(64*mb))
        assertEquals(36,FiniteArchiveMetadataReuse.entryLimit(48*mb))
        assertEquals(48*mb,FiniteArchiveMetadataReuse.replayBudget(1536*mb,288*mb,true,true))
        assertEquals(64*mb,FiniteArchiveMetadataReuse.replayBudget(2048*mb,384*mb,true,true))
        assertEquals(16*mb,FiniteArchiveMetadataReuse.replayBudget(800*mb,320*mb,true))
        assertEquals(8*mb,FiniteArchiveMetadataReuse.replayBudget(1024*mb,128*mb,true))
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){ 1L }
        val scope=owner.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        fun key(i:Int)=FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
        fun put(i:Int,position:Long?=null)=scope.rememberReplayFragment(key(i),byteArrayOf(1),500,
            32*mb,ticket,"n",i!=0,position)
        for (i in 0..23) assertTrue(put(i))
        assertFalse(put(24,1000L))
        assertTrue(put(24,2000L))
        assertNotNull(scope.fragment(key(0),32*mb,"n"))
        assertNull(scope.fragment(key(1),32*mb,"n"))
        owner.clear()
    }

    @Test fun warmReceiptCannotRemainCurrentAcrossAccountReplacementOrClear(){
        val cache=FiniteArchiveMetadataReuse()
        val (_,first)=cache.scope("agent","account1","entitlement").withWarmReceipt()
        assertTrue(first.isCurrent())
        cache.scope("agent","account1","entitlement")
        assertTrue(first.isCurrent())
        val (_,second)=cache.scope("agent","account2","entitlement").withWarmReceipt()
        assertFalse(first.isCurrent());assertTrue(second.isCurrent())
        cache.clear();assertFalse(second.isCurrent())
    }

    @Test fun warmInitializationReceiptRequiresActualValidationAndExactNetworkAndGeneration() {
        val cache=FiniteArchiveMetadataReuse{100L}
        val scope=cache.scope("ua","token","entitlement")
        val (warm,receipt)=scope.withWarmReceipt()
        val key=FiniteArchiveMetadataReuse.InitKey("fixture",0,3)
        assertTrue(warm.rememberInit(key,byteArrayOf(1,2,3),1000,true,"wifi"))
        val expected=scope.expectingReceipt(receipt)
        expected.initializationHit(key,networkScope="mobile")!!.confirmValidated("mobile")
        expected.initializationHit(key,speculative=true,networkScope="wifi")!!.confirmValidated("wifi")
        val candidate=expected.initializationHit(key,networkScope="wifi")!!
        assertEquals(0,receipt.consumedInitializations())
        candidate.confirmValidated("mobile")
        assertEquals(0,receipt.consumedInitializations())
        candidate.confirmValidated("wifi")
        candidate.confirmValidated("wifi")
        assertEquals(1,receipt.consumedInitializations())
        val second=key.copy(offset=4)
        assertTrue(warm.rememberInit(second,byteArrayOf(4,5,6),1000,true,"wifi"))
        val stale=expected.initializationHit(second,networkScope="wifi")!!
        cache.clear()
        stale.confirmValidated("wifi")
        assertEquals(1,receipt.consumedInitializations())
    }

    @Test fun explicitPickerInvalidationRetainsConsumedOrdinaryAndFragmentEpoch(){
        val cache=FiniteArchiveMetadataReuse{200L}
        val scope=cache.scope("ua","token","entitlement")
        val unused=FiniteArchiveMetadataReuse.InitKey("unused",0,1)
        val consumed=unused.copy(uri="consumed")
        val ordinary=unused.copy(uri="ordinary")
        scope.rememberInit(unused,byteArrayOf(1),100,true)
        scope.rememberInit(consumed,byteArrayOf(2),100,true)
        assertArrayEquals(byteArrayOf(2),scope.initialization(consumed))
        scope.rememberInit(ordinary,byteArrayOf(3),100)
        val epoch=scope.fragmentTicket()
        cache.discardUnusedPickerWarmups()
        assertNull(scope.initialization(unused))
        assertArrayEquals(byteArrayOf(2),scope.initialization(consumed))
        assertArrayEquals(byteArrayOf(3),scope.initialization(ordinary))
        assertEquals(1L,cache.lookupTotals()["WARMED_INIT_DISCARDED"])
        assertEquals(epoch,scope.fragmentTicket())
    }
    @Test fun directInitProofIsBoundToExactFreshEntryAndNeverKeepsBorrowedBytes(){
        var now=0L
        val cache=FiniteArchiveMetadataReuse{now}
        val scope=cache.scope("ua","token","entitlement")
        val key=FiniteArchiveMetadataReuse.InitKey("init",0,3)
        val report=CmafBoxInspector.Report(null,emptyList(),emptyList(),emptyList(),emptyList(),false,emptyList())
        var inspections=0
        var inspectedBytes:ByteArray?=null
        fun inspect(bytes:ByteArray):FiniteArchiveMetadataReuse.DirectInitProof {
            inspectedBytes=bytes;inspections++
            return FiniteArchiveMetadataReuse.DirectInitProof(report,bytes.first().toString())
        }
        scope.rememberInit(key,byteArrayOf(1,2,3),100)
        assertEquals("1",scope.directInitProof(key,::inspect)?.digest)
        assertArrayEquals(byteArrayOf(0,0,0),inspectedBytes)
        assertEquals("1",scope.directInitProof(key,::inspect)?.digest)
        assertEquals(1,inspections)
        scope.rememberInit(key,byteArrayOf(2,2,2),100)
        assertEquals("2",scope.directInitProof(key,::inspect)?.digest)
        assertEquals(2,inspections)
        now=100
        assertNull(scope.directInitProof(key,::inspect))
        scope.rememberInit(key,byteArrayOf(3,3,3),100)
        assertNull(scope.directInitProof(key){ bytes->
            scope.rememberInit(key,byteArrayOf(4,4,4),100)
            inspect(bytes)
        })
        assertEquals("4",scope.directInitProof(key,::inspect)?.digest)
    }
    @Test fun delayedValidationDoesNotRefreshInitEvictionOrder() {
        val cache=FiniteArchiveMetadataReuse{100L}
        val scope=cache.scope("ua","token","entitlement")
        val (warm,receipt)=scope.withWarmReceipt()
        val keys=(0..11).map { FiniteArchiveMetadataReuse.InitKey("fixture",it.toLong(),1) }
        keys.take(11).forEach { warm.rememberInit(it,byteArrayOf(1),1000,true,"wifi") }
        val hit=scope.expectingReceipt(receipt).initializationHit(keys.first(),networkScope="wifi")!!
        keys.subList(1,11).forEach { assertNotNull(scope.initialization(it)) }
        hit.confirmValidated("wifi")
        assertEquals(1,receipt.consumedInitializations())
        scope.rememberInit(keys.last(),byteArrayOf(2),1000)
        assertNull(scope.initialization(keys.first()))
        assertNotNull(scope.initialization(keys[1]))
    }

    @Test fun delayedDirectProofDoesNotRefreshInitEvictionOrder() {
        val cache=FiniteArchiveMetadataReuse{100L}
        val scope=cache.scope("ua","token","entitlement")
        val keys=(0..11).map { FiniteArchiveMetadataReuse.InitKey("fixture",it.toLong(),1) }
        keys.take(11).forEach { scope.rememberInit(it,byteArrayOf(1),1000) }
        val report=CmafBoxInspector.Report(null,emptyList(),emptyList(),emptyList(),emptyList(),false,emptyList())
        assertNotNull(scope.directInitProof(keys.first()) {
            keys.subList(1,11).forEach { assertNotNull(scope.initialization(it)) }
            FiniteArchiveMetadataReuse.DirectInitProof(report,"proof")
        })
        scope.rememberInit(keys.last(),byteArrayOf(2),1000)
        assertNull(scope.initialization(keys.first()))
        assertNotNull(scope.initialization(keys[1]))
    }

    @Test fun delayedInitPublicationRetainsAbsoluteDeadlineAndNeverRevivesExpiredEntry(){
        var now=100L
        val cache=FiniteArchiveMetadataReuse{now}
        val scope=cache.scope("ua","token","entitlement")
        val key=FiniteArchiveMetadataReuse.InitKey("fixture",0,3)
        val raw=byteArrayOf(1,2,3)
        // Response originally expires at 150; parse/sidecar work delays publication.
        now=140L
        assertTrue(scope.rememberInitUntil(key,raw,150L))
        now=149L
        assertArrayEquals(raw,scope.initialization(key))
        now=150L
        assertNull(scope.initialization(key))
        assertFalse(scope.rememberInitUntil(key,raw,150L))
        assertFalse(scope.rememberInitUntil(key,raw,0L))
        assertNull(scope.initialization(key))
        // Pruning and insertion themselves may cross the original deadline.
        var first=true
        val crossing=FiniteArchiveMetadataReuse{if(first){first=false;149L}else 151L}
        val crossingScope=crossing.scope("ua","token","entitlement")
        assertFalse(crossingScope.rememberInitUntil(key,raw,150L))
        assertNull(crossingScope.initialization(key))
    }

    @Test fun metadataExpiryBoundTracksReplacementAndEarlierInsertion(){
        var now=100L
        val cache=FiniteArchiveMetadataReuse{now}
        val scope=cache.scope("ua","token","entitlement")
        val first=FiniteArchiveMetadataReuse.InitKey("fixture",0,1)
        val second=first.copy(offset=1)
        assertTrue(scope.rememberInitUntil(first,byteArrayOf(1),150))
        assertTrue(scope.rememberInitUntil(first,byteArrayOf(2),250))
        now=150
        assertArrayEquals(byteArrayOf(2),scope.initialization(first))
        assertTrue(scope.rememberInitUntil(second,byteArrayOf(3),175))
        now=175
        assertNull(scope.initialization(second))
        assertArrayEquals(byteArrayOf(2),scope.initialization(first))
        now=250
        assertNull(scope.initialization(first))
    }

    @Test fun exactAuthenticationGenerationAndExpiry(){
        var now=1000L
        val cache=FiniteArchiveMetadataReuse{now}
        val first=cache.scope("ua","token-a","entitlement")
        val key=FiniteArchiveMetadataReuse.InitKey("fixture",0L,3L)
        val bytes=byteArrayOf(1,2,3)
        first.rememberInit(key,bytes,5000)
        bytes.fill(0)
        val second=cache.scope("ua","token-a","entitlement")
        val borrowed=second.initialization(key)!!
        borrowed.fill(0)
        assertArrayEquals(byteArrayOf(1,2,3),second.initialization(key))
        assertNull(second.initialization(key.copy(offset=1)))
        now=6000
        assertNull(second.initialization(key))
        first.rememberInit(key,byteArrayOf(1,2,3),5000)
        val changed=cache.scope("ua","token-b","entitlement")
        assertNull(changed.initialization(key))
        first.rememberInit(key,byteArrayOf(1,2,3),5000)
        assertNull(changed.initialization(key))
        changed.rememberInit(key,byteArrayOf(1,2,3),5000)
        cache.clear()
        assertNull(changed.initialization(key))
        changed.rememberInit(key,byteArrayOf(1,2,3),5000)
        assertNull(cache.scope("ua","token-b","entitlement").initialization(key))
    }
    @Test fun groupHintRequiresAllCurrentInputsWithoutConsumingPicker() {
        var now=10L
        val cache=FiniteArchiveMetadataReuse { now }
        val scope=cache.scope("ua","token","entitlement")
        val (warm,receipt)=scope.withWarmReceipt()
        val a=FiniteArchiveMetadataReuse.FragmentKey("one",0,1,"init",0,1000,0)
        val b=a.copy(uri="two")
        val keys=listOf(a,b)
        scope.rememberFragment(a,byteArrayOf(1),1000,8)
        assertFalse(scope.hasFragments(keys,8,"wifi"))
        assertTrue(warm.rememberPickerFragment(b,byteArrayOf(2),500,8,warm.fragmentTicket(),"wifi"))
        val expected=scope.expectingReceipt(receipt)
        assertFalse(scope.hasFragments(keys,8,"wifi"))
        assertFalse(expected.hasFragments(keys,8,"mobile"))
        assertFalse(expected.hasFragments(keys,1,"wifi"))
        assertTrue(expected.hasFragments(keys,8,"wifi"))
        assertEquals(0,receipt.consumedFragments())
        now+=500
        assertFalse(expected.hasFragments(keys,8,"wifi"))
        cache.clear()
        assertFalse(scope.hasFragments(listOf(a),8,null))
    }

    @Test fun replayLookaheadCannotEvictDemandOrEscapeNetworkAndExpiry() {
        var now=100L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
        val scope=cache.scope("ua","auth","entitlement")
        val ticket=scope.fragmentTicket()!!
        val key=FiniteArchiveMetadataReuse.FragmentKey("https://fixture/one",0,4,"init-a",0,1000,0)
        val bytes=byteArrayOf(1,2,3,4)
        assertTrue(scope.rememberReplayFragment(key,bytes,1000,8,ticket,"wifi",false))
        val next=key.copy(uri="two")
        assertTrue(scope.rememberReplayFragment(next,bytes,1000,8,ticket,"wifi",true))
        assertFalse(scope.rememberReplayFragment(key.copy(uri="three"),bytes,1000,8,ticket,"wifi",true))
        assertTrue(scope.hasFragments(listOf(key,next),8,"wifi"))
        assertFalse(scope.hasFragments(listOf(key,next),8,"mobile"))
        assertNull(scope.fragment(next,8,"mobile"))
        assertArrayEquals(bytes,scope.fragment(next,8,"wifi"))
        now=1100L
        assertNull(scope.fragment(next,8,"wifi"))
        cache.clear()
        assertFalse(scope.rememberReplayFragment(next,bytes,1000,8,ticket,"wifi",true))
    }

    @Test fun clearFragmentsAreExactBoundedAndGenerationScoped(){
        var now=100L
        val cache=FiniteArchiveMetadataReuse{now}
        val scope=cache.scope("ua","auth","entitlement")
        val key=FiniteArchiveMetadataReuse.FragmentKey("https://fixture/one",0,4,"init-a",0,1000,0)
        val bytes=byteArrayOf(1,2,3,4)
        scope.rememberFragment(key,bytes,1000,8)
        bytes.fill(0)
        val borrowed=scope.fragment(key)!!
        borrowed.fill(0)
        assertArrayEquals(byteArrayOf(1,2,3,4),scope.fragment(key))
        assertNull(scope.fragment(key.copy(initDigest="init-b")))
        scope.rememberFragment(key.copy(uri="two"),byteArrayOf(5,6,7,8,9),1000,8)
        assertNull(scope.fragment(key))
        now=1100
        assertNull(scope.fragment(key.copy(uri="two")))
        scope.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8)
        val changed=cache.scope("ua","other","entitlement")
        assertNull(changed.fragment(key))
        scope.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8)
        assertNull(changed.fragment(key))
        changed.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8)
        changed.trimFragments()
        assertNull(changed.fragment(key))
        cache.clear()
    }
    @Test fun smallerOptionalLookupCannotEvictProgrammeOrRewindBeforeDemandShrinks() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }
        val scope = cache.scope("ua", "auth", "entitlement")
        val ticket = scope.fragmentTicket()!!
        val current = FiniteArchiveMetadataReuse.FragmentKey("current", 0, 4, "init", 1000, 1000, 0)
        val rewind = current.copy(uri = "rewind", startUs = 0)
        val bytes = byteArrayOf(1, 2, 3, 4)
        for (key in listOf(rewind, current)) {
            assertTrue(scope.rememberReplayFragment(key, bytes, 1000, 8, ticket, "wifi", false, programme = true))
        }
        assertArrayEquals(bytes, scope.fragment(current, 8, "wifi"))
        val before = cache.lookupSnapshot()
        assertNull(scope.fragmentHit(current, 4, "other", optional = true))
        assertNull(scope.fragmentHit(rewind, 2, "wifi", optional = true))
        assertNull(scope.fragmentHit(current.copy(uri = "absent"), 0, "wifi", optional = true))
        val delta = cache.lookupTotals(before)
        assertEquals(3L, delta["FRAGMENT_MISS"])
        assertEquals(0L, delta["FRAGMENT_COPY_OUT_BYTES"])
        assertEquals(8L, scope.pickerBudget())
        assertArrayEquals(bytes, scope.fragmentHit(current, 4, "wifi", optional = true)?.bytes)
        assertArrayEquals(bytes, scope.fragment(rewind, 8, "wifi"))
        assertArrayEquals(bytes, scope.fragment(current, 4, "wifi"))
        assertEquals(4L, scope.pickerBudget())
        assertNull(scope.fragment(rewind, 8, "wifi"))
        cache.clear()
    }

    @Test fun pressureInvalidatesInFlightPublicationAndShrinksReadBudget(){
        val cache=FiniteArchiveMetadataReuse{100L}
        val scope=cache.scope("ua","auth","entitlement")
        val key=FiniteArchiveMetadataReuse.FragmentKey("fixture",0,4,"init",0,1000,0)
        val ticket=scope.fragmentTicket()
        scope.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8,ticket)
        assertNotNull(scope.fragment(key))
        cache.constrainMedia(true)
        assertNull(scope.fragment(key))
        assertNull(scope.fragmentTicket())
        cache.constrainMedia(false)
        scope.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8,ticket)
        assertNull(scope.fragment(key))
        scope.rememberFragment(key,byteArrayOf(1,2,3,4),1000,8)
        assertNull(scope.fragment(key,2))
        cache.clear()
    }
    @Test fun redactedLookupTotalsDistinguishHitsMissesAndRetiredScopes() {
        val cache = FiniteArchiveMetadataReuse { 100L }
        val old = cache.scope("ua", "old", "entitlement")
        val key = FiniteArchiveMetadataReuse.InitKey("https://fixture/metadata", 0L, 3L)
        assertNull(old.initialization(key))
        old.rememberInit(key, byteArrayOf(1, 2, 3), 5000L)
        assertNotNull(old.initialization(key))
        cache.scope("ua", "new", "entitlement")
        assertNull(old.initialization(key))
        val totals = cache.lookupTotals()
        assertEquals(1L, totals.getValue("INIT_MISS"))
        assertEquals(1L, totals.getValue("INIT_HIT"))
        assertEquals(1L, totals.getValue("STALE_SCOPE"))
        assertFalse(totals.toString().contains("fixture"))
    }

    @Test fun noFreshnessReceiptDoesNotCountStaleOwnersOrManufactureHits() {
        val cache=FiniteArchiveMetadataReuse()
        val previous=cache.scope("ua","old","entitlement")
        previous.notePlaylistStoreNoFreshness(ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)
        val current=cache.scope("ua","new","entitlement")
        previous.notePlaylistStoreNoFreshness(ArchiveResponseFreshness.Outcome.INVALID_HEADERS)
        current.notePlaylistStoreNoFreshness(ArchiveResponseFreshness.Outcome.CACHE_CONTROL_DENIED)
        assertEquals(2L,cache.lookupTotals().getValue("PLAYLIST_STORE_NO_FRESHNESS"))
        assertEquals(1L, cache.lookupTotals().getValue("PLAYLIST_STORE_NO_FRESHNESS_MISSING_LIFETIME"))
        assertEquals(1L, cache.lookupTotals().getValue("PLAYLIST_STORE_NO_FRESHNESS_CACHE_CONTROL_DENIED"))
        assertEquals(0L, cache.lookupTotals().getValue("PLAYLIST_STORE_NO_FRESHNESS_INVALID_HEADERS"))
        assertEquals(0L,cache.lookupTotals().getValue("PLAYLIST_HIT"))
    }

    @Test fun serverFreshnessIsBoundedAndNeverOverridesNoStore(){
        fun ttl(vararg controls: String) = ArchiveResponseFreshness.evaluate(mapOf("Cache-Control" to controls.toList())).ttlMs
        assertEquals(0L,ttl("no-store, max-age=600"))
        assertEquals(0L,ttl("no-cache","max-age=30"))
        assertEquals(0L,ttl("private"))
        assertEquals(30_000L,ttl("max-age=100000"))
        assertEquals(0L, ttl("max-age=60", "max-age=0"))
        assertEquals(0L, ArchiveResponseFreshness.evaluate(
            mapOf("Cache-Control" to listOf("max-age=60"), "Age" to listOf("bad"))).ttlMs)
        assertEquals(5000L, ArchiveResponseFreshness.evaluate(
            mapOf("cache-control" to listOf("max-age=10"), "Age" to listOf("5"))).ttlMs)
        assertEquals(0L, ArchiveResponseFreshness.evaluate(
            mapOf("cache-control" to listOf("max-age=10"), "Age" to listOf("11"))).ttlMs)
    }

    @Test fun speculativeWarmupCountsFirstForegroundUseAndUnusedExpiryOnlyOnce() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse { now }
        val scope = cache.scope("ua","auth","entitlement")
        val key = FiniteArchiveMetadataReuse.InitKey("fixture",0,3)
        scope.rememberInit(key,byteArrayOf(1,2,3),1000,warmup=true)
        assertNotNull(scope.initialization(key,speculative=true))
        assertEquals(0L,cache.lookupTotals().getValue("WARMED_INIT_USED"))
        repeat(2){assertNotNull(scope.initialization(key))}
        assertEquals(1L,cache.lookupTotals().getValue("WARMED_INIT_USED"))
        val unused=key.copy(uri="another")
        scope.rememberInit(unused,byteArrayOf(1,2,3),1000,warmup=true)
        now=1100
        assertNull(scope.initialization(unused))
        assertEquals(1L,cache.lookupTotals().getValue("WARMED_INIT_DISCARDED"))
        cache.clear()
        assertEquals(1L,cache.lookupTotals().getValue("WARMED_INIT_DISCARDED"))
    }

    @Test fun groupSurvivesBudgetShrinkWithoutCountingSpeculativeHits() {
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
        val scope=cache.scope("ua","auth","ent")
        fun key(index:Int)=FiniteArchiveMetadataReuse.FragmentKey("group$index",0,1,"i",0,1000,0)
        repeat(4) {
            assertTrue(scope.rememberReplayFragment(key(it),byteArrayOf(it.toByte()),500,4,
                scope.fragmentTicket()!!,"wifi",true))
        }
        val keys=listOf(key(0),key(1))
        assertTrue(scope.hasFragments(keys,2,"wifi"))
        assertEquals(emptySet<Int>(),scope.prioritizeCamera(keys,2,"other"))
        assertEquals(setOf(0,1),scope.prioritizeCamera(keys,2,"wifi"))
        assertTrue(scope.sourceStats().contains("promotions=0"))
        assertArrayEquals(byteArrayOf(1),scope.fragment(key(1),2,"wifi"))
        assertArrayEquals(byteArrayOf(0),scope.fragment(key(0),2,"wifi"))
        assertNull(scope.fragment(key(2),2,"wifi"))
        assertNull(scope.fragment(key(3),2,"wifi"))
        assertTrue(scope.sourceStats().contains("promotions=2"))
        cache.clear()
    }

    @Test fun cameraProofAndPinRequireTheSameNetworkScopeAsTheRead() {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }.scope("ua", "auth", "ent")
        val key = FiniteArchiveMetadataReuse.FragmentKey("group", 0, 1, "i", 0, 1000, 0)
        val ticket = checkNotNull(scope.fragmentTicket())
        assertTrue(scope.rememberFragment(key, byteArrayOf(1), 500, 4, ticket))
        assertFalse(scope.hasCameraFragments(listOf(key), 4, "wifi"))
        assertTrue(scope.prioritizeCamera(listOf(key), 4, "wifi").isEmpty())
        assertTrue(scope.rememberReplayFragment(key, byteArrayOf(2), 500, 4, ticket, "wifi", false))
        assertTrue(scope.hasCameraFragments(listOf(key), 4, "wifi"))
        assertFalse(scope.hasCameraFragments(listOf(key), 4, "mobile"))
        assertArrayEquals(byteArrayOf(2), scope.fragmentHit(key, 4, "wifi", requireNetworkScope = true)?.bytes)
    }

    @Test fun imminentCamerasShareSpaceAndDoNotDisplacePlaybackOrOneAnother() {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("ua","auth","entitlement")
        val ticket = scope.fragmentTicket()!!
        val key = FiniteArchiveMetadataReuse.FragmentKey("main",0,4,"init",0,1000,0)
        val bytes = byteArrayOf(1,2,3,4)
        val later = key.copy(uri="later", startUs=4000L)
        val incoming = key.copy(uri="incoming")
        val other = key.copy(uri="other")
        assertTrue(scope.rememberReplayFragment(key,bytes,1000,8,ticket,"wifi",false,programme=true))
        assertTrue(scope.rememberReplayFragment(later,bytes,1000,8,ticket,"wifi",true))
        assertArrayEquals(bytes,scope.fragment(key,8,"wifi"))
        assertNull(scope.reserveEarly(incoming,ticket,"cell",4))
        assertNull(scope.reserveEarly(incoming,ticket,"wifi",5))
        val lease = checkNotNull(scope.reserveEarly(incoming,ticket,"wifi",4))
        assertNull(scope.reserveEarly(other,ticket,"wifi",4))
        assertTrue(scope.rememberReplayFragment(incoming,bytes,1000,8,ticket,"wifi",true,
            early=FiniteArchiveMetadataReuse.EarlyInput(ticket,bytes.size)))
        lease.close()
        assertNull(scope.reserveEarly(other,ticket,"wifi",4))
        assertArrayEquals(bytes,scope.fragment(key,8,"wifi"))
        assertArrayEquals(bytes,scope.fragment(incoming,8,"wifi"))
        assertNull(scope.fragment(later,8,"wifi"))
    }

    @Test fun lookaheadCannotSpendAnInflightCameraReservationButDemandCan() {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("ua","auth","entitlement")
        val ticket = scope.fragmentTicket()!!
        val main = FiniteArchiveMetadataReuse.FragmentKey("main",0,4,"init",0,1000,0)
        val later = main.copy(uri="later", startUs=4000L)
        val camera = main.copy(uri="incoming")
        val bytes = byteArrayOf(1,2,3,4)
        assertTrue(scope.rememberReplayFragment(main,bytes,1000,8,ticket,"wifi",false,programme=true))
        // A store alone must never authorize new reads. Only actual demand
        // supplies the current cache tier.
        assertNull(scope.reserveEarly(camera,ticket,"wifi",4))
        assertArrayEquals(bytes,scope.fragment(main,8,"wifi"))
        assertTrue(scope.canWarmDistant(4))
        val lease = checkNotNull(scope.reserveEarly(camera,ticket,"wifi",4))
        assertFalse(scope.canWarmDistant(1))
        assertFalse(scope.rememberReplayFragment(later,bytes,1000,8,ticket,"wifi",true))
        lease.close()
        assertTrue(scope.canWarmDistant(4))
        val next = checkNotNull(scope.reserveEarly(camera,ticket,"wifi",4))
        lease.close()
        assertFalse(scope.canWarmDistant(1))
        assertTrue(scope.rememberReplayFragment(later,bytes,1000,8,ticket,"wifi",false,programme=true))
        next.close()
        assertArrayEquals(bytes,scope.fragment(later,8,"wifi"))
        assertArrayEquals(bytes,scope.fragment(main,8,"wifi"))
    }

    @Test fun selectedEarlyBodyCanUseFundedHeadroomWithoutEvictingProgramme() {
        val mib = 1024L * 1024
        val budget = 32 * mib
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("ua","auth","entitlement")
        val ticket = scope.fragmentTicket()!!
        val main = FiniteArchiveMetadataReuse.FragmentKey("main",0,-1,"init",0,5_760_000,0)
        val camera = main.copy(uri="camera")
        val programme = List(8) { main.copy(uri="main-$it") }
        val recordedResident = 32_446_734
        val body = ByteArray(1_198_036) { 9 }
        for ((i,key) in programme.withIndex()) {
            val bytes = ByteArray(recordedResident / 8 + if (i == 7) recordedResident % 8 else 0)
            assertTrue(scope.rememberReplayFragment(key,bytes,1_000,budget,ticket,"wifi",false,programme=true))
        }
        scope.playbackPosition(980_000)
        scope.noteCameraEdit()
        assertNull(scope.fragment(camera,budget,"wifi")) // Record the programme's current tier.
        val healthy = NativeStitchingDeviceBudget.Headroom(false,false,4_096 * mib,512 * mib,400 * mib)
        assertNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket,healthy))
        checkNotNull(scope.reserveEarly(camera,ticket,"wifi",1_100_000)).use {
            val early = FiniteArchiveMetadataReuse.EarlyInput(ticket,body.size)
            assertFalse(scope.rememberReplayFragment(camera,body,1_000,budget,ticket,"wifi",true,early=early))
            assertNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket,healthy.copy(lowMemory=true)))
            assertNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket,healthy.copy(lowRam=true)))
            assertNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket,healthy.copy(jvmHeadroom=100*mib)))
            assertNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket-1,healthy))
            assertNull(scope.selectedEarlyCameraBudget(camera.copy(uri="other"),body.size,budget,ticket,healthy))
            val expanded = checkNotNull(scope.selectedEarlyCameraBudget(camera,body.size,budget,ticket,healthy))
            assertEquals(64*mib,expanded)
            assertTrue(scope.rememberReplayFragment(camera,body,1_000,expanded,ticket,"wifi",true,early=early))
            assertTrue(scope.hasCameraFragments(programme+camera,expanded,"wifi"))
            assertArrayEquals(body,scope.fragment(camera,expanded,"wifi"))
        }
    }

    @Test fun pickerAndEarlyDownloadCompeteForOneReservationAndReleaseOnCancellation() {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("ua","auth","entitlement")
        val ticket = scope.fragmentTicket()!!
        val main = FiniteArchiveMetadataReuse.FragmentKey("main",0,4,"init",0,1000,0)
        val camera = main.copy(uri="incoming", length=-1)
        val other = camera.copy(uri="other")
        val bytes = byteArrayOf(1,2,3,4)
        assertTrue(scope.rememberReplayFragment(main,bytes,1000,8,ticket,"wifi",false,programme=true))
        assertArrayEquals(bytes,scope.fragment(main,8,"wifi"))
        val (picker, receipt) = scope.withWarmReceipt()
        assertNull(picker.reservePicker(camera,ticket,"wifi",8,5))
        val lease = checkNotNull(picker.reservePicker(camera,ticket,"wifi",8,4))
        assertNull(scope.reserveEarly(camera,ticket,"wifi",1))
        assertNull(scope.reserveEarly(other,ticket,"wifi",1))
        assertNull(picker.reservePicker(other,ticket,"wifi",8,1))
        assertFalse(scope.canWarmDistant(1))
        lease.close()
        checkNotNull(scope.reserveEarly(other,ticket,"wifi",4)).use {
            assertNull(picker.reservePicker(camera,ticket,"wifi",8,4))
        }
        checkNotNull(picker.reservePicker(camera,ticket,"wifi",8,4)).use {
            assertTrue(picker.rememberPickerFragment(camera,bytes,1000,8,ticket,"wifi"))
        }
        assertNull(picker.reservePicker(camera,ticket,"wifi",8,4))
        assertArrayEquals(bytes,scope.expectingReceipt(receipt).fragment(camera,8,"wifi"))
        receipt.retireReads()
        assertNull(picker.reservePicker(other,ticket,"wifi",8,1))
    }

    @Test fun companionMetadataCannotResetARetiredReceipt() {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("ua","auth","entitlement")
        val receipt = scope.withWarmReceipt().second
        val first = receipt.masterRead
        assertTrue(receipt.nextMetadataLane())
        assertFalse(first === receipt.masterRead)
        receipt.retireReads()
        assertFalse(receipt.nextMetadataLane())
    }

    @Test fun pickerCanReplaceDistantLookaheadAndOnlyExactForegroundCanJoin() {
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true) { 100L }
        val scope=cache.scope("ua","auth","entitlement")
        val ticket=scope.fragmentTicket()!!
        val key=FiniteArchiveMetadataReuse.FragmentKey("one",0,4,"init",0,1000,0)
        val bytes=byteArrayOf(1,2,3,4)
        val optional=key.copy(uri="later",startUs=4000L)
        assertTrue(scope.rememberReplayFragment(key,bytes,1000,8,ticket,"wifi",false))
        assertTrue(scope.rememberReplayFragment(optional,bytes,1000,8,ticket,"wifi",true))
        val (warm,receipt)=scope.withWarmReceipt()
        val chosen=key.copy(uri="chosen")
        val reader=scope.expectingReceipt(receipt)
        fun source(k:FiniteArchiveMetadataReuse.FragmentKey,network:String) =
            PickerFragmentTransfer.Source(k,network,"camera",540,"variant",123L)
        val request=source(chosen,"wifi")
        val read=checkNotNull(warm.beginPicker(request,ticket,1200L))
        assertNull(read.take(8L) { 0L })
        assertTrue(warm.rememberPickerFragment(chosen,bytes,1000,8,ticket,"wifi"))
        read.finish()
        assertNull(reader.pickerTransfer(source(chosen,"cell"),ticket))
        assertNull(reader.pickerTransfer(source(key,"wifi"),ticket))
        assertNull(scope.pickerTransfer(request,ticket))
        assertSame(read,reader.pickerTransfer(request,ticket))
        assertNull(scope.fragment(chosen,8,"wifi"))
        assertArrayEquals(bytes,reader.fragment(chosen,8,"wifi"))
        assertEquals(1,receipt.consumedFragments())
        assertArrayEquals(bytes,scope.fragment(key,8,"wifi"))
        assertNull(scope.fragment(optional,8,"wifi"))
        cache.clear()
        assertNull(reader.pickerTransfer(request,ticket))
    }

    @Test fun pickerCannotDisplaceForegroundOrPublishExpiredMedia() {
        val cache = FiniteArchiveMetadataReuse { 100L }
        val scope = cache.scope("ua","auth","entitlement")
        val (warm, receipt) = scope.withWarmReceipt()
        val key = FiniteArchiveMetadataReuse.FragmentKey("one",0,4,"init",0,1000,0)
        val bytes = byteArrayOf(1,2,3,4)
        scope.rememberFragment(key,bytes,1000,8)
        val second = key.copy(uri="two")
        assertFalse(warm.rememberPickerFragment(second,bytes,1000,6,warm.fragmentTicket(),"wifi"))
        assertFalse(warm.rememberPickerFragment(second,bytes,0,8,warm.fragmentTicket(),"wifi"))
        assertFalse(receipt.hasPreparedFragment)
        assertArrayEquals(bytes,scope.fragment(key))
        cache.clear()
    }

    @Test fun pickerCompositionBorrowsOnlyItsFreshExactParentAndTransfersOnce() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua", "auth", "entitlement")
        val (warm, receipt) = scope.withWarmReceipt()
        val (_, unrelated) = scope.withWarmReceipt()
        val key = FiniteArchiveMetadataReuse.FragmentKey("chosen", 0, 4, "init", 0, 1_000, 0)
        val companion = key.copy(uri = "companion")
        val incumbent = key.copy(uri = "programme")
        val bytes = byteArrayOf(1, 2, 3, 4)
        val forbidden = androidx.media3.datasource.DataSource.Factory { error("The local cache test cannot open the origin") }
        val access = PickerArchiveAccess(forbidden, mapOf(key to 4, companion to 4, incumbent to 4))
        val staging = scope.expectingReceipt(receipt, access)
        val wrongOwner = scope.expectingReceipt(unrelated, access)
        val ticket = checkNotNull(warm.fragmentTicket())
        assertTrue(scope.rememberReplayFragment(incumbent, bytes, 500, 12, ticket, "wifi", false))
        assertEquals(mapOf(incumbent to 4), scope.residentCameraInputs(listOf(incumbent), 4, "wifi", System.nanoTime()))
        assertNull(scope.residentCameraInputs(listOf(incumbent), 3, "wifi", System.nanoTime()))
        assertNull(scope.residentCameraInputs(listOf(incumbent), 4, "mobile", System.nanoTime()))
        assertTrue(warm.rememberPickerFragment(key, bytes, 100, 12, ticket, "wifi"))
        assertTrue(warm.rememberPickerFragment(companion, bytes, 100, 12, ticket, "wifi"))
        assertNull(wrongOwner.fragmentHit(key, 12, "wifi"))
        assertNull(staging.fragmentHit(key, 12, "mobile"))
        assertNull(staging.fragmentHit(key, 12, "wifi", maxCopyBytes = 3))
        assertNull(staging.fragmentHit(key.copy(startUs = 1_000L), 12, "wifi"))
        assertNull(staging.activeTransfers())
        val preview = checkNotNull(staging.fragmentHit(key, 12, "wifi"))
        assertArrayEquals(bytes, preview.bytes)
        preview.bytes.fill(0)
        assertNull(staging.fragmentHit(key, 12, "wifi"))
        assertArrayEquals(bytes, staging.fragmentHit(incumbent, 12, "wifi")?.bytes)
        assertThrows(IllegalStateException::class.java) { access.activate() }
        assertEquals(2, receipt.residentFragments("wifi"))
        assertEquals(0, receipt.consumedFragments())
        now = 201L
        assertNull(staging.fragmentHit(companion, 12, "wifi"))
        assertTrue(warm.rememberPickerFragment(key, bytes, 100, 12, ticket, "wifi"))
        assertTrue(warm.rememberPickerFragment(companion, bytes, 100, 12, ticket, "wifi"))
        assertArrayEquals(bytes, staging.fragmentHit(companion, 12, "wifi")?.bytes)
        assertTrue(access.complete())
        access.activate()
        assertThrows(IllegalStateException::class.java) { access.activate() }
        assertArrayEquals(bytes, staging.fragmentHit(key, 12, "wifi")?.bytes)
        assertArrayEquals(bytes, staging.fragmentHit(companion, 12, "wifi")?.bytes)
        assertEquals(2, receipt.consumedFragments())
        assertEquals(0, receipt.residentFragments("wifi"))
        val cancelled = scope.expectingReceipt(receipt, PickerArchiveAccess(forbidden, mapOf(key to 4)))
        assertTrue(warm.rememberPickerFragment(key, bytes, 100, 12, ticket, "wifi"))
        receipt.retireReads()
        assertNull(cancelled.fragmentHit(key, 12, "wifi"))
        cache.clear()
    }

    @Test fun demandEvictsSpeculationBeforeOlderDemand() {
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){1L}
        val scope=cache.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        fun key(i:Int)=FiniteArchiveMetadataReuse.FragmentKey("m$i",0,1,"init",i*1000L,1000,0)
        for(i in 0..2) assertTrue(scope.rememberReplayFragment(key(i),byteArrayOf(1),500,2L,ticket,"n",i==1))
        assertNotNull(scope.fragmentHit(key(0),2L,"n"))
        assertNull(scope.fragmentHit(key(1),2L,"n"))
        assertNotNull(scope.fragmentHit(key(2),2L,"n"))
    }

}
