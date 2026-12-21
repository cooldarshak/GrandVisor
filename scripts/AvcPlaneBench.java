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

    public static void main(String[] args) {
        long[] fragment = {90000, 0, 3600, 2, 0, 0, 1800, 0, 0, 90, 1800, 1800, 1800, 0, 65536, 10};
        if (!Arrays.equals(NativeAvcSequence.planFragment(fragment), new long[]{20000, 2, 0, 2, 124}))
            throw new AssertionError("Unexpected AVC fragment schedule");
        fragment[3] = 3;
        if (NativeAvcSequence.planFragment(fragment) != null)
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
