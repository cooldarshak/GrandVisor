package app.grandvisor.tiled

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class RollingStartupWakeTest {
    @Test fun lateRetainedVideoCanSeekOnceOnlyInsideTheVerifiedBuffer() {
        val alignment = RollingStartupAlignment()
        var seeks = 0
        alignment.align(800L, buffered = true) { seeks++ }
        alignment.align(800L, buffered = false, retainedEdit = true) { seeks++ }
        assertEquals(0, seeks)
        alignment.align(800L, buffered = true, retainedEdit = true) { seeks++ }
        alignment.align(900L, buffered = true, retainedEdit = true) { seeks++ }
        assertEquals(1, seeks)
    }

    @Test fun optionalReplacementMustBeReadyAndCoverTheMovingProgrammeBeforeCommit() {
        fun eligible(ready: Boolean = true, decoders: Int = 1, programme: Long = 1_250L,
                     buffered: Long = 1_500L) =
            RollingStartupAlignment.readyToCommit(ready,decoders,1_000L,programme,buffered)
        assertTrue(eligible())
        assertFalse(eligible(ready = false))
        assertFalse(eligible(decoders = 0))
        assertFalse(eligible(decoders = 2))
        assertFalse(eligible(programme = 999L))
        assertFalse(eligible(programme = 1_301L))
        assertFalse(eligible(buffered = 1_250L))
    }

    @Test fun rollingRoleCannotCrossSourceProtectionOrRetirement() {
        for (clear in listOf(true,false)) {
            val source=ProtectedHevcLiveDashSource(clear)
            val id=source.codecFormatId
            assertTrue(source.canKeepVideoRole(id,clear))
            assertFalse(source.canKeepVideoRole(null,clear))
            assertFalse(source.canKeepVideoRole("previous",clear))
            assertFalse(source.canKeepVideoRole(id,!clear))
            source.release()
            assertFalse(source.canKeepVideoRole(id,clear))
        }
    }

    @Test fun rollingProducerCannotPublishIntoSuccessorWithTheSamePlayerAndProtection() {
        for (clear in listOf(true, false)) {
            val before = ProtectedHevcLiveDashSource(clear)
            val after = ProtectedHevcLiveDashSource(clear)
            val id = before.codecFormatId
            assertTrue(before.matchesRepresentation(id))
            assertFalse(after.matchesRepresentation(id))
            assertFalse(after.matchesRepresentation(null))
            before.release()
            assertFalse(before.matchesRepresentation(id))
            assertTrue(after.matchesRepresentation(after.codecFormatId))
            after.release()
        }
    }

    private class Owner {
        var state = Player.STATE_BUFFERING
        var listener: Player.Listener? = null
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getPlaybackState" -> state
                "addListener" -> { assertNull(listener); listener = args!![0] as Player.Listener; null }
                "removeListener" -> { assertSame(listener, args!![0]); listener = null; null }
                else -> error(method.name)
            }
        } as Player
    }

    @Test fun eitherReadyOrderAndAlreadyReadyStartOnceAfterCoverage() {
        for (order in 0..2) {
            val video = Owner()
            val audio = Owner()
            if (order != 0) video.state = Player.STATE_READY
            if (order != 1) audio.state = Player.STATE_READY
            var covered = order != 2
            var starts = 0
            lateinit var wake: RollingStartupWake
            wake = RollingStartupWake(video.player, audio.player, { covered }) {
                assertNull(video.listener)
                assertNull(audio.listener)
                starts++
                wake.checkReady()
            }
            wake.attach()
            assertEquals(0, starts)
            video.state = Player.STATE_READY
            audio.state = Player.STATE_READY
            covered = true
            wake.checkReady()
            wake.checkReady()
            wake.close()
            assertEquals(1, starts)
        }
    }

    @Test fun retiredAttemptCannotRestartEvenAfterLateReadiness() {
        val video = Owner()
        val audio = Owner()
        val wake = RollingStartupWake(video.player, audio.player, { true }) { fail() }
        wake.attach()
        wake.close()
        video.state = Player.STATE_READY
        audio.state = Player.STATE_READY
        wake.checkReady()
        assertNull(video.listener)
        assertNull(audio.listener)
    }

    @Test fun freshAudioCoverageAndVideoDeadlineAreIndependent() {
        val alignment = RollingStartupAlignment()
        assertEquals(80L, alignment.waitMs(1f, 80L, 120L))
        assertEquals(20L, alignment.waitMs(1f, 80L, 280L))
        assertEquals(30L, alignment.waitMs(2f, 80L, 120L))
        assertEquals(0L, alignment.waitMs(2f, 80L, 150L))
        assertEquals(0L, alignment.waitMs(1f, 80L, -1L))
        assertEquals(0L, alignment.waitMs(1f, 80L, Long.MAX_VALUE))
        assertEquals(0L, alignment.waitMs(1f, 0L, 120L))
    }

    @Test fun startupUsesOnlyVerifiedSpareAndOneBufferedForwardCorrection() {
        val alignment = RollingStartupAlignment()
        assertEquals(300L,alignment.waitMs(1f,600L))
        assertEquals(150L,alignment.waitMs(2f,600L))
        assertEquals(12L,alignment.waitMs(1f,12L))
        assertEquals(0L,alignment.waitMs(Float.NaN,600L))
        assertEquals(0L,alignment.waitMs(1f,0L))
        for (lag in listOf(-1L,0L,60L,301L)) alignment.align(lag,true) { fail() }
        alignment.align(150L,false) { fail() }
        var corrections = 0
        alignment.align(61L,true) { corrections++ }
        alignment.align(300L,true) { corrections++ }
        assertEquals(1,corrections)
    }

    @Test fun onlyOneBufferedCorrectionCanUseActualRemainingDrift() {
        fun afterSeek() = RollingStartupAlignment().also { it.align(210L,true) {} }
        assertEquals(0L,RollingStartupAlignment().correctionWaitMs(1f,500L,20L))
        val once=afterSeek()
        assertEquals(110L,once.correctionWaitMs(2f,500L,80L))
        assertEquals(0L,once.correctionWaitMs(1f,500L,0L))
        assertEquals(12L,afterSeek().correctionWaitMs(1f,12L,100L))
        assertEquals(0L,afterSeek().correctionWaitMs(Float.NaN,500L,0L))
        assertEquals(0L,afterSeek().correctionWaitMs(1f,0L,0L))
        for (lag in listOf(null,-1L,300L,Long.MAX_VALUE))
            assertEquals(0L,afterSeek().correctionWaitMs(1f,500L,lag))
    }

    @Test fun videoAlignmentCanReenterAndRebufferWithoutStartingTwice() {
        val video = Owner().apply { state = Player.STATE_READY }
        val audio = Owner().apply { state = Player.STATE_READY }
        val alignment = RollingStartupAlignment()
        var starts = 0
        lateinit var wake: RollingStartupWake
        wake = RollingStartupWake(video.player,audio.player,{
            alignment.align(125L,true) {
                wake.checkReady()
                video.state = Player.STATE_BUFFERING
            }
            true
        }) { starts++ }
        wake.attach()
        assertEquals(0,starts)
        video.state = Player.STATE_READY
        repeat(2) { wake.checkReady() }
        assertEquals(1,starts)
        assertNull(video.listener)
        assertNull(audio.listener)
    }
}
