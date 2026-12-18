package app.grandvisor.probe;

import java.util.function.LongSupplier;

/**
 * Last resort for a dedicated diagnostic process. Reads only monotonic time
 * and volatile deadlines, never the journal, its monitor, a codec or the UI.
 * The ordinary watchdog gets three seconds to preserve an interruption.
 */
public final class WorkerFailsafe {
    private final LongSupplier clock;
    private final LongSupplier phaseDeadline;
    private final Runnable retire;
    private final long setupDeadline;
    private long terminalDeadline;
    private boolean closed;

    public WorkerFailsafe(LongSupplier clock, LongSupplier phaseDeadline, Runnable retire) {
        this.clock=clock;
        this.phaseDeadline=phaseDeadline;
        this.retire=retire;
        setupDeadline=Math.addExact(clock.getAsLong(),20_000);
    }

    public void start() {
        new Thread(()->{
            while (poll()) {
                try { Thread.sleep(200); }
                catch (InterruptedException ignored) { /* only close() retires this guard */ }
            }
        },"isolated-player-failsafe").start();
    }

    /** Arm once, before cleanup, export or a potentially blocked abort. */
    public synchronized void terminal(long budgetMs) {
        if (budgetMs<=0) throw new IllegalArgumentException("Invalid cleanup budget");
        long next=Math.addExact(clock.getAsLong(),budgetMs);
        if (terminalDeadline==0 || next<terminalDeadline) terminalDeadline=next;
    }

    /** Close before giving the next worker permission to enter this process. */
    public synchronized void close() { closed=true; }

    synchronized boolean poll() {
        if (closed) return false;
        long now=clock.getAsLong();
        long deadline=phaseDeadline.getAsLong();
        if (deadline<=0 || deadline==Long.MAX_VALUE) deadline=setupDeadline;
        if (terminalDeadline==0 ? now-deadline<3_000 : now<terminalDeadline) return true;
        closed=true;
        retire.run();
        return false;
    }
}
