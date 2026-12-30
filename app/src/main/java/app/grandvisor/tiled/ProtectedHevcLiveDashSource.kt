package app.grandvisor.tiled

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

/**
 * Publishes the protected CMAF output as one live DASH video representation.
 *
 * The MPD advertises the same CBCS scheme, KID and Widevine PSSH as the source representation.
 * Encrypted sample payloads are passed through untouched. This class never decrypts media or
 * requests a license; the owning FeedPlayer supplies its existing F1 Widevine session manager.
 */
internal object ProtectedHevcComposedDashPackageBuilder {
    private val WIDEVINE_UUID: UUID =
        UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    data class Package(
        val manifest: String,
        val resources: Map<String, ByteArray>,
        val width: Int,
        val height: Int,
        val sampleCount: Int,
        val fragmentCount: Int,
        val startNumber: Long,
        val presentationTimeOffsetTicks: Long,
        val availabilityStartTimeMs: Long,
        val nativeResources: Map<String, NativeFragmentLease> = emptyMap(),
        val sharedHeapResources: Map<String, HeapFragmentLease> = emptyMap(),
        val codedWidth: Int = width,
        val codedHeight: Int = height,
    ) {
        fun zero() {
            resources.values.forEach { it.fill(0) }
            nativeResources.values.forEach { it.close() }
            sharedHeapResources.values.forEach { it.close() }
        }
    }

