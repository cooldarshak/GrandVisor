package app.grandvisor.tiled

/** A small per-capture throughput history. Never lower the historical 6 s
 * lead on unknown/slow/repeated/failed captures. No codec or DRM changes. */
internal class RollingStartupLead {
    private var lastEnd:Long?=null
    private var count=0
    private var worstRatio=0.0
    private var worstWallMs=0L
    private var observedSpeed=0f
    fun observe(endUs:Long?,elapsedMs:Long,speed:Float,successful:Boolean){
        if(!speed.isFinite()||speed<=0f||speed!=observedSpeed){
            reset();observedSpeed=speed
        }
        if(!successful||endUs==null||elapsedMs !in 1..30_000L){reset();observedSpeed=speed;return}
        val previous=lastEnd
        lastEnd=endUs
        if(previous==null)return
        val advance=endUs-previous
        if(advance<=0L)return
        val ratio=elapsedMs*1000.0*speed/advance
        if(ratio>0.4){count=0;worstRatio=0.0;worstWallMs=0L;return}
        count=(count+1).coerceAtMost(8)
        worstRatio=maxOf(worstRatio,ratio)
        worstWallMs=maxOf(worstWallMs,elapsedMs)
    }
    fun minimumUs(speed:Float):Long{
        val baseline=ArchiveBufferPolicy.protectedLeadUs(speed)
        if(speed!=observedSpeed||count<2||worstRatio>0.4)return baseline
        val safeSpeed=maxOf(1.0,speed.toDouble())
        val measured=kotlin.math.ceil((2*worstWallMs+1000L)*1000.0*safeSpeed).toLong()
        return maxOf((ArchiveBufferPolicy.STARTUP_LEAD_US*safeSpeed).toLong(),measured).coerceAtMost(baseline)
    }
    private fun reset(){lastEnd=null;count=0;worstRatio=0.0;worstWallMs=0L}
}
