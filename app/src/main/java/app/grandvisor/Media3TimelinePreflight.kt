package app.grandvisor

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** One exact MediaSource caller on the existing player's playback looper.
 * Source-information only: never creates a MediaPeriod, selects tracks, starts
 * a renderer, opens a second player or changes the incumbent's play state.
 * The caller remains attached until the same source has been transferred or
 * the candidate is retired. No cached URL or protection semantics change. */
@OptIn(UnstableApi::class)
internal class Media3TimelinePreflight(
    candidate: MediaSource, looper: Looper, private val bandwidth: BandwidthMeter,
    private val onStage: (String) -> Unit = {},
) {
    private val handler = Handler(looper)
    private val started = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val readiness = CompletableDeferred<Boolean>()
    private val retirement = CompletableDeferred<Boolean>()
    private val actualPeriod = CompletableDeferred<Boolean>()
    val playerAttached: Deferred<Boolean> get() = actualPeriod
    @Volatile var preparedTimeline: Timeline? = null
        private set
    // A real player period is the transfer acknowledgement. Issuing
    // setMediaSource()/prepare() alone is not proof that the player attached
    // its source caller on the playback thread.
    val source: MediaSource = object : WrappingMediaSource(candidate) {
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
            try {
                return super.createPeriod(id,allocator,startPositionUs).also {
                    actualPeriod.complete(!closing.get())
                }
            } catch (error: Throwable) {
                actualPeriod.complete(false)
                throw error
            }
        }
    }
    private var attached = false // playback looper only
    private val caller = MediaSource.MediaSourceCaller { actual, timeline ->
        if (!closing.get() && actual === source) {
            onStage("MEDIA3_SOURCE_ONLY_FIRST_CALLBACK")
            if (!timeline.isEmpty && !timeline.getWindow(0, Timeline.Window()).isPlaceholder) {
                preparedTimeline = timeline
                readiness.complete(true)
            } else onStage("MEDIA3_SOURCE_ONLY_PLACEHOLDER")
        }
    }

    fun begin(): Deferred<Boolean> {
        check(started.compareAndSet(false, true))
        readiness.invokeOnCompletion { cause ->
            if (cause != null || readiness.isCancelled) retire()
        }
        if (!handler.post {
            if (closing.get()) { readiness.complete(false); return@post }
            try {
                onStage("MEDIA3_SOURCE_ONLY_LOOPER_ENTER")
                attached = true
                source.prepareSource(caller, PlayerId.PRELOAD, bandwidth)
            } catch (_: Exception) {
                actualPeriod.complete(false)
                readiness.complete(false)
                onStage("MEDIA3_SOURCE_ONLY_PREPARE_FAILED")
            }
        }) {
            actualPeriod.complete(false)
            readiness.complete(false)
        }
        return readiness
    }

    /** Queue behind the actual player's setMediaSource/prepare messages when
     * transferring; or close before trying another candidate on failure. */
    fun retire(): Deferred<Boolean> {
        if (!closing.compareAndSet(false, true)) return retirement
        actualPeriod.complete(false)
        readiness.complete(false)
        if (!handler.post {
            try {
                if (attached) source.releaseSource(caller)
                attached = false
                retirement.complete(true)
            } catch (_: Exception) { retirement.complete(false) }
        }) retirement.complete(false)
        return retirement
    }
}
