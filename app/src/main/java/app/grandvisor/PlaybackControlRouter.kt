package app.grandvisor

import app.grandvisor.PlanA2ActivationEvidence.Metric
import app.grandvisor.PlanA31OwnerTrace.Effect
import app.grandvisor.PlaybackControlEffectPolicy.Decision

/** Called on the playback owner thread. Decide before touching the platform.
 * A consumer exception propagates. It never retries via the reference policy. */
internal class PlaybackControlRouter(
    private val selectionTransitions: SelectionTransitionCoordinator<*, *>,
    private val candidate: () -> Boolean,
    private val shadow: () -> Boolean,
    private val nativeSelectionCandidateEligible: () -> Boolean,
    private val disableNativeSelection: () -> Unit,
) {
    private val rustSelectionCandidateEnabled get() = candidate()
    private val rustSelectionShadowEnabled get() = shadow()
    private val ownership = PlanA31OwnerTrace.Owner()
    private var command = 0L

    private data class Control(
        val decision: Decision,
        val reduction: SelectionTransitionCoordinator.ControlReduction?,
        val reference: Boolean,
        val observedShadow: Boolean = false,
    ) {
        val accepted get() = !reference && reduction != null && reduction.wire > 0 && decision.ordinal + 1 == reduction.wire
    }

    private enum class Counter(val requested:Metric, val completed:Metric, val failed:Metric, val skipped:Metric) {
        QUALITY(Metric.CONTROL_QUALITY_REQUESTED, Metric.CONTROL_QUALITY_COMPLETED, Metric.CONTROL_QUALITY_FAILED, Metric.CONTROL_QUALITY_SKIPPED),
        AUDIO(Metric.CONTROL_AUDIO_REQUESTED, Metric.CONTROL_AUDIO_COMPLETED, Metric.CONTROL_AUDIO_FAILED, Metric.CONTROL_AUDIO_SKIPPED),
        SPEED(Metric.CONTROL_SPEED_REQUESTED, Metric.CONTROL_SPEED_COMPLETED, Metric.CONTROL_SPEED_FAILED, Metric.CONTROL_SPEED_SKIPPED),
        DECODER(Metric.CONTROL_DECODER_REQUESTED, Metric.CONTROL_DECODER_COMPLETED, Metric.CONTROL_DECODER_FAILED, Metric.CONTROL_DECODER_SKIPPED),
        CAST(Metric.CONTROL_CAST_REQUESTED, Metric.CONTROL_CAST_COMPLETED, Metric.CONTROL_CAST_FAILED, Metric.CONTROL_CAST_SKIPPED),
        LAYOUT(Metric.CONTROL_LAYOUT_REQUESTED, Metric.CONTROL_LAYOUT_COMPLETED, Metric.CONTROL_LAYOUT_FAILED, Metric.CONTROL_LAYOUT_SKIPPED)
    }

    fun dispatch(op: Int, a: Int = 0, b: Int = 0, flags: Int,
                 fallback: () -> Decision, apply: () -> Unit): Decision {
        val observer = PlanA2ActivationEvidence.controlObserver()
        val capture = PlanA31OwnerTrace.controlCapture
        val ticket = if (PlanA31OwnerTrace.observingOperations) ++command else 0L
        val control = controlDecision(op, a, b, flags, fallback)
        val result = control.decision
        val metrics = observer?.metrics
        val counters = Counter.entries.getOrNull(op - 1)
        var completed = false
        try {
            if (result == Decision.APPLY) {
                counters?.let { metrics?.incrementAndGet(it.requested.ordinal) }
                apply()
                completed = true
            } else counters?.let { metrics?.incrementAndGet(it.skipped.ordinal) }
        } finally {
            if (result == Decision.APPLY)
                counters?.let { metrics?.incrementAndGet(if (completed) it.completed.ordinal else it.failed.ordinal) }
            if (ticket != 0L || capture != null) {
                val reduction = control.reduction
                val effect = when {
                    result != Decision.APPLY -> Effect.SKIPPED
                    completed -> Effect.COMPLETED
                    else -> Effect.FAILED
                }
                val reason = when {
                    control.accepted -> "NONE"
                    !control.reference -> "STALE"
                    reduction != null -> "NATIVE_REFUSED"
                    else -> "PLATFORM_ROUTE"
                }
                val route = reduction?.route ?: if (control.observedShadow) "SHADOW" else "PLATFORM"
                val consumed = control.accepted && (result != Decision.APPLY || completed)
                capture?.record(route,effect,consumed)
                if (ticket != 0L) ownership.decision("session.control",reduction?.epoch ?: 0L,ticket,
                    reduction != null || control.observedShadow,control.accepted,consumed,control.reference,
                    route,reason,effect)
            }
        }
        return result
    }

    private fun controlDecision(op:Int,a:Int=0,b:Int=0,flags:Int,
        fallback:()->Decision):Control {
        // Rust owns eligible clear scalar pre-effects. Cast and protected,
        // live, or retired routes remain the established platform policy.
        if(PlaybackControlEffectPolicy.retireNativeSelection(rustSelectionCandidateEnabled,
            nativeSelectionCandidateEligible(),op)){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",
                "A3_SESSION verdict=ROUTE_FALLBACK reason=${if(op==5)"CAST_PREPARE" else "INELIGIBLE_CONTROL_ROUTE"}")
            disableNativeSelection()
        }
        fun native():Int {
            val start=PlanA2ActivationEvidence.boundaryStart()
            val result=try{NativeSessionShadow.nativeControlDecision(NativeSessionShadow.VERSION,op,a,b,flags)}
                catch(_:Exception){0}catch(_:LinkageError){0}
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.CONTROL_JNI,
                start,result in 1..4,20L,4L)
            return result
        }
        var reduction: SelectionTransitionCoordinator.ControlReduction? = null
        if(rustSelectionCandidateEnabled){
            val started = PlanA2ActivationEvidence.boundaryStart()
            reduction = selectionTransitions.reduceControl(op,a,b,flags)
            val wire = reduction?.wire ?: 0
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.CONTROL_JNI,
                started,wire in 1..4,44L,4L)
            if (wire == -1) {
                PlanA2ActivationEvidence.record(Metric.CONTROL_DISCARDED)
                return Control(Decision.STALE,reduction,reference=false)
            }
            val result=PlaybackControlEffectPolicy.nativeReceipt(op,a,b,flags,wire)
            if (result != null && !nativeSelectionCandidateEligible()) {
                disableNativeSelection()
                PlanA2ActivationEvidence.record(Metric.CONTROL_DISCARDED)
                return Control(Decision.STALE,reduction?.copy(wire=-1),reference=false)
            }
            if(result!=null){
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.CONTROL_CANDIDATE_MATCH)
                if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",
                    "A3_CONTROL op=$op first=$a second=$b flags=$flags actual=$wire verdict=AUTHORITATIVE scope=PRE_EFFECT_ONLY kotlin_reference_decisions=0")
                // A real decoder transition may leave the clear route; retire
                // this exact selection owner BEFORE changing platform objects.
                if(op==4&&result==PlaybackControlEffectPolicy.Decision.APPLY){
                    if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2","A3_CONTROL_ROUTE_TRANSFER owner=RETIRED_BEFORE_DECODER_EFFECT")
                    disableNativeSelection()
                }
                return Control(result,reduction,reference=false)
            }
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2","A3_CONTROL op=$op verdict=UNQUALIFIED reason=NATIVE_RECEIPT")
            disableNativeSelection()
        }
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.CONTROL_REFERENCE_DECISION)
        val decision=fallback()
        val observedShadow = rustSelectionShadowEnabled
        if(observedShadow){
            val expected=decision.ordinal+1
            val result=native()
            if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",
                "A2_CONTROL_SHADOW op=$op first=$a second=$b flags=$flags expected=$expected verdict=${if(result==expected)"MATCH" else "UNQUALIFIED"} scope=PRE_EFFECT_ONLY authority=SHADOW")
            if(result==expected)PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.CONTROL_SHADOW_MATCH)
            if(result!=expected&&rustSelectionShadowEnabled)disableNativeSelection()
        }
        return Control(decision,reduction,reference=true,observedShadow=observedShadow)
    }
}
