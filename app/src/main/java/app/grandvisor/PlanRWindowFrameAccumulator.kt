package app.grandvisor

/** Actual Android app-window frame metrics, not video-layer presentation.
 * Caller serializes records. All storage is bounded and reused. */
internal class PlanRWindowFrameAccumulator(private val startedNs:Long) {
    private val total=TimingBuckets()
    private val nonFirstTotal=TimingBuckets()
    private val deadlineEligible=TimingBuckets()
    private val gpu=TimingBuckets()
    private val draw=TimingBuckets()
    private var rejected=0L
    private var missed=0L
    private var slow=0L
    private var firstDraws=0L
    private var frozen=0L
    private var invalidGpu=0L
    private var unknownDeadline=0L
    private var lastVsync=0L
    fun record(vsyncNs:Long,durationNs:Long,gpuNs:Long,drawNs:Long,
               deadlineNs:Long,first:Boolean,dropped:Int):Boolean {
        // Delayed reports can arrive after a new benchmark starts. The
        // intended-vsync timestamp, not callback receipt, owns this sample.
        if(vsyncNs<startedNs||vsyncNs<=lastVsync||durationNs<0L){
            rejected++
            return false
        }
        lastVsync=vsyncNs
        total.record(durationNs)
        draw.record(drawNs)
        if(gpuNs>=0L)gpu.record(gpuNs) else invalidGpu++
        missed+=dropped.coerceAtLeast(0)
        if(first)firstDraws++ else {
            nonFirstTotal.record(durationNs)
            if(deadlineNs>0L) deadlineEligible.record(durationNs) else unknownDeadline++
            if(deadlineNs>0L&&durationNs>deadlineNs)slow++
            if(durationNs>=700_000_000L)frozen++
        }
        return true
    }
    data class Result(val total:TimingBuckets.Snapshot,val gpu:TimingBuckets.Snapshot,
        val draw:TimingBuckets.Snapshot,val nonFirstTotal:TimingBuckets.Snapshot,
        val deadlineEligible:TimingBuckets.Snapshot,val unknownDeadline:Long,
        val rejected:Long,val missed:Long,val slow:Long,
        val firstDraws:Long,val frozen:Long,val invalidGpu:Long)
    fun finish()=Result(total.snapshotAndReset(),gpu.snapshotAndReset(),draw.snapshotAndReset(),
        nonFirstTotal.snapshotAndReset(),deadlineEligible.snapshotAndReset(),unknownDeadline, rejected,missed,slow,firstDraws,frozen,invalidGpu)
}