    fun build(
        window: ProtectedHevcLiveComposition.OutputWindow,
        widevinePssh: ByteArray?,
        presentationTimeOffsetTicks: Long,
        availabilityStartTimeMs: Long,
        clearOutput: Boolean = false,
        /** Transfer ONLY an independently detached OutputWindow into the live publisher. */
        takeOwnership: Boolean = false,
        /** Fully inspect and validate the CMAF/CBCS package without cloning media.
         * Only the actual Media3 publisher may take ownership of its buffers. */
        validationOnly: Boolean = false,
        representationId: String = "grandvisor-protected-grid",
        describeConstantFrameRate: Boolean = false,
    ): Package {
        require(representationId.matches(Regex("[a-zA-Z0-9_-]+")))
        require(!takeOwnership || !validationOnly) {
            "Validation cannot simultaneously transfer protected CMAF ownership"
        }
        val init = window.initializationSegment
        require(init.isNotEmpty()) { "Protected composed init segment is empty" }
        require(window.fragments.isNotEmpty()) { "Protected composed output window is empty" }
        require(presentationTimeOffsetTicks >= 0L && availabilityStartTimeMs > 0L) {
            "Protected composed DASH clock is invalid"
        }

        val initReport = CmafBoxInspector.inspect(init)
        require(initReport.errors.isEmpty() && initReport.initializationSegmentPresent) {
            "Protected composed init is invalid: " + initReport.errors.joinToString("; ")
        }
        require(initReport.tracks.size == 1) {
            "Protected composed DASH requires exactly one track"
        }
        val track = initReport.tracks.single()
        if (clearOutput) {
            require(track.handler == "vide" && track.sampleEntry in setOf("hvc1", "hev1") &&
                !track.encrypted && track.protectionScheme == null && track.trackEncryption == null &&
                !track.sampleEncryptionBoxPresent && !track.sampleAuxiliarySizesPresent &&
                !track.sampleAuxiliaryOffsetsPresent && !track.sampleGroupDescriptionPresent && !track.sampleToGroupPresent) {
                "Clear composed output rejects encrypted tracks and encryption metadata"
            }
        } else {
            require(track.handler == "vide" && track.encrypted && track.sampleEntry == "encv" &&
                track.originalFormat in setOf("hvc1", "hev1") && track.protectionScheme == "cbcs" &&
                track.trackEncryption?.defaultIsProtected == true) {
                "Protected composed DASH requires one encrypted CBCS HEVC track"
            }
        }
        val trackId = requireNotNull(track.trackId) { "Protected composed track ID is missing" }
        val timescale = requireNotNull(track.timescale)
            .takeIf { it > 0L } ?: error("Protected composed media timescale is invalid")
        val width = requireNotNull(track.width).takeIf { it > 0 }
            ?: error("Protected composed video width is invalid")
        val height = requireNotNull(track.height).takeIf { it > 0 }
            ?: error("Protected composed video height is invalid")
        val protectionXml = if (clearOutput) "" else {
            val tenc = requireNotNull(track.trackEncryption)
            require(tenc.defaultKidIdentity != null && tenc.perSampleIvSize in setOf(0, 8, 16)) {
                "Protected composed CBCS defaults are incomplete"
            }
            protectionXml(init, widevinePssh)
        }

        var previousSequence = 0L
        var previousEnd: Long? = null
        var sampleCount = 0
        var totalBytes = init.size.toLong()
        val durations = mutableListOf<Long>()
        val timeline = StringBuilder()
        val urls = StringBuilder()
        val resources = linkedMapOf<String, ByteArray>()
        val pendingNative = linkedMapOf<String, NativeFragmentLease>()
        val pendingHeap = linkedMapOf<String, HeapFragmentLease>()
        var uniformSampleDuration: Long? = null
        var startsWithSap = true
        var rateKnown = describeConstantFrameRate && timescale <= Int.MAX_VALUE
        if (!validationOnly) resources["init.mp4"] = if (takeOwnership) init else init.copyOf()

        window.fragments.forEachIndexed { index, fragment ->
            require(fragment.sequenceNumber in 1..UINT32_MAX &&
                fragment.sequenceNumber > previousSequence) {
                "Protected output fragment sequence is not strictly increasing"
            }
            require(fragment.timescale == timescale && fragment.width == width &&
                fragment.height == height && fragment.baseDecodeTimeTicks >= 0L &&
                fragment.durationTicks > 0L && fragment.sampleCount > 0) {
                "Protected output fragment $index differs from its initialization"
            }
            require(fragment.baseDecodeTimeTicks >= presentationTimeOffsetTicks) {
                "Protected output fragment $index precedes the DASH presentation offset"
            }
            previousEnd?.let { expected ->
                require(fragment.baseDecodeTimeTicks == expected) {
                    "Protected output fragment $index is not decode-time contiguous"
                }
            }
            val report = fragment.inspect(initReport)
            require(report.errors.isEmpty() && !report.initializationSegmentPresent &&
                report.fragments.size == 1) {
                "Protected output fragment $index is invalid: " +
                    report.errors.joinToString("; ")
            }
            val parsed = report.fragments.single()
            require(parsed.trackId == trackId && parsed.sampleCount == fragment.sampleCount) {
                "Composed fragment differs from its initialized track"
            }
            require(parsed.timingComplete && parsed.timescale == timescale &&
                parsed.baseDecodeTimeTicks == fragment.baseDecodeTimeTicks &&
                parsed.totalDurationTicks == fragment.durationTicks &&
                parsed.sampleTimings.size == fragment.sampleCount) { "Composed fragment timeline mismatch" }
            var nextDecode = fragment.baseDecodeTimeTicks
            val firstSample = parsed.sampleTimings.first()
            val firstPresentation = requireNotNull(firstSample.presentationTimeTicks)
            // A dependent first sample or leading pictures cannot be advertised as SAP type 1.
            val flags = firstSample.sampleFlags
            startsWithSap = startsWithSap && flags != null &&
                (flags and 0x03010000L) == 0x02000000L
            for (sample in parsed.sampleTimings) {
                val duration = requireNotNull(sample.durationTicks)
                require(sample.decodeTimeTicks == nextDecode && duration > 0L) {
                    "Composed sample decode sequence is discontinuous"
                }
                nextDecode = Math.addExact(nextDecode, duration)
                if (requireNotNull(sample.presentationTimeTicks) < firstPresentation) startsWithSap = false
            }
            require(nextDecode == Math.addExact(fragment.baseDecodeTimeTicks, fragment.durationTicks))
            if (rateKnown) {
                val duration = uniformSampleDuration ?: parsed.sampleTimings.firstOrNull()?.durationTicks
                rateKnown = duration != null && duration in 1L..Int.MAX_VALUE.toLong() && parsed.timingComplete &&
                    parsed.sampleTimings.size == parsed.sampleCount && parsed.sampleTimings.all { it.durationTicks == duration }
                if (rateKnown) uniformSampleDuration = duration
            }
            if (clearOutput) {
                require(!parsed.sampleEncryptionBoxPresent && !parsed.sampleAuxiliarySizesPresent &&
                    !parsed.sampleAuxiliaryOffsetsPresent && !parsed.sampleGroupDescriptionPresent &&
                    !parsed.sampleToGroupPresent && !parsed.sampleGroupEncryptionPresent) {
                    "Clear composed output rejects fragment encryption metadata"
                }
            } else {
                require(parsed.sampleEncryptionBoxPresent && parsed.sampleEncryptionStructureComplete &&
                    parsed.sampleEncryptionCount == fragment.sampleCount.toLong() &&
                    parsed.subsampleEncryptionSignalled == true && parsed.sampleEncryptionRangesCoverSamples) {
                    "Protected output fragment $index lost its CBCS sample metadata"
                }
            }

            val end = Math.addExact(fragment.baseDecodeTimeTicks, fragment.durationTicks)
            previousEnd = end
            previousSequence = fragment.sequenceNumber
            sampleCount = Math.addExact(sampleCount, fragment.sampleCount)
            totalBytes = Math.addExact(totalBytes, fragment.size.toLong())
            durations += fragment.durationTicks
            timeline.append(
                """<S t="${fragment.baseDecodeTimeTicks}" d="${fragment.durationTicks}"/>"""
            )
            val name = "segment-${fragment.sequenceNumber}.m4s"
            urls.append("""<SegmentURL media="$name"/>""")
            if (!validationOnly) {
                val native = fragment.nativeMedia
                val heap = fragment.sharedHeapMedia
                if (takeOwnership && native != null) pendingNative[name] = native
                else if (takeOwnership && heap != null) pendingHeap[name] = heap
                else resources[name] = if (takeOwnership) fragment.mediaFragment else fragment.copyMediaBytes()
            }
        }

        val first = window.fragments.first()
        val last = window.fragments.last()
        val windowDuration = Math.subtractExact(
            Math.addExact(last.baseDecodeTimeTicks, last.durationTicks),
            first.baseDecodeTimeTicks
        )
        require(windowDuration > 0L) { "Protected output window has no presentation duration" }
        val bandwidth = BigDecimal.valueOf(totalBytes)
            .multiply(BigDecimal.valueOf(8L))
            .multiply(BigDecimal.valueOf(timescale))
            .divide(BigDecimal.valueOf(windowDuration), 0, RoundingMode.CEILING)
            .longValueExactCompat()
            .coerceAtLeast(1L)
        val windowSeconds = isoDuration(windowDuration, timescale)
        val delayTicks = durations.last()
        val delaySeconds = isoDuration(delayTicks, timescale)
        val ast = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(availabilityStartTimeMs))
        val frameRate = uniformSampleDuration?.takeIf { rateKnown }?.let { " frameRate=\"$timescale/$it\"" }.orEmpty()

