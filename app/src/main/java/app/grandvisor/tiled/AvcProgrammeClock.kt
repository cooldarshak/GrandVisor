package app.grandvisor.tiled

import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One clear archive epoch. Position is the audio programme position on the
 * replay timeline, never the synthetic timestamps used by the video decoder.
 * A seek or owner change requires a fresh epoch and newly aligned inputs. */
internal class AvcProgrammeClock(private val player: Player) : Player.Listener, AutoCloseable {
    private val handler = Handler(player.applicationLooper)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var closed = false
    val valid get() = !closed
    private var targetUs = -1L
    private var observedUs = -1L
    private val tick = Runnable { sample() }

    init {
        check(Looper.myLooper() == player.applicationLooper)
        player.addListener(this)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
            events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || player.playerError != null ||
            player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE) {
            close()
        } else sample()
    }

    // Demand-driven. No repeating timer while paused or when no pictures
    // are waiting. A speed change immediately replaces the pending wakeup.
    private fun sample() {
        handler.removeCallbacks(tick)
        val target = lock.withLock { targetUs }
        if (closed || target < 0) return
        if (player.playerError != null || player.playbackState == Player.STATE_ENDED ||
            player.playbackState == Player.STATE_IDLE) return close()
        if (player.playbackState != Player.STATE_READY) return
        val position = Math.multiplyExact(player.currentPosition, 1000L)
        if (position >= target) {
            lock.withLock {
                if (targetUs == target) {
                    observedUs = position
                    changed.signalAll()
                }
            }
        } else if (player.isPlaying) {
            val delay = delayMs(target - position, player.playbackParameters.speed)
            if (!handler.postDelayed(tick, delay)) close()
        }
    }

    /** Only the decoder worker waits. No codec output slot is held here. */
    fun awaitFrame(timeUs: Long, periodUs: Long, active: () -> Boolean): Boolean {
        check(Looper.myLooper() != handler.looper)
        require(timeUs >= 0 && periodUs > 0)
        val position = lock.withLock {
            check(!closed && targetUs == -1L)
            targetUs = timeUs
            observedUs = -1
            try {
                check(handler.post(tick))
                while (!closed && observedUs < 0) {
                    changed.await(100, TimeUnit.MILLISECONDS)
                    if (observedUs < 0 && (!active() || !handler.looper.thread.isAlive))
                        throw java.util.concurrent.CancellationException("AVC programme detached")
                }
                check(!closed)
                observedUs
            } finally {
                targetUs = -1
            }
        }
        check(active() && !closed)
        return inFrame(position, timeUs, periodUs)
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            changed.signalAll()
        }
        handler.removeCallbacks(tick)
        if (Looper.myLooper() == handler.looper) player.removeListener(this)
        else handler.post { player.removeListener(this) }
    }

    companion object {
        fun delayMs(aheadUs: Long, speed: Float): Long {
            require(aheadUs > 0 && speed.isFinite() && speed > 0)
            return kotlin.math.ceil(aheadUs / (1000.0 * speed)).toLong().coerceAtLeast(1)
        }

        fun inFrame(positionUs: Long, startUs: Long, periodUs: Long): Boolean =
            startUs >= 0 && positionUs >= startUs && positionUs - startUs < periodUs
    }
}
