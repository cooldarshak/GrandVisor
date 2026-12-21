package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class CodecOutputOwnershipTest {
    @Test fun postedFramesFromReplacedListenersCannotReachTheNewTimeline() {
        val owner = CodecOutputOwnership()
        val first = owner.replaceFrameListener()
        assertTrue(owner.acceptsFrameListener(first))
        val next = owner.replaceFrameListener()
        assertFalse(owner.acceptsFrameListener(first))
        assertTrue(owner.acceptsFrameListener(next))
        assertTrue(owner.acceptsBufferCallback())
        owner.beginRelease()
        assertFalse(owner.acceptsFrameListener(next))
        assertFalse(owner.acceptsBufferCallback())
        assertEquals(2, owner.rejectedFrameCallbacks)
        assertEquals(1, owner.retiredFrameCallbacks)
        assertEquals(1, owner.retiredBufferCallbacks)
        assertFalse(CodecOutputOwnership().acceptsFrameListener(next))
        assertEquals(0, owner.violations)
    }

    @Test fun tracksIndicesAcrossFlushButNeverReturnsAnUnownedLease() {
        val leases = CodecOutputOwnership()
        leases.acquired(-1)
        leases.acquired(-2)
        assertEquals(0, leases.outstanding)
        leases.acquired(16)
        leases.acquired(95)
        assertTrue(leases.returnOnce(16))
        assertFalse(leases.returnOnce(16))
        leases.flushed()
        assertFalse(leases.returnOnce(95))
        leases.acquired(95)
        assertTrue(leases.returnOnce(95))
        assertEquals(1, leases.flushes)
        assertEquals(2, leases.violations)
    }

    @Test fun retiringAacOrVideoOwnerFencesAllCallbacksBeforeCodecRelease() {
        val old = CodecOutputOwnership()
        old.acquired(0)
        assertTrue(old.beginRelease())
        assertFalse(old.acceptsCallbacks)
        assertFalse(old.beginRelease())
        val replacement = CodecOutputOwnership()
        replacement.acquired(0)
        assertFalse(old.returnOnce(0))
        assertEquals(1, old.outstanding) // reclaimed by MediaCodec itself
        assertTrue(replacement.acceptsCallbacks)
        assertTrue(replacement.returnOnce(0))
        assertEquals(0, replacement.violations)
    }

    @Test fun observedBuild27ScheduleReversalKeepsExactMetadataAndMonotonicReleaseAcrossEdits() {
        val clock = AtlasReleaseClock()
        val first = 1_000_000_000L
        assertEquals(first, clock.previewMetadata(0, first, true))
        assertEquals(first, clock.submitMetadata(0, first))
        val second = first - 23_834_514L
        val expected = first + 1L
        assertEquals(expected, clock.previewMetadata(20_000, second, true))
        assertEquals(expected, clock.submitMetadata(20_000, second))
        assertEquals(1L, clock.corrected)
        assertEquals(0L, clock.epoch)
        clock.reset()
        assertEquals(1L, clock.epoch)
        assertEquals(second, clock.previewMetadata(0, second, true))
        assertEquals(second, clock.submitMetadata(0, second))
    }

    @Test fun neverChangesUnownedOrSkippedFramesOrHoldsAStaleTimeline() {
        val clock = AtlasReleaseClock()
        clock.previewMetadata(10, 200_000_000, true)
        clock.submitMetadata(10, 200_000_000)
        assertEquals(190_000_000L, clock.previewMetadata(11, 190_000_000, false))
        assertEquals(190_000_000L, clock.submitMetadata(11, 190_000_000))
        clock.previewMetadata(12, 400_000_000, true) // thinned before output
        assertEquals(220_000_000L, clock.previewMetadata(13, 220_000_000, true))
        assertEquals(220_000_000L, clock.submitMetadata(13, 220_000_000))
        assertEquals(10L, clock.previewMetadata(14, 10, true))
        assertEquals(10L, clock.submitMetadata(14, 10))
        assertEquals(1L, clock.discontinuities)
    }

    @Test fun seekIsSeparateFromWithinEditTimestampRegressionAcrossReportingWindows() {
        val pacing = SceneFramePacing()
        pacing.onTextureLatched(1, surfaceTimestampNs = 300, timestampEpoch = 1)
        pacing.snapshotAndReset()
        pacing.onTextureLatched(2, surfaceTimestampNs = 120, timestampEpoch = 2)
        pacing.onTextureLatched(3, surfaceTimestampNs = 100, timestampEpoch = 2)
        val sample = pacing.snapshotAndReset()
        assertEquals(1L, sample.crossEpochBacksteps)
        assertEquals(1L, sample.timestampEpochTransitions)
        assertEquals(1L, sample.surfaceTimestampRegressions)
        assertEquals(20L, sample.maxTimestampBackstepNs)
    }

    @Test fun terminalVideoReturnsOnlyOutstandingUnflushedLeasesOnceAfterClosingAdmission() {
        val state = CodecOutputOwnership()
        val returned = mutableListOf<Int>()
        state.acquired(7)
        state.flushed()
        state.acquired(0)
        state.acquired(80)
        state.acquired(1)
        assertTrue(state.returnOnce(1))
        assertEquals(3,state.peakOutstanding)
        assertEquals(0,state.discardTerminalOutputs(true) { fail() })
        assertTrue(state.beginRelease())
        assertEquals(2,state.discardTerminalOutputs(true) {
            assertFalse(state.acceptsCallbacks)
            returned.add(it)
        })
        assertEquals(listOf(0,80),returned)
        assertEquals(0,state.outstanding)
        assertEquals(0,state.discardTerminalOutputs(true) { fail() })
    }

    @Test fun failedDiscardDuplicateAcquisitionAndNonTerminalReleaseNeverRetryAnIndex() {
        for (case in 0..3) {
            val state = CodecOutputOwnership()
            state.acquired(2)
            if (case == 1) state.acquired(2)
            if (case == 3) state.invalidateOutput()
            state.beginRelease()
            var calls = 0
            val failure = runCatching {
                state.discardTerminalOutputs(case != 2) { calls++; error("codec stopped") }
            }.exceptionOrNull()
            assertEquals(if (case == 0) 1 else 0,calls)
            assertEquals(case == 0,failure is IllegalStateException)
            assertEquals(1,state.outstanding)
            assertEquals(0,state.discardTerminalOutputs(true) { fail() })
        }
    }
}
