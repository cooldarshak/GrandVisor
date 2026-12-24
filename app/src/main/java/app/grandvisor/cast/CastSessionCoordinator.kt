package app.grandvisor.cast

/**
 * Main-owner control session identity. Preparation, connection and media load
 * are independent epochs: replacing media does not invalidate the TCP owner.
 * Late packets cannot rewind the accepted remote clock epoch or control a
 * different load. Google connection callbacks use only the SDK session's
 * identity. This coordinator does not start or release any resources.
 */
internal class CastSessionCoordinator {
    var preparation = 0L
        private set
    var connection = 0L
        private set
    var playbackId = ""
        private set
    var clockEpoch = 0L
        private set
    private var startingGoogleSession: Any? = null

    fun startGoogleSession(session: Any) { startingGoogleSession = session }
    fun isStartingGoogleSession(session: Any): Boolean = startingGoogleSession === session
    fun finishGoogleSessionStart(session: Any): Boolean {
        if (!isStartingGoogleSession(session)) return false
        cancelGoogleSessionStart()
        return true
    }
    fun cancelGoogleSessionStart() { startingGoogleSession = null }

    fun beginPreparation(): Long = ++preparation
    fun beginConnection(): Long = ++connection
    fun beginLoad(id: String) {
        require(id.isNotBlank() && id.length <= 80)
        playbackId = id
        clockEpoch = 0L
    }
    /** Used only after the paired receiver proves the candidate never took ownership. */
    fun restoreLoad(rejectedId: String, retainedId: String, retainedClockEpoch: Long): Boolean {
        if (!accepts(rejectedId) || retainedId == rejectedId || retainedId.isBlank() ||
            retainedId.length > 80 || retainedClockEpoch < 0) return false
        playbackId = retainedId
        clockEpoch = retainedClockEpoch
        return true
    }

    fun endLoad() { playbackId = ""; clockEpoch = 0L }
    fun accepts(id: String): Boolean = playbackId.isNotEmpty() && id == playbackId
    fun acceptClock(id: String?, incoming: Long): Boolean {
        if (playbackId.isEmpty() || (id != null && !accepts(id)) || incoming < clockEpoch) return false
        clockEpoch = incoming
        return true
    }
}
