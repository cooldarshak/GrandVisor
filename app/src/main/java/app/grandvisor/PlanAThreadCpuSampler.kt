package app.grandvisor

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Optional endpoint sampler. Call on an IO worker only; schedstat CPU and
 * run-queue time are independent of wall, GPU, codec and SurfaceFlinger time. */
internal object PlanAThreadCpuSampler {
    private const val LIMIT=64
    private const val ENUMERATION_LIMIT=256
    internal enum class Role { MAIN, HUD_GL_MAP, HUD_GL_TOWER, HUD_GL_COMBINED, HUD_GL_OTHER,
        HUD_RAW_MAP, HUD_RAW_TOWER, HUD_RAW_COMBINED, HUD_RAW_OTHER,
        HWUI_RENDER, VIDEO_GL, VIDEO_TEXTURE_LATCH, MEDIA_CODEC, MEDIA3_PLAYBACK, NETWORK, ARCHIVE, RUNTIME_GC_FINALIZER, OTHER }
    internal data class ThreadSample(val tid:Int,val startTicks:Long,val cpuNs:Long,val queuedNs:Long,
                                     val role:Role=Role.OTHER)
    internal data class Snapshot(val threads:Map<Int,ThreadSample>,val observed:Int,val unavailable:Int,val omitted:Int)
    private data class Candidate(val tid:Int,val directory:File,val startTicks:Long,val role:Role)

    /** Linux comm is limited to 15 visible bytes. Explicit names distinguish
     * map/tower without retaining any arbitrary thread names in receipts. */
    internal fun hudThreadName(role:String,raw:Boolean):String {
        val kind=when(role.substringBefore('-').lowercase()){
            "map","track","edge","pit"->"map";"tower"->"tower";"combined","both"->"both";else->"other"
        }
        return "GV-${if(raw)"raw"else"gl"}-$kind"
    }
    internal fun roleFor(name:String,main:Boolean=false):Role {
        if(main)return Role.MAIN
        return when {
            name=="GV-gl-map"->Role.HUD_GL_MAP
            name=="GV-gl-tower"->Role.HUD_GL_TOWER
            name=="GV-gl-both"->Role.HUD_GL_COMBINED
            name.startsWith("GV-gl-")||name.startsWith("PitwallOverlayG")->Role.HUD_GL_OTHER
            name=="GV-raw-map"->Role.HUD_RAW_MAP
            name=="GV-raw-tower"->Role.HUD_RAW_TOWER
            name=="GV-raw-both"->Role.HUD_RAW_COMBINED
            name.startsWith("GV-raw-")||name.startsWith("PitwallRawHud")->Role.HUD_RAW_OTHER
            name.startsWith("RenderThread")->Role.HWUI_RENDER
            name.startsWith("GrandVisorSingl")->Role.VIDEO_GL
            name.startsWith("PitwallTextureL")->Role.VIDEO_TEXTURE_LATCH
            name.startsWith("ExoPlayer:Play")->Role.MEDIA3_PLAYBACK
            name.startsWith("MediaCodec")||name.startsWith("CodecLooper")->Role.MEDIA_CODEC
            name.startsWith("OkHttp")||name.startsWith("Cronet")||name.startsWith("tokio-runtime")||name.startsWith("PitwallPlanRQui")->Role.NETWORK
            name.startsWith("GrandVisorVod")||name.startsWith("PitwallCmaf")||name.startsWith("pitwall-native")->Role.ARCHIVE
            name.startsWith("HeapTaskDaemon")||name.startsWith("GC Thread")||name.startsWith("Finalizer")->Role.RUNTIME_GC_FINALIZER
            else->Role.OTHER
        }
    }
    internal fun startTicks(stat:String):Long? {
        val close=stat.lastIndexOf(')')
        if(close<0 || close+1>=stat.length)return null
        return stat.substring(close+1).trim().split(Regex("\\s+"))
            .getOrNull(19)?.toLongOrNull()?.takeIf{it>=0}
    }
    private fun candidate(tid:Int,dir:File,mainTid:Int):Candidate?=runCatching{
        val stat=File(dir,"stat").readText()
        val begin=stat.indexOf('(')
        val end=stat.lastIndexOf(')')
        if(begin<0||end<=begin)return@runCatching null
        Candidate(tid,dir,startTicks(stat)?:return@runCatching null,
            roleFor(stat.substring(begin+1,end),tid==mainTid))
    }.getOrNull()

