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

    // Reserve a small coded slot for every requested onboard. Only shrink
    // inherited high-resolution onboards when even that minimum won't fit.
    // The actual SPS/PPS fitter must still validate every candidate.
    fun estimatedUnits(heights: Map<String,Int>) = heights.values.sumOf { if (it > 540) 4L else 1L }

    fun compactIncumbents(installed: Map<String,Int>, desired: Map<String,Int>, programme: String?,
                          onboards: Set<String>, pinned: Set<String>): Set<String> {
        if (programme == null || programme !in installed || programme !in desired ||
            !desired.keys.containsAll(installed.keys) || desired.size <= installed.size) return emptySet()
        var units = desired.keys.sumOf { key ->
            val height = installed[key] ?: if (key in pinned || key !in onboards) desired.getValue(key) else 0
            if (height > 540) 4L else 1L
        }
        if (units <= 16) return emptySet()
        val shrink = linkedSetOf<String>()
        for (key in installed.keys.toList().asReversed()) {
            if (key == programme || key !in onboards || key in pinned || installed.getValue(key) <= 540) continue
            shrink += key
            units -= 3
            if (units <= 16) break
        }
        return shrink
    }
}
