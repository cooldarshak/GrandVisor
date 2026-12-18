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
