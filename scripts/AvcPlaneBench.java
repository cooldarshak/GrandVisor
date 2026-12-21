package app.grandvisor.tiled;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/** Host-only microbenchmark. No network, Android decoder, GPU or UI. */
final class AvcPlaneBench {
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

    void copy(boolean direct) {
        int offset = 0;
        for (int i = 0; i < 3; i++) {
            int n = i == 0 ? 1 : 2;
            int width = w / n, height = h / n, row = w + 16;
            ByteBuffer input = src[i].slice();
            if (direct) {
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
        Random random = new Random(41);
        AvcPlaneBench[] frames = {
            new AvcPlaneBench(1920, 1080, random), new AvcPlaneBench(960, 540, random),
            new AvcPlaneBench(1280, 720, random), new AvcPlaneBench(1280, 720, random)
        };
        for (var f : frames) {
            f.copy(false);
            f.dst.put(new byte[f.staging.length]).clear();
            f.copy(true);
            if (!f.dst.equals(ByteBuffer.wrap(f.staging))) throw new AssertionError("Pixel mismatch");
        }
        long[][] ns = new long[2][200];
        for (int i = -50; i < ns[0].length; i++) {
            for (int t = 0; t < 2; t++) {
                int k = t ^ (i & 1);
                long start = System.nanoTime();
                for (var f : frames) f.copy(k == 1);
                if (i >= 0) ns[k][i] = System.nanoTime() - start;
            }
        }
        for (int t = 0; t < 2; t++) {
            Arrays.sort(ns[t]);
            System.out.printf("hostOnly=true mode=%s medianUs=%d p95Us=%d%n",
                t == 0 ? "staging" : "direct", ns[t][99] / 1000, ns[t][189] / 1000);
        }
    }
}
