package app.grandvisor.cast.local
import androidx.media3.common.PlaybackException
import org.junit.Assert.*
import org.junit.Test

class BakedLiveWindowRecoveryBudgetTest {
    @Test fun duplicateReadyCannotResetRecoveryAndRateLimitSpansCycles(){
        val budget=BakedLiveWindowRecoveryBudget()
        val error=PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        assertTrue(budget.tryRecover(error,true,0))
        assertFalse(budget.tryRecover(error,true,6000))
        budget.ready()
        assertTrue(budget.tryRecover(error,true,6000))
        budget.ready()
        assertFalse(budget.tryRecover(error,true,12000))
        budget.notReady();budget.ready()
        assertTrue(budget.tryRecover(error,true,12000))
        budget.notReady();budget.ready()
        assertFalse(budget.tryRecover(error,true,18000))
        assertTrue(budget.tryRecover(error,true,60000))
        assertFalse(budget.tryRecover(error,true,59000))
    }
    @Test fun repeatedNonReadyDoesNotRenewUntilActualReadyAndWindowExpires(){
        val budget=BakedLiveWindowRecoveryBudget()
        val error=PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        budget.ready()
        assertTrue(budget.tryRecover(error,true,1000))
        budget.notReady()
        budget.notReady()
        assertFalse(budget.tryRecover(error,true,6000))
        budget.ready()
        assertTrue(budget.tryRecover(error,true,6000))
        budget.notReady()
        budget.ready()
        assertTrue(budget.tryRecover(error,true,11000))
        budget.notReady()
        budget.ready()
        assertFalse(budget.tryRecover(error,true,60999))
        assertTrue(budget.tryRecover(error,true,61000))
        assertFalse(budget.tryRecover(error,true,61000))
    }
    @Test fun otherErrorsAndUnapprovedRouteNeverRecover(){
        val budget=BakedLiveWindowRecoveryBudget()
        assertFalse(budget.tryRecover(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,false,0))
        assertFalse(budget.tryRecover(PlaybackException.ERROR_CODE_IO_UNSPECIFIED,true,1))
    }
}
