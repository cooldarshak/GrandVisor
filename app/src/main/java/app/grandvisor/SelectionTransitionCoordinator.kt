package app.grandvisor

/** Main selection intent and installed presentation have separate lifetimes.
 * Completion of an offer is not proof that a replacement picture was installed. */
internal class SelectionTransitionCoordinator<Installed, Request>(
    private val nativeCandidateEligible:()->Boolean={true},
) {
    data class Pending<Request>(val epoch: Long, val request: Request)
    @Volatile private var epoch = 0L
    fun currentEpoch(): Long = epoch
    private var shadow:NativeSelectionShadowObserver?=null
    private var candidate=false
    private var requestSerial=0L
    private var publicationSerial=0L
    private var restorePermitted=false
    private var candidateReport:((String)->Unit)?=null
    private val ownership = PlanA31OwnerTrace.Owner()
    private var ordinaryCandidate = false

    /** Attach only at a quiescent boundary. The candidate's Rust reducer owns
     * eligible scalar transitions; Kotlin retains request payloads and checks
     * owner/route receipts before platform effects. */
    @Synchronized fun enableNativeShadow(report:(String)->Unit):Boolean =
        enableNative(false,report)
    @Synchronized fun enableNativeCandidate(report:(String)->Unit):Boolean =
        enableNative(true,report)

    @Synchronized fun enableOrdinaryCandidate(report:(String)->Unit):Boolean =
        enableNative(true,report,ordinary=true) { DiagnosticLogs.recording }

    private fun enableNative(useCandidate:Boolean,report:(String)->Unit,ordinary:Boolean=false,
                             traceSuccess:()->Boolean={true}):Boolean {
        if(shadow!=null)return candidate==useCandidate && ordinaryCandidate==ordinary
        if(pending!=null)return false
        shadow=NativeSelectionShadowObserver.open(epoch,installed,report,useCandidate,traceSuccess)
        candidate=shadow!=null&&useCandidate
        ordinaryCandidate=candidate&&ordinary
        candidateReport=report.takeIf{candidate}
        return shadow!=null
    }

    @Synchronized fun disableNativeShadow() {
        val previous=shadow
        shadow=null
        candidate=false
        ordinaryCandidate=false
        candidateReport=null
        previous?.close()
    }

    private fun retireFailed(owner:NativeSelectionShadowObserver) {
        if(shadow===owner){shadow=null;candidate=false;ordinaryCandidate=false;candidateReport=null}
        // Even a malformed native receipt retires this exact handle. close()
        // is idempotent and defers retirement if the native registry is busy.
        owner.close()
    }

    private fun mismatch(owner:NativeSelectionShadowObserver,reason:String) {
        PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
        runCatching{candidateReport?.invoke("A3_SESSION verdict=UNQUALIFIED reason=$reason")}
        retireFailed(owner)
    }

    private fun candidateActive():Boolean {
        if(!candidate)return false
        if(nativeCandidateEligible())return true
        PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
        runCatching{candidateReport?.invoke("A3_SESSION verdict=ROUTE_FALLBACK reason=INELIGIBLE_PLATFORM_ROUTE")}
        disableNativeShadow()
        return false
    }

    @Synchronized fun observeSeek(op:Int,arg:Long,returned:Long,pending:Long,effect:Int):Boolean {
        val owner=shadow?:return false
        val ok=owner.observeSeek(op,arg,returned,pending,effect)
        if(!ok)retireFailed(owner)
        return ok
    }

    data class ControlReduction(val epoch: Long, val route: String, val wire: Int)

    @Synchronized fun reduceControl(op:Int,a:Int,b:Int,flags:Int):ControlReduction? {
        if (!candidateActive()) return null
        val owner = shadow ?: return null
        val issuingEpoch = epoch
        val route = if (ordinaryCandidate) "ORDINARY" else "CANDIDATE"
        val result = owner.control(issuingEpoch,op,a,b,flags)
        // Reporting can synchronously retire or replace this owner. A valid
        // reply from that session must not replay via the new owner's fallback.
        if (shadow !== owner || issuingEpoch != epoch || !candidateActive())
            return ControlReduction(issuingEpoch,route,-1)
        if (result !in 1..4) retireFailed(owner)
        return ControlReduction(issuingEpoch,route,result)
    }

    enum class DelayedEffect(val wire:Int) { QUALITY(1), COMMENTARY(2) }
    private var permissionSerial = 0L
    class Receipt internal constructor(internal val owner:NativeSelectionShadowObserver?,internal val epoch:Long,
        internal val kind:DelayedEffect,internal val serial:Long,internal val ticket:Long,internal val route:String)

    private fun permission(operation:String, generation:Long, ticket:Long, route:String,
                           invoked:Boolean, granted:Boolean, reason:String): Boolean {
        if (PlanA31OwnerTrace.observingOperations) {
            val native = granted && invoked
            ownership.decision(operation, generation, ticket, invoked, native, native,
                reason == "PLATFORM_ROUTE", route, reason,
                if (granted) PlanA31OwnerTrace.Effect.GRANTED else PlanA31OwnerTrace.Effect.DENIED)
        }
        return granted
    }

    // A route without an active Rust handle (including a pending selection)
    // still needs a single-use callback fence. Only that route allocates a
    // platform ticket. Native receipts remain owned by the session reducer.
    private val platformTickets = arrayOfNulls<Receipt>(DelayedEffect.entries.size)

    @Synchronized fun reservePlaybackEffect(kind: DelayedEffect): Receipt {
        platformTickets[kind.ordinal] = null
        if (pending == null && candidateActive()) {
            // A refused or superseded native request may not mint a fresh
            // platform ticket. Only a ticket stored below can be claimed.
            val ticket = ++permissionSerial
            val route = if (ordinaryCandidate) "ORDINARY" else "CANDIDATE"
            return reserveEffect(kind, ticket, route) ?: Receipt(null, epoch, kind, 0L, ticket, route)
        }
        return Receipt(null, epoch, kind, 0L, ++permissionSerial, "PLATFORM").also {
            platformTickets[kind.ordinal] = it
            delayedPermission("session.reserve", it, false, true, "PLATFORM_ROUTE")
        }
    }

    private fun delayedPermission(operation:String, receipt:Receipt, invoked:Boolean, granted:Boolean, reason:String):Boolean {
        if (!PlanA31OwnerTrace.observingOperations) return granted
        return permission(operation, receipt.epoch, receipt.ticket, "${receipt.route}_${receipt.kind.name}",
            invoked, granted, reason)
    }

    private fun delayedCommand(owner:NativeSelectionShadowObserver,op:Int,kind:DelayedEffect,ticket:Long):Int {
        val start=PlanA2ActivationEvidence.boundaryStart()
        val result=owner.control(epoch,op,kind.wire,(ticket ushr 32).toInt(),ticket.toInt())
        PlanA2ActivationEvidence.boundaryFinish(if (op == 8) PlanA2ActivationEvidence.BoundaryOp.EFFECT_RESERVE_JNI
            else PlanA2ActivationEvidence.BoundaryOp.EFFECT_CLAIM_JNI,
            start,result==1||result==3,44L,4L)
        if (owner !== shadow || !candidateActive()) return 0
        if(result!=1 && result!=3) mismatch(owner,"DELAYED_EFFECT_RECEIPT")
        return result
    }

    // Ineligible routes use the existing platform owner fences. On a
    // quiescent candidate the actual serial is issued on its selection handle.
    @Synchronized fun reserveEffect(kind:DelayedEffect):Receipt? =
        reserveEffect(kind, ++permissionSerial, if (ordinaryCandidate) "ORDINARY" else "CANDIDATE")

    private fun reserveEffect(kind:DelayedEffect, ticket:Long, route:String):Receipt? {
        if(!candidateActive() || pending!=null) return null
        val owner=shadow ?: return null
        val serial=owner.nextControlSerial() ?: run { mismatch(owner,"CONTROL_SERIAL_EXHAUSTED"); return null }
        val issuingEpoch=epoch
        val result = delayedCommand(owner,8,kind,0L)
        val granted = result==1 && epoch==issuingEpoch && pending==null
        val receipt = Receipt(owner,issuingEpoch,kind,serial,ticket,route)
        delayedPermission("session.reserve",receipt,true,granted,
            if (granted) "NONE" else if (result == 0) "NATIVE_REFUSED" else "STALE")
        return receipt.takeIf { granted }
    }

    // A receipt that was issued by Rust must never fall through to a
    // different owner's platform callback, even if the UI looks identical.
    @Synchronized fun claimEffect(receipt:Receipt):Boolean {
        fun denied() = delayedPermission("session.claim",receipt,false,false,"STALE")
        if (receipt.owner == null) {
            if (receipt.epoch != epoch || platformTickets[receipt.kind.ordinal] !== receipt) return denied()
            platformTickets[receipt.kind.ordinal] = null
            return delayedPermission("session.claim",receipt,false,true,"PLATFORM_ROUTE")
        }
        if(receipt.owner!==shadow || receipt.epoch!=epoch || !candidateActive()) return denied()
        val result=delayedCommand(receipt.owner,9,receipt.kind,receipt.serial)
        val granted = result==1 && receipt.owner===shadow && receipt.epoch==epoch && candidateActive()
        return delayedPermission("session.claim",receipt,true,granted,
            if (granted) "NONE" else if (result == 0) "NATIVE_REFUSED" else "STALE")
    }

    @Synchronized fun reduceSeek(op:Int,arg:Long):NativeSeekResult? {
        if(!candidateActive())return null
        val owner=shadow?:return null
        val result=owner.reduceSeek(op,arg)
        if(result==null)retireFailed(owner)
        return result
    }

    private fun observe(op:Int,argument:Long,effect:Int) {
        val owner=shadow?:return
        if(!owner.observe(op,argument,installed,epoch,pending?.epoch,effect))retireFailed(owner)
    }

    /** Actual reference commit decisions, not mandatory local owner fences.
     * An accepted native transition must never increment this counter. */
    internal var referenceDecisions=0L
        private set
    private var nativeDecisions = 0L

    private fun noteReferenceDecision() {
        referenceDecisions++
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.SELECTION_REFERENCE_DECISION)
    }

    private fun noteNativeDecision() {
        nativeDecisions++
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.SELECTION_NATIVE_DECISION)
    }

    data class Authority(val mode: String, val epoch: Long, val native: Long, val reference: Long)

    /** Read the actual reducer binding without taking, retiring or exercising it. */
    @Synchronized fun authority() = Authority(when {
        shadow == null -> "KOTLIN"
        candidate -> "RUST_CANDIDATE"
        else -> "KOTLIN_WITH_RUST_SHADOW"
    },epoch,nativeDecisions,referenceDecisions)

    @Volatile var installed: Installed? = null
        private set
    private val mutableBusy = kotlinx.coroutines.flow.MutableStateFlow(false)
    val busySignal: kotlinx.coroutines.flow.StateFlow<Boolean> get() = mutableBusy
    @Volatile var pending: Pending<Request>? = null
        private set(value) {
            field = value
            mutableBusy.value = value != null
        }

    @Synchronized fun begin(actual: Installed?, request: Request): Long {
        platformTickets.fill(null)
        val route=if (ordinaryCandidate) "ORDINARY" else "OTHER"
        val usedCandidate=candidateActive()
        val nextRequest=if(usedCandidate)Math.incrementExact(requestSerial) else 0L
        if(usedCandidate)requestSerial=nextRequest
        val owner=shadow
        val priorEpoch=epoch
        val native=if(usedCandidate)owner?.reduce(1,0L,actual,nextRequest) else null
        // Never return the newer request's epoch to a superseded caller.
        if (epoch != priorEpoch || usedCandidate && owner !== shadow) {
            ownership.decision("selection.begin",priorEpoch,nextRequest,usedCandidate,native!=null,false,false,route,"STALE")
            return -1L
        }
        val next=native?.takeIf{it.effect==1&&it.epoch>epoch&&it.pendingEpoch==it.epoch}?.epoch
        if(usedCandidate&&next==null&&owner!=null){
            if(native==null)retireFailed(owner) else mismatch(owner,"BEGIN_RECEIPT")
        }
        val fallbackEpoch=if(next==null){
            noteReferenceDecision()
            Math.incrementExact(epoch)
        }else {
            noteNativeDecision()
            next
        }
        epoch = fallbackEpoch
        installed = actual
        pending = Pending(next?:fallbackEpoch, request)
        restorePermitted = true
        ownership.decision("selection.begin",epoch,epoch,usedCandidate,next!=null,next!=null,next==null,route,
            if (next!=null) "NONE" else if (usedCandidate) "NATIVE_REFUSED" else "PLATFORM_ROUTE")
        if(!usedCandidate)observe(1,0L,1)
        return epoch
    }

    @Synchronized fun isPending(token: Long): Boolean = pending?.epoch == token

    /** Single-use permission just before destructive platform restoration.
     * A delayed acknowledgement cannot replace a newer owner, even after ABA. */
    @Synchronized fun claimRestore(token:Long, actual:Installed?):Boolean {
        if (pending?.epoch != token || installed !== actual) return false
        val active = candidateActive()
        val route = if (!active) "PLATFORM" else if (ordinaryCandidate) "ORDINARY" else "CANDIDATE"
        fun report(granted:Boolean, reason:String) = permission("selection.restore",token,token,route,active,granted,reason)
        if (active) {
            val owner = shadow ?: return false
            val started = PlanA2ActivationEvidence.boundaryStart()
            val wire = owner.control(token,7,0,0,0)
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.RESTORE_CLAIM_JNI,
                started,wire==1||wire==3,44L,4L)
            if (owner !== shadow || pending?.epoch != token || installed !== actual || !candidateActive())
                return report(false,"STALE")
            if (wire == 3) {
                noteNativeDecision()
                restorePermitted = false
                return report(false,"STALE")
            }
            if (wire != 1 || !restorePermitted) {
                mismatch(owner,"RESTORE_PERMISSION")
                return report(false,"NATIVE_REFUSED")
            }
            noteNativeDecision()
        } else {
            noteReferenceDecision()
            if (!restorePermitted) return report(false,"PLATFORM_ROUTE")
        }
        restorePermitted = false
        return report(true,if (active) "NONE" else "PLATFORM_ROUTE")
    }

    /** Only the outstanding Android payload can be consumed. Rust decides
     * accept/cancel on an eligible session. A reporting callback may install
     * another request before JNI dispatch returns, including on failure. */
    private fun completeRequest(op:Int, token:Long):Boolean {
        val payload=pending
        val route=if (ordinaryCandidate) "ORDINARY" else "OTHER"
        val active=candidateActive()
        val owner=if(active)shadow else null
        val receipt=owner?.reduce(op,token,installed)
        val operation=if (op==2) "selection.accept" else "selection.cancel"
        if (pending !== payload || owner != null && shadow !== owner) return false
        if (owner != null) {
            val committed=receipt?.effect==op
            val valid=receipt != null && receipt.epoch==epoch &&
                (if (committed) payload?.epoch==token && receipt.pendingEpoch==null
                 else receipt.effect==5 && payload?.epoch!=token && receipt.pendingEpoch==payload?.epoch)
            if (valid) {
                noteNativeDecision()
                if (committed) {
                    if (op==3) platformTickets.fill(null)
                    pending=null
                }
                ownership.decision(operation,epoch,token,true,true,committed,false,route,
                    if (committed) "NONE" else "STALE")
                return committed
            }
            if (receipt==null) retireFailed(owner)
            else mismatch(owner,if(op==2)"ACCEPT_OWNER" else "CANCEL_OWNER")
            if (pending !== payload || shadow != null) return false
        }
        noteReferenceDecision()
        val consumed=payload?.epoch==token
        if(consumed) {
            if (op==3) platformTickets.fill(null)
            pending=null
        }
        if(!active)observe(op,token,if(consumed)op else 5)
        ownership.decision(operation,epoch,token,owner!=null,false,false,true,route,
            if (owner!=null) "NATIVE_REFUSED" else "PLATFORM_ROUTE")
        return consumed
    }

    @Synchronized fun accept(token: Long):Boolean = completeRequest(2,token)

    @Synchronized fun cancel(token: Long) {
        // invokeOnCompletion also runs after accept. There is no Android
        // payload to retire then. Keep arbitration in the bound reducer if
        // a newer payload exists, including when the callback is stale.
        if (pending == null) return
        completeRequest(3,token)
    }

    @Synchronized fun cancelPending() {
        pending?.epoch?.let(::cancel)
    }

    /** Playback boundary, including replacement with the same replay. Keep
     * the installed picture until platform teardown publishes its removal.
     * Never reset the epoch since a cancelled job can still call back. */
    @Synchronized fun retireSession() {
        try {
            cancelPending()
        } finally {
            platformTickets.fill(null)
            restorePermitted=false
            disableNativeShadow()
        }
    }

    @Synchronized fun publishInstalled(actual: Installed?) {
        val active=candidateActive()
        val owner=if(active)shadow else null
        val issuingEpoch = epoch
        val route = when {
            active -> if (ordinaryCandidate) "ORDINARY" else "CANDIDATE"
            shadow != null -> "SHADOW"
            else -> "PLATFORM"
        }
        val ticket = ++publicationSerial
        val native=if(active)owner?.reduce(4,0L,actual) else null
        // A reporter may publish a newer installation or replace the session.
        // A late reply must not overwrite that binding or retire its owner.
        if (active && (owner !== shadow || issuingEpoch != epoch || ticket != publicationSerial)) {
            ownership.decision("selection.publish", issuingEpoch, ticket, true, native != null,
                false, false, route, "STALE")
            return
        }
        val valid=native?.effect==4&&native.epoch==epoch&&native.pendingEpoch==pending?.epoch
        if(active&&!valid&&owner!=null){
            if(native==null)retireFailed(owner) else mismatch(owner,"PUBLISH_RECEIPT")
        }
        if(!active||!valid)noteReferenceDecision() else noteNativeDecision()
        if (installed !== actual) {
            platformTickets.fill(null)
            restorePermitted = false
        }
        installed = actual
        if(!active||!valid)observe(4,0L,4)
        // An install, replacement and removal can all share a selection epoch.
        // The initial handle snapshot is not a publication by this caller.
        if (PlanA31OwnerTrace.observingOperations) {
            val reason = when {
                valid -> "NONE"
                active -> "NATIVE_REFUSED"
                route == "SHADOW" -> "SHADOW"
                else -> "PLATFORM_ROUTE"
            }
            ownership.decision("selection.publish", issuingEpoch, ticket, active || route == "SHADOW",
                valid, valid, !valid, route, reason)
        }
    }
}
