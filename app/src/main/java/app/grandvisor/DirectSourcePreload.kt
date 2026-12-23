package app.grandvisor

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter

/** A single explicit direct replacement candidate. This manager prepares only
 * the MediaSource timeline: no tracks, sample queue preload, cache, DRM request
 * or decoder. Its exact player, factory, allocator/load control and playback
 * looper are reused if the picker commits the candidate. Main-looper owned. */
@OptIn(UnstableApi::class)
internal class DirectSourcePreload private constructor(
    private val manager: DefaultPreloadManager,
) : AutoCloseable {
    private var item: MediaItem? = null
    private var completed = false
    private var failed = false
    private var consumed = false
    private var closed = false
    private var startedMs = 0L

    val ready: Boolean get() = !closed && !consumed && completed && !failed

    init {
        manager.addListener(object : PreloadManagerListener {
            override fun onCompleted(mediaItem: MediaItem) {
                if (!closed && !consumed && item == mediaItem && !failed) {
                    completed = true
                    Log.i("PitwallPlanS", "S12_DIRECT_PRELOAD_SOURCE_PREPARED elapsedMs=${SystemClock.elapsedRealtime()-startedMs}")
                }
            }
            override fun onError(exception: PreloadException) {
                if (!closed && !consumed && item == exception.mediaItem) {
                    failed = true
                    Log.i("PitwallPlanS", "S12_DIRECT_PRELOAD_DECLINED type=${exception.javaClass.simpleName}")
                }
            }
        })
    }

    fun begin(mediaItem: MediaItem) {
        check(item == null && !closed)
        item = mediaItem
        startedMs = SystemClock.elapsedRealtime()
        manager.setCurrentPlayingIndex(0)
        manager.add(mediaItem, 1)
        manager.invalidate()
    }

    fun take(mediaItem: MediaItem): MediaSource? {
        if (!ready || item != mediaItem) return null
        val source = manager.getMediaSource(mediaItem) ?: return null
        consumed = true
        Log.i("PitwallPlanS", "S12_DIRECT_PRELOAD_CONSUMED elapsedMs=${SystemClock.elapsedRealtime()-startedMs} scope=SOURCE_TIMELINE_ONLY")
        return source
    }

    override fun close() {
        if (closed) return
        closed = true
        if (!consumed) Log.i("PitwallPlanS", "S12_DIRECT_PRELOAD_DISCARDED prepared=$completed failed=$failed")
        // Consumed source remains owned by the manager until its one
        // actual player releases all periods. Callers release player first.
        manager.clearListeners()
        manager.release()
        item = null
    }

    companion object {
        const val TTL_MS = 2_500L
        const val MIN_PROGRAMME_BUFFER_MS = 4_000L

        fun build(
            context: Context,
            sources: MediaSource.Factory,
            renderers: RenderersFactory,
            selector: DefaultTrackSelector,
            bandwidth: BandwidthMeter,
            loadControl: LoadControl,
        ): Pair<ExoPlayer, DirectSourcePreload> {
            // buildExoPlayer invokes factory first. The manager gets its own
            // selector object (never selects tracks in SOURCE_PREPARED stage),
            // while playback preserves the exact TileFit selection policy.
            var playerSelectorPending = true
            val builder = DefaultPreloadManager.Builder(context) {
                DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_SOURCE_PREPARED
            }.setMediaSourceFactory(sources)
                .setRenderersFactory(renderers)
                .setTrackSelectorFactory { ctx ->
                    if (playerSelectorPending) {
                        playerSelectorPending = false
                        selector
                    } else DefaultTrackSelector(ctx)
                }
                .setBandwidthMeter(bandwidth)
                .setLoadControl(loadControl)
            val player = builder.buildExoPlayer(ExoPlayer.Builder(context))
            try {
                return player to DirectSourcePreload(builder.build())
            } catch (error: Throwable) {
                player.release()
                throw error
            }
        }
    }
}
