package app.grandvisor

import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Presentation only. Imported files are never campaign or resume authorities. */
internal object BenchmarkSummary {
    private const val PILOT_SCOPE = "SYNTHETIC_AVC_AND_HEVC_VIDEO_ONLY_TEXTURE_UPDATE"
    private const val LIMIT = 2 * 1024 * 1024

    fun pilot(input: InputStream): String = ZipInputStream(input).use { archive ->
        var report: JSONObject? = null
        var bytesLeft = LIMIT
        var entries = 0
        while (true) {
            val entry = archive.nextEntry ?: break
            require(++entries <= 24)
            val summary = if (entry.name == "player-pilot-summary.json") java.io.ByteArrayOutputStream() else null
            val buffer = ByteArray(8192)
            while (true) {
                val count = archive.read(buffer)
                if (count < 0) break
                require(count in 1..bytesLeft)
                bytesLeft -= count
                summary?.write(buffer, 0, count)
            }
            if (summary != null) {
                require(report == null)
                report = JSONObject(summary.toString("UTF-8"))
            }
            archive.closeEntry()
        }
        val summary = requireNotNull(report)
        require(summary.optString("scope") == PILOT_SCOPE)
        player(summary, true)
    }

    private fun JSONObject.label(key: String): String? =
        optString(key).takeUnless { it.isBlank() || it == "null" }
            ?.take(144)?.replace(Regex("[^A-Za-z0-9. +/_():-]"), " ")?.replace('_', ' ')

    private fun elapsed(millis: Long): String = if (millis >= 0) " · ${millis/1000} s" else ""

    fun player(report: JSONObject, pilot: Boolean = false): String {
        val arms = report.optJSONArray("arms")?.length() ?: 0
        val pairs = report.optJSONArray("pairs")
        val matched = (0 until (pairs?.length() ?: 0)).filter {
            pairs?.optJSONObject(it)?.optString("status") == "MATCHED_SCREEN_ONLY"
        }
        val expected = if (pilot) 6 else 5
        val coverage = if (pilot) null else PlanA25PlayerComparison.coverage(report)
        val complete = if (pilot) arms == expected*2 && matched.size == expected && pairs?.length() == expected
            else PlanA25PlayerComparison.completeVideoCoverage(coverage) && report.optBoolean("surfaceReleased")
        val result = when (report.optString("reason")) {
            "USER_STOP" -> "Cancelled"
            "WATCHDOG_TIMEOUT", "WORKER_ANR" -> "Timed out"
            "WORKER_CRASH", "WORKER_NATIVE_CRASH" -> "Crashed"
            "WORKER_LOW_MEMORY" -> "Stopped by Android (low memory)"
            else -> when (report.optString("result")) {
                "COMPLETE_SCREEN_ONLY" -> if (complete) "Screen complete" else "Inconsistent report"
                "COMPLETE_WITH_UNVERIFIED_PAIRS", "INCOMPLETE_OR_UNQUALIFIED" -> "Partial results"
                "IN_PROGRESS" -> "No final result recorded"
                else -> "Interrupted or unavailable"
            }
        }
        val stage = report.label("lastStage") ?: report.label("stage") ?: report.label("activeEngine")
        val reason = report.label("reason")
        return buildString {
            append(result + elapsed(report.optLong("probeElapsedMs", -1)))
            if (coverage == null) {
                append("\nPrimary runs $arms/${expected*2} · matched pairs ${matched.size}/$expected")
                matched.lastOrNull()?.let { append(" · last match #${it+1}") }
            } else {
                append("\nVideo pairs saved ${coverage.getInt("savedPairs")}/17 · matched ${coverage.getInt("matchedScoredPairs")}/16")
                append("\nStartup counted separately · warm matches ${matched.count { it in 1..4 }}/4")
                append("\nMissing ${coverage.getInt("missingPairs")} · unavailable ${coverage.getInt("unavailable")}")
                append(" · failed or unverified ${coverage.getInt("failedOrUnverified")}")
                if (!report.optBoolean("surfaceReleased")) append("\nOutput release unconfirmed")
            }
            stage?.let { append("\nLast stage · $it") }
            reason?.let { append("\nReason · $it") }
            if (!pilot) {
                for ((key,name) in listOf("seek" to "Seek", "rapidSeek" to "Rapid seek", "http" to "Streaming pause",
                    "httpRecovery" to "Reconnect", "httpStartup" to "Startup delay", "httpMoving" to "Mid-play delay")) {
                    val rows = report.optJSONArray(key+"Pairs")
                    val size = rows?.length() ?: 0
                    val passed = (0 until size).count { rows?.optJSONObject(it)?.optString("status") == "MATCHED_SCREEN_ONLY" }
                    append("\n$name · " + if (size == 0) "No pairs" else if (size > 2) "Unexpected pair count" else "$passed/2 matched")
                }
                for ((key,name) in listOf("cameraCutover" to "Camera switch", "programmeAudio" to "Audio",
                    "programmeAv" to "Audio and video", "renditionChange" to "Quality change",
                    "adaptiveRendition" to "Adaptive playback")) {
                    val test = report.optJSONObject(key)
                    val summary = when {
                        test == null -> "No result"
                        test.optString("result").startsWith("MATCHED_") -> "Matched"
                        test.optString("result") == "UNAVAILABLE" -> "Unavailable"
                        else -> "Unverified"
                    }
                    append("\n$name · $summary")
                    test?.label("reason")?.let { append(" · $it") }
                }
            }
        }
    }

    fun campaign(report: JSONObject): String {
        val terminal = report.optJSONObject("terminalArchiveReceipt")?.takeIf {
            it.optLong("run", -1) == report.optLong("run", -2)
        }
        val result = terminal?.label("result") ?: report.label("result") ?: "Unknown"
        val covered = report.optJSONObject("coverage")
        val receipts = report.optJSONArray("sealedPairReceipts")
        val last = receipts?.optJSONObject(receipts.length()-1)?.label("pair")
        val completed = covered?.optInt("measuredArms", -1) ?: -1
        val planned = report.optInt("totalRequestedPairs", -1)
        val actions = report.optJSONArray("actions")
        val lastAction = actions?.optJSONObject(actions.length()-1)
        val errors = (0 until (actions?.length() ?: 0)).mapNotNull { actions?.optJSONObject(it) }
            .filter { it.optString("result") !in setOf("READY", "COMPLETE", "OBSERVED") }
        val elapsedMs = terminal?.optLong("elapsedThroughNotificationMs",
            terminal.optLong("elapsedThroughZipPublicationMs",-1))
            ?: report.optLong("measurementElapsedMs", report.optLong("checkpointElapsedMs", -1))
        return buildString {
            append(if (result == "IN PROGRESS") "No final result recorded" else result)
            append(elapsed(elapsedMs))
            if (terminal?.optBoolean("zipPublished") != true) append("\nZIP publication unconfirmed")
            if (completed >= 0) append("\nMeasured runs $completed")
            append("\nSaved pairs ${receipts?.length() ?: 0}")
            if (planned >= 0) append("/$planned")
            last?.let { append(" · last match $it") }
            covered?.let {
                for ((name, key) in listOf("Continuity" to "continuity", "Map" to "mapPositions", "HUD" to "hudWindows")) {
                    if (it.has(key+"Observed")) append("\n$name ${it.optInt(key+"Observed")}/${it.optInt(key+"Planned")}")
                }
            }
            (report.label("lastStage") ?: lastAction?.label("action"))?.let { append("\nLast stage · $it") }
            errors.lastOrNull()?.let { append("\nLast exception · ${it.label("action")} · ${it.label("result")}") }
        }
    }
}
