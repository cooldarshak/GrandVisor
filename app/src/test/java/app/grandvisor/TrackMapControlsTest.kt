package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMapControlsTest {
    @Test fun movingTvTargetsRetainOrderedFocusMembership() {
        val members = DriverFocusMembership()
        val first = members.update(listOf("1" to androidx.compose.ui.geometry.Offset.Zero,
            "4" to androidx.compose.ui.geometry.Offset(4f, 2f)))
        val moved = members.update(listOf("1" to androidx.compose.ui.geometry.Offset(7f, 5f),
            "4" to androidx.compose.ui.geometry.Offset.Zero))
        org.junit.Assert.assertSame(first, moved)
        org.junit.Assert.assertEquals(listOf("4"), members.update(listOf("4" to androidx.compose.ui.geometry.Offset.Zero)))
        org.junit.Assert.assertEquals(listOf("1", "4"), first)
    }

    @Test
    fun lockedMapControlHidesAfterItsTemporaryVisibilityExpiresOnTouchDevices() {
        assertTrue(shouldShowMapLockControl(mapLocked = true, isTv = false, temporarilyVisible = true))
        assertFalse(shouldShowMapLockControl(mapLocked = true, isTv = false, temporarilyVisible = false))
    }

    @Test
    fun unlockedMapControlAlwaysRemainsVisible() {
        assertTrue(shouldShowMapLockControl(mapLocked = false, isTv = false, temporarilyVisible = false))
    }

    @Test
    fun tvHidesIdleLockAndRevealsItForDpadNavigation() {
        assertFalse(shouldShowMapLockControl(mapLocked = true, isTv = true, temporarilyVisible = false))
        assertTrue(shouldShowMapLockControl(true, true, false, chromeVisible = true))
        assertTrue(shouldShowMapLockControl(true, true, false, lockFocused = true))
    }

    @Test
    fun lockControlAutoHideWindowIsFiveSeconds() {
        assertTrue(MAP_LOCK_CONTROL_AUTO_HIDE_MS == 5_000L)
    }
}
