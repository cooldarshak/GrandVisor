package app.grandvisor.a7;

import android.content.res.AssetManager;
import android.os.Trace;
import java.io.IOException;

/** Identical scripted choices for early and late submission. */
final class SwitchTrials {
    static final String[] MODES={"control96","deadline96","control24","deadline24","transfer96"};
    static final String[] DELIVERY={"whole96","prefix96","tight96"};
    // Sample either side of the measured byte-ready window. Include two
    // negative controls, too close and too far from the upcoming entry.
    static final int[] NET_PHASES={81,66,41,64,65,66,81,66,41,64,65,66};
    static final int[] PHASES={47,5,66,34,84,55,17,76,85,86,83,82};
    final boolean transfer, network, progressive, tight;
    final int interval;
    final String prefix;
    int queued;
    FixtureRequest fetch;
    SwitchTrials(String mode,PreviewSource source) {
        tight=mode.equals("tight96");
        progressive=tight || mode.equals("prefix96");
        network=progressive || mode.equals("whole96");
        transfer=network || mode.startsWith("transfer");
        interval=mode.endsWith("24")?24:96;
        source.interval=interval;
        source.late=!mode.startsWith("control");
        prefix="entry"+interval+"m";
        source.base=source.next=prefix+"0";
    }
    void load(PreviewSource source,AssetManager assets) throws IOException {
        int limit=transfer?0:2;
        for(int mask=0;mask<=limit;mask++) source.add(assets,prefix+mask);
    }
    static int bit(int driver) { return 1<<(driver-1); }
    void request(PreviewScreen.Cell c,int camera) {
        queued=c.source.queued;
        Trace.beginAsyncSection("A7 request to motion",c.trial+1);
        if(transfer) {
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
            " requestClass="+(transfer?"http":"local")+
            " firstByteUs="+(fetch==null?-1:fetch.first-c.request)+
            " lastByteUs="+(fetch==null || fetch.last==0?-1:fetch.last-c.request)+
            " usableUs="+(fetch==null?-1:fetch.available-c.request)+" flushes="+c.source.flushes;
    }
}
