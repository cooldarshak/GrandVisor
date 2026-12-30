package app.grandvisor.tiled

import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact GBC1 / bounded GBC2 wire contract for the native atlas worker.
 * Source ownership remains with the archive producer until submission copies
 * the packet. Only validated unencrypted windows beginning at random access enter this path.
 */
internal object NativeClearArchiveJob {
    const val MAX_PACKET = NativeStitchingEngine.MAX_ATLAS_PACKET
    class DeadlineException : IllegalStateException("Native clear worker deadline")
    class OutputCapacityException : IllegalStateException("Native clear output capacity exceeded")
    /** A rejected complete media job is different from allocation, timeout,
     * cancellation or a byte-parity failure. Never publish its output. */
    class MediaRejectedException : IllegalStateException("Native clear media validation rejected")
    class BackpressureException(val input: Int, val output: Int) :
        IllegalStateException("Native clear worker backpressure")
    const val MAX_WINDOW = 4
    private const val FULL_CODED_CANVAS_FLAG = 0x8000

    data class Geometry(val width: Int, val height: Int, val columns: List<Int>,
                        val rows: List<Int>, val cells: List<HevcTizenGridComposer.CellSelection>,
                        val loopAcrossTiles: Boolean = false, val fullCodedCanvas: Boolean = false)

    /** Immutable, validated clear packet geometry. It contains no media,
     * output sequence, session token or protection data. */
    internal class PreparedLayout private constructor(
        val geometry: Geometry, val feedCount: Int, private val tail: ByteArray,
    ) {
        val headerBytes: Int get() = 36 + tail.size
        fun matches(candidate: Geometry, count: Int): Boolean =
            feedCount == count && geometry == candidate

        fun header(track: Long, sequence: Long, rateNumerator: Int,
                   rateDenominator: Int, count: Int, progressive: Boolean): ByteArray {
            require(track in 1..0xffffffffL && sequence in 1..0xffffffffL)
            require(rateNumerator > 0 && rateDenominator > 0)
            require(count in 1..MAX_WINDOW && sequence + count - 1L <= 0xffffffffL)
            require(!progressive || count == 1)
            val packet = ByteBuffer.allocate(headerBytes).order(ByteOrder.BIG_ENDIAN)
            packet.put(byteArrayOf(0x47, 0x42, 0x43,
                (if (progressive) { if (geometry.loopAcrossTiles) 0x35 else 0x34 }
                else if (geometry.loopAcrossTiles) 0x33 else if (count == 1) 0x31 else 0x32).toByte()))
            packet.putInt(track.toInt()).putInt(sequence.toInt()).putInt(geometry.width).putInt(geometry.height)
            packet.putInt(rateNumerator).putInt(rateDenominator)
            val windowCount = if (count == 1 && !geometry.loopAcrossTiles) 0 else count
            val flags = if (geometry.fullCodedCanvas) FULL_CODED_CANVAS_FLAG else 0
            packet.putShort(feedCount.toShort()).putShort(geometry.columns.size.toShort())
                .putShort(geometry.rows.size.toShort())
                .putShort((windowCount or flags).toShort())
            packet.put(tail)
            check(!packet.hasRemaining())
            return packet.array()
        }

        companion object {
            fun create(geometry: Geometry, feedCount: Int): PreparedLayout {
                require(feedCount in 1..24)
                validateGeometry(geometry)
                val exact = geometry.copy(columns = java.util.Collections.unmodifiableList(ArrayList(geometry.columns)),
                    rows = java.util.Collections.unmodifiableList(ArrayList(geometry.rows)),
                    cells = java.util.Collections.unmodifiableList(ArrayList(geometry.cells)))
                val ordered = exact.cells.sortedWith(compareBy<HevcTizenGridComposer.CellSelection> { it.outputRow }
                    .thenBy { it.outputColumn })
                ordered.forEachIndexed { i, cell ->
                    require(cell.outputRow == i / exact.columns.size && cell.outputColumn == i % exact.columns.size)
                    require(cell.feedIndex in 0 until feedCount && cell.sourceTileIndex in 0..65535)
                }
                val tail = ByteBuffer.allocate(4 * (exact.columns.size + exact.rows.size + ordered.size))
                    .order(ByteOrder.BIG_ENDIAN)
                exact.columns.forEach { tail.putInt(it) }
                exact.rows.forEach { tail.putInt(it) }
                ordered.forEach { tail.putShort(it.feedIndex.toShort()).putShort(it.sourceTileIndex.toShort()) }
                check(!tail.hasRemaining())
                return PreparedLayout(exact, feedCount, tail.array())
            }
        }
    }
    data class Encoded(val bytes: ByteArray)
    data class Parts(val arrays: Array<ByteArray>, val size: Int)
    data class Output(val initialization: ByteArray, val media: ByteArray) {
        fun wipe() { initialization.fill(0); media.fill(0) }
    }

