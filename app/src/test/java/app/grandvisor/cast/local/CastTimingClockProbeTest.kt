package app.grandvisor.cast.local

import org.junit.Assert.*
import org.junit.Test

class CastTimingClockProbeTest {
    @Test fun rollingRecoveryUsesTheContainingSapAndRejectsClippedOrOverlappingWindows() {
        val a = app.grandvisor.tiled.ArchivePhaseWindow(1_000_000, 2_000_000, 50)
        val b = app.grandvisor.tiled.ArchivePhaseWindow(2_000_000, 3_000_000, 50)
        fun entry(offset: Long, ms: Long, windows: List<app.grandvisor.tiled.ArchivePhaseWindow> = listOf(a,b)) =
            app.grandvisor.tiled.rollingRecoveryEntry(windows, offset, ms)
        assertEquals(a, entry(1_000_000, 999))
        assertEquals(b, entry(1_000_000, 1_000))
        assertNull(entry(1_000_001, 100))
        assertNull(entry(1_000_000, 2_000))
        assertNull(entry(1_000_000, 100, listOf(a,a)))
        assertNull(entry(Long.MAX_VALUE, 100))
    }

    @Test fun nativeDashIndexUsesVerifiedPresentationCadenceAndOffset() {
        val samples = (0..2).map { i ->
            app.grandvisor.tiled.CmafBoxInspector.SampleTiming(9000L+i*3600, 9000L+i*3600, 3600L, 0L)
        }
        val builder = app.grandvisor.tiled.ProtectedHevcComposedDashPackageBuilder
        assertEquals(app.grandvisor.tiled.ArchivePhaseWindow(40_000,160_000,3),
            builder.indexedDashPhaseWindow(samples,90_000,5400))
        assertNull(builder.indexedDashPhaseWindow(samples.mapIndexed { i, sample ->
            if (i == 1) sample.copy(presentationTimeTicks = 12_601) else sample
        },90_000,5400))
        assertNull(builder.indexedDashPhaseWindow(samples,90_000,9001))
    }

    @Test fun indexedControllerRangeMustFitOneFrame() {
        val window = app.grandvisor.tiled.ArchivePhaseWindow(1_000_000, 2_000_000, 25)
        assertEquals(0, window.phaseFor(1_009_000, 1_031_000))
        assertNull(window.phaseFor(1_009_000, 1_040_000))
        assertNull(window.phaseFor(1_999_000, 2_000_000))
        assertNull(window.phaseFor(999_000, 1_002_000))
        assertEquals(0, window.submittedPhase(1_009_000, 1_031_000, 1_020_000))
        assertNull(window.submittedPhase(1_009_000, 1_031_000, 1_040_000))
        assertNull(window.submittedPhase(1_009_000, 1_031_000, 980_000))
    }

    @Test fun diagnosticSubmissionUsesFullRoundTripAndCannotCrossOwners() {
        var now = 1000L
        val clock = CastTimingClockProbe { now }
        val request = requireNotNull(clock.request("load", 3, captureSubmission = true))
        now += 20
        val reply = requireNotNull(CastTimingClockProbe.reply(request, "load", 3, 20_000, true, 1f))
            .put("submissionUs", 19_980_000).put("frameEpoch", 2)
        assertTrue(clock.accept(reply, "load", 3))
        now += 5
        val sample = requireNotNull(clock.submissionSample("load", 3))
        assertEquals(20_004L, sample.getLong("lowerPositionMs"))
        assertEquals(20_026L, sample.getLong("upperPositionMs"))
        assertEquals(19_980_000L, sample.getLong("submissionUs"))
        assertNull(clock.submissionSample("other", 3))
        assertNull(clock.submissionSample("load", 4))
        now += 246
        assertNull(clock.submissionSample("load", 3))
    }

    @Test fun actualReceiverPositionCorrectsA10SecondStaleSenderClock() {
        var now = 1000L
        val clock = CastTimingClockProbe { now }
        val request = requireNotNull(clock.request("load", 3))
        now += 100
        val reply = requireNotNull(CastTimingClockProbe.reply(request, "load", 3, 20000, true, 1f))
        assertTrue(clock.accept(reply, "load", 3))
        assertEquals(20050L, clock.position("load", 3, true, 1f, 100000))
        now += 200
        assertEquals(20250L, clock.position("load", 3, true, 1f, 100000))
    }

    @Test fun rejectsDelayedWrongLoadWrongEpochAndReplayedReplies() {
        var now = 500L
        val clock = CastTimingClockProbe { now }
        val request = requireNotNull(clock.request("a", 1))
        assertNull(clock.request("a", 1))
        assertNull(CastTimingClockProbe.reply(request, "b", 1, 100, true, 1f))
        assertNull(CastTimingClockProbe.reply(request, "a", 2, 100, true, 1f))
        val reply = requireNotNull(CastTimingClockProbe.reply(request, "a", 1, 100, true, 1f))
        assertFalse(clock.accept(reply, "a", 2))
        now += 501
        assertFalse(clock.accept(reply, "a", 1))
        assertNull(clock.position("a", 1, true, 1f, 0))
        val second = requireNotNull(clock.request("a", 1))
        assertFalse(clock.accept(reply, "a", 1))
        val fresh = requireNotNull(CastTimingClockProbe.reply(second, "a", 1, 10000, true, 1f))
        assertTrue(clock.accept(fresh, "a", 1))
        assertFalse(clock.accept(fresh, "a", 1))
        assertNull(clock.position("a", 2, true, 1f, 0))
        assertNull(clock.position("b", 1, true, 1f, 0))
    }

