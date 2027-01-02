package app.grandvisor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import androidx.media3.common.Player

/** A tower alone already samples less frequently than the shared metadata clock. */
internal fun shouldShareTvReplayHudClock(mapVisible: Boolean, towerVisible: Boolean, badgesVisible: Boolean): Boolean =
    if (mapVisible) towerVisible || badgesVisible else towerVisible && badgesVisible

/** Main-looper-only conflated demand. A paused renderer may still draw
 * independent effects but must not repeatedly read the player clock. */
internal class PausedHudSampleDemand {
    private var pending=true
    fun request(){pending=true}
    fun consume():Boolean {
        if(!pending)return false
        pending=false
        return true
    }
}

/** One player sample per scheduled HUD tick. Epoch discontinuities publish
 * motion and metadata together even at an identical UTC; no second player
 * read or independently drifting metadata timer. */
internal class HudMediaClock(initial: Long, val metadata: MutableLongState, val epoch: MutableLongState) {
    var current = initial
        private set
    private val drawState = mutableLongStateOf(initial)
    private var drawReaders = 0
    val hasDrawReader get() = drawReaders > 0
    val motion: State<Long> get() = drawState

    fun addDrawReader() {
        if (drawReaders++ == 0) drawState.longValue = current
    }
    fun removeDrawReader() { check(drawReaders > 0); drawReaders-- }
    fun publish(now: Long) {
        current = now
        if (hasDrawReader) drawState.longValue = now
    }

    var paused = false
        private set
    // Typically only the map and tower are parked. Retain their tiny
    // buffers, never callback references after delivery.
    private var parked = ArrayList<() -> Unit>(2)
    private var spare: ArrayList<() -> Unit>? = ArrayList(2)
    fun park(wake: () -> Unit) { if (wake !in parked) parked.add(wake) }
    fun unpark(wake: () -> Unit) { parked.remove(wake) }
    fun signalDemand() {
        sampledEpoch=Long.MIN_VALUE
        if (parked.isEmpty()) return
        val ready = parked
        parked = spare ?: ArrayList(2)
        spare = null
        try {
            for (index in ready.indices) ready[index]()
        } finally {
            ready.clear()
            spare = ready
        }
    }
    fun setPlaybackPaused(value: Boolean) {
        if (paused != value) { paused = value; signalDemand() }
    }
    var tick: ((Long) -> Long)? = null
        set(value) {
            if(field!==value) sampledEpoch=Long.MIN_VALUE
            field=value
        }
    private var producerDelayMs=0L
    fun producerRearm(frame:Long, independent:Boolean):Long =
        if (independent || paused || frame!=producerFrame || sampledEpoch==Long.MIN_VALUE ||
            sampledEpoch!=epoch.longValue) 0L else producerDelayMs

    var producerFrame = Long.MIN_VALUE
    private var sampledEpoch=Long.MIN_VALUE
    fun beforeProducer(frame: Long): Long {
        // Tower and map can run in one vsync. Preserve paused event delivery
        // and invalidate on clock replacement, seek or explicit wake.
        if (!paused && frame==producerFrame && sampledEpoch!=Long.MIN_VALUE && sampledEpoch==epoch.longValue) return current
        producerFrame = frame
        val active=tick
        // Shared by tower and map, never a gate on a dirty structural change.
        producerDelayMs=(active?.invoke(frame) ?: 0L).coerceIn(0L,48L)
        if(active!=null && active===tick) sampledEpoch=epoch.longValue
        return current
    }
}
internal val LocalHudMediaClock=compositionLocalOf<HudMediaClock?>{null}

/** The draw snapshot only publishes while an actual Canvas, baked recorder or
 * combined surface needs its observable clock. The imperative GLES host reads current. */
@Composable
internal fun HudDrawSubscription(clock: HudMediaClock?, enabled: Boolean) {
    if (clock != null && enabled) DisposableEffect(clock) {
        clock.addDrawReader()
        onDispose { clock.removeDrawReader() }
    }
}

internal fun hudMediaSampleDue(frameNs:Long,priorNs:Long,motionRequired:Boolean,epochChanged:Boolean,
                               motionIntervalNs: Long = OVERLAY_DRAW_INTERVAL_NS):Boolean =
    epochChanged || if(motionRequired) isOverlayDrawFrameDue(frameNs,priorNs,motionIntervalNs)
    else isOverlayDrawFrameDue(frameNs,priorNs,MAP_RENDER_INTERVAL_MS*1_000_000L)

