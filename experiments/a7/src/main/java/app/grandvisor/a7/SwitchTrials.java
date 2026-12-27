package app.grandvisor.a7;

import android.app.ActivityManager;
import android.content.res.AssetManager;
import android.os.Trace;
import java.io.IOException;
import static app.grandvisor.a7.MovingPool.Signal;


/** Identical scripted choices for early / late submission. For the picker,
 * change the visible rows and event leads independently of decoder readiness. */
final class SwitchTrials {
    static final String[] MODES={"control96","deadline96","control24","deadline24","transfer96","moving"};
    static final String[] DELIVERY={"whole96","prefix96","tight96"};
    // Sample either side of the measured byte-ready window. Include two
    // negative controls, too close and too far from the upcoming entry.
    static final int[] NET_PHASES={81,66,41,64,65,66,81,66,41,64,65,66};
    static final int[] PHASES={47,5,66,34,84,55,17,76,85,86,83,82};
    final MovingPool pool=new MovingPool();
    final boolean moving, transfer, network, progressive, tight;
    final int interval;
    final String prefix;
    int queued, selectedMask, initial, lastBudgetFrame;
    long bandwidth, memoryBytes;
    FixtureRequest fetch;
    SwitchTrials(String mode,PreviewSource source) {
        moving=mode.equals("moving");
        tight=mode.equals("tight96");
        progressive=tight || mode.equals("prefix96");
        network=progressive || mode.equals("whole96");
        transfer=network || mode.startsWith("transfer");
        interval=mode.endsWith("24")?24:96;
        source.interval=interval;
        source.late=!mode.startsWith("control");
        prefix=moving?"roster":"entry"+interval+"m";
        source.base=source.next=prefix+"0";
    }
    void load(PreviewSource source,AssetManager assets) throws IOException {
        int limit=moving?15:transfer?0:2;
        for(int mask=0;mask<=limit;mask++) source.add(assets,prefix+mask);
        if(moving) for(int i=1;i<=4;i++) source.add(assets,"focus"+i);
    }
    static int bit(int driver) { return 1<<(driver-1); }
    int open(PreviewScreen.Cell c) {
        int round=c.trial;
        int focus=1+round%4, visible=1+(round+1)%4;
        int fight=1+(round+2)%4, pit=1+(round+3)%4;
        pool.clear();
        pool.observed(c.ready);
        boolean auto=round%2==1;
        if (!auto) {
            pool.update(Signal.FOCUS,bit(focus));
            pool.update(Signal.VISIBLE,bit(focus)|bit(visible));
        }
        pool.update(Signal.BATTLE,bit(fight));
        pool.update(Signal.PIT,bit(pit));
        if (initial>0) pool.update(Signal.RECENT,bit(initial));
        pool.update(Signal.FAVOURITE,bit(1));
        ActivityManager.MemoryInfo memory=new ActivityManager.MemoryInfo();
        c.memory(memory);
        boolean risk=c.underruns()>c.lastUnderruns || c.stalls>c.lastStalls;
        c.lastUnderruns=c.underruns();
        c.lastStalls=c.stalls;
        // Headroom is a fixture input, distinct from the device's live feedback.
        lastBudgetFrame=c.frame;
        memoryBytes=memory.availMem;
        bandwidth=round==4 ? 750000L : 4000000L;
        int cap=PreviewPolicy.budget(c.tvProfile(),c.lowProfile(),4,memory.availMem,
                bandwidth,662000,c.recentGap,risk);
        c.recentGap=0;
        selectedMask=pool.select(cap);
        c.source.next=prefix+selectedMask;
        c.budget=Integer.bitCount(selectedMask);
        c.cue=auto?PreviewPolicy.Cue.BATTLE.ordinal():PreviewPolicy.Cue.PIT_ENTRY.ordinal();
        c.candidate=auto?(round%4==1?fight:pit):(round%4==0?focus:visible);
        int lead=round%3==2 ? 450:2600;
        c.record("POOL"+c.tag+" trial="+(round+1)+" intent="+(auto?"director":"visible")+
            " mask="+selectedMask+" cap="+cap+" leadMs="+lead+" target="+c.candidate+
            " availableMiB="+(memory.availMem>>20)+" spareBps="+bandwidth);
        return c.frame+(lead+19)/20;
    }
    // Re-evaluate pressure during a long dwell. The previous screen held a
    // single startup hiccup against every candidate until the next selection.
    void refresh(PreviewScreen.Cell c) {
        if (c.frame-lastBudgetFrame<20) return;
        lastBudgetFrame=c.frame;
        int cap=PreviewPolicy.budget(c.tvProfile(),c.lowProfile(),4,memoryBytes,
            bandwidth,662000,c.recentGap,c.underruns()>c.lastUnderruns || c.stalls>c.lastStalls);
        c.lastUnderruns=c.underruns();
        c.lastStalls=c.stalls;
        c.recentGap=0;
        pool.observed(c.ready);
        int replacement=pool.select(cap);
        if(replacement!=selectedMask) {
            selectedMask=replacement;
            c.budget=Integer.bitCount(replacement);
            c.source.next=prefix+replacement;
            c.record("RESIZE"+c.tag+" trial="+(c.trial+1)+" mask="+replacement+
                " cap="+cap+" frame="+c.frame);
        }
    }
    void request(PreviewScreen.Cell c,int camera) {
        queued=c.source.queued;
        Trace.beginAsyncSection("A7 request to motion",c.trial+1);
        initial=camera;
        if (moving && (c.stage.active&bit(camera))!=0) {
            // Do not let a queued eviction remove a camera being promoted.
            c.source.next=prefix+c.stage.active;
        } else if(transfer) {
            if(network) {
                c.source.decidedAt=0;
                c.source.measureEntry=(c.at/interval+1)*interval;
                c.source.awaitingPackets=tight;
            }
            String key=prefix+bit(camera);
            c.source.evict(key);
            FixtureRequest job=fetch=new FixtureRequest();
            int number=c.trial+1;
            long t0=c.request;
            new Thread(()->{
                try {
                    if (network) {
                        job.packets(c.assets(),key,c.source,progressive);
                        c.record("WIRE"+c.tag+" trial="+number+" cam="+camera+" firstByteUs="+
                            (job.first-t0)+" usableUs="+(job.available-t0)+" lastByteUs="+(job.last-t0));
                    } else job.fetch(c.assets(),key,c.source);
                }
                catch(Exception e) { c.finish(e); }
            },"a7-HTTP").start();
        } else c.source.next=prefix+bit(camera);
    }
    String details(PreviewScreen.Cell c) {
        Trace.endAsyncSection("A7 request to motion",c.trial);
        long decision=c.source.decidedAt;
        return (network ? " decisionUs="+(decision==0?-1:decision-c.request)+
            " leadUs="+(decision==0?-1:c.source.leadAtDecision)+
            " pressure="+(decision!=0 && c.source.decisionPressure):"")+" queued="+queued+" firstLegal="+((c.at/interval+1)*interval)+
            " atMask="+c.startMask+" activeAtChoice="+c.activeAtChoice+
            " requestClass="+(transfer?"http":moving?(c.trial%2==0?"director":"picker"):"local")+
            " firstByteUs="+(fetch==null?-1:fetch.first-c.request)+
            " lastByteUs="+(fetch==null || fetch.last==0?-1:fetch.last-c.request)+
            " usableUs="+(fetch==null?-1:fetch.available-c.request)+" flushes="+c.source.flushes;
    }
}
