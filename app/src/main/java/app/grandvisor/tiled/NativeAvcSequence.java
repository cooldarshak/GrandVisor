package app.grandvisor.tiled;

import androidx.annotation.Keep;

/** Synchronous clear-AVC batch transform. All buffers remain caller-owned. */
@Keep
final class NativeAvcSequence {
    static { System.loadLibrary("pitwall_g0"); }
    private NativeAvcSequence() {}
    static native int packDirect(java.nio.ByteBuffer scratch, int length, long baseToken, long raceUs, long yuvBudget);
    static native boolean copyPlane(java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
            int x, int y, int width, int height, int rowStride, int pixelStride, int offset);
}
