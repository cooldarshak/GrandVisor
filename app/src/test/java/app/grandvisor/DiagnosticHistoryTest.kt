package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticHistoryTest {
    @Test
    fun summarizesOneSurfaceWithoutDroppingOtherErrors() {
        val history = DiagnosticHistory()
        val first = "11-18 E BufferQueueProducer: [surface A] dequeueBuffer: waitForFreeSlotThenRelock: timeout count=20"
        val repeat = first.replace("count=20", "count=21")
        val second = first.replace("surface A", "surface B")
        assertEquals(first, history.accept(first))
        assertNull(history.accept(repeat))
        assertEquals(second, history.accept(second))
        assertEquals("E BufferQueueProducer: abandoned", history.accept("E BufferQueueProducer: abandoned"))
        assertEquals(listOf("BUFFER_QUEUE_TIMEOUT repeats=1 last=$repeat"), history.drain())
        assertEquals(repeat, history.accept(repeat))
    }

    @Test
    fun retainsRepresentativeAndroid16FrameRateWarningAndCountsEveryRepeat() {
        val history = DiagnosticHistory()
        val line = "11-23 I View    : setRequestedFrameRate frameRate=NaN, caller=androidx.compose.ui.platform.Api35Impl.setRequestedFrameRate"
        val next = line.replace("11-23", "11-24")
        val protected = "I GrandVisorSingleDecoder: PROTECTED_CMAF_SEGMENT feeds=6"
        assertEquals(line, history.accept(line))
        assertNull(history.accept(next))
        assertNull(history.accept(next))
        assertEquals(protected, history.accept(protected))
        assertEquals(listOf("PLATFORM_FRAME_RATE_NAN repeats=2 last=$next"), history.drain())
        assertEquals(line, history.accept(line))
        history.clear()
        assertEquals(line, history.accept(line))
        assertEquals(emptyList<String>(), history.drain())
    }

    @Test
    fun carriesGraphicsLifetimeAndCastRoleAcrossRotation() {
        val history = DiagnosticHistory()
        val graphics = "I PitwallGraphics: GRAPHICS_OWNER_EVENT owner=7 event=CREATE"
        val cast = "I PitwallCast: CAST_SENDER_MODE mode=BAKED_PRODUCER"
        history.retain(graphics)
        history.retain(cast)
        assertEquals(listOf(graphics, cast), history.context())
    }

    @Test
    fun carriesTheReplayStartAcrossLogRotation() {
        val history = DiagnosticHistory()
        val start = "I GrandVisorTiming: Starting timing load for content=42 trace=100"
        history.retain(start)
        repeat(130) { history.retain("I GrandVisorTiming: stage $it trace=100") }
        assertEquals(start, history.context().first())
        assertTrue(history.context().last().contains("stage 129"))
        assertEquals(97, history.context().size)
    }
    @Test fun zeroWaitAndTimedDequeuesRemainSeparateForSameProducer() {
        val h=DiagnosticHistory()
        val poll="12-05 E BufferQueueProducer: [SurfaceView](id:1,api:3) dequeueBuffer: waitForFreeSlotThenRelock: timeout. dequeuedCount: 20, acquiredCount: 4, mDequeueTimeout: 0"
        val timed=poll.replace("mDequeueTimeout: 0","mDequeueTimeout: 1000000")
        assertEquals(poll,h.accept(poll))
        assertNull(h.accept(poll))
        assertEquals(timed,h.accept(timed))
        assertNull(h.accept(timed))
        assertNull(h.accept(timed))
        assertEquals(listOf(
            "BUFFER_QUEUE_TIMEOUT repeats=1 kind=NONBLOCKING_REFUSAL physicalPresentation=NOT_MEASURED last=$poll",
            "BUFFER_QUEUE_TIMEOUT repeats=2 kind=TIMED_DEQUEUE physicalPresentation=NOT_MEASURED last=$timed"
        ),h.drain())
    }
    @Test fun bufferQueueTotalsCountBeforeSummarizationAndResetWithCapture() {
        val history=DiagnosticHistory()
        val poll="E BufferQueueProducer: [surface] dequeueBuffer: waitForFreeSlotThenRelock: timeout mDequeueTimeout: 0"
        history.accept(poll);history.accept(poll);history.accept(poll.replace("Timeout: 0","Timeout: 1000"))
        org.junit.Assert.assertArrayEquals(longArrayOf(2,1,0),history.bufferQueueTotals())
        history.drain()
        org.junit.Assert.assertArrayEquals(longArrayOf(2,1,0),history.bufferQueueTotals())
        history.clear()
        org.junit.Assert.assertArrayEquals(longArrayOf(0,0,0),history.bufferQueueTotals())
    }

    @Test fun countsOnlyDeadCodecHandlersWithoutDiscardingEvidence() {
        val history=DiagnosticHistory()
        val warning="LegacyMessageQueue: java.lang.IllegalStateException: Handler (android.media.MediaCodec\$EventHandler) {1d87667} sending message to a Handler on a dead thread"
        assertEquals(warning,history.accept(warning))
        history.accept(warning.replace("MediaCodec","Other"))
        history.accept(warning.substringBefore("sending message"))
        assertEquals(1L,history.deadCodecMessageCount())
    }

    @Test fun rawQueueCountsStaySeparateFromApplicationLeasesAndFollowTerminalWindow() {
        val h = DiagnosticHistory()
        val poll = "E BufferQueueProducer: [SurfaceTexture] dequeueBuffer: waitForFreeSlotThenRelock: timeout. " +
            "dequeuedCount: 21, acquiredCount: 1, mDequeueTimeout: 0"
        h.accept("I PitwallPlayback: CODEC_OWNER_STARTED generation=2 role=video codec=c2 surfaceId=42")
        assertEquals(poll,h.accept(poll))
        assertNull(h.accept(poll))
        val pressured = poll.replace("acquiredCount: 1","acquiredCount: 2")
        assertEquals(pressured,h.accept(pressured))
        val records = h.drain()
        assertEquals(2,records.size)
        assertTrue(records.first().endsWith("last=$poll"))
        assertTrue("activePollOverlap=3 terminalPollOverlap=0" in records.last())
        h.accept("I PitwallPlayback: SCENE_TERMINAL_BEGIN surfaceId=42 playerId=11 mode=DIRECT")
        h.accept("I PitwallPlayback: CODEC_OWNER_RETIRED generation=2 role=video surfaceId=42")
        h.accept(poll)
        val warning = "W BufferQueueProducer: [MediaCodec.release] detachBuffer: slot 13 is not owned (state = FREE)"
        assertEquals(warning,h.accept(warning))
        h.accept("I PitwallPlayback: SCENE_TERMINAL_RELEASE surfaceId=42")
        val summary = h.drain().single()
        assertTrue("activeVideoGeneration=2" in summary)
        assertTrue("activePollOverlap=0 terminalPollOverlap=1" in summary)
        assertTrue("terminalOverlap=1 playbackOverlap=0" in summary)
        assertTrue("releasePlaceholder=1 nativeFree=1" in summary)
        assertTrue("clientInvalidReturns=0" in summary)
        h.accept(warning)
        assertTrue("unclassified=1" in h.drain().single())
    }

    @Test fun queueOverlapUsesMatchingSceneIntervalsAndKeepsNativeStaleSeparateFromReturns() {
        val history = DiagnosticHistory()
        val started = "I PitwallPlayback: CODEC_OWNER_STARTED generation=4 role=video codec=c2 surfaceId=42"
        val scene = "I GrandVisorSingleDecoder: SINGLE_DECODER_SCENE decoderInputSurfaceId=42 cadenceWindowNs=5000000000 " +
            "pacingPresented=237 displayGaps45ms=1 callbackGaps45ms=0 latchContentionDraws=3 timestampEpochTransitions=0"
        val poll = "E BufferQueueProducer: [SurfaceTexture] dequeueBuffer: waitForFreeSlotThenRelock: timeout. " +
            "dequeuedCount: 21, acquiredCount: 2, mDequeueTimeout: 0"
        history.accept(started)
        history.accept(poll) // No first observation yet.
        history.accept(scene)
        assertTrue(history.drain().none { it.startsWith("SCENE_QUEUE_WINDOW ") })
        repeat(3) { history.accept(poll) }
        history.drain() // log compression interval is shorter than the scene interval
        history.accept(poll.replace("acquiredCount: 2","acquiredCount: 1"))
        history.accept(poll.replace("Timeout: 0","Timeout: 1000"))
        history.accept(scene)
        val summary = history.drain().single { it.startsWith("SCENE_QUEUE_WINDOW ") }
        assertTrue("generation=4 inputSurfaceId=42" in summary)
        assertTrue("polls=4 multiAcquired=3 peakDequeued=21" in summary)
        assertTrue("submitted=237 callbackGaps=0 displayGaps=1 latchContention=3" in summary)
        history.accept(scene.replace("Id=42","Id=44"))
        history.accept(poll)
        history.accept(scene)
        assertTrue(history.drain().none { it.startsWith("SCENE_QUEUE_WINDOW ") })
        history.accept("I PitwallPlayback: SCENE_TERMINAL_BEGIN surfaceId=42")
        val stale = "W Codec2-OutputBufferQueue: receiving stale buffer: generation 27615234 , diff 1 : slot 13"
        assertEquals(stale,history.accept(stale))
        val terminal = history.drain().single()
        assertTrue("nativeStale=1 terminalStale=1 clientInvalidReturns=0" in terminal)
        history.clear()
        history.accept(scene)
        assertTrue(history.drain().isEmpty())
    }
}
