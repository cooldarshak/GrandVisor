package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import app.grandvisor.OriginRecoveryPriority

/** Worker-owned legacy transport cursors. Each lane holds its displayed parent
 * and the next parent that independently proves its end on the programme clock. */
@OptIn(UnstableApi::class)
internal class AvcPhasedTransport(
    private val reader: CmafHttpReader,
    choices: List<AvcHlsSegments.Choice>,
    private val programmeCamera: Int,
    private val byteBudget: Long,
    private val networkScope: () -> Any?,
    private val active: () -> Boolean,
    private val ownsProgrammeVideo: () -> Boolean = { false },
    programmeOriginUs: Long? = null,
    private val attemptId: Int? = null,
) : AutoCloseable {
    class Window internal constructor(
        val startUs: Long,
        val nextProgrammeUs: Long,
        val programmePts: List<Long>,
        val periodsUs: List<Long>,
        val lanes: List<List<AvcPhasedRows.Picture>>,
        val carry: List<AvcSequenceDecoder.Output>,
        val carryBytes: Long,
        val newGroupCount: Int,
    )

    class TerminalWindow : IllegalArgumentException("Legacy AVC parent has no verified next IDR")

    private data class Extent(
        val index: Int,
        val segment: HlsMediaPlaylist.Segment,
        val startUs: Long,
        val endUs: Long,
    )

    private class Group(
        val startUs: Long,
        val endUs: Long,
        val pictures: List<AvcPhasedRows.Picture>,
    ) {
        var proved = false
    }

    private class Parent(
        val extent: Extent,
        val camera: Int,
        val input: AvcTransportInput.Opened,
        val bytes: Long,
        val groups: List<Group>,
    ) {
        var consumedGroups = 0
            private set

        fun enter(index: Int, active: () -> Boolean): AvcSequenceDecoder.IndependentGroup {
            check(index >= consumedGroups)
            val input = position(input.source, index, consumedGroups, active)
            consumedGroups = index
            return input
        }

        fun probe(index: Int, active: () -> Boolean,
                  verify: (AvcSequenceDecoder.IndependentGroup) -> Unit) {
            input.fork().use { source ->
                verify(position(source, index, 0, active))
                requireConsumed(source, index)
            }
        }

        private fun position(source: AvcArchiveSamples.SampleSource, index: Int, from: Int,
                             active: () -> Boolean): AvcSequenceDecoder.IndependentGroup {
            for (skip in from until index) {
                check(active())
                val group = groups[skip]
                require(source.sampleTrackIndex == 0 && source.sampleTime == group.startUs - extent.startUs)
                repeat(group.pictures.size) { check(source.advance()) }
            }
            val group = groups[index]
            require(source.clear && source.sampleTrackIndex == 0 &&
                source.sampleTime == group.startUs - extent.startUs)
            return AvcSequenceDecoder.IndependentGroup(
                AvcArchiveSamples.Lane(camera, source, 0, extent.startUs),
                group.endUs,
            )
        }

        fun confirm(index: Int) {
            check(index == consumedGroups)
            requireConsumed(input.source, index)
            consumedGroups++
        }

        private fun requireConsumed(source: AvcArchiveSamples.SampleSource, index: Int) {
            val next = groups.getOrNull(index + 1)
            require(if (next == null) source.sampleTrackIndex == -1 else
                source.sampleTrackIndex == 0 && source.sampleTime == next.startUs - extent.startUs)
        }
    }

    private class Lane(val choice: AvcHlsSegments.Choice) {
        val parents = ArrayDeque<Parent>(2)
    }

    private data class GroupRef(val cameraIndex: Int, val parent: Parent, val index: Int) {
        val group get() = parent.groups[index]
    }

    private class Pending(val window: Window, val groups: List<GroupRef>) {
        var started = false
        var complete = 0
    }

    private val lanes = choices.map(::Lane)
    private val programmeIndex = choices.indexOfFirst { it.camera == programmeCamera }
    private val originUs = programmeOriginUs ?: choices.getOrNull(programmeIndex)?.playlist?.startTimeUs ?: -1L
    private val epoch = networkScope()
    private val timingReceipts = AvcHlsSegments.TimingReceipts()
    private val loggedInference = java.util.concurrent.atomic.AtomicBoolean()
    private var residentBytes = 0L
    private var expectedStart: Long? = null
    private var pending: Pending? = null
    @Volatile private var revoked = false

    init {
        require(lanes.size in 2..MAX_AVC_FEEDS && choices.map { it.camera }.distinct().size == lanes.size)
        require(programmeIndex >= 0 && originUs > 0 && epoch != null && byteBudget > 1L)
        require(choices.all {
            val playlist = it.playlist
            playlist.hasEndTag && playlist.hasProgramDateTime && playlist.startTimeUs > 0 &&
                playlist.protectionSchemes == null
        })
    }

    fun isCurrent() = !revoked && active() && networkScope() == epoch

    /** Invalidate from the session owner, then close after the worker makes
     * its final source access. No newly checked read can use a retired lease. */
    fun invalidate() { revoked = true }

    /** Preflight can advance while the programme plays. Keep every valid
     * parent and successor. No decoder may have claimed these cursors yet. */
    suspend fun preload(startUs: Long, workers: Int = 2) {
        check(isCurrent() && pending == null && expectedStart == null)
        require(workers in 1..4)
        // Retire expired parents on the owner before sharing the remaining budget.
        for (lane in lanes) {
            while (lane.parents.isNotEmpty() && lane.parents.first().extent.endUs <= startUs)
                retire(lane.parents.removeFirst())
        }
        // Concurrent readers each own a disjoint part of the existing byte
        // budget. Do not grow the network or memory limits with grid size.
        for (batch in lanes.filter { it.parents.size < 2 }.chunked(workers)) {
            val allowance = (byteBudget - residentBytes) / batch.size
            mapArchiveFeedsBounded(batch, concurrency = batch.size) { lane ->
                kotlinx.coroutines.runInterruptible {
                    provedParent(lane, startUs, allowance)
                    Unit
                }
            }
        }
    }

    fun prepare(startUs: Long, stopUs: Long): Window {
        check(isCurrent() && pending == null && (expectedStart == null || expectedStart == startUs))
        require(startUs in 0 until stopUs)
        try {
            val firstUs = if (expectedStart != null) startUs else {
                val parent = provedParent(lanes[programmeIndex], startUs)
                parent.groups.asSequence().flatMap { it.pictures.asSequence() }
                    .firstOrNull { it.stamp.raceUs >= startUs }?.stamp?.raceUs ?: parent.extent.endUs
            }
            require(firstUs in startUs until stopUs)
            val parents = lanes.map { provedParent(it, firstUs) }
            val frontier = parents.fold(stopUs) { end, parent ->
                // A parent may contain several independent GOPs. Keep each
                // Rust row-planning packet within its per-lane picture cap.
                var count = 0
                var stop = minOf(end, parent.extent.endUs)
                for (group in parent.groups) {
                    if (group.endUs <= firstUs) continue
                    count += group.pictures.size
                    if (count > MAX_WINDOW_PICTURES) {
                        stop = minOf(stop, group.startUs)
                        break
                    }
                }
                stop
            }
            val programme = ArrayList<AvcPhasedRows.Picture>(AvcPhasedRows.MAX_ROWS)
            for (group in parents[programmeIndex].groups) {
                for (picture in group.pictures) {
                    if (picture.stamp.raceUs in firstUs until frontier && programme.size < AvcPhasedRows.MAX_ROWS)
                        programme.add(picture)
                }
            }
            require(programme.firstOrNull()?.stamp?.raceUs == firstUs)
            val last = programme.last()
            val next = last.endUs
            val groupRefs = parents.flatMapIndexed { camera, parent ->
                parent.groups.mapIndexedNotNull { index, group ->
                    if (group.startUs <= last.stamp.raceUs && group.endUs > firstUs)
                        GroupRef(camera, parent, index)
                    else null
                }
            }
            val pictures = parents.indices.map { camera ->
                val refs = groupRefs.filter { it.cameraIndex == camera }
                var decodeOffset = 0
                refs.flatMap { ref ->
                    ref.group.pictures.map { picture ->
                        picture.copy(decodeIndex = Math.addExact(picture.decodeIndex, decodeOffset))
                    }.also { decodeOffset += ref.group.pictures.size }
                }.also { require(it.size in 1..MAX_WINDOW_PICTURES) }
            }
            val carryPictures = if (next >= stopUs) emptyList() else
                pictures.flatten().filter { it.endUs > next && it.stamp.raceUs < stopUs }
            val newGroups = groupRefs.filter { it.index >= it.parent.consumedGroups }
                .sortedBy { it.cameraIndex == programmeIndex }
            val window = Window(firstUs, next, programme.map { it.stamp.raceUs }, parents.map { it.input.plan.cadenceUs }, pictures,
                carryPictures.map { it.stamp }, carryPictures.sumOf { it.i420Bytes }, newGroups.size)
            check(isCurrent())
            pending = Pending(window, newGroups)
            return window
        } catch (failure: Exception) {
            try { close() } catch (retirement: Exception) { failure.addSuppressed(retirement) }
            throw failure
        }
    }

    /** Verify the exact coded groups before committing a decoder handoff. The
     * proof callback consumes one borrowed fork and must complete native pack
     * validation before returning. No playback cursor or byte owner changes. */
    fun probeGroups(window: Window, verify: (AvcSequenceDecoder.IndependentGroup) -> Unit) {
        val plan = checkNotNull(pending)
        check(isCurrent() && plan.window === window && !plan.started)
        for (ref in plan.groups) {
            if (ref.group.proved) continue
            check(isCurrent())
            ref.parent.probe(ref.index, ::isCurrent, verify)
            check(isCurrent())
            ref.group.proved = true
        }
    }

    /** A group is issued once, in coded order within each camera. The optional
     * notification gives the next worker ownership once the last source has
     * entered decoder scratch. Otherwise the caller finishes after iteration. */
    fun groups(window: Window, requireSeparateProbe: Boolean = true,
               onFullyCopied: (() -> Unit)? = null): Sequence<AvcSequenceDecoder.IndependentGroup> = sequence {
        val plan = checkNotNull(pending)
        check(isCurrent() && plan.window === window && !plan.started)
        if (expectedStart == null && requireSeparateProbe) check(plan.groups.all { it.group.proved })
        plan.started = true
        fun notifyCopied() {
            if (onFullyCopied == null) return
            finish(window)
            onFullyCopied()
        }
        for (group in plan.groups) {
            check(isCurrent())
            var copied = false
            fun confirmCopied() {
                check(!copied)
                group.parent.confirm(group.index)
                plan.complete++
                // After ownership passes, resuming the iterator must only
                // inspect this local latch, never the old source cursor.
                copied = true
                if (plan.complete == plan.groups.size) notifyCopied()
            }
            val input = group.parent.enter(group.index, ::isCurrent)
            yield(if (onFullyCopied == null) input else input.copy(onSamplesCopied = ::confirmCopied))
            if (!copied) confirmCopied()
        }
        if (plan.groups.isEmpty()) notifyCopied()
    }

    fun finish(window: Window) {
        val plan = checkNotNull(pending)
        check(isCurrent() && plan.window === window && plan.groups.size == plan.complete)
        expectedStart = window.nextProgrammeUs
        pending = null
    }

    /** Reconsider a startup cut while the ordinary programme still owns the
     * display. No issued cursor can be rewound or rebound. */
    fun abandonPrepared(window: Window) {
        val plan = checkNotNull(pending)
        check(isCurrent() && expectedStart == null && plan.window === window && !plan.started)
        pending = null
    }

    private fun extent(playlist: HlsMediaPlaylist, index: Int): Extent {
        val segment = requireNotNull(playlist.segments.getOrNull(index))
        require(segment.relativeStartTimeUs >= 0 && segment.durationUs in MIN_PARENT_US..MAX_PARENT_US &&
            !segment.hasGapTag && segment.drmInitData == null && segment.fullSegmentEncryptionKeyUri == null &&
            segment.encryptionIV == null && segment.initializationSegment == null &&
            segment.relativeDiscontinuitySequence == 0)
        val start = Math.subtractExact(Math.addExact(playlist.startTimeUs, segment.relativeStartTimeUs), originUs)
        require(start >= 0L)
        return Extent(index, segment, start, Math.addExact(start, segment.durationUs))
    }

    private fun provedParent(lane: Lane, timeUs: Long, allowance: Long? = null): Parent {
        val playlist = lane.choice.playlist
        val time = Math.subtractExact(Math.addExact(originUs, timeUs), playlist.startTimeUs)
        val found = playlist.segments.binarySearchBy(time) { it.relativeStartTimeUs }
        val index = if (found >= 0) found else -found - 2
        val primary = extent(playlist, index)
        require(timeUs in primary.startUs until primary.endUs)
        if (index == playlist.segments.lastIndex) throw TerminalWindow()
        val neighbour = extent(playlist, index + 1)
        require(primary.endUs == neighbour.startUs)
        while (lane.parents.isNotEmpty() && lane.parents.first().extent.index < index) {
            retire(lane.parents.removeFirst())
        }
        require(lane.parents.isEmpty() || lane.parents.first().extent.index == index)
        if (lane.parents.isEmpty()) lane.parents.addLast(load(lane.choice, primary, allowance))
        if (lane.parents.size == 1) lane.parents.addLast(load(lane.choice, neighbour, allowance?.minus(lane.parents.first().bytes)))
        val first = lane.parents.first()
        val following = lane.parents.last()
        require(following.extent.index == index + 1)
        if (!AvcArchiveWindow.continuesTransportClock(first.extent.startUs, first.input.firstPtsUs,
                following.extent.startUs, following.input.firstPtsUs))
            throw AvcTransportInput.Unsupported(AvcTransportInput.Proof.CLOCK_CONTINUITY)
        return first
    }

    private fun load(choice: AvcHlsSegments.Choice, extent: Extent, allowance: Long?): Parent {
        check(isCurrent())
        val segment = extent.segment
        val uri = UriUtil.resolveToUri(choice.playlist.baseUri, segment.url)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
        // Bounded CmafHttpReader can hold at most one chunked response and
        // its exact copy (+1 EOF probe). Demux can hold raw + equally sized
        // access-unit storage. Both peaks use the same exclusive allowance.
        val available = allowance ?: (byteBudget - residentBytes)
        val limit = minOf((available - 1) / 2, F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong())
        require(limit > 0L && segment.byteRangeOffset >= 0L &&
            (segment.byteRangeLength == C.LENGTH_UNSET.toLong() || segment.byteRangeLength in 1..limit))
        val priority = if (ownsProgrammeVideo()) OriginRecoveryPriority.PROGRAMME else OriginRecoveryPriority.PREPARATION
        val response = reader.read(uri, limit.toInt(), segment.byteRangeOffset, segment.byteRangeLength,
            trackClearMemory = true, recoveryPriority = priority,
            programmeSegmentGroup = priority == OriginRecoveryPriority.PROGRAMME)
        var input: AvcTransportInput.Opened? = null
        var handedOff = false
        try {
            check(isCurrent())
            require(response.uri == uri && response.bytes.isNotEmpty())
            val trace = AvcTransportTrace.begin(choice.camera, extent.index, choice.playlist, extent.startUs, true, attemptId)
            val opened = AvcTransportInput.open(response.bytes, extent.endUs - extent.startUs, trace, ::isCurrent)
            input = opened
            val format = opened.source.getTrackFormat(0)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(width in 2..1920 && height in 2..1080 && width % 2 == 0 && height % 2 == 0)
            choice.size?.let { require(it.first == width && it.second == height) }
            val groups = describeGroups(extent, choice.camera, opened, width, height, format)
            check(isCurrent())
            if (opened.inferredColour && loggedInference.compareAndSet(false, true))
                android.util.Log.i("GrandVisorSingleDecoder",
                    "AVC_TRANSPORT_COLOUR mode=HD_SDR_DEFAULT width=$width height=$height")
            timingReceipts.consumed(epoch)
            val size = response.bytes.size.toLong()
            synchronized(this) { residentBytes = Math.addExact(residentBytes, size) }
            handedOff = true
            return Parent(extent, choice.camera, opened, size, groups)
        } catch (error: AvcTransportInput.Unsupported) {
            android.util.Log.i("GrandVisorSingleDecoder",
                "AVC_TRANSPORT_REJECT camera=${choice.camera} segment=${extent.index} " +
                    "proof=${error.proof.name} bytes=${response.bytes.size} " +
                    "durationUs=${extent.endUs - extent.startUs} startUs=${extent.startUs}${error.packetInfo}")
            throw error
        } finally {
            response.bytes.fill(0)
            response.closeCharge()
            if (!handedOff) input?.source?.close()
        }
    }

    private fun describeGroups(extent: Extent, camera: Int, input: AvcTransportInput.Opened,
                               width: Int, height: Int, format: MediaFormat): List<Group> {
        val samples = input.relativePtsInDecodeOrder
        require(samples.size in 2..MAX_PARENT_PICTURES)
        val configuration = requireNotNull(format.getByteBuffer("csd-0")).remaining() +
            requireNotNull(format.getByteBuffer("csd-1")).remaining()
        val wireBudget = AvcArchiveSamples.inputBytes(2) - GVAP_FIXED_BYTES - configuration
        var begin = 0
        val groups = input.plan.groups.map { group ->
            val stop = begin + group.frames
            require(stop <= samples.size && kotlin.math.abs(samples[begin] - group.startUs) <= AvcCadence.CLOCK_TOLERANCE_US && group.sampleWireBytes in 1..wireBudget.toLong())
            val start = Math.addExact(extent.startUs, samples[begin])
            val end = if (stop == samples.size) extent.endUs else Math.addExact(extent.startUs, samples[stop])
            val decodeOrder = (begin until stop).sortedBy { samples[it] }
            val pictures = decodeOrder.mapIndexed { index, coded ->
                val pts = Math.addExact(extent.startUs, samples[coded])
                val next = if (index == decodeOrder.lastIndex) end else
                    Math.addExact(extent.startUs, samples[decodeOrder[index + 1]])
                require(next > pts)
                val stamp = AvcSequenceDecoder.Output(pts, camera, width, height)
                AvcPhasedRows.Picture(stamp, next, coded - begin)
            }
            begin = stop
            Group(start, end, pictures)
        }
        require(begin == samples.size && groups.first().startUs == extent.startUs &&
            groups.last().endUs == extent.endUs && groups.zipWithNext().all { (a, b) -> a.endUs == b.startUs })
        return groups
    }

    private fun retire(parent: Parent) {
        try { parent.input.source.close() } finally { synchronized(this) { residentBytes -= parent.bytes } }
    }

    override fun close() {
        invalidate()
        pending = null
        var failure: Exception? = null
        for (lane in lanes) while (lane.parents.isNotEmpty()) {
            try {
                retire(lane.parents.removeFirst())
            } catch (error: Exception) {
                val first = failure
                if (first == null) failure = error else first.addSuppressed(error)
            }
        }
        check(residentBytes == 0L)
        failure?.let { throw it }
    }

    private companion object {
        const val MAX_WINDOW_PICTURES = AvcCadence.MAX_PHASE_PICTURES
        const val MIN_PARENT_US = 2 * AvcCadence.MIN_US
        const val MAX_PARENT_US = 8_080_000L
        const val MAX_PARENT_PICTURES = (MAX_PARENT_US / AvcCadence.MIN_US).toInt()
        const val GVAP_FIXED_BYTES = 16 + 12 + 8 + 4 // magic/count/end, camera/size, CSD lengths, samples count
    }
}
