package app.grandvisor

import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel as EventChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Wait for actual Media3 timeline events, not synchronous player creation or
 * codec/UI readiness. Media events wake a conflated channel directly, without
 * relying on Compose snapshot application or a display frame. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object PreparedTimelineAwaiter {
    /** A timeline may exist before its origin or live seek range is known.
     * Readiness can also change as playback advances between timeline events.
     * Keep the caller's bounded recheck for those changes. */
    suspend fun awaitClock(
        player: Player,
        budgetMs: Long,
        recheckMs: Long? = null,
        wakeAtMs: Long? = null,
        current: () -> Boolean = { true },
        stateChanges: Flow<Boolean>? = null,
        ready: () -> Boolean,
    ): Boolean {
        require(recheckMs == null || recheckMs > 0)
        require(wakeAtMs == null || wakeAtMs >= 0)
        if (!current()) return false
        if (ready()) return true
        if (budgetMs <= 0) return false
        val wake = EventChannel<Unit>(EventChannel.CONFLATED)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                    events.contains(Player.EVENT_TRACKS_CHANGED) ||
                    events.contains(Player.EVENT_PLAYER_ERROR) ||
                    events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
                    events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                    events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) ||
                    events.contains(Player.EVENT_IS_PLAYING_CHANGED) ||
                    events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) ||
                    events.contains(Player.EVENT_IS_LOADING_CHANGED) ||
                    events.contains(Player.EVENT_RENDERED_FIRST_FRAME) ||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) wake.trySend(Unit)
            }
        }
        player.addListener(listener)
        var positionMessage: PlayerMessage? = null
        return try {
            if (wakeAtMs != null && player is ExoPlayer && current() && !ready() &&
                player.currentMediaItemIndex in 0 until player.currentTimeline.windowCount) {
                // Media3 owns the advancing clock. Its message can wake a
                // deferred handoff, but the caller still verifies position and
                // lease before it changes any playback state.
                positionMessage = player.createMessage { _, _ -> wake.trySend(Unit) }
                    .setLooper(player.applicationLooper)
                    .setPosition(player.currentMediaItemIndex, wakeAtMs)
                    .send()
            }
            withTimeoutOrNull(budgetMs) {
                coroutineScope {
                    val monitor = stateChanges?.let { changes ->
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            changes.collect { wake.trySend(Unit) }
                        }
                    }
                    try {
                        while (current()) {
                            if (ready()) return@coroutineScope true
                            player.playerError?.let { throw IOException("Programme clock unavailable", it) }
                            // Buffer depth and detached owners can change without a Media3 event.
                            if (recheckMs == null) wake.receive()
                            else withTimeoutOrNull(recheckMs) { wake.receive() }
                        }
                        false
                    } finally {
                        monitor?.cancel()
                    }
                }
            } ?: (current() && ready())
        } finally {
            positionMessage?.cancel()
            player.removeListener(listener)
            wake.close()
        }
    }

    suspend fun await(candidates:List<Player>,timeoutMs:Long,owns:()->Boolean,stage:String):Boolean {
        if(!owns())throw CancellationException("$stage superseded")
        if (candidates.isEmpty()) return false
        val window=Timeline.Window()
        val wake=EventChannel<Unit>(EventChannel.CONFLATED)
        val listener=object:Player.Listener {
            override fun onEvents(player:Player,events:Player.Events) {
                if(events.contains(Player.EVENT_TIMELINE_CHANGED)||events.contains(Player.EVENT_PLAYER_ERROR)||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION))wake.trySend(Unit)
            }
        }
        val registered=ArrayList<Player>(candidates.size)
        suspend fun awaitReady():Boolean {
            while(true){
                if(!owns())throw CancellationException("$stage superseded")
                candidates.forEach{it.playerError?.let{error->throw IOException("$stage could not be prepared",error)}}
                if(candidates.all { player ->
                    val timeline=player.currentTimeline
                    val index=player.currentMediaItemIndex
                    index in 0 until timeline.windowCount&&!timeline.getWindow(index,window).isPlaceholder
                })return true
                wake.receive()
            }
        }
        try {
            candidates.forEach { candidate ->
                registered.add(candidate)
                candidate.addListener(listener)
            }
            val ready=withTimeoutOrNull(timeoutMs) {
                coroutineScope {
                    // Preserve immediate Compose-owned selection invalidation;
                    // the actual media timeline does not depend on this monitor.
                    val monitor=launch(start=CoroutineStart.UNDISPATCHED) {
                        snapshotFlow { owns() }.first{!it}
                        wake.trySend(Unit)
                    }
                    try{awaitReady()}finally{monitor.cancel()}
                }
            }==true
            if(!owns())throw CancellationException("$stage superseded")
            return ready
        }finally{
            registered.forEach { runCatching { it.removeListener(listener) } }
            wake.close()
        }
    }
}
