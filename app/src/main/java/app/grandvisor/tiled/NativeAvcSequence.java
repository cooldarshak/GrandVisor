package app.grandvisor.tiled;

import androidx.annotation.Keep;

/** Synchronous clear-AVC batch transform. All buffers remain caller-owned. */
@Keep
final class NativeAvcSequence {
    static { System.loadLibrary("pitwall_g0"); }
    private NativeAvcSequence() {}
    /**
     * Input [timescale, baseDts, totalDuration, count] followed by count rows
     * [dts, pts, duration, compositionOffsetOrZero, flagsOrMinus1, sizeOrMinus1].
     * Returns [periodUs, largestGroup] then [relativeStartUs, frames, sampleBytes]
     * per group, or null on rejection. Sample bytes include 12 per GVAS sample
     * and exclude lane headers. Any missing size gives -1 for that group.
     */
    static native long[] planFragment(long[] table);
    /** Input and output are bounded camera presentation tables. See AvcPhasedRows. */
    static native long[] planPhasedRows(long[] table, long maxDetachedBytes);
    static native int packDirect(java.nio.ByteBuffer scratch, int length, long baseToken, long raceUs, long yuvBudget);
    static native boolean copyPlane(java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
            int x, int y, int width, int height, int rowStride, int pixelStride, int offset);
    static native boolean copyI420(java.nio.ByteBuffer yPlane, java.nio.ByteBuffer uPlane,
            java.nio.ByteBuffer vPlane, java.nio.ByteBuffer dst, int x, int y, int width, int height,
            int yRow, int yPixel, int uRow, int uPixel, int vRow, int vPixel,
            int yPosition, int yLimit, int uPosition, int uLimit, int vPosition, int vLimit);
}
