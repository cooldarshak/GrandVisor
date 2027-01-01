package app.grandvisor.cast

/** Pure retry and handoff predicates. Never authenticate from network identity. */
internal object CastRecoveryPolicy {
    enum class GoogleOutputBlock { PROTECTED, LIVE, WIRELESS_PRESENTATION }
    /** Use the confirmed receiver clock, without a route-specific assertion. */
    fun handoffClock(positionMs: Long?, durationMs: Long?, fallbackPositionMs: Long, fallbackDurationMs: Long): Pair<Long, Long> =
        (positionMs?.takeIf { it >= 0 } ?: fallbackPositionMs.coerceAtLeast(0)) to
            (durationMs?.takeIf { it > 0 } ?: fallbackDurationMs)

    fun retireReplayQueues(remote: Boolean, parked: Boolean, items: Int, idle: Boolean,
                           emptyTimeline: Boolean, live: Boolean, seekable: Boolean): Boolean =
        remote && !parked && items > 0 && !idle && !emptyTimeline && !live && seekable

    /** null means use the player's default live-window start, not archive zero. */
    fun receiverStartPosition(baked: Boolean, requestedMs: Long, originMs: Long): Long? =
        if (baked) null else (requestedMs - originMs).coerceAtLeast(0L)

    fun controllerOnly(remoteHandedOff: Boolean, bakedProducer: Boolean, bakedReplacement: Boolean): Boolean =
        remoteHandedOff || bakedProducer || bakedReplacement

    /** Loading and rolling HLS may legitimately report zero duration. Reject invalid
     * status before committing its clock epoch or applying any media state. */
    fun validPlaybackStatus(state: Int, time: Double, duration: Double, speed: Double): Boolean =
        state in 0..2 && time.isFinite() && duration.isFinite() && speed.isFinite() &&
            time in 0.0..604800.0 && duration in 0.0..604800.0 && speed in 0.25..4.0

    fun canRetry(remaining: Boolean, negotiated: Boolean, selected: Boolean, reason: String, pinned: Boolean): Boolean =
        remaining && negotiated && selected && pinned &&
            reason in setOf("PEER_EOF", "READ_SocketException", "WRITE_SocketException",
                "READ_SocketTimeoutException", "WRITE_SocketTimeoutException", "CONTROL_QUEUE_FULL")
    fun canHandOffGoogle(matches: Boolean, playable: Boolean, customLayout: Boolean, layoutConfirmed: Boolean): Boolean =
        matches && playable && (!customLayout || layoutConfirmed)

    /** Reject known unsupported sources while a working destination can still
     * be kept. An authorized alternate offer is only eligible for inspection. */
    fun googleOutputBlock(verifiedClear: Boolean, live: Boolean, protectedSource: Boolean,
                          hasClearCandidate: Boolean, presentationActive: Boolean = false): GoogleOutputBlock? = when {
        verifiedClear -> null
        protectedSource && (live || !hasClearCandidate) -> GoogleOutputBlock.PROTECTED
        live -> GoogleOutputBlock.LIVE
        presentationActive -> GoogleOutputBlock.WIRELESS_PRESENTATION
        else -> null
    }

    /** CAF media status and the layout receiver's rendered ACK arrive on
     * independent channels. Retain the current load's ACK even if CAF has
     * not delivered its matching status yet. Neither alone hands off. */
    fun matchesRenderingAck(expectedId: String, acknowledgedId: String?): Boolean =
        expectedId.isNotBlank() && acknowledgedId == expectedId

    fun matchesRetainedLocalLoad(previousId: String, candidateId: String,
                                  retainedId: String?, rejectedId: String?): Boolean =
        previousId != candidateId && matchesRenderingAck(previousId, retainedId) &&
            matchesRenderingAck(candidateId, rejectedId)

    fun directorCanUseBakedProgramme(confirmed: Boolean, rendering: Boolean, externalDisplay: Boolean,
                                    bakedProgramme: String, selectedProgramme: String?): Boolean =
        confirmed && rendering && !externalDisplay && bakedProgramme.isNotBlank() &&
            bakedProgramme == selectedProgramme

