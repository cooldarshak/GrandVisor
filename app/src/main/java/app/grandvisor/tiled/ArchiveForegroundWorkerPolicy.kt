package app.grandvisor.tiled

import app.grandvisor.NativeSessionShadow
import app.grandvisor.PlanA2ActivationEvidence

/** Only finite selected foreground fetch concurrency. Provider slots,
 * authorization, actual leases, TV/pressure override and decoder capacity
 * remain enforced by their platform owners. */
internal object ArchiveForegroundWorkerPolicy {
    fun reference(feeds:Int,cores:Int,lowRam:Boolean,lowMemory:Boolean,thermal:Int,
                  osSurplus:Long,jvmHeadroom:Long):Int {
        val baseline=feeds.coerceIn(1,4)
        if(lowRam||lowMemory||thermal !in 0..2||cores<6||
            osSurplus<512L*1024*1024||jvmHeadroom<192L*1024*1024)return baseline
        return feeds.coerceIn(1,8)
    }

    fun decide(feeds:Int,cores:Int,lowRam:Boolean,lowMemory:Boolean,thermal:Int,
               osSurplus:Long,jvmHeadroom:Long):Int {
        if(ArchiveLaneCandidate.enabled&&feeds in 1..8){
            val start=PlanA2ActivationEvidence.boundaryStart()
            val actual=try{NativeSessionShadow.nativeArchiveForegroundWorkers(NativeSessionShadow.VERSION,
                feeds,cores,lowRam,lowMemory,thermal,osSurplus,jvmHeadroom)}
            catch(_:Exception){-1}catch(_:LinkageError){-1}
            val baseline=feeds.coerceAtMost(4)
            // Exact platform safety fence: a native receipt must not expand
            // concurrency on an underqualified device. The reference policy
            // itself is evaluated only on rejected/ineligible routes.
            val accepted=actual==baseline||actual==feeds&&cores>=6&&!lowRam&&!lowMemory&&thermal in 0..2&&
                osSurplus>=512L*1024*1024&&jvmHeadroom>=192L*1024*1024
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.ARCHIVE_WORKERS_JNI,
                start,accepted,34L,4L)
            if(accepted)return actual
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.LANE_FALLBACK)
        }
        return reference(feeds,cores,lowRam,lowMemory,thermal,osSurplus,jvmHeadroom)
    }
}
