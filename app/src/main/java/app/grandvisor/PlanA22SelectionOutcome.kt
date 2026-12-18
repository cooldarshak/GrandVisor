package app.grandvisor

/** Expected diagnostic failure is a value, not an exception crossing coroutine
 * cleanup. A stale prior error is not evidence of failure of the new action. */
internal enum class PlanA22SelectionOutcome {
    WAITING, READY, TERMINAL_COMPOSITION_FAILURE, SELECTION_TIMEOUT;

    companion object {
        fun incompatibleRendition(error:String?):Boolean =
            error?.startsWith("PREFLIGHT · ")==true && (
                error.contains("no compatible common HEVC rendition") ||
                error.contains("No common HEVC rendition") ||
                error.contains("No offered HEVC rendition fits") ||
                error.contains("incompatible advertised geometries") ||
                error.contains("cannot form one decoder-safe atlas"))

        fun observe(ready:Boolean,newFailure:Boolean,settled:Boolean,timedOut:Boolean):PlanA22SelectionOutcome =
            when {
                ready -> READY
                newFailure && settled -> TERMINAL_COMPOSITION_FAILURE
                timedOut -> SELECTION_TIMEOUT
                else -> WAITING
            }
    }
}
