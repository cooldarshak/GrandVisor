package app.grandvisor.cast.local

import android.content.Context
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo

/** Capacity observed at actual Media3 codec creation on a bound receiver surface. */
@OptIn(UnstableApi::class)
internal class ReceiverCodecEnvelope private constructor(
    private val info: MediaCodecInfo,
    private val width: Int,
    private val height: Int,
) {
    fun supports(context: Context, decoderName: String?, secureOutput: Boolean, current: Format, candidate: Format,
                 codedWidth: Int, codedHeight: Int, speed: Float, continuous: Boolean = false): Boolean {
        val rate = candidate.frameRate.toDouble() * speed
        if (info.name != decoderName || info.secure != secureOutput || !rate.isFinite() || rate <= 0.0 ||
            codedWidth !in 1..width || codedHeight !in 1..height) return false
        return runCatching {
            info.isFormatSupported(context, candidate) && info.isVideoSizeAndRateSupportedV21(codedWidth, codedHeight, rate) &&
                acceptsReuse(info.canReuseCodec(current, candidate).result, continuous)
        }.getOrDefault(false)
    }

    companion object {
        fun acceptsReuse(result: Int, continuous: Boolean): Boolean = when (result) {
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION,
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION -> true
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH -> !continuous
            else -> false
        }

        fun configured(configuration: MediaCodecAdapter.Configuration): ReceiverCodecEnvelope? {
            val info = configuration.codecInfo
            if (!info.hardwareAccelerated || !info.adaptive || configuration.surface == null ||
                info.name.startsWith("OMX.amlogic.hevc.", ignoreCase = true)) return null
            val format = configuration.mediaFormat
            val width = runCatching { format.getInteger(MediaFormat.KEY_MAX_WIDTH) }.getOrDefault(0)
            val height = runCatching { format.getInteger(MediaFormat.KEY_MAX_HEIGHT) }.getOrDefault(0)
            return if (width > 0 && height > 0) ReceiverCodecEnvelope(info, width, height) else null
        }
    }
}
