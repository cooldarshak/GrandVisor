package app.grandvisor

internal enum class CameraLevel(val title: String) {
    OFF("Programme only"), METADATA("Camera information"), COMPRESSED("Buffered video"), MOVING("Moving cameras")
}

/** Only optional work consults this gate. Clock is monotonic elapsed time. */
internal class CameraRecovery {
    var level = CameraLevel.OFF
        private set
    var reason = "STARTUP"
        private set
    private var next = 0L
    private var healthySince: Long? = null
    private var previous: Long? = null

    // A late key event sheds speculative work. An already requested
    // transfer remains useful only while every playback guard still holds.
    fun retainRequested(pressure:String?,reserve:Long,healthy:Boolean,heat:Int) =
        healthy && reserve>=4_000L && heat in 0..2 && (pressure==null || pressure=="INPUT")

    fun canReadRequestedMetadata() = healthySince != null && when (reason) {
        "STABLE", "CAPACITY", "PRESENTATION", "CLOCK", "BUFFERING" -> true
        else -> false
    }

    fun withdraw(now: Long, why: String) {
        level = CameraLevel.OFF
        reason = why
        next = now + PickerPredecode.HOLD_MS
        healthySince = null
        previous = null
    }

    fun sample(now: Long, pressure: String?, ceiling: CameraLevel): CameraLevel {
        if (pressure != null) {
            withdraw(now,pressure)
            return level
        }
        if (level > ceiling) {
            level = ceiling
            reason = "CAPACITY"
            next = now + PickerPredecode.HOLD_MS
            healthySince = null
        }
        if (previous?.let { now-it !in 0..1_500L } == true) healthySince = null
        previous = now
        val start = healthySince ?: now.also { healthySince = it }
        if (now >= next && level < ceiling && now-start >= 1_000L) {
            level = CameraLevel.entries[level.ordinal+1]
            reason = "STABLE"
            healthySince = now
        }
        return level
    }
}