        val manifest = """<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"
     xmlns:cenc="urn:mpeg:cenc:2013"
     type="dynamic"
     profiles="urn:mpeg:dash:profile:isoff-live:2011"
     availabilityStartTime="$ast"
     minimumUpdatePeriod="PT1S"
     minBufferTime="PT2S"
     timeShiftBufferDepth="PT${windowSeconds}S"
     suggestedPresentationDelay="PT${delaySeconds}S">
  <Period id="protected-hevc-grid" start="PT0S">
    <AdaptationSet id="1" contentType="video" mimeType="video/mp4"
                   segmentAlignment="true" startWithSAP="${if (startsWithSap) 1 else 0}">
      $protectionXml
      <Representation id="$representationId"
                      bandwidth="$bandwidth"
                      codecs="${if (clearOutput) track.sampleEntry else track.originalFormat}"
                      width="$width" height="$height"$frameRate>
        <SegmentList timescale="$timescale"
                     startNumber="${first.sequenceNumber}"
                     presentationTimeOffset="$presentationTimeOffsetTicks">
          <Initialization sourceURL="init.mp4"/>
          <SegmentTimeline>$timeline</SegmentTimeline>
          $urls
        </SegmentList>
      </Representation>
    </AdaptationSet>
  </Period>
</MPD>"""

