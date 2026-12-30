package app.grandvisor

/** A delayed control belongs to these exact installed owners, not merely to
 * a tile ID or equal descriptor. Null is an identity too. */
internal class ControlSeekOwner(
    private val leader: Any?, private val feed: Any?, private val sceneHost: Any?,
    private val atlas: Any?, private val nativeCast: Any?, private val preparingCast: Any?,
    private val bakedCast: Any?,
) {
    fun matches(other: ControlSeekOwner): Boolean =
        leader === other.leader && feed === other.feed && sceneHost === other.sceneHost &&
            atlas === other.atlas && nativeCast === other.nativeCast &&
            preparingCast === other.preparingCast && bakedCast === other.bakedCast

    /** A rolling window can replace its atlas while a seek waits. The same
     * programme and producer must still own the newly published local scene. */
    fun followsRollingPublication(now: ControlSeekOwner, producer: Any?, currentProducer: Any?,
                                  handoff: Any?, installedHost: Any?, selectionMatches: Boolean): Boolean =
        selectionMatches && producer != null && producer === currentProducer &&
            (handoff == null || handoff === producer) &&
            installedHost != null && now.sceneHost === installedHost && now.atlas != null &&
            (sceneHost == null || sceneHost === installedHost) &&
            leader != null && feed != null && leader === now.leader && feed === now.feed &&
            nativeCast == null && preparingCast == null && bakedCast == null &&
            now.nativeCast == null && now.preparingCast == null && now.bakedCast == null

}

/** Fixed native seek command result. Negative one denotes no target. */
internal data class NativeSeekResult(val effect:Int,val returned:Long,val pending:Long)

/** Main-owner fixed-window coalescing. No preview decoder or approximate final seek. */
internal class ControlSeekBatch {
    companion object { const val WINDOW_MS = 80L }
    private val mutableBusy = kotlinx.coroutines.flow.MutableStateFlow(false)
    val busySignal: kotlinx.coroutines.flow.StateFlow<Boolean> get() = mutableBusy
    var targetMs: Long? = null
        private set(value) {
            field = value
            mutableBusy.value = value != null
        }
    private var observer:((Int,Long,Long,Long,Int)->Unit)?=null
    private var authority:((Int,Long)->NativeSeekResult?)?=null
    // A reporting callback can re-enter and install another owner, even
    // with the same function object. Its timer must never inherit this reply.
    private var binding=0L
    private var command=0L
    private var rejectAuthority:(()->Unit)?=null
    private val authorityTrace = PlanA31OwnerTrace.Owner()
    internal var referenceDecisions=0L
        private set
    fun setObserver(value:((Int,Long,Long,Long,Int)->Unit)?) {
        check(value==null||targetMs==null)
        authority=null;rejectAuthority=null
        if(value!=null)binding++
        observer=value
    }
    /** Accepted clear-route reducer. The reference is evaluated only on fallback. */
    fun setAuthority(value:((Int,Long)->NativeSeekResult?)?,onRejected:(()->Unit)?=null) {
        check(value==null||targetMs==null)
        if(value!=null)binding++
        observer=null
        authority=value;rejectAuthority=onRejected
    }
    private fun platformReceipt(op:Int,arg:Long,r:NativeSeekResult):Boolean = when(op) {
        // Check required platform timer ownership/target receipt, rather than
        // executing the fallback reducer to supply an expected result.
        1->r.returned==-1L&&r.pending==arg.coerceAtLeast(0L)&&
            ((r.effect==1&&targetMs==null)||(r.effect==2&&targetMs!=null))
        2->r.effect==3&&r.pending==-1L&&r.returned==(targetMs?:-1L)
        3->r.effect==4&&r.returned==-1L&&r.pending==-1L
        else->false
    }
    private fun apply(op:Int,arg:Long,reference:()->NativeSeekResult):NativeSeekResult {
        fun fallback(): NativeSeekResult {
            referenceDecisions++
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.SEEK_REFERENCE_DECISION)
            return reference()
        }
        val issued=++command
        val owner=binding
        fun superseded()=issued!=command || owner!=binding
        val nativeAuthority=authority
        var accepted = false
        val result=if(nativeAuthority!=null){
            val native=try{nativeAuthority(op,arg)}catch(_:Exception){null}catch(_:LinkageError){null}
            if(superseded())return NativeSeekResult(0,-1L,-1L)
            if(native!=null&&authority===nativeAuthority&&platformReceipt(op,arg,native)){
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SEEK_CANDIDATE_MATCH)
                accepted = true
                native
            }else{
                if(authority===nativeAuthority){
                    val rejected=rejectAuthority
                    authority=null;rejectAuthority=null
                    PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
                    rejected?.let { runCatching{it()} }
                }
                if(superseded())return NativeSeekResult(0,-1L,-1L)
                fallback()
            }
        }else fallback()
        targetMs=result.pending.takeUnless{it==-1L}
        authorityTrace.decision("session.seek", owner, issued, nativeAuthority != null, accepted,
            accepted, !accepted, if (nativeAuthority == null) "PLATFORM" else "BOUND_SESSION",
            if (accepted) "NONE" else if (nativeAuthority == null) "PLATFORM_ROUTE" else "NATIVE_REFUSED")
        observer?.let{runCatching{it(op,arg,result.returned,result.pending,result.effect)}}
        return result
    }
    /** True only for the first request; later requests replace it without extending the timer. */
    fun offer(target: Long): Boolean = apply(1,target) {
        NativeSeekResult(if(targetMs==null)1 else 2,-1L,target.coerceAtLeast(0L))
    }.effect==1
    fun take(): Long? = apply(2,0L){NativeSeekResult(3,targetMs?:-1L,-1L)}.returned.takeUnless{it==-1L}
    fun clear() { apply(3,0L){NativeSeekResult(4,-1L,-1L)} }
}
