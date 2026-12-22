package app.grandvisor

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks

/** Only advertised Media3 geometry. Never grants playback admission or changes track selection. */
internal object AvcTrackInventory {
    data class Size(val width: Int, val height: Int) {
        override fun toString() = "${width}x$height"
        fun covers(other: Size) = width >= other.width && height >= other.height
    }

    data class Lane(val channel: Int?, val current: Size?, val known: Set<Size>, val unknownRate: Set<Size>) {
        fun summary() = "$channel:${current ?: "?"}:${known.joinToString(",")}:${unknownRate.joinToString(",")}"
    }

    private fun Format.clearSize(): Size? {
        if (sampleMimeType != MimeTypes.VIDEO_H264 || drmInitData != null || cryptoType != C.CRYPTO_TYPE_NONE ||
            roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0 || width <= 0 || height <= 0) return null
        return Size(width, height)
    }

    fun read(channel: Int?, current: Format?, tracks: Tracks): Lane {
        val known = linkedSetOf<Size>()
        val unknownRate = linkedSetOf<Size>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val size = format.clearSize() ?: continue
                when (format.frameRate) {
                    50f -> known.add(size)
                    Format.NO_VALUE.toFloat() -> unknownRate.add(size)
                }
            }
        }
        return Lane(channel, current?.clearSize(), known, unknownRate)
    }

    fun describe(lanes: List<Lane>): String {
        if (lanes.size !in 2..MAX_AVC_FEEDS || lanes.any { it.channel == null || it.current == null } ||
            lanes.distinctBy { it.channel }.size != lanes.size) return "result=INCOMPLETE"
        val common = lanes.map { it.known }.reduce { a, b -> a intersect b }
        val possible = lanes.map { it.known + it.unknownRate }.reduce { a, b -> a intersect b }
        fun coversAll(size: Size) = lanes.all { size.covers(requireNotNull(it.current)) }
        val result = when {
            common.any(::coversAll) -> "GEOMETRY_ONLY"
            possible.any(::coversAll) -> "RATE_UNKNOWN"
            common.isNotEmpty() -> "LOWER_RESOLUTION_ONLY"
            possible.isNotEmpty() -> "LOWER_RESOLUTION_RATE_UNKNOWN"
            else -> "NO_OBSERVED_OVERLAP"
        }
        return "result=$result common50=${common.joinToString(",")} lanes=${lanes.joinToString("|") { it.summary() }}"
    }
}
