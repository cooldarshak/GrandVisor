package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class LazyProjectedSnapshotTest {
    @Test fun projectionIsDeferredAndRunsOncePerSnapshotAndProjection() {
        var calls=0
        val cars=listOf(3,1,2)
        val first=lazyProjectedSnapshot(cars) { calls++;it*2 }
        // A moving route without hit targets never requests this snapshot.
        assertEquals(0,calls)
        assertEquals(listOf(6,2,4),first.value)
        assertEquals(listOf(6,2,4),first.value)
        assertEquals(3,calls)
        val changedFit=lazyProjectedSnapshot(cars) { calls++;it*3 }
        assertEquals(listOf(9,3,6),changedFit.value)
        val changedCars=lazyProjectedSnapshot(listOf(4,2)) { calls++;it*3 }
        assertEquals(listOf(12,6),changedCars.value)
        assertEquals(8,calls)
    }
}
