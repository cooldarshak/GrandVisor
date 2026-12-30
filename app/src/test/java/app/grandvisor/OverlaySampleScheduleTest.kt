package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlaySampleScheduleTest {
    @Test fun metadataOnlyFallbackSleepsUntilTheNextUsefulDisplayInterval() {
        assertEquals(83L, hudMetadataRearmMs(0L, 0L))
        assertEquals(53L, hudMetadataRearmMs(0L, 30_000_000L))
        assertEquals(0L, hudMetadataRearmMs(0L, 88_000_000L))
        assertEquals(0L, hudMetadataRearmMs(0L, 200_000_000L))
        assertEquals(0L, hudMetadataRearmMs(Long.MIN_VALUE, 15L))
        assertEquals(0L, hudMetadataRearmMs(15L, 10L))
        assertTrue(hudMediaSampleDue(32_000_000L, 0L, false, true))
    }

    @Test fun nestedOverlayWakeAndReparkDeliverEachCallbackOnce() {
        val clock=HudMediaClock(0L,androidx.compose.runtime.mutableLongStateOf(0L),
            androidx.compose.runtime.mutableLongStateOf(0L))
        val seen=mutableListOf<Int>()
        val next:()->Unit={ seen.add(3) }
        val first:()->Unit={
            seen.add(1)
            clock.park { seen.add(2) }
            clock.signalDemand()
            clock.park(next)
        }
        clock.park(first)
        clock.park(first)
        clock.park { seen.add(4) }
        clock.signalDemand()
        assertEquals(listOf(1,2,4),seen)
        clock.signalDemand()
        clock.park(next)
        clock.unpark(next)
        clock.signalDemand()
        assertEquals(listOf(1,2,4,3),seen)
    }

    @Test fun lateTvOverlayYieldsOnlyWhenBehindAndResumesAtNormalCadence() {
        assertEquals(9L,tvOverlayYieldMs(false,0L,500_000_000L,9L))
        assertEquals(32L,tvOverlayYieldMs(true,0L,60_000_000L,0L))
        assertEquals(80L,tvOverlayYieldMs(true,0L,500_000_000L,0L))
        assertEquals(9L,tvOverlayYieldMs(true,0L,0L,9L))
    }

    @Test fun mapAndTowerShareOneTickButSeekPauseAndReplacementAreImmediate() {
        val epoch=androidx.compose.runtime.mutableLongStateOf(1L)
        val clock=HudMediaClock(0L,androidx.compose.runtime.mutableLongStateOf(0L),epoch)
        var calls=0L
        clock.tick={ ++calls }
        repeat(3){clock.beforeProducer(100)}
        assertEquals(1L,calls)
        epoch.longValue++
        clock.beforeProducer(100)
        clock.signalDemand()
        clock.beforeProducer(100)
        clock.tick={ ++calls }
        clock.beforeProducer(100)
        assertEquals(4L,calls)
        clock.setPlaybackPaused(true)
        repeat(2){clock.beforeProducer(100)}
        assertEquals(6L,calls)
    }

    @Test fun stationaryClockStillRespondsImmediatelyToSeekAndNormalPlayback() {
        assertFalse(stationaryHudDue(20_000_000L,0L,4,false))
        assertTrue(stationaryHudDue(20_000_000L,0L,0,false))
        assertTrue(stationaryHudDue(1L,0L,4,true))
        assertTrue(stationaryHudDue(48_000_000L,0L,4,false))
    }
    @Test fun pausedClockDemandOnlySamplesOncePerExplicitEvent() {
        val demand=PausedHudSampleDemand()
        assertTrue(demand.consume())
        repeat(100){assertFalse(demand.consume())}
        demand.request();demand.request()
        assertTrue(demand.consume())
        assertFalse(demand.consume())
    }

    @Test fun pausedSmallSeekAlwaysPublishesMetadataWithoutNextAnimationTick() {
        assertTrue(hudMetadataDue(true,true,false,16_000_000L,0L,true,0))
        assertFalse(hudMetadataDue(false,true,false,16_000_000L,0L,true,0))
        assertTrue(hudMetadataDue(false,false,false,16_000_000L,0L,true,0))
    }
    @Test fun avoidsRedrawingTextAtEveryDisplayRefresh() {
        assertTrue(isOverlaySampleDue(1_000, Long.MIN_VALUE))
        assertFalse(isOverlaySampleDue(1_008, 1_000))
        assertFalse(isOverlaySampleDue(1_016, 1_000))
        assertFalse(isOverlaySampleDue(1_099, 1_000))
        assertTrue(isOverlaySampleDue(1_100, 1_000))
        assertTrue(isOverlaySampleDue(1_200, 1_100))
    }

    @Test fun metadataOnlyClockAvoidsMotionRateSamplingButEpochAndMountRemainImmediate() {
        assertTrue(hudMediaSampleDue(0L, Long.MIN_VALUE, false, false))
        assertFalse(hudMediaSampleDue(16_000_000L, 0L, false, false))
        assertTrue(hudMediaSampleDue(16_000_000L, 0L, true, false))
        assertTrue(hudMediaSampleDue(16_000_000L, 0L, false, true))
        assertFalse(hudMediaSampleDue(99_999_999L, 0L, false, false))
        assertTrue(hudMediaSampleDue(100_000_000L, 0L, false, false))
        assertTrue(hudMediaSampleDue(0L, 100_000_000L, false, false))
    }

    @Test fun restartsCleanlyAfterClockReset() {
        assertTrue(isOverlaySampleDue(100, 1_000))
        assertFalse(isOverlaySampleDue(100, 100))
    }

    @Test fun staticOverlaySamplingStaysNearTenHzWhileDrawClockRemainsSixtyHz() {
        // The slow Compose clock is exclusively for static event/layout state.
        // Canvas driver-marker motion runs on a separate 60 Hz draw clock.
        assertEquals(100L, MAP_RENDER_INTERVAL_MS)
        assertEquals(100_000_000L, TV_MAP_FRAME_INTERVAL_NS)
        assertEquals(MAP_RENDER_INTERVAL_MS, TV_MAP_FRAME_INTERVAL_NS / 1_000_000L)
        assertTrue(isOverlayDrawFrameDue(15_000_000L, 0L))
        // The low-rate metadata sampler is independent of a 60/120Hz video
        // display clock. Irregular coroutine wakeups must not produce a burst
        // of map recompositions, and missed intervals must recover cleanly.
        val wakeupsMs = listOf(0L, 100L, 207L, 314L, 418L, 524L, 632L, 738L, 844L, 951L)
        var published = 0
        var lastPublishedMs = Long.MIN_VALUE
        for (timeMs in wakeupsMs) {
            if (isOverlaySampleDue(timeMs, lastPublishedMs)) {
                published++
                lastPublishedMs = timeMs
            }
        }
        assertEquals(10, published)
        assertFalse(isOverlaySampleDue(952L, lastPublishedMs))
    }

    @Test fun sharedProducerHintCannotDelayIndependentMotionOrSurviveAnEpochChange() {
        val epoch=androidx.compose.runtime.mutableLongStateOf(1L)
        val clock=HudMediaClock(0L,androidx.compose.runtime.mutableLongStateOf(0L),epoch)
        clock.tick={ 31L }
        clock.beforeProducer(1L)
        assertEquals(31L,clock.producerRearm(1L,false))
        assertEquals(0L,clock.producerRearm(1L,true))
        assertEquals(0L,clock.producerRearm(2L,false))
        epoch.longValue++
        assertEquals(0L,clock.producerRearm(1L,false))
        clock.beforeProducer(2L)
        clock.signalDemand()
        assertEquals(0L,clock.producerRearm(2L,false))
    }
}
