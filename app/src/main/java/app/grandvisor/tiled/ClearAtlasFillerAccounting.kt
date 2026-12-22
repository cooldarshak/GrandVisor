package app.grandvisor.tiled

/** Diagnostic reader of the app's exact clear moof+mdat output only. No
 * full payload copy, no decoded pixels, no protected input and no validation
 * relaxation. At most 16,384 prefix/header reads using eight scratch bytes.
 * A malformed, non-VCL or unsupported fragment returns unknown. */
internal object ClearAtlasFillerAccounting {
    data class Result(val samples: Int, val fillerCells: Int, val uniqueBytes: Long,
                      val fillerBytes: Long, val containerBytes: Long, val cellBytes: LongArray,
                      val nalTypes: LongArray, val temporalLayers: LongArray)
    fun measure(size: Int, prefix: Int, filler: BooleanArray, samples: Int,
                sampleSize: (Int) -> Long, read: (ByteArray, Int, Int) -> Unit): Result? {
        if (size < 16 || prefix !in 1..4 || filler.isEmpty() || filler.size > 440 ||
            samples <= 0 || samples.toLong()*filler.size > 16_384L || filler.all { it }) return null
        val scratch = ByteArray(8)
        fun unsigned(count: Int): Long {
            var result = 0L
            for (i in 0 until count) result = (result shl 8) or (scratch[i].toLong() and 255)
            return result
        }
        fun type(a: Char,b: Char,c: Char,d: Char) = scratch[4] == a.code.toByte() &&
            scratch[5] == b.code.toByte() && scratch[6] == c.code.toByte() && scratch[7] == d.code.toByte()
        try {
            read(scratch,0,8)
            val moof = unsigned(4)
            if (moof !in 8L..(size-8).toLong() || !type('m','o','o','f')) return null
            read(scratch,moof.toInt(),8)
            if (unsigned(4) != size-moof || !type('m','d','a','t')) return null
            var cursor = moof+8L
            val payload = cursor
            var useful = 0L
            var duplicate = 0L
            val cellBytes = LongArray(filler.size)
            val nalTypes = LongArray(32)
            val temporalLayers = LongArray(7)
            repeat(samples) { frame ->
                if (Thread.currentThread().isInterrupted) return null
                val length = sampleSize(frame)
                if (length <= 0 || length > size-cursor) return null
                val end = cursor+length
                for (cell in filler.indices) {
                    if (end-cursor < prefix+2L) return null
                    read(scratch,cursor.toInt(),prefix+2)
                    val nal = unsigned(prefix)
                    if (nal < 2L || nal > end-cursor-prefix) return null
                    // HEVC forbidden_zero_bit, nal_unit_type and temporal_id_plus1.
                    val b0 = scratch[prefix].toInt() and 255
                    val b1 = scratch[prefix+1].toInt() and 255
                    val type = b0 ushr 1 and 63
                    val temporalIdPlusOne = b1 and 7
                    if (b0 and 128 != 0 || type > 31 || temporalIdPlusOne == 0) return null
                    val bytes = nal+prefix
                    cellBytes[cell] += bytes
                    nalTypes[type]++
                    temporalLayers[temporalIdPlusOne - 1]++
                    if (filler[cell]) duplicate += bytes else useful += bytes
                    cursor += bytes
                }
                if (cursor != end) return null
            }
            if (cursor != size.toLong() || useful+duplicate != size-payload) return null
            return Result(samples, filler.count { it }, useful, duplicate, payload, cellBytes, nalTypes, temporalLayers)
        } finally { scratch.fill(0) }
    }
}