    /** The Android Cast API exposes the loaded content and custom data, not
     * the wire-level mediaSessionId. The relay URL is unique to its owner.
     * Standard receivers may omit custom data; never accept an explicit mismatch. */
    fun matchesGoogleLoad(expectedUrl: String?, expectedId: String, contentId: String?, echoedId: String?): Boolean =
        expectedUrl != null && expectedId.isNotBlank() && contentId == expectedUrl &&
            (echoedId.isNullOrBlank() || echoedId == expectedId)

    /** Relay validation covers the suffix beginning at the captured programme position. */
    fun validatedArchivePosition(validatedFromMs: Long, currentMs: Long, durationMs: Long): Long? =
        currentMs.takeIf { validatedFromMs >= 0L && it >= validatedFromMs && it < durationMs }

    fun localLoadTimedOut(expectedId: String, actualId: String, sameConnection: Boolean,
                          selected: Boolean, active: Boolean, confirmed: Boolean): Boolean =
        expectedId.isNotBlank() && expectedId == actualId && sameConnection && selected && active && !confirmed
}

/** The standard receiver provides a media clock without a rendered-frame ACK.
 * Retain the previous relay until matching status shows that clock advancing. */
internal class StandardGoogleReplacementClock(
    val loadId: String, entryMs: Long, startedMs: Long, private val playbackRate: Double,
) {
    companion object { const val POSITION_TOLERANCE_MS = 2_000L }
    private var targetMs = entryMs
    private var targetStartedMs = startedMs
    private var lastPositionMs: Long? = null
    var originalEntry = true
        private set

    init { require(entryMs >= 0L && startedMs >= 0L && playbackRate.isFinite() && playbackRate > 0.0) }
    fun reset() { lastPositionMs = null }
    /** Explicit receiver seek changes the target; it is not proof of the initial entry. */
    fun rebase(positionMs: Long, nowMs: Long) {
        require(positionMs >= 0L && nowMs >= 0L)
        targetMs = positionMs
        targetStartedMs = nowMs
        originalEntry = false
        reset()
    }
    fun ready(positionMs: Long?, playing: Boolean, paused: Boolean, buffering: Boolean,
              expectPlaying: Boolean, nowMs: Long): Boolean {
        val elapsed = (nowMs - targetStartedMs).coerceAtLeast(0L)
        // Bound accepted samples by the actual dispatched entry and elapsed
        // real time, with tolerance for receiver reporting and startup jitter.
        val advance = if (expectPlaying) elapsed.toDouble() * playbackRate else 0.0
        val upper = targetMs.toDouble() + advance + POSITION_TOLERANCE_MS
        val lower = (targetMs - POSITION_TOLERANCE_MS).coerceAtLeast(0L)
        if (positionMs == null || positionMs < lower || positionMs.toDouble() > upper || buffering ||
            (!playing && !(paused && !expectPlaying))) {
            reset()
            return false
        }
        if (paused && !expectPlaying) { reset(); return true }
        if (!expectPlaying || !playing) { reset(); return false }
        val previous = lastPositionMs
        lastPositionMs = positionMs
        return previous != null && positionMs > previous
    }
}

/** Coalesces controls issued before CAF adopts the requested media. A command
 * belongs to one load only and must not operate on an earlier/foreign stream. */
internal class GooglePendingLoadControls {
    data class Commands(val playing: Boolean?, val seekMs: Long?)
    private var owner = ""
    private var playing: Boolean? = null
    private var seekMs: Long? = null

    fun begin(loadId: String) {
        owner = loadId
        playing = null
        seekMs = null
    }

    /** Caller must already have confirmed the previous media is still
     * installed. Pause is a viewer preference. A seek names the failed
     * media window and is intentionally discarded. */
    fun restorePrevious(rejectedLoad: String, previousLoad: String) {
        val requestedPlaying = playing.takeIf { owner == rejectedLoad && rejectedLoad.isNotBlank() &&
            previousLoad != rejectedLoad }
        begin(previousLoad)
        playing = requestedPlaying
    }

    fun play(loadId: String, value: Boolean) {
        if (owner.isNotEmpty() && owner == loadId) playing = value
    }

    fun seek(loadId: String, value: Long) {
        if (owner.isNotEmpty() && owner == loadId) seekMs = value.coerceAtLeast(0)
    }

    fun take(loadId: String, matches: Boolean): Commands? {
        if (!matches || owner.isEmpty() || owner != loadId || (playing == null && seekMs == null)) return null
        return Commands(playing, seekMs).also { playing = null; seekMs = null }
    }
}
