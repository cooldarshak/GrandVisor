package app.grandvisor.tiled

import app.grandvisor.DiagnosticLogs
import app.grandvisor.PlanA2ActivationEvidence
import app.grandvisor.NativeSessionShadow

/** Native FIFO state for an actual ArchiveWorkAdmission lane. The native
 * result owns candidate admission/poll/claim decisions; the Kotlin lock and
 * condition remain the platform synchronization adapter. On an invalid
 * result, the adapter retires this model and falls back to its mirrored lane.
 * No provider/network operations cross this boundary. */
internal class ArchiveLaneCandidate(
    maxWaiters:Int,
    private val isEnabled:()->Boolean = { enabled },
    private val open:(Int)->Long = { NativeSessionShadow.nativeLaneOpen(NativeSessionShadow.VERSION,it) },
    private val event:(Long,Int,Long)->Int = { h,o,t ->
        val start=PlanA2ActivationEvidence.boundaryStart()
        val result=NativeSessionShadow.nativeLaneEvent(NativeSessionShadow.VERSION,h,o,t)
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.LANE_JNI,start,result in 1..7,24L,4L)
        result
    },
    private val release:(Long)->Int = { NativeSessionShadow.nativeLaneRetire(NativeSessionShadow.VERSION,it) },
    private val report:((String)->Unit)? = null,
) {
    companion object {
        @Volatile var enabled=false
        const val ENTER=1; const val POLL=2; const val CLAIM=3
        const val CANCEL=4; const val RELEASE=5; const val CLOSE=6; const val TRY_CLAIM=7
        const val ACTIVE=1; const val QUEUED=2; const val FULL=3
        const val CLOSED=4; const val READY=5; const val WAIT=6; const val OK=7
        private val ids=java.util.concurrent.atomic.AtomicLong()
    }
    private val trace=ids.incrementAndGet()
    private val requested=isEnabled()
    private var handle=if(requested) attempt(0L){open(maxWaiters)}else 0L
    // Read under the same admission lock as candidateDecision. An attempted
    // event with an invalid reply is distinct from a missing native model.
    val attached get() = handle > 0
    enum class Decision { UNAVAILABLE, DISABLED, REFUSED, ACCEPTED }
    var lastDecision = Decision.UNAVAILABLE
        private set
    private var serial=0L
    private var events=0L
    init {
        if (requested && handle <= 0) PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.LANE_FALLBACK)
        safeReport {
            val verdict = if (handle > 0) "ACTIVE" else "UNAVAILABLE"
            "A3_NATIVE_ARCHIVE_LANE trace=$trace op=OPEN cap=$maxWaiters verdict=$verdict"
        }
    }
    fun ticket():Long = if(handle>0)++serial else 0L
    fun candidateDecision(op:Int,ticket:Long,lockAccepts:(Int)->Boolean={true}):Int? {
        lastDecision = Decision.UNAVAILABLE
        if(handle<=0)return null
        if(!isEnabled()){
            lastDecision = Decision.DISABLED
            retire()
            return null
        }
        val actual=attempt(0){event(handle,op,ticket)}
        val valid=when(op){
            ENTER->actual in ACTIVE..CLOSED
            POLL->actual==READY||actual==WAIT||actual==CLOSED
            TRY_CLAIM->actual==ACTIVE||actual==WAIT||actual==CLOSED
            CLAIM->actual==ACTIVE
            CANCEL,RELEASE,CLOSE->actual==OK
            else->false
        }
        val accepted=valid&&lockAccepts(actual)
        lastDecision = if (accepted) Decision.ACCEPTED else Decision.REFUSED
        events++
        safeReport {
            val result=if(accepted)"verdict=APPLIED authority=RUST" else
                "verdict=FALLBACK authority=KOTLIN reason=${if(valid)"LOCK_STATE" else "INVALID_NATIVE_RECEIPT"}"
            "A3_NATIVE_ARCHIVE_LANE trace=$trace seq=$events op=$op ticket=$ticket actual=$actual $result"
        }
        PlanA2ActivationEvidence.mark(if(accepted)PlanA2ActivationEvidence.Event.LANE_APPLIED else PlanA2ActivationEvidence.Event.LANE_FALLBACK)
        if(!accepted){retire();return null}
        return actual
    }
    fun retire() {
        val old=handle
        handle=0
        if(old<=0)return
        val retired=attempt(0){release(old)}==1
        safeReport{"A3_NATIVE_ARCHIVE_LANE trace=$trace events=$events close=${if(retired)"CONFIRMED" else "UNCONFIRMED"} scope=ADMISSION_AUTHORITY"}
    }
    private inline fun safeReport(text:()->String){
        val sink=report
        if(sink!=null)runCatching{sink(text())}
        else if(DiagnosticLogs.recording)runCatching{android.util.Log.i("PitwallPlanA2",text())}
    }
    private fun <T> attempt(fallback:T,work:()->T):T =
        try{work()}catch(_:Exception){fallback}catch(_:LinkageError){fallback}
}
