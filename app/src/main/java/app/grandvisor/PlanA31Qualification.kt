package app.grandvisor

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.tiled.CmafHttpReader
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/** The short campaign visits all checkpoints. The checks below describe what this run can prove. */
internal object PlanA31Qualification {
    /** Runs through the Media3 data source and parser and the production cache.
     * This response has its own scope and can never qualify a provider window. */
    fun metadataFixture(context: Context): JSONObject {
        val responseBody = ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n" +
            "segment.m4s\n#EXT-X-ENDLIST\n").toByteArray()
        val uri = Uri.parse("https://a31-fixture.invalid/playlist.m3u8")
        val expires = ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(60).format(DateTimeFormatter.RFC_1123_DATE_TIME)
        val factory = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(responseBody) {
                override fun getResponseHeaders() = mapOf("Cache-Control" to listOf("private"), "Expires" to listOf(expires))
            }
        }
        val cache = FiniteArchiveMetadataReuse(
            indexMode = { FiniteArchiveMetadataReuse.IndexMode.CANDIDATE }, nativeContext = context)
        val scope = cache.scope("a31-fixture", "fixture-account", "fixture-entitlement")
        val network = Any()
        val key = FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(), null)
        val result = JSONObject().put("scope", "CONTROLLED_CACHEABLE_RESPONSE")
        try {
            val response = CmafHttpReader(factory).read(uri, 4096, cacheMetadata = true)
            try {
                val parser = HlsPlaylistParser()
                val playlist = parser.parse(uri, response.bytes.inputStream())
                val stored = scope.rememberPlaylistUntil(key, playlist, response.metadataExpiresAtMs,
                    false, response.bytes, network)
                val hit = scope.playlistHit(key, networkScope = network, requireNetworkScope = true)
                val raw = hit?.raw
                val consumed = try {
                    raw != null && raw.contentEquals(responseBody) &&
                        (parser.parse(uri, raw.inputStream()) as? HlsMediaPlaylist)?.segments?.size == 1
                } finally {
                    raw?.fill(0)
                }
                val counters = cache.lookupTotals()
                val native = counters.getValue("NATIVE_METADATA_PAYLOAD_STORED") == 1L &&
                    counters.getValue("NATIVE_METADATA_PAYLOAD_READ") == 1L &&
                    counters.getValue("NATIVE_METADATA_PAYLOAD_FALLBACK") == 0L &&
                    counters.getValue("INDEX_CANDIDATE_HIT") == 1L &&
                    counters.getValue("INDEX_CANDIDATE_FALLBACK") == 0L
                result.put("status", if (stored && consumed && native) "NATIVE_STORE_AND_READ_VERIFIED" else "UNVERIFIED")
                    .put("freshnessMs", response.metadataTtlMs).put("stored", stored)
                    .put("parsedFromCache", consumed).put("counters", JSONObject(counters))
            } finally {
                response.bytes.fill(0)
                response.closeCharge()
            }
        } finally {
            cache.clear()
        }
        return result.put("retiredPayloadBytes", cache.payloadOwnership().getValue("logicalBytes"))
    }

    fun evaluate(campaign: JSONObject, pairs: List<PlanA2AutomaticSchedule.Pairing>): JSONObject {
        val mode = PlanA22CampaignMode.QUALIFICATION
        val identified = campaign.opt("artifactIdentityVerified") == true &&
            campaign.opt("networkRouteStable") == true
        val focused = campaign.optBoolean("focusedFollowUp")
        val requiredPairs = pairs.filter { !focused || it.factor == PlanA2AutomaticSchedule.Factor.A3_METADATA_PAYLOAD }
            .map { it.id }
        val paired = PlanA22Resume.ids(PlanA22Resume.validReceipts(campaign, pairs))
        val missingPairs = requiredPairs.filterNot(paired::contains)
        val previous = campaign.optJSONArray("previouslyObservedContinuity") ?: JSONArray()
        val observedRounds = PlanA22Resume.completedContinuity(campaign, mode) +
            (0 until previous.length()).map { previous.optInt(it, -1) }
        val missingRounds = mode.timelineOrder().indices.filterNot(observedRounds::contains)
        val geometry = campaign.optBoolean("geometryPreviouslyObserved") ||
            PlanA22Resume.completedGeometry(campaign)
        val hud = campaign.optBoolean("hudPreviouslyObserved") ||
            (PlanA22Resume.completedHud(campaign, PlanA22CampaignMode.hudWindows.map { it.first }) &&
                campaign.optJSONArray("baselineWindows")?.optJSONObject(0)?.optInt("feeds") == 4)
        val canvas = campaign.optBoolean("adaptiveCanvasPreviouslyObserved") ||
            PlanA22Resume.completedCanvas(campaign)
        val rendition = campaign.optBoolean("renditionPreviouslyObserved") ||
            PlanA22Resume.completedRendition(campaign)
        val protected = PlanA22Resume.protectedVideo(campaign)
        val covered = identified && missingRounds.isEmpty() && (canvas || protected)
        val operationEvidence = campaign.optJSONObject("operationEvidence")
        val operationStatus = when {
            campaign.isNull("operationEvidence") -> "NOT_RECORDED"
            operationEvidence?.optString("scope") != "SAMPLED_CALLER_RECEIPTS" -> "INVALID"
            else -> {
                val recorded = operationEvidence.opt("recorded") as? Int ?: -1
                val discarded = operationEvidence.opt("discarded") as? Int ?: -1
                val findings = operationEvidence.opt("findings") as? Int ?: -1
                val unmatched = if (operationEvidence.has("unmatchedArchiveClaims"))
                    operationEvidence.opt("unmatchedArchiveClaims") as? Int ?: -1 else 0
                val permissions = if (operationEvidence.has("unmatchedPermissions"))
                    operationEvidence.opt("unmatchedPermissions") as? Int ?: -1 else 0
                when {
                    recorded < 0 || discarded < 0 || findings !in 0..recorded ||
                        unmatched !in 0..(recorded-findings) || permissions !in 0..(recorded-findings-unmatched) -> "INVALID"
                    findings > 0 -> "CONFLICT"
                    discarded > 0 -> "TRUNCATED"
                    unmatched > 0 -> "UNMATCHED_ARCHIVE_CLAIMS"
                    permissions > 0 -> "UNMATCHED_PERMISSIONS"
                    recorded == 0 -> "EMPTY"
                    else -> "RECONCILED"
                }
            }
        }
        val reconciledOperations = operationEvidence?.takeIf { identified && operationStatus == "RECONCILED" }
        val operations = reconciledOperations?.optJSONObject("operations")
        fun consumed(operation: String, route: String): Boolean =
            (operations?.optJSONObject(operation)?.optJSONObject(route)?.optInt("consumed") ?: 0) > 0
        val completedSelections = reconciledOperations?.optJSONObject("completedSelectionsByRoute")
        val ordinarySelection = (completedSelections?.optInt("ORDINARY") ?: 0) > 0
        val selectionSampled = ordinarySelection || (completedSelections?.optInt("OTHER") ?: 0) > 0
        val mapSampled = consumed("map.pose", "SCREEN_RENDER_SAMPLE")
        val towerSampled = consumed("tower.rank", "SCREEN_RENDER_SAMPLE")
        val recoverySampled = (reconciledOperations?.optJSONObject("nativeOriginBodyProgressByRoute")
            ?.optInt("PROGRAMME") ?: 0) > 0
        val scheduledCasesComplete = covered && missingPairs.isEmpty() && rendition && operationStatus == "RECONCILED"
        val casesComplete = !focused && scheduledCasesComplete && geometry && hud
        val metadata = campaign.optJSONObject("metadataFixture")
        val cacheFixtureVerified = identified && metadata?.optString("scope") == "CONTROLLED_CACHEABLE_RESPONSE" &&
            metadata.optString("status") == "NATIVE_STORE_AND_READ_VERIFIED" &&
            metadata.opt("parsedFromCache") == true && metadata.optLong("retiredPayloadBytes",-1L) == 0L
        val controlEvidence = campaign.optJSONObject("sessionControlEvidence")
            ?.takeIf { it.optString("scope") == "CONTROL_CALLBACKS_ONLY" }
        val ordinaryControls = controlEvidence?.optJSONObject("routes")?.optJSONObject("ORDINARY")
        val ordinaryControlsObserved = identified && (ordinaryControls?.optLong("nativeCompleted") ?: 0L) > 0 &&
            ordinaryControls?.optLong("failed",-1L) == 0L
        val rows = JSONArray()
        fun row(number: Int, name: String, observed: Boolean, evidence: String, pending: String,
                failed: Boolean = false) {
            rows.put(JSONObject().put("id", "A3.1-%02d".format(java.util.Locale.ROOT, number))
                .put("name", name).put("status", when {
                    failed -> "FAILED"
                    observed -> "SCREENED"
                    else -> "UNVERIFIED"
                })
                .put("evidence", if (observed || failed) evidence else JSONObject.NULL).put("pending", pending))
        }
        row(1, "Production ownership", ordinarySelection, "Sampled ordinary native selection begin and accept were consumed",
            "Full route coverage and independent owner verification")
        val operationConflict = identified && operationStatus == "CONFLICT"
        row(2, "Duplicate execution", selectionSampled,
            if (operationConflict) "${operationEvidence?.optInt("findings")} caller receipts failed reconciliation"
            else "Sampled native selection receipts reconciled by owner, operation, generation and ticket",
            when (operationStatus) {
                "TRUNCATED" -> "Ownership capture discarded ${operationEvidence?.optInt("discarded")} receipts"
                "UNMATCHED_ARCHIVE_CLAIMS" -> "Archive claims lack a captured queue entry"
                "UNMATCHED_PERMISSIONS" -> "Permission grants lack a captured selection or reservation"
                "NOT_RECORDED", "EMPTY" -> "Ownership receipts are missing"
                "INVALID" -> "Ownership receipt counters are invalid"
                else -> "Full installed-route correlation and independent log verification"
            }, failed = operationConflict)
        row(3, "Camera continuity", covered,
            if (protected) "Protected route internal continuity only" else "Clear route internal continuity and canvas",
            "Independent motion, audio and the other protection route")
        row(4, "Touch and presentation", false, "", "Physical tap-to-acknowledgement and advancing feed latency")
        row(5, "Map", mapSampled || identified && geometry,
            if (mapSampled) "A sampled native map pose was consumed" else "108 validated internal geometry cases",
            "Device map interaction, incremental CPU and retained Rust pose")
        row(6, "Timing tower", towerSampled || identified && hud,
            if (towerSampled) "A sampled native tower rank was consumed" else "Matched HUD windows include tower-only and both overlays",
            "Accepted native render work and sustained matched CPU")
        row(7, "Rust session ownership", ordinaryControlsObserved,
            "Ordinary Rust control consumed by a completed Android callback",
            "Selection and seek effects per generation, physical playback and retirement")
        row(8, "Media recovery", cacheFixtureVerified || recoverySampled,
            when {
                cacheFixtureVerified && recoverySampled -> "Controlled cache fixture and native programme probe body progress observed"
                recoverySampled -> "A programme recovery probe granted by Rust delivered media bytes"
                else -> "Controlled Media3 playlist consumed from the Rust cache and retired"
            },
            "Eligible provider cache consumption and programme refill after controlled origin faults")
        rows.put(JSONObject().put("id","A3.1-09").put("name","Rust NDK player")
            .put("status","ON_HOLD").put("pending","Media3 is the production player"))
        row(10, "Campaign and resume", casesComplete, "Short campaign cases verified within their run scope",
            "Fresh full diagnostic and interrupted resume on the candidate")
        row(11, "Resource use", identified && hud, "Short CPU and resource screen",
            "Matched sustained CPU, PSS, energy and thermal evidence")
        row(12, "Device parity", false, "", "Physical phone and TV, protected playback, lifecycle and endurance")
        row(13, "Candidate acceptance", identified, "Current APK and source identity recorded",
            "Fresh build verification, re-audit and independent review")
        return JSONObject().put("schema", 1).put("activeCount", 12).put("checkpoints", rows)
            .put("scheduledPairs", JSONArray(requiredPairs)).put("missingPairs", JSONArray(missingPairs))
            .put("missingContinuityRounds", JSONArray(missingRounds)).put("geometryVerified", geometry)
            .put("hudVerified", hud).put("renditionVerified", rendition).put("canvasVerified", canvas)
            .put("route", campaign.optJSONObject("resumeScope")?.optString("videoProtection") ?: JSONObject.NULL)
            .put("focusedFollowUp", focused)
            .put("sessionControlEvidence",controlEvidence ?: JSONObject.NULL)
            .put("operationEvidence", operationEvidence ?: JSONObject.NULL)
            .put("operationReconciliationStatus", operationStatus)
            .put("operationReconciliationFailed", operationConflict)
            .put("focusedBaseline", campaign.optJSONObject("focusedBaseline") ?: JSONObject.NULL)
            .put("metadataOnlyFollowUp", focused && campaign.optBoolean("metadataOnlyFollowUp"))
            .put("screenResult", when {
                focused && campaign.optBoolean("metadataOnlyFollowUp") && identified && missingPairs.isEmpty() &&
                    operationStatus == "RECONCILED" -> "METADATA_PAIR_VERIFIED"
                casesComplete -> "SCREEN_COMPLETE"
                focused && scheduledCasesComplete -> "FOCUSED_CASES_COMPLETE"
                else -> "PARTIAL"
            })
            .put("physicalAcceptance", "UNVERIFIED")
    }

    fun finalizeReport(campaign: JSONObject, pairs: List<PlanA2AutomaticSchedule.Pairing>) {
        val qualification = evaluate(campaign, pairs)
        campaign.put("qualification", qualification)
        val previous = campaign.optString("result")
        val reason = when (qualification.getString("operationReconciliationStatus")) {
            "CONFLICT" -> "ownership receipts did not reconcile"
            "TRUNCATED" -> "ownership capture discarded receipts"
            "UNMATCHED_ARCHIVE_CLAIMS" -> "archive claims lack a captured queue entry"
            "UNMATCHED_PERMISSIONS" -> "permission grants lack a captured selection or reservation"
            "EMPTY", "NOT_RECORDED" -> "ownership receipts are missing"
            "INVALID" -> "ownership receipt counters are invalid"
            else -> return
        }
        if (previous.isNotBlank() && previous != "CANCELLED" && !previous.startsWith("PARTIAL")) {
            campaign.put("resultBeforeOperationReconciliation", previous)
                .put("result", "PARTIAL: $reason")
        }
    }

    fun summary(campaign: JSONObject): String {
        val report = campaign.optJSONObject("qualification") ?: return "No finalized A3.1 checkpoint report"
        val items = report.getJSONArray("checkpoints")
        return buildString {
            append(report.getString("screenResult").replace('_', ' '))
            append(" · ").append(report.getJSONArray("missingPairs").length()).append(" pairs pending")
            if (report.optBoolean("focusedFollowUp")) {
                if (report.optBoolean("metadataOnlyFollowUp")) append(" · Continuity from earlier APK only")
                else append(" · ").append(report.getJSONArray("missingContinuityRounds").length()).append(" continuity rounds pending")
                val baseline = report.optJSONObject("focusedBaseline")
                val priorPairs = baseline?.optJSONArray("pairIds")?.length() ?: 0
                if (priorPairs > 0) {
                    append("\n").append(priorPairs).append(" separately recorded pairs on source ")
                    append(baseline?.optString("sourceSha")?.take(8))
                }
            }
            for (index in 0 until items.length()) {
                val row = items.getJSONObject(index)
                append("\n").append(row.getString("id")).append(" · ").append(row.getString("name"))
                append(" · ").append(row.getString("status").replace('_', ' '))
                if (!row.isNull("evidence")) append("\n").append(row.getString("evidence"))
                append("\n").append(row.getString("pending"))
            }
        }
    }
}
