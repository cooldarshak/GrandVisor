package app.grandvisor.cast

/** Sender-only attribution for samples that made it into one advertised HLS segment. */
internal class BakedSourceFrames(val sourceRevision: Long, private val samples: List<Sample>) {
    data class Sample(val utcUs: Long, val sourcePtsUs: Long?, val windows: Map<Int, String>)

    fun provenWindows(firstUtcUs: Long, nextUtcUs: Long): Map<Int, String>? {
        // Match just one recorded sample. Allow millisecond transport clock
        // quantization and refuse to guess if more than one sample fits.
        fun frame(utcUs: Long) = samples.singleOrNull { it.utcUs - utcUs in -1_000L..1_000L }
        val first = frame(firstUtcUs) ?: return null
        val next = frame(nextUtcUs) ?: return null
        val firstSource = first.sourcePtsUs ?: return null
        val nextSource = next.sourcePtsUs ?: return null
        if (next.utcUs <= first.utcUs || nextSource <= firstSource) return null
        return first.windows.filter { (id, label) -> next.windows[id] == label }.takeIf { it.isNotEmpty() }
    }
}
