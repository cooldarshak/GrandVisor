package app.grandvisor.tiled

import android.os.Looper
import androidx.media3.common.FlagSet
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class AvcClockLifecycleTest {
    @Test fun pauseAndSeekNeverPublishAnObsoleteRow() {
        var position = 0L
        var reads = 0
        var playing = false
        var listener: Player.Listener? = null
        val main = Looper.getMainLooper()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            check(Looper.myLooper() == main)
            when (method.name) {
                "getApplicationLooper" -> main
                "getPlaybackState" -> Player.STATE_READY
                "getCurrentPosition" -> { reads++; position }
                "isPlaying" -> playing
                "getPlaybackParameters" -> PlaybackParameters(2f)
                "getPlayerError" -> null
                "addListener" -> { listener = args!![0] as Player.Listener; null }
                "removeListener" -> { listener = null; null }
                else -> error(method.name)
            }
        } as Player
        val clock = AvcProgrammeClock(player)
        val worker = Executors.newSingleThreadExecutor()
        fun emit(event: Int) {
            requireNotNull(listener).onEvents(player, Player.Events(FlagSet.Builder().add(event).build()))
        }
        fun pending(time: Long): java.util.concurrent.Future<Boolean> {
            val initial = reads
            val future = worker.submit<Boolean> { clock.awaitFrame(time, 20000) { true } }
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (reads == initial && System.nanoTime() < limit) {
                shadowOf(main).idle()
                Thread.sleep(1)
            }
            assertTrue(reads > initial)
            return future
        }
        try {
            val first = pending(20000)
            val pausedReads = reads
            shadowOf(main).idleFor(30, TimeUnit.SECONDS)
            assertEquals(pausedReads, reads)
            assertFalse(first.isDone)
            playing = true
            emit(Player.EVENT_IS_PLAYING_CHANGED)
            position = 20
            shadowOf(main).idleFor(10, TimeUnit.MILLISECONDS)
            assertTrue(first.get(2, TimeUnit.SECONDS))
            position = 60
            assertFalse(pending(40000).get(2, TimeUnit.SECONDS))
            val next = pending(80000)
            emit(Player.EVENT_POSITION_DISCONTINUITY)
            assertThrows(ExecutionException::class.java) { next.get(2, TimeUnit.SECONDS) }
            assertFalse(clock.valid)
            assertNull(listener)
        } finally {
            clock.close()
            worker.shutdownNow()
        }
    }
}
