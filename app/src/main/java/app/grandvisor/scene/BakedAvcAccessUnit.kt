package app.grandvisor.scene

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** MediaCodec AVC output may use Annex B or AVCC length-prefix framing. MPEG-TS needs Annex B. */
internal object BakedAvcAccessUnit {
    private const val AMBIGUOUS = -2
    private const val ANNEX_B = 1
    private const val AVCC = 2

    /** One encoder output format, pictures only. Codec headers have independent framing. */
    class Framing {
        var established = 0
            private set
        fun accept(value: Int) {
            require(value in ANNEX_B..AVCC && (established == 0 || value == established))
            established = value
        }
    }

    private class Ambiguous : IllegalArgumentException("Ambiguous AVC framing")

    fun interface Sink { fun emit(timeUs: Long, key: Boolean, picture: ByteArray) }

    /** One optional picture, never a retained MediaCodec slot. The next
     * picture must resolve framing before either can enter the Cast queue. */
    class Pictures(private val sink: Sink) : AutoCloseable {
        private class Pending(val data: ByteBuffer, val prefix: ByteArray, val timeUs: Long, val key: Boolean)
        private var pending: Pending? = null
        private var framing = Framing()

        fun formatChanged() {
            check(pending == null) { "AVC format changed before framing was established" }
            framing = Framing()
        }

        fun submit(input: ByteBuffer, offset: Int, size: Int, prefix: ByteArray, timeUs: Long,
                   key: Boolean, native: Boolean, report: (Boolean) -> Unit) {
            val first = pending
            val picture = try {
                copyAnnexB(input, offset, size, prefix, native, framing, report)
            } catch (ambiguous: Ambiguous) {
                if (first != null || size > 64 * 1024) throw ambiguous
                val owned = ByteBuffer.allocateDirect(size)
                owned.put(input.duplicate().apply { clear(); position(offset); limit(offset + size) })
                owned.flip()
                pending = Pending(owned, prefix, timeUs, key)
                return
            }
            if (first != null) {
                val resolved = try {
                    copyAnnexB(first.data, 0, first.data.remaining(), first.prefix, native, framing, report)
                } finally { discardPending() }
                sink.emit(first.timeUs, first.key, resolved)
            }
            sink.emit(timeUs, key, picture)
        }

        override fun close() = discardPending()

        private fun discardPending() {
            val first = pending ?: return
            pending = null
            for (i in 0 until first.data.capacity()) first.data.put(i, 0.toByte())
        }
    }

    /** Final owned buffer, with optional parameter sets already in its prefix.
     * Never mutate MediaCodec's buffer position or retain it after release. */
    fun copyAnnexB(input: ByteBuffer, offset: Int, size: Int, prefix: ByteArray,
                   nativeRequested: Boolean, framing: Framing? = null, report: (Boolean) -> Unit = {}): ByteArray {
        require(size in 1..48 * 1024 * 1024 && offset >= 0 && offset <= input.capacity() - size)
        val output = ByteArray(Math.addExact(prefix.size, size))
        prefix.copyInto(output)
        val prior = framing?.established ?: 0
        if (nativeRequested) {
            val actual = app.grandvisor.tiled.NativeHotPath.avcAnnexB(input, offset, size, output, prefix.size, prior)
            if (actual == AMBIGUOUS) throw Ambiguous()
            report(actual in ANNEX_B..AVCC)
            if (actual in ANNEX_B..AVCC) {
                framing?.accept(actual)
                return output
            }
        }
        val view = input.duplicate().order(ByteOrder.BIG_ENDIAN).apply { clear(); position(offset); limit(offset + size) }
        // A 357-byte AVCC NAL and a three-byte Annex B IDR both start
        // 00 00 01 65. Only establish framing when exactly one parse succeeds.
        val annex = prior != AVCC && annexFraming(view, prior == ANNEX_B)
        val avcc = prior != ANNEX_B && avccFraming(view, prior == AVCC)
        if (annex && avcc) throw Ambiguous()
        require(annex || avcc) { "Invalid AVC framing" }
        if (annex) {
            view.get(output, prefix.size, size)
            framing?.accept(ANNEX_B)
            return output
        }
        var at = prefix.size
        while (view.hasRemaining()) {
            val length = view.int
            output[at] = 0; output[at + 1] = 0; output[at + 2] = 0; output[at + 3] = 1
            view.get(output, at + 4, length)
            at += 4 + length
        }
        framing?.accept(AVCC)
        return output
    }

    private fun ByteBuffer.header(i: Int): Boolean = i < limit() && get(i).toInt().let {
        it >= 0 && (it and 31) in 1..23
    }

    private fun annexFraming(view: ByteBuffer, established: Boolean): Boolean {
        if (view.remaining() < 4) return false
        val offset = view.position()
        val first = view.getInt(offset)
        val body = when {
            first == 1 -> offset + 4
            first ushr 8 == 1 -> offset + 3
            else -> return false
        }
        if (!view.header(body)) return false
        if (established) return true
        var zeros = 0
        for (i in body until view.limit()) {
            val byte = view.get(i).toInt()
            if (byte == 0) { zeros++; continue }
            if (zeros >= 2 && (byte == 2 || byte == 1 && !view.header(i + 1))) return false
            zeros = 0
        }
        return true
    }

    private fun avccFraming(view: ByteBuffer, established: Boolean): Boolean {
        var at = view.position()
        while (at < view.limit()) {
            if (view.limit() - at < 4) return false
            val length = view.getInt(at)
            at += 4
            if (length !in 1..view.limit() - at || !view.header(at)) return false
            if (!established) {
                for (i in at until at + length - 2) {
                    if (view.get(i) == 0.toByte() && view.get(i + 1) == 0.toByte() &&
                        view.get(i + 2) == 1.toByte()) return false
                }
            }
            at += length
        }
        return true
    }

    fun annexB(bytes: ByteArray): ByteArray =
        copyAnnexB(ByteBuffer.wrap(bytes), 0, bytes.size, ByteArray(0), nativeRequested = false)
}
