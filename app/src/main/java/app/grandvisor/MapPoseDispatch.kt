package app.grandvisor

/** A non-null fused sample has already presented its markers, including
 * a valid empty roster. Do not sample or project that frame again. */
internal inline fun <T:Any> dispatchMapPose(fused:()->T?, sample:()->T?,
    packet:(T)->Boolean, reference:(T)->Unit):T? =
    PlanA2ActivationEvidence.renderStage("GV.A31.MapFrame") {
    val submitted=PlanA2ActivationEvidence.renderStage("GV.A31.MapFusedAttempt",fused)
    if (submitted!=null) {
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_POSE_FUSED_FRAME)
        PlanA2ActivationEvidence.renderStage("GV.A31.MapFusedAccepted") { }
        return@renderStage submitted
    }
    val cars=PlanA2ActivationEvidence.renderStage("GV.A31.MapSample",sample) ?: return@renderStage null
    if (PlanA2ActivationEvidence.renderStage("GV.A31.MapPacketAttempt") { packet(cars) }) {
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_POSE_PACKET_FRAME)
        PlanA2ActivationEvidence.renderStage("GV.A31.MapPacketAccepted") { }
        return@renderStage cars
    }
    PlanA2ActivationEvidence.renderStage("GV.A31.MapReference") { reference(cars) }
    PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_POSE_REFERENCE_FRAME)
    cars
}
