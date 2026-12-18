package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OvertakeProviderTest {
    @Test fun acceptsDriverTimestampCountAndDeduplicates(){
        val json=JSONObject("""{"Overtakes":{"1":{"0":{"Timestamp":"2026-12-05T10:00:00Z","count":1}},"44":[{"Timestamp":"2026-12-05T10:00:01Z","count":2}]}}""")
        val hints=OvertakeProvider.read(json)
        assertEquals(setOf("1","44"),hints.map{it.driver}.toSet())
        val log=OvertakeHintLog();log.add(json);log.add(json)
        assertEquals(2,log.snapshot().size)
        assertEquals(hints.toSet(),OvertakeProvider.read(requireNotNull(OvertakeProvider.normalized(json))).toSet())
    }
    @Test fun malformedAndMissingTopic(){
        assertTrue(OvertakeProvider.read(JSONObject("""{"Overtakes":{"1":[{"Timestamp":"bad","count":1}]}}""")).isEmpty())
        assertNull(OvertakeProvider.archivePath(JSONObject("{}")))
        assertEquals("OvertakeSeries.jsonStream",OvertakeProvider.archivePath(JSONObject("""{"Feeds":{"OvertakeSeries":{"StreamPath":"OvertakeSeries.jsonStream"}}}""")))
        assertNull(OvertakeProvider.archivePath(JSONObject("""{"Feeds":{"OvertakeSeries":{"StreamPath":"../other.jsonStream"}}}""")))
    }
    @Test fun directDriverDeltaIsAcceptedWithoutInventingAnOpponent(){
        val row=JSONObject("""{"Overtakes":{"1":{"Timestamp":"2026-12-05T10:00:00Z","Count":2}}}""")
        assertEquals(2,OvertakeProvider.read(row).single().count)
    }
    @Test fun timestampOffsetsAndUtcWithoutSuffix(){
        val row=JSONObject("""{"Overtakes":{"1":[{"Timestamp":"2026-12-05T10:00:00Z","count":1},{"Timestamp":"2026-12-05T05:00:00-05:00","count":1},{"Timestamp":"2026-12-05T10:00:00","count":1}]}}""")
        val hints=OvertakeProvider.read(row)
        assertEquals(3,hints.size)
        assertEquals(1,hints.map{it.utc}.distinct().size)
    }
}
