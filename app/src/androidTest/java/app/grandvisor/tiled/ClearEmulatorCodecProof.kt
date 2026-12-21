package app.grandvisor.tiled

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry

/** Clear fixture only. Never equate a virtual software decoder with a physical
 * hardware decoder. Both the host guest check and explicit test argument are required. */
internal object ClearEmulatorCodecProof {
    fun permitted(codec: MediaCodecInfo): Boolean = enabled() && !codec.isHardwareAccelerated &&
        codec.name in setOf("c2.android.hevc.decoder", "OMX.google.hevc.decoder")

    // Use the Android guest's decoder for controlled AVC cancellation and
    // readback. The emulator host's decoder can share failing color buffers.
    fun avcDecoder(): String? {
        if (!enabled()) return null
        return requireNotNull(MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isSoftwareOnly && !info.isHardwareAccelerated && !info.isAlias && !info.isEncoder &&
                info.name in setOf("c2.android.avc.decoder", "OMX.google.h264.decoder") &&
                info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
        }) { "No in-guest software AVC decoder is available for the emulator fixture" }.name
    }

    private fun enabled(): Boolean {
        val explicitlyAllowed = InstrumentationRegistry.getArguments()
            .getString("pitwallClearEmulatorCodecProof") == "true"
        val emulator = Build.HARDWARE in setOf("ranchu", "goldfish") ||
            Build.FINGERPRINT.startsWith("generic/") || Build.FINGERPRINT.startsWith("google/sdk_gphone")
        return explicitlyAllowed && emulator
    }
}