    data class WindowOutput(val initialization: ByteArray, val media: List<ByteArray>,
                            val submitNs: Long = 0, val waitNs: Long = 0, val readNs: Long = 0,
                            val nativeMedia: NativeFragmentLease? = null,
                            val waitCalls: Int = 0, val waitTimeouts: Int = 0) {
        val sizes: List<Int> get() = nativeMedia?.let { listOf(it.size) } ?: media.map { it.size }
        fun matches(reference: List<ByteArray>): Boolean =
            nativeMedia?.let { reference.size == 1 && it.matches(reference.single()) }
                ?: (media.size == reference.size && media.zip(reference).all { (a, b) -> a.contentEquals(b) })
        fun inspect(index: Int, init: CmafBoxInspector.Report): CmafBoxInspector.Report =
            nativeMedia?.let { check(index == 0); it.inspect(init) } ?: CmafBoxInspector.inspect(media[index], init)
        fun wipe() { initialization.fill(0); media.forEach { it.fill(0) }; nativeMedia?.close() }
    }

    fun size(geometry: Geometry, inits: List<ByteArray>, media: List<ByteArray>): Int =
        windowSize(geometry, inits, media.map { listOf(it) })

    fun windowSize(geometry: Geometry, inits: List<ByteArray>, media: List<List<ByteArray>>): Int {
        validateGeometry(geometry)
        return windowSize(36 + 4 * (geometry.columns.size + geometry.rows.size + geometry.cells.size), inits, media)
    }

    internal fun windowSize(layout: PreparedLayout, inits: List<ByteArray>, media: List<List<ByteArray>>): Int {
        require(layout.feedCount == inits.size)
        return windowSize(layout.headerBytes, inits, media)
    }

    private fun validateGeometry(geometry: Geometry) {
        require(geometry.width > 0 && geometry.height > 0)
        require(geometry.columns.size in 1..20 && geometry.rows.size in 1..22)
        require(geometry.columns.all { it > 0 } && geometry.rows.all { it > 0 })
        require(geometry.cells.size == geometry.columns.size * geometry.rows.size)
    }

    private fun windowSize(headerBytes: Int, inits: List<ByteArray>, media: List<List<ByteArray>>): Int {
        require(inits.size in 1..24 && inits.size == media.size)
        val count = media.first().size
        require(count in 1..MAX_WINDOW && media.all { it.size == count })
        var bytes = headerBytes.toLong()
        inits.indices.forEach { i ->
            require(inits[i].isNotEmpty() && media[i].all { it.isNotEmpty() })
            bytes += 8L + inits[i].size + media[i].sumOf { it.size.toLong() + if (count > 1) 4L else 0L }
        }
        require(bytes in 1..MAX_PACKET.toLong()) { "Native clear packet exceeds bound" }
        return bytes.toInt()
    }

    fun encode(track: Long, sequence: Long, rateNumerator: Int, rateDenominator: Int,
               geometry: Geometry, inits: List<ByteArray>, media: List<ByteArray>): Encoded =
        encodeWindow(track, sequence, rateNumerator, rateDenominator, geometry, inits, media.map { listOf(it) })

    fun encodeWindow(track: Long, sequence: Long, rateNumerator: Int, rateDenominator: Int,
                     geometry: Geometry, inits: List<ByteArray>, media: List<List<ByteArray>>): Encoded {
        val parts = encodeParts(track, sequence, rateNumerator, rateDenominator, geometry, inits, media)
        val packet = ByteBuffer.allocate(parts.size)
        parts.arrays.forEach { packet.put(it) }
        check(!packet.hasRemaining())
        return Encoded(packet.array())
    }