// A stationary position cannot generate motion. Continue checking epochs
// at every producer tick, without repeatedly querying Media3 for the same time.
// Metadata is produced at 10 Hz. Wake one display interval before the
// next deadline instead of dispatching two or three discarded clock reads.
// A new epoch or motion subscription restarts the effect immediately.
internal fun hudMetadataRearmMs(priorFrameNs: Long, nowNs: Long): Long {
    if (priorFrameNs == Long.MIN_VALUE || nowNs < priorFrameNs) return 0L
    val remaining = MAP_RENDER_INTERVAL_MS * 1_000_000L - (nowNs - priorFrameNs)
    if (remaining <= 0L) return 0L
    return ((remaining - 16_666_667L) / 1_000_000L).coerceAtLeast(0L)
}

internal fun stationaryHudDue(frame:Long, prior:Long, stationary:Int, epochChanged:Boolean) =
    epochChanged || stationary < 4 || isOverlayDrawFrameDue(frame,prior,48_000_000L)

internal fun hudMetadataDue(eventDriven:Boolean,motionRequired:Boolean,discontinuity:Boolean,
                            frame:Long,previous:Long,changed:Boolean,stationary:Int):Boolean =
    eventDriven||!motionRequired||discontinuity||previous==Long.MIN_VALUE||
        frame-previous>=MAP_RENDER_INTERVAL_MS*1_000_000L||(!changed&&stationary==0)

