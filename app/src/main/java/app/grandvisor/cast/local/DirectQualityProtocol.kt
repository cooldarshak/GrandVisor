package app.grandvisor.cast.local

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import app.grandvisor.VideoQuality
import org.json.JSONArray
import org.json.JSONObject

/** Numeric, bounded metadata only; the receiver owns its own authorized source. */
internal object DirectQualityProtocol {
    private const val MAX_OFFERS = 32
    fun parseHeight(value: Any): VideoQuality {
        require(value is Int) { "Invalid direct quality" }
        return VideoQuality.entries.firstOrNull { it.targetHeight == value }
            ?: throw IllegalArgumentException("Unsupported direct quality")
    }
    fun command(playbackId: String, quality: VideoQuality): JSONObject {
        require(playbackId.isNotBlank() && playbackId.length <= 80)
        return JSONObject().put("action", "directQuality").put("playbackId", playbackId)
            .put("height", quality.targetHeight)
    }
    fun decode(body: JSONObject, playbackId: String): VideoQuality? {
        if (playbackId.isEmpty() || body.optString("playbackId") != playbackId) return null
        require(body.getString("action") == "directQuality")
        return parseHeight(body.get("height"))
    }
    private fun valid(width: Int, height: Int) = width in 1..16384 && height in 1..16384
    fun encodeOffers(offers: List<Pair<Int, Int>>): JSONArray = JSONArray().apply {
        offers.filter { valid(it.first, it.second) }.distinct().take(MAX_OFFERS).forEach { (w, h) ->
            put(JSONArray().put(w).put(h))
        }
    }
    fun decodeOffers(packet: JSONArray): List<Pair<Int, Int>> {
        require(packet.length() <= MAX_OFFERS)
        return (0 until packet.length()).map { index ->
            val pair = packet.getJSONArray(index)
            require(pair.length() == 2)
            val w = pair.get(0); val h = pair.get(1)
            require(w is Int && h is Int && valid(w, h))
            w to h
        }.distinct()
    }
    /** The manual override may choose the highest supported lower rung only if
     * the requested height is absent. No above-cap fallback. */
    fun manualHeight(quality: VideoQuality, offered: List<Pair<Int, Int>>): Int? =
        if (quality == VideoQuality.AUTO) null else offered.asSequence()
            .filter { valid(it.first, it.second) && it.first <= quality.maxWidth && it.second <= quality.targetHeight }
            .maxOfOrNull { it.second }

    /** A refresh can add a higher bitrate option in a different group.
     * Restrict passive upgrades before ranking, so it cannot displace the
     * seamless variant in the currently selected group. */
    fun chooseTracks(groups: List<Tracks.Group>, wanted: Int, maxWidth: Int,
                     passiveUpgrade: Boolean): Pair<Tracks.Group, List<Int>>? =
        groups.mapNotNull { group ->
            if (passiveUpgrade && !group.isSelected) return@mapNotNull null
            val indices = (0 until group.length).filter { index ->
                val format = group.getTrackFormat(index)
                group.isTrackSupported(index) && format.height == wanted && format.width in 1..maxWidth
            }
            if (indices.isEmpty()) null else group to indices
        }.maxByOrNull { (group, indices) ->
            indices.maxOf { group.getTrackFormat(it).bitrate }
        }

    /** Group selection alone can refer to another lower rung. Require the
     * active input itself in the renderer-approved adaptive subset. */
    fun retainsInput(group: Tracks.Group, indices: List<Int>, input: Format?): Boolean {
        if (input == null || input.id.isNullOrBlank()) return false
        return indices.any { index ->
            val track = group.getTrackFormat(index)
            group.isTrackSelected(index) && track.id == input.id &&
                track.width == input.width && track.height == input.height &&
                track.sampleMimeType == input.sampleMimeType && track.codecs == input.codecs &&
                track.drmInitData == input.drmInitData && track.cryptoType == input.cryptoType &&
                track.frameRate == input.frameRate && track.colorInfo == input.colorInfo &&
                track.rotationDegrees == input.rotationDegrees
        }
    }

    /** Keep the requested height first in priority, with lower alternatives
     * only inside the same seamless group and authorization. Media3 owns
     * individual exclusions. No source, licence or player replacement. */
    fun recoveryTracks(
        quality: VideoQuality, exact: List<Int>, supported: List<Int>, secure: Boolean,
        formatAt: (Int) -> Format, seamless: (IntArray) -> Boolean,
    ): List<Int> {
        if (quality == VideoQuality.AUTO || exact.isEmpty()) return exact
        val first = formatAt(exact.first())
        if (first.sampleMimeType != MimeTypes.VIDEO_H265 || first.codecs.isNullOrBlank() ||
            first.height !in 1..quality.targetHeight || first.width !in 1..quality.maxWidth ||
            first.frameRate <= 0f || !first.frameRate.isFinite() || secure != (first.drmInitData != null)) return exact
        fun compatible(index: Int): Boolean {
            val format = formatAt(index)
            return format.sampleMimeType == first.sampleMimeType && format.codecs == first.codecs &&
                format.drmInitData == first.drmInitData && format.cryptoType == first.cryptoType &&
                format.frameRate == first.frameRate && format.colorInfo == first.colorInfo &&
                format.rotationDegrees == first.rotationDegrees && format.width in 1..quality.maxWidth
        }
        if (exact.any { !compatible(it) || formatAt(it).height != first.height }) return exact
        val lower = supported.filter { formatAt(it).height in 1 until first.height && compatible(it) }
        if (lower.isEmpty()) return exact
        val candidates = (exact + lower).sorted()
        return if (seamless(candidates.toIntArray())) candidates else exact
    }
}
