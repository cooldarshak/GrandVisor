package app.grandvisor.tiled

import androidx.media3.common.ParserException
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.util.concurrent.TimeoutException

internal open class PermanentCaptureException(message: String) : IOException(message)

internal class NativeClearCompositionException(reason: String, cause: RuntimeException) :
    IOException("Clear video composition rejected by native validation ($reason)", cause)

/** An inspected master playlist declared AVC video exclusively. The source URL
 * is retained for ownership checks and is deliberately absent from the message. */
internal class AvcOnlyHlsOffer(val source: F1DashFeedCapture.Feed) :
    PermanentCaptureException("${source.label}: HLS offers no supported HEVC variant")

/** No finished replay yet; retry without weakening the CMAF/DRM contract. */
internal class ArchivePlaylistPending(message: String) : IOException(message)
internal class GrowingArchiveBackendRequired : ArchiveVodBackendRequired(
    "Selected HLS feed is live or its replay is still finalizing")

internal data class CaptureFailure(val reason: String, val retryable: Boolean) {
    companion object {
        fun from(error: Exception): CaptureFailure {
            val causes=generateSequence(error as Throwable){it.cause}.take(16).toList()
            // Wrappers from Media3 and the archive worker must not turn
            // explicit authorization/validation or cancelled requests into
            // generic retryable network IO. Keep the existing HTTP policy.
            causes.filterIsInstance<NativeClearCompositionException>().firstOrNull()?.let {
                return CaptureFailure(it.message.orEmpty(), false)
            }
            causes.filterIsInstance<PermanentCaptureException>().firstOrNull()?.let{
                return CaptureFailure(it.message.orEmpty(),false)
            }
            causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.let{
                return CaptureFailure("F1 media HTTP ${it.responseCode}",it.responseCode in setOf(408,429)||it.responseCode>=500)
            }
            if(causes.any{it is ParserException})return CaptureFailure("Invalid or unsupported media manifest",false)
            if(causes.any{it is javax.net.ssl.SSLException})return CaptureFailure("F1 media TLS validation failed",false)
            if(causes.any{it is InterruptedException||it is java.util.concurrent.CancellationException||
                    it is java.io.InterruptedIOException&&it !is java.net.SocketTimeoutException})
                return CaptureFailure("F1 media request cancelled or deferred",false)
            causes.filterIsInstance<app.grandvisor.OriginAdmissionException>().firstOrNull()?.let{
                return CaptureFailure("F1 media origin admission ${it.reason.name}",true)
            }
            causes.filterIsInstance<app.grandvisor.OriginTruncatedBodyException>().firstOrNull()?.let {
                return CaptureFailure("F1 media segment ended before its declared byte count",true)
            }
            causes.filterIsInstance<app.grandvisor.NativeMediaAdmissionException>().firstOrNull()?.let{
                return CaptureFailure("F1 media native admission declined",false)
            }
            if(causes.any{it is app.grandvisor.NativeMediaRuntimeException || it is app.grandvisor.NativeMediaRejectedException || it is app.grandvisor.NativeMediaUnknownIOException})
                return CaptureFailure("F1 media native response, runtime or unclassified I/O rejected",false)
            if(causes.any{it is app.grandvisor.NativeMediaTransportIOException})
                return CaptureFailure("F1 media confirmed native transport I/O",true)
            return when (error) {
            is ArchivePlaylistPending -> CaptureFailure(error.message.orEmpty(), true)
            // Future.get() in the per-feed archive fetch lane throws TimeoutException,
            // which is not an IOException. It is still a transient network timeout.
            is TimeoutException -> CaptureFailure("F1 media segment download timed out", true)
            is IOException -> CaptureFailure("F1 media network read failed (${error.javaClass.simpleName})", true)
            else -> CaptureFailure("Capture validation failed (${error.javaClass.simpleName})", false)
            }
        }
    }
}
