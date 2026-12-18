package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class HudMapBackgroundBudgetTest {
    @Test fun animatedLayersShareExistingBudget(){
        assertTrue(hudMapBackgroundFits(512,320,false))
        assertTrue(hudMapBackgroundFits(400,400,true))
        assertFalse(hudMapBackgroundFits(512,512,true))
        assertFalse(hudMapBackgroundFits(1024,200,false))
        assertFalse(hudMapBackgroundFits(0,200,false))
    }
}
