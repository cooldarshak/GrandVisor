package app.grandvisor

import app.grandvisor.tiled.F1DashFeedCapture

/**
 * One entry-point policy for all authorized archive feeds, regardless of the playback
 * backend. We do NOT infer clear media from HLS, or encrypted media from DASH or a
 * licence URL. A candidate is clear only after CMAF init/fragment verification.
 *
 * Alternative URLs are read from the SAME F1 CONTENT/PLAY channel response. We
 * never fetch another channel's playback offer or open an extra PLAY session.
 */
internal object ArchiveCompositionSourcePolicy {
    // Keep the experimental AVC compositor available for separate verification.
    // Verified ordinary AVC offers use independent Media3 decoders in playback.
    const val AVC_SINGLE_DECODER_ENABLED = false

    fun decoderPreference(preferred: DecoderMode, ordinaryAvc: Boolean): DecoderMode =
        if (ordinaryAvc && !AVC_SINGLE_DECODER_ENABLED) DecoderMode.MULTIPLE else preferred

    data class Selection(
        val mayContainClearArchive: Boolean,
        val feeds: List<F1DashFeedCapture.Feed>,
    )

    /** A codec rejection authorizes compatibility mode only for the same
     * selected ordinary HLS offer. A separate trial URL or a protected feed
     * cannot put an entire replay into the compatibility route. */
    fun matchesOrdinaryAvcOffer(sources: List<PlayInfo>, inspected: F1DashFeedCapture.Feed): Boolean =
        sources.all { it.licenseUrl == null && ManifestProtocol.fromUrl(it.url) == ManifestProtocol.HLS } &&
            sources.any { source ->
                source.profileLabel == inspected.label && source.url == inspected.manifestUrl &&
                    source.hlsAlternatives?.forSource(source, source.url).orEmpty() == inspected.alternativeManifestUrls
            }

    // This is the isolated sample export gate only. Ordinary composition
    // still verifies actual init and sample protection independently.
    fun canPreparePlayerProbe(rolling: Boolean, sources: List<PlayInfo>): Boolean =
        !rolling && sources.isNotEmpty() && sources.none { it.licenseUrl != null } &&
            sources.map { it.profileGroup }.distinct().size == 1 &&
            sources.map { it.profileLabel }.distinct().size == sources.size &&
            select(sources).mayContainClearArchive

    private fun authorizedArchiveCandidate(source: PlayInfo): String? =
        source.authorizedHlsCandidateUrl?.takeIf { ManifestProtocol.fromUrl(it) == ManifestProtocol.HLS }
            ?: source.url.takeIf { ManifestProtocol.fromUrl(it) != ManifestProtocol.DASH }

    /** Offer-level check only. Playback must still inspect and admit the media. */
    fun mayContainClearArchive(sources: List<PlayInfo>): Boolean =
        sources.isNotEmpty() && sources.all { authorizedArchiveCandidate(it) != null }

    fun select(sources: List<PlayInfo>, localReplay: Boolean = false): Selection {
        require(sources.isNotEmpty() && sources.map { it.profileGroup }.distinct().size == 1) {
            "Archive composition needs streams from the same authorized session"
        }
        require(sources.map { it.profileLabel }.distinct().size == sources.size) {
            "Archive composition needs distinct authorized channels"
        }
        val candidates = sources.map(::authorizedArchiveCandidate)
        if (candidates.any { it == null }) {
            return Selection(false, sources.map { F1DashFeedCapture.Feed(it.profileLabel, it.url) })
        }
        return Selection(true, sources.indices.map { index ->
            val source = sources[index]
            val url = requireNotNull(candidates[index])
            val alternatives = if (localReplay) source.hlsAlternatives?.forSource(source, url).orEmpty() else emptyList()
            F1DashFeedCapture.Feed(source.profileLabel, url, alternativeManifestUrls = alternatives)
        })
    }
}


/** One short-lived hint from an actual inspected finite HLS rejection.
 * No manifests, payloads, credentials or authorization grants are cached.
 * The rolling capture still independently resolves and validates all media.
 * Identity (not equals) and exact manual rendition choices fence reuse. */
internal class ArchiveRollingRouteHint<T : Any>(private val ttlMs: Long = 20_000L) {
    init { require(ttlMs > 0L) }
    private data class Entry<T>(val contentId: Long, val owners: List<T>,
        val heights: List<Int>, val observedMs: Long)
    private var entry: Entry<T>? = null

    fun remember(contentId: Long, owners: List<T>, heights: List<Int>, nowMs: Long) {
        clear()
        // AUTO can change the selected representation with viewport/headroom.
        // Do not use an old encrypted-rendition observation for a new AUTO pick.
        if (owners.size !in 2..8 || owners.size != heights.size ||
            heights.any { it <= 0 } || nowMs < 0L) return
        entry = Entry(contentId, owners.toList(), heights.toList(), nowMs)
    }

    fun matches(contentId: Long, owners: List<T>, heights: List<Int>, nowMs: Long): Boolean {
        val previous = entry ?: return false
        val matches = previous.contentId == contentId &&
            nowMs >= previous.observedMs && nowMs - previous.observedMs < ttlMs &&
            previous.heights == heights && previous.owners.size == owners.size &&
            previous.owners.indices.all { previous.owners[it] === owners[it] }
        if (!matches) clear()
        return matches
    }

    fun clear() { entry = null }
}
