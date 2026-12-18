package android.os;

/** Host probes have no Android system trace. */
public final class Trace {
    public static boolean isEnabled() { return false; }
    public static void beginSection(String name) { }
    public static void endSection() { }
}
