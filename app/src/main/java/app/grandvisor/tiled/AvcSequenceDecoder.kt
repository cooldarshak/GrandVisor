package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Looper
import android.os.SystemClock
import app.grandvisor.PlanA31OwnerTrace
import java.nio.ByteBuffer

/** Worker-confined, single codec output for independently admitted clear AVC groups.
 * Decoder timestamps are output tokens. Only raceUs may drive the playback clock. */
internal object AvcSequenceDecoder {
    data class Output(val raceUs: Long, val camera: Int, val width: Int, val height: Int)
    internal data class Packet(val token: Long, val output: Output, val data: ByteBuffer, val firstInGroup: Boolean)

    class PrimedInput internal constructor(
        internal val start: Long, internal val wire: ByteBuffer
    ) : AutoCloseable {
        private val memory = app.grandvisor.MediaMemoryAccounting.process
        private val kind = app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT
        init { memory.record(this, kind, wire.capacity().toLong()) }
        override fun close() { memory.record(this, kind, 0L) }
    }

    /** Pack the first actual GOP before the existing video decoder is retired.
     * The playback worker consumes this result and reuses its scratch allocation. */
    fun prime(input: List<AvcArchiveSamples.Lane>, laneCapacity: Int, maxWidth: Int,
              maxHeight: Int, budget: Long, active: () -> Boolean, cpu: AvcCpuCounters? = null): PrimedInput {
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(laneCapacity))
        val (start, wire) = cpu.measureCpu(AvcCpuCounters.EXTRACT) { AvcArchiveSamples.read(input, active, scratch) }
        pack(wire, 0L, start, budget, cpu)
        cpu.measureCpu(AvcCpuCounters.UNPACK) { unpack(wire.duplicate(), 0L, start, budget, maxWidth, maxHeight) }
        return PrimedInput(start, wire)
    }

    private fun pack(wire: ByteBuffer, base: Long, start: Long, budget: Long, cpu: AvcCpuCounters?) {
        val written = cpu.measureCpu(AvcCpuCounters.PACK) {
            NativeAvcSequence.packDirect(wire, wire.remaining(), base, start, budget)
        }
        if (written !in 1..wire.capacity()) {
            // On failure the JNI call leaves the input untouched. Log metadata only.
            val phased = wire.limit() >= 20 && wire.getInt(0) == 0x47564150
            val camera = if (phased) wire.getInt(16) else -1
            val code = -written
            val stage = when (code / 1_000_000) {
                1 -> "framing"
                2 -> "sps"
                3 -> "pps"
                4 -> "annex_b"
                5 -> "slice"
                6 -> "picture_units"
                7 -> "timeline_or_budget"
                8 -> "output_capacity"
                else -> "jni"
            }
            android.util.Log.w("GrandVisorSingleDecoder", "AVC_PACK_REJECT stage=$stage camera=$camera " +
                "sample=${code % 1_000_000 / 100 - 1} nal=${code % 100} startUs=$start base=$base " +
                "bytes=${wire.limit()} capacity=${wire.capacity()} budget=$budget")
            throw IllegalArgumentException("AVC packing rejected at $stage")
        }
        wire.limit(written)
    }

    /** Only the decoder's group iterator may probe, after all previous packet slices
     * have been queued. The caller owns the disposable extractors. The subsequent
     * real read clears the same scratch and assigns the live decoder tokens. */
    fun preflightLaterGop(input: List<AvcArchiveSamples.Lane>, primed: PrimedInput,
                          expectedStartUs: Long, expectedEndUs: Long, cadenceUs: Long,
                          maxWidth: Int, maxHeight: Int, budget: Long,
                          active: () -> Boolean, cpu: AvcCpuCounters? = null): Boolean {
        val scratch = primed.wire
        if (!active() || scratch.hasRemaining() || input.size !in 2..MAX_AVC_FEEDS ||
            scratch.capacity() < AvcArchiveSamples.stagingBytes(input.size) ||
            expectedStartUs <= primed.start || expectedEndUs <= expectedStartUs ||
            !AvcCadence.valid(cadenceUs) ||
            maxWidth !in 1..1920 || maxHeight !in 1..1080 || budget <= 0L) return false
        return try {
            val (start, wire) = cpu.measureCpu(AvcCpuCounters.EXTRACT) {
                AvcArchiveSamples.read(input, active, scratch)
            }
            if (start != expectedStartUs || !active()) return false
            // read leaves each clone at its next sync, or all at EOS.
            for (lane in input) {
                if (lane.source.sampleTrackIndex != -1 &&
                    Math.addExact(lane.source.sampleTime, lane.offsetUs) != expectedEndUs) return false
            }
            pack(wire, 0L, start, budget, cpu)
            if (!active()) return false
            val batch = cpu.measureCpu(AvcCpuCounters.UNPACK) {
                unpack(wire, 0L, start, budget, maxWidth, maxHeight)
            }
            active() && batch.matchesProbe(expectedStartUs, expectedEndUs, cadenceUs, input.size) { input[it].camera }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            scratch.position(scratch.limit())
        }
    }

    internal class Batch(val periodUs: Long, val framesPerLane: Int, val nextRaceUs: Long,
                         val packets: List<Packet>) {
        // unpack already checked all packets against each lane's initial IDR.
        internal inline fun matchesProbe(start: Long, end: Long, cadence: Long, lanes: Int,
                                         cameraAt: (Int) -> Int): Boolean {
            if (periodUs != cadence || nextRaceUs != end || packets.size != framesPerLane * lanes) return false
            for (lane in 0 until lanes) {
                val idr = packets[lane * framesPerLane].output
                if (idr.raceUs != start || idr.camera != cameraAt(lane)) return false
            }
            return true
        }
    }

    // Check the receipt against each token as it is read. Decode order can
    // differ from presentation order within a lane, except for the initial IDR.
    internal fun unpack(input: ByteBuffer, base: Long, start: Long, budget: Long,
                        maxWidth: Int, maxHeight: Int, independent: Boolean = false): Batch {
        val signature = if (independent) 0x47565031 else 0x47565131 // GVP1 or GVQ1
        require(input.remaining() >= AvcArchiveSamples.QUEUE_HEADER_BYTES && input.int == signature)
        require(input.long in 1..budget)
        val count = input.int
        val period = input.int.toLong()
        val frames = input.int
        val end = input.long
        require(AvcCadence.valid(period))
        val validLanes = if (independent) 1..1 else 2..MAX_AVC_FEEDS
        require(frames in 2..AvcCadence.MAX_GROUP && count % frames == 0 && count / frames in validLanes)
        require(base in 0..Long.MAX_VALUE - count && start >= 0 && end >= start && AvcCadence.nominal(end - start, frames) == period)
        if (period == 20_000L || period == 40_000L) require(end - start == period * frames)
        val seen = BooleanArray(count)
        val cameras = IntArray(count / frames)
        var first: Output? = null
        val packets = List(count) { index ->
            require(input.remaining() >= 32)
            val token = input.long
            require(token in base until base + count)
            val slot = (token - base).toInt()
            val lane = index / frames
            require(!seen[slot] && slot / frames == lane)
            seen[slot] = true
            val output = Output(input.long, input.int, input.int, input.int)
            require(output.raceUs >= start && AvcCadence.onGrid(output.raceUs - start, end - start, frames, slot % frames))
            if (index % frames == 0) {
                require(slot == index && output.width in 1..maxWidth && output.height in 1..maxHeight)
                for (prior in 0 until lane) require(cameras[prior] != output.camera)
                cameras[lane] = output.camera
                first = output
            } else {
                val owner = requireNotNull(first)
                require(output.camera == owner.camera && output.width == owner.width && output.height == owner.height)
            }
            val length = input.int
            require(length in 1..input.remaining())
            val data = input.slice().apply { limit(length) }
            input.position(input.position() + length)
            Packet(token, output, data, index == 0)
        }
        require(!input.hasRemaining())
        return Batch(period, frames, end, packets)
    }

    /** An epoch owns exactly one decoder, including changes of resolution.
     * The sink gets complete views after the last codec slot has been returned. */
    fun play(groups: Sequence<List<AvcArchiveSamples.Lane>>, maxWidth: Int, maxHeight: Int,
             budget: Long, active: () -> Boolean,
             clock: AvcProgrammeClock? = null, decoderName: String? = null, late: (Long) -> Unit = {},
             owners: AvcCodecOwners = AvcCodecOwners(), codecRate: Int? = null,
             lanes: Int = MAX_AVC_FEEDS, primed: PrimedInput? = null, onCodecGeneration: (Long) -> Unit = {},
             cpu: AvcCpuCounters? = null,
             present: (Long, List<AvcFrameQueue.Frame>) -> Unit) {
        val queue = AvcFrameQueue.mapped(budget, app.grandvisor.MediaMemoryAccounting.process)
        try {
            if (clock == null) {
                decodeRows(groups, maxWidth, maxHeight, budget, active, decoderName, null, queue,
                    owners, codecRate, lanes, primed, onCodecGeneration, cpu, present)
                return
            }
            val pipe = AvcPresentationPipe<ReadyRow>(active)
            pipe.run({
                decodeRows(groups, maxWidth, maxHeight, budget, pipe::running, decoderName, pipe, queue,
                    owners, codecRate, lanes, primed, onCodecGeneration, cpu, present)
            }) { row ->
                if (clock.awaitFrame(row.time, row.period, active)) present(row.time, row.frames)
                else late(row.time)
            }
        } finally { queue.close() }
    }

    private class ReadyRow(val time: Long, val period: Long, val frames: List<AvcFrameQueue.Frame>)

    private fun decodeRows(groups: Sequence<List<AvcArchiveSamples.Lane>>, maxWidth: Int, maxHeight: Int,
                           budget: Long, active: () -> Boolean, decoderName: String?,
                           pipe: AvcPresentationPipe<ReadyRow>?, queue: AvcFrameQueue, owners: AvcCodecOwners,
                           codecRate: Int?, lanes: Int, primed: PrimedInput?,
                           onCodecGeneration: (Long) -> Unit, cpu: AvcCpuCounters?,
                           present: (Long, List<AvcFrameQueue.Frame>) -> Unit) {
        var period = 0L
        var maximumRows = 1
        val largestImage = maxWidth.toLong() * maxHeight * 3 / 2
        val scratch = primed?.wire ?: ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(lanes))
        val charge = Any()
        val memory = app.grandvisor.MediaMemoryAccounting.process
        val kind = app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT
        if (primed == null) memory.record(charge, kind, scratch.capacity().toLong())
        try {
            val compressed = groups.map { lanesInGroup ->
                cpu.measureCpu(AvcCpuCounters.EXTRACT) { AvcArchiveSamples.read(lanesInGroup, active, scratch) }
            }
            decodeBuffers(compressed, maxWidth, maxHeight, budget, active,
                { batch ->
                    check(period == 0L || period == batch.periodUs)
                    period = batch.periodUs
                    maximumRows = batch.framesPerLane
                    queue.register(batch.packets.map { it.output })
                }, { eos ->
                    queue.drain(active, transfer = pipe != null) { time, frames ->
                        if (pipe == null) present(time, frames)
                        else pipe.submit(ReadyRow(time, period, frames))
                    }
                    pipe?.reclaim(if (eos) 1 else maximumRows, { queue.needsSpace(largestImage) }) { queue.recycle(it.frames) }
                }, decoderName, owners, codecRate, primed, scenePlayback = pipe != null,
                onCodecGeneration = onCodecGeneration, cpu = cpu) { stamp, image ->
                queue.receive(stamp) { pixels ->
                    cpu.measureCpu(AvcCpuCounters.I420) { AvcFrameQueue.copyImage(image, pixels) }
                }
                true
            }
            check(queue.empty)
        } finally { if (primed == null) memory.record(charge, kind, 0L) }
    }

    /** Sink consumes each image before returning. Never keep an Android codec slot
     * while waiting for a different camera or for its presentation deadline. */
    fun decode(groups: Sequence<Pair<Long, ByteArray>>, maxWidth: Int, maxHeight: Int,
               budget: Long, active: () -> Boolean,
               register: (List<Output>) -> Unit = {}, afterRelease: (Boolean) -> Unit = {},
               decoderName: String? = null, owners: AvcCodecOwners = AvcCodecOwners(), consume: (Output, Image) -> Unit) {
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.STAGING_BYTES)
        decodeBuffers(groups.map { (start, data) ->
            scratch.clear()
            scratch.put(data)
            scratch.flip()
            start to scratch
        }, maxWidth, maxHeight, budget, active, { batch -> register(batch.packets.map { it.output }) },
            afterRelease, decoderName, owners, null) { stamp, image ->
            consume(stamp, image)
            false
        }
    }

    /** Empty dependencies across cameras are established by independent
     * groups. Their race timestamps can overlap while codec tokens are unique. */
    internal data class IndependentGroup(val lane: AvcArchiveSamples.Lane, val verifiedEndUs: Long,
                                         val onSamplesCopied: (() -> Unit)? = null)

    internal class PackedGroup internal constructor(internal val startUs: Long, internal val batch: Batch,
                                                    internal val bytes: Int)

    // Playback consumes the exact packets that passed native validation. Keep
    // only the bytes in the receipt, and reuse one direct extraction scratch.
    internal fun packIndependent(group: IndependentGroup, scratch: ByteBuffer, maxWidth: Int, maxHeight: Int,
                                 budget: Long, remainingBytes: Long, active: () -> Boolean,
                                 cpu: AvcCpuCounters?): PackedGroup {
        val (start, wire) = cpu.measureCpu(AvcCpuCounters.EXTRACT) {
            AvcArchiveSamples.read(listOf(group.lane), active, scratch, group.verifiedEndUs)
        }
        pack(wire, 0L, start, budget, cpu)
        require(wire.remaining().toLong() <= remainingBytes) { "Packed AVC phase exceeds its input budget" }
        val packed = ByteArray(wire.remaining())
        wire.get(packed)
        val check = cpu.measureCpu(AvcCpuCounters.UNPACK) {
            unpack(ByteBuffer.wrap(packed), 0L, start, budget, maxWidth, maxHeight, independent = true)
        }
        require(check.nextRaceUs == group.verifiedEndUs &&
            check.packets.first().output.camera == group.lane.camera)
        return PackedGroup(start, check, packed.size)
    }

    internal data class PhasedWindow(val plan: AvcPhasedRows.Plan, val intervals: List<AvcPhasedRows.Picture>,
                                     val carry: List<Output>,
                                     val nextProgrammeUs: Long, val groups: List<PackedGroup>)

    internal fun playPhased(windows: Sequence<PhasedWindow>, maxWidth: Int, maxHeight: Int,
                            budget: Long, clock: AvcProgrammeClock, cadenceUs: Long, active: () -> Boolean,
                            late: (Long) -> Unit, decoderName: String, owners: AvcCodecOwners, codecRate: Int,
                            onCodecGeneration: (Long) -> Unit, cpu: AvcCpuCounters?, lookaheadReady: () -> Boolean,
                            present: (Long, List<AvcFrameQueue.Frame>) -> Unit) {
        require(AvcCadence.valid(cadenceUs))
        val account = app.grandvisor.MediaMemoryAccounting.process
        val pipe = AvcPresentationPipe<ReadyRow>(active)
        val presentationLagUs = minOf(100_000L, cadenceUs * 3)
        AvcFrameQueue.mapped(budget, account).use { queue ->
            pipe.runLatest({
                val ownership = PlanA31OwnerTrace.Owner()
                val recycleRow: (ReadyRow) -> Unit = { queue.recycle(it.frames) }
                var generation = 0L
                var firstReceiptUs: Long? = null
                fun recordPhase(programmeUs: Long) {
                    ownership.decision("archive.avc.phase_rows", generation, programmeUs,
                        invoked = true, accepted = true, consumed = true, reference = false, route = "AVC_PHASE_ROWS")
                }
                val packets = windows.flatMap { window ->
                    check(pipe.running())
                    val needed = window.plan.rows.flatMapTo(HashSet()) { it.shown }.apply { addAll(window.carry) }
                    queue.registerPhases(window.plan.rows, window.plan.detachedBytes,
                        window.intervals.filter { it.stamp in needed }, window.nextProgrammeUs,
                        reserveOnCopy = true) {
                        pipe.reclaimOne(recycleRow)
                    }
                    val time = window.plan.rows.first().programmeUs
                    if (generation == 0L) firstReceiptUs = time else recordPhase(time)
                    window.groups.asSequence().map { it.startUs to it.batch }
                }
                decodeBuffers(emptySequence(), maxWidth, maxHeight, budget, pipe::running, {}, {
                    queue.dropExpiredPhaseRows(clock.lastPlayingPositionUs, presentationLagUs, late)
                    queue.drain(pipe::running, transfer = true) { time, frames ->
                        pipe.submit(ReadyRow(time, cadenceUs, frames))
                    }
                    val nextImageBytes = maxWidth.toLong() * maxHeight * 3 / 2
                    pipe.reclaim(AvcPhasedRows.MAX_ROWS, { queue.needsSpace(nextImageBytes) }, recycleRow)
                }, decoderName, owners, codecRate, scenePlayback = true,
                    onCodecGeneration = {
                        generation = it
                        firstReceiptUs?.let(::recordPhase)
                        firstReceiptUs = null
                        onCodecGeneration(it)
                    }, cpu = cpu, independent = true, groupReady = lookaheadReady,
                    preparedIndependent = packets, retainOutput = queue::retainsPhasedPicture) { stamp, image ->
                    queue.receive(stamp) { pixels ->
                        cpu.measureCpu(AvcCpuCounters.I420) { AvcFrameQueue.copyImage(image, pixels) }
                    }
                    true
                }
                pipe.reclaim(1, { false }, recycleRow)
                check(queue.empty)
            }, timeUs = { it.time }, positionUs = { clock.awaitPosition(it.time, active) },
                superseded = { late(it.time) }) { row, positionUs ->
                if (AvcProgrammeClock.inFrame(positionUs, row.time, presentationLagUs)) present(row.time, row.frames)
                else late(row.time)
            }
        }
    }

    internal fun decodeIndependent(groups: Sequence<IndependentGroup>, maxWidth: Int, maxHeight: Int,
                                   budget: Long, active: () -> Boolean, decoderName: String?,
                                   owners: AvcCodecOwners, register: (List<Output>) -> Unit,
                                   afterRelease: (Boolean) -> Unit, consume: (Output, Image) -> Unit) {
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(2))
        val account = app.grandvisor.MediaMemoryAccounting.process
        val charge = Any()
        account.record(charge, app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT, scratch.capacity().toLong())
        try {
            decodeBuffers(groups.map {
                AvcArchiveSamples.read(listOf(it.lane), active, scratch, independentEndUs = it.verifiedEndUs)
            },
                maxWidth, maxHeight, budget, active, { register(it.packets.map(Packet::output)) }, afterRelease,
                decoderName, owners, null, independent = true) { stamp, image ->
                consume(stamp, image)
                false
            }
        } finally {
            account.record(charge, app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT, 0)
        }
    }

    private fun decodeBuffers(groups: Sequence<Pair<Long, ByteBuffer>>, maxWidth: Int, maxHeight: Int,
               budget: Long, active: () -> Boolean, register: (Batch) -> Unit,
               afterRelease: (Boolean) -> Unit, decoderName: String?, owners: AvcCodecOwners, codecRate: Int?,
               primed: PrimedInput? = null,
               scenePlayback: Boolean = false,
               onCodecGeneration: (Long) -> Unit = {}, cpu: AvcCpuCounters? = null,
               independent: Boolean = false,
               groupReady: () -> Boolean = { true },
               preparedIndependent: Sequence<Pair<Long, Batch>>? = null,
               retainOutput: (Output) -> Boolean = { true },
               consume: (Output, Image) -> Boolean) {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(maxWidth in 1..1920 && maxHeight in 1..1080 && budget > 0)
        var nextToken = 0L
        var expectedStart: Long? = null
        var roundingUs = 0L
        var packetsInGroup = 0
        val laneEnds = if (independent) hashMapOf<Int, Long>() else null
        val pending = HashMap<Long, Output>()
        check(preparedIndependent == null || independent && primed == null)
        val input = sequence {
            if (primed != null) yield(primed.start to primed.wire)
            yieldAll(groups)
        }
        val batches = preparedIndependent ?: input.map { (start, wire) ->
            check(active() && (expectedStart == null || kotlin.math.abs(start - requireNotNull(expectedStart)) <= roundingUs))
            check(wire.position() == 0 && wire.isDirect && !wire.isReadOnly)
            if (primed == null || nextToken != 0L) {
                pack(wire, nextToken, start, budget, cpu)
            }
            start to cpu.measureCpu(AvcCpuCounters.UNPACK) {
                unpack(wire, nextToken, start, budget, maxWidth, maxHeight, independent)
            }
        }
        val packets = batches.flatMap { (start, group) ->
            check(active())
            if (laneEnds == null) {
                expectedStart = group.nextRaceUs
                // Only an inferred, fractional aligned end can round across a tick.
                // Verified phase boundaries and explicit handoff probes stay exact.
                roundingUs = if (group.periodUs == 20_000L || group.periodUs == 40_000L) 0L else 1L
            } else {
                val lane = group.packets.first().output.camera
                val previousEnd = laneEnds.put(lane, group.nextRaceUs)
                require(laneEnds.size <= MAX_AVC_FEEDS && (previousEnd == null || previousEnd == start))
            }
            register(group)
            val groupBase = nextToken
            nextToken += group.packets.size
            packetsInGroup = group.packets.size
            if (preparedIndependent == null) group.packets.asSequence()
            else group.packets.asSequence().map { it.copy(token = Math.addExact(groupBase, it.token)) }
        }.iterator()
        require(packets.hasNext())
        fun nextPacket(): Packet = packets.next().also { packetsInGroup-- }
        var packet: Packet? = nextPacket()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
            packet!!.output.width, packet.output.height).apply {
            codecRate?.let { setFloat(MediaFormat.KEY_OPERATING_RATE, it.toFloat()) }
            setInteger(MediaFormat.KEY_MAX_WIDTH, maxWidth)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, maxHeight)
            // Production scenes have already checked every source. Give the
            // codec the same defaults as the shader for unspecified AVC VUI.
            if (scenePlayback) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }
        val codec = decoderName?.let { MediaCodec.createByCodecName(it) }
            ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val generation = owners.created()
        val ownership = if (scenePlayback) PlanA31OwnerTrace.Owner() else null
        val slots = AvcCodecOwners.Slots()
        var completed = false
        var failure: Throwable? = null
        try {
            onCodecGeneration(generation)
            check(active())
            codec.configure(format, null, null, 0)
            check(active())
            codec.start()
            owners.started(generation)
            val info = MediaCodec.BufferInfo()
            var eos = false
            var exhausted = false
            var progress = SystemClock.elapsedRealtime()
            while (true) {
                check(active())
                var queued = false
                val inputReady = packet != null || exhausted || packetsInGroup > 0 || groupReady()
                // Drain outputs while a bounded media read is pending. Its
                // separate deadline does not count as codec inactivity.
                if (!inputReady) progress = SystemClock.elapsedRealtime()
                check(SystemClock.elapsedRealtime() - progress < 10_000L)
                if (!eos && inputReady) {
                    // Never borrow an input slot while a playlist or fragment
                    // read can block the packet iterator.
                    if (packet == null && !exhausted) {
                        val preparationStart = SystemClock.elapsedRealtime()
                        if (packets.hasNext()) packet = nextPacket() else exhausted = true
                        // Opening a phased window can wait for the renderer to
                        // return pictures while audio is paused. The codec has
                        // no borrowed slots here, so exclude this wait.
                        progress += SystemClock.elapsedRealtime() - preparationStart
                    }
                    val slot = codec.dequeueInputBuffer(2_000)
                    if (slot >= 0) {
                        slots.inputAcquired++
                        check(active())
                        queued = true
                        val p = packet
                        if (p == null) {
                            codec.queueInputBuffer(slot, 0, 0, nextToken, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        } else {
                            val buffer = requireNotNull(codec.getInputBuffer(slot))
                            buffer.clear()
                            buffer.put(p.data)
                            check(!pending.containsKey(p.token))
                            codec.queueInputBuffer(slot, 0, buffer.position(), p.token, 0)
                            pending[p.token] = p.output
                            if (p.firstInGroup) ownership?.decision("archive.avc.stitch", generation, p.token,
                                invoked = true, accepted = true, consumed = true, reference = false, route = "AVC_VIDEO_QUEUE")
                            packet = null
                        }
                        slots.inputQueued++
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, if (queued) 0L else 2_000L)
                if (slot < 0) continue
                slots.outputAcquired++
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val owner = pending.remove(info.presentationTimeUs) ?: run {
                            slots.unmatchedOutput++
                            error("AVC output token has no input owner")
                        }
                        if (retainOutput(owner)) {
                            requireNotNull(codec.getOutputImage(slot)).use { image ->
                                check(active() && image.cropRect.width() == owner.width &&
                                    image.cropRect.height() == owner.height)
                                if (consume(owner, image))
                                    ownership?.render("archive.avc.planes", generation, info.presentationTimeUs, route = "AVC_I420_POOL")
                            }
                        }
                        progress = SystemClock.elapsedRealtime()
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                    slots.outputReturned++
                }
                // Paused audio can hold presentation indefinitely. The watchdog
                // measures time denied decoder progress, excluding the sink.
                val sinkStart = SystemClock.elapsedRealtime()
                afterRelease(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                progress += SystemClock.elapsedRealtime() - sinkStart
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            check(eos && pending.isEmpty() && slots.inputAcquired == slots.inputQueued &&
                slots.outputAcquired == slots.outputReturned)
            completed = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            val retirement = ArchiveRetirementSteps(failure)
            var released = false
            retirement.run {
                codec.release()
                released = true
            }
            retirement.run { owners.finish(generation, completed, released, slots) }
            retirement.finish()
        }
    }
}
