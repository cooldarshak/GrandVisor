package app.grandvisor.playerpilot;

/** Monotonic stage deadlines, independent of the playback dispatcher. */
final class PilotDeadline {
    private PilotDeadline(){}
    static long after(long now,long budgetMs){
        if(now<0||budgetMs<=0)throw new IllegalArgumentException("Invalid stage deadline");
        return Math.addExact(now,budgetMs);
    }
    static long nativeBudget(String phase) {
        switch(phase) {
            case "NATIVE_SURFACE_ACQUIRE":
            case "NATIVE_EXTRACTOR_OPEN":
            case "NATIVE_CODEC_CREATE":
            case "NATIVE_CODEC_CONFIGURE":
            case "NATIVE_CODEC_START":
            case "NATIVE_CODEC_STOP":
            case "NATIVE_CODEC_DELETE": return 8_000;
            case "NATIVE_DECODE": return 15_000;
            case "NATIVE_FIRST_FRAME_RELEASE_REQUEST": return 18_000;
            default: return 0;
        }
    }
    static long boundedStage(long now,long outer,String phase) {
        long budget=nativeBudget(phase);
        return budget>0?Math.min(outer,after(now,budget)):outer;
    }
    static boolean expired(boolean finished,long now,long deadline){
        return !finished&&now>=deadline;
    }
}
