package app.grandvisor

/** Only a real attached controller can establish a non-secure window.
 * A failed query is conservative, never a clear-presentation permission.
 * Dropping the reference before querying prevents a detached Activity leak. */
internal class ControllerSecurityOwner {
    private var provider: (() -> Boolean)? = null
    private var lastSecure = true

    private fun query(callback: () -> Boolean): Boolean =
        try { callback() } catch (_: Exception) { true }

    fun attach(callback: () -> Boolean) {
        provider=callback
        lastSecure=query(callback)
    }

    fun detach() {
        val previous=provider
        provider=null
        if(previous!=null)lastSecure=query(previous)
    }

    fun secure(): Boolean = provider?.let(::query) ?: lastSecure
}
