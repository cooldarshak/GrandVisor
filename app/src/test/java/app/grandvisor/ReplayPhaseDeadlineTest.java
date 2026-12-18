package app.grandvisor;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReplayPhaseDeadlineTest {
    @Test public void latePhaseCannotConcealThePreviousTimeoutBetweenWatchdogPolls() {
        for (long budget : new long[]{10000,15000,18000,20000,22000,35000,55000}) {
            ReplayPhaseDeadline timer = new ReplayPhaseDeadline();
            assertEquals("SETUP",timer.stage());
            assertTrue(timer.enter("Waiting for output surface",0,15000));
            assertTrue(timer.enter("Arm",14999,budget));
            long end=14999+budget;
            assertFalse(timer.expired(end-1));
            assertTrue(timer.expired(end));
            assertFalse(timer.enter("Retiring output",end,10000));
            assertFalse(timer.enter("Complete",end+149,10000));
            assertEquals("Arm",timer.stage());
        }
    }

    @Test public void retirementBudgetIncludesSlowJournalReadback() {
        ReplayPhaseDeadline timer = new ReplayPhaseDeadline();
        assertTrue(timer.enter("Final arm",10,35000));
        assertTrue(timer.enter("Retiring output",35009,10000));
        assertFalse(timer.expired(45008));
        assertTrue(timer.expired(45009));
        assertThrows(IllegalArgumentException.class,()->new ReplayPhaseDeadline().enter("bad",1,0));
    }
}
