package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TowerTextWidthCacheTest {
    @Test fun repeatedLabelsDoNotRequireRepeatedNativeMeasurement() {
        val cache = TowerTextWidthCache()
        var calls = 0
        fun measure(): Float { calls++; return calls.toFloat() }
        assertEquals(1f, cache.width("LAST", 12f, true, ::measure))
        assertEquals(1f, cache.width("LAST", 12f, true, ::measure))
        assertEquals(1, calls)
        assertEquals(2f, cache.width("LAST", 14f, true, ::measure))
        assertEquals(3f, cache.width("LAST", 12f, false, ::measure))
        assertEquals(4f, cache.width("BEST", 12f, true, ::measure))
        assertEquals(4, calls)
    }

    @Test fun nestedMeasurementAndHashCollisionsNeverMutateResidentWidths() {
        val cache = TowerTextWidthCache(3)
        // Distinct strings with identical JVM hash codes exercise the equality check.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        cache.width("Aa", 8f, false) {
            cache.width("BB", 8f, false) { 2f }
            1f
        }
        cache.width("Aa", 8f, true) { 3f }
        repeat(100) {
            assertEquals(1f, cache.width("Aa", 8f, false) { error("lost original width") })
            assertEquals(2f, cache.width("BB", 8f, false) { error("lost nested width") })
            assertEquals(3f, cache.width("Aa", 8f, true) { error("lost bold width") })
        }
        assertEquals(3, cache.entries())
    }

    @Test fun baselineCachesOnlyExactStylesAndReusesAcrossTextChanges() {
        val cache = TowerTextWidthCache()
        for (size in listOf(12f, 12.5f)) for (bold in listOf(false,true)) for (scale in listOf(1f,.5f)) {
            val offset = -size * scale + if (bold) 1f else 0f
            assertEquals(offset,cache.baseline(size,bold,scale) { offset })
            repeat(60) { assertEquals(offset,cache.baseline(size,bold,scale) { error("duplicate font query") }) }
        }
    }

    @Test fun evictsOldWidthsAndNeverRetainsUnboundedStrings() {
        val cache = TowerTextWidthCache(2)
        cache.width("first", 8f, false) { 1f }
        cache.width("second", 8f, false) { 2f }
        assertEquals(1f, cache.width("first", 8f, false) { error("cache miss") })
        cache.width("third", 8f, false) { 3f }
        assertEquals(2, cache.entries())
        assertEquals(9f, cache.width("second", 8f, false) { 9f })
        assertEquals(2, cache.entries())
    }

    @Test fun fullTowerChurnReusesExactWidthsWithinBoundedStorage() {
        for (limit in listOf(1,9,96,512)) {
            val cache = TowerTextWidthCache(limit)
            var reads = 0
            repeat(200) { tick ->
                repeat(22) { car ->
                    val text = ((car * 13 + tick) % 320).toString()
                    val size = if (tick % 40 < 20) 8f else 9f
                    val bold = car % 3 == 0
                    val expected = text.toInt() + size + (if (bold) 0.5f else 0f)
                    assertEquals(expected, cache.width(text,size,bold) { reads++; expected })
                    assertEquals(expected, cache.width(text,size,bold) { error("immediate miss") })
                }
            }
            assertTrue(cache.entries() <= limit)
            if (limit == 512) assertTrue(reads < 4000)
        }
    }
}
