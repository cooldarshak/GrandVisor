package app.grandvisor

import org.json.JSONObject

/** Sampled codec progress is not physical scanout or acoustic output. Count
 * owner changes explicitly; a newly created counter cannot fake progression. */
internal class PlanA22MotionProbe(private val started:Long) {
    private var previousOwner:Any?=null
    private var previousFrames=-1
    private var lastProgress=started
    private var longestGap=0L
    private var lastSample=started
    private var maxSampleInterval=0L
    private var observations=0
    private var ownerChanges=0
    private var noAudioOwner=0
    private var unknownAudioOwner=0
    private var maxDecoders=0
    fun sample(now:Long,owner:Any?,frames:Int,audioDecoders:Int,decoders:Int){
        maxSampleInterval=maxOf(maxSampleInterval,now-lastSample)
        lastSample=now;observations++;maxDecoders=maxOf(maxDecoders,decoders)
        if(audioDecoders==0)noAudioOwner++ else if(audioDecoders<0)unknownAudioOwner++
        if(owner!==previousOwner){
            if(observations>1)ownerChanges++
            previousOwner=owner
        }else if(owner!=null&&frames>=0&&previousFrames>=0&&frames>previousFrames){
            longestGap=maxOf(longestGap,now-lastProgress)
            lastProgress=now
        }
        previousFrames=frames
    }
    fun json(now:Long)=JSONObject().put("scope","POLLED_CODEC_PROGRESS_NOT_PHYSICAL_SCANOUT_OR_AUDIO")
        .put("observations",observations).put("maxSampleIntervalMs",maxSampleInterval)
        .put("maxObservedProgressIntervalMs",maxOf(longestGap,now-lastProgress))
        .put("ownerChanges",ownerChanges).put("peakActiveVideoDecoders",maxDecoders)
        .put("samplesWithoutAudioDecoder",noAudioOwner).put("samplesUnknownAudioDecoder",unknownAudioOwner)
}

/** Union of visible intervals for each bounded role, avoiding double-count
 * when two tiles expose a buffering ring at the same time. */
internal object PlanA22UiVisibility {
    private data class Role(var count:Int=0,var start:Long=0,var total:Long=0)
    val waitRoles = setOf("BUFFERING_RING","PREPARING_COMPOSED_VIDEO","PREPARING_SINGLE_DECODER_SCENE",
        "UPDATING_SELECTED_FEEDS_CENTER","LOCAL_VIDEO_WAIT_BADGE")
    private val roles=waitRoles.associateWith { Role() }.toMutableMap()
    private fun key(role:String)=if(role.startsWith("BUFFERING_RING:"))"BUFFERING_RING" else role
    @Synchronized fun enter(role:String,now:Long){
        val r=roles.getOrPut(key(role)){Role()}
        if(r.count++==0)r.start=now
    }
    @Synchronized fun leave(role:String,now:Long){
        val r=roles[key(role)]?:return
        if(r.count>0&&--r.count==0)r.total+=(now-r.start).coerceAtLeast(0L)
    }
    @Synchronized fun snapshot(now:Long):Map<String,Long> = roles.mapValues{(_,r)->
        r.total+if(r.count>0)(now-r.start).coerceAtLeast(0L) else 0L
    }
    fun delta(before:Map<String,Long>,after:Map<String,Long>):JSONObject=JSONObject().also{out->
        after.forEach{(k,v)->out.put(k,(v-(before[k]?:0L)).coerceAtLeast(0L))}
    }
}


/** Log ingestion counters, not underlying event timestamps or dropped frames. */
internal fun planA22QueueDelta(before:LongArray,after:LongArray,sameCapture:Boolean):JSONObject =
    JSONObject().put("scope","LOG_INGESTION_INTERVAL_NOT_DISPLAY")
        .put("valid",sameCapture&&before.size==3&&after.size==3&&before.indices.all{after[it]>=before[it]})
        .also{out->if(out.getBoolean("valid")){
            out.put("nonblockingRefusals",after[0]-before[0]).put("timedDequeues",after[1]-before[1]).put("unknown",after[2]-before[2])
        }}

