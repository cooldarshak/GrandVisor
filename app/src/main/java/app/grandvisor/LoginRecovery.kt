package app.grandvisor

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** One retry budget per interactive or restored login, shared by all three GETs.
 * Never repeat a credential submission or override a provider access decision. */
internal class LoginRecovery(
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val report: (Stage, Int, Int?, Boolean) -> Unit = { _, _, _, _ -> },
) {
    enum class Stage { CONFIG, ENTITLEMENT, LOCATION }
    private var retries = 0

    suspend fun <T> read(stage: Stage, request: suspend () -> T): T {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            attempt++
            try {
                return request()
            } catch (failure: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                // Config and entitlement may fail concurrently. Reserve one
                // of the two shared retries before suspending for backoff.
                val slot = synchronized(this) {
                    if (retries < 2 && temporary(failure)) retries++ else null
                }
                report(stage, attempt, (failure as? F1TvHttpException)?.status, slot != null)
                if (slot == null) throw failure
                pause(if (slot == 0) 600L else 1800L)
            }
        }
    }

    companion object {
        fun temporary(failure: Exception) = when (failure) {
            is F1TvHttpException -> failure.status in listOf(408, 500, 502, 503, 504)
            is SocketTimeoutException, is ConnectException, is UnknownHostException -> true
            else -> false
        }

        fun message(failure: Exception): String = when {
            temporary(failure) -> "F1 TV couldn't verify your account in time. Retry or sign in again."
            failure is F1TvHttpException && failure.status == 429 ->
                "F1 TV is limiting requests. Please wait before trying again."
            failure is F1TvHttpException && failure.status in listOf(401, 403) ->
                "F1 TV didn't accept this session. Please sign in again."
            else -> "F1 TV couldn't verify this session. Please sign in again."
        }
    }
}
