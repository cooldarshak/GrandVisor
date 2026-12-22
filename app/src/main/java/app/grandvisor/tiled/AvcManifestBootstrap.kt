package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.A4SwitchTiming
import app.grandvisor.VideoQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Only the current PLAY owner's clear offers. Never synthesize a URL or request a key.
 * Manifest admission leaves actual track, cadence and sync proof to the fragment reader. */
internal object AvcManifestBootstrap {
    class NoRendition(val camera: Int, val offers: Int, val unsupportedRates: List<Float>) :
        IllegalStateException("No compatible AVC rendition")

    class MissingVideoInitialization : IllegalArgumentException("AVC playlist has no segment initialization map")

    data class Source(val camera: Int, val url: String, val quality: VideoQuality, val viewportWidth: Int = 0, val viewportHeight: Int = 0) {
        override fun toString() = "Source(camera=$camera, quality=$quality)"
    }

    class Lane(
        val master: HlsMultivariantPlaylist,
        val playlist: HlsMediaPlaylist,
        val size: AvcRenditions.Size,
        /** Zero when the master omitted FRAME-RATE. Never infer rate from EXTINF. */
        val cadenceUs: Long
    )

    private val profile = Regex("avc[13]\\.(?:42|4d|64)[0-9a-f]{4}", RegexOption.IGNORE_CASE)

    /** Media3 can be playing a different authorized variant from the viewport prediction.
     * Anchor TS composition to its actual immutable VOD snapshot. Never shift a playlist
     * to make it appear aligned, or use a URI from another camera or a previous offer. */
    internal class ProgrammeBinding(val lanes: List<Lane>?, val reason: String)

    internal fun bindProgramme(
        lanes: List<Lane>, playing: HlsMediaPlaylist, source: Source,
        activeMaster: HlsMultivariantPlaylist? = null, decodedSize: Pair<Int, Int>? = null,
        active: () -> Boolean
    ): ProgrammeBinding {
        fun decline(reason: String) = ProgrammeBinding(null, reason)
        if (!playing.hasProgramDateTime) return decline("NO_DATE_TIME")
        if (!playing.hasEndTag) return decline("GROWING")
        if (playing.protectionSchemes != null) return decline("PROTECTED")
        val first = lanes.first()
        val predicted = first.playlist
        if (playing.startTimeUs == predicted.startTimeUs && playing.durationUs == predicted.durationUs)
            return ProgrammeBinding(lanes, "EXACT")
        if (!usesTransportStream(playing) || !usesTransportStream(predicted))
            return decline("CONTAINER")
        val master = activeMaster?.takeIf { it.baseUri == source.url } ?: first.master
        val variant = master.variants.singleOrNull {
            it.url.toString() == playing.baseUri && secure(it.url) && eligible(it.format, source.quality)
        } ?: return decline("ACTIVE_VARIANT")
        if (lanes.drop(1).any { it.playlist.baseUri == playing.baseUri })
            return decline("DUPLICATE")
        try {
            checkClearTags(master)
            checkClearTags(playing)
            validate(playing, active, allowTransportStream = true)
        } catch (_: IllegalArgumentException) {
            return decline("INVALID_TIMELINE")
        }
        // Media3's primary playlist tracks the playback clock even when ABR
        // decodes a different rendition. Preserve the chosen video quality,
        // using the primary solely as the UTC origin on the phased route.
        if (decodedSize != null && decodedSize != (variant.format.width to variant.format.height)) {
            if (decodedSize != (first.size.width to first.size.height)) return decline("VIDEO_RENDITION")
            return ProgrammeBinding(lanes, "PRIMARY_CLOCK")
        }
        val period = period(variant.format)
        if (period != 0L && lanes.drop(1).any { it.cadenceUs != 0L && it.cadenceUs != period })
            return decline("CADENCE")
        val replacement = Lane(master, playing, AvcRenditions.Size(variant.format.width,
            variant.format.height, bitrate(variant.format)), period)
        return ProgrammeBinding(listOf(replacement) + lanes.drop(1), "ACTIVE_TRANSPORT")
    }

