package app.grandvisor.tiled

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import app.grandvisor.DiagnosticLogs
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in evidence from metadata already read by playback. Keep URLs, query strings,
 * arbitrary header values, API values and coded samples out of shareable logs. */
@OptIn(UnstableApi::class)
internal object HevcArchiveTrace {
    private val serial = AtomicLong()
    private val headerName = Regex("[a-z][a-z0-9-]{0,47}")
    private val fieldName = Regex("[A-Za-z_][A-Za-z0-9_-]{0,39}")
    private val mediaType = Regex("[a-z0-9.+-]{1,32}/[a-z0-9.+-]{1,48}")
    private val codecList = Regex("[a-zA-Z0-9., _-]{1,96}")
    private val byteExtent = Regex("(bytes[ =])?[0-9]{1,19}-[0-9]{1,19}(/([0-9]{1,19}|\\*))?")
    private val cacheFlag = Regex("(public|private|no-cache|no-store|immutable|must-revalidate|proxy-revalidate|" +
        "(s-maxage|max-age|stale-if-error|stale-while-revalidate)=[0-9]{1,10})")
    private val cacheResult = Regex("hit|miss|bypass|expired|revalidated|dynamic|stale|updating")
    private const val MAX_RECORD_CHARS = 24 * 1024

    fun captureEpoch(): Int? = DiagnosticLogs.benchmarkLogEpoch.takeIf { DiagnosticLogs.recording }
    fun nextId(): Long = serial.incrementAndGet()

    inline fun emit(event: String, epoch: Int? = captureEpoch(), fields: () -> String) {
        if (epoch != null) runCatching { write(epoch, event, fields()) }
    }

    fun write(epoch: Int, event: String, fields: String) {
        if (fields.length <= MAX_RECORD_CHARS)
            DiagnosticLogs.appendMediaEvidence(epoch, "HEVC_ARCHIVE_V1 event=$event elapsedMs=${android.os.SystemClock.elapsedRealtime()} $fields")
        else DiagnosticLogs.appendMediaEvidence(epoch,
            "HEVC_ARCHIVE_V1 event=$event result=RECORD_LIMIT chars=${fields.length}")
    }

    /** Header names and values useful for media transfers. Only recognized values
     * and structures are logged. For example, an ETag is presence-only. */
    fun headers(headers: Map<out String?, List<String>>, responseCode: Int? = null): String {
        val status = responseCode?.takeIf { it in 100..599 }?.toString()
            ?: headers[null]?.firstOrNull()?.takeIf { it.length <= 90 }
            ?.let { Regex("HTTP/[0-9.]+ ([1-5][0-9][0-9])(?: .*|$)").matchEntire(it) }
            ?.groupValues?.get(1)
        val names = mutableSetOf<String>()
        val fields = mutableListOf<String>()
        for ((rawName, values) in headers.entries.take(64)) {
            val name = rawName?.lowercase(Locale.ROOT)?.takeIf(headerName::matches) ?: continue
            names += name
            val safe = values.take(4).flatMap { raw ->
                val value = raw.takeIf { it.length <= 256 }?.trim()?.lowercase(Locale.ROOT)
                    ?: return@flatMap emptyList()
                when (name) {
                    "content-length", "age" -> listOfNotNull(value.toLongOrNull()?.takeIf { it >= 0 }?.toString())
                    "range", "content-range" -> listOf(value).filter(byteExtent::matches)
                    "accept-ranges" -> listOf(value).filter { it == "bytes" || it == "none" }
                    "content-type" -> listOf(value.substringBefore(';').trim()).filter(mediaType::matches)
                    "content-encoding", "transfer-encoding" -> value.split(',').map(String::trim)
                        .filter { it in setOf("identity", "gzip", "br", "deflate", "chunked", "zstd") }
                    "cache-control" -> value.split(',').map(String::trim).filter(cacheFlag::matches)
                    "vary" -> ArchiveResponseFreshness.diagnosticVary(listOf(value))
                    "x-cache", "cf-cache-status" -> listOf(value).filter(cacheResult::matches)
                    "etag" -> listOf(if (value.startsWith("w/")) "weak" else "present")
                    else -> emptyList()
                }
            }
            if (safe.isNotEmpty()) fields += "$name=${safe.joinToString(",") { it.replace(' ', ':') }}"
        }
        return "status=$status names=${names.sorted().joinToString(",")} count=${headers.size} " +
            "values=${fields.sorted().joinToString("|")}"
    }

