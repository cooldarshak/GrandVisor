package app.grandvisor

import org.json.JSONObject

/**
 * A seek can finish displaying a picture before Media3 reports that its
 * restarted AudioTrack is advancing. Only attribute a start to the seek
 * inside this fenced interval. Never relax a camera action's continuity test.
 */
internal object A401SeekRecovery {
    const val LIMIT_MS = 2_000L

    fun ready(before:JSONObject,landed:JSONObject,current:JSONObject):Boolean {
        val old=before.optJSONObject("sink") ?: return false
        val at=landed.optJSONObject("sink") ?: return false
        val now=current.optJSONObject("sink") ?: return false
        val flushed=at.optLong("flushes",-1)>old.optLong("flushes",-1)
        return (!flushed || current.optLong("audioPositionStarts")>before.optLong("audioPositionStarts")) &&
            current.optInt("activeAudioTracks")==1 && now.optLong("pcmEdges")>at.optLong("pcmEdges") &&
            ProgrammeSinkTrace.verdict(at,now)=="ADVANCING"
    }

    /** Keep the original platform verdict alongside the scoped explanation.
     * Unavailable, stale or reset counters cannot establish recovery. */
    fun report(action:JSONObject,current:JSONObject?,sameOwner:Boolean,sameDispatch:Boolean,
               buffering:JSONObject?,muted:Boolean,elapsedMs:Long):JSONObject {
        val before=action.optJSONObject("before")?.optJSONObject("decoderLifecycle")
        val landed=action.optJSONObject("after")?.optJSONObject("decoderLifecycle")
        val raw=planA25AudioContinuity(landed,current,sameOwner,muted)
        val out=JSONObject().put("scope","SEEK_READY_TO_PROGRAMME_ADVANCING")
            .put("elapsedMs",elapsedMs).put("sameOwner",sameOwner).put("sameDispatch",sameDispatch)
            .put("after",current).put("playerBuffering",buffering).put("rawContinuity",raw)
        fun result(status:String,reason:String)=out.put("status",status).put("reason",reason)
        fun fail(reason:String)=result("DISRUPTION",reason)
        fun unknown(reason:String)=result("UNVERIFIED",reason)
        if(!sameDispatch || action.isNull("seekDispatchAtElapsedMs"))return unknown("DISPATCH")
        if(!sameOwner)return fail("OWNER_CHANGED")
        if(muted)return unknown("MUTED")
        if(buffering==null)return unknown("MISSING_PLAYER")
        if(buffering.optInt("events",0)!=0 || buffering.optBoolean("terminal"))return fail("POST_SEEK_BUFFERING")
        if(before==null || landed==null || current==null)return unknown("MISSING_LIFECYCLE")
        val old=before.optJSONObject("sink") ?: return unknown("MISSING_SINK")
        val at=landed.optJSONObject("sink") ?: return unknown("MISSING_SINK")
        val now=current.optJSONObject("sink") ?: return unknown("MISSING_SINK")
        if(old.optLong("owner")<=0)return unknown("MISSING_OWNER")
        if(old.optLong("owner")!=at.optLong("owner") || at.optLong("owner")!=now.optLong("owner"))
            return fail("SINK_CHANGED")
        fun delta(a:JSONObject,b:JSONObject,key:String):Long {
            val start=a.optLong(key,-1)
            val end=b.optLong(key,-1)
            return if(start>=0 && end>=start)end-start else -1
        }
        // Track recreation can be part of the seek itself. An underrun, a
        // decoder restart or a PCM hole anywhere in the interval cannot.
        for(key in listOf("audioUnderruns","audioSinkErrors","audioEvents","pcmGapsOver20ms")) {
            val during=if(key=="pcmGapsOver20ms")delta(old,at,key) else delta(before,landed,key)
            val after=if(key=="pcmGapsOver20ms")delta(at,now,key) else delta(landed,current,key)
            if(during>0 || after>0)return fail(key)
            if(during<0 || after<0)return unknown(key)
        }
        val flushes=delta(old,at,"flushes")
        val tracks=delta(before,landed,"audioTrackEvents")
        if(flushes<0 || tracks<0)return unknown("SEEK_COUNTERS")
        if(flushes>1 || tracks>2 || tracks>0 && flushes==0L)return fail("EXTRA_RESTART")
        for(key in listOf("pauses","regressions","discontinuities")) {
            val transitions=delta(old,at,key)
            if(transitions<0)return unknown(key)
            if(transitions>flushes)return fail("EXTRA_SEEK_TRANSITION")
        }
        if(delta(landed,current,"audioTrackEvents")>0 || raw.optString("sinkProgress")=="DISRUPTION")
            return fail("POST_SEEK_RESET")
        val early=delta(before,landed,"audioPositionStarts")
        val late=delta(landed,current,"audioPositionStarts")
        out.put("startsAtReadiness",early).put("startsAfterReadiness",late).put("seekFlushes",flushes)
        if(early<0 || late<0 || delta(landed,current,"audioTrackEvents")<0)return unknown("START_COUNTERS")
        if(early+late>flushes)return fail("UNEXPECTED_START")
        if(!buffering.optBoolean("complete") || !buffering.has("events") ||
            before.optInt("activeAudioTracks")!=1 || landed.optInt("activeAudioTracks")!=1 ||
            before.optLong("audioPositionStarts")<1 || elapsedMs !in 0L..LIMIT_MS ||
            !ready(before,landed,current))return unknown("RECOVERY_NOT_OBSERVED")
        return result("RECOVERED",when {
            late==1L -> "START_AFTER_SEEK_READINESS"
            early==1L -> "START_BY_SEEK_READINESS"
            else -> "ADVANCING_WITHOUT_RESET"
        })
    }
}
