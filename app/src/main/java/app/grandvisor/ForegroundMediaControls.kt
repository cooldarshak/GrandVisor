package app.grandvisor

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

internal enum class MediaPlaybackCommand {
    TOGGLE, PLAY, PAUSE;
    fun desired(playing: Boolean) = when (this) {
        TOGGLE -> !playing
        PLAY -> true
        PAUSE -> false
    }
}

internal object ForegroundMediaPolicy {
    fun eligible(visible: Boolean, interactive: Boolean, hasFeeds: Boolean, remote: Boolean) =
        visible && interactive && hasFeeds && !remote
    fun command(key: Int): MediaPlaybackCommand? = when (key) {
        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> MediaPlaybackCommand.TOGGLE
        KeyEvent.KEYCODE_MEDIA_PLAY -> MediaPlaybackCommand.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> MediaPlaybackCommand.PAUSE
        else -> null
    }
    fun firstPress(action: Int, repeat: Int) = action == KeyEvent.ACTION_DOWN && repeat == 0
}

/** One Activity-owned platform session for shared local multiview playback.
 * No media service and no background media-button receiver. */
internal class ForegroundMediaControls(
    context: Context,
    private val eligible: () -> Boolean,
    private val playing: () -> Boolean,
    private val setPlaying: (Boolean) -> Unit,
) : AutoCloseable {
    private val session = MediaSession(context, "PitwallPlayback")
    private var lastActive = false
    private var lastPlaying: Boolean? = null
    init {
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = execute(MediaPlaybackCommand.PLAY)
            override fun onPause() = execute(MediaPlaybackCommand.PAUSE)
            override fun onStop() = execute(MediaPlaybackCommand.PAUSE)
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    ?: return super.onMediaButtonEvent(mediaButtonIntent)
                return handleKey(event) || super.onMediaButtonEvent(mediaButtonIntent)
            }
        }, Handler(Looper.getMainLooper()))
    }
    private fun execute(command: MediaPlaybackCommand) {
        if (!eligible()) return
        val next = command.desired(playing())
        if (next != playing()) setPlaying(next)
        refresh()
    }
    fun handleKey(event: KeyEvent): Boolean {
        val command = ForegroundMediaPolicy.command(event.keyCode) ?: return false
        if (!eligible()) return false
        if (ForegroundMediaPolicy.firstPress(event.action, event.repeatCount)) execute(command)
        return true
    }
    fun refresh() {
        val active = eligible()
        val isPlaying = playing()
        if (lastPlaying != isPlaying || active != lastActive) {
            val state = if (!active) PlaybackState.STATE_STOPPED else
                if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            session.setPlaybackState(PlaybackState.Builder()
                .setActions(if (active) PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP else 0L)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (active && isPlaying) 1f else 0f).build())
            lastPlaying = isPlaying
        }
        if (active != lastActive) {
            session.isActive = active
            lastActive = active
        }
    }
    override fun close() {
        session.isActive = false
        session.setCallback(null)
        session.release()
    }
}
