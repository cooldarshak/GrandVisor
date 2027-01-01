package app.grandvisor.cast.local

import android.content.Context
import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.media3.common.C
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.F1TvApi
import app.grandvisor.Settings
import app.grandvisor.TokenStore
import app.grandvisor.cast.NativeCastFeedLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Content identifiers only. Phone credentials, licence URLs and licence responses are rejected. */
internal data class ReceiverLicenseRequest(val contentId: Long, val channels: List<Int>, val audioChannel: Int) {
    fun encode() = JSONObject().put("contentId", contentId).put("channels", JSONArray(channels)).put("audioChannel", audioChannel)
    companion object {
        fun direct(body: JSONObject, negotiated: Boolean): ReceiverLicenseRequest? {
            val custom = body.optJSONObject("metadata")?.optJSONObject("custom") ?: return null
            if (!custom.optBoolean("pitwallDirect")) return null
            require(negotiated && !body.has("url")) { "The TV resolves its own authorized direct-play URL" }
            return decode(custom.getJSONObject("pitwallLicense")).also {
                require(it.channels.size == 1) { "Direct playback requires one TV-authorized channel" }
            }
        }
        fun decode(j: JSONObject): ReceiverLicenseRequest {
            require(j.keys().asSequence().all { it in setOf("contentId", "channels", "audioChannel") }) { "Unexpected licence request fields" }
            val id = j.getLong("contentId"); require(id > 0)
            val a = j.getJSONArray("channels"); require(a.length() in 1..NativeCastFeedLimit.CURRENT)
            val channels = (0 until a.length()).map { a.getInt(it).also { n -> require(n > 0) } }
            require(channels.distinct().size == channels.size)
            val audio = j.getInt("audioChannel"); require(audio in channels)
            return ReceiverLicenseRequest(id, channels, audio)
        }
    }
}