    // Only small wire descriptors are allocated. Source arrays are borrowed
    // synchronously from the validated archive producer until JNI submission.
    fun encodeParts(track: Long, sequence: Long, rateNumerator: Int, rateDenominator: Int,
                    geometry: Geometry, inits: List<ByteArray>, media: List<List<ByteArray>>, progressive:Boolean=false,
                    prepared: PreparedLayout? = null): Parts {
        val layout = prepared?.also { require(it.matches(geometry, inits.size)) }
            ?: PreparedLayout.create(geometry, inits.size)
        val length = windowSize(layout, inits, media)
        val count = media.first().size
        val parts = ArrayList<ByteArray>(1 + inits.size * (2 + 2 * count))
        parts.add(layout.header(track, sequence, rateNumerator, rateDenominator, count, progressive))
        inits.indices.forEach { i ->
            val blockSize = media[i].sumOf { it.size.toLong() + if (count > 1) 4L else 0L }.toInt()
            parts.add(ByteBuffer.allocate(8).putInt(inits[i].size).putInt(blockSize).array())
            parts.add(inits[i])
            media[i].forEach { bytes ->
                if (count > 1) parts.add(ByteBuffer.allocate(4).putInt(bytes.size).array())
                parts.add(bytes)
            }
        }
        check(parts.size <= 256 && parts.sumOf { it.size.toLong() } == length.toLong())
        return Parts(parts.toTypedArray(), length)
    }

    /** Legacy heap result contract for explicit callers. Eligible archive
     * window callers instead retain bounded native media backing; both paths
     * acquire the engine lease once and never allocate a concatenated result. */
    fun execute(engine: NativeStitchingEngine, packet: ByteArray, foreground: Boolean,
                timeoutMs: Long, checkCurrent: () -> Unit): Output {
        val out = executeWindow(engine, packet, 1, foreground, timeoutMs, checkCurrent)
        return Output(out.initialization, out.media.single())
    }

    fun executeWindow(engine: NativeStitchingEngine, packet: ByteArray, count: Int,
                      foreground: Boolean, timeoutMs: Long, checkCurrent: () -> Unit): WindowOutput {
        return executeSubmitted(engine, count, timeoutMs, checkCurrent) {
            engine.submitClearAtlas(engine.generation(), packet, foreground, timeoutMs)
        }
    }

    fun executeWindow(engine: NativeStitchingEngine, packet: Parts, count: Int,
                      foreground: Boolean, timeoutMs: Long, nativeContext: android.content.Context? = null,
                      checkCurrent: () -> Unit): WindowOutput =
        executeSubmitted(engine, count, timeoutMs, checkCurrent, nativeContext) {
            if (engine.budget.compactAtlas && count == 1 && nativeContext != null)
                engine.submitClearAtlasOwnedParts(engine.generation(), packet.arrays, packet.size, foreground, timeoutMs)
            else if (engine.budget.compactAtlas)
                engine.submitClearAtlasParts(engine.generation(), packet.arrays, packet.size, foreground, timeoutMs)
            else {
                // Keep the diagnostic G-A bridge compatible with injected test engines.
                val combined = ByteBuffer.allocate(packet.size)
                packet.arrays.forEach { combined.put(it) }
                try { engine.submitClearAtlas(engine.generation(), combined.array(), foreground, timeoutMs) }
                finally { combined.array().fill(0) }
            }
        }

