package app.grandvisor

import app.grandvisor.tiled.AvcCadence
import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

/** Renderer-thread metadata only. A sync flag is not proof of an IDR.
 * Never hold a Media3 buffer, sample payload, or stream address. */
internal class AvcSampleWindow {
    data class Span(val start: Long, val end: Long, val count: Int, val width: Int, val height: Int,
                    val cadenceUs: Long?, val reordered: Boolean)
    private val times = LongArray(AvcCadence.MAX_GROUP)
    private var start = -1L
    val collecting get() = start >= 0L
    private var count = 0
    private var width = 0
    private var height = 0
    private var reordered = false
    @Volatile var recent: List<Span> = emptyList()
        private set

    fun reset() {
        start = -1L
        count = 0
        reordered = false
        recent = emptyList()
    }

    fun sample(pts: Long, sync: Boolean, w: Int, h: Int) {
        if (pts < 0 || w !in 2..1920 || h !in 2..1080) return reset()
        if (w != width || h != height || pts < start || sync && pts == start) reset()
        if (sync) {
            if (start >= 0) {
                val duration = pts - start
                val step = if (count in 2..times.size && duration in AvcCadence.MIN_US * count..AvcCadence.MAX_US * count) {
                    java.util.Arrays.sort(times, 0, count)
                    AvcCadence.nominal(duration, count).takeIf { (0 until count).all { i -> AvcCadence.onGrid(times[i] - start, duration, count, i) } }
                } else null
                recent = (recent.takeLast(3) + Span(start, pts, count, width, height, step, reordered))
            }
            width = w
            height = h
            start = pts
            count = 0
            reordered = false
        }
        if (start < 0) return
        if (count < times.size) {
            if (count > 0 && times[count-1] > pts) reordered = true
            times[count] = pts
        }
        if (count == Int.MAX_VALUE) return reset()
        count++
    }

    companion object {
        fun describe(lanes: List<List<Span>>): String {
            if (lanes.size !in 2..MAX_AVC_FEEDS || lanes.any { it.isEmpty() }) return "sync=INCOMPLETE"
            val latest = lanes.joinToString("|") {
                val s = it.last()
                "${s.start}-${s.end}/${s.count}/${s.cadenceUs ?: -1}/${s.reordered}"
            }
            val match = lanes.first().asReversed().firstOrNull { first ->
                lanes.all { lane -> lane.any { it.start == first.start && it.end == first.end } }
            } ?: return "sync=NO_COMMON_WINDOW samples=$latest"
            val aligned = lanes.map { lane -> lane.single { it.start == match.start && it.end == match.end } }
            if (aligned.any { it.count != match.count || it.cadenceUs != match.cadenceUs ||
                    it.cadenceUs == null || !AvcCadence.valid(it.cadenceUs) })
                return "sync=UNSUPPORTED_WINDOW samples=$latest"
            val bytes = aligned.sumOf { it.width.toLong() * it.height * it.count * 3 / 2 }
            return "sync=TIMESTAMPS_ONLY startUs=${match.start} durationUs=${match.end-match.start} " +
                "framesPerLane=${match.count} groupYuvBytes=$bytes samples=$latest"
        }
    }
}
