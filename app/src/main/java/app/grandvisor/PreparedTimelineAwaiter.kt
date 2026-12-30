package app.grandvisor

import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel as EventChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Wait for actual Media3 timeline events, not synchronous player creation or
 * codec/UI readiness. Media events wake a conflated channel directly, without
 * relying on Compose snapshot application or a display frame. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object PreparedTimelineAwaiter {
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
