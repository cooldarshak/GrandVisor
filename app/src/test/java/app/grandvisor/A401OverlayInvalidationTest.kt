package app.grandvisor

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class A401OverlayInvalidationTest {
    @Test fun onlyMovingFocusTargetsPitPredictionAndBakedCaptureNeedFullMetadataCadence() {
        assertFalse(needsMapMetadataTicks(true, false, false, false))
        assertTrue(needsMapMetadataTicks(true, true, false, false))
        assertFalse(needsMapMetadataTicks(false, true, false, false))
        assertTrue(needsMapMetadataTicks(true, false, true, false))
        assertTrue(needsMapMetadataTicks(true, false, false, true))
    }

    @Test fun pausedTowerWaitsForMetadataEpochOrIndependentInput() = runBlocking {
        val clock = HudMediaClock(100L, mutableLongStateOf(100L), mutableLongStateOf(1L))
        val input = mutableLongStateOf(0L)
        suspend fun expectWake(change: () -> Unit) {
            val epoch = clock.epoch.longValue
            val time = clock.metadata.longValue
            val revision = input.longValue
            val wait = async(start = CoroutineStart.UNDISPATCHED) {
                clock.awaitTowerChange(epoch, time) { input.longValue != revision }
            }
            assertFalse(wait.isCompleted)
            change()
            Snapshot.sendApplyNotifications()
            withTimeout(2_000L) { wait.await() }
        }
        expectWake { clock.metadata.longValue++ }
        expectWake { clock.epoch.longValue++ }
        expectWake { input.longValue++ }
        // A change during worker sampling must not require another notification.
        withTimeout(2_000L) { clock.awaitTowerChange(2L, 101L) { input.longValue != 0L } }
    }

    @Test fun movingCarTimeDoesNotRepublishUnchangedMapButFlagsAndSeekDo() {
        val clock = mutableLongStateOf(0L)
        val history = TrackFlags(emptyList(), listOf(1_000L to 4, 2_000L to 1))
        val events = derivedStateOf(MapEventPolicy) {
            val now = clock.longValue
            MapEventSample(now, history.at(now), null)
        }
        val green = events.value
        for (i in 1..9) {
            clock.longValue = i * 100L
            assertSame(green, events.value)
        }
        clock.longValue = 1_000L
        assertTrue(events.value.flags.track.safetyCar)
        clock.longValue = 1_100L
        assertEquals(1_100L, events.value.time)
        clock.longValue = 100L
        assertEquals(TrackCondition.CLEAR, events.value.flags.track)
    }

    @Test fun restartCountdownAndMissingPositionNoticeRemainCurrent() {
        val flags = FlagPicture(TrackCondition.RED, emptyMap(), Resumption(0, 4_000, "Race"))
        fun event(at: Long, notice: String? = null) = MapEventSample(at, flags, notice)
        assertTrue(MapEventPolicy.equivalent(event(1_100), event(1_999)))
        assertFalse(MapEventPolicy.equivalent(event(1_999), event(2_000)))
        assertFalse(MapEventPolicy.equivalent(event(1_100), event(1_100, "pending")))
        assertFalse(MapEventPolicy.equivalent(event(1_100), MapEventSample(1_100,
            FlagPicture(TrackCondition.RED, mapOf(2 to 1)), null)))
    }

    private val car = CardState(1, emptyList(), emptyList(), 100L, null, "+2", false)
    private val next = car.copy(position = 2)
    private val original = TowerSample(listOf("44" to car, "4" to next),
        TowerSessionHeaderData("RACE", "CLEAR", Color.Green, "L1", emptyList()),
        emptyMap(), emptyMap())

    @Test fun onboardClockAndGapDoNotInvalidateTowerOrDiscardAdjacentChanges() {
        val changed = "44" to car.copy(runningMs = 999L, gap = "+3")
        assertSame(original, original.copy(rows = listOf(changed, "4" to next))
            .withStableTowerRows(original))
        val moved = original.copy(rows = listOf(changed, "4" to next.copy(inPit = true)))
            .withStableTowerRows(original)
        assertSame(original.rows.first(), moved.rows.first())
        assertTrue(moved.rows.last().second.inPit)
        assertFalse(original.rows.last().second.inPit)
    }

    @Test fun preserveRankChangesSectorPaceAndSpeedOnlyChanges() {
        val reordered = original.copy(rows = original.rows.reversed())
        assertEquals(reordered, reordered.withStableTowerRows(original))
        val sector = SectorCell("25.001", Pace.PURPLE)
        val current = original.copy(rows = listOf("44" to car.copy(sectors = listOf(sector)), "4" to next))
        assertEquals(current, current.withStableTowerRows(original))
        val faster = original.copy(speeds = mapOf("44" to (290 to 7)))
        assertEquals(faster, faster.withStableTowerRows(original))
    }
}