    fun sample(root:File=File("/proc/self/task"),mainTid:Int=android.os.Process.myPid()):Snapshot {
        val all=root.listFiles()?.mapNotNull { it.name.toIntOrNull()?.let { tid->tid to it } }
            ?.sortedBy { it.first } ?: return Snapshot(emptyMap(),0,1,0)
        val values=linkedMapOf<Int,ThreadSample>()
        var unavailable=0
        // A late-created HUD worker must not disappear merely because older
        // generic worker TIDs consumed the 64 endpoint slots. Enumeration
        // is bounded, and omitted/failed roles keep the whole result partial.
        val candidates=all.take(ENUMERATION_LIMIT).mapNotNull{(tid,dir)->
            candidate(tid,dir,mainTid).also{if(it==null)unavailable++}
        }.sortedWith(compareBy<Candidate>{it.role==Role.OTHER}.thenBy{it.tid})
        val selected=candidates.take(LIMIT)
        val omitted=(all.size-(selected.size+unavailable)).coerceAtLeast(0)
        for(item in selected) {
            val value=runCatching {
                val stats=MainThreadSchedule.parse(File(item.directory,"schedstat").readText()) ?: return@runCatching null
                val after=candidate(item.tid,item.directory,mainTid)?:return@runCatching null
                if(after.startTicks!=item.startTicks||after.role!=item.role)return@runCatching null
                ThreadSample(item.tid,item.startTicks,stats.cpuNs,stats.queuedNs,item.role)
            }.getOrNull()
            if(value==null)unavailable++ else values[item.tid]=value
        }
        return Snapshot(values,all.size,unavailable,omitted)
    }
    fun compare(before:Snapshot,after:Snapshot,foreground:String):JSONObject {
        val rows=JSONArray();var churn=0
        val cpu=LongArray(Role.entries.size)
        val queued=LongArray(Role.entries.size)
        val counts=IntArray(Role.entries.size)
        for((tid,a) in after.threads) {
            val b=before.threads[tid]
            if(b==null || b.startTicks!=a.startTicks || b.role!=a.role ||
                a.cpuNs<b.cpuNs || a.queuedNs<b.queuedNs) {churn++;continue}
            val cpuDelta=a.cpuNs-b.cpuNs
            val queueDelta=a.queuedNs-b.queuedNs
            cpu[a.role.ordinal]+=cpuDelta;queued[a.role.ordinal]+=queueDelta;counts[a.role.ordinal]++
            rows.put(JSONObject().put("tid",tid).put("role",a.role.name)
                .put("cpuNs",cpuDelta).put("runQueueNs",queueDelta))
        }
        churn+=before.threads.keys.count{it !in after.threads}
        val roles=JSONArray()
        for(role in Role.entries)if(counts[role.ordinal]>0)
            roles.put(JSONObject().put("role",role.name).put("matchedThreads",counts[role.ordinal])
                .put("cpuNs",cpu[role.ordinal]).put("runQueueNs",queued[role.ordinal]))
        return JSONObject().put("scope","MATCHED_THREAD_SCHEDSTAT_ENDPOINTS_NOT_WALL_OR_GPU")
            .put("status",if(foreground=="NO_FOREGROUND_TRANSITION_OBSERVED" && rows.length()>0 && before.observed>0 && after.observed>0 && before.unavailable==0 && after.unavailable==0 && before.omitted==0 && after.omitted==0 && churn==0) "COMPLETE_ENDPOINTS" else "PARTIAL_OR_UNKNOWN")
            .put("foreground",foreground).put("threads",rows).put("roleTotalsMatchedOnly",roles)
            .put("roleBasis","NAME_ALLOWLIST_MATCHED_ENDPOINTS_NOT_STACK_ATTRIBUTION")
            .put("threadChurnOrReset",churn)
            .put("beforeObservedThreads",before.observed).put("afterObservedThreads",after.observed)
            .put("beforeUnavailable",before.unavailable).put("afterUnavailable",after.unavailable)
            .put("beforeOmitted",before.omitted).put("afterOmitted",after.omitted)
            .put("surfaceFlinger","UNKNOWN").put("gpu","UNKNOWN")
    }
}
