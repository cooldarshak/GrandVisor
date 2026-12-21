package app.grandvisor.scene

/** MediaCodec AVC output may use Annex B or AVCC length-prefix framing. MPEG-TS needs Annex B. */
internal object BakedAvcAccessUnit {
    /** Final owned buffer, with optional parameter sets already in its prefix.
     * Never mutate MediaCodec's buffer position or retain it after release. */
    fun copyAnnexB(input: java.nio.ByteBuffer, offset: Int, size: Int, prefix: ByteArray,
                   nativeRequested: Boolean, report: (Boolean) -> Unit = {}): ByteArray {
        require(size in 1..48 * 1024 * 1024 && offset >= 0 && offset <= input.capacity() - size)
        val output = ByteArray(Math.addExact(prefix.size, size))
        prefix.copyInto(output)
        val actual = nativeRequested && app.grandvisor.tiled.NativeHotPath.avcAnnexB(
            input, offset, size, output, prefix.size)
        if (nativeRequested) report(actual)
        if (actual) return output
        val view = input.duplicate().apply { clear(); position(offset); limit(offset + size) }
        val annex = size >= 4 && view.get(offset) == 0.toByte() && view.get(offset + 1) == 0.toByte() &&
            // A length in 256..511 also starts 00 00 01. Only preserve a
            // three-byte prefix if the following byte can be an AVC NAL header.
            ((view.get(offset + 2) == 1.toByte() && view.get(offset + 3).toInt().let {
                it >= 0 && (it and 31) in 1..23
            }) ||
                view.get(offset + 2) == 0.toByte() && view.get(offset + 3) == 1.toByte())
        if (annex) {
            view.get(output, prefix.size, size)
            return output
        }
        var at = prefix.size
        while (view.hasRemaining()) {
            require(view.remaining() >= 4) { "Truncated AVC NAL length" }
            val length = ((view.get().toInt() and 255) shl 24) or ((view.get().toInt() and 255) shl 16) or
                ((view.get().toInt() and 255) shl 8) or (view.get().toInt() and 255)
            require(length > 0 && length <= view.remaining()) { "Invalid AVC NAL length" }
            output[at] = 0; output[at + 1] = 0; output[at + 2] = 0; output[at + 3] = 1
            view.get(output, at + 4, length)
            at += 4 + length
        }
        return output
    }

    fun annexB(bytes: ByteArray): ByteArray =
        copyAnnexB(java.nio.ByteBuffer.wrap(bytes), 0, bytes.size, ByteArray(0), nativeRequested = false)
}
