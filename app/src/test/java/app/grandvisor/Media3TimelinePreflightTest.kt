package app.grandvisor

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[36])
@OptIn(UnstableApi::class)
class Media3TimelinePreflightTest {
    private class Source(tag:String):WrappingMediaSource(SilenceMediaSource.Factory().setTag(tag)
        .setDurationUs(10_000_000).createMediaSource()) {
        val prepared=AtomicInteger()
        val released=AtomicInteger()
        override fun prepareSourceInternal(){super.prepareSourceInternal();prepared.incrementAndGet()}
        override fun releaseSourceInternal(){super.releaseSourceInternal();released.incrementAndGet()}
    }
    private fun await(predicate:()->Boolean) {
        val deadline=System.nanoTime()+5_000_000_000L
        while(!predicate()&&System.nanoTime()<deadline){shadowOf(Looper.getMainLooper()).idle();Thread.sleep(10)}
        assertTrue("Actual Media3 source lifecycle timed out",predicate())
    }
    @Test fun sourceOnlyTimelineCanBeTransferredToTheExactExistingPlayer() {
        val context=RuntimeEnvironment.getApplication()
        val bandwidth=DefaultBandwidthMeter.getSingletonInstance(context)
        val player=ExoPlayer.Builder(context).setBandwidthMeter(bandwidth).build()
        val prior=Source("prior")
        val candidate=Source("candidate")
        val lease=Media3TimelinePreflight(candidate, player.playbackLooper, bandwidth)
        try {
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            player.setMediaSource(prior,1000);player.prepare()
            await { prior.prepared.get()==1 }
            val prepared=lease.begin()
            await { prepared.isCompleted }
            assertTrue(kotlinx.coroutines.runBlocking { prepared.await() })
            assertEquals(1,candidate.prepared.get())
            assertEquals(prior.mediaItem,player.currentMediaItem)
            assertEquals(0,prior.released.get())
            assertFalse("Source-only preparation must not create a player period",lease.playerAttached.isCompleted)
            player.setMediaSource(lease.source,1500);player.prepare()
            await { lease.playerAttached.isCompleted }
            assertTrue(kotlinx.coroutines.runBlocking { lease.playerAttached.await() })
            val retired=lease.retire()
            await { retired.isCompleted && player.currentMediaItem==candidate.mediaItem && prior.released.get()==1 }
            assertTrue(kotlinx.coroutines.runBlocking { retired.await() })
            assertEquals(1,candidate.prepared.get())
            assertEquals(0,candidate.released.get())
        } finally { lease.retire();player.release() }
        assertEquals(1,candidate.released.get())
    }
    @Test fun preparingAndDiscardingCandidateNeverReplacesIncumbent() {
        val context=RuntimeEnvironment.getApplication()
        val bandwidth=DefaultBandwidthMeter.getSingletonInstance(context)
        val player=ExoPlayer.Builder(context).setBandwidthMeter(bandwidth).build()
        val candidate=Source("discard")
        val lease=Media3TimelinePreflight(candidate,player.playbackLooper,bandwidth)
        try {
            val prepared=lease.begin()
            await { prepared.isCompleted }
            assertTrue(kotlinx.coroutines.runBlocking { prepared.await() })
            val retired=lease.retire()
            await { retired.isCompleted }
            assertTrue(kotlinx.coroutines.runBlocking { retired.await() })
            assertEquals(1,candidate.prepared.get())
            assertEquals(1,candidate.released.get())
            assertTrue(lease.playerAttached.isCompleted)
            assertFalse(kotlinx.coroutines.runBlocking { lease.playerAttached.await() })
            assertEquals(0,player.mediaItemCount)
            // Reprepare the exact object after confirmed source-only retirement,
            // not a second constructed Media3 child graph.
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            player.setMediaSource(lease.source,1500);player.prepare()
            await { candidate.prepared.get()==2 && player.currentMediaItem==candidate.mediaItem }
            assertEquals(1,candidate.released.get())
        } finally { lease.retire();player.release() }
    }
}
