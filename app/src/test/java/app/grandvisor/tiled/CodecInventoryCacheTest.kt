package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class CodecInventoryCacheTest {
    @Test fun inventoryIsBoundedAndInvalidatedOnPlatformTimeAndRejection() {
        val cache = CodecInventoryCache<String>(100)
        var calls = 0
        fun read(platform: String, time: Long) = cache.get(platform, time) { calls++; listOf("codec") }
        read("os1", 10); read("os1", 109)
        assertEquals(1, calls)
        read("os1", 110); read("os2", 111); read("os2", 100)
        assertEquals(4, calls)
        cache.invalidate(); read("os2", 101)
        assertEquals(5, calls)
        read("", 102); read("", 103)
        assertEquals(7, calls)
    }

    @Test fun exactWitnessRequiresEveryFieldAndCanBeRejected() {
        val cache = ObservedCodecWitnessCache(1)
        val key = ObservedCodecKey("os", "codec", 1, 2, 1920, 1080, 30.0.toBits(), false, "surface")
        assertFalse(cache.contains(key))
        cache.recordActualOutput(key)
        assertTrue(cache.contains(key))
        listOf(key.copy(profile = 2), key.copy(level = 3), key.copy(width = 1919),
            key.copy(height = 1079), key.copy(fpsBits = 60.0.toBits()), key.copy(secure = true),
            key.copy(output = "texture"), key.copy(platform = "os2"), key.copy(codec = "other"))
            .forEach { assertFalse(cache.contains(it)) }
        cache.reject(key)
        assertFalse(cache.contains(key))
        cache.recordActualOutput(key)
        cache.recordActualOutput(key.copy(codec = "other"))
        assertFalse(cache.contains(key))
        cache.invalidate()
        assertFalse(cache.contains(key.copy(codec = "other")))
    }
}