    fun jsonShape(root: JSONObject): String {
        val fields = sortedSetOf<String>()
        var omitted = false
        var budget = 256
        fun inspect(value: Any?, path: String, depth: Int) {
            if (budget-- <= 0) { omitted = true; return }
            when (value) {
                is JSONObject -> {
                    fields += "$path:object(${value.length()})"
                    if (depth >= 5) { omitted = omitted || value.length() > 0; return }
                    val keys = value.keys().asSequence().take(33).toList()
                    if (keys.size > 32) omitted = true
                    for (key in keys.take(32)) {
                        if (!fieldName.matches(key)) { omitted = true; continue }
                        inspect(value.opt(key), "$path.$key", depth + 1)
                    }
                }
                is JSONArray -> {
                    fields += "$path:array(${value.length()})"
                    if (depth >= 5) { omitted = omitted || value.length() > 0; return }
                    if (value.length() > 8) omitted = true
                    for (i in 0 until minOf(value.length(), 8)) inspect(value.opt(i), "$path[]", depth + 1)
                }
                else -> fields += "$path:" + when (value) {
                    null, JSONObject.NULL -> "null"
                    is Boolean -> "boolean"
                    is Number -> "number"
                    is String -> "string"
                    else -> "other"
                }
            }
        }
        inspect(root, "response", 0)
        return "shape=${fields.joinToString(",")} traversalLimited=$omitted"
    }

    private fun format(f: Format): String =
        "${f.width}x${f.height}/${f.frameRate}/${f.averageBitrate}/${f.peakBitrate}/" +
            "${f.codecs?.takeIf(codecList::matches) ?: "-"}/${f.channelCount}/${f.sampleRate}/" +
            "${f.roleFlags}/${f.selectionFlags}/${f.drmInitData != null}"

    fun master(value: HlsMultivariantPlaylist): String {
        val offered = value.variants.map { it.format }
        // Count only known parsed tags. Never include the payload, URI or arbitrary names.
        val tags = value.tags.take(256)
        val images = tags.count { it.startsWith("#EXT-X-IMAGE-STREAM-INF:") }
        val trick = offered.count { it.roleFlags and androidx.media3.common.C.ROLE_FLAG_TRICK_PLAY != 0 }
        return "variants=${offered.size} audio=${value.audios.size} captions=${value.subtitles.size} " +
            "trickVariants=$trick imageStreamTags=$images masterTagsLimited=${value.tags.size > 256} " +
            "videoRenditions=${value.videos.size} closedCaptions=${value.closedCaptions.size} " +
            "sessionProtection=${value.sessionKeyDrmInitData.isNotEmpty()} independent=${value.hasIndependentSegments} " +
            "formats=${offered.take(128).joinToString("|", transform = ::format)}"
    }

    fun media(value: HlsMediaPlaylist, representation: Format?): String {
        val segments = value.segments
        val tags = value.tags.asSequence().map { it.substringBefore(':') }
            .filter { it.startsWith("#EXT") && it.length <= 56 && it.all { c -> c.isUpperCase() || c.isDigit() || c in "#-" } }
            .groupingBy { it }.eachCount()
        return "format=${representation?.let(::format)} sequence=${value.mediaSequence} durationUs=${value.durationUs} " +
            "targetUs=${value.targetDurationUs} partTargetUs=${value.partTargetDurationUs} " +
            "dateTime=${value.hasProgramDateTime} startUs=${value.startTimeUs} " +
            "endList=${value.hasEndTag} independent=${value.hasIndependentSegments} discontinuity=${value.discontinuitySequence} " +
            "segments=${segments.size} parts=${segments.sumOf { it.parts.size } + value.trailingParts.size} " +
            "minSegmentUs=${segments.minOfOrNull { it.durationUs }} maxSegmentUs=${segments.maxOfOrNull { it.durationUs }} " +
            "mapped=${segments.count { it.initializationSegment != null }} range=${segments.count { it.byteRangeLength >= 0 }} " +
            "gaps=${segments.count { it.hasGapTag }} protected=${value.protectionSchemes != null || segments.any { it.fullSegmentEncryptionKeyUri != null }} " +
            "tags=${tags.entries.joinToString(",") { "${it.key}:${it.value}" }}"
    }

