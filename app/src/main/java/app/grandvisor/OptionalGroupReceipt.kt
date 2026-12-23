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
    @Synchronized fun retiredWithoutPromotion(): Boolean = sealed && retired && !promoted
    fun expectedRetired(outcome: String): Boolean =
        cancellationOutcome(outcome) && retiredWithoutPromotion()

    companion object {
        fun cancellationOutcome(outcome: String): Boolean =
            outcome == "CANCELLED_CALL" || outcome == "CANCELLED_TASK" || outcome == "INTERRUPTED_IO"
    }
}
