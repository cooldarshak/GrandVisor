package app.grandvisor

/** A measured failure must remain visible. Never qualify a frozen playback
 * window or use a failed/incomplete baseline as a matched comparison. */
internal object PlanRBenchmarkQualification {
    /** Detect severe compositor loss even when the decoder and playback clock advance. */
    fun sceneSubmissionStatus(rendered: Int, submitted: Long, durationMs: Long, refreshHz: Double): String? {
        if (rendered <= 0 || durationMs <= 0 || !refreshHz.isFinite() || refreshHz <= 0) return null
        val possible = minOf(rendered.toDouble(), durationMs * refreshHz / 1000.0)
        return if (submitted < possible / 2) "SEVERE_COMPOSITOR_FRAME_LOSS" else null
    }

    fun playbackStatus(durationMs:Long,advancedMs:Long,rendered:Int,minWindowMs:Long=59_000L):String? = when {
        durationMs<minWindowMs -> "INCOMPLETE_WINDOW"
        rendered<0 -> "INCONCLUSIVE_DECODER_COUNTER"
        rendered==0||advancedMs<=0L -> "STALL_OBSERVED"
        else -> null
    }
    /** Inputs must be from the sealed startup/steady windows, never from
     * the later seek or resume. Startup-only evidence does not qualify a
     * steady window with protocol fallback or failed requests. */
    fun protocolStatus(steadyMatches:Long,startupMatches:Long,
                       throughSteadyFallbacks:Long,throughSteadyFailures:Long,
                       startupFallbacks:Long,startupFailures:Long):String = when {
        steadyMatches>0L&&throughSteadyFallbacks==0L&&throughSteadyFailures==0L -> "MEASURED"
        steadyMatches>0L&&throughSteadyFallbacks==startupFallbacks&&throughSteadyFailures==startupFailures ->
            "MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED"
        startupMatches>0L&&startupFallbacks==0L&&startupFailures==0L -> "MEASURED_STARTUP_ONLY"
        else -> "INCONCLUSIVE_PROTOCOL"
    }
    fun nativeStatus(steadyProofs:Long,startupProofs:Long,throughSteadyFallbacks:Long,
                     startupFallbacks:Long=0L):String = when {
        throughSteadyFallbacks<startupFallbacks||throughSteadyFallbacks>startupFallbacks -> "INCONCLUSIVE_NATIVE"
        steadyProofs>0L&&startupFallbacks>0L -> "MEASURED_STEADY_ONLY_STARTUP_UNQUALIFIED"
        startupFallbacks>0L -> "INCONCLUSIVE_NATIVE"
        steadyProofs>0L -> "MEASURED"
        startupProofs>0L -> "MEASURED_STARTUP_ONLY"
        else -> "INCONCLUSIVE_NATIVE"
    }

    /** Keep cold differential proof distinct from certified direct native
     * publications. Only the two captured window boundaries qualify a
     * trial; later seek/resume cannot supply missing progressive evidence. */
    fun progressiveStatus(steady:(String)->Long,startup:(String)->Long,
                          nativeFallbacks:Long,startupFallbacks:Long=0L):String {
        if(nativeFallbacks!=startupFallbacks)return "INCONCLUSIVE_NATIVE_FALLBACK"
        val evidence=listOf(
            "networkProgressiveProofs" to "MEASURED_NETWORK_PREFIX",
            "nativePrefixComparedProofs" to "MEASURED_NATIVE_PREFIX_COMPLETE_COMPARISON_NOT_EARLY_PLAYBACK",
            "protectedProgressivePictures" to "MEASURED_PROTECTED_NATIVE_PICTURES",
            "protectedProgressiveFragments" to "MEASURED_PROTECTED_NATIVE_PREFIX",
            "protectedColdProgressivePictures" to "MEASURED_PROTECTED_COLD_DIFFERENTIAL_PICTURES",
            "protectedColdProgressiveFragments" to "MEASURED_PROTECTED_COLD_DIFFERENTIAL_PREFIX",
            "progressiveExactProofs" to "MEASURED_COMPLETE_INPUT_ONLY",
            "nativeIndependentProgressiveProofs" to "MEASURED_NATIVE_VALIDATED_COMPLETE_INPUT_ONLY"
        )
        for((key,label) in evidence)if(steady(key)>0L)return if(startupFallbacks>0L)
            label+"_STEADY_ONLY_STARTUP_UNQUALIFIED" else label
        if(startupFallbacks>0L)return "INCONCLUSIVE_NATIVE_FALLBACK"
        for((key,label) in evidence)if(startup(key)>0L)
            return if(key=="progressiveExactProofs")"MEASURED_COMPLETE_INPUT_STARTUP_ONLY"
                else label+"_STARTUP_ONLY"
        return "INCONCLUSIVE_NATIVE"
    }
    /** Network changes are a comparison confound, not a decoder failure. */
    fun networkStatus(baseline:String?,samples:List<String?>):String = when {
        samples.isEmpty()||samples.any{it.isNullOrBlank()}||baseline.isNullOrBlank() -> "UNKNOWN"
        samples.distinct().size!=1 -> "CHANGED_DURING_WINDOW"
        samples.first()!=baseline -> "DIFFERENT_FROM_BASELINE"
        else -> "MATCHED_TRANSPORT"
    }
    fun evidenceStatus(steady:Long,startup:Long,absent:String):String = when {
        steady>0L -> "MEASURED"
        startup>0L -> "MEASURED_STARTUP_ONLY"
        else -> absent
    }
}
