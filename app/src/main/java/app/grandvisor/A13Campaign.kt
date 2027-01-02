package app.grandvisor

internal object A13Campaign {
    fun plan(): List<A12Case> = buildList {
        fun trial(step: Int, operation: String = "ADD", feeds: Int = 2, path: String = "BASELINE") {
            add(A12Case("A13.$step", "ROLLING", operation, feeds, path = path))
        }
        trial(1)
        trial(2)
        trial(3)
        trial(4)
        trial(5, path = "ENTRY")
        trial(6, path = "QUEUE")
        trial(7)
        trial(8)
        repeat(5) { trial(9) }
        trial(10, "DIRECTOR_PIT", 3)
        trial(10, "DIRECTOR_PAIRS", 5)
        trial(10, "DIRECTOR_NATURAL")
        trial(11)
        trial(12, "BATCH", 4)
    }

    fun limit(step: Int, available: Int): Int = when (step) {
        1 -> 0
        2 -> minOf(8, available)
        3 -> minOf(16, available)
        else -> available
    }
}
