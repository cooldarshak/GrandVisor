package app.grandvisor.a7;

import java.util.EnumMap;

/** Each bit names a camera, not a UI position. No second video or audio track. */
final class MovingPool {
    enum Signal { FOCUS, VISIBLE, BATTLE, PIT, RECENT, FAVOURITE }
    private final EnumMap<Signal,Integer> masks = new EnumMap<>(Signal.class);
    private int capacity = 2;
    private int healthy;
    private int installed;
    void update(Signal source, int mask) {
        if ((mask & ~15) != 0) throw new IllegalArgumentException("unknown camera");
        masks.put(source,mask);
    }
    int select(int available) {
        if (available < capacity) {
            capacity = Math.max(available,0);
            healthy = 0;
        } else if (available > capacity && ++healthy >= 2) {
            capacity++;
            healthy = 0;
        } else if (available == capacity) healthy = 0;
        int wanted = 0;
        for (Signal key : Signal.values()) {
            int candidates = masks.getOrDefault(key,0);
            // Preserve an existing driver at equal priority.
            for (int group : new int[]{candidates & installed,candidates & ~installed}) {
                while (group != 0 && Integer.bitCount(wanted) < capacity) {
                    int bit = Integer.lowestOneBit(group);
                    wanted |= bit;
                    group ^= bit;
                }
            }
        }
        return wanted;
    }
    void observed(int ready) { installed = ready; }
    void clear() { masks.clear(); }

    static void test() {
        MovingPool p = new MovingPool();
        p.update(Signal.PIT,8);
        p.update(Signal.BATTLE,4);
        p.update(Signal.VISIBLE,2);
        p.update(Signal.FOCUS,2);
        if (p.select(4)!=6 || p.select(4)!=14) throw new AssertionError("rank/growth");
        p.observed(14);
        p.clear();
        p.update(Signal.VISIBLE,3);
        if (p.select(1)!=2 || p.select(0)!=0 || p.select(2)!=0 || p.select(2)!=2)
            throw new AssertionError("pressure recovery");
        p.clear();
        p.update(Signal.RECENT,4);
        p.update(Signal.FAVOURITE,8);
        if (p.select(1)!=4) throw new AssertionError("recent");
        p.update(Signal.FOCUS,1);
        if (p.select(1)!=1) throw new AssertionError("focus");
        p.clear();
        if (p.select(4)!=0) throw new AssertionError("session reset");
    }
}
