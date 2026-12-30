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

    data class Proof(val samples: List<Sample>?, val media: ByteArray, val reason: String)

    /** Callers that can only consume the original bytes may never use a repaired IDR. */
    fun samples(fragment: ByteArray, revealTick: Int, init: ByteArray): List<Sample>? =
        inspect(fragment, revealTick, init).takeIf { it.media === fragment }?.samples

    /** Decode order. Tick zero is the initial IDR, each tick is 20 ms.
     * Always use the media returned with the samples. Cache and fallback bytes
     * stay unchanged even when the recovery copy needs to preserve queued output. */
    fun inspect(fragment: ByteArray, revealTick: Int, init: ByteArray,
                verified: ((IntArray) -> Unit)? = null): Proof {
        fun decline(reason: String) = Proof(null, fragment, "proof=$reason")
        if (revealTick !in 0..511 || fragment.size !in 1..(32 shl 20) ||
            init.size !in 1..(2 shl 20)) return decline("INPUT_SIZE")
        if (!NativeHotPath.available()) return decline("LIBRARY_UNAVAILABLE")
        val words = try {
            nativePlan(fragment, revealTick, init)
        } catch (_: LinkageError) {
            return decline("JNI_LINKAGE")
        } ?: return decline("JNI_EMPTY")
        return decodePlan(fragment, revealTick, words).also {
            if (it.samples != null) verified?.invoke(words)
        }
    }

    /** JNI returns either -1 and bounded structural diagnostics, or a plan.
     * A leading zero introduces the exact IDR edit offsets validated by Rust.
     * A trailing -2 tags four TRAIL_N dependency counts and one skip count. */
    internal fun decodePlan(fragment: ByteArray, revealTick: Int, words: IntArray): Proof {
        fun decline(reason: String) = Proof(null, fragment, "proof=$reason")
        if (words.firstOrNull() == -1) {
            if (words.size !in 2..257 || (1 until words.size).any { words[it] !in 32..126 })
                return decline("JNI_BAD_REASON")
            return Proof(null, fragment, ByteArray(words.size - 1) { words[it+1].toByte() }
                .toString(Charsets.US_ASCII))
        }
        val repairs = if (words.firstOrNull() == 0) {
            words.getOrNull(1)?.takeIf { it in 1..440 } ?: return decline("JNI_PATCH_COUNT")
        } else 0
        val base = if (repairs == 0) 0 else repairs + 2
        val stats = words.lastOrNull() == -2
        val endOfPlan = words.size - if (stats) 6 else 0
        val size = endOfPlan - base
        if (size !in 9..2049 || size % 4 != 1 || words[base] !in 3..4)
            return decline("JNI_PLAN_SIZE")
        val count = size / 4
        if (revealTick !in 0 until count) return decline("JNI_REVEAL")
        val result = ArrayList<Sample>(count)
        val seen = BooleanArray(count)
        var trailN = 0
        var skipped = 0
        for (i in base+1 until endOfPlan step 4) {
            val s = Sample(words[i], words[i+1], words[i+2], words[i+3] == 1, words[base])
            if (s.offset < 0 || s.length !in 1..(fragment.size - s.offset) ||
                s.ptsTick !in 0 until count || seen[s.ptsTick] || words[i+3] !in 0..1 ||
                (result.isEmpty() != (s.ptsTick == 0)) ||
                (!s.keep && (s.ptsTick == 0 || s.ptsTick >= revealTick)) ||
                (result.isNotEmpty() && result.last().offset + result.last().length != s.offset))
                return decline("JNI_SAMPLE")
            // The complete dependency proof belongs to Rust. Check the JNI
            // mask against the actual first tile as an independent guard.
            if (s.length < s.nalLengthSize + 3) return decline("JNI_NAL_SIZE")
            val nal = s.offset + s.nalLengthSize
            val nonReference = fragment[nal].toInt() == 0 && fragment[nal + 1].toInt() == 1
            if (nonReference) trailN++
            if (!s.keep) {
                if (!nonReference) return decline("JNI_DROP_REFERENCE")
                skipped++
            }
            result.add(s)
            seen[s.ptsTick] = true
        }
        val detail = if (!stats) "" else {
            val unknown = words[endOfPlan]
            val conservative = words[endOfPlan + 1]
            val disposable = words[endOfPlan + 2]
            val reserved = words[endOfPlan + 3]
            val overrides = words[endOfPlan + 4]
            if ((endOfPlan until words.lastIndex).any { words[it] !in 0 until count } ||
                trailN != unknown + conservative + disposable + reserved ||
                overrides > minOf(conservative, skipped) || skipped - overrides > unknown + disposable)
                return decline("JNI_PROOF_COUNTS")
            " trailN=$trailN trailR=${count - 1 - trailN} depUnknown=$unknown depYes=$conservative" +
                " depNo=$disposable depReserved=$reserved skippedDepYes=$overrides skipped=$skipped"
        }
        val media = if (repairs == 0) fragment else {
            val first = result.first()
            var pos = first.offset
            val end = pos + first.length
            val width = first.nalLengthSize
            // Require one verified offset per IDR slice and no edits outside
            // the initial IDR. The original is never mutated or republished.
            for (i in 0 until repairs) {
                if (end - pos < width + 3) return decline("JNI_PATCH_EXTENT")
                var len = 0
                repeat(width) { len = (len shl 8) or (fragment[pos++].toInt() and 255) }
                val header = fragment[pos].toInt() and 255
                if (len !in 3..(end-pos) || words[2+i] != pos+2 ||
                    (header != 38 && header != 40) ||
                    fragment[pos+1].toInt() != 1 ||
                    (fragment[pos+2].toInt() and 0xc0) != (if (i==0) 0xc0 else 0x40) ||
                    (fragment[pos+2].toInt() and 0xbf) == 0) return decline("JNI_PATCH_IDR")
                pos += len
            }
            if (pos != end) return decline("JNI_PATCH_TILES")
            fragment.copyOf().also { copy ->
                for (i in 0 until repairs) {
                    val at = words[2+i]
                    copy[at] = (copy[at].toInt() and 0xbf).toByte()
                }
            }
        }
        return Proof(result, media, "proof=VERIFIED normalizedIdrTiles=$repairs$detail")
    }

    @JvmStatic private external fun nativePlan(
        fragment: ByteArray, revealTick: Int, init: ByteArray,
    ): IntArray?
}
