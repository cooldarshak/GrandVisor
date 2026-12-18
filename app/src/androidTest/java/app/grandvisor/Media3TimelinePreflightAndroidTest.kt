package app.grandvisor

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android Media3 ownership transfer on the existing playback looper.
 * Synthetic source-only fixture, not physical video cadence qualification. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class Media3TimelinePreflightAndroidTest {
    private class Source(tag:String):WrappingMediaSource(SilenceMediaSource.Factory().setTag(tag)
        .setDurationUs(10_000_000).createMediaSource()) {
        val prepared=AtomicInteger()
        val released=AtomicInteger()
        override fun prepareSourceInternal(){super.prepareSourceInternal();prepared.incrementAndGet()}
        override fun releaseSourceInternal(){super.releaseSourceInternal();released.incrementAndGet()}
    }
    @Test fun realAndroidSamePlayerTimelineLeaseTransfersWithoutRepreparing() {
        val instrument=InstrumentationRegistry.getInstrumentation()
        val prior=Source("prior")
        val successor=Source("successor")
        lateinit var player:ExoPlayer
        lateinit var lease:Media3TimelinePreflight
        instrument.runOnMainSync {
            val bandwidth=DefaultBandwidthMeter.getSingletonInstance(instrument.targetContext)
            player=ExoPlayer.Builder(instrument.targetContext).setBandwidthMeter(bandwidth).build()
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            player.setMediaSource(prior,1000);player.prepare()
            lease=Media3TimelinePreflight(successor,player.playbackLooper,bandwidth)
        }
        try {
            val deadline=android.os.SystemClock.elapsedRealtime()+5_000L
            while(prior.prepared.get()==0&&android.os.SystemClock.elapsedRealtime()<deadline)
                android.os.SystemClock.sleep(10)
            assertEquals(1,prior.prepared.get())
            assertTrue(runBlocking { withTimeout(5000L){lease.begin().await()} })
            assertFalse(lease.playerAttached.isCompleted)
            instrument.runOnMainSync {
                assertEquals(prior.mediaItem,player.currentMediaItem)
                assertEquals(0,prior.released.get())
                player.setMediaSource(lease.source,1500);player.prepare()
            }
            runBlocking { withTimeout(5000L){lease.playerAttached.await()} }
            assertTrue(runBlocking { withTimeout(5000L){lease.retire().await()} })
            assertEquals(1,successor.prepared.get())
            assertEquals(0,successor.released.get())
        } finally {
            lease.retire()
            instrument.runOnMainSync { player.release() }
        }
        assertEquals(1,successor.released.get())
    }
}
