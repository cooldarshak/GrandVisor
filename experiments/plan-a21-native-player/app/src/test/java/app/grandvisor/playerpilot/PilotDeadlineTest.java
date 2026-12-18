package app.grandvisor.playerpilot;
import org.junit.Test;
import static org.junit.Assert.*;
public class PilotDeadlineTest {
    @Test public void stopsAtExactDeadlineButNeverAfterCompletion(){
        long deadline=PilotDeadline.after(1000,35000);
        assertFalse(PilotDeadline.expired(false,35999,deadline));
        assertTrue(PilotDeadline.expired(false,36000,deadline));
        assertFalse(PilotDeadline.expired(true,40000,deadline));
    }
    @Test public void nativeStageCannotExtendOuterBudget(){
        assertEquals(9000,PilotDeadline.boundedStage(1000,36000,"NATIVE_CODEC_CONFIGURE"));
        assertEquals(36000,PilotDeadline.boundedStage(33000,36000,"NATIVE_CODEC_DELETE"));
        assertEquals(36000,PilotDeadline.boundedStage(1000,36000,"INVALID"));
    }
    @Test public void newStageGetsIndependentBudget(){
        assertEquals(11000,PilotDeadline.after(1000,10000));
        assertEquals(40000,PilotDeadline.after(20000,20000));
    }
}
