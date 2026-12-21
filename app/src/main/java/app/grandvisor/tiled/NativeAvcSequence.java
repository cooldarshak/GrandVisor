package app.grandvisor.tiled;

import androidx.annotation.Keep;

/** Synchronous clear-AVC batch transform. The caller retains both arrays. */
@Keep
final class NativeAvcSequence {
    static { System.loadLibrary("pitwall_g0"); }
    private NativeAvcSequence() {}
    static native byte[] pack(byte[] input, long baseToken, long raceUs, long yuvBudget);
}
