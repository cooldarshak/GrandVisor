package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.graphics.ImageFormat
import android.media.Image
import android.os.SharedMemory
import java.util.IdentityHashMap
import java.nio.ByteBuffer

/** Worker-local. Register in presentation order before queuing decoder inputs.
 * Return I420 buffers to the pool as soon as the synchronous sink returns.
 * A caller must invalidate the worker on seek, owner loss or admission change. */
internal class AvcFrameQueue(private val budget: Long,
                             private val accounting: app.grandvisor.MediaMemoryAccounting? = null,
                             private val allocate: (Int) -> ByteBuffer = ByteBuffer::allocateDirect,
                             private val unmap: (ByteBuffer) -> Unit = {}) : AutoCloseable {
    private val publish = accounting?.recorder(this, app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT)
    private fun record() { publish?.update(allocated, inUse) }
    private var trimSeen = trimEpoch.get()

    // Worker only. EGL and in-flight row buffers are never in the free pool.
    internal fun trimIfRequested() {
        val epoch = trimEpoch.get()
        if (trimSeen == epoch) return
        trimSeen = epoch
        val retirement = ArchiveRetirementSteps()
        while (pool.isNotEmpty()) retirement.run { release(removeFree()) }
        record()
        retirement.finish()
    }

    override fun close() {
        rows.clear()
        phaseLeases.clear()
        pool.clear()
        // The presentation pipe has already joined. Include rows whose
        // copy or presentation failed before they could reach the free pool.
        val retirement = ArchiveRetirementSteps()
        for (buffer in storage.keys.toList()) retirement.run { release(buffer) }
        inUse = 0L
        record()
        retirement.finish()
    }
    data class Frame(val stamp: AvcSequenceDecoder.Output, val i420: ByteBuffer)
    private class Row(val expected: List<AvcSequenceDecoder.Output>) {
        val frames = arrayOfNulls<Frame>(expected.size)
    }
    internal data class PhaseRow(val programmeUs: Long, val shown: List<AvcSequenceDecoder.Output>)
    private class PhaseLease(val endUs: Long, var uses: Int = 0, var frame: Frame? = null)
    private val rows = linkedMapOf<Long, Row>()
    private val phaseLeases = hashMapOf<AvcSequenceDecoder.Output, PhaseLease>()
    private var phasePlan = false
    private var phaseThroughUs = -1L
    private var phaseReserved = 0L
    private var previousPhaseSizes = emptySet<Int>()
    private val pool = LinkedHashMap<Int, ArrayDeque<ByteBuffer>>()
    // Identity is required because ByteBuffer equality includes its content
    // and current limits. A returned mapping cannot enter the pool twice.
    private val storage = IdentityHashMap<ByteBuffer, Frame?>()

    private fun removeFree(): ByteBuffer {
        val buckets = pool.values.iterator()
        val bucket = buckets.next()
        val result = bucket.removeFirst()
        if (bucket.isEmpty()) buckets.remove()
        return result
    }
    private fun release(bytes: ByteBuffer) {
        check(storage.containsKey(bytes))
        val size = bytes.capacity()
        unmap(bytes)
        storage.remove(bytes)
        allocated -= size
    }
    private var allocated = 0L
    private var inUse = 0L
    fun needsSpace(bytes: Long): Boolean {
        trimIfRequested()
        return inUse > budget - bytes
    }

    fun recycle(frames: List<Frame>) {
        for (frame in frames) {
            val pixels = frame.i420
            check(storage[pixels] === frame)
            if (phasePlan) {
                val lease = checkNotNull(phaseLeases[frame.stamp])
                check(lease.frame === frame)
                releasePhaseUse(frame.stamp, lease)
            } else {
                returnFrame(frame)
            }
        }
        record()
    }

    private fun releasePhaseUse(stamp: AvcSequenceDecoder.Output, lease: PhaseLease) {
        check(lease.uses > 0)
        if (--lease.uses != 0 || lease.endUs > phaseThroughUs) return
        phaseLeases.remove(stamp)
        phaseReserved -= frameBytes(stamp)
        lease.frame?.let(::returnFrame)
    }

    /** An expired incomplete row must not block later complete rows.
     * A picture shared by a newer row retains that row's reference. */
    fun dropExpiredPhaseRows(positionUs: Long, lagUs: Long, expired: (Long) -> Unit) {
        check(phasePlan && lagUs > 0)
        if (positionUs < lagUs) return
        val cutoffUs = positionUs - lagUs
        val iterator = rows.entries.iterator()
        var changed = false
        while (iterator.hasNext()) {
            val (time, row) = iterator.next()
            if (time > cutoffUs) break
            for (stamp in row.expected) releasePhaseUse(stamp, phaseLeases.getValue(stamp))
            iterator.remove()
            changed = true
            expired(time)
        }
        if (changed) record()
    }

    private fun returnFrame(frame: Frame) {
        val pixels = frame.i420
        check(storage[pixels] === frame)
        storage[pixels] = null
        val size = pixels.capacity()
        inUse -= size
        check(inUse >= 0)
        pool.getOrPut(size) { ArrayDeque() }.addLast(pixels)
    }
    private var last = -1L
    val empty get() = rows.isEmpty()

    fun register(stamps: List<AvcSequenceDecoder.Output>) {
        check(!phasePlan)
        val groups = stamps.groupBy { it.raceUs }.toSortedMap()
        val cameras = groups.values.first().map { it.camera }
        require(cameras.size in 2..MAX_AVC_FEEDS && cameras.toSet().size == cameras.size)
        require(groups.firstKey() > last && groups.values.all { row ->
            row.size == cameras.size && row.indices.all { row[it].camera == cameras[it] }
        })
        for ((time, group) in groups) {
            rows[time] = Row(group)
            last = time
        }
    }

    /** Register complete programme rows and retain only decoded samples
     * whose proved intervals can also serve the following window. */
    fun registerPhases(plan: List<PhaseRow>, maxUniqueBytes: Long,
                       available: List<AvcPhasedRows.Picture> = emptyList(),
                       throughUs: Long = Long.MAX_VALUE,
                       reserveOnCopy: Boolean = false,
                       releasePresented: (() -> Boolean)? = null) {
        check(phasePlan || rows.isEmpty() && last == -1L)
        require(plan.size in 1..AvcPhasedRows.MAX_ROWS && maxUniqueBytes in 1..budget &&
            throughUs > phaseThroughUs && (!phasePlan || plan.first().programmeUs == phaseThroughUs))
        val cameras = plan.first().shown.map { it.camera }
        require(cameras.size in 2..MAX_AVC_FEEDS && cameras.distinct().size == cameras.size)
        val intervals = available.associate { it.stamp to it.endUs }
        require(intervals.size == available.size)
        val newLeases = hashMapOf<AvcSequenceDecoder.Output, PhaseLease>()
        val addedUses = hashMapOf<AvcSequenceDecoder.Output, Int>()
        fun borrow(stamp: AvcSequenceDecoder.Output, endUs: Long) {
            val existing = phaseLeases[stamp] ?: newLeases[stamp]
            if (existing != null) {
                require(existing.endUs == endUs)
            } else {
                newLeases[stamp] = PhaseLease(endUs)
            }
        }
        var previousTime = last
        for ((time, stamps) in plan) {
            require(time > previousTime && time < throughUs && stamps.map { it.camera } == cameras)
            for (stamp in stamps) {
                val endUs = intervals[stamp] ?: if (available.isEmpty()) throughUs else error("Missing picture interval")
                require(stamp.raceUs in 0..time && time < endUs)
                borrow(stamp, endUs)
                addedUses[stamp] = (addedUses[stamp] ?: 0) + 1
            }
            previousTime = time
        }
        require(addedUses.keys.sumOf { frameBytes(it).toLong() } == maxUniqueBytes)
        for ((stamp, endUs) in intervals) {
            if (endUs > throughUs) borrow(stamp, endUs)
        }
        fun expiredLeases() = phaseLeases.entries.filter {
            it.value.uses == 0 && it.value.endUs <= throughUs && it.key !in addedUses
        }
        val additionalBytes = newLeases.keys.sumOf { frameBytes(it).toLong() }
        val phaseBytes = (addedUses.keys + intervals.filterValues { it > throughUs }.keys)
            .sumOf { frameBytes(it).toLong() }
        require(phaseBytes <= budget)
        var expired = expiredLeases()
        fun committedBytes() = phaseReserved - expired.sumOf { frameBytes(it.key).toLong() } + additionalBytes
        // The streaming decoder only charges resident planes, reclaiming
        // returned rows before it acquires another codec output. Requiring
        // the full next lease here can idle the codec until its cut is due.
        while (!reserveOnCopy && committedBytes() > budget) {
            // A queued row can still pin pictures from the outgoing window.
            // Returning it must precede both new input and any reuse of its storage.
            require(releasePresented?.invoke() == true) { "AVC phase exceeds the admitted picture budget" }
            expired = expiredLeases()
        }
        phaseReserved = committedBytes()
        for ((stamp, lease) in expired) {
            phaseLeases.remove(stamp)
            lease.frame?.let(::returnFrame)
        }
        phaseLeases.putAll(newLeases)
        for ((stamp, uses) in addedUses) phaseLeases.getValue(stamp).uses += uses
        for ((time, stamps) in plan) rows[time] = Row(stamps)
        last = previousTime
        phaseThroughUs = throughUs
        if (reserveOnCopy) {
            // Keep a preceding window's size classes for a staggered return to the
            // same rendition. Retire idle mappings after two windows without reuse.
            val currentSizes = (addedUses.keys + intervals.keys).mapTo(hashSetOf(), ::frameBytes)
            val idle = pool.entries.iterator()
            while (idle.hasNext()) {
                val (size, buffers) = idle.next()
                if (size in currentSizes || size in previousPhaseSizes) continue
                while (buffers.isNotEmpty()) release(buffers.removeFirst())
                idle.remove()
            }
            previousPhaseSizes = currentSizes
        }
        phasePlan = true
        record()
    }

    fun receive(stamp: AvcSequenceDecoder.Output, copy: (ByteBuffer) -> Unit) {
        if (phasePlan) {
            val lease = phaseLeases[stamp] ?: return // verified preroll can be decoded without detaching
            check(lease.frame == null)
            lease.frame = allocateFrame(stamp, copy)
            return
        }
        val row = requireNotNull(rows[stamp.raceUs])
        val index = row.expected.indexOf(stamp)
        require(index >= 0 && row.frames[index] == null)
        row.frames[index] = allocateFrame(stamp, copy)
    }

    fun retainsPhasedPicture(stamp: AvcSequenceDecoder.Output): Boolean = phaseLeases.containsKey(stamp)

    private fun frameBytes(stamp: AvcSequenceDecoder.Output): Int {
        require(stamp.width in 2..1920 && stamp.height in 2..1080 &&
            stamp.width % 2 == 0 && stamp.height % 2 == 0)
        return stamp.width * stamp.height * 3 / 2
    }

    private fun allocateFrame(stamp: AvcSequenceDecoder.Output, copy: (ByteBuffer) -> Unit): Frame {
        val size = frameBytes(stamp)
        trimIfRequested()
        val bucket = pool[size]
        val bytes = if (bucket != null) {
            bucket.removeLast().also {
                if (bucket.isEmpty()) pool.remove(size)
                check(storage.containsKey(it) && storage[it] == null)
            }
        } else {
            while (allocated + size > budget && pool.isNotEmpty()) release(removeFree())
            check(allocated + size <= budget)
            allocate(size).also { allocated += size }
        }
        val lease = Frame(stamp, bytes)
        storage[bytes] = lease
        bytes.clear()
        copy(bytes)
        bytes.clear()
        inUse += size
        record()
        return lease
    }

    fun drain(active: () -> Boolean, transfer: Boolean = false, present: (Long, List<Frame>) -> Unit) {
        while (rows.isNotEmpty()) {
            val (time, row) = rows.entries.first()
            val frames = if (phasePlan) {
                row.expected.map { phaseLeases[it]?.frame ?: return }
            } else {
                if (row.frames.any { it == null }) return
                row.frames.requireNoNulls().asList()
            }
            check(active())
            present(time, frames)
            if (!transfer) recycle(frames)
            rows.remove(time)
        }
    }

    companion object {
        private val trimEpoch = java.util.concurrent.atomic.AtomicLong()
        fun requestTrim() { trimEpoch.incrementAndGet() }

        fun mapped(budget: Long, accounting: app.grandvisor.MediaMemoryAccounting): AvcFrameQueue =
            AvcFrameQueue(budget, accounting, allocate = { size ->
                // The mapping remains valid after closing the descriptor.
                SharedMemory.create("gv-avc-frame", size).use { it.mapReadWrite() }
            }, unmap = SharedMemory::unmap)

        fun copyImage(image: Image, output: ByteBuffer) {
            val crop = image.cropRect
            val planes = image.planes
            require(image.format == ImageFormat.YUV_420_888 && crop.left % 2 == 0 && crop.top % 2 == 0)
            require(output.isDirect && !output.isReadOnly && planes.size == 3)
            val (y, u, v) = planes
            val yBuffer = y.buffer
            val uBuffer = u.buffer
            val vBuffer = v.buffer
            // Rust borrows all three planes for one synchronous copy. Pass
            // each readable window so interleaved chroma can share backing
            // and the final row need not expose any stride padding.
            check(NativeAvcSequence.copyI420(yBuffer, uBuffer, vBuffer, output, crop.left, crop.top,
                crop.width(), crop.height(), y.rowStride, y.pixelStride, u.rowStride, u.pixelStride,
                v.rowStride, v.pixelStride, yBuffer.position(), yBuffer.limit(), uBuffer.position(),
                uBuffer.limit(), vBuffer.position(), vBuffer.limit()))
        }
    }
}
