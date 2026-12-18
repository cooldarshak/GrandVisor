package app.grandvisor.probe;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;

public class WorkerFailsafeTest {
    @Test public void blockedJournalCannotDelayHardDeadlineOrCauseASecondRetirement() throws Exception {
        AtomicLong now=new AtomicLong(500);
        AtomicLong phase=new AtomicLong();
        AtomicInteger exits=new AtomicInteger();
        Object journal=new Object();
        CountDownLatch writing=new CountDownLatch(1), unblock=new CountDownLatch(1);
        Thread stuck=new Thread(()->{
            synchronized (journal) {
                writing.countDown();
                try { unblock.await(10,TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        stuck.start();
        try {
            assertTrue(writing.await(5,TimeUnit.SECONDS));
            for(long ms:new long[]{0,Long.MAX_VALUE,8000,10000,15000,18000,20000,22000,35000,55000}) {
                now.set(500);
                phase.set(ms);
                WorkerFailsafe guard=new WorkerFailsafe(now::get,phase::get,exits::incrementAndGet);
                now.set((ms==0||ms==Long.MAX_VALUE?20500:ms)+2999);
                assertTrue(guard.poll());
                now.incrementAndGet();
                assertFalse(guard.poll());
                assertFalse(guard.poll());
                assertTrue(stuck.isAlive());
            }
            assertEquals(10,exits.get());
        } finally {
            unblock.countDown();
            stuck.join(5000);
        }
    }

    @Test public void exportAndInterruptionHaveBoundedCleanupEvenWhenPlaybackIsFinished() {
        for(long budget:new long[]{3000,10000}) {
            AtomicLong now=new AtomicLong(20);
            AtomicInteger exits=new AtomicInteger();
            WorkerFailsafe guard=new WorkerFailsafe(now::get,()->25,exits::incrementAndGet);
            guard.terminal(budget);
            now.set(19+budget);
            guard.terminal(budget);
            assertTrue(guard.poll());
            now.incrementAndGet();
            assertFalse(guard.poll());
            assertEquals(1,exits.get());
        }
    }

    @Test public void releasedGuardCannotRetireNewWorker() {
        AtomicLong now=new AtomicLong(20);
        AtomicLong phase=new AtomicLong(50);
        WorkerFailsafe guard=new WorkerFailsafe(now::get,phase::get,()->fail("stale process exit"));
        phase.set(5000);
        now.set(3050);
        assertTrue(guard.poll());
        guard.close();
        now.set(10_000);
        assertFalse(guard.poll());
    }
}
