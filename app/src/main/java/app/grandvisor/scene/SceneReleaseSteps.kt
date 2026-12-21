package app.grandvisor.scene

/** Keep the GL queue open until its decoder listeners and workers are retired.
 * A surface replacement uses the same thread for the next output. */
internal fun postSceneRetirement(
    terminal: Boolean,
    post: (Runnable) -> Boolean,
    destroy: () -> Unit,
    quit: () -> Unit,
): Boolean {
    val queued = post(Runnable {
        try {
            destroy()
        } finally {
            if (terminal) quit()
        }
    })
    if (!queued && terminal) quit()
    return queued
}

/** Independent platform retirement steps on the resource's owning looper.
 * A failing vendor release must not skip later independent owners. */
internal class SceneReleaseSteps(private val onFailure: (String, Exception) -> Unit) {
    // Optional clear, debug-only owner proof. Runs after the real platform
    // release, so a simulated uncertain result cannot intentionally leak it.
    internal var afterReleaseForProof: ((String) -> Unit)? = null
    var failedCount: Int = 0
        private set
    fun run(name: String, release: () -> Unit) {
        try {
            release()
            afterReleaseForProof?.invoke(name)
        } catch (error: Exception) {
            failedCount++
            onFailure(name, error)
        }
    }
}
