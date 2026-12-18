package app.grandvisor

/** Stable presentation identity, not a per-poll timing data wrapper.
 * Unknown owner fails closed: never retain another session's rows.
 * Archive clock-origin changes keep the existing invalidation semantics.
 * Live timestamps are absolute; a refresh of the live origin is not a new race.
 */
internal data class TimingOverlayKey(
    val sessionOwner: Any,
    val radioBase: String,
    val live: Boolean,
    val archiveStartUtcMs: Long?,
)

internal fun timingOverlayKey(
    owner: Any?, source: Any, radioBase: String, live: Boolean, startUtcMs: Long,
): TimingOverlayKey = TimingOverlayKey(owner ?: source, radioBase, live,
    if (live) null else startUtcMs)


// Always evaluate a *current* published timing snapshot when fencing
// worker completion; reusing the captured snapshot cannot detect a live
// to replay handoff within the very same session owner.
internal fun currentTimingOverlayKey(owner:Any?,source:SessionTiming?):TimingOverlayKey? =
    source?.let { timingOverlayKey(owner,it,it.radioBase,it.live,it.startUtcMs) }