@Composable
internal fun rememberHudMediaClock(app:AppState, coordinated:Boolean=OverlayAtlasExperiment.coordinated,
                                   motionRequired:Boolean=true):HudMediaClock? {
    if(!coordinated)return null
    val timing=app.timing?:return null
    val owner=timingOverlayKey(app.timingOverlayOwner,timing,timing.radioBase,timing.live,timing.startUtcMs)
    val clock=remember(owner){
        val now=app.mapTimeMs()?:0L
        HudMediaClock(now,mutableLongStateOf(now),mutableLongStateOf(app.hudClockEpoch))
    }
    val probe=remember(owner){OverlayPerformanceProbe("shared-hud-media-clock")}
    val player=app.hudLocalClockPlayer
    // Remote/uncertain clocks retain the existing bounded fallback. Only a
    // paused local player with exact event callbacks can become event-driven.
    val localPaused=!app.playing&&player!=null&&runCatching{!player.playWhenReady}.getOrDefault(false)&&
        !app.castingActive&&!app.castPlaybackHandedOff
    val motionInterval = localMapMotionIntervalNs(app)
    val pacePhoneMap = motionRequired && !app.isTv && app.towerOpen && !app.castingActive &&
        !app.castPlaybackHandedOff && app.bakedCastSession == null && !app.externalDisplayActive
    val tvPacing = app.tvHudPacing.takeIf { app.isTv && !app.castingActive && !app.castPlaybackHandedOff &&
        app.bakedCastSession == null && !app.externalDisplayActive && LocalPlanJScene.current?.vector == null }
    LaunchedEffect(owner,app.playing,app.playbackSpeed,app.mapOffsetMs,motionRequired,app.hudClockEpoch,
        motionInterval,tvPacing,pacePhoneMap,player,localPaused,timing.takeIf{localPaused}) {
        clock.setPlaybackPaused(!app.playing)
        clock.signalDemand()
        var previous=Long.MIN_VALUE
        var metaFrame=Long.MIN_VALUE
        var stationary=0
        var eventDriven=localPaused
        val pausedDemand=PausedHudSampleDemand()
        val wake=Channel<Unit>(Channel.CONFLATED)
        val listener=if(localPaused)object:Player.Listener {
            override fun onEvents(player:Player,events:Player.Events) {
                if(events.contains(Player.EVENT_TIMELINE_CHANGED)||
                    events.contains(Player.EVENT_POSITION_DISCONTINUITY)||
                    events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)||
                    events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)||
                    events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) {
                    pausedDemand.request()
                    wake.trySend(Unit)
                }
            }
        }else null
        val sample: (Long) -> Long = sample@{ frame ->
            if(eventDriven&&(app.hudLocalClockPlayer!==player||!pausedDemand.consume()))return@sample 0L
            val currentEpoch=app.hudClockEpoch
            val changedEpoch=currentEpoch!=clock.epoch.longValue
            // A tower/driver metadata consumer does not need an
            // animation-rate player read. Keep seek epoch checks bounded
            // and immediately re-arm at motion cadence when a map mounts.
            if (!eventDriven && motionRequired && !stationaryHudDue(frame,previous,stationary,changedEpoch))
                return@sample 16L
            val tickNs = if (tvPacing != null && !eventDriven) System.nanoTime() else frame
            if (tvPacing != null && !eventDriven && app.hudVideoPressure(tickNs)) tvPacing.videoLate(tickNs)
            tvPacing?.observe(frame, tickNs)
            // Under codec pressure leave alternate frames for the programme.
            // Tower metadata and seek epochs retain their own deadlines.
            val effectiveInterval = if (pacePhoneMap && !eventDriven && app.hudVideoPressure(frame))
                maxOf(motionInterval, 32_000_000L)
            else tvPacing?.markerNs(motionInterval, tickNs) ?: motionInterval
            if(eventDriven||hudMediaSampleDue(frame,previous,motionRequired,changedEpoch,effectiveInterval)){
                val sampled=probe.wantsSample()
                val started=if(sampled)System.nanoTime()else 0L
                val now=app.mapTimeMs()?:0L
                val old=clock.current
                val changed=now!=old||changedEpoch
                val discontinuity=changedEpoch||now<old||kotlin.math.abs(now-old)>1_000L
                // A paused media event may be the only sample after a tiny
                // seek. Do not leave tower/badge metadata at the old time.
                val metadataDue = hudMetadataDue(eventDriven,motionRequired,discontinuity,frame,metaFrame,changed,stationary)
                // A stationary clock still samples for seek/resume, but
                // does not allocate a mutable Compose snapshot if all its
                // published fields are already current.
                if (changedEpoch || metadataDue && clock.metadata.longValue != now ||
                    changed && clock.hasDrawReader) {
                    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                        clock.publish(now)
                        clock.epoch.longValue = currentEpoch
                        if (metadataDue) clock.metadata.longValue = now
                    }
                } else if (changed) clock.publish(now)
                if (changed) clock.signalDemand()
                if (metadataDue) metaFrame = frame
                stationary=if(changed)0 else (stationary+1).coerceAtMost(4)
                previous=frame
                if(sampled)probe.record(System.nanoTime()-started,1,if(changed)1 else 0)
                if(!motionRequired) hudMetadataRearmMs(previous, System.nanoTime())
                else if(stationary>=4)48L
                else markerRearmMs(frame,System.nanoTime(),effectiveInterval)
            }else if(!motionRequired) {
                hudMetadataRearmMs(previous, System.nanoTime())
            }else if (effectiveInterval>OVERLAY_DRAW_INTERVAL_NS)
                markerRearmMs(previous,System.nanoTime(),effectiveInterval) else 0L
        }
        clock.tick = sample
        try {
            if(listener!=null&&runCatching{player?.addListener(listener)}.isFailure)eventDriven=false
            if(eventDriven) {
                while(true) {
                    withFrameNanos{frame->sample(frame)}
                    wake.receive()
                }
            }
            while (true) {
                val rearm = withFrameNanos { frame ->
                    // A visible renderer fetches the clock immediately before building
                    // its frame. Keep a bounded fallback for detach/visibility changes.
                    if (!clock.hasDrawReader && clock.producerFrame != Long.MIN_VALUE &&
                        frame - clock.producerFrame in 0L..48_000_000L) {
                        if (motionRequired) 32L else hudMetadataRearmMs(previous, System.nanoTime())
                    } else {
                        val normal = sample(frame)
                        if (app.isTv && !app.castingActive && !app.castPlaybackHandedOff)
                            tvOverlayYieldMs(true,frame,System.nanoTime(),normal) else normal
                    }
                }
                if (rearm > 0L) delay(rearm)
            }
        } finally {
            if(listener!=null)runCatching{player?.removeListener(listener)}
            wake.close()
            if (clock.tick === sample) {
                clock.tick = null
                clock.producerFrame = Long.MIN_VALUE
            }
        }
    }
    return clock
}
