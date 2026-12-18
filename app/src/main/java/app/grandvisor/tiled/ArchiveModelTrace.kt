package app.grandvisor.tiled

import app.grandvisor.DiagnosticLogs
import app.grandvisor.PlanA2ActivationEvidence

/** Bounded scalar transcript of independent A2 model comparisons.
 * Inputs are opaque ordinal IDs and actual model commands only; never log
 * URI/key/scope objects, credentials, or media bytes. Each trace has its
 * own sequence and an explicit terminal record. */
internal class ArchiveModelTrace(private val model:String) {
    private val id=ids.incrementAndGet()
    private var sequence=0
    private var failed=false
    fun record(command:String, arguments:String, matched:Boolean) = record(command, matched) { arguments }

    fun record(command:String, matched:Boolean, arguments:()->String) {
        if(failed)return
        if(!DiagnosticLogs.recording){failed=true;return}
        if(sequence>=4096) {
            failed=true
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.ARCHIVE_MODEL_FALLBACK)
            android.util.Log.i("PitwallPlanA2","A2_MODEL_TRACE model=$model trace=$id verdict=UNQUALIFIED reason=INCOMPLETE")
            return
        }
        android.util.Log.i("PitwallPlanA2","A2_MODEL_TRACE model=$model trace=$id seq=${++sequence} cmd=$command ${arguments()} verdict=${if(matched)"MATCH" else "UNQUALIFIED"}")
        when {
            !matched -> PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.ARCHIVE_MODEL_FALLBACK)
            model=="GROUP" && command!="OPEN" && command!="CLOSE" -> PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.ARCHIVE_GROUP_MATCH)
            model=="METADATA" && command!="OPEN" && command!="CLOSE" -> PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.ARCHIVE_METADATA_MATCH)
        }
        if(!matched)failed=true
    }
    fun invalidate() {
        if(failed)return
        failed=true
        PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.ARCHIVE_MODEL_FALLBACK)
        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2","A2_MODEL_TRACE model=$model trace=$id verdict=UNQUALIFIED reason=MODEL_RETIRED")
    }
    companion object { private val ids=java.util.concurrent.atomic.AtomicLong() }
}
