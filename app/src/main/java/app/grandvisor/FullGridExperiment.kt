package app.grandvisor

import app.grandvisor.tiled.HevcMixedArchiveAtlasPlan
import app.grandvisor.tiled.SpeculativeMemoryAdmission

/**
 * An experiment is scoped to one playback owner and the actual onboard roster.
 * Never infer a receiver result from phone counters or a driver from a filler cell.
 */
internal object FullGridExperiment {
    enum class Mode { CLEAR_RAMP, PAIRED_RAMP, INSTALLED_SET }
    enum class Scope { DEVICE, SENDER, RECEIVER }
    data class Plan(
        val mode: Mode, val scope: Scope, val roster: Set<String>, val limit: Int,
        val programme: String, val dimensions: Pair<Int,Int>, val installed: Map<Int,String> = emptyMap(),
    ) {
        init {
            require(limit in 1..minOf(roster.size, HevcMixedArchiveAtlasPlan.MAX_GRID_SOURCES - 1))
            require(dimensions.first > 0 && dimensions.second > 0)
            require(installed.size <= limit && installed.values.toSet().size == installed.size &&
                roster.containsAll(installed.values))
            require(mode != Mode.INSTALLED_SET || installed.size == limit)
            require(mode != Mode.CLEAR_RAMP || installed.isEmpty())
        }
        val firstGoal get() = installed.size.coerceAtLeast(1)
        fun endReason(count: Int) = when {
            count != limit -> null
            count == roster.size -> "FULL_ROSTER"
            mode == Mode.INSTALLED_SET -> "INSTALLED_SET_ONLY"
            mode == Mode.PAIRED_RAMP -> "RECEIVER_LIMIT"
            else -> "PACKET_LIMIT"
        }

        /** Source labels stay in memory. Only racing numbers go in the report. */
        fun drivers(labels: List<String>, hidden: Map<String,String>, visible: List<Int>,
                    actual: (String) -> Pair<Int,Int>?): Set<String> {
            val main = labels.indexOf(programme)
            if (main < 0 || visible != listOf(main) || actual(programme) != dimensions ||
                labels.size != hidden.size + 1 || labels.toSet().size != labels.size ||
                programme in hidden || labels.any { it != programme && it !in hidden }) return emptySet()
            val drivers = hidden.values.toSet()
            if (drivers.size != hidden.size || !roster.containsAll(drivers) ||
                hidden.keys.any { actual(it) != (480 to 270) }) return emptySet()
            return drivers
        }
    }

    // Use high-water bytes only for the retained composition. Reserve the
    // full transfer allowance for *each new* camera. Actual group sizes still
    // have to pass the native admission and process-wide memory checks.
    fun charge(input: Long, output: Long, incoming: Int, fallback: Long): Long? {
        if (incoming < 1 || input <= 0 || output <= 0 || input > Int.MAX_VALUE || output > Int.MAX_VALUE)
            return SpeculativeMemoryAdmission.charge(fallback, fallback)
        val additional = incoming.toLong() * PickerWarmSelectionPolicy.videoLimit(270)
        val reserveIn = input + input / 2 + additional
        val reserveOut = output + output / 2 + additional
        return SpeculativeMemoryAdmission.charge(reserveIn, reserveOut)
    }
}