    fun dash(value: DashManifest): String {
        val periodCount = value.getPeriodCount()
        val periods = (0 until minOf(periodCount, 8)).map(value::getPeriod)
        val adaptations = periods.flatMap { it.adaptationSets }
        val descriptors = adaptations.asSequence().take(128).flatMap {
            (it.essentialProperties.asSequence() + it.supplementalProperties.asSequence()).take(32)
        }.map { it.schemeIdUri }.take(512).toList()
        return "dynamic=${value.dynamic} durationMs=${value.durationMs} minBufferMs=${value.minBufferTimeMs} " +
            "spatialDescriptors=${descriptors.count { it == "urn:mpeg:dash:srd:2014" }} " +
            "imageSets=${adaptations.count { it.type == androidx.media3.common.C.TRACK_TYPE_IMAGE }} " +
            "periods=$periodCount inspectedPeriods=${periods.size} startsMs=${periods.joinToString(",") { it.startMs.toString() }} " +
            "formats=${adaptations.asSequence().flatMap { it.representations.asSequence() }.take(128).joinToString("|") { format(it.format) }}"
    }

    fun boxes(report: CmafBoxInspector.Report): String = report.topLevelBoxes.take(32)
        .joinToString(",") { type -> type.takeIf { it.length == 4 && it.all { c -> c in '0'..'9' ||
            c in 'a'..'z' || c in 'A'..'Z' || c == ' ' } } ?: "other" }

    /** Evidence only. A valid in-object reference does not establish CDN range support. */
    fun segmentIndex(bytes: ByteArray): String = runCatching {
        val input = java.nio.ByteBuffer.wrap(bytes)
        fun u32() = input.int.toLong() and 0xffff_ffffL
        repeat(32) {
            if (input.remaining() < 8) return@runCatching "ABSENT"
            val start = input.position()
            val length = u32()
            val type = input.int
            val size = when (length) {
                0L -> (bytes.size - start).toLong()
                1L -> input.long
                else -> length
            }
            require(size in (input.position() - start).toLong()..(bytes.size - start).toLong())
            val end = start + size.toInt()
            if (type == 0x73696478) { // sidx
                input.limit(end)
                val version = input.int ushr 24
                require(version in 0..1)
                val id = u32()
                val scale = u32()
                require(scale > 0)
                var time = if (version == 0) u32() else input.long
                val offset = if (version == 0) u32() else input.long
                require(time >= 0 && offset >= 0)
                var position = Math.addExact(end.toLong(), offset)
                input.short // reserved
                val count = input.short.toInt() and 0xffff
                require(input.remaining() == count * 12)
                val refs = ArrayList<String>(minOf(count, 16))
                repeat(minOf(count, 16)) {
                    val ref = u32()
                    val lengthBytes = ref and 0x7fff_ffff
                    val duration = u32()
                    val sap = u32()
                    val following = Math.addExact(position, lengthBytes)
                    refs.add(
                        "$position:$lengthBytes:$time:$duration:${ref ushr 31}:" +
                            "${sap ushr 31}:${(sap ushr 28) and 7}:${sap and 0x0fff_ffff}:${following <= bytes.size}"
                    )
                    position = following
                    time = Math.addExact(time, duration)
                }
                return@runCatching "id=$id scale=$scale count=$count boxStart=$start boxEnd=$end " +
                    "firstOffset=$offset bodyBytes=${bytes.size} offsets=${refs.joinToString("|")}"
            }
            input.position(end)
        }
        "SCAN_LIMIT"
    }.getOrDefault("INVALID")

