package app.grandvisor.cast.local

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/** Hardware-only applies to video. AAC on many TVs is legitimately a software audio codec. */
@OptIn(UnstableApi::class)
internal class ReceiverCodecSelector(private val upstream: MediaCodecSelector = MediaCodecSelector.DEFAULT) : MediaCodecSelector {
    override fun getDecoderInfos(mimeType: String, requiresSecureDecoder: Boolean, requiresTunnelingDecoder: Boolean): List<MediaCodecInfo> {
        val codecs = upstream.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        return if (mimeType.startsWith("video/")) codecs.filter { it.hardwareAccelerated } else codecs
    }

    /** Check advertised capability without acquiring a codec. Before the TV
     * requests a protected offer, its eventual DRM output mode is unknown. */
    fun offersVideoFormat(context: Context, format: Format, protectedOffer: Boolean, secureOutput: Boolean? = null): Boolean {
        val mime = format.sampleMimeType?.takeIf { it.startsWith("video/") } ?: return false
        if (format.drmInitData != null && !protectedOffer) return false
        val modes = if (secureOutput != null) listOf(secureOutput) else if (protectedOffer) listOf(true, false) else listOf(false)
        return modes.any { secure ->
            getDecoderInfos(mime, secure, false).any { it.isFormatSupported(context, format) }
        }
    }
}
