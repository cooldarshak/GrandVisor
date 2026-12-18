package app.grandvisor;

/** Bounded evidence for the isolated two-seek replay script. Media3 supplies
 * the exact render timestamp through its frame metadata listener. NDK uses
 * the buffer PTS as the Surface timestamp on timed releases. A
 * device using a different clock cannot qualify via estimated positions. */
final class SeekTextureTrace {
    private static final int LIMIT=2048;
    private final long[] releases=new long[LIMIT], pts=new long[LIMIT], textures=new long[LIMIT];
    private final long[] observedNs=new long[LIMIT];
    private int sent,latched;

    static final class Transition {
        long fromUs=-1,firstUs=-1,nextUs=-1,stampNs=-1,gapUs=-1;
    }
    private boolean overflow;

    synchronized void scheduled(long timestampNs,long mediaUs) {
        if (sent==LIMIT) { overflow=true; return; }
        releases[sent]=timestampNs;
        pts[sent++]=mediaUs;
    }

    // Media3 can give its metadata listener a planned release time and
    // still render immediately through the boolean codec overload. Relate
    // that one release to its actual timestamp before it reaches the surface.
    synchronized void immediateRelease(long actualNs) {
        if (sent > 0 && actualNs > 0) releases[sent - 1] = actualNs;
    }

    void updated(long timestampNs) { updated(timestampNs,System.nanoTime()); }

    synchronized void updated(long timestampNs,long nowNs) {
        if (latched==LIMIT) { overflow=true; return; }
        observedNs[latched]=nowNs;
        textures[latched++]=timestampNs;
    }

    synchronized String verify(boolean ndk,long[] trigger,long[] target,long[] first) {
        return verify(ndk,trigger,target,first,null);
    }

    synchronized String verify(boolean ndk,long[] trigger,long[] target,long[] first,Transition[] transitions) {
        if (overflow) return "SEEK_TEXTURE_OVERFLOW";
        int cursor=0,phase=0,advances=0;
        long previous=-1;
        long tolerance=PlanA25PlayerComparison.SEEK_TOLERANCE_US;
        for (int i=0;i<latched;i++) {
            long stamp=textures[i], picture;
            if (ndk) {
                // Normalized clips start at PTS zero. A later zero still
                // cannot identify an advancing target frame.
                if (stamp == 1 && i == 0) stamp = 0; // native zero-PTS marker
                if (stamp<0 || (stamp==0 && i!=0) || stamp%1000!=0) return "SEEK_TEXTURE_CLOCK_UNVERIFIED";
                picture=stamp/1000;
            } else {
                while (cursor<sent && releases[cursor]!=stamp) cursor++;
                if (cursor==sent || stamp<=0) return "SEEK_TEXTURE_TIMESTAMP_UNMATCHED";
                picture=pts[cursor++];
            }
            boolean forward=phase==0 && picture>trigger[0]+tolerance;
            boolean backward=phase==1 && picture<previous;
            if (forward || backward) {
                if (previous<0 || previous<trigger[phase]-tolerance ||
                    !PlanA25PlayerComparison.targetFrame(target[phase],picture))
                    return "SEEK_OBSOLETE_OR_WRONG_TEXTURE";
                if (backward && advances<1) return "SEEK_FORWARD_MOTION_MISSING";
                if (transitions!=null) {
                    if (!ndk) {
                        int matches=0;
                        for (int j=0;j<sent;j++) if(releases[j]==stamp) matches++;
                        if (matches!=1) return "SEEK_AMBIGUOUS_RELEASE";
                    }
                    if (i==0 || observedNs[i]<=observedNs[i-1]) return "SEEK_TEXTURE_TIME_UNVERIFIED";
                    Transition turn=transitions[phase];
                    turn.fromUs=previous;
                    turn.firstUs=picture;
                    turn.stampNs=stamp;
                    turn.gapUs=(observedNs[i]-observedNs[i-1])/1000L;
                }
                first[phase++]=picture;
                advances=0;
            } else {
                if (picture<=previous) return "SEEK_STALE_TEXTURE";
                if (phase>0 && picture-previous>tolerance)
                    return "SEEK_TARGET_MOTION_GAP";
                if (phase==1 && picture>trigger[1]+tolerance) return "SEEK_REVERSE_OVERSHOOT";
                if (phase>0 && advances==0 && transitions!=null) transitions[phase-1].nextUs=picture;
                advances++;
            }
            previous=picture;
        }
        return phase==2 && advances>0 ? null : "SEEK_TARGET_TEXTURE_MISSING";
    }
}