    fun initialization(report: CmafBoxInspector.Report): String =
        "boxes=${boxes(report)} tracks=${report.tracks.size} errors=${report.errors.size} " +
            report.tracks.take(4).joinToString(" | ") { track ->
                val config = track.hevcConfiguration
                "track=${track.trackId} scale=${track.timescale} size=${track.width}x${track.height} " +
                    "entry=${track.sampleEntry?.takeIf { fieldName.matches(it) }} protected=${track.encrypted}" +
                    (config?.let {
                        " hvcC=${it.configurationVersion},${it.profileSpace},${it.tierFlag},${it.profileIdc},${it.levelIdc}," +
                            "${it.chromaFormat},${it.bitDepthLuma},${it.bitDepthChroma},${it.parallelismType}," +
                            "${it.nalLengthSize},${it.temporalLayers},${it.temporalIdNested},${it.averageFrameRate},${it.constantFrameRate}" +
                            " compatibility=${it.compatibilityFlags} constraints=${it.constraintIndicatorFlags} " +
                            "segmentation=${it.minSpatialSegmentationIdc} counts=${it.vpsCount},${it.spsCount},${it.ppsCount}" +
                            " fingerprints=${it.parameterSetFingerprints.take(16).joinToString(",")}" +
                            " VPS=${it.vps.firstOrNull()} SPS=${it.sps.firstOrNull()} PPS=${it.pps.firstOrNull()}"
                    } ?: "")
            }

    // Preserve native ticks even at non-integral frame rates. A sync flag is
    // metadata only. The sampled S37 bitstream check identifies eligible IDRs.
    private fun syncTiming(samples: List<CmafBoxInspector.SampleTiming>, scale: Long?): String {
        val marks = ArrayList<Int>(4)
        var count = 0
        var unknown = 0
        samples.forEachIndexed { i, sample ->
            val flags = sample.sampleFlags
            if (flags == null) unknown++
            else if (flags and 0x10000L == 0L) {
                if (marks.size < 32) marks.add(i)
                count++
            }
        }
        fun gapUs(a: Long?, b: Long?): String {
            if (scale == null || scale <= 0 || a == null || b == null) return "?"
            return try {
                (Math.multiplyExact(Math.subtractExact(b, a), 1_000_000L) / scale).toString()
            } catch (_: ArithmeticException) { "?" }
        }
        val ticks = marks.joinToString(",") { index ->
            val sample = samples[index]
            "${sample.decodeTimeTicks ?: "?"}/${sample.presentationTimeTicks ?: "?"}"
        }
        val gaps = marks.zipWithNext { a, b ->
            val from = samples[a]
            val to = samples[b]
            gapUs(from.decodeTimeTicks, to.decodeTimeTicks) + "/" +
                gapUs(from.presentationTimeTicks, to.presentationTimeTicks)
        }
        return "syncIndexes=${marks.joinToString(",")} syncCount=$count syncFlagsUnknown=$unknown " +
            "syncCapped=${count > marks.size} syncDtsPtsTicks=${ticks.ifEmpty { "-" }} " +
            "syncDtsPtsGapsUs=${gaps.joinToString(",").ifEmpty { "-" }} syncScope=CONTAINER_FLAGS"
    }

    fun fragment(fragment: CmafBoxInspector.FragmentMetadata): String {
        val samples = fragment.sampleTimings
        val known = samples.count { it.sampleSizeBytes != null }
        val protected = fragment.sampleEncryptionBoxPresent || fragment.sampleAuxiliarySizesPresent ||
            fragment.sampleAuxiliaryOffsetsPresent || fragment.sampleGroupEncryptionPresent
        return "track=${fragment.trackId} scale=${fragment.timescale} baseDts=${fragment.baseDecodeTimeTicks} " +
            "ticks=${fragment.totalDurationTicks} samples=${fragment.sampleCount} timingComplete=${fragment.timingComplete} " +
            "protected=$protected knownSizes=$known sampleBytes=${samples.sumOf { it.sampleSizeBytes ?: 0 }} " +
            "maxSampleBytes=${samples.maxOfOrNull { it.sampleSizeBytes ?: 0 }} " +
            syncTiming(samples, fragment.timescale) + " " +
            "dtsPts=${samples.firstOrNull()?.decodeTimeTicks}/${samples.firstOrNull()?.presentationTimeTicks}.." +
            "${samples.lastOrNull()?.decodeTimeTicks}/${samples.lastOrNull()?.presentationTimeTicks}"
    }
}
