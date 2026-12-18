package app.grandvisor.tiled

/** Compile-time types for paths outside the clear reference proof.
 * Do not emulate a result or silently fall back: any invocation fails the host probe.
 * Production CmafBoxInspector / HevcSliceHeaderRewriter remain unmodified.
 */
@Suppress("UNUSED_PARAMETER")
internal object NativeHotPath {
    fun available(): Boolean = error("Audio native path outside M75 clear reference scope")
    fun audioMetadata(parts: Array<ByteArray>, defaults: LongArray, out: LongArray): Boolean =
        error("Audio native path outside M75 clear reference scope")
}

@Suppress("UNUSED_PARAMETER")
internal class NativeProtectedPlan {
    val direct: Boolean get() = error("Protected plan outside M75 clear reference scope")
    val requireNativeOutput: Boolean get() = error("Protected plan outside M75 clear reference scope")
    fun directSlice(
        sourceSets: List<ByteArray>, sample: ByteArray, sourceOffset: Int,
        clearBytes: Int, sourceLength: Int, expectedTail: Int,
        destination: Int, opaque: Boolean, filterOverride: Boolean?,
        accept: (ByteArray, Int) -> HevcSliceHeaderRewriter.Parts?
    ): HevcSliceHeaderRewriter.Parts? =
        error("Protected plan outside M75 clear reference scope")
}
