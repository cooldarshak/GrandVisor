package app.grandvisor

import android.os.SystemClock
import androidx.media3.common.Player
import org.json.JSONObject

/** Keep the listener through the entire action, including retirement and the
 * playback watch that follows a restore. A seek is reported separately from a
 * rebuffer while watching. Never stitch two player owners into one clean span. */
internal class A401Continuity(private val now:()->Long=SystemClock::elapsedRealtime):Player.Listener {
    private var openMs:Long?=null
    private var events=0
    private var elapsedMs=0L
    private var terminal=false

    override fun onPlaybackStateChanged(playbackState:Int) {
        if(playbackState==Player.STATE_BUFFERING) {
            if(openMs==null) {
                openMs=now()
                events++
            }
        } else {
            openMs?.let { elapsedMs+=(now()-it).coerceAtLeast(0L) }
            openMs=null
            if(playbackState==Player.STATE_ENDED || playbackState==Player.STATE_IDLE) terminal=true
        }
    }

    fun result(sameOwner:Boolean,endMs:Long,seek:Boolean)=JSONObject()
        .put("scope",if(seek)"POSITION_CHANGE" else "CONTINUOUS_PLAYBACK")
        .put("events",events).put("ms",elapsedMs+(openMs?.let { (endMs-it).coerceAtLeast(0L) } ?: 0L))
        .put("complete",sameOwner).put("terminal",terminal).put("open",openMs!=null)
}

internal object A401InstalledProbe {
    /** Both windows must be on the very same advancing atlas. Even a fast
     * replacement must not count if it rebuilt or changed the codec epoch.
     * HWUI feedback has its own gates: immediate reveal can supersede the
     * hide callback after EGL has already submitted the matching picture. */
    fun classify(hide:JSONObject,reveal:JSONObject):String {
        val before=hide.optJSONObject("switchTiming")?.optJSONObject("atIntent")
        val after=reveal.optJSONObject("switchTiming")?.optJSONObject("atIntent")
        if(before?.optInt("visibleCount")!=8 || before.optInt("installedCount")!=8 ||
            after?.optInt("visibleCount")!=1 || after.optInt("incomingCount")!=7)return "UNVERIFIED"
        if(after.optInt("installedCount")!=8 || after.optInt("incomingAlreadyInstalled")!=7)
            return "SLOTS_NO_LONGER_INSTALLED"
        if(!reveal.optBoolean("installedProjectionVerified"))return "PROJECTION_NOT_VERIFIED"
        for(key in listOf("firstMovingAtlasGeneration","firstMovingCodecEpoch")) {
            if(hide.optLong(key,-1)<0 || hide.optLong(key)!=reveal.optLong(key,-1))return "GENERATION_CHANGED"
        }
        if(hide.optLong("firstMovingCodecPtsUs",-1)<0 ||
            reveal.optLong("firstMovingCodecPtsUs",-1)<=hide.getLong("firstMovingCodecPtsUs"))return "NO_ADVANCE"
        for(edit in listOf(hide,reveal)) {
            if(!edit.optBoolean("allRequestedFramesVerified") ||
                edit.optString("verdict") !in listOf("WITHIN_INTERNAL_LIMIT","SLOW"))return "UNVERIFIED"
            for(key in listOf("handlerToMatchingLayoutMs","handlerToMovingLayoutSubmissionMs",
                "longestObservedEglGapWithinInteractionMs")) {
                val ms=edit.optDouble(key,Double.NaN)
                if(!ms.isFinite() || ms<0)return "UNVERIFIED"
                if(ms>100.0)return "MISSED"
            }
        }
        return "WITHIN_OBSERVED_LIMITS"
    }
}
