package app.grandvisor

/** Single-render-thread ADPF lifecycle. Platform failures permanently disable
 * this optional candidate on that owner; there is no re-open after retirement.
 * No platform handles or thread IDs are retained by a process registry. */
internal class HudHintSession(private val enabled: Boolean,
    private val threadId: () -> Long, private val open: () -> Session?,
    private val reportFailure: (RuntimeException) -> Unit = {}) : AutoCloseable {
    interface Session : AutoCloseable {
        fun report(workNs: Long)
        override fun close()
    }

    private var owner: Long? = null
    private var attempted = false
    private var retired = false
    private var session: Session? = null
    private var retirementFailure: RuntimeException? = null
    val active get() = session != null && !retired

    fun report(workNs: Long) {
        if (!enabled || retired || workNs <= 0L) return
        val current = threadId()
        val previous = owner
        check(previous == null || previous == current) { "HUD hint called off render owner" }
        owner = current
        if (!attempted) {
            attempted = true
            try { session = open() }
            catch (failure: RuntimeException) { reportFailure(failure); retired = true }
        }
        val active = session ?: return
        try { active.report(workNs) }
        catch (failure: RuntimeException) {
            try { close() } finally { reportFailure(failure) }
        }
    }

    override fun close() {
        retirementFailure?.let { throw IllegalStateException("ADPF retirement unverified",it) }
        if (retired) return
        check(owner == null || owner == threadId()) { "HUD hint retired off render owner" }
        retired = true
        val old = session
        session = null
        try { old?.close() }
        catch (failure: RuntimeException) {
            retirementFailure=failure
            session=old // Retain the unverified platform handle with this owner.
            reportFailure(failure)
            throw failure
        }
    }
}
