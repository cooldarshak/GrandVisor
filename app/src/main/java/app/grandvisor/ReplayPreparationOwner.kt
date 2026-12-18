package app.grandvisor

/** Main-thread lifetime for native archive work. Capture constructs its
 * queues before a viewer can observe the installed replay. A slow previous
 * capture cannot revoke a newer owner's authority. */
internal class ReplayPreparationOwner(private val changed: (Boolean) -> Unit) {
    private var preparing: Any? = null
    private var installed = false
    private var enabled = false

    fun begin(capture: Any) {
        preparing = capture
        publish()
    }

    fun finish(capture: Any, installedNow: Boolean) {
        if (preparing !== capture) return
        preparing = null
        installed = installedNow
        publish()
    }

    fun viewer(active: Boolean) {
        installed = active
        publish()
    }

    fun close() {
        preparing = null
        viewer(false)
    }

    private fun publish() {
        val next = installed || preparing != null
        if (enabled == next) return
        enabled = next
        changed(next)
    }
}
