package app.grandvisor

import java.io.InterruptedIOException
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicLong

/** Admission rejection happened before the upstream DataSource was invoked.
 * Preserve the old ConnectException retry contract, but never count these
 * as socket/DNS failures or evidence of a request on the wire. */
internal enum class OriginAdmissionReason { INVENTORY_FULL, SPECULATIVE_RECOVERY, SPECULATIVE_CAPACITY, WAITERS_FULL, DEADLINE }
internal class OriginAdmissionException(val reason:OriginAdmissionReason,message:String,
                                       internal val originKey:String?=null):ConnectException(message)
internal class OriginAdmissionCancelledException:InterruptedIOException("Media origin admission cancelled")
internal class OriginSpeculativeOverloadException:InterruptedIOException("Speculative media deferred by CDN overload")
internal enum class OriginRecoveryPriority { PROGRAMME, PREPARATION }

/** Bounded process-wide outage admission, separate from Media3 retry delays.
 * Healthy origins are never serialized. A confirmed transport failure allows
 * one programme recovery probe at a time. A preparation probe already on the
 * wire cannot consume that slot or delay programme refill until its timeout.
 * No URLs, response bodies, credentials, tasks or sockets are stored here. */
internal class OriginRecoveryGate(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val waitMs: Long = 2_000L,
    private val cooldownMs: Long = 250L,
    private val expiryMs: Long = 30_000L,
    private val maxOrigins: Int = 32,
    private val maxWaiters: Int = 16,
) {
    private companion object {
        // Keep a mandatory programme group together through one ordinary
        // 8 s transport timeout and recovery cooldown. The group has its own
        // outer deadline and still cancels all requests when superseded.
        const val PROGRAMME_GROUP_WAIT_MS = 9_000L
    }
    init { require(waitMs > 0 && cooldownMs >= 0 && expiryMs > waitMs && maxOrigins > 0 && maxWaiters > 0) }
    data class Observation(val sequence: Long, val handle: Long?)
    enum class Outcome { REACHABLE, TRANSIENT_FAILURE, CANCELLED }
    data class Permit internal constructor(val origin: String, val generation: Long, val id: Long,
                                           val probe: Boolean, val priority: OriginRecoveryPriority,
                                           val admittedOrder: Long, val recoveryBodyObserved: Boolean = false)
    private data class Waiter(val id:Long,val deadlineMs:Long,val priority:OriginRecoveryPriority)
    private class Outage(var lastFailure: Long, var nextProbe: Long) {
        var recovering = true
        var programmeProbe: Long? = null
        var preparationProbe: Long? = null
        var preparationSuperseded = false
        val waiters = mutableListOf<Waiter>()

        fun probe(priority: OriginRecoveryPriority) =
            if (priority == OriginRecoveryPriority.PROGRAMME) programmeProbe else preparationProbe

        fun busy(priority: OriginRecoveryPriority) = programmeProbe != null ||
            priority == OriginRecoveryPriority.PREPARATION && preparationProbe != null

        fun setProbe(priority: OriginRecoveryPriority, id: Long?) {
            if (priority == OriginRecoveryPriority.PROGRAMME) programmeProbe = id
            else {
                preparationProbe = id
                preparationSuperseded = false
            }
        }
    }
    private val origins = linkedMapOf<String, Outage>()
    private val overloadUntil = linkedMapOf<String,Long>()
    private val ids = AtomicLong()
    private val ownership = PlanA31OwnerTrace.Owner()
    private var generation = 0L
    private var lastObservation = Long.MIN_VALUE
    private var networkHandle: Long? = null
    private var overflowUntil = Long.MIN_VALUE
    private var revision = 0L
    // A transport failure from an older socket must not restart a
    // recovered outage after the elected probe has delivered bytes.
    // Request IDs are allocated before waiting. A queued request can
    // actually start after a newer, higher-priority probe.
    private var admissions = 0L
    private val recovered = LinkedHashMap<String,Long>()
    private var nativeRecoveryUnavailable = false

    /** All state transitions and waits share the same monitor. A revision
     * closes the check→wait race without holding it across user callbacks. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun signal() {
        revision++
        (this as java.lang.Object).notifyAll()
    }
    private data class Admission(val permit:Permit?,val revision:Long,val nextWakeMs:Long)

    /** Android default-network callback provides an event even when every
     * media loader is waiting and no request can observe the new epoch. */
    @Synchronized fun networkChanged(observation:Observation) { observe(observation) }

    // A delayed observation must not roll a newer network epoch backwards.
    private fun observe(observation: Observation) {
        if (observation.sequence <= lastObservation) return
        lastObservation = observation.sequence
        if (observation.handle == null) return
        if (networkHandle != observation.handle) {
            if (PlanA31OwnerTrace.observingOperations) {
                for (state in origins.values) {
                    state.programmeProbe?.let { id ->
                        recordProbeEnd(generation, id, OriginRecoveryPriority.PROGRAMME,
                            PlanA31OwnerTrace.Effect.CANCELLED, "NETWORK_CHANGED")
                    }
                    state.preparationProbe?.let { id ->
                        recordProbeEnd(generation, id, OriginRecoveryPriority.PREPARATION,
                            PlanA31OwnerTrace.Effect.CANCELLED, "NETWORK_CHANGED")
                    }
                }
            }
            networkHandle = observation.handle
            generation++
            origins.clear()
            recovered.clear()
            overloadUntil.clear()
            overflowUntil = Long.MIN_VALUE
            signal()
        }
    }

    private fun prune(now: Long) {
        overloadUntil.entries.removeAll { it.value <= now }
        origins.entries.removeAll { (_, state) ->
            !state.busy(OriginRecoveryPriority.PREPARATION) && state.waiters.isEmpty() && now - state.lastFailure >= expiryMs
        }
    }

    @Synchronized private fun attempt(origin: String, id: Long, deadlineMs:Long, observation: Observation,
                                      speculative: Boolean, nativeAdmission:Boolean,
                                      priority: OriginRecoveryPriority): Permit? {
        observe(observation)
        val now = clockMs()
        prune(now)
        if (speculative && (overloadUntil[origin] ?: Long.MIN_VALUE) > now)
            throw OriginSpeculativeOverloadException()
        val state = origins[origin]
        if (state == null || !state.recovering) {
            if (state == null && now < overflowUntil)
                throw OriginAdmissionException(OriginAdmissionReason.INVENTORY_FULL,"Media origin recovery inventory is full",origin)
            return Permit(origin, generation, id, false, priority, ++admissions)
        }
        // Optional prefetch must not consume the only foreground recovery probe.
        if (speculative) throw OriginAdmissionException(OriginAdmissionReason.SPECULATIVE_RECOVERY,"Speculative media request deferred during origin recovery",origin)
        val busy = state.busy(priority)
        val nextProbe = state.nextProbe
        var invoked = false
        fun report(effect: PlanA31OwnerTrace.Effect, accepted: Boolean = false) {
            ownership.decision("origin.admit", generation, id, invoked, accepted, accepted, !accepted,
                priority.name, when {
                    accepted -> "NONE"
                    invoked -> "NATIVE_REFUSED"
                    nativeRecoveryUnavailable -> "NATIVE_UNAVAILABLE"
                    else -> "PLATFORM_ROUTE"
                }, effect)
        }
        if (nativeAdmission && maxWaiters<=16 && !nativeRecoveryUnavailable) {
            // Only while recovering. Healthy GETs have no JNI or snapshot.
            // This is the same locked waiter list used by the wake-up logic.
            val pending=LongArray(state.waiters.size*3)
            state.waiters.forEachIndexed { i,w ->
                pending[i*3]=w.id
                pending[i*3+1]=w.deadlineMs
                pending[i*3+2]=w.priority.ordinal.toLong()
            }
            val start=PlanA2ActivationEvidence.boundaryStart()
            invoked = true
            val decision=try {
                NativeSessionShadow.nativeRankedRecoveryAdmission(NativeSessionShadow.VERSION,
                    id,deadlineMs,now,nextProbe,busy,maxWaiters,priority.ordinal,pending)
            } catch (_:LinkageError) { nativeRecoveryUnavailable = true; 0 } catch (_:Exception) { 0 }
            val valid=when(decision) {
                1 -> state.waiters.size==maxWaiters ||
                    priority==OriginRecoveryPriority.PREPARATION && state.waiters.size==maxWaiters-1
                2 -> state.waiters.isNotEmpty()
                3 -> !busy && now >= nextProbe
                in 4..4+state.waiters.size -> state.waiters.size<maxWaiters
                else -> false
            }
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.ORIGIN_RECOVERY_JNI,
                start,valid,45L+pending.size*8L,4L)
            if (valid) when(decision) {
                1 -> {
                    report(PlanA31OwnerTrace.Effect.FULL, accepted = true)
                    throw OriginAdmissionException(OriginAdmissionReason.WAITERS_FULL,"Media origin recovery waiters full",origin)
                }
                2 -> {
                    report(PlanA31OwnerTrace.Effect.WAIT, accepted = true)
                    return null
                }
                3 -> {
                    if (state.waiters.firstOrNull()?.id==id) state.waiters.removeAt(0)
                    state.setProbe(priority, id)
                    report(PlanA31OwnerTrace.Effect.GRANTED, accepted = true)
                    return Permit(origin,generation,id,true,priority, ++admissions)
                }
                else -> {
                    val position=decision-4
                    state.waiters.add(position,Waiter(id,deadlineMs,priority))
                    if (position==0 && state.waiters.size>1) signal()
                    report(PlanA31OwnerTrace.Effect.QUEUED, accepted = true)
                    return null
                }
            }
            // Rejected or unavailable before mutation. Fall through once.
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.ORIGIN_RECOVERY_REFERENCE_DECISION)
        val newWaiter = state.waiters.none { it.id == id }
        if (newWaiter) {
            if (state.waiters.size >= maxWaiters) {
                report(PlanA31OwnerTrace.Effect.FULL)
                throw OriginAdmissionException(OriginAdmissionReason.WAITERS_FULL,"Media origin recovery waiters full",origin)
            }
            val oldHead=state.waiters.firstOrNull()?.id
            val next=Waiter(id,deadlineMs,priority)
            val index=state.waiters.indexOfFirst{
                it.priority > priority || it.priority == priority &&
                    (it.deadlineMs > deadlineMs || it.deadlineMs == deadlineMs && it.id > id)
            }
            val grantsNow = (index == 0 || state.waiters.isEmpty()) &&
                !busy && now >= nextProbe
            if (priority == OriginRecoveryPriority.PREPARATION && state.waiters.size == maxWaiters-1 && !grantsNow) {
                report(PlanA31OwnerTrace.Effect.FULL)
                throw OriginAdmissionException(OriginAdmissionReason.WAITERS_FULL,
                    "Media origin recovery reserved for programme refill",origin)
            }
            state.waiters.add(if(index<0)state.waiters.size else index,next)
            if(oldHead!=null && state.waiters.first().id!=oldHead)signal()
        }
        if (busy || now < nextProbe || state.waiters.firstOrNull()?.id != id) {
            report(if (newWaiter) PlanA31OwnerTrace.Effect.QUEUED else PlanA31OwnerTrace.Effect.WAIT)
            return null
        }
        state.waiters.removeAt(0)
        state.setProbe(priority, id)
        report(PlanA31OwnerTrace.Effect.GRANTED)
        return Permit(origin, generation, id, true, priority, ++admissions)
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    fun acquire(origin: String, observation: () -> Observation, speculative: Boolean = false,
                nativeAdmission:Boolean=false,priority:OriginRecoveryPriority=OriginRecoveryPriority.PROGRAMME,
                programmeSegmentGroup: Boolean = false,
                retryAfterTransportFailure:Boolean = false,
                cancelled:(()->Boolean)?=null): Permit {
        val id = ids.incrementAndGet()
        val started = clockMs()
        val admissionBudget = when {
            programmeSegmentGroup && !speculative && priority == OriginRecoveryPriority.PROGRAMME ->
                maxOf(waitMs, PROGRAMME_GROUP_WAIT_MS)
            // Only the final candidate attempt, already behind an elected
            // programme probe, may use the two admission windows together.
            // No added wait on a healthy origin. Progress signals immediately.
            retryAfterTransportFailure && !speculative && priority == OriginRecoveryPriority.PREPARATION &&
                synchronized(this) { origins[origin]?.programmeProbe != null } ->
                waitMs + minOf(2_000L,expiryMs-waitMs-1L,waitMs)
            else -> waitMs
        }
        val deadline=if(started>Long.MAX_VALUE-admissionBudget)Long.MAX_VALUE else started+admissionBudget
        fun isCancelled()=cancelled?.invoke()==true||Thread.currentThread().isInterrupted
        try {
            while (true) {
                if (isCancelled()) throw OriginAdmissionCancelledException()
                // Network reads and cancellation callbacks must never run
                // while the recovery monitor is held.
                val observed=observation()
                val admission=synchronized(this){
                    // Network observation can consume the entire budget on the first attempt.
                    if(clockMs()-started>=admissionBudget)
                        throw OriginAdmissionException(OriginAdmissionReason.DEADLINE,"Media origin recovery admission timed out",origin)
                    val permit=attempt(origin,id,deadline,observed,speculative,nativeAdmission,priority)
                    val state=origins[origin]
                    val wake=if(state?.recovering==true && !state.busy(priority) && state.waiters.firstOrNull()?.id==id)
                        state.nextProbe else Long.MAX_VALUE
                    Admission(permit,revision,wake)
                }
                admission.permit?.let { permit ->
                    // Until this return, no DataSource can release the elected probe.
                    // Never call an external observation again while unwinding a failure.
                    try {
                        if(isCancelled()) throw OriginAdmissionCancelledException()
                        if (permit.probe && DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                            "ORIGIN_RECOVERY_PROBE admissionWaitMs=${(clockMs() - started).coerceAtLeast(0L)}")
                        return permit
                    } catch (failure: Throwable) {
                        if (permit.probe) complete(permit,Outcome.CANCELLED,observed)
                        throw failure
                    }
                }
                val now=clockMs()
                val remaining=admissionBudget-(now-started)
                if(remaining<=0)throw OriginAdmissionException(OriginAdmissionReason.DEADLINE,"Media origin recovery admission timed out",origin)
                val untilCooldown=if(admission.nextWakeMs==Long.MAX_VALUE)remaining
                    else (admission.nextWakeMs-now).coerceAtLeast(1L)
                // Interrupted waits wake immediately. An optional external
                // cancellation predicate has no event channel, so only those
                // callers retain the bounded cancellation check interval.
                val sleepMs=minOf(remaining,untilCooldown,if(cancelled!=null)25L else remaining)
                try {
                    synchronized(this){
                        if(revision==admission.revision)(this as java.lang.Object).wait(sleepMs.coerceAtLeast(1L))
                    }
                }catch(interrupted:InterruptedException){
                    Thread.currentThread().interrupt()
                    throw OriginAdmissionCancelledException().apply{initCause(interrupted)}
                }
            }
        }finally{
            synchronized(this){
                if(origins[origin]?.waiters?.removeAll{it.id==id}==true)signal()
            }
        }
    }

    /** A real body byte proves this elected request can make progress. Keep a
     * normal permit for reporting any later read failure on the same request. */
    @Synchronized fun progressed(permit: Permit, observation: Observation): Permit {
        observe(observation)
        if (!permit.probe || permit.generation != generation) return permit
        val state = origins[permit.origin]
        if (state?.probe(permit.priority) != permit.id) return permit
        val bodyObserved = finishProbe(permit, state, Outcome.REACHABLE, clockMs(), bodyProgress = true)
        return permit.copy(probe = false, recoveryBodyObserved = bodyObserved)
    }

    private fun finishProbe(permit: Permit, state: Outage, outcome: Outcome, now: Long, bodyProgress: Boolean = false): Boolean {
        val superseded = permit.priority == OriginRecoveryPriority.PREPARATION && state.preparationSuperseded
        state.setProbe(permit.priority, null)
        // Once the programme has its own probe, only its bytes can end that
        // recovery. A superseded preparation socket still owns its lane
        // until completion, but its result cannot mutate a later outage.
        if (!state.recovering) {
            origins.remove(permit.origin)
        } else if (!superseded && (permit.priority == OriginRecoveryPriority.PROGRAMME || state.programmeProbe == null)) {
            when (outcome) {
                Outcome.REACHABLE -> {
                    recovered.remove(permit.origin)
                    if (recovered.size >= maxOrigins) recovered.remove(recovered.keys.first())
                    recovered[permit.origin] = permit.admittedOrder
                    // Restore healthy admission but retain the older in-flight
                    // preparation permit across another outage, if one starts.
                    if (state.preparationProbe == null) origins.remove(permit.origin)
                    else {
                        state.recovering = false
                        state.preparationSuperseded = true
                        state.waiters.clear()
                    }
                }
                Outcome.TRANSIENT_FAILURE -> { state.lastFailure = now; state.nextProbe = now + cooldownMs }
                Outcome.CANCELLED -> { state.lastFailure = now; state.nextProbe = now }
            }
        }
        signal()
        if (PlanA31OwnerTrace.observingOperations) {
            val effect = if (superseded) PlanA31OwnerTrace.Effect.CANCELLED else when (outcome) {
                Outcome.REACHABLE -> if (bodyProgress) PlanA31OwnerTrace.Effect.BODY_PROGRESS
                    else PlanA31OwnerTrace.Effect.RESPONSE_ONLY
                Outcome.TRANSIENT_FAILURE -> PlanA31OwnerTrace.Effect.FAILED
                Outcome.CANCELLED -> PlanA31OwnerTrace.Effect.CANCELLED
            }
            recordProbeEnd(permit.generation, permit.id, permit.priority, effect,
                if (superseded) "SUPERSEDED" else "NONE")
        }
        return bodyProgress && !superseded
    }

    private fun recordProbeEnd(epoch: Long, id: Long, priority: OriginRecoveryPriority,
                               effect: PlanA31OwnerTrace.Effect, reason: String) {
        // A diagnostic failure cannot hold back a loader or network transition.
        runCatching {
            ownership.decision("origin.admit", epoch, id, false, false, false, false,
                priority.name, reason, effect)
        }
    }

    /** HTTP response means reachable, but 429/503 is explicit backpressure.
     * Suppress speculative work only; mandatory Media3 error handling is unchanged. */
    @Synchronized fun overloaded(permit: Permit, retryAfterMs: Long, observation: Observation) {
        observe(observation)
        if(permit.generation!=generation)return
        val now=clockMs()
        prune(now)
        if(permit.origin !in overloadUntil && overloadUntil.size>=maxOrigins)return
        val until=now+retryAfterMs.coerceIn(1000L,300_000L)
        overloadUntil[permit.origin]=maxOf(overloadUntil[permit.origin]?:now,until)
    }

    @Synchronized fun complete(permit: Permit, outcome: Outcome, observation: Observation) {
        observe(observation)
        if (permit.generation != generation) return
        val now = clockMs()
        prune(now)
        val state = origins[permit.origin]
        if (permit.probe) {
            if (state?.probe(permit.priority) != permit.id) return
            finishProbe(permit, state, outcome, now)
            return
        }
        // A request started before an outage is not its elected recovery
        // probe. Its success cannot admit a retry herd during that probe.
        if (outcome != Outcome.TRANSIENT_FAILURE) return
        if (permit.admittedOrder < (recovered[permit.origin] ?: Long.MIN_VALUE)) return
        if (state != null) {
            // In-flight requests from before the outage may fail in a burst.
            // The elected probe owns cooldown, so late failures cannot keep
            // resetting the deadline before a refill can reach the wire.
            state.lastFailure = now
            if (!state.recovering) {
                state.recovering = true
                state.nextProbe = now + cooldownMs
            }
        } else if (origins.size < maxOrigins) {
            origins[permit.origin] = Outage(now, now + cooldownMs)
        } else {
            // Never silently become unbounded when all tracked slots are live.
            overflowUntil = maxOf(overflowUntil, now + cooldownMs.coerceAtLeast(1L))
        }
        signal()
    }

    @Synchronized internal fun waitingCount(origin: String): Int = origins[origin]?.waiters?.size ?: 0
}
