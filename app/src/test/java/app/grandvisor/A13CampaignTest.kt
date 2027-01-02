package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class A13CampaignTest {
    @Test fun orderedReplayCoversEveryStage() {
        val plan = A13Campaign.plan()
        assertEquals((1..12).map { "A13.$it" }, plan.map { it.experiment }.distinct())
        assertEquals(listOf(0,8,16,22), (1..4).map { A13Campaign.limit(it,22) })
        assertEquals(5, A13Campaign.limit(2,5))
        assertEquals(3, plan.count { it.director })
        assertEquals(1_740_000L, A12Campaign.replayStartMs(false,false,7_200_000))
        plan.forEach { assertEquals(it, A12Case.from(it.json())) }
    }
}
