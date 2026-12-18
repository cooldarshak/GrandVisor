package app.grandvisor

/** Match the active replay slot by slot, including a large main tile and smaller onboards. */
internal object ReplayProbeRenditions {
    fun replacement(labels: List<String>, dimensions: Map<String, Pair<Int, Int>>,
                    slot: Int, replacement: String): Map<String, Int>? {
        if (slot !in labels.indices || replacement.isBlank() || replacement in labels ||
            labels.toSet().size != labels.size || dimensions.keys != labels.toSet()) return null
        return labels.mapIndexed { index, label ->
            val height = dimensions.getValue(label).second
            if (height <= 0) return null
            (if (index == slot) replacement else label) to height
        }.toMap()
    }

    /** Choose a single common rung only when no camera moves in the opposite direction. */
    fun alternate(active: List<Int>, shared: Set<Int>): Int? {
        if (active.isEmpty() || active.any { it <= 0 }) return null
        val high = active.max()
        val low = active.min()
        val lower = shared.filter { it > 0 && it <= low && it < high }
        if (high == 1080 && 540 in lower) return 540
        return lower.maxOrNull() ?: shared.filter { it >= high && it > low }.minOrNull()
    }
}

/** Only files captured by this run, from this exact session and group.
 * The isolated activity unlinks raw files independently during normalization. */
internal class AdaptiveReplayInputs<T:Any>(
    private val incumbent:T, private val alternate:T, private val anchor:Int,
    private val primary:java.io.File, private val forced:java.io.File,
    private val extraGroup:Int?, private val extra:java.io.File
) {
    fun reuse(session:T, number:Int, target:java.io.File, limit:Long):Boolean {
        val source = when {
            session === incumbent && number == anchor -> primary
            session === alternate && number == anchor+1 -> forced
            session === incumbent && number == extraGroup -> extra
            else -> return false
        }
        if (!source.isFile || source.length() !in 1L..limit || target.exists()) return false
        try {
            java.nio.file.Files.createLink(target.toPath(),source.toPath())
        } catch (_: java.io.IOException) {
            return false
        } catch (_: UnsupportedOperationException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        return true
    }
}