    suspend fun load(
        sources: List<Source>,
        reader: CmafHttpReader,
        timing: A4SwitchTiming? = null,
        finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
        networkScope: () -> Any? = { null },
        allowTransportStream: Boolean = false,
        active: () -> Boolean
    ): List<Lane> = withContext(Dispatchers.IO) {
        require(sources.size in 2..MAX_AVC_FEEDS)
        val selected = sources.toList()
        require(selected.distinctBy { it.camera }.size == selected.size &&
            selected.distinctBy { it.url }.size == selected.size && selected.all { secure(Uri.parse(it.url)) })
        val initial = mapArchiveFeedsBounded(selected, concurrency = 4) { source ->
            runInterruptible {
                loadLane(source, reader, timing, finiteReuse, networkScope, speculative = false,
                    allowTransportStream = allowTransportStream, active = active)
            }
        }
        check(active())
        require(initial.distinctBy { it.playlist.baseUri }.size == initial.size)
        // Keep the ordinary master + media pipeline parallel. Only an explicit
        // cadence conflict warrants another read. Choose a complete plan before
        // issuing any of those requests, preferring the programme's cadence.
        val rates = initial.map { it.cadenceUs }.filter { it != 0L }.distinct()
        check(active())
        if (rates.size <= 1) {
            requireCompatibleTimelines(initial)
            return@withContext initial
        }
        val plan = requireNotNull(rates.firstNotNullOfOrNull { rate ->
            val variants = initial.mapIndexed { i, lane ->
                val anchor = lane.master.variants.singleOrNull { it.url.toString() == lane.playlist.baseUri }
                    ?: return@firstNotNullOfOrNull null
                if (lane.cadenceUs == rate) anchor else
                    atCadence(selected[i], lane.master, anchor, rate) ?: return@firstNotNullOfOrNull null
            }
            variants.takeIf { it.distinctBy { variant -> variant.url }.size == it.size }
        })
        val lanes = mapArchiveFeedsBounded(initial.indices.toList(), concurrency = 4) { i ->
            val lane = initial[i]
            if (plan[i].url.toString() == lane.playlist.baseUri) lane else runInterruptible {
                readVariant(selected[i], lane.master, plan[i], reader, timing, finiteReuse, networkScope,
                    speculative = false, active = active, allowTransportStream = allowTransportStream)
            }
        }
        val common = lanes.first().cadenceUs
        require(common > 0L && lanes.all { it.cadenceUs == common })
        requireCompatibleTimelines(lanes)
        check(active())
        lanes
    }

    suspend fun loadIncoming(
        sources: List<Source>,
        programme: HlsMediaPlaylist,
        reader: CmafHttpReader,
        timing: A4SwitchTiming?,
        finiteReuse: FiniteArchiveMetadataReuse.Scope,
        networkScope: () -> Any?,
        cadenceUs: Long = 0L,
        active: () -> Boolean
    ): List<Lane> = withContext(Dispatchers.IO) {
        require(sources.size in 1..6 && sources.distinctBy { it.camera }.size == sources.size &&
            sources.distinctBy { it.url }.size == sources.size && sources.all { secure(Uri.parse(it.url)) })
        val lanes = mapArchiveFeedsBounded(sources, concurrency = 2) { source ->
            runInterruptible {
                loadLane(source, reader, timing, finiteReuse, networkScope, speculative = false,
                    active = active, cadenceUs = cadenceUs)
            }
        }
        check(active())
        require(lanes.distinctBy { it.playlist.baseUri }.size == lanes.size)
        require(lanes.all { alignedWith(it.playlist, programme) } &&
            lanes.map { it.cadenceUs }.filter { it != 0L }.distinct().size <= 1)
        lanes
    }

    private fun alignedWith(media: HlsMediaPlaylist, programme: HlsMediaPlaylist): Boolean =
        media.startTimeUs == programme.startTimeUs && media.durationUs == programme.durationUs &&
            media.segments.size == programme.segments.size && media.segments.indices.all {
                media.segments[it].relativeStartTimeUs == programme.segments[it].relativeStartTimeUs &&
                    media.segments[it].durationUs == programme.segments[it].durationUs
            }

