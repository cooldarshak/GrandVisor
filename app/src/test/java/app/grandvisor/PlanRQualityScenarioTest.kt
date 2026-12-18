package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanRQualityScenarioTest {
    @Test fun choosesOnlyAdvertisedDifferentExactHeight(){
        assertEquals(VideoQuality.P720,PlanRQualityScenario.alternate(1080,
            listOf(VideoQuality.AUTO,VideoQuality.P540,VideoQuality.P720,VideoQuality.P1080)))
        assertNull(PlanRQualityScenario.alternate(720,listOf(VideoQuality.AUTO,VideoQuality.P720)))
        assertEquals(VideoQuality.P1080,PlanRQualityScenario.alternate(720,listOf(VideoQuality.P1080)))
    }
}
