package app.grandvisor;

import java.util.Arrays;

/** Production A12 JNI ABI test. No simulated media or playback claim. */
public final class CameraProbe {
    private static long[] event(long... values) { return Arrays.copyOf(values, 48); }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Camera coordinator ABI mismatch");
    }

    public static void main(String[] args) {
        long[] state = new long[48];
        long[] start = event(1, 1, 2, 3, 50, 10, 20, 30, 1, 6, 1, 40);
        check(NativeSessionShadow.nativeCameraStep(1, state, start) == 0 && state[4] == 700000010L);
        long[] admitted = state.clone();
        check(NativeSessionShadow.nativeCameraStep(1, state, start) == 2);
        check(NativeSessionShadow.nativeCameraStep(1, state, new long[47]) == -1);
        check(NativeSessionShadow.nativeCameraStep(2, state, start) == -1);
        check(Arrays.equals(admitted, state));
        check(NativeSessionShadow.nativeCameraStep(1, state, event(7, 1, 2, 3, 80)) == 0);
        check(NativeSessionShadow.nativeCameraStep(1, state, event(6, 1, 2, 3, 90)) == 2);
        check(NativeSessionShadow.nativeCameraStep(1, state,
            event(1, 2, 3, 4, 100, 90, 90, 90, 2, 2, 1, 40)) == 0);
        check(state[4] == 700000090L && state[11] == 0);
        System.out.println("A12_CAMERA_JNI_PASS scope=ABI_ONLY");
    }
}