/** Use the newly advancing programme as the next switch's baseline after a deliberate rewind. */
internal fun planA22PostSeekProgrammeReady(previousStarts: Long, currentStarts: Long, activeTracks: Int,
                                           landedSink: JSONObject, currentSink: JSONObject): Boolean =
    previousStarts >= 0 && currentStarts > previousStarts && activeTracks == 1 &&
        ProgrammeSinkTrace.verdict(landedSink, currentSink) == "ADVANCING"

internal fun planA22QualityProgrammeReady(starts: Long, current: Long, tracks: Int, flushes: Long,
                                          landed: JSONObject, now: JSONObject): Boolean {
    val landedFlushes = landed.optLong("flushes", -1)
    if (flushes < 0 || landedFlushes < flushes || starts < 0 || current < starts) return false
    if (landedFlushes > flushes) return planA22PostSeekProgrammeReady(starts,current,tracks,landed,now)
    return current > 0 && tracks == 1 && ProgrammeSinkTrace.verdict(landed,now) == "ADVANCING"
}

/** Media3 AudioTrack and decoder receipts describe the platform audio path.
 * Actual acoustic continuity is a device qualification measurement. */
internal fun planA25AudioContinuity(before:JSONObject?,after:JSONObject?,sameOwner:Boolean,muted:Boolean):JSONObject {
    val result=JSONObject().put("scope","MEDIA3_AUDIO_CALLBACKS_NOT_ACOUSTIC_OUTPUT")
    if(muted)return result.put("result","INAPPLICABLE_MUTED")
    if(!sameOwner)return result.put("result","OWNER_CHANGED")
    if(before==null||after==null)return result.put("result","UNVERIFIED")
    val keys=listOf("audioEvents","audioTrackEvents","audioUnderruns","audioSinkErrors","audioPositionStarts")
    val deltas=keys.associateWith { key ->
        val a=before.optLong(key,-1L)
        val b=after.optLong(key,-1L)
        if(a>=0&&b>=a)b-a else -1L
    }
    val sink = ProgrammeSinkTrace.verdict(before.optJSONObject("sink"),after.optJSONObject("sink"))
    result.put("deltas",JSONObject(deltas)).put("sinkProgress",sink)
    val a = before.optJSONObject("sink")
    val b = after.optJSONObject("sink")
    if (a != null && b != null && a.optLong("owner") > 0 && a.optLong("owner")==b.optLong("owner") &&
        a.optLong("pcmEdges",-1)>=0 && b.optLong("pcmEdges")>a.optLong("pcmEdges") &&
        a.optLong("pcmGapsOver20ms",-1)>=0 && b.optLong("pcmGapsOver20ms",-1)>=a.optLong("pcmGapsOver20ms")) {
        val gaps=b.getLong("pcmGapsOver20ms")-a.getLong("pcmGapsOver20ms")
        result.put("pcmGapsOver20ms",gaps)
            .put("pcmEdgesObserved", b.getLong("pcmEdges")-a.getLong("pcmEdges"))
        for (key in listOf("acceptedBytes","positionUs","flushes","pauses","discontinuities","regressions")) {
            val first = a.optLong(key,-1)
            val last = b.optLong(key,-1)
            if (first >= 0 && last >= 0) result.put(key+"Delta", last-first)
        }
        if (gaps>0) result.put("lastPcmGapUs",b.optLong("lastPcmGapUs"))
    }
    return result.put("result",when {
        deltas.values.any { it>0 } || sink in setOf("OWNER_CHANGED","DISRUPTION") -> "AUDIO_DISRUPTION_EVENT_OBSERVED"
        (before.has("sink") || after.has("sink")) && sink != "ADVANCING" -> "UNVERIFIED"
        deltas.values.any { it<0 } || before.optInt("activeAudioTracks",-1)!=1 ||
            after.optInt("activeAudioTracks",-1)!=1 || before.optLong("audioPositionStarts",0)<1 -> "UNVERIFIED"
        else -> "NO_AUDIO_DISRUPTION_EVENT_OBSERVED"
    })
}