    @Test fun pauseSpeedSeekAndExpiryDoNotReuseWrongClock() {
        var now = 0L
        val clock = CastTimingClockProbe { now }
        val request = requireNotNull(clock.request("a", 2))
        now += 200
        assertTrue(clock.accept(requireNotNull(CastTimingClockProbe.reply(request, "a", 2, 1000, false, 1f)), "a", 2))
        now += 200
        assertEquals(1000L, clock.position("a", 2, false, 1f, 0))
        assertNull(clock.position("a", 2, true, 1f, 0))
        assertNull(clock.position("a", 2, false, 1.5f, 0))
        assertNull(clock.position("a", 3, false, 1f, 0))
        now += 1000
        assertNull(clock.position("a", 2, false, 1f, 0))
    }

    @Test fun boundedRequestFrequencyAndLegacyPeerFallback() {
        var now = 10L
        val clock = CastTimingClockProbe { now }
        assertNotNull(clock.request("a", 0))
        repeat(100) { now += 10; assertNull(clock.request("a", 0)) }
        assertNull(clock.position("a", 0, true, 1f, 10000))
        now++
        assertNotNull(clock.request("a", 0))
        assertNotNull(clock.request("a", 1))
        assertNotNull(clock.request("b", 0))
    }

    @Test fun fractionalAndStringIdentitiesCannotAdoptAReply() {
        var now=1000L
        val clock=CastTimingClockProbe { now }
        val request=requireNotNull(clock.request("a", 2L))
        val seq=request.getLong("probeSequence")
        assertNull(CastTimingClockProbe.reply(org.json.JSONObject(request.toString()).put("clockEpoch",2.5),
            "a",2,100,true,1f))
        val reply=requireNotNull(CastTimingClockProbe.reply(request,"a",2,100,true,1f))
        assertFalse(clock.accept(org.json.JSONObject(reply.toString()).put("probeSequence",seq.toString()),"a",2))
        assertFalse(clock.accept(org.json.JSONObject(reply.toString()).put("clockEpoch",2.1),"a",2))
        now+=100
        assertTrue(clock.accept(reply,"a",2))
        assertNull(clock.position("a",2,true,Float.NaN,1000))
    }

    @Test fun malformedMatchingSampleAndClockRollbackInvalidateOldProjection() {
        var now=1000L
        val clock=CastTimingClockProbe { now }
        val first=requireNotNull(clock.request("a",1))
        now+=50
        assertTrue(clock.accept(requireNotNull(CastTimingClockProbe.reply(first,"a",1,1000,true,1f)),"a",1))
        now+=450
        val second=requireNotNull(clock.request("a",1))
        val reply=requireNotNull(CastTimingClockProbe.reply(second,"a",1,1500,true,1f))
        assertFalse(clock.accept(reply.put("positionMs",1500.9),"a",1))
        assertNull(clock.position("a",1,true,1f,0))
        now=500L
        val third=requireNotNull(clock.request("a",1))
        assertTrue(third.getLong("probeSequence")>second.getLong("probeSequence"))
        assertNull(clock.position("a",1,true,1f,0))
    }

    @Test fun framedJitterCoverageSeparatesMissingAndReplayedSamplesFromMeasuredError() {
        var now = 1000L
        val sender = CastTimingClockProbe { now }
        val receiver = ReceiverClockProbeGate()
        val transport = Any()
        fun wire(body: org.json.JSONObject): org.json.JSONObject {
            val out = java.io.ByteArrayOutputStream()
            FcastProtocol.write(out, FcastProtocol.Packet(FcastProtocol.TIMING, body))
            val packet = requireNotNull(FcastProtocol.read(java.io.ByteArrayInputStream(out.toByteArray())))
            assertEquals(FcastProtocol.TIMING, packet.opcode)
            return requireNotNull(packet.body)
        }
        val errors = mutableListOf<Long>()
        var missing = 0
        var duplicates = 0
        repeat(120) { n ->
            now += 1600L
            val epoch = (n / 40).toLong()
            val speed = if (n < 40) 1f else 1.5f
            val running = n !in 80..99
            val base = 20000L + n * 1000L
            val outward = 25L + (n * 13L) % 110L
            val inward = 30L + (n * 29L) % 145L
            val request = wire(requireNotNull(sender.request("fixture", epoch)))
            now += outward
            val reported = base + if (running) (outward * speed).toLong() else 0L
            val reply = wire(requireNotNull(receiver.reply(transport, request, "fixture", epoch, reported, running, speed)))
            assertNull(receiver.reply(transport, request, "fixture", epoch, reported, running, speed))
            if (n % 10 == 0) {
                now += 1200
                assertNull(sender.position("fixture", epoch, running, speed, 0))
                missing++
            } else {
                now += inward
                assertTrue(sender.accept(reply, "fixture", epoch))
                val actual = reported + if (running) (inward * speed).toLong() else 0L
                val projected = requireNotNull(sender.position("fixture", epoch, running, speed, 0))
                errors += kotlin.math.abs(projected - actual)
                val start = app.grandvisor.cast.CastMapCoverage.sampleWindowStart(projected, running, speed)
                val window = app.grandvisor.cast.CastMapCoverage.coverage(start, actual, app.grandvisor.cast.CastTimingProtocol.MAX_PREDICTION_STEPS)
                assertFalse(window.expired)
                assertFalse(window.startsAhead)
                assertFalse(sender.accept(reply, "fixture", epoch))
                duplicates++
            }
        }
        assertEquals(12, missing)
        assertEquals(108, duplicates)
        assertEquals(108, errors.size)
        val p95 = errors.sorted()[kotlin.math.ceil(errors.size * .95).toInt() - 1]
        assertTrue("Synthetic transport p95 clock error = $p95 ms", p95 <= 300)
    }

}
