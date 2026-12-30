package app.grandvisor

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class Channel(
    val title: String,
    val channelId: Int?,
    val isDefault: Boolean = false,
    /** Set for driver onboards. */
    val racingNumber: Int? = null,
    /** Onboards: three-letter code, surname, team and team color (ARGB). */
    val tla: String? = null,
    val driverName: String? = null,
    val team: String? = null,
    val teamColor: Int? = null,
) {
    /** The main feed and International, which carry F1's timing graphics. */
    val hasBroadcastGraphics get() = isDefault || title.uppercase().let { "INTERNATIONAL" in it || "F1 LIVE" in it }
}

/** [isSession]: a practice, qualifying, sprint or race, rather than a show, press conference or highlights. */
data class VideoInfo(val title: String, val channels: List<Channel>, val session: SessionRef?, val isSession: Boolean = true)

/** A race weekend in the season calendar. */
data class WeekendInfo(
    val meetingKey: String,
    /** Championship round; null for testing. */
    val round: Int?,
    val name: String,
    val place: String,
    val startMs: Long,
    val endMs: Long,
    val image: String?,
    /** F1 TV's page for the weekend, which carries its full schedule. */
    val pageId: Int? = null,
    val country: String = "",
    val circuit: String = "",
    val locality: String = "",
) {
    fun isCurrent(now: Long) = now in startMs..endMs
    fun isDone(now: Long) = now > endMs
}

/** Something to watch: a session, a live event, highlights or a show. */
data class CatalogItem(
    val contentId: Long,
    val title: String,
    val subtitle: String?,
    val image: String?,
    val durationSec: Int,
    val live: Boolean,
    /** When the session ran (epoch ms), 0 if unknown. */
    val startMs: Long,
    /** Scheduled but not started: shown grayed out, not playable yet. */
    val upcoming: Boolean = false,
    /** F1 TV's content subtype: REPLAY, RACE HIGHLIGHTS, PRESS CONFERENCE, ANALYSIS... */
    val kind: String = "",
    /** F1 TV's first genre: Race, Post-Race Show, Weekend Warm-Up, Tech Talk... */
    val genre: String = "",
    /** The race weekend it belongs to ("Mexico City Grand Prix"), if any. */
    val meeting: String = "",
    val year: Int = 0,
    /** Set for a show or documentary series: F1 TV's page of its episodes. */
    val pageId: Int? = null,
    val country: String = "",
    val circuit: String = "",
    val locality: String = "",
)

/**
 * Which day of a weekend's schedule to open on: today, once something of today's has started.
 * Until then the day before, unless its sessions are all watched ([finished]; shows don't count,
 * and a day of only shows counts them). [today] is -1 outside the weekend: then its start or its end.
 */
fun scheduleDayToOpen(days: List<List<CatalogItem>>, today: Int, now: Long, sessions: Set<Long>, finished: (Long) -> Boolean): Int {
    if (today !in days.indices) return if (days.first().first().startMs > now) 0 else days.lastIndex
    if (today == 0 || days[today].any { it.live || it.startMs <= now }) return today
    val before = days[today - 1]
    val needed = before.filter { it.contentId in sessions }.ifEmpty { before }
    return if (needed.all { finished(it.contentId) }) today else today - 1
}

/** A titled row of F1 TV's: shows and documentaries come as [posters]. */
data class CatalogRow(val title: String, val items: List<CatalogItem>, val posters: Boolean = false, val tag: String = "") {
    companion object {
        /** The current weekend's own row, a mix of replays, highlights and shows. */
        const val WEEKEND = "weekend"
        /** Popular full race replays from every season. */
        const val ARCHIVE = "archive"
    }
}

/** F1 TV's home page: what it features at the top now, and its rows. */
data class HomePage(val featured: List<CatalogItem>, val rows: List<CatalogRow>)

/** A show's or documentary's page: its episodes in rows, usually one per season. */
data class CollectionPage(val title: String, val description: String, val image: String?, val rows: List<CatalogRow>)

data class WeekendContent(
    /** Practice, qualifying, sprint and race, in running order. */
    val sessions: List<CatalogItem>,
    /** Highlights, shows and press conferences. */
    val videos: List<CatalogItem>,
    /** F1 TV's schedule for the weekend: sessions and live shows, in running order. */
    val schedule: List<CatalogItem> = emptyList(),
    /** F1 TV's rows under the schedule, in its order: live and replays, press conferences, the archive. */
    val rows: List<CatalogRow> = emptyList(),
) {
    /** Nothing live, and the last event of the schedule has had time to finish. */
    fun scheduleOver(now: Long): Boolean {
        val last = schedule.maxOfOrNull { it.startMs } ?: return true
        return schedule.none { it.live } && now > last + SCHEDULE_TAIL_MS
    }

    private companion object {
        const val SCHEDULE_TAIL_MS = 3 * 60 * 60 * 1000L
    }
}

/** What contentPlay returns: the stream, and the Widevine license URL when the stream is protected. */
data class PlayInfo(
    val url: String,
    val licenseUrl: String?,
    val streamType: String,
    /** Only standard, authorised single-feed contentPlay streams may emit the HEVC POC diagnostic. */
    val allowHevcProfileProbe: Boolean = false,
    /** Sanitised label only. Never contains a stream or licence URL. */
    val profileLabel: String = "feed",
    /** Scope key prevents captures from different sessions being compared. */
    val profileGroup: String = "session",
    val requestedPlatform: String = "unknown",
    val playerType: String = "unknown",
    val offerDiagnostic: String = "",
    /** Alternative from this very same F1 CONTENT/PLAY channel. A URL is NOT proof of clear media. */
    val authorizedHlsCandidateUrl: String? = null,
    val hlsAlternatives: HlsAlternatives? = null,
) {
    // Offer-local URL hints. Never keep a signed URL in a global cache.
    // A copied offer starts with fresh hints even if its label is unchanged.
    internal val protocolHint by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ManifestProtocol.fromUrl(url)
    }
    internal val archiveCandidate by lazy(LazyThreadSafetyMode.PUBLICATION) {
        authorizedHlsCandidateUrl?.takeIf {
            (if (it==url) protocolHint else ManifestProtocol.fromUrl(it))==ManifestProtocol.HLS
        } ?: url.takeIf { protocolHint!=ManifestProtocol.DASH }
    }
    override fun toString() = "PlayInfo(channel=${PlaybackOffers.safeLabel(profileLabel)}, licensed=${licenseUrl != null})"
}

