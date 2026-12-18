package app.grandvisor

/** A worker may suppress replenishment only after the UI accepted that
 * publication. Proposed or stale windows never mutate the accepted receipt. */
internal class AcceptedTimingPreview<T>(initial: T? = null) {
    private val accepted = java.util.concurrent.atomic.AtomicReference<T?>(initial)
    fun current(): T? = accepted.get()
    fun acknowledge(value: T, acceptedByUi: Boolean) {
        if (acceptedByUi) accepted.set(value)
    }
}
