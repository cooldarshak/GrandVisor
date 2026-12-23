package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MapSectorCacheTest {
    private val posts = listOf(Corner(3, .9f, 0f), Corner(1, .1f, 0f), Corner(2, .3f, 0f))

    @Test fun onlyLocalYellowsProjectPathsAndLevelChangesReuseTheirGeometry() {
        var queries = 0
        var builds = 0
        val cache = MapSectorCache(posts, { x, _ -> queries++; x }) { from, to ->
            builds++
            Pair(from, to)
        }
        val yellow = mapOf(1 to 1)
        for (track in TrackCondition.values()) {
            val flags = FlagPicture(track, if (track == TrackCondition.CLEAR) emptyMap() else yellow)
            assertTrue(cache.visible(flags).isEmpty())
        }
        assertEquals(0, queries)
        assertEquals(0, builds)

        val first = cache.visible(FlagPicture(TrackCondition.CLEAR, yellow)).getValue(1)
        assertEquals(.1f to .3f, first)
        assertEquals(1, builds)
        val next = cache.visible(FlagPicture(TrackCondition.CLEAR, mapOf(1 to 2, 3 to 1, 88 to 1)))
        assertSame(first, next.getValue(1))
        assertEquals(.9f to 1.1f, next.getValue(3))
        assertFalse(88 in next)
        assertEquals(2, builds)
        assertEquals(posts.size, queries)
        assertTrue(cache.visible(FlagPicture(TrackCondition.RED, yellow)).isEmpty())
        assertSame(first, cache.visible(FlagPicture(TrackCondition.CLEAR, yellow)).getValue(1))
    }

    @Test fun incompleteCircuitCannotProduceAFlagPath() {
        val cache = MapSectorCache<Unit>(posts.take(1), { x, _ -> x }) { _, _ -> error("unexpected path") }
        assertTrue(cache.visible(FlagPicture(TrackCondition.CLEAR, mapOf(3 to 1))).isEmpty())
    }
}
