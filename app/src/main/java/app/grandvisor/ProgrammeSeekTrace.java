package app.grandvisor;

import org.json.JSONArray;
import org.json.JSONObject;

/** One audio or synchronized A/V comparison arm. Position comes from the PCM sink, never the seek request. */
final class ProgrammeSeekTrace {
    private final long durationMs;
    private final long[] steps = {-1,-1,-1,-1};
    private final boolean combined;
    private final long[] pictures = {-1,-1,-1,-1};
    final SeekTextureTrace textures;
    private long latestVideo=-1;
    private int step;
    private long dispatched, position=-1;
    private boolean flushed, invalid;

    ProgrammeSeekTrace(long durationUs) { this(durationUs,false); }

    ProgrammeSeekTrace(long durationUs, boolean combined) {
        this.combined=combined;
        textures=combined?new SeekTextureTrace():null;
        if (!eligible(durationUs)) throw new IllegalArgumentException("programme seek duration");
        durationMs=durationUs/1000;
    }

    static boolean eligible(long durationUs) { return durationUs>=1_000_000 && durationUs<=6_000_000; }
    private long target(int n) { return durationMs*(n==1?55:20)/100*1000; }
    long obsolete() { return durationMs*85/100*1000; }

    synchronized long dispatch(long nowMs) {
        if (invalid || step>=2 || position < (step==0?0:target(step))+100_000 ||
                (step>0 && steps[1]<0)) return -1;
        if (combined && (latestVideo < durationMs*(step==0?20:70)/100*1000 ||
                (step==1 && pictures[0]<0))) return -1;
        latestVideo=-1;
        flushed=false;
        position=-1;
        dispatched=nowMs;
        return target(++step);
    }

    synchronized void flush() {
        if (step>0 && steps[2*step-1]<0) {
            flushed=true;
            steps[2*step-2]=-1;
            pictures[2*step-2]=-1;
            pictures[2*step-1]=-1;
        }
    }

    synchronized void video(long ptsUs,long nowMs) {
        if (!combined || invalid) return;
        if (step>0 && pictures[2*step-2]<0) {
            if (!flushed) return;
            if (!PlanA25PlayerComparison.targetFrame(target(step),ptsUs) || nowMs<dispatched) {
                invalid=true;
                return;
            }
            pictures[2*step-2]=ptsUs;
            pictures[2*step-1]=nowMs-dispatched;
        }
        latestVideo=ptsUs;
    }

    synchronized void accepted(long ptsUs) {
        if (!flushed || step==0 || steps[2*step-2]>=0) return;
        // Reject PCM from an obsolete seek even if a later callback matches.
        if (ptsUs<target(step)-40_000 || ptsUs>target(step)+40_000) invalid=true;
        else steps[2*step-2]=ptsUs;
    }

    synchronized void position(long mediaUs,long nowMs) {
        if (mediaUs<0 || invalid) return;
        if (step>0 && steps[2*step-1]<0) {
            long first=steps[2*step-2];
            if (!flushed || first<0 || mediaUs<=first || nowMs<dispatched) return;
            if (mediaUs>target(step)+120_000) { invalid=true; return; }
            steps[2*step-1]=nowMs-dispatched;
        }
        position=mediaUs;
    }

    synchronized void nativeReceipt(long[] values) {
        if (values.length!=(combined?22:13) || values[0]!=0 ||
            values[values.length-1]!=1 || (combined && values[20]!=1)) { invalid=true; return; }
        step=2;
        System.arraycopy(values,combined?16:8,steps,0,4);
        if (combined) {
            pictures[0]=values[14]; pictures[1]=values[12];
            pictures[2]=values[15]; pictures[3]=values[13];
        }
    }

    synchronized boolean complete() {
        if (invalid || step!=2) return false;
        if (combined) for (int n=1;n<=2;n++)
            if (!PlanA25PlayerComparison.targetFrame(target(n),pictures[2*n-2]) || pictures[2*n-1]<0) return false;
        for(int n=1;n<=2;n++) if(steps[2*n-2]<target(n)-40_000 ||
            steps[2*n-2]>target(n)+40_000 || steps[2*n-1]<0) return false;
        return true;
    }

    /** A first release is insufficient when the surface drops it. Require the
     * same picture on the engine clock, followed by motion, in both directions. */
    synchronized String verifyTextures(boolean ndk,JSONArray steps) throws org.json.JSONException {
        if (!combined || !complete()) return "SEEK_AV_REBASE_UNVERIFIED";
        SeekTextureTrace.Transition[] turns={new SeekTextureTrace.Transition(),new SeekTextureTrace.Transition()};
        String issue=textures.verify(ndk,new long[]{durationMs*20/100*1000,durationMs*70/100*1000},
            new long[]{target(1),target(2)},new long[2],turns);
        for (int i=0;i<2;i++) {
            SeekTextureTrace.Transition turn=turns[i];
            steps.getJSONObject(i).put("priorTexturePtsUs",turn.fromUs).put("firstTexturePtsUs",turn.firstUs)
                .put("nextTexturePtsUs",turn.nextUs).put("firstTextureStampNs",turn.stampNs)
                .put("textureSwitchGapUs",turn.gapUs);
            if (issue==null && turn.firstUs!=pictures[2*i]) issue="SEEK_FIRST_SUBMISSION_NOT_LATCHED";
        }
        return issue;
    }

    synchronized JSONArray report() throws org.json.JSONException {
        JSONArray result=new JSONArray();
        for(int n=1;n<=2;n++) result.put(new JSONObject().put("targetUs",target(n))
            .put("obsoleteUs",obsolete()).put("firstAcceptedPcmPtsUs",steps[2*n-2])
            .put("dispatchToSinkProgressMs",steps[2*n-1]));
        if (combined) for (int n=0;n<2;n++) result.getJSONObject(n)
            .put("firstVideoPtsUs",pictures[2*n]).put("dispatchToVideoSubmissionMs",pictures[2*n+1]);
        return result;
    }
}
