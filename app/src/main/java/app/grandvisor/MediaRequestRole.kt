package app.grandvisor

/** Role is captured synchronously at the real open; it makes no claim about
 * later cancellation or owner retirement. Nested opens restore their caller. */
internal object MediaRequestRole {
    private data class Context(val role: PlanVRequestRole, val receipt: OptionalGroupReceipt?, val requestId:Long?)
    private val role = ThreadLocal<Context>()
    private val prerequisite = ThreadLocal<Boolean>()
    fun prerequisiteOpen(): Boolean = prerequisite.get() == true

    // Set only by the synchronous manifest / initialization reader. Never
    // infer request purpose from a URL or retain a URI in the dispatch policy.
    fun <T> withPrerequisite(read: () -> T): T {
        if (prerequisiteOpen()) return read()
        prerequisite.set(true)
        try { return read() } finally { prerequisite.remove() }
    }

    fun current(): PlanVRequestRole = role.get()?.role ?: PlanVRequestRole.UNCLASSIFIED
    fun receipt(): OptionalGroupReceipt? = role.get()?.receipt
    fun requestId():Long?=role.get()?.requestId
    fun <T> withRole(value: PlanVRequestRole, receipt: OptionalGroupReceipt? = null, requestId:Long?=null, open: () -> T): T {
        val prior = role.get()
        role.set(Context(value, receipt,requestId))
        try { return open() } finally {
            if (prior == null) role.remove() else role.set(prior)
        }
    }
}
