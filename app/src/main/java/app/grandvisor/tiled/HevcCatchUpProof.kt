package app.grandvisor.tiled

import androidx.annotation.Keep

/** Verified one-GOP decode plan. Call off the playback thread on immutable,
 * clear, already-composed media. Never pass encrypted media to this API. */
@Keep
internal object HevcCatchUpProof {
    data class Sample(
        val offset: Int, val length: Int, val ptsTick: Int, val keep: Boolean,
        val nalLengthSize: Int = 4,
    )

    /** Decode order. Tick zero is the initial IDR, each tick is 20 ms. */
    fun samples(fragment: ByteArray, revealTick: Int, init: ByteArray): List<Sample>? {
        if (revealTick !in 0..511 || fragment.size !in 1..(32 shl 20) ||
            init.size !in 1..(2 shl 20) || !NativeHotPath.available()) return null
        val words = try {
            nativePlan(fragment, revealTick, init)
        } catch (_: LinkageError) {
            null
        } ?: return null
        if (words.size !in 9..2049 || words.size % 4 != 1 || words[0] !in 3..4) return null
        val count = words.size / 4
        if (revealTick >= count) return null
        val result = ArrayList<Sample>(count)
        for (i in 1 until words.size step 4) {
            val s = Sample(words[i], words[i+1], words[i+2], words[i+3] == 1, words[0])
            if (s.offset < 0 || s.length !in 1..(fragment.size - s.offset) ||
                s.ptsTick !in 0 until count || words[i+3] !in 0..1 ||
                (!s.keep && (s.ptsTick == 0 || s.ptsTick >= revealTick))) return null
            result.add(s)
        }
        return result
    }

    @JvmStatic private external fun nativePlan(
        fragment: ByteArray, revealTick: Int, init: ByteArray,
    ): IntArray?
}
