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
     * Pass null for CMAF. For transport pass the Annex B SPS. A valid
     * transport plan appends 0 for signalled or 1 for inferred SDR colour.
     * [-1] rejects the SPS, [-2,w,h,full,primaries,transfer,matrix] rejects colour.
     */
    static native long[] planFragment(long[] table, byte[] transportSps);
    /** Input and output are bounded camera presentation tables. See AvcPhasedRows. */
    static native long[] planPhasedRows(long[] table, long maxDetachedBytes);
    /** Positive output length on success. Failure keeps input intact. A negative
     * value encodes the rejection stage, picture index and NAL type. */
    static native int packDirect(java.nio.ByteBuffer scratch, int length, long baseToken, long raceUs, long yuvBudget);
    static native boolean copyPlane(java.nio.ByteBuffer src, java.nio.ByteBuffer dst,
            int x, int y, int width, int height, int rowStride, int pixelStride, int offset);
    static native boolean copyI420(java.nio.ByteBuffer yPlane, java.nio.ByteBuffer uPlane,
            java.nio.ByteBuffer vPlane, java.nio.ByteBuffer dst, int x, int y, int width, int height,
            int yRow, int yPixel, int uRow, int uPixel, int vRow, int vPixel,
            int yPosition, int yLimit, int uPosition, int uLimit, int vPosition, int vLimit);
}
