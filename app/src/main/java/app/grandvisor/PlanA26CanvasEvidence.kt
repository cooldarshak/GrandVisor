package app.grandvisor

import org.json.JSONObject

/** A Surface generation alone cannot distinguish a hidden camera from a smaller HEVC image. */
internal object PlanA26CanvasEvidence {
    fun exactMainAndCamera(row: JSONObject, count: Int): Boolean {
        val sizes = row.optJSONArray("activeSourceHeights") ?: return false
        return count in 1..2 && sizes.length() == count && sizes.optInt(0) == 1080 &&
            (count == 1 || sizes.optInt(1) == 540)
    }

    private fun area(row: JSONObject): Long {
        val w = row.optInt("codedWidth")
        val h = row.optInt("codedHeight")
        return if (w > 0 && h > 0) w.toLong() * h else 0L
    }

    fun matches(before: JSONObject, after: JSONObject, expected: Int): Boolean {
        val old = before.optInt("decodedAtlasSourceCount")
        val id = after.optString("installedAtlasCodecFormatId")
        if (expected < 1 || old < 1 || old == expected ||
            !before.optBoolean("adaptiveArchive") || !after.optBoolean("adaptiveArchive") ||
            after.optInt("decodedAtlasSourceCount") != expected || !after.isNull("reservedAtlasSlots") ||
            id.isBlank() || id == "null" || id == before.optString("installedAtlasCodecFormatId") ||
            id != after.optString("decoderReuseFormat") || after.optInt("decoderReuse") <= 0 ||
            !after.optBoolean("playing") || after.optBoolean("buffering",true) ||
            after.optLong("submittedAtlasFrames") <= before.optLong("submittedAtlasFrames")) return false
        val prev = area(before)
        val next = area(after)
        if (prev == 0L || next == 0L || (old == 1 && next <= prev) || (expected == 1 && next >= prev)) return false
        // Padding and lower per-camera quality can keep a multi-feed grid the
        // same size. Compare the actual output and input to the selected plan.
        val w = after.optInt("displayWidth")
        val h = after.optInt("displayHeight")
        return w > 0 && h > 0 && after.optInt("outputWidth") == w && after.optInt("outputHeight") == h &&
            ((after.optInt("localWidth") == w && after.optInt("localHeight") == h) ||
                (after.optInt("localWidth") == after.optInt("codedWidth") &&
                    after.optInt("localHeight") == after.optInt("codedHeight")))
    }
}
