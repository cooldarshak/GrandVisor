package app.grandvisor

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One finite SignalR negotiation. No callback can open a socket or touch the
 * recording generation: its caller must still own that generation after await.
 * The established WebSocket uses the original client's ping/read policy. */
internal object LiveTimingNegotiation {
    private const val MAX_RESPONSE_BYTES = 128L * 1024

    fun client(webSocketClient: OkHttpClient): OkHttpClient = webSocketClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun execute(factory: Call.Factory, request: Request): Pair<String, String?> =
        suspendCancellableCoroutine { continuation ->
            val call = factory.newCall(request)
            // Prompt cancellation releases a blocked body read independently
            // of its HTTP dispatcher thread and frees the awaiting generation.
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        val value = response.use {
                            if (!continuation.isActive) return
                            if (it.code == 401 || it.code == 403)
                                throw IOException("F1's live timing refused the login (HTTP ${it.code})")
                            if (!it.isSuccessful) throw IOException("negotiate HTTP ${it.code}")
                            val body = it.body ?: throw IOException("Missing negotiate response")
                            if (body.contentLength() > MAX_RESPONSE_BYTES)
                                throw IOException("Live timing negotiate response exceeds its size limit")
                            val source = body.source()
                            // Cap decoded bytes even when length is absent or
                            // transparent gzip expands a small wire body.
                            if (source.request(MAX_RESPONSE_BYTES + 1))
                                throw IOException("Live timing negotiate response exceeds its size limit")
                            val json = JSONObject(source.readUtf8())
                            val id = json.optString("connectionToken").ifEmpty { json.optString("connectionId") }
                            if (id.isEmpty()) throw IOException("no connection token")
                            val cookies = it.headers("Set-Cookie").joinToString("; ") { cookie ->
                                cookie.substringBefore(';')
                            }.ifEmpty { null }
                            id to cookies
                        }
                        Result.success(value)
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    continuation.resumeWith(result)
                }
            })
        }
}
