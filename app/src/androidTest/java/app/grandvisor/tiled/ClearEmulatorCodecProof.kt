package app.grandvisor.tiled

import android.media.MediaCodecInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry

/** Clear fixture only. Never equate a virtual software decoder with a physical
 * hardware decoder. Both the host guest check and explicit test argument are required. */
internal object ClearEmulatorCodecProof {
    fun permitted(codec: MediaCodecInfo): Boolean {
        val explicitlyAllowed = InstrumentationRegistry.getArguments()
            .getString("pitwallClearEmulatorCodecProof") == "true"
        val emulator = Build.HARDWARE in setOf("ranchu", "goldfish") ||
            Build.FINGERPRINT.startsWith("generic/") || Build.FINGERPRINT.startsWith("google/sdk_gphone")
        return explicitlyAllowed && emulator && !codec.isHardwareAccelerated &&
            codec.name in setOf("c2.android.hevc.decoder", "OMX.google.hevc.decoder")
    }
}
