package app.grandvisor

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDrm
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject

/** Device families are independent test identities, not a promotion policy.
 * Advertised capabilities do not prove the GPU/decoder/secure output route. */
internal object A3DeviceQualification {
    fun requiresG09Workaround(manufacturer: String, device: String, sdk: Int) =
        sdk == 31 && manufacturer.equals("TCL", true) && device.equals("G09", true)

    fun family(tv:Boolean,manufacturer:String,device:String,sdk:Int):String = when {
        tv && requiresG09Workaround(manufacturer, device, sdk) -> "TCL_G09_API31_TV"
        !tv && manufacturer.equals("Samsung",true) -> "SAMSUNG_PHONE_FAMILY"
        tv -> "OTHER_TV"
        else -> "OTHER_PHONE"
    }
    /** Capability queries only: no codec instance, DRM session, license,
     * protected surface or playback request is created by diagnostics. */
    private fun videoDecoderCapabilities(): Any = runCatching {
        val rows=JSONArray()
        val codecs=MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        check(codecs.size<=256)
        for (codec in codecs) {
            if (codec.isEncoder || codec.isAlias) continue
            for (mime in codec.supportedTypes) {
                if (!mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC,true) &&
                    !mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC,true)) continue
                val capability=runCatching {
                    val caps=codec.getCapabilitiesForType(mime)
                    val video=caps.videoCapabilities
                    JSONObject().put("securePlaybackAdvertised",caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback))
                        .put("securePlaybackRequired",caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback))
                        .put("maxInstancesAdvertised",caps.maxSupportedInstances)
                        .put("maxWidthAdvertised",video?.supportedWidths?.upper?:JSONObject.NULL)
                        .put("maxHeightAdvertised",video?.supportedHeights?.upper?:JSONObject.NULL)
                }.getOrNull()
                rows.put(JSONObject().put("name",codec.name).put("mime",mime)
                    .put("hardwareAccelerated",codec.isHardwareAccelerated)
                    .put("capabilities",capability?:JSONObject.NULL))
            }
        }
        rows
    }.getOrNull()?:JSONObject.NULL

    fun snapshot(context:Context,tv:Boolean):JSONObject {
        val manager=context.getSystemService(ActivityManager::class.java)
        val info=runCatching{ActivityManager.MemoryInfo().also{manager?.getMemoryInfo(it)}}.getOrNull()
        val advertisedGles=runCatching{manager?.deviceConfigurationInfo?.reqGlEsVersion?.takeIf{it>0}}.getOrNull()
        return JSONObject().put("family",family(tv,Build.MANUFACTURER,Build.DEVICE,Build.VERSION.SDK_INT))
            .put("fingerprint",Build.FINGERPRINT).put("model",Build.MODEL).put("hardware",Build.HARDWARE)
            .put("sdk",Build.VERSION.SDK_INT).put("supportedAbis",JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("advertisedGlesVersion",advertisedGles?:JSONObject.NULL)
            .put("process64Bit",android.os.Process.is64Bit())
            .put("sharedRawSurfaceApiEligible",Build.VERSION.SDK_INT>=34)
            .put("videoDecoderCapabilities",videoDecoderCapabilities())
            .put("widevineSchemeAdvertised",runCatching{
                MediaDrm.isCryptoSchemeSupported(java.util.UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"))
            }.getOrNull()?:JSONObject.NULL)
            .put("capabilityScope","ADVERTISED_ONLY_NO_CODEC_OR_DRM_SESSION_NO_SECURE_OUTPUT_CLAIM")
            .put("lowRam",manager?.isLowRamDevice?:JSONObject.NULL)
            .put("totalMemoryBytes",info?.totalMem?.takeIf{it>0}?:JSONObject.NULL)
            .put("availableMemoryBytes",info?.availMem?.takeIf{it>0}?:JSONObject.NULL)
            .put("appMemoryClassMiB",manager?.memoryClass?:JSONObject.NULL)
            .put("physicalQualification","PENDING").put("policy","EXISTING_DEVICE_PROFILE_NO_PROMOTION")
    }
}