    private fun executeSubmitted(engine: NativeStitchingEngine, count: Int, timeoutMs: Long,
                                 checkCurrent: () -> Unit, nativeContext: android.content.Context? = null,
                                 submit: () -> Long): WindowOutput {
        require(count in 1..MAX_WINDOW)
        require(timeoutMs in 1..60_000)
        checkCurrent()
        val submittedAt = System.nanoTime()
        val token = submit()
        if (token == NativeStitchingEngine.BACKPRESSURE)
            throw BackpressureException(engine.budget.inputBytes, engine.budget.outputBytes)
        if (token == NativeStitchingEngine.DEADLINE) throw DeadlineException()
        check(token > 0) { "Native clear admission: $token" }
        val started = System.nanoTime()
        var terminal = false
        var init: ByteArray? = null
        val media = ArrayList<ByteArray>(count)
        var transferred = false
        var nativeMedia: NativeFragmentLease? = null
        var waitCalls = 0
        var waitTimeouts = 0
        try {
            var length: Long
            while (true) {
                checkCurrent()
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Native clear cancelled")
                val remaining = timeoutMs * 1_000_000L - (System.nanoTime() - submittedAt)
                if (remaining <= 0L) {
                    // The former acquire loop allowed a terminal result on
                    // its final deadline check; preserve that exact contract.
                    length = engine.acquire(token)
                    if (length == 0L) throw DeadlineException()
                    terminal = true
                    break
                }
                // Completion wakes immediately; short bounded waits also
                // allow Kotlin cancellation/current-owner checks without a
                // polling thread or holding the Java engine monitor.
                val waitMs = minOf(100L, (remaining + 999_999L) / 1_000_000L)
                waitCalls++
                length = engine.await(token, waitMs)
                if (length != 0L) { terminal = true; break }
                waitTimeouts++
            }
            // Mark terminal before checking revocation: cancellation racing
            // the wake must release the acquired token, not leave its slot.
            checkCurrent()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Native clear cancelled")
            if (length == NativeStitchingEngine.DEADLINE) throw DeadlineException()
            if (length == NativeStitchingEngine.OUTPUT_CAPACITY) throw OutputCapacityException()
            if (length == NativeStitchingEngine.BACKPRESSURE)
                throw BackpressureException(engine.budget.inputBytes, engine.budget.outputBytes)
            if (length == NativeStitchingEngine.INVALID) throw MediaRejectedException()
            check(length in 10L..engine.budget.outputBytes.toLong()) { "Native clear result: $length" }
            val readyAt = System.nanoTime()
            val header = ByteArray(8)
            check(engine.read(token, 0, header, 0, 8) == 8L)
            val b = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val initSize = b.int
            val mediaSize = b.int
            check(initSize > 0 && mediaSize > 0 && 8L + initSize + mediaSize == length)
            val initBytes = ByteArray(initSize).also { init = it }
            check(engine.read(token, 8, initBytes, 0, initSize) == initSize.toLong())
            var cursor = 8 + initSize
            val end = length.toInt()
            val field = ByteArray(4)
            repeat(count) {
                checkCurrent()
                val size = if (count == 1) mediaSize else {
                    check(end - cursor >= 4)
                    check(engine.read(token, cursor, field, 0, 4) == 4L)
                    cursor += 4
                    ByteBuffer.wrap(field).order(ByteOrder.BIG_ENDIAN).int
                }
                check(size > 0 && size <= end - cursor)
                if (count == 1 && nativeContext != null && engine.budget.compactAtlas) {
                    nativeMedia = NativeFragmentLease.fromEngine(size, nativeContext, engine, token, cursor)
                }
                // Native capacity rejection is a storage decision, not a stitcher
                // or video-quality failure. Preserve the existing heap path.
                if (nativeMedia == null) {
                    val bytes = ByteArray(size).also { media.add(it) }
                    check(engine.read(token, cursor, bytes, 0, size) == size.toLong())
                }
                cursor += size
            }
            check(cursor == end)
            checkCurrent()
            check(engine.release(token) == 1L)
            terminal = false
            transferred = true
            return WindowOutput(initBytes, media,
                (started - submittedAt).coerceAtLeast(0L), (readyAt - started).coerceAtLeast(0L),
                (System.nanoTime() - readyAt).coerceAtLeast(0L), nativeMedia, waitCalls, waitTimeouts)
        } finally {
            if (!transferred) {
                // The fragment owner and worker token have independent
                // lifetimes. A native lease release failure must never skip
                // cancellation/release of the still-owned worker slot.
                try {
                    init?.fill(0)
                    media.forEach { it.fill(0) }
                    nativeMedia?.close()
                } finally {
                    // Failed jobs/ready leases can be released. A pending job
                    // must be generation-fenced, not released or overwritten.
                    if (terminal) engine.release(token) else engine.seek()
                }
            }
        }
    }
}
