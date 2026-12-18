package app.grandvisor;

import java.io.IOException;

/** Only clear, private, streamed files. No allocation scales with the file limit. */
final class ReplayProbeWindow {
    static final int GROUP_BYTES = 32_000_000;
    static final int SEQUENCE_BYTES = 64_000_000;
    private long last = -1, previous = -1;

    // Decode order can differ from presentation order. Keep the two largest
    // distinct presentation times without sorting or retaining picture data.
    void include(long pts) {
        if (pts > last) {
            previous = last;
            last = pts;
        } else if (pts < last && pts > previous) {
            previous = pts;
        }
    }

    long exclusiveEnd() throws IOException {
        long cadence = last - previous;
        if (previous < 0 || cadence <= 0 || cadence > 500_000 || last > Long.MAX_VALUE - cadence)
            throw new IOException("No bounded final sample duration");
        return last + cadence;
    }
}
