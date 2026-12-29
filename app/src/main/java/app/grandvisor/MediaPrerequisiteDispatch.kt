package app.grandvisor

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Media3 enqueues opens, so five pending headers can block the next metadata
 * GET even on a multiplexed connection. Admit one extra such open across the
 * entire scoped pool. The app's worker, origin and body limits still apply.
 * Never divert a video body, license, probe or speculative request.
 */
internal class MediaPrerequisiteDispatch(private val ordinary: OkHttpClient) {
    private val extra by lazy {
        val slot = okhttp3.Dispatcher(ordinary.dispatcher.executorService).apply {
            maxRequests = 1
            maxRequestsPerHost = 1
        }
        ordinary.newBuilder().dispatcher(slot).build()
    }

    fun select(request: Request, multiplexed: (Call) -> Boolean): OkHttpClient {
        val dispatcher = ordinary.dispatcher
        if (request.method != "GET" || request.body != null || !request.url.isHttps ||
            dispatcher.runningCallsCount() < dispatcher.maxRequestsPerHost) return ordinary
        var sameOrigin = 0
        var h2 = false
        for (call in dispatcher.runningCalls()) {
            val url = call.request().url
            if (!url.isHttps || url.host != request.url.host || url.port != request.url.port) continue
            sameOrigin++
            if (multiplexed(call)) h2 = true
        }
        if (!h2 || sameOrigin < dispatcher.maxRequestsPerHost) return ordinary
        val slot = extra
        if (slot.dispatcher.runningCallsCount() != 0 || slot.dispatcher.queuedCallsCount() != 0) return ordinary
        return slot
    }
}
