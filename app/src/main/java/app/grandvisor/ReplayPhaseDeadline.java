package app.grandvisor;

/** One monotonic deadline for the active phase, including journal readback.
 * The worker and watchdog must see the same stage after a timeout. */
final class ReplayPhaseDeadline {
    private volatile long deadline = Long.MAX_VALUE;
    long deadlineMs() { return deadline; }
    private String stage = "SETUP";

    synchronized boolean enter(String name, long now, long budget) {
        if (expired(now)) return false;
        if (budget <= 0 || now < 0 || budget > Long.MAX_VALUE-now)
            throw new IllegalArgumentException("Invalid replay phase budget");
        stage = name;
        deadline = now + budget;
        return true;
    }

    synchronized boolean expired(long now) { return now >= deadline; }
    synchronized String stage() { return stage; }
}