        if (!validationOnly) resources["manifest.mpd"] = manifest.toByteArray(Charsets.UTF_8)
        // Only retain after all validation succeeds. The store gets its own
        // lease, independent of the caller's cancellation/zero lifecycle.
        val nativeResources = linkedMapOf<String, NativeFragmentLease>()
        val sharedHeapResources = linkedMapOf<String, HeapFragmentLease>()
        try {
            pendingNative.forEach { (name, native) -> nativeResources[name] = native.retain() }
            pendingHeap.forEach { (name, heap) -> sharedHeapResources[name] = heap.retain() }
        } catch (failure: Throwable) {
            nativeResources.values.forEach { it.close() }
            sharedHeapResources.values.forEach { it.close() }
            throw failure
        }
        return Package(
            manifest = manifest,
            resources = resources,
            width = width,
            height = height,
            sampleCount = sampleCount,
            fragmentCount = window.fragments.size,
            startNumber = first.sequenceNumber,
            presentationTimeOffsetTicks = presentationTimeOffsetTicks,
            availabilityStartTimeMs = availabilityStartTimeMs,
            nativeResources = nativeResources, sharedHeapResources = sharedHeapResources,
            codedWidth = track.hevcConfiguration?.sps?.singleOrNull()?.width ?: width,
            codedHeight = track.hevcConfiguration?.sps?.singleOrNull()?.height ?: height,
        )
    }

    /** Shared by the untouched CMAF audio representation in the local receiver manifest. */
    internal fun protectionXml(init: ByteArray, widevinePssh: ByteArray?, scheme: String = "cbcs"): String {
        require(scheme in setOf("cenc", "cbcs"))
        val boxes = ProtectedHevcCmafInitSegmentWriter.signallingBoxes(init)
        val defaultKid = readDefaultKid(init, scheme, boxes)
        val pssh = findWidevinePssh(init, boxes) ?: normalizeWidevinePssh(widevinePssh)
        requireNotNull(pssh) { "Widevine PSSH is missing from the source initialization" }
        val encoded = Base64.getEncoder().encodeToString(pssh)
        pssh.fill(0)
        return """<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="$scheme" cenc:default_KID="$defaultKid"/>
      <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" value="Widevine"><cenc:pssh>$encoded</cenc:pssh></ContentProtection>"""
    }

    /**
     * The default_KID in the composed DASH MPD must come from the validated encv
     * track. In both tenc versions a reserved byte precedes isProtected; version 1
     * also contains a CBCS crypt/skip pattern. Never read the pattern as isProtected.
     */
    internal fun readDefaultKid(init: ByteArray, scheme: String = "cbcs"): String =
        readDefaultKid(init, scheme, ProtectedHevcCmafInitSegmentWriter.signallingBoxes(init))

    private fun readDefaultKid(init: ByteArray, scheme: String,
        boxes: List<ProtectedHevcCmafInitSegmentWriter.Box>): String {
        val report = CmafBoxInspector.inspect(init)
        require(report.errors.isEmpty() && report.initializationSegmentPresent) {
            "Protected DASH initialization is not a validated CMAF init"
        }
        // This method is also used by the untouched CMAF audio representation
        // on Pitwall Cast. Its only track may be encrypted 'enca' with scheme 'cenc'.
        val track = report.tracks.singleOrNull { it.encrypted }
            ?: throw IllegalArgumentException("Protected DASH requires one encrypted track")
        val verified = requireNotNull(track.trackEncryption) {
            "Protected DASH init is missing validated tenc defaults"
        }
        require(scheme in setOf("cenc", "cbcs") &&
            track.protectionScheme == scheme && verified.defaultIsProtected &&
            verified.defaultKidIdentity != null) {
            "Protected DASH init does not contain one verified CBCS key identity"
        }
        val box = boxes.singleOrNull { it.type == "tenc" }
            ?: throw IllegalArgumentException("Protected DASH init has no unambiguous tenc box")
        val payload = box.start + box.header
        require(box.size >= box.header + 23) { "Protected DASH init tenc is truncated" }
        val version = u8(init, payload)
        require(version in 0..1 && (1..3).all { u8(init, payload + it) == 0 }) {
            "Protected DASH init tenc FullBox is unsupported"
        }
        var cursor = payload + 4
        require(u8(init, cursor++) == 0) { "Protected DASH init tenc reserved byte is invalid" }
        val pattern = if (version == 1) {
            require(box.size >= box.header + 24) { "Protected DASH version-1 tenc is truncated" }
            u8(init, cursor++)
        } else 0
        val isProtected = u8(init, cursor++)
        val ivSize = u8(init, cursor++)
        require(isProtected == 1 && ivSize in setOf(0, 8, 16) &&
            verified.version == version && verified.perSampleIvSize == ivSize &&
            verified.cryptByteBlock == (pattern ushr 4) &&
            verified.skipByteBlock == (pattern and 0x0f)) {
            "Protected DASH tenc bytes disagree with verified CMAF track defaults"
        }
        require(cursor <= box.start + box.size - 16) {
            "Protected DASH tenc KID is truncated"
        }
        val kid = init.copyOfRange(cursor, cursor + 16)
        return try {
            require(ProtectedValueFingerprint.fromBytes("kid", kid) ==
                verified.defaultKidIdentity) {
                "Protected DASH KID differs from verified CMAF track identity"
            }
            val hex = kid.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            listOf(hex.substring(0, 8), hex.substring(8, 12),
                hex.substring(12, 16), hex.substring(16, 20),
                hex.substring(20, 32)).joinToString("-")
        } finally {
            kid.fill(0)
        }
    }

    private fun findWidevinePssh(bytes: ByteArray,
        boxes: List<ProtectedHevcCmafInitSegmentWriter.Box>): ByteArray? {
        val systemId = uuidBytes(WIDEVINE_UUID)
        for (box in boxes) {
            if (box.type != "pssh") continue
            val start = box.payloadStart
            require(box.end - start >= 24) { "Truncated PSSH" }
            val version = u8(bytes,start)
            require(version in 0..1 && (1..3).all { u8(bytes,start+it)==0 }) { "Unsupported PSSH header" }
            var cursor = start + 20
            if (version == 1) {
                val count = u32(bytes,cursor)
                cursor += 4
                require(count <= (box.end - cursor) / 16L) { "Invalid PSSH identity count" }
                cursor += count.toInt() * 16
            }
            require(box.end - cursor >= 4 && u32(bytes,cursor) == (box.end - cursor - 4).toLong()) {
                "Invalid PSSH payload length"
            }
            if (systemId.indices.all { bytes[start+4+it] == systemId[it] }) {
                require(box.size <= MAX_PSSH_PAYLOAD)
                return bytes.copyOfRange(box.start,box.end)
            }
        }
        return null
    }

    private fun normalizeWidevinePssh(source: ByteArray?): ByteArray? {
        if (source == null || source.isEmpty()) return null
        require(source.size <= MAX_PSSH_PAYLOAD) { "Source Widevine initialization data is too large" }
        // The caller may supply either a full PSSH sequence or the opaque
        // Widevine payload. Never scan the payload for nested box names.
        if (source.size >= 8 && u32(source,4) == 0x70737368L) {
            return findWidevinePssh(source, ProtectedHevcCmafInitSegmentWriter.signallingBoxes(source))
        }
        val uuid = uuidBytes(WIDEVINE_UUID)
        val body = byteArrayOf(0, 0, 0, 0) + uuid + uint32(source.size.toLong()) + source
        return try {
            uint32(body.size.toLong() + 8L) +
                "pssh".toByteArray(Charsets.US_ASCII) + body
        } finally {
            uuid.fill(0)
            body.fill(0)
        }
    }

    private fun isoDuration(ticks: Long, timescale: Long): String =
        BigDecimal.valueOf(ticks)
            .divide(BigDecimal.valueOf(timescale), 6, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()

    private fun uuidBytes(uuid: UUID): ByteArray {
        val most = uuid.mostSignificantBits
        val least = uuid.leastSignificantBits
        return byteArrayOf(
            (most ushr 56).toByte(), (most ushr 48).toByte(),
            (most ushr 40).toByte(), (most ushr 32).toByte(),
            (most ushr 24).toByte(), (most ushr 16).toByte(),
            (most ushr 8).toByte(), most.toByte(),
            (least ushr 56).toByte(), (least ushr 48).toByte(),
            (least ushr 40).toByte(), (least ushr 32).toByte(),
            (least ushr 24).toByte(), (least ushr 16).toByte(),
            (least ushr 8).toByte(), least.toByte()
        )
    }

    private fun u8(bytes: ByteArray, offset: Int): Int =
        bytes[offset].toInt() and 0xff

    private fun u32(bytes: ByteArray, offset: Int): Long =
        ((u8(bytes, offset).toLong()) shl 24) or
            ((u8(bytes, offset + 1).toLong()) shl 16) or
            ((u8(bytes, offset + 2).toLong()) shl 8) or
            u8(bytes, offset + 3).toLong()

    private fun uint32(value: Long): ByteArray {
        require(value in 0..UINT32_MAX)
        return byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(),
            (value ushr 8).toByte(), value.toByte()
        )
    }

    private const val UINT32_MAX = 0xffff_ffffL
    private const val MAX_PSSH_PAYLOAD = 1024 * 1024
}