    private fun requireCompatibleTimelines(lanes: List<Lane>) {
        val programme = lanes.first().playlist
        val mapless = usesTransportStream(programme)
        require(lanes.all { usesTransportStream(it.playlist) == mapless })
        // Legacy playlists can start at different times and still describe
        // the same programme segment. Locate and validate each actual window
        // by programme date-time before handing it to the decoder.
        if (!mapless) require(lanes.all { alignedWith(it.playlist, programme) })
    }

    // validate() checks that a lane cannot change containers mid-replay.
    fun usesTransportStream(media: HlsMediaPlaylist): Boolean =
        media.segments.firstOrNull()?.initializationSegment == null

    /** Optional, separate audio only. The video owner supplies the original
     * programme-first lane order. An offer proves playlist alignment, never
     * that Media3 has attached or selected a playable track. */
    suspend fun programmeOffers(
        ids: List<Int>, lanes: List<Lane>, commentary: String,
        reader: CmafHttpReader, finiteReuse: FiniteArchiveMetadataReuse.Scope,
        networkScope: () -> Any?, prepared: PreparedArchivePlaylistStore, active: () -> Boolean
    ): Map<Int, Uri> = withContext(Dispatchers.IO) {
        require(ids.size in 1..MAX_AVC_FEEDS && ids.size == lanes.size && ids.distinct().size == ids.size)
        val network = networkScope() ?: return@withContext emptyMap()
        val current = { active() && networkScope() == network }
        val programme = lanes.first().playlist
        val selected = ids.zip(lanes)
        val offers = mapArchiveFeedsBounded(selected, concurrency = 2) { (camera, lane) ->
            runInterruptible {
                if (!current() || !programme.hasEndTag || !programme.hasProgramDateTime ||
                    !lane.playlist.hasEndTag || !lane.playlist.hasProgramDateTime ||
                    !alignedWith(lane.playlist, programme)) return@runInterruptible null
                val url = separateAudio(lane, commentary) ?: return@runInterruptible null
                if (selected.any { (_, source) -> source.playlist.baseUri == url.toString() ||
                        source.master.baseUri == url.toString() }) return@runInterruptible null
                try {
                    read(reader, url, lane.master, current, null, A4SwitchTiming.Role.PROGRAMME,
                        camera, finiteReuse, networkScope, speculative = true, prepared = prepared) { audio ->
                        require(audio is HlsMediaPlaylist)
                        validateSegments(audio, current, requireMap = false)
                        require(ArchiveAudioSelectionPlan.sameTimeline(audio.startTimeUs,
                            programme.startTimeUs, audio.durationUs, programme.durationUs))
                    }
                    if (current() && prepared.isStaged(url)) camera to url else null
                } catch (failure: Exception) {
                    if (Thread.currentThread().isInterrupted ||
                        generateSequence<Throwable>(failure) { it.cause }.take(16).any {
                            it is InterruptedException || it is java.util.concurrent.CancellationException ||
                                it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException
                        }) throw failure
                    // One unavailable commentary must not stop the other
                    // cameras or disturb the installed programme.
                    null
                }
            }
        }
        if (current()) offers.filterNotNull().toMap() else emptyMap()
    }

    private fun separateAudio(lane: Lane, commentary: String): Uri? {
        val master = lane.master
        if (master.sessionKeyDrmInitData.isNotEmpty()) return null
        val anchor = master.variants.singleOrNull { it.url.toString() == lane.playlist.baseUri } ?: return null
        val group = anchor.audioGroupId?.takeIf { it.isNotBlank() } ?: return null
        return master.audios.filter {
            val url = it.url
            it.groupId == group && url != null && secure(url) && it.format.drmInitData == null &&
                master.variants.none { variant -> variant.url == url }
        }.maxWithOrNull(compareBy<HlsMultivariantPlaylist.Rendition> {
            commentary.isNotBlank() && it.format.language.equals(commentary, ignoreCase = true)
        }.thenBy { it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 })?.url
    }

