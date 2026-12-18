package app.grandvisor

/** Exact optional group owner. Reporting can use it only after single-flight
 * removal seals it against late joiners. It never retains network resources. */
internal class OptionalGroupReceipt {
    private var promoted = false
    private var retired = false
    private var sealed = false
    @Synchronized fun promote() { if (!sealed) promoted = true }
    @Synchronized fun retire() { retired = true }
    @Synchronized fun seal() { sealed = true }
    @Synchronized fun isRetired(): Boolean = retired
    @Synchronized fun isPromoted(): Boolean = promoted
    @Synchronized fun expectedRetired(outcome: String): Boolean =
        sealed && retired && !promoted && outcome in setOf("CANCELLED_CALL", "CANCELLED_TASK", "INTERRUPTED_IO")
}