/** A successful authorised shared request returned a validated ordinary offer,
 * not a transport/HTTP/parser error. Preserve the exact returned channel; do
 * not log its signed URL or label any unrelated channel as this offer. */
internal class F1TvHttpException(
    val status: Int,
    val endpoint: String,
    val providerCode: String? = null,
) : IOException("HTTP $status on $endpoint" + (providerCode?.let { " ($it)" }).orEmpty()) {
    fun playbackMessage(): String = when {
        status == 401 || status == 403 -> "F1 TV denied access to this feed."
        providerCode != null -> "F1 TV could not supply this feed ($providerCode)."
        status >= 500 -> "F1 TV temporarily could not supply this feed (HTTP $status)."
        else -> message.orEmpty()
    }
}
private val F1_PROVIDER_ERROR_CODE = Regex("[A-Z][A-Z0-9_]{1,31}")
internal class SharedReplayFeedUnavailable : IOException("F1 returned no requested shared replay feed")

internal fun permitsOrdinaryReplayOffer(error: Exception): Boolean =
    error is SharedReplayFeedUnavailable || (error is F1TvHttpException &&
        error.endpoint == "CONTENT/PLAY" && error.status == HttpURLConnection.HTTP_NOT_FOUND &&
        (error.providerCode == null || error.providerCode == "ACN_1005"))

internal fun permitsArchiveDefaultOffer(error: F1TvHttpException): Boolean =
    error.endpoint == "CONTENT/PLAY" && (
        error.status == HttpURLConnection.HTTP_NOT_FOUND && error.providerCode == "ACN_1005" ||
        error.status == HttpURLConnection.HTTP_INTERNAL_ERROR && error.providerCode == "ACN_1006"
    )

internal class SharedPlayOrdinaryOffer(val channelId:Int?,val offer:PlayInfo):
    IOException("F1 returned an ordinary offer instead of a multiview session")

/** One play session holding every feed of a content, keyed by channel ID. */
data class MultiPlay(
    val feeds: Map<Int, String>, val licenseUrl: String?, val streamType: String,
    val streamsByChannel: Map<Int, PlayInfo> = emptyMap(),
) {
    override fun toString() = "MultiPlay(feeds=${feeds.size}, streams=${streamsByChannel.size}, protected=${licenseUrl != null})"
    internal var previewGrid: PreviewGridOffer = PreviewGridOffer.UNKNOWN
        private set

    internal fun inspectPreviewGrid(response: JSONObject): MultiPlay {
        previewGrid = try { PreviewGridOffer.inspect(response, streamsByChannel) }
            catch (_: Exception) { PreviewGridOffer.UNKNOWN }
        return this
    }

    /** The observer reads only Media3's parsed Format/DRM callbacks, never URLs or protected samples. */
    fun stream(url: String, channelId: Int?, contentId: Long): PlayInfo =
        streamsByChannel.values.firstOrNull { it.url == url &&
            (channelId == null || it.profileLabel == "channel-$channelId") } ?: PlayInfo(
        url = url,
        licenseUrl = licenseUrl,
        streamType = streamType,
        allowHevcProfileProbe = true,
        profileLabel = channelId?.let { "channel-$it" } ?: "default-channel",
        profileGroup = "content-$contentId"
    )
}

/**
 * The F1 TV endpoints this app needs, ported from eXhumer/f1tv-api (MIT).
 * Every call goes through F1's own servers with the user's own subscription token.
 */
