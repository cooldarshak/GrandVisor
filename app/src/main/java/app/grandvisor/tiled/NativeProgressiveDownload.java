package app.grandvisor.tiled;

/** The existing library owns one bounded, clear-only streaming session.
 * No Java reference or array pointer survives a JNI call. */
final class NativeProgressiveDownload {
    static { System.loadLibrary("pitwall_g0"); }
    private NativeProgressiveDownload() {}
    static native long open(byte[] config, int inputLimit, int outputLimit);
    static native long openStaged(byte[] config, int inputLimit, int outputLimit, long owner,
        long startUs, long durationUs);
    static native boolean bindStaged(long handle, byte[] config, int inputLimit, int outputLimit,
        long owner, long startUs, long durationUs);
    static native int push(long handle, int feed, byte[] data, int offset, int count);
    static native int incumbentRows(long handle);
    static native int singleBody(long handle, int feed, int mediaEnd);
    static native int attestTail(long handle, int feed, byte[] suffix);
    static native int proveFirstIndependentUnit(long handle, int maxBytes);
    static native byte[] deliveryUnitOwned(long handle, int ordinal, int maxBytes, long startTicks,
        long durationTicks, long stepTicks, long incrementalHeadroom);
    static native byte[] splitParentHeaders(byte[] init, byte[] header, int total, int sequence);
    static native byte[] finishOwned(long handle, long incrementalHeadroom);
    static native boolean close(long handle);
}
