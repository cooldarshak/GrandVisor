package app.grandvisor

/** One ordering for the optional camera jobs. The programme and requested
 * foreground edits never acquire a permit here. Callers retain offer checks. */
internal object CameraDemand {
    data class Hint<T>(val camera: T, val dueInMs: Long, val pit: Boolean = false)
    data class Plan<T>(val moving: List<T>, val compressed: List<T>)

    fun <T> plan(available: List<T>, installed: Set<T>, selected: List<T>, focus: T?,
                 visible: List<T>, events: List<Hint<T>>, slots: Int, reads: Int): Plan<T> {
        val eligible = available.toSet() - installed
        val ranking = linkedSetOf<T>()
        ranking.addAll(selected)
        if (focus != null) ranking.add(focus)
        events.filter { it.dueInMs >= 0 }.sortedWith(compareBy<Hint<T>> { !it.pit }.thenBy { it.dueInMs })
            .forEach { ranking.add(it.camera) }
        ranking.addAll(visible)
        val wanted = ranking.filter { it in eligible }
        val moving = wanted.take(slots.coerceAtLeast(0))
        return Plan(moving, wanted.drop(moving.size).take(reads.coerceAtLeast(0)))
    }

    // Don't start optional competing transfers while playback is replenishing
    // or while a foreground camera already owns the preparation bandwidth.
    fun lanes(reserveMs: Long, programme: Int, preparing: Int, tv: Boolean,
              pressure: Boolean, maximum: Int): Int {
        if (pressure || reserveMs < PickerPredecode.MIN_BUFFER_MS || programme > 0 || preparing > 0) return 0
        return minOf(maximum.coerceAtLeast(0), when {
            tv -> 1
            reserveMs < 2 * PickerPredecode.MIN_BUFFER_MS -> 2
            else -> A7PreviewPool.MAX
        })
    }

    /** Keep each incumbent representation on an add. The composition fitter
     * still owns the decoder envelope. Explicit quality edits use normal ABR. */
    fun incumbents(installed: Map<String, Int>, desired: Map<String, Int>,
                   overrides: Set<String>, adding: Boolean): Map<String, Int> {
        if (!adding) return emptyMap()
        return installed.filter { (label, height) ->
            height > 0 && label in desired && (label !in overrides || desired[label] == height || desired[label] == 0)
        }
    }

    fun smallHeight(advertised: List<Int>, minimum: Int, ceiling: Int): Int? =
        advertised.filter { (it == 270 || it == 360) && it in minimum..ceiling }.minOrNull()

    fun nextUpgrade(visible: Map<String,Int>, attempts: Map<String,Int>): String? =
        visible.keys.filter { (attempts[it] ?: 0) < 2 }.minByOrNull { attempts[it] ?: 0 }

    fun visiblePreviews(previous: Map<String,Int>, incoming: Set<String>, actual: Map<String,Int>,
                        pinned: Set<String>, ceiling: (String) -> Int) = actual.filter { (label, height) ->
        height > 0 && label !in pinned && height < ceiling(label) &&
            (previous[label] == height || label in incoming && height in setOf(270,360))
    }

    // These heights belong to a particular installed atlas. Director-owned
    // renditions are intentional, so normal preview upgrades must ignore them.
    fun directorHeights(previous: Map<String,Int>, targets: Map<String,Int>, actual: Map<String,Int>,
                        pinned: Set<String>, ceiling: (String) -> Int) = actual.filter { (label, height) ->
        height > 0 && label !in pinned && height <= ceiling(label) &&
            (targets[label]?.let { height <= it } ?: (previous[label] == height))
    }

    data class Phase(val intervalMs: Long, val delayMs: Long, val targetMs: Long)
    fun phase(cutsUs: List<Long>, positionMs: Long, bucket: Int, random: kotlin.random.Random): Phase? {
        val edges = cutsUs.map { it / 1000L }.distinct().sorted()
        val pair = edges.zipWithNext().firstOrNull { (a,b) -> b > positionMs && b-a >= 4 } ?: return null
        val span = pair.second - pair.first
        val target = phaseMs(span, bucket, random)
        val wait = (pair.first + target - positionMs).mod(span)
        return Phase(span, wait, target)
    }

    // Generate a fresh angle within an observed interval and use each
    // quarter once per cycle. Start the real timer only on dispatch.
    fun phaseMs(intervalMs: Long, bucket: Int, random: kotlin.random.Random): Long {
        require(intervalMs >= 4 && bucket in 0..3)
        return random.nextLong(intervalMs * bucket / 4, intervalMs * (bucket + 1) / 4)
    }
}
