package app.grandvisor.tiled

import android.content.Context
import app.grandvisor.ManifestProtocol
import app.grandvisor.cast.CastLiveProgrammeClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Owns a fresh capture and a unique group name for one rolling quality
 * attempt. The incumbent keeps its own composition, clock and publication.
 * One pump may read at a time. Closing during a read fences future calls
 * and lets the reader retire its resources after the last capture write. */
internal class RollingQualitySuccessor(
    val group: String,
    val capture: F1ArchiveFeedCapture,
    private val protocol: ManifestProtocol,
) : AutoCloseable {
    private var registered = false
    private var lanes: List<String>? = null
    private var busy = false
    private var closed = false

    suspend fun prepare(context: Context, labels: List<String>, mixed: Boolean, nextSequence: Long): Boolean {
        val selected = labels.toList()
        synchronized(this) {
            if (closed || busy || lanes != null) return false
            busy = true
        }
        var seeded = false
        try {
            seeded = withContext(Dispatchers.IO) {
                if (synchronized(this@RollingQualitySuccessor) { closed }) return@withContext false
                ProtectedHevcLiveComposition.selectProductionFeeds(group, selected, nativeContext = context,
                    fullPictures = mixed, localNativeHeader = true, requireFreeSlot = true)
                // Record ownership inside the dispatcher block. Cancellation
                // may discard its result after registration has succeeded.
                registered = true
                capture.seedIsolatedSuccessor(group, nextSequence, protocol)
            }
            if (seeded) lanes = selected
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        } finally {
            finish(seeded)
        }
        return synchronized(this) { !closed }
    }

    suspend fun read(
        feeds: List<F1DashFeedCapture.Feed>,
        positionMs: Long,
        growingReference: GrowingHlsClock.Reference?,
        liveClock: CastLiveProgrammeClock?,
        exactStartUs: Long? = null,
    ): F1DashFeedCapture.Snapshot {
        synchronized(this) {
            check(!closed && !busy && lanes == feeds.map { it.label }) { "Inactive or mismatched rolling successor" }
            busy = true
        }
        var completed = false
        try {
            val snapshot = if (protocol == ManifestProtocol.DASH) {
                capture.captureDashSuccessor(group, feeds, positionMs, exactStartUs, liveClock)
            } else if (liveClock == null)
                capture.captureAtPosition(group, feeds, positionMs, growingReference = growingReference,
                    allowGrowing = true, exactStartUs = exactStartUs)
            else capture.captureLiveProgramme(group, feeds, liveClock, positionMs, exactStartUs = exactStartUs)
            currentCoroutineContext().ensureActive()
            completed = true
            return snapshot
        } finally {
            finish(completed)
        }
    }

    private suspend fun finish(success: Boolean) {
        val retire = synchronized(this) {
            busy = false
            if (!success) closed = true
            closed
        }
        if (retire) withContext(NonCancellable + Dispatchers.IO) { release() }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            if (busy) return
        }
        release()
    }

    private fun release() {
        val steps = ArchiveRetirementSteps()
        steps.run { capture.reset() }
        // A failed free-slot check can mean the name belongs to somebody else.
        if (registered) steps.run {
            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
        }
        steps.finish()
    }
}
