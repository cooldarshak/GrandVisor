package app.grandvisor;

import java.util.Arrays;

/** Production A12 JNI ABI test. No simulated media or playback claim. */
public final class CameraProbe {
    private static long[] event(long... values) { return Arrays.copyOf(values, 48); }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Camera coordinator ABI mismatch");
    }

    private static void decision() {
        check(NativeSessionShadow.nativeCameraPolicy(1,17,8000,2000,410,0,1)==3);
        check(NativeSessionShadow.nativeCameraPolicy(1,17,8000,2000,410,1,1)==1);
        check(NativeSessionShadow.nativeCameraPolicy(1,1,10,0,0,0,0)==769);
        check(NativeSessionShadow.nativeCameraPolicy(1,2,0,1,0,2,3)==2);
        long[] times = {10,8,6,6,4};
        check(NativeSessionShadow.nativeCameraEntries(1,4,10,times)==0 && times[0]==6 && times[1]==8);
        check(NativeSessionShadow.nativeCameraEntries(1,4,10,new long[65])==-1);
        check(NativeSessionShadow.nativeCameraSlots(1,12000,2000,1,0)==1);
        long[] input = {1, 12, 2, 3, 12, 2, 3, 1000000, 701000000, 1000000, 3, 2,
            1, 1, 10000, 2000, 0, 1, 2, 4, 1000000, 1100000, 150, 1000, 1300000};
        long[] output = new long[8];
        long[] expected = {12, 2, 3, 701000000, 3, 4, 1300000, 0};
        long[] original = input.clone();
        check(NativeSessionShadow.nativeCameraDecision(1, input, output) == 0);
        check(Arrays.equals(input, original) && Arrays.equals(output, expected));
        check(NativeSessionShadow.nativeCameraDecision(2, input, output) == -1);
        check(NativeSessionShadow.nativeCameraDecision(1, input, input) == -1);
        check(NativeSessionShadow.nativeCameraDecision(1, null, output) == -1);
        check(NativeSessionShadow.nativeCameraDecision(1, input, null) == -1);
        for (int size : new int[]{23, 53}) {
            check(NativeSessionShadow.nativeCameraDecision(1, Arrays.copyOf(input, size), output) == -1);
        }
        for (int size : new int[]{7, 9}) {
            check(NativeSessionShadow.nativeCameraDecision(1, input, new long[size]) == -1);
        }
        for (int[] fault : new int[][]{{0, 2, 1}, {5, 1, 2}, {12, 0, 3}, {10, 1, 4}}) {
            long[] rejected = input.clone();
            rejected[fault[0]] = fault[1];
            check(NativeSessionShadow.nativeCameraDecision(1, rejected, output) == fault[2]);
            check(Arrays.equals(output, expected));
        }
        check(Arrays.equals(input, original));
        check(NativeSessionShadow.nativeCameraDecision(1, Arrays.copyOf(input, 24), output) == 0);
        check(output[6] == -1);
        long[] full = Arrays.copyOf(input, 52);
        full[51] = 1200000;
        check(NativeSessionShadow.nativeCameraDecision(1, full, output) == 0 && output[6] == 1200000);
    }

    public static void main(String[] args) {
        decision();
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
