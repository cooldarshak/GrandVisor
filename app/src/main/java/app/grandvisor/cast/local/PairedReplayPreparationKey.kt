package app.grandvisor.cast.local

import org.json.JSONObject

/** Match the authorized relay and programme. The final receiver cut is chosen at PLAY. */
internal data class PairedReplayPreparationKey private constructor(
    val playbackId: String,
    val previousId: String,
    val url: String,
    val contentId: Long,
    val originMs: Long,
    val originUs: Long,
    val live: Boolean,
    val wallClockBaseMs: Long,
    val representation: String,
    val programme: Int,
    val programmeChannel: Int,
    val programmeInitialization: String,
    val automatic: Boolean,
    val authorization: ReceiverLicenseRequest?,
) {
    companion object {
        private val representationPattern = Regex("cast-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}-video")

        fun parse(body: JSONObject): PairedReplayPreparationKey? {
            if (!body.optString("container").equals("application/dash+xml", ignoreCase = true)) return null
            val custom = body.optJSONObject("metadata")?.optJSONObject("custom") ?: return null
            if (custom.optBoolean("pitwallDirect") || custom.optBoolean("pitwallBaked")) return null
            val stream = custom.optJSONObject("pitwallStream") ?: return null
            val live = stream.optBoolean("live")
            val continuation = if (live) "pitwallLiveContinuation" else "pitwallReplayContinuation"
            val otherContinuation = if (live) "pitwallReplayContinuation" else "pitwallLiveContinuation"
            val previous = custom.id(continuation) ?: return null
            val candidate = custom.id("playbackId") ?: return null
            if (candidate == previous || custom.has(otherContinuation)) return null
            val url = (body.opt("url") as? String)?.takeIf(String::isNotBlank) ?: return null
            val content = stream.optLong("contentId", -1L).takeIf { it > 0L } ?: return null
            val originMs = stream.optLong("originMs", -1L).takeIf { it >= 0L } ?: return null
            val originUs = ReceiverReplayWindow.programmeOriginUs(stream) ?: return null
            val wallClock = stream.optLong("wallClockBaseMs", -1L)
            if (live && wallClock !in 946684800000L..4102444800000L) return null
            val representation = stream.optString("videoRepresentationId").takeIf(representationPattern::matches) ?: return null
            val programme = runCatching { NativeAudioControl.initialIndex(custom) }.getOrNull() ?: return null
            val programmeChannel = custom.optInt("pitwallProgrammeChannel", -1).takeIf { it > 0 } ?: return null
            val initialization = (custom.opt("pitwallProgrammeInitId") as? String)
                ?.takeIf { it.length == 43 } ?: return null
            val request = if (custom.has("pitwallLicense")) {
                val license = custom.optJSONObject("pitwallLicense") ?: return null
                runCatching { ReceiverLicenseRequest.decode(license) }.getOrNull()
                    ?.takeIf { it.contentId == content && it.audioChannel == programmeChannel } ?: return null
            } else null
            return PairedReplayPreparationKey(candidate, previous, url, content, originMs, originUs, live,
                wallClock, representation, programme, programmeChannel, initialization,
                custom.optBoolean("pitwallAutomaticCamera"), request)
        }

        private fun JSONObject.id(field: String): String? = (opt(field) as? String)
            ?.takeIf { it.isNotBlank() && it.length <= 80 }
    }
}
