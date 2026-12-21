package app.grandvisor

import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class OverlayEdgeProjectionTest {
    private val geometry = TrackGeometry(floatArrayOf(
        0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f,
    ))
    @Test fun primitiveSortingMatchesStableLegacySortedByProgressIncludingOverlaps() {
        val projection = OverlayEdgeProjection()
        val random = Random(66012L)
        repeat(400) { round ->
            val count = round % 24
            val cars = List(count) { index ->
                // Deliberately collocated markers and ties.
                val x = if (index % 4 == 0) 0f else random.nextInt(100).toFloat()
                val y = if (index % 4 == 0) 0f else random.nextInt(100).toFloat()
                Car(index.toString(), x, y, LapState.UNKNOWN)
            }
            val expected = cars.map { it to geometry.progress(it.x, it.y) }.sortedBy { it.second }
            assertEquals(count, projection.update(cars, geometry))
            for (i in expected.indices) {
                assertSame("incorrect sorted driver at round $round index $i",
                    expected[i].first, projection.car(i))
                assertEquals(expected[i].second, projection.fraction(i), 0f)
            }
        }
        assertEquals(0, projection.update(emptyList(), geometry))
    }
    @Test fun retainedProjectionCanGrowBeyondAnInitialGridWithoutAllocatingEachFrame() {
        val projection = OverlayEdgeProjection()
        val many = List(100) { Car(it.toString(), (it % 20).toFloat(), it.toFloat(), LapState.UNKNOWN) }
        assertEquals(100, projection.update(many, geometry))
        assertEquals(100, projection.update(many, geometry))
        val singleton = listOf(many[2])
        assertEquals(1, projection.update(singleton, geometry))
        assertSame(singleton[0], projection.car(0))
    }
    @Test fun mutableCanvasProjectionRetainsStableDriverOrderAndIdentity() {
        val projection = OverlayEdgeProjection()
        val cars = List(24) { index -> OverlayDrawCar(index.toString()).apply {
            x = (index % 7).toFloat() * 9f
            y = (index % 5).toFloat() * 11f
            state = LapState.UNKNOWN
        } }
        repeat(60) { frame ->
            cars.forEachIndexed { index, car -> car.x = (index * 7 + frame % 3).toFloat() }
            val expected = cars.map { it to geometry.progress(it.x, it.y) }.sortedBy { it.second }
            assertEquals(24, projection.updateForDraw(cars, geometry))
            for (i in expected.indices) {
                assertSame(expected[i].first, cars[projection.drawIndex(i)])
                assertEquals(expected[i].second, projection.fraction(i), 0f)
            }
        }
        assertEquals(0, projection.updateForDraw(emptyList(), geometry))
        assertEquals(24, projection.updateForDraw(cars, geometry))
    }

    @Test fun reuseOnlyExactGeometryAndReadCurrentCarsOnEveryDraw() {
        val projection = OverlayEdgeProjection()
        val moving = OverlayDrawCar("44").apply { x = 90f }
        val fixed = OverlayDrawCar("16").apply { x = 40f }
        val cars = listOf(moving, fixed)
        projection.updateForDraw(cars, geometry)
        assertTrue(projection.matches(cars, geometry))
        assertEquals(1, projection.drawIndex(0))
        assertFalse(projection.matches(cars.reversed(), geometry))
        assertFalse(projection.matches(cars, TrackGeometry(geometry.outline.copyOf())))
        assertFalse(projection.matches(cars.take(1), geometry))

        // A fresh live packet can change identity and status without motion.
        val packet = listOf(Car("5", 90f, 0f, LapState.UNKNOWN), Car("1", 40f, 0f, LapState.PUSH))
        assertTrue(projection.matches(packet, geometry))
        projection.update(packet, geometry)
        assertSame(packet[1], projection.car(0))
        assertEquals(LapState.PUSH, projection.car(0).state)

        // The draw sampler mutates in place, even on a paused correction.
        moving.x = 10f
        assertFalse(projection.matches(cars, geometry))
        projection.updateForDraw(cars, geometry)
        assertEquals(0, projection.drawIndex(0))
        assertEquals(geometry.progress(10f, 0f), projection.fraction(0), 0f)
        moving.y = 1f
        assertFalse(projection.matches(cars, geometry))
    }

    @Test fun castPacketCarsAndLocalDrawCarsShareTheSameStableProjection() {
        val index = OverlayEdgeProjection()
        val immutable: List<OverlayMotionCar> = listOf(
            Car("16", 10f, 10f, LapState.UNKNOWN),
            Car("44", 20f, 20f, LapState.PUSH),
        )
        val mutable: List<OverlayMotionCar> = immutable.map {
            OverlayDrawCar(it.number).apply {
                x = it.x
                y = it.y
                state = it.state
            }
        }
        assertEquals(2, index.updateForDraw(immutable, geometry))
        val orderedIds = (0 until 2).map { immutable[index.drawIndex(it)].number }
        assertEquals(2, index.updateForDraw(mutable, geometry))
        assertEquals(orderedIds, (0 until 2).map { mutable[index.drawIndex(it)].number })
        assertEquals("Cast packet state preserved", LapState.PUSH,
            mutable.first { it.number == "44" }.state)
    }

}
