package app.grandvisor

import kotlin.random.Random

/** One programme plus up to eight different, previously unselected cameras. */
internal object ReplayAdditions {
    const val MAX_ADDS = 8
    fun phases(count: Int, random: Random): List<Int> {
        require(count in 0..MAX_ADDS)
        return List((count + 3) / 4) { (0..3).shuffled(random) }.flatten().take(count)
    }

    // Validate after the randomized delay. A cancelled header worker may
    // have completed an authorized read since the initial roster snapshot.
    fun <T : Any> drawCold(deck: ArrayDeque<T>, available: (T) -> Boolean): T? {
        while (deck.isNotEmpty()) {
            val pick = deck.removeFirst()
            if (available(pick)) return pick
        }
        return null
    }

    fun elapsedFromChoice(applyMs: Double?, choiceMs: Double?): Double? {
        if (applyMs == null || choiceMs == null || applyMs < 0.0 || choiceMs < 0.0) return null
        return (applyMs + choiceMs).takeIf { it.isFinite() }
    }

    // Never drop a failed pick from the denominator. A declined preflight
    // can leave the old scene intact. No other failure is safe to ignore.
    fun canContinueAfterDecline(outcome: String, healthy: Boolean, current: Boolean,
                                sameOwner: Boolean, sameFeeds: Boolean) =
        outcome == "ARCHIVE_FAILED_PREFLIGHT" && healthy && current && sameOwner && sameFeeds

    /** A picker receipt for a playlist alone says nothing about available media. */
    fun reusePreparedBody(hasFragment: Boolean, sameWindow: Boolean, additions: Int) =
        additions == 1 && hasFragment && sameWindow

    fun retiringCameras(previous: Set<String>, selected: Set<String>, masked: Set<String>,
                        temporary: Set<String>, programme: String?, pinned: Set<String>): Set<String> {
        if (programme == null || programme !in previous || programme !in selected ||
            selected.size > 10 || selected.all { it in previous }) return emptySet()
        val removed = previous - selected
        return removed.takeIf { it.all { key -> key !in pinned && (key in masked || key in temporary) } }.orEmpty()
    }

    fun canReconstruct(incumbents: Set<String>, selected: Set<String>, onboards: Set<String>,
                       director: Boolean): Boolean {
        if (incumbents.isEmpty() || !selected.containsAll(incumbents)) return false
        val incoming = selected - incumbents
        return incoming.all { it in onboards } &&
            (incoming.size == 1 || director && incoming.size == 2 && selected.size <= 10)
    }

    // The observed F1 grid is 4×4 cells of 960×544, even for a 480×270
    // display crop. This only chooses which variants to request. The validated
    // SPS/PPS layout and the actual decoder remain the admission authority.
    const val GRID_CELLS = 16L
    private fun cells(height: Int) = when {
        height > 1080 -> 16L
        height > 540 -> 4L
        else -> 1L
    }

    fun estimatedUnits(heights: Map<String,Int>) = heights.values.sumOf(::cells)

    /** Include silent timing/tracker feeds, which have no driver number.
     * Prefer reducing new inherited requests before disturbing a playing
     * camera. On a wide selection leave room for a simultaneous pair when
     * possible without changing any already playing picture. */
    fun compactCeilings(
        installed: Map<String,Int>, requested: Map<String,Int>, defaultHeight: Int,
        programme: String?, secondary: Set<String>, pinned: Set<String>,
    ): Map<String,Int> {
        if (programme == null || programme !in installed || programme !in requested ||
            !requested.keys.containsAll(installed.keys) || requested.size <= installed.size) return emptyMap()
        val desired = requested.mapValues { (_, h) -> if (h > 0) h else defaultHeight }
        val active = installed.mapValues { (label, height) ->
            if (label in pinned && requested.getValue(label) > 0) desired.getValue(label) else height
        }
        val limits = linkedMapOf<String,Int>()
        val spare = if (desired.size > 4) (10 - desired.size).coerceIn(0, 2) else 0
        var units = estimatedUnits(desired + active)
        for (label in desired.keys.toList().asReversed()) {
            if (units + spare <= GRID_CELLS) break
            if (label in active || label == programme || label !in secondary || label in pinned) continue
            val height = desired.getValue(label)
            if (height <= 540) continue
            limits[label] = 540
            units -= cells(height) - 1
        }
        if (units > GRID_CELLS) {
            for (label in compactIncumbents(active, desired, programme, secondary, pinned))
                limits[label] = minOf(540, desired.getValue(label))
        }
        return limits
    }

    fun compactIncumbents(installed: Map<String,Int>, desired: Map<String,Int>, programme: String?,
                          onboards: Set<String>, pinned: Set<String>): Set<String> {
        if (programme == null || programme !in installed || programme !in desired ||
            !desired.keys.containsAll(installed.keys) || desired.size <= installed.size) return emptySet()
        var units = desired.keys.sumOf { key ->
            val height = installed[key] ?: if (key in pinned || key !in onboards) desired.getValue(key) else 0
            cells(height)
        }
        if (units <= GRID_CELLS) return emptySet()
        val shrink = linkedSetOf<String>()
        for (key in installed.keys.toList().asReversed()) {
            if (key == programme || key !in onboards || key in pinned || installed.getValue(key) <= 540) continue
            shrink += key
            units -= cells(installed.getValue(key)) - 1
            if (units <= GRID_CELLS) break
        }
        return shrink
    }
}
