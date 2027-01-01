package app.grandvisor

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoTimeoutException

/** Media3 reports a playback-thread release timeout synchronously to listeners
 * and can still return normally from Player.release(). */
@OptIn(UnstableApi::class)
internal fun Player.releaseWithCodecConfirmation() {
    var timeout: PlaybackException? = null
    val observer = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val cause = error.cause as? ExoTimeoutException ?: return
            if (cause.timeoutOperation == ExoTimeoutException.TIMEOUT_OPERATION_RELEASE) timeout = error
        }
    }
    addListener(observer)
    try {
        release()
        timeout?.let { throw it }
    } finally {
        removeListener(observer)
    }
}
