package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PrebuiltCameraCutTest {
    @Test fun prebuildChecksTheActualReadFrontierAndKeepsReachableInnerEntries() {
        val start = 1_998_720_000L
        val end = start + 5_760_000L
        val position = 1_998_497_000L
        val renderer = 1_998_960_000L
        val inner = start + 1_920_000L
        assertFalse(prebuiltWindowHasUnreadEntry(start, end, position, renderer, -1, emptyList()))
        assertTrue(prebuiltWindowHasUnreadEntry(start, end, position, renderer, -1, listOf(inner)))
        assertFalse(prebuiltWindowHasUnreadEntry(start, end, position, renderer, inner, listOf(inner)))
        assertFalse(prebuiltWindowHasUnreadEntry(start, end, position, inner, -1, listOf(inner, end)))
        assertTrue(prebuiltWindowHasUnreadEntry(end, end + 5_760_000L, position, inner, -1, emptyList()))
    }

    @Test fun parkedDraftOnlyReusesPreviouslyParsedLanesUnderExactAuthority() {
        val graph = Any()
        val donor = Any()
        val first = Any()
        val second = Any()
        val key = PrebuiltCameraCut.Window(1,"net",0,1920000,2)
        val closed = mutableListOf<Long>()
        var refunded = 0
        val store = PrebuiltCameraCut({ 100L }) { closed.add(it) }
        fun parked(id: Long) {
            assertFalse(store.prepare(key) {
                val draft = PrebuiltCameraCut.Draft(key,graph,1,donor,id,AutoCloseable { refunded++ },3300L)
                draft.record(0,PrebuiltCameraCut.Input(ByteArray(54),first,2000L))
                assertEquals(2000L,draft.until)
                assertTrue(draft.lanes[0]!!.bytes.isEmpty())
                assertTrue(store.park(draft))
                null
            })
            assertFalse(store.contains(key))
        }
        parked(61L)
        assertFalse(store.prepare(key) {
            assertNull(store.resume(key,graph,1,donor,listOf(Any(),second)))
            null
        })
        assertEquals(1,refunded)
        parked(62L)
        assertTrue(store.prepare(key) {
            val draft = requireNotNull(store.resume(key,graph,1,donor,listOf(first,second)))
            assertFalse(draft.matches(key,graph,2,donor,listOf(first,second),100L))
            assertFalse(draft.matches(key,Any(),1,donor,listOf(first,second),100L))
            assertFalse(draft.matches(key,graph,1,Any(),listOf(first,second),100L))
            assertFalse(draft.matches(key,graph,1,donor,listOf(first,second),2000L))
            draft.record(1,PrebuiltCameraCut.Input(ByteArray(46),second,3000L))
            assertEquals(100L,draft.bytes)
            assertFalse(store.park(draft))
            Triple(draft.handle,draft.lanes.filterNotNull(),draft.reservation)
        })
        assertEquals(62L,store.adopt(key,listOf(first,second)){true})
        parked(63L)
        store.clear()
        assertEquals(3,refunded)
        assertEquals(listOf(61L,63L),closed)
    }

    @Test fun onlyNewestEligibleWakeRunsAndFailureDoesNotStrandWorker() {
        val scheduled = mutableListOf<Runnable>()
        val calls = mutableListOf<Int>()
        val worker = LatestCutWorker { scheduled.add(it) }
        assertEquals(0L, worker.submit { calls.add(1); error("optional build failed") })
        assertEquals(1L, worker.submit { calls.add(2) })
        assertEquals(1L, worker.submit { calls.add(3) })
        scheduled.single().run()
        assertEquals(listOf(1, 3), calls)
        assertEquals(0L, worker.submit { calls.add(4) })
        scheduled.last().run()
        assertEquals(listOf(1, 3, 4), calls)
    }

    @Test fun replacedRollingPreparationDoesNotChargeTheRetryWindow() {
        var now = 100L
        val scheduled = mutableListOf<Runnable>()
        val worker = LatestCutWorker { scheduled.add(it) }
        val retry = RollingLayoutRetry { now }
        worker.submit {}
        worker.submit { retry.start(1L) }
        worker.submit {}
        scheduled.single().run()
        assertTrue(retry.canStart(1L))

        worker.submit {
            assertTrue(retry.start(1L))
            assertFalse(retry.start(1L))
        }
        now = 500L
        scheduled.last().run()
        now = 3_699L
        assertFalse(retry.canStart(1L))
        assertTrue(retry.canStart(2L))
        assertTrue(retry.start(2L))
        now = 6_899L
        assertTrue(retry.canStart(2L))
    }

    @Test fun onlyIdenticalFailedInputsAreThrottled() {
        val retry = CutRetry()
        val owner = Any()
        retry.result(owner, 100L, false)
        assertTrue(retry.deferred(owner, 499L))
        assertFalse(retry.deferred(Any(), 101L))
        assertFalse(retry.deferred(owner, 500L))
        retry.result(owner, 501L, true)
        assertFalse(retry.deferred(owner, 502L))
    }

    @Test fun stagingNeedsOneEncodedTailAndNeverMovesProgramme() {
        val lane = PrebuiltCameraCut.Lane("main", "init", 1, 540, 960, 90000L)
        val w = PrebuiltCameraCut.Window(1L,"net",0L,1920000L,1,listOf(lane),"main")
        assertTrue(w.compatible(2))
        assertFalse(w.compatible(3))
        assertFalse(w.copy(vacantIndex=0).compatible(2))
        assertFalse(w.copy(programme="other").compatible(2))
        assertNotEquals(w, w.copy(lanes=listOf(lane.copy(mediaSequence=1L))))
        assertNotEquals(w, w.copy(lanes=listOf(lane.copy(timescale=1L))))
    }

    @Test fun revocationDuringBindDefersNativeCloseUntilFinalBorrowOutsideLock() {
        val token = Any()
        val w = PrebuiltCameraCut.Window(1L, "net", 0L, 1920000L)
        var retired = 0
        lateinit var store: PrebuiltCameraCut
        store = PrebuiltCameraCut({ 100L }) {
            assertFalse(Thread.holdsLock(store))
            retired++
            true
        }
        fun stage() = store.prepare(w) {
            Triple(12L, listOf(PrebuiltCameraCut.Input(ByteArray(1),token,2000L)), AutoCloseable {})
        }
        assertTrue(stage())
        assertEquals(0L,store.adopt(w,listOf(token)) {
            store.clear()
            assertEquals(0,retired)
            true
        })
        assertEquals(1,retired)
        assertTrue(stage())
        store.clear()
        assertEquals(2,retired)
    }

    @Test fun nonTailArrivalPreservesEveryOutputCellAndNeverAcceptsTwoNewDrivers() {
        for (count in listOf(2,4,6,8,10)) {
            val store = PrebuiltCameraCut({ 100L }) { true }
            val lanes = List(count) { PrebuiltCameraCut.Lane("driver-$it","digest-$it",1,540) }
            val stage = PrebuiltCameraCut.Window(1L,"network",0L,1920000L,count-1,lanes.dropLast(1),"driver-0")
            try {
                assertTrue(store.prepare(stage) { Triple(1L,stage.lanes.map {
                    PrebuiltCameraCut.Input(byteArrayOf(1),Any(),2000L)
                },AutoCloseable {}) })
                for (insert in lanes.indices) {
                    val order = stage.lanes.toMutableList().apply { add(insert, lanes.last()) }
                    val requested = stage.copy(incumbents=count, lanes=order, vacantIndex=count)
                    val binding = requireNotNull(store.resolve(requested))
                    assertEquals(insert,binding.changed)
                    assertEquals(lanes,binding.encodedToRequested.map { order[it] })
                    val geometry = NativeClearArchiveJob.Geometry(960,540,listOf(1),listOf(1),
                        order.indices.map { HevcTizenGridComposer.CellSelection(it,2,it,0) })
                    val remapped = binding.cells(geometry)
                    remapped.cells.forEachIndexed { index, cell ->
                        assertEquals(order[index], lanes[cell.feedIndex])
                        assertEquals(index,cell.outputColumn)
                        assertEquals(2,cell.sourceTileIndex)
                    }
                    assertNull(store.resolve(requested.copy(lanes=order.map {
                        if (it == lanes.first()) it.copy(label="other") else it
                    })))
                    assertNull(store.resolve(requested.copy(outputWidthLimit=123)))
                    assertNull(store.resolve(requested.copy(startUs=1L)))
                }
            } finally { store.clear() }
        }
    }

    @Test fun arrivalCursorRejectsGapsDuplicatesAndOverflow() {
        assertTrue(contiguousArrival(7,7,3))
        assertFalse(contiguousArrival(7,6,3))
        assertFalse(contiguousArrival(7,8,3))
        assertFalse(contiguousArrival(7,7,0))
        assertFalse(contiguousArrival(Int.MAX_VALUE,Int.MAX_VALUE,1))
    }

    @Test fun rejectedBuildKeepsBothVerifiedWindows() {
        val store = PrebuiltCameraCut({ 100L }) { true }
        val token = Any()
        val first = PrebuiltCameraCut.Window(5L,"net",0L,1920000L)
        val second = first.copy(startUs=1920000L)
        try {
            for (w in listOf(first,second)) assertTrue(store.prepare(w) {
                Triple(1L+w.startUs,listOf(PrebuiltCameraCut.Input(byteArrayOf(1),token,2000L)),AutoCloseable {})
            })
            assertFalse(store.prepare(first.copy(startUs=3840000L)) { null })
            assertTrue(store.contains(first))
            assertTrue(store.contains(second))
        } finally { store.clear() }
    }

    @Test fun unchangedCountStillRequiresOrderedSourceAndCodecIdentity() {
        val store = PrebuiltCameraCut({100L}) { true }
        val a = PrebuiltCameraCut.Lane("A","init",1,540)
        val b = a.copy(label="B")
        val window = PrebuiltCameraCut.Window(1L,"net",0L,1920000L,2,listOf(a,b))
        val tokens = listOf(Any(),Any())
        try {
            assertTrue(store.prepare(window) { Triple(11L,tokens.map {
                PrebuiltCameraCut.Input(byteArrayOf(1),it,2000L)
            },AutoCloseable {}) })
            for (other in listOf(listOf(b,a),listOf(a,b.copy(height=720)),
                listOf(a,b.copy(discontinuity=2)),listOf(a,b.copy(initDigest="changed")))) {
                val changed = window.copy(lanes=other)
                assertFalse(store.contains(changed))
                assertEquals(0L,store.adopt(changed,tokens) { error("wrong layout") })
            }
            assertEquals(11L,store.adopt(window,tokens) { true })
        } finally { store.clear() }
    }

    @Test fun adoptionNeedsTheExactWindowAndOrderedResidentEntries() {
        val closed = mutableListOf<Long>()
        val store = PrebuiltCameraCut({ 100L }) { closed.add(it) }
        val window = PrebuiltCameraCut.Window(5L,"net",8_000L,5_000L)
        val one = Any()
        val two = Any()
        var released = 0
        val inputs = listOf(one,two).map { PrebuiltCameraCut.Input(ByteArray(1),it,2_000L) }
        try {
            assertTrue(store.prepare(window) { Triple(17L,inputs,AutoCloseable { released++ }) })
            assertFalse(store.prepare(window) { error("already staged") })
            for (stale in listOf(window.copy(network="other"),window.copy(scope=9L),window.copy(startUs=9_000L)))
                assertEquals(0L,store.adopt(stale,listOf(one,two)) { error("stale window") })
            assertEquals(0L,store.adopt(window,listOf(two,one)) { error("reordered") })
            assertEquals(0L,store.adopt(window,listOf(one,Any())) { error("cache entry changed") })
            assertEquals(17L,store.adopt(window,listOf(one,two)) { it==17L })
            assertEquals(1,released)
            assertTrue(closed.isEmpty())
        } finally { store.clear() }
    }

    @Test fun expiredIncompatibleAndRevokedCutsRetireExactlyOnce() {
        var now = 100L
        val closed = mutableListOf<Long>()
        val store = PrebuiltCameraCut({ now }) { closed.add(it) }
        val window = PrebuiltCameraCut.Window(5L,"net",8_000L,5_000L)
        val owner = Any()
        var released = 0
        fun build(id: Long, expiry: Long) = Triple(id,
            listOf(PrebuiltCameraCut.Input(ByteArray(1),owner,expiry)),AutoCloseable { released++ })
        try {
            assertTrue(store.prepare(window) { build(1L,1_000L) })
            now=1_001L
            assertEquals(0L,store.adopt(window,listOf(owner)) { error("expired entry") })
            assertTrue(store.prepare(window) { build(2L,4_000L) })
            assertEquals(0L,store.adopt(window,listOf(owner)) { false })
            assertFalse(store.prepare(window) {
                store.clear()
                build(3L,4_000L)
            })
            assertEquals(listOf(1L,2L,3L),closed)
            assertEquals(3,released)
        } finally { store.clear() }
    }
}
