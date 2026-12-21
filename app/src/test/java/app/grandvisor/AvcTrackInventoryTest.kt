package app.grandvisor

import org.junit.Assert.assertTrue
import org.junit.Test

class AvcTrackInventoryTest {
    private val full = AvcTrackInventory.Size(1920, 1080)
    private val mid = AvcTrackInventory.Size(1280, 720)
    private val low = AvcTrackInventory.Size(960, 540)
    private val main = AvcTrackInventory.Lane(1025, full, setOf(full, mid), emptySet())
    private val driver = AvcTrackInventory.Lane(1016, low, setOf(low, mid), emptySet())
    private fun check(expected: String, vararg lanes: AvcTrackInventory.Lane) =
        assertTrue(AvcTrackInventory.describe(lanes.toList()).substringBefore(" ") == "result=$expected")

    @Test fun allCamerasMustOfferCommonSize() {
        check("GEOMETRY_ONLY", main, driver.copy(known = setOf(full)))
        check("LOWER_RESOLUTION_ONLY", main, driver)
        check("NO_OBSERVED_OVERLAP", main, driver, driver.copy(channel = 1015, known = setOf(low)))
    }

    @Test fun incompleteRateDoesNotAuthorizeAMatch() {
        check("RATE_UNKNOWN", main, driver.copy(unknownRate = setOf(full)))
        check("LOWER_RESOLUTION_RATE_UNKNOWN", main, driver.copy(known = emptySet(), unknownRate = setOf(mid)))
    }

    @Test fun incompleteOrDuplicateOwnerCannotCount() {
        check("INCOMPLETE", main, main)
        check("INCOMPLETE", main, driver.copy(current = null))
        check("INCOMPLETE", main, driver.copy(channel = null))
    }
}
