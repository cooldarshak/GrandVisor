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
    enum class Termination { OWNER_RETIRED, SEEK, DISCONTINUITY, MEDIA_CHANGED, SOURCE_ERROR, ENDED, IDLE, LOOPER_LOST }

    private val handler = Handler(player.applicationLooper)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile var termination: Termination? = null
        private set
    val valid get() = termination == null
    private var discontinuityReason: Int? = null
    private var targetUs = -1L
    private var observedUs = -1L
    private val tick = Runnable { sample() }

    init {
        check(Looper.myLooper() == player.applicationLooper)
        player.addListener(this)
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        discontinuityReason = reason
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val cause = terminalPlayerState() ?: when {
            events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) -> Termination.MEDIA_CHANGED
            events.contains(Player.EVENT_POSITION_DISCONTINUITY) -> when (discontinuityReason) {
                Player.DISCONTINUITY_REASON_SEEK, Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> Termination.SEEK
                else -> Termination.DISCONTINUITY
            }
            else -> null
        }
        discontinuityReason = null
        if (cause != null) close(cause) else sample()
    }

    private fun terminalPlayerState(): Termination? = when {
        player.playerError != null -> Termination.SOURCE_ERROR
        player.playbackState == Player.STATE_ENDED -> Termination.ENDED
        player.playbackState == Player.STATE_IDLE -> Termination.IDLE
        else -> null
    }

    // Demand-driven. No repeating timer while paused or when no pictures
    // are waiting. A speed change immediately replaces the pending wakeup.
    private fun sample() {
        handler.removeCallbacks(tick)
        val target = lock.withLock { targetUs }
        if (!valid || target < 0) return
        terminalPlayerState()?.let { return close(it) }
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
            if (!handler.postDelayed(tick, delay)) close(Termination.LOOPER_LOST)
        }
    }

    /** Only the decoder worker waits. No codec output slot is held here. */
    fun awaitFrame(timeUs: Long, periodUs: Long, active: () -> Boolean): Boolean {
        check(Looper.myLooper() != handler.looper)
        require(timeUs >= 0 && periodUs > 0)
        val position = lock.withLock {
            check(valid && targetUs == -1L)
            targetUs = timeUs
            observedUs = -1
            try {
                if (!handler.post(tick)) close(Termination.LOOPER_LOST)
                while (valid && observedUs < 0) {
                    changed.await(100, TimeUnit.MILLISECONDS)
                    if (observedUs < 0 && (!active() || !handler.looper.thread.isAlive)) {
                        close(if (handler.looper.thread.isAlive) Termination.OWNER_RETIRED else Termination.LOOPER_LOST)
                        throw java.util.concurrent.CancellationException("AVC programme detached")
                    }
                }
                check(valid)
                observedUs
            } finally {
                targetUs = -1
            }
        }
        check(active() && valid)
        return inFrame(position, timeUs, periodUs)
    }

    override fun close() = close(Termination.OWNER_RETIRED)

    private fun close(cause: Termination) {
        lock.withLock {
            if (!valid) return
            termination = cause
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