    suspend fun warm(
        source: Source,
        reader: CmafHttpReader,
        finiteReuse: FiniteArchiveMetadataReuse.Scope,
        networkScope: () -> Any?,
        programme: HlsMediaPlaylist? = null,
        cadenceUs: Long = 0L,
        active: () -> Boolean
    ): Lane? = runInterruptible(Dispatchers.IO) {
        require(secure(Uri.parse(source.url)))
        if (programme != null) {
            checkClearTags(programme)
            validate(programme, active)
        }
        val lane = if (source.quality == VideoQuality.AUTO) {
            val master = readMaster(source, reader, null, finiteReuse, networkScope, speculative = true, active = active)
            // A one-rendition offer is independent of viewport. Leave all
            // other Auto choices to the final tile layout.
            val variant = master.variants.singleOrNull { eligible(it.format, source.quality) && secure(it.url) }
                ?: return@runInterruptible null
            val offeredCadence = period(variant.format)
            if (cadenceUs > 0 && offeredCadence > 0 && offeredCadence != cadenceUs) return@runInterruptible null
            readVariant(source, master, variant, reader, null, finiteReuse, networkScope, speculative = true, active = active)
        } else {
            loadLane(source, reader, null, finiteReuse, networkScope, speculative = true, active = active,
                cadenceUs = cadenceUs)
        }
        check(active() && !Thread.currentThread().isInterrupted)
        lane.takeIf { programme == null || alignedWith(it.playlist, programme) }
    }

    private fun readMaster(
        source: Source, reader: CmafHttpReader, timing: A4SwitchTiming?,
        finiteReuse: FiniteArchiveMetadataReuse.Scope?, networkScope: () -> Any?,
        speculative: Boolean, active: () -> Boolean
    ): HlsMultivariantPlaylist {
        val master = read(reader, Uri.parse(source.url), null, active, timing,
            A4SwitchTiming.Role.MASTER, source.camera, finiteReuse, networkScope, speculative)
            as? HlsMultivariantPlaylist ?: error("Expected an AVC master playlist")
        require(master.sessionKeyDrmInitData.isEmpty())
        return master
    }

    private fun loadLane(
        source: Source, reader: CmafHttpReader, timing: A4SwitchTiming?,
        finiteReuse: FiniteArchiveMetadataReuse.Scope?, networkScope: () -> Any?,
        speculative: Boolean, active: () -> Boolean, cadenceUs: Long = 0L,
        allowTransportStream: Boolean = false
    ): Lane {
        require(cadenceUs == 0L || cadenceUs == 20_000L || cadenceUs == 40_000L)
        val master = readMaster(source, reader, timing, finiteReuse, networkScope, speculative, active)
        val anchor = preferred(source, master.variants) ?: run {
            // Report only rates of otherwise admissible AVC offers. Do not
            // log signed URLs or classify incompatible codecs as rate failures.
            val rates = master.variants.filter { secure(it.url) && compatibleVideo(it.format, source.quality) }
                .map { it.format.frameRate }.distinct().sorted().take(8)
            throw NoRendition(source.camera, master.variants.size, rates)
        }
        val step = period(anchor.format)
        // A missing rate still needs measured fragment proof. Never replace
        // an explicitly conflicting rate with an unknown one.
        val variant = if (cadenceUs == 0L || step == cadenceUs) anchor
            else atCadence(source, master, anchor, cadenceUs) ?: requireNotNull(anchor.takeIf { step == 0L })
        return readVariant(source, master, variant, reader, timing, finiteReuse, networkScope, speculative, active,
            allowTransportStream)
    }

    private fun atCadence(source: Source, master: HlsMultivariantPlaylist,
                          anchor: HlsMultivariantPlaylist.Variant, rate: Long): HlsMultivariantPlaylist.Variant? =
        preferred(source, master.variants.filter {
            it.videoGroupId == anchor.videoGroupId && it.audioGroupId == anchor.audioGroupId &&
                it.subtitleGroupId == anchor.subtitleGroupId && it.pathwayId == anchor.pathwayId &&
                it.url != anchor.url && period(it.format) == rate
        })

    private fun preferred(source: Source, variants: List<HlsMultivariantPlaylist.Variant>): HlsMultivariantPlaylist.Variant? {
        val offers = variants.filter { eligible(it.format, source.quality) && secure(it.url) }
        val order = compareBy<HlsMultivariantPlaylist.Variant> { it.format.height }
            .thenBy { it.format.width }.thenBy { bitrate(it.format) }
        // AUTO follows the rendered tile, so a small onboard doesn't
        // reserve a full-screen GOP. Explicit caps retain the best match.
        return (if (source.quality == VideoQuality.AUTO &&
            source.viewportWidth > 0 && source.viewportHeight > 0)
            offers.filter { it.format.width >= source.viewportWidth ||
                it.format.height >= source.viewportHeight }.minWithOrNull(order) else null)
            ?: offers.maxWithOrNull(order)
    }

