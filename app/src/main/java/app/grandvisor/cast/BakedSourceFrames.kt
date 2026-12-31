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

/** Only frames already published by the relay can support a refreshed receipt. */
internal class BakedPublishedMotion {
    private val history = ArrayDeque<CastMotionReceipt.BakedWindow>()

    fun record(window: CastMotionReceipt.BakedWindow) {
        if (window.frames == null) return
        // The 20-second playlist fits even when every fragment is only 800 ms.
        if (history.size == 32) history.removeFirst()
        history.addLast(window)
    }

    fun clear() = history.clear()

    fun near(positionUtcMs: Long, sourceRevision: Long): CastMotionReceipt.BakedWindow? {
        // Prefer two pictures in the current segment. Near an edge, use
        // the following advertised segment rather than racing its last frame.
        val match = history.firstOrNull { window ->
            window.frames?.sourceRevision == sourceRevision &&
                window.endUtcMs - positionUtcMs >= 200L &&
                window.targetUtcMs - positionUtcMs <= 750L
        } ?: return null
        return match.copy(targetUtcMs = maxOf(match.targetUtcMs,positionUtcMs - 200L))
    }
}
