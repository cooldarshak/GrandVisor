package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

/** One decoded picture is visible only on its verified programme interval.
 * The native planner chooses rows and counts the exact selected pixel storage.
 * Kotlin applies the receipt to the same frame stamps it supplied. */
internal object AvcPhasedRows {
    const val MAX_ROWS = 100
    data class Picture(val stamp: AvcSequenceDecoder.Output, val endUs: Long, val decodeIndex: Int) {
        val i420Bytes: Long get() = stamp.width.toLong() * stamp.height * 3 / 2
    }

    data class Plan(val rows: List<AvcFrameQueue.PhaseRow>, val detachedBytes: Long)

    fun plan(programmeCamera: Int, programmePts: List<Long>, lanes: List<List<Picture>>,
             maxDetachedBytes: Long): Plan? {
        require(lanes.size in 2..MAX_AVC_FEEDS && programmeCamera in lanes.indices)
        require(programmePts.size in 1..MAX_ROWS && lanes.all { it.size in 1..AvcCadence.MAX_PHASE_PICTURES } && maxDetachedBytes > 0)
        val words = LongArray(3 + programmePts.size + lanes.sumOf { 1 + 4 * it.size })
        var cursor = 0
        words[cursor++] = programmeCamera.toLong()
        words[cursor++] = lanes.size.toLong()
        words[cursor++] = programmePts.size.toLong()
        for (pts in programmePts) words[cursor++] = pts
        for (lane in lanes) {
            words[cursor++] = lane.size.toLong()
            for (picture in lane) {
                words[cursor++] = picture.stamp.raceUs
                words[cursor++] = picture.endUs
                words[cursor++] = picture.decodeIndex.toLong()
                words[cursor++] = picture.i420Bytes
            }
        }
        val output = NativeAvcSequence.planPhasedRows(words, maxDetachedBytes) ?: return null
        require(output.size == 3 + programmePts.size * (1 + lanes.size))
        require(output[0] == lanes.size.toLong() && output[1] == programmePts.size.toLong() &&
            output[2] in 1..maxDetachedBytes)
        val intervals = lanes.map { lane -> lane.associateBy { it.stamp.raceUs } }
        cursor = 3
        val rows = programmePts.map { programmeUs ->
            require(output[cursor++] == programmeUs)
            val visible = intervals.map { lane ->
                val pts = output[cursor++]
                val picture = requireNotNull(lane[pts])
                require(programmeUs in pts until picture.endUs)
                picture.stamp
            }
            AvcFrameQueue.PhaseRow(programmeUs, visible)
        }
        return Plan(rows, output[2])
    }
}
