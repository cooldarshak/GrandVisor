package app.grandvisor

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real Media3 source management with entirely synthetic silence. No media
 * network, account, protected samples or platform decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(UnstableApi::class)
class DirectSourcePreloadTest {
    @Test fun preparedTimelineIsConsumedBySameIdlePlayerWithoutPreloadingPeriods() {
        val context = RuntimeEnvironment.getApplication()
        val underlying = SilenceMediaSource.Factory().setDurationUs(10_000_000L).createMediaSource()
        val periods = AtomicInteger()
        val creates = AtomicInteger()
        val source = object : WrappingMediaSource(underlying) {
            override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
                periods.incrementAndGet()
                return super.createPeriod(id, allocator, startPositionUs)
            }
        }
        val factory = object : MediaSource.Factory {
            override fun createMediaSource(item: MediaItem): MediaSource {
                assertEquals(underlying.mediaItem, item)
                creates.incrementAndGet()
                return source
            }
            override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = this
            override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = this
            override fun getSupportedTypes() = intArrayOf(C.CONTENT_TYPE_OTHER)
        }
        val allocator = DefaultAllocator(true,C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val selector = DefaultTrackSelector(context)
        val (player, preload) = DirectSourcePreload.build(context,factory,DefaultRenderersFactory(context),
            selector,DefaultBandwidthMeter.getSingletonInstance(context),
            PitwallPlayerMemoryPolicy.loadControl(allocator,PitwallPlayerMemoryPolicy.Role.FEED,ArchiveForwardBufferPolicy()))
        try {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            preload.begin(underlying.mediaItem)
            val deadline = System.nanoTime()+5_000_000_000L
            while (!preload.ready && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("actual source-prepared callback",preload.ready)
            assertEquals(1,creates.get())
            assertEquals(0,periods.get())
            assertEquals(0,allocator.totalBytesAllocated)
            assertEquals(Player.STATE_IDLE,player.playbackState)
            assertEquals(0,player.mediaItemCount)
            assertNull(preload.take(MediaItem.fromUri("https://offline.invalid/other")))
            val exact = requireNotNull(preload.take(underlying.mediaItem))
            assertNull(preload.take(underlying.mediaItem))
            player.setMediaSource(exact,0)
            assertEquals(1,player.mediaItemCount)
            assertEquals(1,creates.get())
        } finally {
            try { player.release() } finally { preload.close() }
        }
        assertEquals(0,allocator.totalBytesAllocated)
    }
}