/**
 * Atomically publishes validated DASH resources. Each immutable resource owns
 * its own lease count: a slow manifest or fragment reader cannot pin the rest
 * of an obsolete multi-megabyte window. No decrypted data or licence is used.
 */
@OptIn(UnstableApi::class)
internal class ProtectedDashResourceStore(
    private val maxBytes: Long = ProtectedOutputHistoryPolicy.MAX_RETAINED_BYTES + 4L * 1024 * 1024,
    private val maxReaders: Int = 8,
    private val retireLease: (FragmentReadLease) -> Unit = { it.close() },
) {
    init { require(maxBytes > 0 && maxReaders > 0) }
    private class Resource(val heap: ByteArray?, val native: FragmentReadLease?) {
        init { require((heap == null) != (native == null)) }
        val size get() = heap?.size ?: requireNotNull(native).size
        val identity: Any get() = heap ?: requireNotNull(native)
        val backing: Any get() = heap ?: requireNotNull(native).storageIdentity
        fun dispose(retireLease:(FragmentReadLease)->Unit) { heap?.fill(0); native?.let(retireLease) }
        var users = 0
        var retired = false
    }
    private var current = emptyMap<String, Resource>()
    private val retired = mutableSetOf<Resource>()
    private val pinned = mutableSetOf<Resource>()
    private var pinnedBytes = 0L
    private var readerCount = 0
    private var retirementUnconfirmed = false

    class Lease internal constructor(
        private val heap: ByteArray?,
        private val native: FragmentReadLease?,
        private val onClose: () -> Unit
    ) : AutoCloseable {
        // Existing heap-only callers and tests retain this contract. Native
        // Media3 reads use readTo and never materialize an entire fragment.
        val bytes: ByteArray get() = requireNotNull(heap)
        val size: Int get() = heap?.size ?: requireNotNull(native).size
        private var closed = false

        @Synchronized fun readTo(target: ByteArray, offset: Int, start: Int, count: Int) {
            check(!closed)
            require(start >= 0 && count >= 0 && start <= size-count &&
                offset >= 0 && offset <= target.size-count)
            if (heap != null) heap.copyInto(target, offset, start, start+count)
            else requireNotNull(native).readTo(target, offset, start, count)
        }

        @Synchronized override fun close() {
            if (!closed) {
                closed = true
                onClose()
            }
        }
    }

    data class Snapshot(val currentBytes: Long, val retiredReadBytes: Long, val retiredResources: Int,
                        val uniqueHeapBytes: Long, val uniqueNativeLogicalBytes: Long,
                        val retirementUnconfirmed:Boolean)
    @Synchronized fun snapshot(): Snapshot {
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        var heap = 0L
        var native = 0L
        for (resource in current.values + retired) {
            val identity = resource.heap ?: requireNotNull(resource.native).storageIdentity
            if (seen.put(identity, true) != null) continue
            if (resource.native?.nativeBacked == true) native += resource.size else heap += resource.size
        }
        return Snapshot(current.values.sumOf { it.size.toLong() }, retired.sumOf { it.size.toLong() },
            retired.size, heap, native, retirementUnconfirmed)
    }

    private fun recordMemory() {
        val exclusive = (current.values + retired).filter { it.heap != null }
        app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.DASH_EXCLUSIVE,
            exclusive.sumOf { it.size.toLong() }, exclusive.filter { it.users > 0 }.sumOf { it.size.toLong() })
    }
    @Synchronized fun replace(next: ProtectedHevcComposedDashPackageBuilder.Package) {
        check(!retirementUnconfirmed) { "Previous DASH owner retirement is unconfirmed" }
        // The publisher transfers detached, uniquely owned arrays. Reject aliasing
        // before changing the active map; otherwise retiring one name could erase
        // the bytes a different name or in-flight reader still owns.
        val retained: Map<String, FragmentReadLease> = next.nativeResources + next.sharedHeapResources
        require(retained.size == next.nativeResources.size + next.sharedHeapResources.size &&
            next.resources.keys.intersect(retained.keys).isEmpty())
        require(next.resources.values.sumOf { it.size.toLong() } +
            retained.values.sumOf { it.size.toLong() } <= maxBytes) {
            "Protected DASH window exceeds its memory budget"
        }
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        val existing = java.util.IdentityHashMap<Any, Resource>()
        (current.values + retired).forEach { seen[it.identity] = true; existing[it.backing] = it }
        val nextResources = LinkedHashMap<String, Resource>(next.resources.size+retained.size)
        val nextBackings = java.util.IdentityHashMap<Any, Boolean>()
        val redundant = mutableListOf<FragmentReadLease>()
        next.resources.forEach { (name, bytes) ->
            require(seen.put(bytes, true) == null && nextBackings.put(bytes, true) == null) {
                "Protected DASH resource ownership already transferred"
            }
            nextResources[name] = Resource(bytes, null)
        }
        retained.forEach { (name, native) ->
            require(seen.put(native, true) == null && nextBackings.put(native.storageIdentity, true) == null) {
                "Protected DASH native lease ownership already transferred"
            }
            val previous = existing[native.storageIdentity]
            if (previous != null) {
                require(previous.native != null && previous.native !== native && previous.size == native.size)
                nextResources[name] = previous
                redundant += native
            } else nextResources[name] = Resource(null, native)
        }
        // The old window and any retired readers coexist with the candidate
        // until commit. Charge each backing once, even across distinct leases.
        val resident = java.util.IdentityHashMap<Any, Boolean>()
        var total = 0L
        for (resource in current.values + retired + nextResources.values) {
            if (resident.put(resource.backing, true) == null)
                total = Math.addExact(total, resource.size.toLong())
        }
        require(total <= maxBytes) { "DASH publication exceeds the resident memory budget" }
        val previous = current
        val nextSet = nextResources.values.toSet()
        nextSet.forEach { if (it.retired) { retired.remove(it); it.retired = false } }
        current = nextResources
        // Ownership is committed at this point. A failed retirement must not
        // throw back into the publisher and cause it to wipe the new map.
        // Keep exact unconfirmed owners charged and stop subsequent swaps.
        previous.values.filterNot { it in nextSet }.forEach(::retire)
        redundant.forEach { lease ->
            val resource=Resource(null,lease).also { it.retired=true }
            disposeRetired(resource)
        }
        recordMemory()
    }

    @Synchronized fun acquire(name: String): Lease? {
        val resource = current[name] ?: return null
        check(!resource.retired) { "Cannot acquire a retired protected DASH resource" }
        if (readerCount >= maxReaders || (resource.users == 0 && resource.size.toLong() > maxBytes - pinnedBytes)) return null
        if (resource.users++ == 0) { pinned.add(resource); pinnedBytes += resource.size }
        readerCount++
        recordMemory()
        return Lease(resource.heap, resource.native) {
            synchronized(this) {
                check(resource.users > 0) { "Protected DASH lease was released twice" }
                readerCount--
                if (--resource.users == 0) {
                    pinned.remove(resource); pinnedBytes -= resource.size
                    if (resource.retired) {
                        disposeRetired(resource)
                    }
                }
                recordMemory()
            }
        }
    }

    @Synchronized fun close() {
        val previous = current
        current = emptyMap()
        previous.values.forEach(::retire)
        recordMemory()
        check(!retirementUnconfirmed) { "DASH owner retirement is unconfirmed" }
    }

    private fun disposeRetired(resource:Resource) {
        retired.add(resource)
        try {
            resource.dispose(retireLease)
            retired.remove(resource)
        } catch (_: RuntimeException) {
            retirementUnconfirmed=true
            android.util.Log.e("GrandVisorSingleDecoder","DASH_RESOURCE_RETIREMENT_UNCONFIRMED")
        } catch (_: LinkageError) {
            retirementUnconfirmed=true
            android.util.Log.e("GrandVisorSingleDecoder","DASH_RESOURCE_RETIREMENT_UNCONFIRMED")
        }
    }

    private fun retire(resource: Resource) {
        check(!resource.retired) { "Protected DASH resource retired twice" }
        resource.retired = true
        if (resource.users == 0) disposeRetired(resource)
        else retired.add(resource)
    }
}