    fun advertisedCadenceUs(frameRate: Float?) = when (frameRate) {
        50f -> 20_000L
        25f -> 40_000L
        else -> 0L
    }

    private fun period(format: Format) = advertisedCadenceUs(format.frameRate)

    private fun readVariant(
        source: Source, master: HlsMultivariantPlaylist, variant: HlsMultivariantPlaylist.Variant,
        reader: CmafHttpReader, timing: A4SwitchTiming?, finiteReuse: FiniteArchiveMetadataReuse.Scope?,
        networkScope: () -> Any?, speculative: Boolean, active: () -> Boolean,
        allowTransportStream: Boolean = false
    ): Lane {
        val media = read(reader, variant.url, master, active, timing,
            A4SwitchTiming.Role.VIDEO_PLAYLIST, source.camera, finiteReuse, networkScope, speculative) as? HlsMediaPlaylist
            ?: error("Expected a video playlist")
        validate(media, active, allowTransportStream)
        val format = variant.format
        return Lane(master, media, AvcRenditions.Size(format.width, format.height, bitrate(format)), period(format))
    }

    fun secure(uri: Uri) = uri.scheme == "https" && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.fragment == null && '\\' !in uri.toString()

    private fun bitrate(format: Format) = maxOf(format.peakBitrate, format.averageBitrate)

    internal fun readRendition(reader: CmafHttpReader, url: Uri, master: HlsMultivariantPlaylist, camera: Int,
                               finiteReuse: FiniteArchiveMetadataReuse.Scope?, networkScope: () -> Any?,
                               speculative: Boolean, active: () -> Boolean,
                               expires: (Long) -> Unit): HlsMediaPlaylist =
        read(reader, url, master, active, null, A4SwitchTiming.Role.VIDEO_PLAYLIST, camera, finiteReuse,
            networkScope, speculative, freshness = expires) as? HlsMediaPlaylist ?: error("Expected a video playlist")

    fun eligible(f: Format, quality: VideoQuality): Boolean =
        (f.frameRate == Format.NO_VALUE.toFloat() || period(f) != 0L) && compatibleVideo(f, quality)

    private fun compatibleVideo(f: Format, quality: VideoQuality): Boolean {
        if (f.drmInitData != null || f.roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0 ||
            f.width !in 2..minOf(1920, quality.maxWidth) || f.width % 2 != 0 ||
            f.height !in 2..minOf(1080, quality.maxHeight) || f.height % 2 != 0 ||
            bitrate(f) <= 0)
            return false
        val video = f.codecs?.split(',')?.map { it.trim() }
            ?.singleOrNull { MimeTypes.isVideo(MimeTypes.getMediaMimeType(it)) } ?: return false
        return profile.matches(video)
    }

