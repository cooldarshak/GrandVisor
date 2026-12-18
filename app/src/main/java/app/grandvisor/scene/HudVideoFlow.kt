package app.grandvisor.scene

/** One outcome per actual scheduled GL callback, only for clear proof.
 * Intentional pacing deferrals are not repeats or missed submissions.
 * A gap is observed lack of new GL submissions, not a diagnosis of network,
 * decoder starvation, physical repeat slots, or SurfaceFlinger scanout. */
internal enum class HudVideoOutcome { FRESH, REPEAT_LAYOUT, REPEAT_PENDING, INTENTIONAL_DEFER, NO_IMAGE_SWAP, DRAW_UNAVAILABLE }
internal class HudVideoFlow(private val startedNs:Long,private val initialHz:Float) {
    private val counts=LongArray(HudVideoOutcome.entries.size)
    private var lastFresh=0L
    private var maxGap=0L
    private var longGaps=0L
    private var lowHz=initialHz.takeIf{it.isFinite()&&it>0}
    private var highHz=lowHz
    private var invalidHz=lowHz==null
    private var sealed=false
    private var presented=0L
    private var maxPresentDelay=0L
    @Synchronized fun observePresentation(submittedNs:Long,presentedNs:Long){
        if(sealed || submittedNs<startedNs || presentedNs<submittedNs)return
        presented++
        maxPresentDelay=maxOf(maxPresentDelay,presentedNs-submittedNs)
    }
    @Synchronized fun observe(outcome:HudVideoOutcome,nowNs:Long,hz:Float){
        if(sealed||nowNs<startedNs)return
        if(!hz.isFinite()||hz<=0f)invalidHz=true
        else{lowHz=minOf(lowHz?:hz,hz);highHz=maxOf(highHz?:hz,hz)}
        counts[outcome.ordinal]++
        if(outcome==HudVideoOutcome.FRESH){
            if(lastFresh>0&&nowNs>=lastFresh){
                val gap=nowNs-lastFresh
                maxGap=maxOf(maxGap,gap)
                if(gap>100_000_000L)longGaps++
            }
            lastFresh=nowNs
        }
    }
    data class Snapshot(val fresh:Long,val layoutRepeat:Long,val pendingRepeat:Long,val deferred:Long,
        val noImage:Long,val unavailable:Long,val longGaps:Long,val maxGapNs:Long,
        val tailWithoutFreshNs:Long,val refreshMin:Float,val refreshMax:Float,
        val compositorPresentations:Long=0,val maxCompositorDelayNs:Long=0) {
        fun fields(suffix:String)="flowFresh$suffix=$fresh flowLayoutRepeat$suffix=$layoutRepeat "+
            "flowPendingRepeat$suffix=$pendingRepeat flowDeferred$suffix=$deferred "+
            "flowNoImage$suffix=$noImage flowUnavailable$suffix=$unavailable "+
            "flowLongGaps$suffix=$longGaps flowMaxGapNs$suffix=$maxGapNs "+
            "flowTailNs$suffix=$tailWithoutFreshNs flowMinHz$suffix=$refreshMin flowMaxHz$suffix=$refreshMax "+
            "compositorCount$suffix=$compositorPresentations compositorMaxDelayNs$suffix=$maxCompositorDelayNs "+
            "compositorEvidence$suffix=${if(compositorPresentations>0) "CLEAR_EGL_TIMESTAMP" else "UNAVAILABLE"}"
    }
    @Synchronized fun finish(nowNs:Long):Snapshot{
        check(!sealed);sealed=true
        return Snapshot(counts[0],counts[1],counts[2],counts[3],counts[4],counts[5],
            longGaps,maxGap,(nowNs-(if(lastFresh>0L)lastFresh else startedNs)).coerceAtLeast(0L),
            if(invalidHz)-1f else lowHz?:-1f,if(invalidHz)-1f else highHz?:-1f,presented,maxPresentDelay)
    }
}
