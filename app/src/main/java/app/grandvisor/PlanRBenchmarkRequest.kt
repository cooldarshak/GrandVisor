package app.grandvisor

import android.content.Context
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Normal playback observes only this small gate. A diagnostic action supplies the executor. */
internal object PlanRBenchmarkRequest {
    var profile by mutableStateOf(PlanRProductionProfile.STANDARD)
    var running by mutableStateOf(false)
    var overlayComparisonSpeed: Float? = null
    var replayComparison = false
    val automaticProfileComparison get() = running && replayComparison
    var request by mutableLongStateOf(0L)
        private set
    private var executor: (suspend (AppState, View) -> Unit)? = null
    var prepare: (suspend (Context) -> Unit)? = null
    fun launch(action: suspend (AppState, View) -> Unit) {
        executor = action
        request++
    }
    // Main-thread only. A late viewer must never consume an expired request.
    fun expire(id: Long): Boolean {
        if (id != request || executor == null) return false
        executor = null
        return true
    }
    suspend fun executeIfRequested(app: AppState, view: View) {
        val action = executor ?: return
        executor = null
        action(app, view)
    }
}