    private fun read(
        reader: CmafHttpReader, url: Uri, master: HlsMultivariantPlaylist?, active: () -> Boolean,
        timing: A4SwitchTiming?, role: A4SwitchTiming.Role, camera: Int,
        finiteReuse: FiniteArchiveMetadataReuse.Scope?, networkScope: () -> Any?, speculative: Boolean,
        prepared: PreparedArchivePlaylistStore? = null,
        freshness: ((Long) -> Unit)? = null,
        validateOffer: ((HlsPlaylist) -> Unit)? = null
    ): HlsPlaylist {
        check(active() && !Thread.currentThread().isInterrupted)
        require(secure(url))
        val network = networkScope()
        val key = FiniteArchiveMetadataReuse.PlaylistKey(url.toString(), master)
        if (network != null) {
            val hit = finiteReuse?.playlistHit(key, speculative = speculative, networkScope = network,
                requireNetworkScope = true, includeRaw = prepared != null)
            try {
                if (hit != null && active() && networkScope() == network && hit.value.baseUri == url.toString() &&
                    (prepared == null || hit.raw != null || prepared.isStaged(url))) {
                    checkClearTags(hit.value)
                    validateOffer?.invoke(hit.value)
                    hit.raw?.let { prepared?.remember(url, it, hit.expiresAtMs, network) }
                    timing?.metadataHit(role)
                    freshness?.invoke(hit.expiresAtMs)
                    return hit.value
                }
            } finally {
                hit?.raw?.fill(0)
            }
        }

        fun open() = reader.read(DataSpec(url), F1HlsFeedCapture.MAX_MANIFEST_BYTES,
            verifyEnd = true, speculative = speculative, trackClearMemory = true, cacheMetadata = true,
            switchRead = timing?.Read(role, lane = camera))
        val response = if (!speculative && finiteReuse != null && network != null) {
            val flights = finiteReuse.metadataFlights() ?: throw java.io.IOException("Archive authorization ended")
            flights.read(url, network, role, null, { networkScope().takeIf { active() } },
                timing, F1HlsFeedCapture.MAX_MANIFEST_BYTES, trackJoinedCopies = true, load = ::open)
        } else open()
        try {
            check(active())
            // The rendition anchor used for later switches is the exact variant URL.
            val resolved = response.uri
            require(secure(resolved) && resolved.host.equals(url.host, ignoreCase = true) &&
                resolved.port == url.port && (master == null || resolved == url))
            val parser = if (master == null) HlsPlaylistParser() else HlsPlaylistParser(master, null)
            val result = parser.parse(response.uri, response.bytes.inputStream())
            checkClearTags(result)
            validateOffer?.invoke(result)
            if (resolved == url && network != null && networkScope() == network && active() &&
                (result is HlsMultivariantPlaylist || result is HlsMediaPlaylist && result.hasEndTag)) {
                prepared?.remember(url, response.bytes, response.metadataExpiresAtMs, network)
                finiteReuse?.rememberPlaylistUntil(key, result, response.metadataExpiresAtMs,
                    warmup = speculative, raw = null, rawScope = network)
            }
            freshness?.invoke(response.metadataExpiresAtMs)
            return result
        } finally {
            response.bytes.fill(0)
            response.closeCharge()
        }
    }

    private fun checkClearTags(playlist: HlsPlaylist) {
        // Android may ignore an unknown key format. Reject the declaration itself.
        require(playlist.tags.none { it.startsWith("#EXT-X-SESSION-KEY:") ||
            it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE" })
    }

    fun validate(media: HlsMediaPlaylist, active: () -> Boolean, allowTransportStream: Boolean = false) {
        val withoutMap = usesTransportStream(media)
        validateSegments(media, active, requireMap = !allowTransportStream || !withoutMap)
        require(!withoutMap || media.segments.none { it.initializationSegment != null })
    }

    private fun validateSegments(media: HlsMediaPlaylist, active: () -> Boolean, requireMap: Boolean) {
        require(media.hasEndTag && media.hasProgramDateTime && media.protectionSchemes == null &&
            media.segments.isNotEmpty() && media.trailingParts.isEmpty())
        fun clear(segment: HlsMediaPlaylist.Segment) {
            require(!segment.hasGapTag && segment.drmInitData == null && segment.encryptionIV == null &&
                segment.fullSegmentEncryptionKeyUri == null && segment.url.isNotBlank() &&
                secure(UriUtil.resolveToUri(media.baseUri, segment.url)))
        }
        var cursor = 0L
        var previous: HlsMediaPlaylist.Segment? = null
        for ((index, segment) in media.segments.withIndex()) {
            if (index % 64 == 0) check(active() && !Thread.currentThread().isInterrupted)
            require(segment.relativeDiscontinuitySequence == 0 && segment.relativeStartTimeUs == cursor &&
                segment.durationUs > 0)
            cursor = Math.addExact(cursor, segment.durationUs)
            clear(segment)
            // Separate HLS audio can be packed AAC without an EXT-X-MAP.
            val map = segment.initializationSegment
            if (requireMap && map == null) throw MissingVideoInitialization()
            if (map != null && map !== previous) clear(map)
            previous = map
        }
        require(cursor == media.durationUs)
        Math.addExact(media.startTimeUs, cursor)
    }
}
