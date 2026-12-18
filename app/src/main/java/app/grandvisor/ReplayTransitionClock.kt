package app.grandvisor

/** UI-owner clock for the same verified replay time axis across player rebuilds. */
internal class ReplayTransitionClock {
    private var identity: String? = null
    private var observedBase: Long? = null

    fun reset() {
        identity = null
        observedBase = null
    }

    fun resolve(key: String?, actualBase: Long?): Long? {
        if (key == null) {
            reset()
            return null
        }
        if (identity != key) {
            reset()
            identity = key
        }
        if (actualBase != null && actualBase > 0L) observedBase = actualBase
        return observedBase
    }
}
