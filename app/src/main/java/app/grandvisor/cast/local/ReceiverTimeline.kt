package app.grandvisor.cast.local

/** A dynamic DASH window can slide back to position zero while the archive clock keeps moving. */
internal object ReceiverTimeline {
    fun position(originMs: Long?, windowOffsetMs: Long, positionMs: Long): Long =
        if (originMs == null) positionMs else Math.addExact(originMs, Math.addExact(windowOffsetMs, positionMs))
    fun windowSeek(targetMs: Long, originMs: Long?, windowOffsetMs: Long, durationMs: Long): Long {
        val windowPosition = if (originMs == null) targetMs else Math.subtractExact(targetMs, Math.addExact(originMs, windowOffsetMs))
        return seek(windowPosition, durationMs)
    }

    /** Handoff alignment only acknowledges positions the candidate really has available. */
    fun handoffSeek(targetMs: Long, originMs: Long?, windowOffsetMs: Long, durationMs: Long): Long? {
        val start = position(originMs, windowOffsetMs, 0)
        return Math.subtractExact(targetMs, start).takeIf { it in 0L until durationMs }
    }

    fun restorePosition(remoteBaseUtcMs: Long?, remotePositionMs: Long, localWindowUtcMs: Long?): Long =
        if (remoteBaseUtcMs != null && localWindowUtcMs != null) Math.subtractExact(Math.addExact(remoteBaseUtcMs, remotePositionMs), localWindowUtcMs).coerceAtLeast(0)
        else remotePositionMs
    fun seek(targetMs: Long, durationMs: Long): Long = if (durationMs > 0) targetMs.coerceIn(0, durationMs) else targetMs.coerceAtLeast(0)

    /** A normal-speed prepared load can already have advanced when its timeline callback arrives. */
    fun continuedPreparedPosition(expectedStartMs: Long, actualStartMs: Long, positionMs: Long, elapsedMs: Long): Boolean =
        actualStartMs == expectedStartMs && elapsedMs >= 0L && positionMs >= actualStartMs &&
            positionMs - actualStartMs <= elapsedMs + 1L
}


/** Controls for one exact, not-yet-authorized receiver LOAD. No active
 * player or credential references; a later LOAD gets a different owner. */
internal class PendingReceiverLoad(val id:String,positionMs:Long,
    playing:Boolean,speed:Float,volume:Float,val automatic:Boolean=false){
    private var position=positionMs.coerceIn(0L,604_800_000L)
    private var playCommand: Boolean? = null
    private var speedCommand: Float? = null
    private var volumeCommand: Float? = null
    // The pending load receives transport commands before the installed
    // player does. Wake only its own optional playback-position wait.
    var onCutInvalidated: (() -> Unit)? = null
    var playing = playing
        set(value) {
            field = value
            playCommand = value
            if (!value) onCutInvalidated?.invoke()
        }
    var speed = speed
        set(value) {
            field = value
            speedCommand = value
            if (value != 1f) onCutInvalidated?.invoke()
        }
    var volume = volume
        set(value) { field = value; volumeCommand = value }
    data class Snapshot(val positionMs:Long,val playing:Boolean,val speed:Float,val volume:Float)
    data class Transport(val playing: Boolean, val speed: Float, val volume: Float)
    var explicitlySought = false
        private set
    fun seek(targetMs: Long) {
        position = targetMs.coerceIn(0L, 604_800_000L)
        explicitlySought = true
        onCutInvalidated?.invoke()
    }
    fun snapshot(continuationMs: Long? = null) =
        Snapshot(if (explicitlySought) position else continuationMs ?: position, playing, speed, volume)

    /** A failed replacement keeps its own seek and LOAD defaults. Explicit
     * transport commands still apply to the player whose picture survived. */
    fun retainedTransport(previous: Transport) = Transport(
        playCommand ?: previous.playing, speedCommand ?: previous.speed, volumeCommand ?: previous.volume,
    )
}
