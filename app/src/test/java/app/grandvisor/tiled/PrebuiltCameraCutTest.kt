package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PrebuiltCameraCutTest {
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
