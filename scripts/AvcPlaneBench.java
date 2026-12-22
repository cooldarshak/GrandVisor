package app.grandvisor.tiled;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/** Host-only microbenchmark. No network, Android decoder, GPU or UI. */
final class AvcPlaneBench {
    private enum Mode { STAGING, DIRECT, BATCH }
    private final ByteBuffer[] src = new ByteBuffer[3];
    private final ByteBuffer dst;
    private final byte[] staging;
    private final int w, h;

    AvcPlaneBench(int width, int height, Random random) {
        w = width;
        h = height;
        for (int i = 0; i < 3; i++) {
            byte[] data = new byte[(w + 16) * (i == 0 ? h : h / 2)];
            random.nextBytes(data);
            src[i] = ByteBuffer.allocateDirect(data.length).put(data).flip();
        }
        staging = new byte[w * h * 3 / 2];
        dst = ByteBuffer.allocateDirect(staging.length);
    }

    private void copy(Mode mode) {
        if (mode == Mode.BATCH) {
            int row = w + 16;
            if (!NativeAvcSequence.copyI420(src[0], src[1], src[2], dst, 0, 0, w, h,
                    row, 1, row, 2, row, 2, 0, src[0].limit(), 0, src[1].limit(), 0, src[2].limit())) {
                throw new AssertionError("Batched planes were rejected");
            }
            return;
        }
        int offset = 0;
        for (int i = 0; i < 3; i++) {
            int n = i == 0 ? 1 : 2;
            int width = w / n, height = h / n, row = w + 16;
            ByteBuffer input = src[i].slice();
            if (mode == Mode.DIRECT) {
                if (!NativeAvcSequence.copyPlane(input, dst, 0, 0, width, height, row, n, offset))
                    throw new AssertionError("Direct plane was rejected");
            } else {
                int cursor = offset;
                for (int y = 0; y < height; y++) {
                    if (n == 1) {
                        input.position(y * row);
                        input.get(staging, cursor, width);
                        cursor += width;
                    } else {
                        for (int x = 0; x < width; x++)
                            staging[cursor++] = input.get(y * row + x * n);
                    }
                }
                dst.position(offset);
                dst.put(staging, offset, width * height);
            }
            offset += width * height;
        }
        dst.clear();
    }

    // Exercise the production Java/JNI/Rust contract independently of Android
    // decoding. Every output row must refer to an original picture in its interval.
    private static void checkPhasedRows(int cameras) {
        final int frames = 150, rows = 100;
        long[] packet = new long[3 + rows + cameras * (1 + 4 * frames)];
        packet[0] = 0;
        packet[1] = cameras;
        packet[2] = rows;
        int at = 3;
        for (int row = 0; row < rows; row++) packet[at++] = 2_500_000L + 20_000L * row;
        long budget = 0;
        for (int lane = 0; lane < cameras; lane++) {
            packet[at++] = frames;
            long bytes = lane == 0 ? 1920L * 1080 * 3 / 2 : 960L * 540 * 3 / 2;
            budget += rows * bytes;
            for (int frame = 0; frame < frames; frame++) {
                long pts = 2_000_000L + lane * 500L + frame * 20_000L;
                packet[at++] = pts;
                packet[at++] = pts + 20_000L;
                packet[at++] = frame;
                packet[at++] = bytes;
            }
        }
        long[] result = NativeAvcSequence.planPhasedRows(packet, budget);
        if (result == null || result.length != 3 + rows * (cameras + 1)
                || result[0] != cameras || result[1] != rows || result[2] != budget)
            throw new AssertionError("Unexpected phased AVC plan");
        at = 3;
        for (int row = 0; row < rows; row++) {
            long pts = packet[3 + row];
            if (result[at++] != pts) throw new AssertionError("Programme clock moved");
            for (int lane = 0; lane < cameras; lane++) {
                long expected = lane == 0 ? pts : pts - 20_000L + lane * 500L;
                if (result[at++] != expected) throw new AssertionError("Wrong picture for lane " + lane);
            }
        }
        if (NativeAvcSequence.planPhasedRows(packet, budget - 1) != null)
            throw new AssertionError("Phased plan exceeded its memory allowance");
    }

    public static void main(String[] args) {
        for (int cameras = 2; cameras <= 24; cameras++) checkPhasedRows(cameras);
        System.out.println("Verified phased JNI plans for 2–24 cameras, 100 rows per window");
        long[] fragment = {90000, 0, 3600, 2, 0, 0, 1800, 0, 0, 90, 1800, 1800, 1800, 0, 65536, 10};
        if (!Arrays.equals(NativeAvcSequence.planFragment(fragment, null), new long[]{20000, 2, 0, 2, 124}))
            throw new AssertionError("Unexpected AVC fragment schedule");
        // Synthetic Main profile, 960 x 540 with no colour description.
        byte[] untagged = java.util.HexFormat.of().parseHex("00000001674d401ff607808bf780880000030008000003032078c189c0");
        for (int header : new int[]{0x27, 0x47, 0x67}) {
            untagged[4] = (byte) header;
            if (!Arrays.equals(NativeAvcSequence.planFragment(fragment, untagged), new long[]{20000, 2, 0, 2, 124, 1}))
                throw new AssertionError("Untagged transport timing or colour changed for " + header);
        }
        byte[] pq = java.util.HexFormat.of().parseHex("00000001674d401ff607808bf780b501100140000003004000001903c60c4e");
        if (!Arrays.equals(NativeAvcSequence.planFragment(fragment, pq), new long[]{-2, 960, 540, 0, 1, 16, 1}))
            throw new AssertionError("Expected HDR rejection");
        fragment[3] = 3;
        if (NativeAvcSequence.planFragment(fragment, null) != null)
            throw new AssertionError("Truncated AVC fragment was accepted");
        Random random = new Random(41);
        AvcPlaneBench[] frames = {
            new AvcPlaneBench(1920, 1080, random), new AvcPlaneBench(960, 540, random),
            new AvcPlaneBench(1280, 720, random), new AvcPlaneBench(1280, 720, random)
        };
        for (var f : frames) {
            f.copy(Mode.STAGING);
            for (var mode : new Mode[] { Mode.DIRECT, Mode.BATCH }) {
                f.dst.put(new byte[f.staging.length]).clear();
                f.copy(mode);
                if (!f.dst.equals(ByteBuffer.wrap(f.staging))) throw new AssertionError("Pixel mismatch in " + mode);
            }
        }
        Mode[] modes = Mode.values();
        long[][] ns = new long[modes.length][200];
        for (int i = -50; i < ns[0].length; i++) {
            for (int t = 0; t < modes.length; t++) {
                int k = Math.floorMod(t + i, modes.length);
                long start = System.nanoTime();
                for (var f : frames) f.copy(modes[k]);
                if (i >= 0) ns[k][i] = System.nanoTime() - start;
            }
        }
        for (int t = 0; t < modes.length; t++) {
            Arrays.sort(ns[t]);
            System.out.printf("hostOnly=true mode=%s medianUs=%d p95Us=%d%n",
                modes[t].name().toLowerCase(java.util.Locale.ROOT), ns[t][99] / 1000, ns[t][189] / 1000);
        }
    }
}
