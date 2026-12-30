package app.grandvisor

import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PickerPredecodeTest {
    @Test fun expiredApplyDetachesWithoutCancellingClaimedProducer() = kotlinx.coroutines.runBlocking<Unit> {
        val lane = lane()
        val end = lane.choiceNs + PickerWarmSelectionPolicy.PICKER_BUDGET_MS * 1_000_000L
        assertTrue(lane.accept(end - 1_000_000L, true))
        lane.arm(40, end - 1_000_000L)
        assertEquals(1L, lane.joinRemainingMs(end - 1_000_000L))
        val producer = kotlinx.coroutines.CompletableDeferred<Unit>()
        assertFalse(lane.awaitSettlement(producer, end))
        assertTrue(producer.isActive)
        lane.abandon()
        assertTrue(lane.shouldPrepare(end, true))
        lane.installed(40, end)
        assertFalse(lane.mayReveal(end))
        producer.complete(Unit)
        assertTrue(lane.awaitSettlement(producer, end))
    }

    @Test fun claimedCutRetainsTheOriginalApplyThroughLatePublication() = kotlinx.coroutines.runBlocking<Unit> {
        val lane = lane()
        val end = lane.choiceNs + PickerWarmSelectionPolicy.PICKER_BUDGET_MS * 1_000_000L
        lane.accept(lane.choiceNs, true)
        lane.arm(40, lane.choiceNs)
        val producer = kotlinx.coroutines.CompletableDeferred<Unit>()
        assertFalse(lane.awaitSettlement(producer, end))
        launch {
            lane.installed(40, end)
            producer.complete(Unit)
        }
        assertTrue(lane.awaitClaimed(producer, end))
        assertFalse(lane.mayReveal(end))
        lane.observe(41, end + 1)
        assertTrue(lane.mayReveal(end + 1))
    }

    private fun lane() = PickerPredecode(1_000_000, 9)

    @Test fun onlyOneNewOnboardWithSufficientProgrammeReserve() {
        fun allowed(add: Int = 1, remove: Int = 0, room: Int = 2, installed: Int = 2,
                    decoders: Int = 1, buffer: Long = 15000L, speed: Float = 1f,
                    low: Boolean = false, recovery: Boolean = false, reads: Int = 1) =
            PickerPredecode.eligible(add, remove, room, installed, 2, decoders, buffer, speed, low, recovery, reads)
        assertTrue(allowed())
        assertFalse(allowed(add = 2))
        assertFalse(allowed(remove = 1))
        assertFalse(allowed(room = 0))
        assertFalse(allowed(installed = 3))
        assertFalse(allowed(decoders = 2))
        assertFalse(allowed(buffer = 11999))
        assertFalse(allowed(speed = 1.5f))
        assertFalse(allowed(low = true))
        assertFalse(allowed(recovery = true))
        assertFalse(allowed(reads = 3))
    }

    @Test fun samePtsDoesNotCountAsMotionAndWrongOrExpiredApplyCannotReveal() {
        val lane = lane()
        lane.arm(70, 2_000_000)
        lane.installed(75, 3_000_000)
        lane.observe(75)
        lane.observe(74)
        assertEquals(PickerPredecode.Phase.INSTALLED, lane.phase)
        lane.observe(76)
        assertEquals(PickerPredecode.Phase.ADVANCING, lane.phase)
        assertFalse(lane.mayReveal(4_000_000))
        assertFalse(lane.accept(4_000_000, false))
        assertTrue(lane.accept(5_000_000, true))
        assertFalse(lane.accept(5_000_001, true))
        assertFalse(lane.mayReveal(4_000_000))
        assertTrue(lane.mayReveal(5_000_000))
        assertFalse(lane.mayReveal(3_003_000_001))
        lane.retire()
        assertFalse(lane.mayReveal(6_000_000))
    }

    @Test fun freshMovingPicturesExtendTheIdleLimitWithinAnAbsoluteBound() {
        val camera = PickerPredecode(0, 9)
        camera.arm(100L, 0L)
        camera.installed(100L, 0L)
        for (second in 1L..10L) camera.observe(100L + second, second * 1_000_000_000L)
        assertFalse(camera.expired(11_000_000_000L))
        camera.observe(110L, 11_100_000_000L) // a duplicate cannot extend the lease
        assertTrue(camera.expired(12_000_000_001L))
        camera.observe(112L, 12_000_000_001L) // a stale lane cannot revive
        assertEquals(110L, camera.advancingPtsUs)
    }

    @Test fun earlyApplyJoinsOnceAndDoesNotBackdateTheReceipt() {
        val lane = lane()
        val timing = A4SwitchTiming(2_000_000)
        assertTrue(lane.accept(2_000_000, true))
        timing.pickerChoice(lane.choiceNs, 2_000_000, lane, true)
        assertTrue(lane.shouldPrepare(4_000_000_000, false))
        lane.arm(1, 4_000_000)
        lane.unclaimed()
        lane.arm(5, 7_000_000)
        assertFalse(lane.mayReveal(9_000_000))
        lane.installed(5, 10_000_000)
        assertFalse(lane.mayReveal(10_500_000))
        lane.observe(5)
        assertFalse(lane.mayReveal(10_800_000))
        lane.observe(6)
        assertTrue(lane.mayReveal(11_000_000))
        timing.pickerChoice(lane.choiceNs, 12_000_000, lane, true)
        val atApply = timing.snapshot().getJSONObject("pickerActivation")
        assertEquals("PREPARING", atApply.getString("predecodeAtApply"))
        assertTrue(atApply.isNull("installedBeforeApplyMs"))
        assertEquals(1.0, atApply.getDouble("choiceToApplyMs"), 0.0)
    }

    @Test fun cancellationOrPickerTimeoutNeverRevealsAnArmedSource() {
        val lane = lane()
        assertFalse(lane.shouldPrepare(3_000_000_000, false))
        lane.arm(70, 2_000_000)
        lane.abandon()
        assertFalse(lane.shouldPrepare(3_000_000, false))
        assertTrue(lane.shouldPrepare(3_000_000, true))
        lane.installed(80, 4_000_000)
        lane.observe(81)
        assertFalse(lane.accept(6_000_000, true))
        assertFalse(lane.mayReveal(7_000_000))
    }

    @Test fun freshOnlyStatsKeepFailuresAndChoiceDelaySeparateFromFastReadds() {
        fun add(fresh: Boolean, decoders: Int, elapsed: Int) = JSONObject()
            .put("operation", "ADD").put("observedVideoDecoders", decoders)
            .put("allRequestedFramesVerified", true).put("installedProjectionVerified", true)
            .put("verdict", "WITHIN_INTERNAL_LIMIT").put("eglMotionEvidence", "MATCHED_ATLAS_MOTION")
            .put("handlerToMovingLayoutSubmissionMs", elapsed).put("choiceToMovingLayoutSubmissionMs", 2000 + elapsed)
            .put("switchTiming", JSONObject().put("atIntent", JSONObject().put("incomingCount", 1)
                .put("incomingAlreadyInstalled", 1).put("requestedMissingFromAtlas", 0))
                .put("pickerActivation", JSONObject().put("freshOnboardAtChoice", fresh).put("predecodeAtApply", "ADVANCING")))
        val rows = JSONArray().put(add(true,1,37)).put(add(true,1,210)).put(add(false,1,7))
            .put(add(true,2,8)).put(add(true,1,3).put("failureReason","rejected"))
        val result = PlanA401.releaseTimingSummary(rows,5).getJSONObject("freshSingleOnboards")
        assertEquals(4, result.getInt("attempted"))
        assertEquals(2, result.getInt("verified"))
        assertEquals(1, result.getJSONObject("applyToMovingSubmission").getInt("within100Ms"))
        assertEquals(0, result.getJSONObject("choiceToMovingSubmission").getInt("within100Ms"))
    }
}
