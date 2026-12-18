package app.grandvisor.cast.local

/** A dynamic DASH window can slide back to position zero while the archive clock keeps moving. */
internal object ReceiverTimeline {
    fun position(originMs: Long?, windowOffsetMs: Long, positionMs: Long): Long =
        if (originMs == null) positionMs else Math.addExact(originMs, Math.addExact(windowOffsetMs, positionMs))
    fun windowSeek(targetMs: Long, originMs: Long?, windowOffsetMs: Long, durationMs: Long): Long {
        val windowPosition = if (originMs == null) targetMs else Math.subtractExact(targetMs, Math.addExact(originMs, windowOffsetMs))
        return seek(windowPosition, durationMs)
    }

    fun restorePosition(remoteBaseUtcMs: Long?, remotePositionMs: Long, localWindowUtcMs: Long?): Long =
        if (remoteBaseUtcMs != null && localWindowUtcMs != null) Math.subtractExact(Math.addExact(remoteBaseUtcMs, remotePositionMs), localWindowUtcMs).coerceAtLeast(0)
        else remotePositionMs
    fun seek(targetMs: Long, durationMs: Long): Long = if (durationMs > 0) targetMs.coerceIn(0, durationMs) else targetMs.coerceAtLeast(0)
}


/** Controls for one exact, not-yet-authorized receiver LOAD. No active
 * player or credential references; a later LOAD gets a different owner. */
internal class PendingReceiverLoad(val id:String,positionMs:Long,
    var playing:Boolean,var speed:Float,var volume:Float){
    private var position=positionMs.coerceIn(0L,604_800_000L)
    data class Snapshot(val positionMs:Long,val playing:Boolean,val speed:Float,val volume:Float)
    fun seek(targetMs:Long){position=targetMs.coerceIn(0L,604_800_000L)}
    fun snapshot()=Snapshot(position,playing,speed,volume)
}
