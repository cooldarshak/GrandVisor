package app.grandvisor

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.source.SilenceMediaSource
import java.lang.reflect.Proxy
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
    @Test fun playRequestWakesBeforeTheSilentOwnerWatchdog() = runBlocking {
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                PreparedTimelineAwaiter.awaitClock(player, 5000L, recheckMs = 4000L) { player.playWhenReady }
            }
            assertFalse(waiting.isCompleted)
            player.playWhenReady = true
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(withTimeout(1500L) { waiting.await() })
            var silent = false
            val detached = async(start = CoroutineStart.UNDISPATCHED) {
                PreparedTimelineAwaiter.awaitClock(player, 5000L, recheckMs = 10L) { silent }
            }
            silent = true
            assertTrue(withTimeout(1500L) { detached.await() })
        } finally { player.release() }
    }

    @Test fun resumeStateWakesAnEventOnlyWaitAndRechecksOwnership() = runBlocking {
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            val resumed = kotlinx.coroutines.flow.MutableStateFlow(false)
            var owned = true
            fun waitForResume() = async(start = CoroutineStart.UNDISPATCHED) {
                PreparedTimelineAwaiter.awaitClock(player, 5_000L, current = { owned },
                    stateChanges = resumed) { resumed.value }
            }
            val pending = waitForResume()
            assertFalse(pending.isCompleted)
            resumed.value = true
            assertTrue(withTimeout(1_500L) { pending.await() })
            resumed.value = false
            val replaced = waitForResume()
            owned = false
            resumed.value = true
            assertFalse(withTimeout(1_500L) { replaced.await() })
        } finally { player.release() }
    }

    @Test fun emptyRequiredSetNeverCertifiesTimeline() = runBlocking {
        assertFalse(PreparedTimelineAwaiter.await(emptyList(), 50, { true }, "empty"))
    }

    @Test fun aReadinessEventCannotAuthorizeAnObsoleteGraph() = runBlocking {
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            var same = true
            var rendered = false
            var filling = true
            var decoders = 0
            suspend fun ready(timeoutMs: Long = 5_000L) = PreparedTimelineAwaiter.awaitClock(player,
                timeoutMs, recheckMs = 4_000L, current = { same && decoders <= 1 }) {
                !filling && rendered && decoders == 1
            }
            assertFalse(ready(1L))
            rendered = true
            decoders = 1
            assertFalse(ready(1L))
            filling = false
            rendered = false
            val pending = async(start = CoroutineStart.UNDISPATCHED) { ready() }
            assertFalse(pending.isCompleted)
            rendered = true
            player.playWhenReady = true
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(withTimeout(1_500L) { pending.await() })
            decoders = 2
            assertFalse(ready())
            decoders = 1
            rendered = false
            val stale = async(start = CoroutineStart.UNDISPATCHED) { ready() }
            same = false
            rendered = true
            player.playWhenReady = false
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(withTimeout(1_500L) { stale.await() })
        } finally { player.release() }
    }

    @Test fun mediaPositionMessageWakesHandoffAndIsRetiredOnCancellation() = runBlocking {
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            player.setMediaSource(SilenceMediaSource.Factory().setDurationUs(10_000_000).createMediaSource())
            var message: PlayerMessage? = null
            val clock = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
                if (method.name == "createMessage") {
                    PlayerMessage({ message = it }, args!![0] as PlayerMessage.Target, player.currentTimeline,
                        player.currentMediaItemIndex, Clock.DEFAULT, player.applicationLooper)
                } else method.invoke(player, *(args ?: emptyArray()))
            } as ExoPlayer
            var verified = false
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                PreparedTimelineAwaiter.awaitClock(clock, 5000L, wakeAtMs = 1000L) { verified }
            }
            val armed = checkNotNull(message)
            assertEquals(1000L, armed.positionMs)
            armed.target.handleMessage(armed.type, armed.payload)
            yield()
            assertFalse(waiting.isCompleted)
            waiting.cancelAndJoin()
            assertTrue(armed.isCanceled)

            val next = async(start = CoroutineStart.UNDISPATCHED) {
                PreparedTimelineAwaiter.awaitClock(clock, 5000L, wakeAtMs = 2000L) { verified }
            }
            val nextMessage = checkNotNull(message)
            assertEquals(2000L, nextMessage.positionMs)
            verified = true
            nextMessage.target.handleMessage(nextMessage.type, nextMessage.payload)
            assertTrue(withTimeout(1500L) { next.await() })
            assertTrue(nextMessage.isCanceled)
            assertFalse(player.playWhenReady)
        } finally { player.release() }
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
