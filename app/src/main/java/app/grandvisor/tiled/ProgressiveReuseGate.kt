package app.grandvisor.tiled

/** Worker-confined qualification for completed progressive Rust output.
 * Cold, changed, failed and periodically sampled routes must independently
 * compare against the complete native worker. Never authorizes pre-EOF output. */
internal class ProgressiveReuseGate(private val maxDirect: Int = 7) {
    init { require(maxDirect in 1..32) }
    private var owner: Any? = null
    private var epoch = -1L
    private var directCount = 0

    fun allows(owner: Any, epoch: Long, exactInputsAndGeometry: Boolean): Boolean =
        exactInputsAndGeometry && previouslyQualified(owner, epoch) && directCount < maxDirect

    // Keep a periodically due independent comparison possible. This is not
    // permission to reuse a result or bypass the current exact-input gate.
    fun previouslyQualified(owner: Any, epoch: Long): Boolean =
        this.owner === owner && this.epoch == epoch

    fun compared(owner: Any, epoch: Long, exact: Boolean) {
        reset()
        if (exact) { this.owner = owner; this.epoch = epoch }
    }

    fun direct() {
        check(owner != null && directCount < maxDirect)
        directCount++
    }

    fun reset() { owner = null; epoch = -1L; directCount = 0 }
}

/** Completed reconstruction saves another full composition even if the last
 * input arrived in one read. That case earns no pre-EOF evidence. */
internal fun indexedDeliveryLabel(reusedIndexed: Boolean, overlap: Boolean): String = when {
    !reusedIndexed -> "COMPLETE_DOWNLOAD"
    overlap -> "INDEXED_PREFIX"
    else -> "INDEXED_COMPLETE"
}

internal fun canIndexUnpublishedParent(
    acceptedUnits: Int, rejected: Boolean, stagedPictures: Int, exactExtents: Boolean, complete: Boolean
): Boolean = acceptedUnits == 0 && !rejected && stagedPictures > 0 && exactExtents && complete
