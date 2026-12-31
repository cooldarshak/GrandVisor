package app.grandvisor

/** Main-looper binding independent of the opt-in diagnostics trace. Never
 * grants playback permission. A missing binding only withholds attribution. */
internal class CameraPublication(
    val request: CameraDecision.Request,
    channels: List<Channel>,
    receiver: Any?,
) {
    private val ordered = channels.toList()
    private val owner = receiver?.let { java.lang.ref.WeakReference(it) }
    private var revision = -1L
    private var sentNs = -1L
    private var loadId = ""
    private var pending = false
    private var complete = false

    fun matches(content: Long, epoch: Long, selected: List<Channel>, receiver: Any?): Boolean =
        request.current() && request.content == content && request.epoch == epoch &&
            (if (owner == null) receiver == null else receiver != null && owner.get() === receiver) &&
            ordered == selected && selected.isNotEmpty() && selected.distinct().size == selected.size

    fun needsDispatch() = !complete && !pending && request.current()

    fun cancelDispatch(load: String, version: Long) {
        if (complete || !pending || revision != version || load != loadId) return
        if (request.withdrawRevision(version, remote = true)) pending = false
    }

    /** The retained-layout grace has already elapsed. A receipt probe for
     * this intent must not start another wait for the same layout. */
    fun expireDispatch(load: String, version: Long) {
        if (complete || revision != version || load != loadId) return
        if (request.retireRevision(version, remote = true)) complete = true
    }

    fun dispatch(load: String, version: Long, nowNs: Long): Boolean {
        if (complete || !request.current() || load.isBlank() || version <= revision || nowNs < request.signal) return false
        if (pending && load != loadId) return false
        if (!request.stageRevision(version, remote=true, stagedAt=nowNs)) return false
        revision = version
        loadId = load
        sentNs = nowNs
        pending = true
        return true
    }

    /** Only call after the receiver gate verified the load, source rectangles
     * and both advancing media timestamps. Elapsed time includes retries and
     * return transport. Never treat it as a local presentation clock. */
    fun receive(load: String, version: Long, nowNs: Long): Long? {
        if (complete || !pending || !request.current() || load != loadId ||
            version != revision || nowNs <= sentNs) return null
        if (!request.finishRevision(version, remote=true, observedNs=nowNs)) return null
        complete = true
        return nowNs - request.signal
    }
}
