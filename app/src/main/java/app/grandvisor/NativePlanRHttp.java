package app.grandvisor;

import androidx.annotation.Keep;

/** Media-only Rust reqwest boundary. No credentials or URLs enter logs. */
@Keep
final class NativePlanRHttp {
    static { System.loadLibrary("pitwall_g0"); }
    private NativePlanRHttp(){}
    static native boolean prepare(int protocol,byte[] roots);
    static native long[] metrics(int protocol);
    static native void retire();
    static native long open(int protocol,byte[] request,boolean head,long position,long length);
    static native long openWithRole(int protocol,byte[] request,boolean head,long position,long length,boolean speculative);
    // Ten primitive nanosecond/status fields, sampled comparisons only.
    static native long openTimed(int protocol,byte[] request,boolean head,long position,long length,boolean speculative,long[] timings);
    static native boolean closeTimed(long handle,long[] timings);
    static native byte[] metadata(long handle);
    static native int read(long handle,byte[] bytes,int offset,int count);
    static native boolean close(long handle);
}
