package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayAtlasLayoutTest {
    @Test fun boundedAndGutterSeparated() {
        val sizes = List(22) { (12 + it % 4 * 3) to (8 + it % 5 * 2) }
        val layout = requireNotNull(OverlayAtlasLayout.pack(sizes))
        assertTrue(layout.bytes <= OVERLAY_SPRITE_BYTE_BUDGET)
        assertEquals(layout, OverlayAtlasLayout.pack(sizes))
        layout.regions.forEachIndexed { i, a ->
            assertEquals(sizes[i], a.width to a.height)
            assertTrue(a.x >= 1 && a.y >= 1 && a.x+a.width < layout.side && a.y+a.height < layout.side)
            for (j in 0 until i) {
                val b = layout.regions[j]
                assertTrue(a.x+a.width+2 <= b.x || b.x+b.width+2 <= a.x ||
                    a.y+a.height+2 <= b.y || b.y+b.height+2 <= a.y)
            }
        }
    }
    @Test fun failsClosedForOversizedOrImpossiblePage() {
        assertNull(OverlayAtlasLayout.pack(listOf(1024 to 16)))
        assertNull(OverlayAtlasLayout.pack(List(5) { 512 to 512 }))
        assertNull(OverlayAtlasLayout.pack(List(129) { 1 to 1 }))
        assertNull(OverlayAtlasLayout.pack(listOf(0 to 10)))
        assertNull(OverlayAtlasLayout.pack(listOf(Int.MAX_VALUE to 10)))
        assertNull(OverlayAtlasLayout.pack(emptyList()))
        assertNull(OverlayAtlasLayout.pack(listOf(8 to 8),8))
    }
}
