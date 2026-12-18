package app.grandvisor

import androidx.compose.runtime.compositionLocalOf
import android.util.Log

/** Explicit experiment options; normal production composition uses the unchanged default. */
internal data class PlanIHudOptions(
    val plainMap: Boolean = false,
    val plainTower: Boolean = false,
    val fullTowerRedraw: Boolean = false,
)
internal val LocalPlanIHudOptions = compositionLocalOf { PlanIHudOptions() }

/** Bounded, opt-in stage tracing. Samples are draw/submit proxies, not scanout.
 * No user IDs, stream URLs, positions of real cars or account data are logged.
 * A null session is the default and imposes no allocations on ordinary playback.
 */
internal object PlanIHudTrace {
    private const val MAX_SERIES = 48
    private const val CAPACITY = 2048
    private const val STRIDE = 8
    private val bounds = longArrayOf(250000,500000,1000000,2000000,4000000,8000000,
        16000000,32000000,64000000,128000000,Long.MAX_VALUE)
    private class Series {
        var count=0L
        var changed=0L
        var objects=0L
        var fresh=0L
        var backwards=0L
        var lastMedia=Long.MIN_VALUE
        var lastFresh=0L
        var maxFreshGap=0L
        var maxDuration=0L
        var total=0L
        var stored=0
        var truncated=0L
        val times=LongArray(CAPACITY)
        val durations=LongArray(CAPACITY)
        val changes=IntArray(CAPACITY)
        val media=LongArray(CAPACITY)
        val bins=LongArray(bounds.size)
        fun add(now:Long,duration:Long,entities:Int,dirty:Int,mediaMs:Long?) {
            count++; changed+=dirty.coerceAtLeast(0); objects+=entities.coerceAtLeast(0)
            val d=duration.coerceAtLeast(0L)
            total+=d;maxDuration=maxOf(maxDuration,d)
            var i=0
            while(i<bounds.lastIndex && d>=bounds[i])i++
            bins[i]++
            if(mediaMs!=null && mediaMs!=lastMedia){
                if(lastMedia!=Long.MIN_VALUE && mediaMs<lastMedia)backwards++
                else if(lastFresh!=0L)maxFreshGap=maxOf(maxFreshGap,now-lastFresh)
                lastMedia=mediaMs;lastFresh=now;fresh++
            }
            if(count==1L||count%STRIDE==0L){
                if(stored<CAPACITY){
                    times[stored]=now;durations[stored]=d;changes[stored]=dirty
                    media[stored]=mediaMs?:Long.MIN_VALUE;stored++
                }else truncated++
            }
        }
        fun percentile(p:Int):Long {
            var seen=0L
            val target=(count*p+99)/100
            for(i in bins.indices){seen+=bins[i];if(seen>=target)return bounds[i].let{if(it==Long.MAX_VALUE)-1L else it}}
            return -1L
        }
    }
    private class Quality {
        var count=0L; var failures=0L; var total=0.0; var max=0.0
        fun add(value:Double,bad:Boolean){count++; if(bad)failures++; total+=value; max=maxOf(max,value)}
    }
    private class Session(val phase:String,val started:Long){
        val quality=LinkedHashMap<String,Quality>()
        val series=LinkedHashMap<String,Series>()
        var rejected=0L
    }
    @Volatile private var current:Session?=null
    @Synchronized fun begin(phase:String){
        check(current==null)
        current=Session(phase,System.nanoTime())
    }
    fun enabled():Boolean=current!=null
    fun record(owner:String,durationNs:Long,count:Int,changed:Int,mediaMs:Long?){
        val s=current?:return
        synchronized(this){
            if(current!==s)return
            val series=s.series[owner]?:run {
                if(s.series.size>=MAX_SERIES){s.rejected++;return}
                Series().also{s.series[owner]=it}
            }
            series.add(System.nanoTime(),durationNs,count,changed,mediaMs)
        }
    }
    @Synchronized fun quality(owner:String,value:Double,bad:Boolean=false){
        val s=current?:return
        if(!value.isFinite() || value<0.0){s.rejected++;return}
        val q=s.quality[owner]?:run{
            if(s.quality.size>=32){s.rejected++;return}
            Quality().also{s.quality[owner]=it}
        }
        q.add(value,bad)
    }
    @Synchronized fun cancel(){current=null}
    fun finish(){
        val s=synchronized(this){val value=checkNotNull(current);current=null;value}
        val elapsed=System.nanoTime()-s.started
        for((owner,v) in s.series){
            Log.i("PitwallPlanI","PLAN_I_STAGE phase=${s.phase} owner=$owner elapsedNs=$elapsed count=${v.count} changed=${v.changed} objects=${v.objects} freshMedia=${v.fresh} backward=${v.backwards} maxFreshGapNs=${v.maxFreshGap} totalNs=${v.total} maxNs=${v.maxDuration} p50UpperNs=${v.percentile(50)} p95UpperNs=${v.percentile(95)} p99UpperNs=${v.percentile(99)} stored=${v.stored} truncated=${v.truncated} stride=$STRIDE")
            for(start in 0 until v.stored step 32){
                val end=minOf(start+32,v.stored)
                val data=(start until end).joinToString(","){i->"${v.times[i]-s.started}:${v.durations[i]}:${v.changes[i]}:${v.media[i]}"}
                Log.i("PitwallPlanI","PLAN_I_RAW phase=${s.phase} owner=$owner start=$start values=$data")
            }
        }
        for((owner,q) in s.quality){
            Log.i("PitwallPlanI","PLAN_I_QUALITY phase=${s.phase} owner=$owner count=${q.count} failures=${q.failures} total=${q.total} max=${q.max}")
        }
        Log.i("PitwallPlanI","PLAN_I_END qualityOwners=${s.quality.size} phase=${s.phase} owners=${s.series.size} rejected=${s.rejected} elapsedNs=$elapsed physicalPresent=UNAVAILABLE")
    }
}
