package app.grandvisor.playerpilot;

import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=36)
public class PilotJournalTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    private JSONObject result() throws Exception {
        return new JSONObject().put("result","COMPLETE_SCREEN_ONLY").put("arms",new JSONArray().put("observed"));
    }

    @Test public void watchdogPersistsEachInterruptedPhaseAndNeverAcceptsLateCompletion() throws Exception {
        for (String stage:new String[]{"WAITING_FOR_SURFACE","FIXTURE_SETUP","OPEN_FIXTURE test",
            "RUST ARM 1 test","MEDIA3 ARM 2 test","MEDIA3_CREATE_CONFIGURE_PREPARE",
            "MEDIA3_DECODE","MEDIA3_RELEASE","SURFACE_RELEASE","REPORT_PUBLICATION"}) {
            File dir=temp.newFolder();
            PilotJournal journal=new PilotJournal(dir,PilotJournal::save);
            journal.snapshot(result());
            journal.stage(stage,10_000);
            JSONObject reopened=new PilotJournal(dir,PilotJournal::save).readPrevious();
            assertEquals(stage,reopened.getString("lastStage"));
            assertEquals("IN_PROGRESS",reopened.getString("result"));
            assertFalse(journal.stopIfExpired(journal.deadline-1));
            assertTrue(journal.stopIfExpired(journal.deadline));
            assertThrows(IllegalStateException.class,()->journal.complete(result()));
            journal.abort("USER_STOP");
            JSONObject saved=journal.readPrevious();
            assertEquals("INCOMPLETE",saved.getString("result"));
            assertEquals("WATCHDOG_TIMEOUT",saved.getString("reason"));
            assertEquals(stage,saved.getString("lastStage"));
            assertEquals(1,saved.getJSONArray("arms").length());
        }
    }

    @Test public void blockedAndroidCommitCannotHoldTheIndependentWorkerGuard() throws Exception {
        File dir=temp.newFolder();
        java.util.concurrent.CountDownLatch blocked=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean delay=new AtomicBoolean(false);
        PilotJournal journal=new PilotJournal(dir,(file,bytes)->{
            if(delay.get()){
                blocked.countDown();
                try { release.await(10,java.util.concurrent.TimeUnit.SECONDS); }
                catch(InterruptedException e){ throw new IOException(e); }
                throw new IOException("injected stalled report");
            }
            PilotJournal.save(file,bytes);
        });
        journal.stage("REPORT_PUBLICATION",10000);
        java.util.concurrent.atomic.AtomicLong now=new java.util.concurrent.atomic.AtomicLong(journal.deadline-1);
        java.util.concurrent.CountDownLatch retired=new java.util.concurrent.CountDownLatch(1);
        app.grandvisor.probe.WorkerFailsafe guard=new app.grandvisor.probe.WorkerFailsafe(
            now::get,()->journal.deadline,retired::countDown);
        delay.set(true);
        JSONObject finalReport=result().put("surfaceReleased",true);
        java.util.concurrent.FutureTask<Void> commit=new java.util.concurrent.FutureTask<>(()->{
            journal.complete(finalReport);
            return null;
        });
        new Thread(commit,"pilot-stalled-commit").start();
        try {
            assertTrue(blocked.await(5,java.util.concurrent.TimeUnit.SECONDS));
            now.set(journal.deadline+3000);
            guard.start();
            assertTrue(retired.await(3,java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(commit.isDone());
            JSONObject saved=new PilotJournal(dir,PilotJournal::save).readPrevious();
            assertEquals("IN_PROGRESS",saved.getString("result"));
            assertEquals("REPORT_PUBLICATION",saved.getString("lastStage"));
        } finally {
            release.countDown();
            guard.close();
        }
        java.util.concurrent.ExecutionException error=assertThrows(java.util.concurrent.ExecutionException.class,
            ()->commit.get(3,java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(error.getCause() instanceof IllegalStateException);
    }

    @Test public void timeoutWinsEvenBeforeWatchdogThreadPolls() throws Exception {
        PilotJournal journal=new PilotJournal(temp.newFolder(),PilotJournal::save);
        journal.stage("MEDIA3_DECODE",1000);
        ShadowSystemClock.advanceBy(Duration.ofMillis(1001));
        assertThrows(IllegalStateException.class,()->journal.stage("MEDIA3_RELEASE",10_000));
        assertEquals("MEDIA3_DECODE",journal.readPrevious().getString("lastStage"));
        assertEquals("WATCHDOG_TIMEOUT",journal.readPrevious().getString("reason"));
    }

    @Test public void terminalRequiresRetiredSurfaceAndExactReportOnDisk() throws Exception {
        PilotJournal journal=new PilotJournal(temp.newFolder(),PilotJournal::save);
        JSONObject report=result();
        journal.stage("SURFACE_RELEASE",10_000);
        journal.snapshot(report);
        assertThrows(IllegalStateException.class,()->journal.complete(report));
        assertEquals("IN_PROGRESS",journal.readPrevious().getString("result"));
        journal.stage("REPORT_PUBLICATION",10_000);
        assertThrows(IllegalStateException.class,()->journal.complete(report));
        journal.complete(report.put("surfaceReleased",true));
        assertEquals("COMPLETE_SCREEN_ONLY",journal.readPrevious().getString("result"));
        assertFalse(journal.stopIfExpired(Long.MAX_VALUE));
    }

    @Test public void exportMustIncludeTheExactArchiveTail() throws Exception {
        File files=temp.newFolder();
        PilotJournal journal=new PilotJournal(new File(files,"pilot-run"),PilotJournal::save);
        journal.snapshot(result());
        journal.abort("USER_STOP");
        java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
        byte[] hash=PilotExport.publish(files,out);
        byte[] content=out.toByteArray();
        assertTrue(PilotExport.matches(new java.io.ByteArrayInputStream(content),hash));
        assertFalse(PilotExport.matches(new java.io.ByteArrayInputStream(content,0,content.length-1),hash));
        content[content.length-1]^=1;
        assertFalse(PilotExport.matches(new java.io.ByteArrayInputStream(content),hash));
        assertEquals("INCOMPLETE",journal.readPrevious().getString("result"));
    }

    @Test public void failedPublicationCannotMarkCompletion() throws Exception {
        for (String fault:new String[]{"denied","full","truncated","stale","timeout"}) {
            AtomicBoolean inject=new AtomicBoolean();
            PilotJournal journal=new PilotJournal(temp.newFolder(),(file,bytes)->{
                if (!inject.getAndSet(false)) { PilotJournal.save(file,bytes); return; }
                switch(fault) {
                    case "denied": throw new SecurityException("denied");
                    case "full": throw new IOException("full");
                    case "truncated": PilotJournal.save(file,Arrays.copyOf(bytes,bytes.length-1)); break;
                    case "stale": break;
                    case "timeout":
                        ShadowSystemClock.advanceBy(Duration.ofMillis(10_001));
                        PilotJournal.save(file,bytes);
                        break;
                }
            });
            journal.snapshot(result());
            journal.stage("REPORT_PUBLICATION",10_000);
            inject.set(true);
            assertThrows(RuntimeException.class,()->journal.complete(result().put("surfaceReleased",true)));
            journal.abort("REPORT_FAILURE");
            JSONObject saved=journal.readPrevious();
            assertEquals("INCOMPLETE",saved.getString("result"));
            assertEquals(fault.equals("timeout")?"WATCHDOG_TIMEOUT":"REPORT_FAILURE",saved.getString("reason"));
        }
    }

    @Test public void partialNativeLineCannotGrantExtraTime() throws Exception {
        for(String phase:new String[]{"NATIVE_SURFACE_ACQUIRE","NATIVE_EXTRACTOR_OPEN","NATIVE_CODEC_CREATE",
            "NATIVE_CODEC_CONFIGURE","NATIVE_CODEC_START","NATIVE_DECODE","NATIVE_FIRST_FRAME_RELEASE_REQUEST",
            "NATIVE_CODEC_STOP","NATIVE_CODEC_DELETE"}) {
            PilotJournal journal=new PilotJournal(temp.newFolder(),PilotJournal::save);
            journal.stage("RUST ARM 1 test",35000);
            long outer=journal.deadline;
            long now=SystemClock.elapsedRealtime();
            java.nio.file.Files.write(journal.events().toPath(),("native elapsedMs=50 "+phase).getBytes(),
                java.nio.file.StandardOpenOption.APPEND);
            assertFalse(journal.stopIfExpired(now));
            assertEquals(outer,journal.deadline);
            java.nio.file.Files.write(journal.events().toPath(),new byte[]{10},java.nio.file.StandardOpenOption.APPEND);
            assertFalse(journal.stopIfExpired(now));
            assertEquals(now+PilotDeadline.nativeBudget(phase),journal.deadline);
            assertTrue(journal.stopIfExpired(journal.deadline));
            assertEquals(phase,journal.readPrevious().getString("lastNativeStage"));
        }
    }
}
