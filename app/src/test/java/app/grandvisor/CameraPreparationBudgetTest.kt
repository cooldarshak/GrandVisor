package app.grandvisor

import app.grandvisor.tiled.PublishedMediaWindow
import org.junit.Assert.*
import org.junit.Test

class CameraPreparationBudgetTest {
    @Test fun withdrawnOrExpiredPairDoesNotBuyAnotherSlot() {
        val owner=Any()
        val budget=CameraPreparationBudget()
        fun grant()=budget.viewport(owner,1,100,false,false,true,false,1,4,9,true)
        assertEquals(2,grant())
        assertEquals(0,budget.viewport(owner,1,101,false,false,false,false,1,4,9,true))
        budget.observed(owner,1,2,102)
        assertEquals(1,budget.limit(owner,1,103,false,false,true,false,1,4,9))
        assertEquals(2,grant())
        val late=101L+PickerWarmSelectionPolicy.PICKER_BUDGET_MS*1_000_000L
        budget.observed(owner,1,2,late)
        assertEquals(1,budget.limit(owner,1,late,false,false,true,false,1,4,9))
    }

    @Test fun workloadProofGrowsOneAtATimeAndRevokesOnPressureOrOutputChange() {
        val budget = CameraPreparationBudget()
        val owner = Any()
        fun limit(tv: Boolean = false, small: Boolean = false, steady: Boolean = true,
                  pressure: Boolean = false, visible: Int = 3, spare: Int = 6, epoch: Long = 1) =
            budget.limit(owner,epoch,100,tv,small,steady,pressure,visible,spare,9)
        assertEquals(1,limit())
        budget.observed(owner,1,2,100)
        assertEquals(1,limit())
        (1..4).forEach { budget.observed(owner,1,it,100) }
        assertEquals(4,limit())
        assertEquals(2,limit(tv=true))
        assertEquals(1,limit(visible=9))
        assertEquals(0,limit(visible=10))
        assertEquals(0,limit(tv=true,steady=false))
        assertEquals(0,limit(tv=true,spare=0))
        assertEquals(1,limit(spare=0))
        assertEquals(1,limit(epoch=2))
        assertEquals(0,limit(tv=true,small=true))
        assertEquals(0,limit(pressure=true))
        assertEquals(1,limit())
    }

    @Test fun slowestPublishedTrackAndExpiryBoundPrediction() {
        val programme = PublishedMediaWindow(1_000,18_000)
        val driver = PublishedMediaWindow(1_000,11_000)
        fun lead(vararg samples: PublishedMediaWindow) =
            PublishedMediaWindow.lead(10_000,samples.toList(),350)
        assertEquals(7_650L,lead(programme))
        assertEquals(650L,lead(programme,driver))
        assertEquals(0L,lead(programme,driver.copy(firstMs=10_001)))
        assertEquals(0L,lead(programme,driver.copy(endMs=10_349)))
        assertEquals(0L,lead())
    }

    @Test fun explicitBulkAdmissionNeedsProofAndRoom() {
        fun allowed(room: Int, qualified: Int, reads: Int = 0) =
            PickerPredecode.eligible(2,0,room,3,3,1,15_000L,1f,false,false,reads,qualified)
        assertFalse(allowed(2,1))
        assertFalse(allowed(1,2))
        assertTrue(allowed(2,2))
        assertFalse(allowed(2,2,8))
    }
}
