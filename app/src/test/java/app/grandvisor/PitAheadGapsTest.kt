package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class PitAheadGapsTest {
    private fun exhaustive(values: List<Float>): List<Float?> = values.mapIndexed { i, at ->
        values.indices.filter { it != i }.minOfOrNull { (values[it] - at).mod(1f) }
    }

    @Test fun exactOracleForTiesWrapAndSingleCar() {
        listOf(emptyList(), listOf(.3f), listOf(.95f, .02f, .02f, .4f),
            listOf(0f, .99999994f, .4f), listOf(0f, 1f, -.1f), listOf(-0f, 0f, .3f),
            List(22) { .25f }).forEach { assertEquals(exhaustive(it), pitAheadGaps(it)) }
    }

    @Test fun seededReplayParityWithMovingAndMissingCars() {
        val random = Random(983)
        repeat(1000) {
            val values = List(random.nextInt(0, 23)) { if (random.nextInt(5) == 0) .25f else random.nextFloat() }
            assertEquals(exhaustive(values), pitAheadGaps(values))
        }
    }
}
