package app.grandvisor

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import app.grandvisor.tiled.HevcArchiveVodSession

/** Keep all Media3 allocator, start, rebuffer, and back-buffer behavior.
 * Only stop further loading sooner when measured archive delivery proves a
 * conservative forward horizon. Never drop buffered samples or change DRM. */
@OptIn(UnstableApi::class)
internal class ArchiveMeasuredLoadControl(
    private val delegate: LoadControl,
    private val policy: ArchiveForwardBufferPolicy,
    softBudgetMiB: Int = 55,
    private val allocatedBytes: () -> Long,
) : LoadControl {
    // Media3 1.11.1 uses Java default methods for the PlayerId-aware
    // lifecycle and back-buffer API. Kotlin interface delegation is not
    // sufficient: a default can dispatch to the legacy throwing stub.
    // Explicitly forward every current player-facing method, including
    // the two methods ExoPlayer calls inside its constructor.
    override fun getAllocator(playerId: PlayerId): Allocator = delegate.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)
    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)
    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters)
    override fun shouldContinuePreloading(
        playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)


    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private val bufferHold = ArchiveBufferHold(softBudgetMiB)
    private var reportedOverflow = "NONE"
    private var reportedTarget = -1L
    private val evidenceThrottle = ArchiveLoadEvidenceThrottle()
    private var cameraHold: ArchiveForwardBufferPolicy.HoldReason? = null

    /** Bounded decision samples for the actual Media3 loading path. No new
     * hold, pause rule, allocator cap, sample eviction or delegate override. */
    private fun observeDecision(now: Long, parameters: LoadControl.Parameters, archive: Boolean,
                                normal: Boolean, result: Boolean, bytes: Long,
                                target: ArchiveForwardBufferPolicy.Target?) {
        if (!archive || !DiagnosticLogs.recording) {
            evidenceThrottle.reset()
            return
        }
        val flags = (if (parameters.playWhenReady) 1 else 0) or
            (if (parameters.rebuffering) 2 else 0) or (if (normal) 4 else 0) or
            (if (result) 8 else 0)
        val high = target?.highUs ?: -1L
        if (!evidenceThrottle.shouldReport(now, flags, high)) return
        val forecast = policy.transferForecast(now)
        android.util.Log.i("PitwallPlayback", "ARCHIVE_LOAD_DECISION elapsedMs=$now " +
            policy.diagnosticFields() +
            " positionUs=${parameters.playbackPositionUs} bufferedUs=${parameters.bufferedDurationUs}" +
            " speed=${parameters.playbackSpeed} playWhenReady=${parameters.playWhenReady}" +
            " rebuffering=${parameters.rebuffering} lastRebufferMs=${parameters.lastRebufferRealtimeMs}" +
            " delegateContinue=$normal actualContinue=$result activeBytes=$bytes" +
            " targetLowUs=${target?.lowUs ?: -1L} targetHighUs=$high scope=SAMPLED_DECISION" +
            " pendingTransferEstimateBytes=${forecast?.pending ?: -1L} nextIdleLaneTransferEstimateBytes=${forecast?.next ?: -1L}" +
            " declaredPendingRequestBytes=${forecast?.declaredPending ?: -1L}" +
            " transferEstimateScope=OBSERVED_MAX_NOT_ALLOCATOR_OR_ADMISSION")
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val normal = delegate.shouldContinueLoading(parameters)
        val now = android.os.SystemClock.elapsedRealtime()
        val index = parameters.timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        val archive = index >= 0 && parameters.timeline.getWindow(
            parameters.timeline.getPeriod(index, period).windowIndex, window
        ).mediaItem.localConfiguration?.uri == HevcArchiveVodSession.MANIFEST_URI
        val rebufferRecently = parameters.lastRebufferRealtimeMs != C.TIME_UNSET &&
            now - parameters.lastRebufferRealtimeMs < 120_000
        // Pausing or losing the local output must not silently replace an
        // already measured forward horizon with the default 50-second target.
        // No samples are discarded; rebuffer/retry/unknown lanes still fail open.
        val target = if (archive && !parameters.rebuffering &&
            !rebufferRecently && parameters.targetLiveOffsetUs == C.TIME_UNSET)
            policy.target(now, parameters.playbackSpeed) else null
        val bytes = allocatedBytes()
        // Use LoadControl so the playback loop checks again without relying
        // on a loader callback. Clearing a ChunkHolder here could strand a
        // non-loading period. Keep reevaluation and all current reads running.
        val reason = if (normal && archive && parameters.playWhenReady && !parameters.rebuffering &&
            !rebufferRecently && parameters.targetLiveOffsetUs == C.TIME_UNSET)
            policy.distantLoadHold(now, parameters.bufferedDurationUs, parameters.playbackSpeed) else null
        if (cameraHold != reason) {
            cameraHold = reason
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "CAMERA_DISTANT_LOAD_HOLD enabled=${reason!=null} bufferedUs=${parameters.bufferedDurationUs} reason=${reason ?: "NONE"}")
        }
        if (reason!=null) {
            observeDecision(now, parameters, archive, normal, false, bytes, target)
            return false
        }
        // One scalar transition log, not a per-call history. Mandatory time
        // coverage, unqualified delivery and in-flight loads may exceed the
        // soft threshold. Never interpret it as a hard allocator cap.
        val overflow = when {
            !archive || bytes < bufferHold.softBudgetBytes -> "NONE"
            target == null -> "DEFAULT_SAFETY_POLICY"
            parameters.bufferedDurationUs < target.lowUs -> "MEASURED_TIME_FLOOR"
            else -> "ALREADY_BUFFERED_OR_IN_FLIGHT"
        }
        if (overflow != reportedOverflow) {
            reportedOverflow = overflow
            android.util.Log.i("PitwallPlayback", "ARCHIVE_MEDIA3_SOFT_BUDGET reason=$overflow allocatedBytes=$bytes budgetBytes=${bufferHold.softBudgetBytes} bufferedUs=${parameters.bufferedDurationUs}")
        }
        if (target == null) {
            bufferHold.hold(null, 0L, 0L)
            if (reportedTarget != -1L) {
                android.util.Log.i("PitwallPlayback", "ARCHIVE_MEDIA3_BUFFER_POLICY targetUs=DEFAULT")
                reportedTarget = -1
            }
            observeDecision(now, parameters, archive, normal, normal, bytes, null)
            return normal
        }
        if (reportedTarget != target.highUs) {
            reportedTarget = target.highUs
            android.util.Log.i("PitwallPlayback", "ARCHIVE_MEDIA3_BUFFER_POLICY targetUs=${target.highUs} lowUs=${target.lowUs} basis=MEASURED_SELECTED_CHILDREN_AND_UPSTREAM")
        }
        val result = normal && !bufferHold.hold(target, parameters.bufferedDurationUs, bytes)
        observeDecision(now, parameters, archive, normal, result, bytes, target)
        return result
    }
}
