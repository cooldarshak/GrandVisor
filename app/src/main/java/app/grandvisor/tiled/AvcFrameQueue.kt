package app.grandvisor.tiled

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
    private val rows = linkedMapOf<Long, Row>()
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
            storage[pixels] = null
            val size = pixels.capacity()
            inUse -= size
            check(inUse >= 0)
            pool.getOrPut(size) { ArrayDeque() }.addLast(pixels)
        }
        record()
    }
    private var last = -1L
    val empty get() = rows.isEmpty()

    fun register(stamps: List<AvcSequenceDecoder.Output>) {
        val groups = stamps.groupBy { it.raceUs }.toSortedMap()
        val cameras = groups.values.first().map { it.camera }
        require(cameras.size in 2..8 && cameras.toSet().size == cameras.size)
        require(groups.firstKey() > last && groups.values.all { row ->
            row.size == cameras.size && row.indices.all { row[it].camera == cameras[it] }
        })
        for ((time, group) in groups) {
            rows[time] = Row(group)
            last = time
        }
    }

    fun receive(stamp: AvcSequenceDecoder.Output, copy: (ByteBuffer) -> Unit) {
        val row = requireNotNull(rows[stamp.raceUs])
        val index = row.expected.indexOf(stamp)
        require(index >= 0 && row.frames[index] == null)
        require(stamp.width in 2..1920 && stamp.height in 2..1080 &&
            stamp.width % 2 == 0 && stamp.height % 2 == 0)
        val size = stamp.width * stamp.height * 3 / 2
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
        row.frames[index] = lease
    }

    fun drain(active: () -> Boolean, transfer: Boolean = false, present: (Long, List<Frame>) -> Unit) {
        while (rows.isNotEmpty()) {
            val (time, row) = rows.entries.first()
            if (row.frames.any { it == null }) return
            check(active())
            val frames = row.frames.requireNoNulls().asList()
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
