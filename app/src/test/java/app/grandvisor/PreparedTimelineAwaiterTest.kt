package app.grandvisor

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.SilenceMediaSource
import kotlinx.coroutines.*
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
class PreparedTimelineAwaiterTest {
    @Test fun emptyRequiredSetNeverCertifiesTimeline() = runBlocking {
        assertFalse(PreparedTimelineAwaiter.await(emptyList(), 50, { true }, "empty"))
    }
    @Test fun actualSilentCandidateWaitsForTimelineAndCannotCommitSupersededOwner()=runBlocking {
        val player=ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            var owns=true
            val ready=async(start=CoroutineStart.UNDISPATCHED){PreparedTimelineAwaiter.await(listOf(player),5000,{owns},"fixture")}
            assertFalse(ready.isCompleted)
            player.setMediaSource(SilenceMediaSource.Factory().setDurationUs(10_000_000).createMediaSource(),1000)
            player.prepare()
            val deadline=System.nanoTime()+5_000_000_000L
            while(!ready.isCompleted&&System.nanoTime()<deadline){shadowOf(Looper.getMainLooper()).idle();delay(10)}
            assertTrue(ready.await())
            assertFalse(player.playWhenReady)
            owns=false
            val failure=runCatching{PreparedTimelineAwaiter.await(listOf(player),5000,{owns},"fixture")}.exceptionOrNull()
            assertTrue(failure is CancellationException)
        }finally{player.release()}
    }
}
