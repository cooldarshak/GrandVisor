package app.grandvisor

/** Background playback is intentionally paused by MainActivity. A diagnostic
 * must never resume it on its own or compare a hidden renderer window. */
internal object PlanA2ForegroundStop {
    fun reason(stopRequested:Boolean,shown:Boolean,windowVisible:Boolean,
               lifecycleStarted:Boolean?,playingMatches:Boolean):String? = when {
        stopRequested -> "Stopped by user"
        !shown || !windowVisible || lifecycleStarted==false ->
            "App left foreground; keep GrandVisor visible and restart the benchmark"
        !playingMatches -> "Playback paused or changed"
        else -> null
    }
}

/** A navigation gesture must not dispose the campaign's player before checkpointing. */
internal class CampaignExit {
    enum class Source { BACK, CLOSE }
    private var pending: Source? = null
    private var requestedAt = 0L
    var confirmed: Source? = null
        private set

    fun request(source: Source, nowMs: Long): Boolean {
        if (confirmed != null) return true
        if (pending == source && nowMs - requestedAt in 1L..3000L) {
            confirmed = source
            return true
        }
        pending = source
        requestedAt = nowMs
        return false
    }
}
