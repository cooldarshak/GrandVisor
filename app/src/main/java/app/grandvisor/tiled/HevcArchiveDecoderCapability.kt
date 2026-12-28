package app.grandvisor.tiled

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/** Bounded clear-HEVC size/rate preflight using the same hardware requirement as
 * FeedPlayer.requireArchiveHardwareSupport. This never decodes content or alters DRM. */
internal object HevcArchiveDecoderCapability {
    // Platform inventory is immutable for the lifetime of a generation. Limit
    // reuse in time and discard it on any query failure or runtime rejection.
    private val inventory = CodecInventoryCache<MediaCodecInfo>(60_000L)
    private val observedOutputs = ObservedCodecWitnessCache()
    private fun codecs(): List<MediaCodecInfo> = inventory.get(
        android.os.Build.FINGERPRINT ?: "", android.os.SystemClock.elapsedRealtime()
    ) { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.toList() }

    internal fun invalidateAfterRuntimeRejection() { inventory.invalidate(); observedOutputs.invalidate() }
    internal fun recordActualOutput(key: ObservedCodecKey) = observedOutputs.recordActualOutput(key)
    internal fun hasObservedOutput(key: ObservedCodecKey) = observedOutputs.contains(key)

    /** Match the actual baseline-selected codec, never merely ANY hardware
     * decoder. Restrict this opt-in trial to Main/Main10 4:2:0 and exact
     * advertised size/rate/profile/level; unknown capability is rejected. */
    fun supportsExactClearAtlas(name: String, width: Int, height: Int, fps: Double,
                                sps: HevcParameterSets.SpsMetadata): Boolean {
        if (name.isBlank() || width !in 1..4096 || height !in 1..HevcArchiveAtlasPlan.MAX_CODED_HEIGHT ||
            !fps.isFinite() || fps !in 1.0..120.0 || sps.chromaFormatIdc != 1 ||
            sps.separateColourPlane || sps.bitDepthLuma != sps.bitDepthChroma) return false
        val ptl = sps.profileTierLevel
        if (ptl.profileSpace != 0) return false
        val profile = when {
            ptl.profileIdc == 1 && sps.bitDepthLuma == 8 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            ptl.profileIdc == 2 && sps.bitDepthLuma in 8..10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
            else -> return false
        }
        val level = platformLevel(ptl.levelIdc, ptl.tierFlag) ?: return false
        return runCatching {
            val codec = codecs().singleOrNull { it.name == name }
                ?: return false
            if (codec.isEncoder || !codec.isHardwareAccelerated ||
                codec.supportedTypes.none { it.equals("video/hevc", ignoreCase = true) }) return false
            val caps = codec.getCapabilitiesForType("video/hevc")
            if (caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) ||
                caps.videoCapabilities?.areSizeAndRateSupported(width, height, fps) != true) return false
            val format = MediaFormat.createVideoFormat("video/hevc",width,height).apply {
                setFloat(MediaFormat.KEY_FRAME_RATE,fps.toFloat())
                setInteger(MediaFormat.KEY_PROFILE,profile)
                setInteger(MediaFormat.KEY_LEVEL,level)
            }
            caps.isFormatSupported(format)
        }.getOrElse { inventory.invalidate(); false }
    }

    // Android HEVC tier levels are paired flags in increasing level order.
    // Reject reserved level_idc values and high tier below level 4.
    internal fun platformLevel(levelIdc: Int, highTier: Boolean): Int? {
        val index = intArrayOf(30,60,63,90,93,120,123,150,153,156,180,183,186).indexOf(levelIdc)
        if (index < 0 || (highTier && levelIdc < 120)) return null
        return 1 shl (2 * index + if (highTier) 1 else 0)
    }

    fun supportsClearAtlas(width: Int, height: Int, fps: Double, decoderName: String? = null): Boolean {
        if (width !in 1..4096 || height !in 1..HevcArchiveAtlasPlan.MAX_CODED_HEIGHT ||
            !fps.isFinite() || fps <= 0.0 || fps > 120.0) return false
        return runCatching {
            codecs().any { codec ->
                (decoderName == null || codec.name == decoderName) &&
                    !codec.isEncoder && codec.isHardwareAccelerated &&
                    codec.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) } &&
                    runCatching {
                        val capabilities = codec.getCapabilitiesForType("video/hevc")
                        !capabilities.isFeatureRequired(
                            MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback
                        ) && capabilities.videoCapabilities?.areSizeAndRateSupported(
                            width, height, fps
                        ) == true
                    }.getOrElse { inventory.invalidate(); false }
            }
        }.getOrElse { inventory.invalidate(); false }
    }
}

/** Bounded inventory; a failed or changing platform query is never cached. */
internal class CodecInventoryCache<T>(private val ttlMs: Long) {
    private data class Snapshot<T>(val platform: String, val atMs: Long, val items: List<T>)
    private var snapshot: Snapshot<T>? = null

    @Synchronized fun get(platform: String, nowMs: Long, query: () -> List<T>): List<T> {
        val old = snapshot
        if (platform.isNotEmpty() && old != null && old.platform == platform &&
            nowMs >= old.atMs && nowMs - old.atMs < ttlMs) return old.items
        snapshot = null
        val items = java.util.Collections.unmodifiableList(ArrayList(query()))
        // Empty or unidentifiable inventory is unqualified and must be queried again.
        if (platform.isNotEmpty() && items.isNotEmpty()) snapshot = Snapshot(platform, nowMs, items)
        return items
    }
    @Synchronized fun invalidate() { snapshot = null }
}

/** Optional positive evidence is exact and is never inferred from advertised
 * support. No production admission currently consumes this cache: a real
 * configured-and-output decoder witness must be wired before it can do so. */
internal data class ObservedCodecKey(val platform: String, val codec: String,
    val profile: Int, val level: Int, val width: Int, val height: Int,
    val fpsBits: Long, val secure: Boolean, val output: String)

internal class ObservedCodecWitnessCache(private val maxEntries: Int = 32) {
    private val entries = LinkedHashSet<ObservedCodecKey>()
    @Synchronized fun recordActualOutput(key: ObservedCodecKey) {
        if (key.platform.isBlank() || key.codec.isBlank() || key.output.isBlank() || maxEntries <= 0) return
        entries.remove(key)
        entries.add(key)
        while (entries.size > maxEntries) entries.remove(entries.first())
    }
    @Synchronized fun contains(key: ObservedCodecKey) = key in entries
    @Synchronized fun reject(key: ObservedCodecKey) { entries.remove(key) }
    @Synchronized fun invalidate() { entries.clear() }
}
