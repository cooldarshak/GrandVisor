package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/** Small process-memory-only exact-input proof cache. No source media,
 * DRM data, or output fragments are retained. A key includes every request
 * field and every input byte; shape/rendition equality alone is insufficient. */
internal class ClearCompositionCertificates {
    internal class Certificate(initialization: ByteArray, val requiredBytes: Int,
                               val mediaDigests: List<String>) {
        private val init = initialization.copyOf()
        fun initialization() = init.copyOf()
        fun matchesInitialization(bytes: ByteArray) = init.contentEquals(bytes)
        fun snapshot() = Certificate(init, requiredBytes, mediaDigests.toList())
        fun retire() { init.fill(0) }
    }

    private val entries = LinkedHashMap<String, Certificate>(4, 0.75f, true)
    private val hits = java.util.concurrent.atomic.AtomicLong()
    private val misses = java.util.concurrent.atomic.AtomicLong()

    fun lookupTotals(): Map<String, Long> = mapOf("EXACT_PROOF_HIT" to hits.get(), "EXACT_PROOF_MISS" to misses.get())

    @Synchronized fun find(key: String): Certificate? {
        val entry = entries[key]
        if (entry == null) misses.incrementAndGet() else hits.incrementAndGet()
        return entry?.snapshot()
    }
    @Synchronized fun remember(key: String, init: ByteArray, media: List<ByteArray>) {
        if (init.size !in 1..64*1024 || media.size !in 1..NativeClearArchiveJob.MAX_WINDOW) return
        val required = 8L + init.size + media.sumOf { it.size.toLong() + if (media.size > 1) 4L else 0L }
        if (required !in 1L..NativeClearArchiveJob.MAX_PACKET.toLong()) return
        val value = Certificate(init, required.toInt(), media.map { digest(it) })
        entries.put(key, value)?.retire()
        while (entries.size > 4) {
            val oldest = entries.entries.iterator()
            oldest.next().value.retire()
            oldest.remove()
        }
    }

    @Synchronized fun clear() { entries.values.forEach { it.retire() }; entries.clear() }

    companion object {
        // Exact byte proof only, bounded to four non-secret initialization
        // records + hashes. Authorized media is freshly fetched and verified
        // before each use. Process restart always discards this proof.
        val process = ClearCompositionCertificates()
        fun digest(bytes: ByteArray): String =
            ClearMediaDigest.digest(bytes)

        fun digest(buffer: ByteBuffer): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(buffer.asReadOnlyBuffer().apply { position(0) })
            return Base64.getEncoder().encodeToString(md.digest())
        }

        fun key(request: HevcClearCmafGridComposer.Request): String {
            val md = MessageDigest.getInstance("SHA-256")
            val field = ByteBuffer.allocate(8)
            fun number(value: Long) {
                field.clear(); field.putLong(value); md.update(field.array())
            }
            fun bytes(value: ByteArray) { number(value.size.toLong()); md.update(value) }
            bytes("pitwall-clear-exact-proof-v1".toByteArray(Charsets.UTF_8))
            number(request.outputTrackId); number(request.firstOutputSequenceNumber)
            number(request.frameRateNumerator.toLong()); number(request.frameRateDenominator.toLong())
            number(request.outputGrid.columns.toLong()); number(request.outputGrid.rows.toLong())
            number(if (request.fullCodedCanvas) 1L else 0L)
            number(request.cells.size.toLong())
            request.cells.forEach { cell ->
                number(cell.feedIndex.toLong()); number(cell.sourceTileIndex.toLong())
                number(cell.outputColumn.toLong()); number(cell.outputRow.toLong())
            }
            number(request.feeds.size.toLong())
            request.feeds.forEach { feed ->
                bytes(feed.label.toByteArray(Charsets.UTF_8))
                bytes(feed.initializationSegment)
                number(feed.mediaFragments.size.toLong())
                feed.mediaFragments.forEach(::bytes)
            }
            return Base64.getEncoder().encodeToString(md.digest())
        }
    }
}

/** One validated initialization, owned by the bridge's producer lock.
 * Exact immutable bytes are the key, not rendition or geometry alone.
 * Never retain media payloads; callers publish only after verification. */
internal class ExactInitializationInspection<T : Any> {
    private var bytes: ByteArray? = null
    private var value: T? = null

    fun find(input: ByteArray): T? =
        value?.takeIf { bytes?.contentEquals(input) == true }

    fun remember(input: ByteArray, inspected: T) {
        if (find(input) != null) return
        clear()
        if (input.size in 1..64 * 1024) {
            bytes = input.copyOf()
            value = inspected
        }
    }

    fun clear() {
        bytes?.fill(0)
        bytes = null
        value = null
    }
}