internal class ProtectedHevcLiveDashSource(private val clearOutput: Boolean = false,
                                          clock: RollingAtlasClock? = null) {
    // Matching protection only admits reuse of the video role. Each new MPD
    // still needs full fragment, capability and DRM validation.
    internal fun matchesRepresentation(installedId: String?): Boolean =
        !released && installedId == codecFormatId

    @Synchronized internal fun canKeepVideoRole(installedId:String?, nextClear:Boolean):Boolean =
        matchesRepresentation(installedId) && clearOutput == nextClear

    internal val codecFormatId = "grandvisor-protected-grid-" + UUID.randomUUID().toString()
    private val resources = ProtectedDashResourceStore()
    private val media3DeliveredBytes=java.util.concurrent.atomic.AtomicLong()
    private var presentationTimeOffsetTicks: Long? = clock?.presentationOffsetTicks
    private var availabilityStartTimeMs: Long? = clock?.availabilityStartMs
    private var clockTimescale: Long? = clock?.timescale

    @Synchronized fun clockAnchor(): RollingAtlasClock = RollingAtlasClock(
        requireNotNull(presentationTimeOffsetTicks), requireNotNull(availabilityStartTimeMs), requireNotNull(clockTimescale))
    @Volatile private var released = false

    @Synchronized
    fun publish(
        window: ProtectedHevcLiveComposition.OutputWindow,
        widevinePssh: ByteArray?
    ) {
        var transferred = false
        var pending: ProtectedHevcComposedDashPackageBuilder.Package? = null
        try {
            check(!released) { "Protected live DASH source is released" }
            val first = window.fragments.firstOrNull()
                ?: throw IllegalArgumentException("No protected output fragments are available")
            val last = window.fragments.last()
            val timescale = first.timescale
            require(timescale > 0L && window.fragments.all { it.timescale == timescale }) {
                "Protected output window changes media timescale"
            }
            require(clockTimescale == null || clockTimescale == timescale) { "Rolling atlas clock timescale changed" }
            val offset = presentationTimeOffsetTicks ?: first.baseDecodeTimeTicks
            val availability = availabilityStartTimeMs ?: run {
                val relativeEnd = Math.subtractExact(
                    Math.addExact(last.baseDecodeTimeTicks, last.durationTicks), offset)
                val elapsedMs = BigDecimal.valueOf(relativeEnd)
                    .multiply(BigDecimal.valueOf(1_000L))
                    .divide(BigDecimal.valueOf(timescale), 0, RoundingMode.HALF_UP)
                    .longValueExactCompat()
                Math.subtractExact(System.currentTimeMillis(), elapsedMs)
            }
            val next = ProtectedHevcComposedDashPackageBuilder.build(
                window = window,
                widevinePssh = widevinePssh,
                presentationTimeOffsetTicks = offset,
                availabilityStartTimeMs = availability,
                clearOutput = clearOutput,
                takeOwnership = true,
                representationId = codecFormatId,
            )
            pending = next
            // No multi-MB copies between validated window and Media3 package.
            // Once published, the resource store is its sole owner and securely
            // zeroes the buffers only when the last reader releases a lease.
            resources.replace(next)
            transferred = true
            presentationTimeOffsetTicks = offset
            availabilityStartTimeMs = availability
            clockTimescale = timescale
            pending = null
            val retained = resources.snapshot()
            android.util.Log.i("GrandVisorSingleDecoder", "PROTECTED_DASH_RESOURCE_BYTES " +
                "currentBytes=${retained.currentBytes} retiredReadBytes=${retained.retiredReadBytes} " +
                "retiredResources=${retained.retiredResources} uniqueHeapBytes=${retained.uniqueHeapBytes} " +
                "uniqueNativeLogicalBytes=${retained.uniqueNativeLogicalBytes} retirementUnconfirmed=${retained.retirementUnconfirmed} media3DeliveredBytesTotal=${media3DeliveredBytes.get()}")
        } finally {
            if (!transferred) {
                pending?.nativeResources?.values?.forEach { it.close() }
                pending?.sharedHeapResources?.values?.forEach { it.close() }
                window.zero()
            } else {
                // Heap ownership transferred exactly as before. Native
                // ownership is independent; release the caller's tokens.
                window.fragments.forEach { it.closeRetained() }
            }
        }
    }

    fun dataSourceFactory(): DataSource.Factory = DataSource.Factory {
        ProtectedResourceDataSource(this)
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        resources.close()
    }

    private fun acquireResource(name: String): ProtectedDashResourceStore.Lease? =
        resources.acquire(name)

    @OptIn(UnstableApi::class)
    private class ProtectedResourceDataSource(
        private val owner: ProtectedHevcLiveDashSource
    ) : DataSource {
        private var currentLease: ProtectedDashResourceStore.Lease? = null
        private var currentPosition = 0
        private var endPosition = 0
        private var currentUri: Uri? = null
        private var delivered=0L

        override fun addTransferListener(transferListener: TransferListener) = Unit

        @Throws(IOException::class)
        override fun open(dataSpec: DataSpec): Long {
            val name = dataSpec.uri.lastPathSegment
                ?: throw IOException("Protected composed DASH request has no resource name")
            val acquired = owner.acquireResource(name)
                ?: throw IOException("Protected composed DASH resource is not in the live window: $name")
            try {
                val size = acquired.size
                val start = dataSpec.position
                if (start < 0L || start > size.toLong()) {
                    throw EOFException("Protected composed byte range starts outside $name")
                }
                val available = size.toLong() - start
                val requested = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
                if (requested < 0L || requested > available || requested > Int.MAX_VALUE.toLong()) {
                    throw EOFException("Protected composed byte range exceeds $name")
                }
                close()
                currentLease = acquired
                currentPosition = start.toInt()
                endPosition = currentPosition + requested.toInt()
                currentUri = dataSpec.uri
                return requested
            } catch (failure: Throwable) {
                acquired.close()
                throw failure
            }
        }

        @Throws(IOException::class)
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > buffer.size - length) {
                throw IndexOutOfBoundsException("Invalid protected DASH read bounds")
            }
            if (length == 0) return 0
            val lease = currentLease ?: throw IOException("Protected DASH data source is not open")
            if (currentPosition >= endPosition) return C.RESULT_END_OF_INPUT
            val count = minOf(length, endPosition - currentPosition)
            lease.readTo(buffer, offset, currentPosition, count)
            delivered+=count
            currentPosition += count
            return count
        }

        override fun getUri(): Uri? = currentUri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun close() {
            if(delivered>0)owner.media3DeliveredBytes.addAndGet(delivered)
            delivered=0
            currentLease?.close()
            currentLease = null
            currentPosition = 0
            endPosition = 0
            currentUri = null
        }
    }
}
