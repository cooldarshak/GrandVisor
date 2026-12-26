package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PickerWarmSelectionPolicyTest {
    @Test fun preparedReplacementKeepsTheProgrammeAndOtherFeedOwners() {
        val programme = Any()
        val outgoing = Any()
        val otherOwner = Any()
        val incoming = Any()
        val old = listOf(programme, outgoing, otherOwner)
        val edited = listOf(programme, incoming, otherOwner)
        assertTrue(PickerWarmSelectionPolicy.retainsPreparedTiles(old, edited, 3, replacedIndex = 1))
        assertFalse(PickerWarmSelectionPolicy.retainsPreparedTiles(old, edited, 3))
        assertFalse(PickerWarmSelectionPolicy.retainsPreparedTiles(old, listOf(Any(), incoming, otherOwner), 3, 1))
        assertFalse(PickerWarmSelectionPolicy.retainsPreparedTiles(old, listOf(programme, incoming, Any()), 3, 1))
    }

    @Test fun preparedLayoutAppendsOrReplacesExactlyOneSecondaryLane() {
        val policy = PickerWarmSelectionPolicy
        val incumbent = listOf("F1 Live", "VER", "NOR")
        assertEquals(listOf("F1 Live", "VER", "NOR", "LEC", "PIA"),
            policy.preparedOrder(incumbent, listOf("LEC", "PIA"), null))
        assertEquals(listOf("F1 Live", "LEC", "NOR"), policy.preparedOrder(incumbent, listOf("LEC"), 1))
        assertNull(policy.preparedOrder(incumbent, listOf("LEC"), 0))
        assertNull(policy.preparedOrder(incumbent, listOf("LEC", "PIA"), 1))
        assertNull(policy.preparedOrder(incumbent, listOf("LEC"), 3))
    }

    @Test fun preparedLayoutAdoptsTheCommittedCountAndRequiresTheOriginalTiles() {
        val policy = PickerWarmSelectionPolicy
        val main = Any()
        val oldOnboard = Any()
        val added = Any()
        val original = listOf(main, oldOnboard)
        assertTrue(policy.retainsPreparedTiles(original, original, 2))
        assertTrue(policy.retainsPreparedTiles(original, listOf(main, oldOnboard, added), 3))
        assertFalse(policy.retainsPreparedTiles(original, original, 3))
        assertFalse(policy.retainsPreparedTiles(original, listOf(Any(), oldOnboard, added), 3))
        assertFalse(policy.retainsPreparedTiles(original, listOf(main, added, oldOnboard), 3))
    }

    @Test fun mixedExplicitClearRenditionsCanStageWithTheProgrammeHeight() {
        val high = VideoQuality.P1080
        val low = VideoQuality.P540
        val auto = VideoQuality.AUTO
        val policy = PickerWarmSelectionPolicy
        assertEquals(1080, policy.exactClearPreferredHeight(listOf(high, low), allPinned = true))
        assertEquals(540, policy.exactClearPreferredHeight(listOf(low, high), allPinned = true))
        assertNull(policy.exactClearPreferredHeight(listOf(high, low), allPinned = false))
        assertNull(policy.exactClearPreferredHeight(listOf(high, auto), allPinned = true))
        assertNull(policy.exactClearPreferredHeight(emptyList(), allPinned = true))
    }

    @Test fun pendingBytesUseExactRangeOrBoundedBitrateAndFailSafeOnUnknownLengths() {
        val policy = PickerWarmSelectionPolicy
        val limit = policy.videoLimit(720)
        assertEquals(86L, policy.earlyBytes(86L, -1, -1L, limit))
        assertEquals(1_000_001L, policy.earlyBytes(-1, 2_000_000, 4_000_001L, limit))
        assertEquals(limit.toLong(), policy.earlyBytes(-1, -1, 4_000_000, limit))
        assertEquals(limit.toLong(), policy.earlyBytes(-1, Int.MAX_VALUE, Long.MAX_VALUE, limit))
    }

    @Test fun fastDirectWarmupLeavesTimeForTheSecondTapWithoutExtendingTheDeadline() {
        val policy = PickerWarmSelectionPolicy
        assertEquals(1_850L, policy.companionWaitMs(150L))
        assertEquals(1L, policy.companionWaitMs(1_999L))
        for (elapsed in listOf(-1L, 2_000L, 2_500L, Long.MAX_VALUE))
            assertEquals(0L, policy.companionWaitMs(elapsed))
    }

    @Test fun lowRamAndBufferPressureKeepVideoOutOfThePicker() {
        val policy = PickerWarmSelectionPolicy
        assertTrue(policy.metadataOnly(30_000L, 0, true))
        assertTrue(policy.metadataOnly(5_999L, 0, false))
        assertTrue(policy.metadataOnly(11_999L, 2, false))
        assertFalse(policy.metadataOnly(12_000L, 2, false))
        assertTrue(policy.metadataOnly(12_000L, 3, false))
    }

    @Test fun preparedBodyRemainsEligibleForALaterCutInTheSameParent() {
        val window = app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow(240, 12_000_000, 5_760_000, 2_160)
        assertTrue(PickerWarmSelectionPolicy.sameParent(window, window.copy(queueBoundaryMs = 4_080)))
        assertFalse(PickerWarmSelectionPolicy.sameParent(window, window.copy(programmeStartUs = 17_760_000)))
        assertFalse(PickerWarmSelectionPolicy.sameParent(window, window.copy(positionMs = 6_000)))
        assertFalse(PickerWarmSelectionPolicy.sameParent(window, null))
    }

    @Test fun rollingStandbyNeverFollowsAnUnrelatedSeekOrWaitsForApply() {
        assertTrue(PickerWarmSelectionPolicy.advanceWindow(5000,5760,10760))
        for (target in listOf(4999L,5000L,10761L,16520L))
            assertFalse(PickerWarmSelectionPolicy.advanceWindow(5000,5760,target))
        assertFalse(PickerWarmSelectionPolicy.advanceWindow(Long.MAX_VALUE,1,Long.MIN_VALUE))
        assertEquals(970L,PickerWarmSelectionPolicy.wakeMs(1920,PickerWarmSelectionPolicy.forecastMs(0,1f,true),1f))
        assertEquals(610L,PickerWarmSelectionPolicy.wakeMs(1920,0,2f))
        assertEquals(50L,PickerWarmSelectionPolicy.wakeMs(1919,1900,1f))
    }

    @Test fun pickerWakeUsesTheSameMeasuredLeadAsWindowSelection() {
        fun waitForRead(read: Long, moving: Boolean = true): Long {
            val predicted = PickerWarmSelectionPolicy.forecastMs(12000,1f,moving,read)
            return PickerWarmSelectionPolicy.wakeMs(13920,predicted,1f)
        }
        assertEquals(970L, waitForRead(0))
        assertEquals(570L, waitForRead(1000))
        assertEquals(50L, waitForRead(1600))
        assertEquals(1570L, waitForRead(1000, false))
        assertEquals(50L, PickerWarmSelectionPolicy.wakeMs(13000,13600,1f))
        assertEquals(2500L, PickerWarmSelectionPolicy.wakeMs(13000,12000,Float.NaN))
    }

    @Test fun directCompanionRequiresIdenticalWindowAndSpareProgrammeCapacity() {
        val primary = app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow(5760, 20000000, 5760000)
        fun allowed(current: app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow? = primary,
                    speed:Float=1f, reserve:Long=12000, reads:Int=0, remaining:Long=500) =
            PickerWarmSelectionPolicy.directCompanionWindow(primary,current,speed,reserve,reads,remaining)
        assertEquals(primary,allowed(primary.copy()))
        assertNull(allowed(null))
        assertNull(allowed(primary.copy(positionMs=5761)))
        assertNull(allowed(primary.copy(programmeStartUs=25760000)))
        assertNull(allowed(primary.copy(durationUs=5759999)))
        assertNull(allowed(speed=1.5f))
        assertNull(allowed(reserve=11999))
        assertNull(allowed(reads=1))
        assertNull(allowed(remaining=499))
        assertNull(allowed(remaining=2501))
    }

    @Test fun directPressRequiresBufferedClearSingleReplay() {
        fun allow(n:Int=1,buffer:Long=12000,stall:Boolean=false,recovery:Boolean=false,
                  playing:Boolean=true,live:Boolean=false,clear:Boolean=true,speed:Float=1f)=
            PickerWarmSelectionPolicy.allowDirectPress(n,buffer,stall,recovery,playing,live,clear,speed)
        assertTrue(allow())
        assertFalse(allow(n=2))
        assertTrue(allow(buffer=6000))
        assertFalse(allow(buffer=5999))
        assertTrue(allow(buffer=9000,speed=1.5f))
        assertFalse(allow(buffer=8999,speed=1.5f))
        assertFalse(allow(speed=2f))
        assertFalse(allow(speed=Float.NaN))
        assertFalse(allow(stall=true))
        assertFalse(allow(recovery=true))
        assertFalse(allow(playing=false))
        assertFalse(allow(live=true))
        assertFalse(allow(clear=false))
    }

    @Test fun directVideoLeavesAPlaybackFloorAndDefersToProgrammeReads() {
        for (speed in listOf(1f,1.5f)) {
            val idle = (8500 * speed).toLong()
            val busy = (12000 * speed).toLong()
            assertFalse(PickerWarmSelectionPolicy.directVideoAllowed(idle-1,speed,0))
            assertTrue(PickerWarmSelectionPolicy.directVideoAllowed(idle,speed,0))
            assertFalse(PickerWarmSelectionPolicy.directVideoAllowed(busy-1,speed,1))
            assertTrue(PickerWarmSelectionPolicy.directVideoAllowed(busy,speed,1))
            assertFalse(PickerWarmSelectionPolicy.directVideoAllowed(90000,speed,2))
            assertFalse(PickerWarmSelectionPolicy.directVideoAllowed(90000,speed,-1))
        }
        assertFalse(PickerWarmSelectionPolicy.directVideoAllowed(Long.MAX_VALUE,2f,0))
    }

    @Test fun fullHdReadFitsObservedLargeGroupsWhileOtherSizesStayBounded() {
        assertTrue(PickerWarmSelectionPolicy.videoLimit(1080)>=4_429_962)
        assertEquals(4*1024*1024,PickerWarmSelectionPolicy.videoLimit(540))
        assertEquals(5*1024*1024,PickerWarmSelectionPolicy.videoLimit(Int.MAX_VALUE))
    }

    @Test fun forecastIsBoundedAndOnlyForAdvancingNormalSpeed() {
        assertEquals(1600L,PickerWarmSelectionPolicy.forecastMs(1000L,1f,true))
        assertEquals(1000L,PickerWarmSelectionPolicy.forecastMs(1000L,1f,false))
        assertEquals(1000L,PickerWarmSelectionPolicy.forecastMs(1000L,2f,true))
        assertEquals(Long.MAX_VALUE,PickerWarmSelectionPolicy.forecastMs(Long.MAX_VALUE,1f,true))
    }

    @Test fun sourceWarmCanSurviveOtherSelectionChangesOnlyAtExactRenditionAndReplayWindow(){
        fun matches(selected:Boolean=true,content:Boolean=true,trial:Boolean=true,height:Int=1080,position:Long=12_500)=
            PickerWarmSelectionPolicy.sameSourceWindow(selected,content,trial,1080,height,10_000,position)
        assertTrue(matches())
        assertFalse(matches(selected=false))
        assertFalse(matches(content=false))
        assertFalse(matches(trial=false))
        assertFalse(matches(height=720))
        assertFalse(matches(position=12_501))
        assertFalse(matches(position=-1))
    }

    @Test fun expiredChoicePositionCanUseOnlyAProvedForwardResidentParent() {
        val policy = PickerWarmSelectionPolicy
        fun matches(position:Long, height:Int=540, sameTrial:Boolean=true, proof:()->Boolean) =
            policy.sameSourceWindow(true,true,sameTrial,540,height,10_000,position,proof)
        assertFalse(matches(12_524) { false })
        assertTrue(matches(12_524) { true })
        assertTrue(matches(12_533) { true })
        assertFalse(matches(12_533, height=1080) { error("Changed rendition cannot be checked") })
        assertFalse(matches(12_533, sameTrial=false) { error("Changed trial cannot be checked") })
        assertFalse(matches(7_467) { error("Backward jump cannot reuse the aged choice") })
        assertTrue(matches(12_500) { error("Current choice needs no extra proof") })
    }

    @Test fun progressingPairKeepsForegroundRunwayAndNeverExtendsOtherSpeeds() {
        fun budget(delta:Long, speed:Float=1f) =
            PickerWarmSelectionPolicy.joinBudgetMs(1000L+delta,1000L,speed,true)
        assertEquals(0L,budget(551))
        assertEquals(200L,budget(2500))
        assertEquals(400L,budget(2751))
        assertEquals(600L,budget(3100))
        assertEquals(200L,budget(9000,2f))
        assertEquals(200L,PickerWarmSelectionPolicy.joinBudgetMs(9000,1000,1f))
    }

    @Test fun speculativeJoinCannotUseTheAdaptiveQueueLead() {
        fun budget(delta:Long,speed:Float=1f) =
            PickerWarmSelectionPolicy.joinBudgetMs(1000L+delta,1000L,speed)
        assertEquals(0L,budget(0L))
        assertEquals(0L,budget(551L))
        assertEquals(50L,budget(601L))
        assertEquals(200L,budget(751L))
        assertEquals(0L,budget(900L,2f))
        assertEquals(200L,budget(201L,0.25f))
        assertEquals(0L,budget(1000L,Float.NaN))
        assertEquals(0L,budget(1000L,0f))
    }
}