class F1TvApi internal constructor(
    private val userAgent: String,
    private val chromeMajor: String,
    private val openConnection: (URL) -> HttpURLConnection,
) {
    constructor(userAgent: String, chromeMajor: String) : this(userAgent, chromeMajor, { url ->
        url.openConnection() as HttpURLConnection
    })
    private val authorization = Mutex()
    private val videoLock = Any()
    private var videoGeneration = Any()
    private var videoRetired = false
    private data class VideoKey(val generation: Any, val contentId: Long, val platform: String)
    private class VideoFlight(val result: kotlinx.coroutines.Deferred<VideoInfo>, var subscribers: Int = 0)
    private val videoRequests = mutableMapOf<VideoKey, VideoFlight>()

    private fun rotateVideoGeneration(retire: Boolean = false, publish: () -> Unit) {
        val outstanding = synchronized(videoLock) {
            if (!retire && videoRetired) throw kotlinx.coroutines.CancellationException("Account retired")
            publish()
            videoGeneration = Any()
            videoRetired = retire
            videoRequests.values.toList().also { videoRequests.clear() }
        }
        outstanding.forEach { it.result.cancel() }
    }

    internal fun retireVideoRequests() = rotateVideoGeneration(retire = true) {}

    @Volatile var platform = "WEB_DASH"
    var ascendon: String? = null
        private set
    var entitlement: String? = null
        private set
    /** ANONYMOUS, REG, PRO, PREMIUM... from the location endpoint. */
    var tier = "ANONYMOUS"
        private set

    /** Whether the plan gets several feeds in one session, as F1's web app decides it. */
    val hasMultiview get() = tier in listOf("OPS", "VIP", "PREMIUM")
    private var groupId = 0
    private var playVersion = "3.0"
    private var videoVersion = "4.0"

    private val loginStatus get() = if (ascendon == null) "A" else "R"

    private fun url(version: String, path: String) =
        "$BASE/$version/$loginStatus/$LANGUAGE/$platform/ALL/$path"

    suspend fun login(token: String) = login(token, null)

    // Keep receiver authorization on its existing single-attempt deadline.
    internal suspend fun login(token: String, recovery: LoginRecovery?) = withContext(Dispatchers.IO) {
        suspend fun <T> stage(name: LoginRecovery.Stage, request: suspend () -> T): T =
            if (recovery == null) request() else recovery.read(name, request)

        val requested = synchronized(videoLock) { videoGeneration }
        authorization.withLock {
            if (synchronized(videoLock) { !videoRetired && requested !== videoGeneration && ascendon == token })
                return@withLock
            // Neither read mutates the active account. Only publish versions and
            // credentials after both reads and the dependent location succeed.
            val versions = async { stage(LoginRecovery.Stage.CONFIG) { loadConfig() } }
            val result = stage(LoginRecovery.Stage.ENTITLEMENT) {
                get("$BASE/2.0/R/$LANGUAGE/$platform/ALL/USER/ENTITLEMENT",
                    mapOf("ascendontoken" to token)).getJSONObject("resultObj")
            }
            val verified = (result.opt("entitlementToken") as? String)
                ?.takeIf { it.isNotBlank() && it != "null" } ?: throw IOException("Missing entitlement")
            val location = stage(LoginRecovery.Stage.LOCATION) {
                get("$BASE/1.0/R/$LANGUAGE/$platform/ALL/USER/LOCATION",
                    mapOf("entitlementtoken" to verified)).getJSONObject("resultObj")
                    .getJSONArray("userLocation").getJSONObject(0)
            }
            val verifiedTier = location.getString("entitlement")
            val verifiedGroup = location.getInt("groupId")
            val config = versions.await()
            currentCoroutineContext().ensureActive()
            rotateVideoGeneration {
                publishConfig(config)
                entitlement = verified
                ascendon = token
                tier = verifiedTier
                groupId = verifiedGroup
                prepared = true
            }
        }
    }

    /** Config and location without signing in, so the catalog can be browsed before login. */
    suspend fun prepare() = withContext(Dispatchers.IO) {
        authorization.withLock {
            if (prepared) return@withLock
            val config = loadConfig()
            val (locationTier, locationGroup) = refreshLocation()
            currentCoroutineContext().ensureActive()
            rotateVideoGeneration {
                publishConfig(config)
                tier = locationTier
                groupId = locationGroup
                prepared = true
            }
        }
    }

    private var prepared = false

    private suspend fun loadConfig() = get("$BASE/config").optJSONObject("apiConfig")

    private fun publishConfig(value: JSONObject?) {
        value?.let { config ->
            config.optString("playAPIVersion").trim().takeIf(API_VERSION::matches)?.let { playVersion = it }
            config.optString("videoAPIVersion").trim().takeIf(API_VERSION::matches)?.let { videoVersion = it }
        }
    }

    suspend fun liveNow(): List<CatalogItem> = withContext(Dispatchers.IO) {
        val items = get(url("1.0", "EVENTS/LIVENOW/$tier/$groupId"))
            .getJSONObject("resultObj")
            .optJSONArray("items") ?: return@withContext emptyList()

        (0 until items.length()).mapNotNull { i ->
            val meta = items.getJSONObject(i).optJSONObject("metadata") ?: return@mapNotNull null
            val id = meta.optLong("contentId", 0)
            if (id <= 0) return@mapNotNull null
            CatalogItem(
                contentId = id,
                title = text(meta, "titleBrief").ifEmpty { text(meta, "title") }.ifEmpty { "Live" },
                subtitle = meta.optJSONObject("emfAttributes")?.let { text(it, "Meeting_Name") },
                image = text(meta, "pictureUrl").ifEmpty { null },
                durationSec = 0,
                live = true,
                startMs = 0,
            )
        }
    }

    /** The season's race weekends and tests, in date order (as eXViewer asks for them). */
    suspend fun calendar(season: Int): List<WeekendInfo> = withContext(Dispatchers.IO) {
        search(
            "orderBy" to "meeting_End_Date", "sortOrder" to "asc",
            "filter_objectSubtype" to "Meeting", "filter_season" to "$season",
            "filter_orderByFom" to "Y", "maxResults" to "100",
        ).mapNotNull { container ->
            val meta = container.getJSONObject("metadata")
            val emf = meta.optJSONObject("emfAttributes") ?: return@mapNotNull null
            if (emf.optString("Diplay_In_Schedule") == "false") return@mapNotNull null
            val testing = text(emf, "IsTestEvent") == "true"
            WeekendInfo(
                meetingKey = text(emf, "MeetingKey").ifEmpty { return@mapNotNull null },
                round = text(emf, "Championship_Meeting_Ordinal").toIntOrNull()?.takeIf { !testing && it > 0 },
                name = text(emf, "Meeting_Name"),
                place = text(emf, "Circuit_Short_Name").ifEmpty { text(emf, "Meeting_Country_Name") },
                startMs = parseDate(text(emf, "Meeting_Start_Date")),
                endMs = parseDate(text(emf, "Meeting_End_Date")),
                image = text(meta, "pictureUrl").ifEmpty { null },
                pageId = emf.optInt("PageID", 0).takeIf { it > 0 },
                country = text(emf, "Meeting_Country_Name"),
                circuit = text(emf, "Circuit_Name"),
                locality = meetingLocality(emf),
            )
        }
    }

    /**
     * A weekend's Formula 1 sessions and videos. Reads F1 TV's own weekend page, whose schedule
     * also lists sessions that haven't started yet (the race tomorrow, say). Falls back to a
     * search, which only has what can be watched already.
     */
    suspend fun weekend(weekend: WeekendInfo): WeekendContent = withContext(Dispatchers.IO) {
        val page = weekend.pageId?.let { pageId ->
            runCatching { weekendPage(pageId) }.getOrNull()?.takeIf { it.schedule.isNotEmpty() || it.rows.isNotEmpty() }
        }
        // Past races at this circuit belong to other weekends: a row of their own, not this one's videos.
        val containers = page?.let { p -> p.schedule + p.rows.filterNot { it.first.isArchive() }.flatMap { it.second } } ?: search(
            "orderBy" to "meeting_End_Date", "sortOrder" to "asc",
            "filter_MeetingKey" to weekend.meetingKey, "filter_orderByFom" to "Y", "maxResults" to "100",
        )
        val now = System.currentTimeMillis()
        val sessions = mutableListOf<CatalogItem>()
        val videos = mutableListOf<CatalogItem>()
        val seen = mutableSetOf<Long>()
        val byId = mutableMapOf<Long, CatalogItem>()
        containers.forEach { container ->
            val meta = container.optJSONObject("metadata") ?: return@forEach
            if (text(meta, "contentType") == "BUNDLE" || !seen.add(meta.optLong("contentId"))) return@forEach
            val series = text(meta, "uiSeries").uppercase()
            if (series.isNotEmpty() && series != "F1") return@forEach
            val emf = meta.optJSONObject("emfAttributes")
            // Sessions sit in a live package (F1_Live); shows filed as sessions are in F1_Live_Shows.
            val isSession = emf?.optString("VideoType") == "meetingSession" &&
                packageNames(container).any { it.endsWith("_Live") }
            val subtype = text(meta, "contentSubtype")
            val start = emf?.optLong("sessionStartDate", 0) ?: 0
            val live = subtype == "LIVE"
            // A scheduled event that hasn't begun: shown, but not playable yet.
            val upcoming = subtype == "LIVE_EVENT" && start > now
            val item = CatalogItem(
                contentId = meta.optLong("contentId"),
                title = text(meta, "titleBrief").ifEmpty { text(meta, "title") }.trim(),
                subtitle = when {
                    live -> "Live"
                    upcoming -> sessionTime(start)
                    start > 0 && (isSession || subtype == "LIVE_EVENT") -> sessionTime(start)
                    else -> subtype.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
                },
                image = text(meta, "pictureUrl").ifEmpty { null },
                durationSec = meta.optInt("duration"),
                live = live,
                startMs = start,
                upcoming = upcoming,
                kind = subtype,
                genre = meta.optJSONArray("genres")?.optString(0).orEmpty(),
                meeting = weekend.name,
            )
            byId[item.contentId] = item
            if (isSession) sessions += item else videos += item
        }
        fun id(container: JSONObject) = container.optJSONObject("metadata")?.optLong("contentId") ?: 0
        val schedule = page?.schedule.orEmpty().mapNotNull { byId[id(it)] }.sortedBy { it.startMs }
        val rows = page?.rows.orEmpty().map { (label, items) ->
            CatalogRow(label, items.mapNotNull { if (label.isArchive()) catalogItem(it) else byId[id(it)] }.distinctBy { it.contentId })
        }.filter { it.items.isNotEmpty() }
        WeekendContent(
            sessions.sortedBy { it.startMs },
            // What can be watched now leads, as on F1 TV's "Live & Replays" row: live, then the
            // newest replays, then press conferences and other undated videos in F1 TV's order.
            // Shows still to come follow, in running order.
            videos.filter { it.live } +
                videos.filter { !it.live && !it.upcoming && it.startMs > 0 }.sortedByDescending { it.startMs } +
                videos.filter { !it.live && !it.upcoming && it.startMs <= 0 } +
                videos.filter { it.upcoming }.sortedBy { it.startMs },
            schedule,
            rows,
        )
    }

    /**
     * A season from before F1 TV's race weekends (pre-2018): F1 TV files these as a flat set of
     * full race replays, highlights, reviews and documentaries. Replays first, in F1 TV's order.
     */
    suspend fun seasonVideos(season: Int): List<CatalogItem> = withContext(Dispatchers.IO) {
        val seen = mutableSetOf<Long>()
        val items = search("filter_season" to "$season", "maxResults" to "100").mapNotNull { container ->
            val meta = container.optJSONObject("metadata") ?: return@mapNotNull null
            val subtype = text(meta, "contentSubtype")
            if (text(meta, "contentType") == "BUNDLE" || subtype == "MEETING" || !seen.add(meta.optLong("contentId"))) return@mapNotNull null
            catalogItem(container)?.copy(
                subtitle = subtype.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() },
                year = season,
            )
        }
        items.filter { it.subtitle == "Replay" } + items.filterNot { it.subtitle == "Replay" }
    }

    /**
     * F1 TV's home page. Its top ([HomePage.featured]) is chosen by F1 for the moment: the race
     * replay, highlights and post-race show after a race, say. Rows that need F1 TV's own
     * account features (My List), surveys and links to other series are left out.
     */
    suspend fun home(): HomePage = withContext(Dispatchers.IO) {
        val containers = get(url("2.0", "PAGE/$HOME_PAGE/$tier/$groupId"))
            .getJSONObject("resultObj").optJSONArray("containers") ?: return@withContext HomePage(emptyList(), emptyList())
        var featured = emptyList<CatalogItem>()
        val rows = mutableListOf<CatalogRow>()
        for (i in 0 until containers.length()) {
            val container = containers.getJSONObject(i)
            val retrieve = container.optJSONObject("retrieveItems") ?: continue
            val results = retrieve.optJSONObject("resultObj")?.optJSONArray("containers") ?: continue
            val items = (0 until results.length()).mapNotNull { catalogItem(results.getJSONObject(it)) }
            val label = container.optJSONObject("metadata")?.let { text(it, "label") }.orEmpty()
            val uri = text(retrieve, "uriOriginal")
            when (val layout = text(container, "layout")) {
                "super_hero" -> featured = items.filter { it.pageId == null }
                "horizontal_thumbnail", "vertical_thumbnail", "horizontal_simple_poster" -> {
                    if (items.isEmpty() || label.isBlank() || "MYLIST" in uri || label.contains("Survey", ignoreCase = true)) continue
                    val tag = when {
                        uri.startsWith("/SANDWICH") -> CatalogRow.WEEKEND
                        "objectSubtype=Replay" in uri && "filter_MeetingKey" !in uri -> CatalogRow.ARCHIVE
                        else -> ""
                    }
                    rows += CatalogRow(label, items, posters = layout == "horizontal_simple_poster", tag = tag)
                }
            }
        }
        HomePage(featured, rows)
    }

    /** A show's or documentary's page, by its F1 TV page ID. */
    suspend fun collection(pageId: Int): CollectionPage = withContext(Dispatchers.IO) {
        val containers = get(url("2.0", "PAGE/$pageId/$tier/$groupId"))
            .getJSONObject("resultObj").optJSONArray("containers") ?: return@withContext CollectionPage("", "", null, emptyList())
        var title = ""
        var description = ""
        var hero = emptyList<CatalogItem>()
        val rows = mutableListOf<CatalogRow>()
        for (i in 0 until containers.length()) {
            val container = containers.getJSONObject(i)
            val label = container.optJSONObject("metadata")?.let { text(it, "label") }.orEmpty()
            val results = container.optJSONObject("retrieveItems")?.optJSONObject("resultObj")?.optJSONArray("containers")
            val items = (0 until (results?.length() ?: 0)).mapNotNull { catalogItem(results!!.getJSONObject(it)) }.filter { it.pageId == null }
            when (text(container, "layout")) {
                "title" -> title = label
                "subtitle" -> description = label
                "hero" -> hero = items
                "horizontal_thumbnail", "vertical_thumbnail" -> if (items.isNotEmpty()) rows += CatalogRow(label.ifBlank { "Episodes" }, items)
            }
        }
        // The page's lead videos, unless the rows have them already.
        val listed = rows.flatMap { it.items }.map { it.contentId }.toSet()
        val lead = hero.filter { it.contentId !in listed }
        CollectionPage(title, description, hero.firstOrNull()?.image, (if (lead.isEmpty()) emptyList() else listOf(CatalogRow("Latest", lead))) + rows)
    }

    /** The most watched full race replays from every season, as F1 TV's archive row ranks them. */
    suspend fun archiveRaces(): List<CatalogItem> = withContext(Dispatchers.IO) {
        search(
            "filter_Series" to "Formula 1", "filter_genres" to "Full Race,Race", "filter_objectSubtype" to "Replay",
            "filter_objectType" to "Video", "orderBy" to "shortPeriod", "sortOrder" to "desc", "maxResults" to "100",
        ).mapNotNull(::catalogItem).filterNot { it.title.contains("Kids", ignoreCase = true) }
    }

    /** A season's full race replays, for "last year's race here". */
    suspend fun raceReplays(season: Int): List<CatalogItem> = withContext(Dispatchers.IO) {
        search(
            "filter_Series" to "Formula 1", "filter_genres" to "Full Race,Race", "filter_objectSubtype" to "Replay",
            "filter_objectType" to "Video", "filter_season" to "$season", "maxResults" to "100",
        ).mapNotNull(::catalogItem).filterNot { it.title.contains("Kids", ignoreCase = true) }
    }

    /**
     * One of F1 TV's tiles as something to watch, or as a series page for a show or documentary
     * bundle. Links to other series' pages and surveys aren't.
     */
    private fun catalogItem(container: JSONObject): CatalogItem? {
        val meta = container.optJSONObject("metadata") ?: return null
        val type = text(meta, "contentType")
        if (type == "LAUNCHER") return null
        val pageId = if (type != "BUNDLE") null else container.optJSONArray("actions")?.optJSONObject(0)
            ?.let { PAGE_ID.find(text(it, "uri"))?.groupValues?.get(1)?.toIntOrNull() } ?: return null
        val id = meta.optLong("contentId")
        if (pageId == null && id <= 0) return null
        val emf = meta.optJSONObject("emfAttributes")
        val subtype = text(meta, "contentSubtype")
        val genre = meta.optJSONArray("genres")?.optString(0).orEmpty()
        val start = emf?.optLong("sessionStartDate", 0) ?: 0
        val live = subtype == "LIVE"
        val upcoming = subtype == "LIVE_EVENT" && start > System.currentTimeMillis()
        return CatalogItem(
            contentId = id,
            title = text(meta, "title").trim(),
            subtitle = when {
                live -> "Live"
                upcoming -> sessionTime(start)
                // A race replay's card needs no "Race" under it; its length says enough.
                genre == "Race" || genre == "Full Race" -> null
                genre.isNotEmpty() -> genre
                else -> subtype.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }.ifEmpty { null }
            },
            image = text(meta, "pictureUrl").ifEmpty { null },
            durationSec = meta.optInt("duration"),
            live = live,
            startMs = start,
            upcoming = upcoming,
            kind = subtype,
            genre = genre,
            meeting = emf?.let { text(it, "Meeting_Name") }.orEmpty(),
            year = text(meta, "year").toIntOrNull()
                ?: emf?.let { text(it, "Meeting_Start_Date").take(4).toIntOrNull() } ?: 0,
            pageId = pageId,
            country = emf?.let { text(it, "Meeting_Country_Name") }.orEmpty(),
            circuit = emf?.let { text(it, "Circuit_Name").ifBlank { text(it, "Circuit_Short_Name") } }.orEmpty(),
            locality = emf?.let(::meetingLocality).orEmpty(),
        )
    }

    /** F1 TV's weekend page: its schedule (Formula 1 events) and its rows, by label, in its order. */
    private class WeekendPage(val schedule: List<JSONObject>, val rows: List<Pair<String, List<JSONObject>>>)

    private fun meetingLocality(attributes: JSONObject): String =
        listOf("Meeting_Location", "Meeting_City", "Circuit_Location", "Circuit_City")
            .map { text(attributes, it) }.filter { it.isNotBlank() }.distinct().joinToString(" ")

    private fun String.isArchive() = contains("Archive", ignoreCase = true)

    /** F1 TV's weekend page. F1 Academy rows are left out. */
    private suspend fun weekendPage(pageId: Int): WeekendPage {
        val containers = get(url("2.0", "PAGE/$pageId/$tier/$groupId"))
            .getJSONObject("resultObj").optJSONArray("containers") ?: return WeekendPage(emptyList(), emptyList())
        val schedule = mutableListOf<JSONObject>()
        val rows = mutableListOf<Pair<String, List<JSONObject>>>()
        for (i in 0 until containers.length()) {
            val container = containers.getJSONObject(i)
            val results = container.optJSONObject("retrieveItems")?.optJSONObject("resultObj")
                ?.optJSONArray("containers") ?: continue
            when (text(container, "layout")) {
                "interactive_schedule" -> {
                    val groups = (0 until results.length()).map { results.getJSONObject(it) }
                    val group = groups.firstOrNull { text(it, "eventName") == "FORMULA 1" }
                        ?: groups.firstOrNull { text(it, "eventName") == "ALL" } ?: continue
                    val events = group.optJSONArray("events") ?: continue
                    for (j in 0 until events.length()) schedule += events.getJSONObject(j)
                }
                "horizontal_thumbnail" -> {
                    val label = container.optJSONObject("metadata")?.let { text(it, "label") }.orEmpty()
                    if (label.isBlank() || label.contains("Academy", ignoreCase = true)) continue
                    rows += label to (0 until results.length()).map { results.getJSONObject(it) }
                }
            }
        }
        return WeekendPage(schedule, rows)
    }

    private suspend fun search(vararg params: Pair<String, String>): List<JSONObject> {
        val query = params.joinToString("&") { (k, v) -> "$k=${java.net.URLEncoder.encode(v, "UTF-8")}" }
        val containers = get(url("2.0", "PAGE/SEARCH/VOD/$tier/$groupId") + "?" + query)
            .getJSONObject("resultObj").optJSONArray("containers") ?: return emptyList()
        return (0 until containers.length()).map { containers.getJSONObject(it) }
    }

    private fun packageNames(container: JSONObject): List<String> {
        val variants = container.optJSONArray("platformVariants") ?: return emptyList()
        return (0 until variants.length()).flatMap { i ->
            val packs = variants.getJSONObject(i).optJSONArray("technicalPackages") ?: return@flatMap emptyList()
            (0 until packs.length()).map { packs.getJSONObject(it).optString("packageName") }
        }
    }

    private fun parseDate(iso: String): Long =
        runCatching { java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrDefault(0L)

    suspend fun contentVideo(contentId: Long): VideoInfo {
        currentCoroutineContext().ensureActive()
        val (key, flight) = synchronized(videoLock) {
            if (videoRetired) throw kotlinx.coroutines.CancellationException("Account retired")
            val key = VideoKey(videoGeneration, contentId, platform)
            val flight = videoRequests[key]?.takeUnless { it.result.isCompleted } ?: run {
                val endpoint = "$BASE/$videoVersion/$loginStatus/$LANGUAGE/${key.platform}/ALL/CONTENT/VIDEO/$contentId/$tier/$groupId"
                val headers = entitlementHeader()
                // The request belongs to its subscribers collectively. The
                // final one cancels the read, even if the first has left.
                val work = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
                    readVideo(contentId, endpoint, headers)
                }
                VideoFlight(work).also { videoRequests[key] = it }
            }
            flight.subscribers++
            key to flight
        }
        try {
            val video = flight.result.await()
            currentCoroutineContext().ensureActive()
            synchronized(videoLock) {
                if (key.generation !== videoGeneration || key.platform != platform)
                    throw kotlinx.coroutines.CancellationException("Video request superseded")
            }
            return video
        } finally {
            val last = synchronized(videoLock) {
                flight.subscribers--
                if (flight.subscribers == 0) videoRequests.remove(key, flight)
                flight.subscribers == 0
            }
            if (last) flight.result.cancel()
        }
    }

    private suspend fun readVideo(contentId: Long, endpoint: String, headers: Map<String, String>): VideoInfo {
        val containers = get(endpoint, headers)
            .getJSONObject("resultObj")
            .getJSONArray("containers")
        if (containers.length() == 0) throw IOException("F1 TV has no video for $contentId")

        val container = containers.getJSONObject(0)
        val meta = container.getJSONObject("metadata")
        val streams = meta.optJSONArray("additionalStreams")
        val channels = (0 until (streams?.length() ?: 0)).mapNotNull { i ->
            val stream = streams!!.optJSONObject(i) ?: return@mapNotNull null
            val id = text(stream,"channelId").toIntOrNull()?.takeIf { it >= 0 }
            if (id == null) {
                if (stream.optBoolean("default")) throw IOException("Invalid default channel")
                return@mapNotNull null
            }
            val onboard = text(stream, "type") == "obc"
            Channel(
                title = channelTitle(stream),
                channelId = id,
                isDefault = stream.optBoolean("default"),
                racingNumber = stream.optInt("racingNumber", 0).takeIf { onboard && it > 0 },
                tla = text(stream, "title").takeIf { onboard },
                driverName = text(stream, "driverLastName").ifEmpty { null },
                team = text(stream, "teamName").ifEmpty { null },
                teamColor = text(stream, "hex").ifEmpty { null }
                    ?.let { runCatching { android.graphics.Color.parseColor(it) }.getOrNull() },
            )
        }
        val title = text(meta, "title").ifEmpty { "Content $contentId" }
        // As on the weekend page: sessions sit in a live package; shows filed as sessions don't.
        val isSession = meta.optJSONObject("emfAttributes")?.optString("VideoType") == "meetingSession" &&
            packageNames(container).any { it.endsWith("_Live") }
        return VideoInfo(title, channels, sessionRef(meta, title), isSession)
    }

    /** The keys F1's timing archive files this session under, from the video's event metadata. */
    private fun sessionRef(meta: JSONObject, title: String): SessionRef? {
        val emf = meta.optJSONObject("emfAttributes") ?: return null
        val year = text(meta, "year").toIntOrNull()
            ?: text(emf, "Meeting_Start_Date").take(4).toIntOrNull()
            ?: return null
        return SessionRef(
            year = year,
            meetingKey = text(emf, "MeetingKey").toIntOrNull(),
            sessionKey = text(emf, "MeetingSessionKey").toIntOrNull(),
            circuitKey = text(emf, "CircuitKey").toIntOrNull(),
            meetingName = text(emf, "Meeting_Name"),
            title = title,
            sessionStartUtcMs = text(emf, "sessionStartDate").toLongOrNull()?.takeIf { it > 0L },
        )
    }

    /** One feed in its own play session (`player_bm`) or the authorised Premium multiview session (`player_tm`). */
    suspend fun contentPlay(contentId: Long, channelId: Int?, fallback: Boolean = false): PlayInfo = withContext(Dispatchers.IO) {
        val result = play(contentId, "player_bm", channelId)
        val reportedChannel = text(result, "channelId").toIntOrNull()
        if (channelId != null && reportedChannel != null && channelId != reportedChannel)
            throw IOException("F1 returned a different channel from the one requested")
        resolvePlayOffer(result, result, contentId, channelId, "player_bm", fallback)
    }

    /** The ordinary PLAY form without a channel selector may resolve a legacy catalogue default. */
    internal suspend fun archiveDefaultPlay(contentId: Long, expectedChannelId: Int): PlayInfo? = withContext(Dispatchers.IO) {
        val result = play(contentId, "player_bm", null)
        if (text(result, "channelId").toIntOrNull() != expectedChannelId) return@withContext null
        resolvePlayOffer(result, result, contentId, expectedChannelId, "player_bm", fallback = true)
    }

    /** All channel offers come from one authorised PLAY. Never open extra sessions for preflight. */
    suspend fun multiPlay(contentId: Long, defaultChannelId: Int?): MultiPlay = withContext(Dispatchers.IO) {
        val result = play(contentId, "player_tm", defaultChannelId)
        val reported=text(result,"streamType")
        val license=text(result,"laURL").ifEmpty{text(result,"laUrl")}.ifEmpty{null}
        if(PlaybackOffers.explicitOrdinarySharedResponse(result,reported,license,platform.endsWith("DASH"))) {
            val channel = text(result, "channelId")
            if (channel.isNotBlank() && channel.toIntOrNull() != defaultChannelId)
                throw IOException("F1 returned a different channel from the one requested")
            throw SharedPlayOrdinaryOffer(defaultChannelId,
                resolvePlayOffer(result,result,contentId,defaultChannelId,"player_tm",true))
        }
        val feeds = result.getJSONObject("tme").getJSONArray("feeds")
        if (feeds.length() == 0) throw SharedReplayFeedUnavailable()
        val streams = (0 until feeds.length()).associate { i ->
            val feed = feeds.getJSONObject(i)
            val id = feed.getJSONObject("metadata").getInt("channel_id")
            id to resolvePlayOffer(feed, result, contentId, id, "player_tm", false)
        }
        if (streams.size != feeds.length()) throw IOException("Duplicate channel in F1 camera offer")
        MultiPlay(
            feeds = streams.mapValues { it.value.url },
            licenseUrl = text(result, "laURL").ifEmpty { text(result, "laUrl") }.ifEmpty { null },
            streamType = text(result, "streamType"),
            streamsByChannel = streams,
        ).inspectPreviewGrid(result)
    }

    private fun resolvePlayOffer(
        channel: JSONObject, result: JSONObject, contentId: Long, channelId: Int?, player: String, fallback: Boolean
    ): PlayInfo {
        val reported = text(result, "streamType")
        val offers = PlaybackOffers.read(channel, reported, text(result, "laURL").ifEmpty { text(result, "laUrl") }.ifEmpty { null })
        val selected = PlaybackOffers.preferred(offers, preferDash = platform.endsWith("DASH"))
        val diagnostic = PlaybackOffers.diagnostic(platform, player, contentId, channelId, reported, offers, selected, fallback)
        android.util.Log.i("GrandVisorPlaybackOffer", diagnostic +
            " responseFields=" + result.keys().asSequence().map(PlaybackOffers::safeLabel).sorted().joinToString(",") +
            " feedFields=" + channel.keys().asSequence().map(PlaybackOffers::safeLabel).sorted().joinToString(","))
        if (selected == null) throw IOException("F1 returned no usable offer for channel ${channelId ?: "default"}")
        return PlayInfo(
            url = selected.url,
            licenseUrl = selected.licenseUrl,
            streamType = selected.streamType,
            allowHevcProfileProbe = true,
            profileLabel = channelId?.let { "channel-$it" } ?: "default-channel",
            profileGroup = "content-$contentId",
            requestedPlatform = platform,
            playerType = player,
            offerDiagnostic = diagnostic,
            authorizedHlsCandidateUrl = PlaybackOffers.hlsCandidate(offers)?.url,
            hlsAlternatives = PlaybackOffers.alternatives(offers, selected,
                channelId?.let { "channel-$it" } ?: "default-channel", "content-$contentId"),
        )
    }

    private suspend fun play(contentId: Long, player: String, channelId: Int?): JSONObject {
        val token = ascendon ?: throw IOException("Not signed in")
        val ent = entitlement ?: throw IOException("Not signed in")

        var query = "contentId=$contentId&player=$player"
        if (channelId != null) query += "&channelId=$channelId"

        val headers = mutableMapOf("ascendontoken" to token, "entitlementtoken" to ent)
        // Only the web platforms get the web player's device header; the native apps send their own.
        if (platform.startsWith("WEB")) headers["x-f1-device-info"] = webDeviceInfo()

        return get(url(playVersion, "CONTENT/PLAY") + "?" + query, headers,
            playbackEvidence = "content=$contentId channel=${channelId ?: -1}").getJSONObject("resultObj")
    }

    private suspend fun refreshLocation(): Pair<String,Int> {
        val location = get(url("1.0", "USER/LOCATION"), entitlementHeader())
            .getJSONObject("resultObj")
            .getJSONArray("userLocation")
            .getJSONObject(0)
        return location.getString("entitlement") to location.getInt("groupId")
    }

    /** Mirrors the web app's `x-f1-device-info` header (see f1tv-api's device-info.ts). */
    private fun webDeviceInfo(): String {
        return listOf(
            "device=web",
            "screen=browser",
            "os=android",
            "browser=chrome",
            "browserVersion=$chromeMajor",
            "osVersion=${Build.VERSION.RELEASE}",
            "appVersion=54.2.1",
            "playerVersion=8.212.0",
            "p=$hasMultiview",
            "tms=1",
        ).joinToString(";")
    }

    private fun channelTitle(stream: JSONObject): String {
        val lastName = text(stream, "driverLastName")
        val number = stream.optInt("racingNumber", 0)
        return if (text(stream, "type") == "obc" && lastName.isNotEmpty()) "$number $lastName"
        else text(stream, "title").ifEmpty { "Channel ${stream.optInt("channelId")}" }
    }

    private fun entitlementHeader() = entitlement?.let { mapOf("entitlementtoken" to it) } ?: emptyMap()

    private suspend fun get(url: String, headers: Map<String, String> = emptyMap(),
                            playbackEvidence: String? = null): JSONObject {
        val traceEpoch = playbackEvidence?.let { app.grandvisor.tiled.HevcArchiveTrace.captureEpoch() }
        val startNs = if (traceEpoch != null) System.nanoTime() else 0L
        val conn = openConnection(URL(url))
        val disconnected = java.util.concurrent.atomic.AtomicBoolean(false)
        fun disconnectOwned() {
            if (!disconnected.compareAndSet(false, true)) return
            try { conn.disconnect() } catch (failure: RuntimeException) {
                disconnected.set(false)
                throw failure
            }
        }
        return kotlinx.coroutines.coroutineScope {
        // This child is owned by the request's caller. Cancellation wakes it
        // independently of the blocking IO thread and disconnects the socket.
        val retirement = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { disconnectOwned() }
        }
        try {
            // The API origin is fixed. Never forward account headers through
            // an automatic redirect to a different service.
            if (headers.isNotEmpty()) conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", userAgent)
            headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }

            val code = conn.responseCode
            if (code in 300..399 && headers.isNotEmpty()) throw IOException("Unexpected authenticated API redirect")
            val headersNs = if (traceEpoch != null) System.nanoTime() else 0L
            val body = (if (code < 400) conn.inputStream else conn.errorStream)?.use { input ->
                val declared = conn.contentLengthLong
                if (declared > MAX_RESPONSE_BYTES) throw IOException("F1 TV response exceeds limit")
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_RESPONSE_BYTES - out.size()) throw IOException("F1 TV response exceeds limit")
                    out.write(buffer, 0, count)
                }
                currentCoroutineContext().ensureActive()
                if (declared >= 0L && conn.contentEncoding.isNullOrBlank() && out.size().toLong() < declared)
                    throw java.io.EOFException("Incomplete catalogue response")
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            app.grandvisor.tiled.HevcArchiveTrace.emit("CONTENT_PLAY_HTTP", traceEpoch) {
                "$playbackEvidence status=$code chars=${body.length} headersUs=${(headersNs - startNs) / 1000} " +
                    "totalUs=${(System.nanoTime() - startNs) / 1000} " +
                    "response{${app.grandvisor.tiled.HevcArchiveTrace.headers(conn.headerFields)}}"
            }
            if (code >= 400) {
                val path = when (URL(url).path.substringAfter("/ALL/", "")) {
                    "CONTENT/PLAY" -> "CONTENT/PLAY"
                    "USER/ENTITLEMENT" -> "USER/ENTITLEMENT"
                    "USER/LOCATION" -> "USER/LOCATION"
                    else -> "catalogue"
                }
                val providerCode = runCatching { JSONObject(body).optString("errorDescription") }.getOrNull()
                    ?.takeIf { F1_PROVIDER_ERROR_CODE.matches(it) }
                throw F1TvHttpException(code, path, providerCode)
            }
            currentCoroutineContext().ensureActive()
            JSONObject(body).also { parsed ->
                app.grandvisor.tiled.HevcArchiveTrace.emit("CONTENT_PLAY_SCHEMA", traceEpoch) {
                    "$playbackEvidence ${app.grandvisor.tiled.HevcArchiveTrace.jsonShape(parsed)}"
                }
            }
        } catch (failure: IOException) {
            // disconnect() commonly releases a blocked read by throwing IOE;
            // preserve the caller's cancellation instead of reporting a fake
            // network failure to the obsolete catalogue request.
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            retirement.cancel()
            disconnectOwned()
        }
        }
    }

    /** optString turns JSON null into "null"; this returns "" instead. */
    private fun text(json: JSONObject, key: String) = if (json.isNull(key)) "" else json.optString(key)

    companion object {
        const val BASE = "https://f1tv.formula1.com"
        const val LANGUAGE = "ENG"
        val PLATFORMS = listOf("WEB_DASH", "TABLET_DASH", "MOBILE_DASH", "WEB_HLS")
        private val API_VERSION = Regex("""\d+\.\d+""")
        private val PAGE_ID = Regex("""/PAGE/(\d+)/""")
        /** F1 TV's home page. */
        private const val HOME_PAGE = 395
        // The date as well as the weekday: "Sun 2:00 PM" alone didn't say which Sunday.
        private val SESSION_TIME get() = java.time.format.DateTimeFormatter.ofPattern("EEE, MMM d · h:mm a", java.util.Locale.getDefault())
        internal const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024

        /** F1's image resizer, as the web app and eXViewer call it. */
        fun picture(path: String?, width: Int, height: Int): String? =
            path?.let { "$BASE/image-resizer/image/$it?w=$width&h=$height&q=HI&o=L" }
    }

    private fun sessionTime(epochMs: Long): String = SESSION_TIME.format(
        java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
    )
}
