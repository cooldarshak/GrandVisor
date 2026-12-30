package app.grandvisor;

/** Versioned A2 shadow diagnostic ABI. No platform playback effects. */
public final class NativeSessionShadow {
    public static final int VERSION = 1;
    public static final int SNAPSHOT_WORDS = 5;
    static { System.loadLibrary("pitwall_g0"); }
    private NativeSessionShadow() {}
    public static native int nativeCameraStep(int version, long[] state, long[] event);
    /** Bounded camera snapshot. Only status zero replaces the eight output words. */
    public static native int nativeCameraDecision(int version, long[] input, long[] output);
    public static native int nativeCameraEntries(int version, long fence, long end, long[] times);
    public static native int nativeCameraSlots(int version, long reserve, long floor, int constrained, int preparing);
    public static native long nativeCameraPolicy(int version,int op,long a,long b,long c,long d,long e);
    public static native long nativeOpen(int version);
    public static native int nativeCommand(int version, long handle, int opcode,
        long argument, long request, long[] snapshot);
    public static native int nativeSessionControl(int version,long handle,long epoch,long sequence,
        int op,int first,int second,int flags);
    public static native int nativeControlDecision(int version,int op,int first,int second,int flags);
    public static native int nativeSeekCommand(int version,long handle,int op,long target,long[] snapshot);
    public static native int nativeRetireAfterDrain(int version,long handle);
    public static native long nativeSchedulerOpen(int version,long epoch);
    public static native long nativeSchedulerAdmit(int version,long handle,long epoch,int number,boolean optional,long now,long deadline,long charge);
    public static native long nativeSchedulerOpenMetadata(int version,long epoch,int workers);
    public static native long nativeSchedulerAdmitMetadata(int version,long handle,long epoch,int kind,long source,boolean optional,long now,long charge);
    public static native int nativeSchedulerEvent(int version,long handle,int op,long ticket,long argument);
    public static native long nativeMetadataIndexOpen(int version);
    public static native int nativeMetadataIndexCommand(int version,long handle,int op,int kind,long key,long scope,long at,long weight,int flags,long[] keys);
    public static native int nativeMetadataIndexMutate(int version,long handle,int op,int kind,long key,long scope,long at,long weight,int flags,long[] out);
    public static native int nativeMetadataIndexClose(int version,long handle);
    public static native long nativeLaneOpen(int version,int maxWaiters);
    public static native int nativeLaneEvent(int version,long handle,int op,long ticket);
    public static native int nativeArchiveWarmLimit(int version,int op,int limit,boolean local,boolean advancing,
        long now,long observed,long buffered,float speed,long high,long allocator,long budget,long cache,long forecast);
    public static native int nativeArchiveForegroundWorkers(int version,int feeds,int cores,boolean lowRam,boolean lowMemory,int thermal,long osSurplus,long jvmHeadroom);
    public static native int nativeRecoveryAdmission(int version,long id,long deadline,long now,long nextProbe,
        boolean busy,int limit,long[] waiters);
    public static native int nativeRankedRecoveryAdmission(int version,long id,long deadline,long now,long nextProbe,
        boolean busy,int limit,int priority,long[] waiters);
    public static native int nativeLaneRetire(int version,long handle);
    public static native int nativeClose(int version, long handle);
}
