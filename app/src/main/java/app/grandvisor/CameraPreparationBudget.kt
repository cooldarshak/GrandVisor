package app.grandvisor

/** A successful masked submission buys one trial slot for the same playback
 * owner, at most. Pressure and identity changes revoke earned slots. */
internal class CameraPreparationBudget {
    private var owner: Any? = null
    private var output: Long? = null
    private var proven = 0
    private var authorizedTrial = 0
    private var trialAt = Long.MIN_VALUE
    private var lastProof = Long.MIN_VALUE

    fun limit(host: Any, epoch: Long, now: Long, tv: Boolean, constrained: Boolean, sustained: Boolean,
              pressure: Boolean, visible: Int, spare: Int, room: Int): Int {
        // A viewport grant belongs only to the last admitted request.
        // A subsequent denial cannot leave an earlier pair authorised.
        authorizedTrial = 0
        trialAt = Long.MIN_VALUE
        if (host !== owner || output != epoch || pressure || constrained ||
            lastProof != Long.MIN_VALUE && now - lastProof !in 0..120_000_000_000L) {
            clear()
            owner = host
            output = epoch
        }
        if (constrained || pressure || visible <= 0 || room <= 0 || tv && (!sustained || spare <= 0)) return 0
        val trial = if (sustained && spare > 0) minOf(proven + 1, spare) else 1
        return minOf(trial, if (tv) 2 else 4, room,
            app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS - visible).coerceAtLeast(0)
    }

    /** Only a settled picker with healthy presentation can request a first
     * pair. Slots are regions of the existing decoder. Growing an atlas from
     * one programme is provisional until the actual decoder envelope check. */
    fun viewport(host: Any, epoch: Long, now: Long, tv: Boolean, constrained: Boolean,
                 sustained: Boolean, pressure: Boolean, visible: Int, spare: Int, room: Int,
                 allowGrowth: Boolean): Int {
        val regular = limit(host,epoch,now,tv,constrained,sustained,pressure,visible,spare,room)
        if (regular == 0 || !sustained) return 0
        val cells = if (allowGrowth && visible == 1 && !tv) maxOf(2,spare) else spare
        authorizedTrial = minOf(room, cells, if (tv) 1 else maxOf(2,regular),
            app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS - visible).coerceAtLeast(0)
        trialAt = now
        return authorizedTrial
    }

    fun observed(host: Any, epoch: Long?, count: Int, now: Long) {
        if (owner !== host || output != epoch || lastProof != Long.MIN_VALUE && now < lastProof) return
        val grant = if (trialAt != Long.MIN_VALUE && now - trialAt in
            0..PickerWarmSelectionPolicy.PICKER_BUDGET_MS * 1_000_000L) authorizedTrial else 0
        if (count in 1..maxOf(proven+1,grant)) {
            authorizedTrial = 0
            lastProof = now
            proven = maxOf(proven,count)
        }
    }

    fun clear() { owner = null; output = null; proven = 0; authorizedTrial = 0; trialAt = Long.MIN_VALUE; lastProof = Long.MIN_VALUE }
}