internal class ReceiverWidevine private constructor(private val drm: FrameworkMediaDrm?,
    val sessions: DefaultDrmSessionManager?, val secureOutput: Boolean,
    val source: app.grandvisor.PlayInfo, val mediaHttp: DefaultHttpDataSource.Factory,
    private val account: PreparedAccount, private val contentId: Long,
    private val network: DefaultNetworkEpochReducer.Snapshot,
    private val grantedChannels: Set<Int>, private val grantedAudioChannel: Int,
) : AutoCloseable {
    override fun close() { drm?.release() }

    fun continuationAccount(nextContentId: Long): PreparedAccount? = account.takeIf {
        sessions != null && contentId == nextContentId && network.known && DefaultNetworkEpoch.snapshot() == network
    }

    /** A provider multi-play grant can already include an unseen camera. Use
     * only the explicit channels with the exact licence from that response. */
    fun coversContinuation(request: ReceiverLicenseRequest): Boolean =
        continuationAccount(request.contentId) != null && request.audioChannel == grantedAudioChannel &&
            request.channels.all(grantedChannels::contains)

    internal class PreparedAccount internal constructor(
        private val api: F1TvApi,
        private val agent: String,
        private val softwareDrm: Boolean,
    ) {
        suspend fun matchesCurrent(context: Context) = withContext(Dispatchers.IO) {
            val settings = Settings.readF1PlaybackSettings(context)
            TokenStore.load(context) == api.ascendon && settings.platform == api.platform && settings.softwareDrm == softwareDrm
        }

        suspend fun requireCurrent(context: Context) {
            require(matchesCurrent(context)) { "The TV playback account or settings changed" }
        }

        fun matchesAccount(other: PreparedAccount): Boolean = api.ascendon == other.api.ascendon &&
            api.platform == other.api.platform && softwareDrm == other.softwareDrm

        /** PLAY can replace the provider session. Call only after the receiver commits to the change. */
        suspend fun authorize(request: ReceiverLicenseRequest, prepareSharedProgramme: Boolean = false): ReceiverWidevine {
            // A shared PLAY may replace a provider session. Callers must opt in
            // only before programme playback begins, never during a camera edit.
            require(!prepareSharedProgramme || request.channels.size == 1)
            val network = DefaultNetworkEpoch.snapshot()
            val offered = if (request.channels.size == 1 && !prepareSharedProgramme) mapOf(request.audioChannel to api.contentPlay(request.contentId, request.audioChannel)) else {
                val play = api.multiPlay(request.contentId, request.audioChannel)
                require(request.channels.all { it in play.feeds }) { "The TV subscription did not authorize every selected channel" }
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "A7_GRID_OFFER route=GRANDVISOR scopeOwner=RECEIVER verdict=${play.previewGrid.verdict} " +
                        "${play.previewGrid.details} motion=UNVERIFIED")
                play.streamsByChannel
            }
            val streams = request.channels.map { offered.getValue(it) }
            val urls = streams.map { it.licenseUrl }
            val sharedGrant = if (prepareSharedProgramme) {
                val channels = ReceiverSharedGrant.channels(request.audioChannel, request.channels,
                    offered.mapValues { it.value.licenseUrl })
                require(channels != null && channels.size > 1) {
                    "The TV's shared programme grant has no eligible additional camera"
                }
                channels
            } else null
            val media = DefaultHttpDataSource.Factory().setUserAgent(agent).setAllowCrossProtocolRedirects(false)
                .setDefaultRequestProperties(mapOf("ascendontoken" to api.ascendon.orEmpty(), "entitlementtoken" to api.entitlement.orEmpty()))
            if (urls.all { it.isNullOrBlank() })
                return ReceiverWidevine(null, null, false, streams.first(), media, this, request.contentId, network,
                    emptySet(), request.audioChannel)
            require(urls.all { !it.isNullOrBlank() } && urls.distinct().size == 1) { "Selected channels do not share the TV's authorized Widevine licence" }
            val sameGrant = sharedGrant ?: offered.filterValues { it.licenseUrl == urls.first() }.keys.toSet()
            val http = DefaultHttpDataSource.Factory().setUserAgent(agent).setAllowCrossProtocolRedirects(false)
            val callback = HttpMediaDrmCallback(urls.first(), http).apply {
                setKeyRequestProperty("ascendontoken", api.ascendon.orEmpty())
                setKeyRequestProperty("entitlementtoken", api.entitlement.orEmpty())
            }
            val drm = FrameworkMediaDrm.newInstance(C.WIDEVINE_UUID)
            try {
                if (softwareDrm) runCatching { drm.setPropertyString("securityLevel", "L3") }
                val level = drm.getPropertyString("securityLevel")?.takeIf { it.isNotBlank() } ?: "UNKNOWN"
                val provider = ExoMediaDrm.Provider { uuid ->
                    require(uuid == C.WIDEVINE_UUID); drm.acquire(); drm
                }
                val sessions = DefaultDrmSessionManager.Builder().setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, provider)
                    .setMultiSession(false).build(callback)
                Log.i("PitwallReceiver", "TV_WIDEVINE_AUTHORIZED content=${request.contentId} channels=${request.channels.size} level=$level credentials=TV_OWNED")
                return ReceiverWidevine(drm, sessions, !level.equals("L3", true), streams.first(), media,
                    this, request.contentId, network, sameGrant, request.audioChannel)
            } catch (error: Throwable) { drm.release(); throw error }
        }
    }

    companion object {
        /** Account validation has no PLAY or licence request and can run while the TV keeps playing. */
        suspend fun prepareAccount(context: Context): PreparedAccount {
            DefaultNetworkEpoch.configure(context)
            val (token, settings) = withContext(Dispatchers.IO) {
                val token = requireNotNull(TokenStore.load(context)) {
                    "Sign in to F1 TV on this TV before receiving protected/live feeds"
                }
                token to Settings.readF1PlaybackSettings(context)
            }
            val agent = WebSettings.getDefaultUserAgent(context).replace("; wv", "")
            val chrome = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.') ?: "140"
            val api = F1TvApi(agent, chrome).also { it.platform = settings.platform }
            api.login(token)
            return PreparedAccount(api, agent, settings.softwareDrm)
        }
    }
}
