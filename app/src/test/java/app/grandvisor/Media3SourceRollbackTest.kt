package app.grandvisor

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Real Media3 playlist/source lifecycle; no network, codec or DRM required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[36])
@OptIn(UnstableApi::class)
class Media3SourceRollbackTest {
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
    @Test fun actualMedia3InstallFaultRestoresExactPriorSourceBeforeCandidateRetirement() {
        verifyRestore(qualifyCandidate = false)
    }

    @Test fun actualMedia3TimelineFaultRestoresPriorPositionAfterCandidatePreparation() {
        verifyRestore(qualifyCandidate = true)
    }

    private fun verifyRestore(qualifyCandidate: Boolean) {
        val player=ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        val prior=Source("prior")
        val candidate=Source("candidate")
        try {
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            player.setMediaSource(prior,2300);player.prepare()
            await { prior.prepared.get()>0&&!player.currentTimeline.isEmpty }
            val original=Media3SourceRollback.Prior(prior,player.currentMediaItem,2300,false)
            val boundary=MediaSourceInstallBoundary()
            val failure=IllegalStateException("injected after setMediaSource before explicit prepare")
            boundary.install { player.setMediaSource(candidate,3700) }
            assertEquals(candidate.mediaItem,player.currentMediaItem)
            await { candidate.prepared.get()>0 }
            if (qualifyCandidate) {
                await {
                    val timeline = player.currentTimeline
                    !timeline.isEmpty && !timeline.getWindow(0, androidx.media3.common.Timeline.Window()).isPlaceholder
                }
            }
            assertTrue(Media3SourceRollback.restore(player,original,boundary,failure,false){fail("ordinary route not expected")})
            assertEquals(prior.mediaItem,player.currentMediaItem)
            await { candidate.released.get()>0&&prior.prepared.get()>1&&!player.currentTimeline.isEmpty }
            assertEquals(2300L,player.currentPosition)
            assertFalse(player.playWhenReady)
            assertTrue(failure.suppressed.isEmpty())
        }finally{player.release()}
    }
}
