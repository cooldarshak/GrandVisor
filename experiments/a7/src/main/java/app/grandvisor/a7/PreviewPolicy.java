package app.grandvisor.a7;

import java.util.Arrays;

/** Lab-only ranking and a conservative, feedback-driven allocation for predicted events. */
final class PreviewPolicy {
    enum Cue { BATTLE, PIT_ENTRY, PIT_EXIT, RESTART, INCIDENT }
    static final class Candidate {
        final int slot, leadMs;
        final Cue cue;
        Candidate(int slot,Cue cue,int leadMs) {
            this.slot=slot; this.cue=cue; this.leadMs=leadMs;
        }
    }
    static int budget(boolean tv, boolean low, int slots, long availableBytes, long spareBits,
                      long bitsPerFeed, long frameGapUs, boolean audioRisk) {
        if(audioRisk || frameGapUs>100000 || bitsPerFeed<=0) return 0;
        long ceiling=Math.min(slots,Math.min(availableBytes/(8L<<20),spareBits/bitsPerFeed));
        int cap=tv?(low?2:3):(low?3:5);
        if(frameGapUs>65000) cap=1;
        return (int)Math.max(0,Math.min(cap,ceiling));
    }
    static int rank(Candidate[] candidates,int cap) {
        Candidate[] ordered=candidates.clone();
        Arrays.sort(ordered,(a,b)->Integer.compare(a.leadMs,b.leadMs));
        int mask=0;
        for(Candidate c:ordered) {
            if(Integer.bitCount(mask)>=cap) break;
            if(c.leadMs>0 && c.leadMs<=4000 && c.slot>0 && c.slot<=25) mask|=1<<(c.slot-1);
        }
        return mask;
    }
    static void test() {
        if(budget(true,true,4,256L<<20,10000000,500000,25000,false)!=2 ||
           budget(true,false,4,256L<<20,10000000,500000,25000,false)!=3 ||
           budget(false,false,8,256L<<20,10000000,500000,25000,true)!=0 ||
           budget(false,false,8,256L<<20,10000000,500000,120000,false)!=0 ||
           budget(false,false,8,256L<<20,700000,500000,20000,false)!=1 ||
           rank(new Candidate[]{new Candidate(2,Cue.PIT_EXIT,800),new Candidate(1,Cue.BATTLE,1000)},1)!=2)
            throw new AssertionError("preview budget");
    }
}
