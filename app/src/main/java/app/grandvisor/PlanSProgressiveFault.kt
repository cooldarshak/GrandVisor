package app.grandvisor

import org.json.JSONObject

/** An explicitly armed single diagnostic failure after an admitted native prefix.
 * The exact fragment generation is required for all recovery evidence. */
internal class PlanSProgressiveFault(private val now:()->Long){
    data class Scope(val session:Long,val number:Int,val epoch:Long)
    data class Snapshot(val claimed:Boolean,val thrown:Boolean,val earlyRead:Boolean,
        val retryVerified:Boolean,val armedAtMs:Long,val thrownAtMs:Long,val verifiedAtMs:Long){
        fun json()=JSONObject().put("claimed",claimed).put("thrown",thrown).put("earlyRead",earlyRead)
            .put("retryVerified",retryVerified).put("armedAtMs",armedAtMs).put("thrownAtMs",thrownAtMs)
            .put("verifiedAtMs",verifiedAtMs)
    }
    private var armed=false
    private var armedAt=-1L
    private var scope:Scope?=null
    private var lastEarly:Scope?=null
    private var early=false
    private var thrownAt=-1L
    private var verifiedAt=-1L
    @Synchronized fun arm(){
        check(!armed && scope==null)
        armed=true;armedAt=now();lastEarly=null
    }
    @Synchronized fun claim(candidate:Scope,prefixPublished:Boolean):Boolean{
        if(!armed || !prefixPublished || scope!=null || now()-armedAt>60_000L)return false
        scope=candidate;early=lastEarly==candidate;return true
    }
    @Synchronized fun markThrown(candidate:Scope):Boolean{
        if(!armed || scope!=candidate || thrownAt>=0)return false
        thrownAt=now();return true
    }
    @Synchronized fun noteEarlyRead(candidate:Scope){
        if(!armed)return
        lastEarly=candidate
        if(scope==candidate)early=true
    }
    @Synchronized fun noteRetryVerified(candidate:Scope){
        if(scope==candidate && thrownAt>=0 && verifiedAt<0)verifiedAt=now()
    }
    @Synchronized fun disarm(){armed=false;lastEarly=null}
    @Synchronized fun snapshot()=Snapshot(scope!=null,thrownAt>=0,early,verifiedAt>=0,armedAt,thrownAt,verifiedAt)
    companion object{const val STALL_MS=3_000L}
}

/** One local Media3 segment-open failure, independent of progressive prefix eligibility. */
internal class PlanTSegmentOpenFault(private val now: () -> Long) {
    data class Request(val scope: PlanSProgressiveFault.Scope, val offset: Long, val length: Long)
    private var expiresMs = -1L
    private var failed: Request? = null
    private var reopened = false
    @Synchronized fun arm() { check(expiresMs < 0); failed = null; reopened = false; expiresMs = now() + 60_000L }
    @Synchronized fun disarm() { expiresMs = -1L }
    @Synchronized fun failOpen(request: Request): Boolean {
        if (now() > expiresMs || failed != null) return false
        failed = request
        return true
    }
    @Synchronized fun readAfterOpen(request: Request) {
        if (now() <= expiresMs && failed == request) reopened = true
    }
    @Synchronized fun isArmed() = now() <= expiresMs
    @Synchronized fun verdict() = when {
        reopened -> "SAME_SEGMENT_RANGE_READ_AFTER_REOPEN"
        failed != null -> "INJECTED_NO_MATCHING_READ"
        else -> "NO_MEDIA_OPEN_DURING_WINDOW"
    }
}

/** Only the dedicated suite installs an owner; normal playback cannot inject.
 * Counts distinguish DataSource bytes from actual first-render callbacks. */
internal object PlanSProgressiveDiagnostics {
    class Run(val trialId:Long){
        val fault=PlanSProgressiveFault(android.os.SystemClock::elapsedRealtime)
        val segmentOpen = PlanTSegmentOpenFault(android.os.SystemClock::elapsedRealtime)
        private var reads=0L
        private var early=0L
        private var late=0L
        private var eglEarly=0L
        private var eglLate=0L
        @Synchronized fun read(scope:PlanSProgressiveFault.Scope){reads++;fault.noteEarlyRead(scope)}
        @Synchronized fun render(beforeParent:Boolean){if(beforeParent)early++ else late++}
        @Synchronized fun eglObserved(beforeParent:Boolean){if(beforeParent)eglEarly++ else eglLate++}
        @Synchronized fun snapshot()=JSONObject().put("localEarlyReads",reads)
            .put("localReadsBeforeParentValidation",reads)
            .put("localEarlyReadScope","BEFORE_LOCAL_PARENT_VALIDATION_NOT_NETWORK_RECEIPT")
            .put("renderBeforeParent",early).put("renderAfterParent",late)
            .put("eglObservedBeforeParent",eglEarly).put("eglObservedAfterParent",eglLate)
            .put("eglObservationScope","EXACT_CLEAR_EGL_TIMESTAMP_OBSERVED_NOT_PHYSICAL_SCANOUT")
            .put("fault",fault.snapshot().json())
    }
    @Volatile private var active:Run?=null
    @Synchronized fun begin(trialId:Long):Run{
        check(active==null)
        return Run(trialId).also{active=it}
    }
    fun forTrial(trialId:Long):Run?=active?.takeIf{it.trialId==trialId}
    @Synchronized fun disarm(){active?.fault?.disarm();active?.segmentOpen?.disarm()}
    @Synchronized fun end(run:Run){run.fault.disarm();run.segmentOpen.disarm();if(active===run)active=null}
}
