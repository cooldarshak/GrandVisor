package app.grandvisor.cast.local

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.manifest.DashManifest
import org.json.JSONObject

/** A stable representation ID scoped to the active receiver load. */
internal object NativeAudioControl {
    fun representationId(index: Int): String {
        require(index in 0..5)
        return "pitwall-audio-$index"
    }

    fun initialIndex(metadata: JSONObject?): Int? {
        val value = metadata?.opt("pitwallAudio") ?: return null
        require(value is Int && value in 0..5) { "Invalid programme audio index" }
        return value
    }

    @OptIn(UnstableApi::class)
    fun containsProgramme(manifest: DashManifest?, index: Int): Boolean {
        if (manifest == null || manifest.periodCount != 1) return false
        val id = representationId(index)
        return manifest.getPeriod(0).adaptationSets.sumOf { tracks ->
            if (tracks.type != C.TRACK_TYPE_AUDIO) 0 else tracks.representations.count { it.format.id == id }
        } == 1
    }

    fun canConfirmPicture(picturePresented: Boolean, programmeRequired: Boolean,
                          confirmedIndex: Int?, pendingIndex: Int?): Boolean =
        picturePresented && (!programmeRequired || confirmedIndex != null && pendingIndex == null)

    fun command(loadId: String, index: Int): JSONObject {
        require(loadId.isNotBlank() && loadId.length <= 80)
        representationId(index)
        return JSONObject().put("action", "nativeAudio").put("playbackId", loadId).put("index", index)
    }
    fun decode(body: JSONObject, loadId: String): Int? {
        if (body.optString("action") != "nativeAudio" || loadId.isBlank() ||
            body.optString("playbackId") != loadId) return null
        val index = body.optInt("index", -1)
        return index.takeIf { it in 0..5 }
    }
    fun acknowledgment(loadId: String, index: Int, selected: Boolean): JSONObject =
        command(loadId, index).put("action", "nativeAudioResult").put("selected", selected)
}
