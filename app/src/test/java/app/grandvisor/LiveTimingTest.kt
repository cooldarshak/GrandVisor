package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64
import java.util.zip.Deflater
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Feeds the archive parser data shaped like F1's files (per FastF1's parser): jsonStream lines are
 * "HH:MM:SS.mmm" + payload, and Position.z payloads are quoted base64 raw-deflate JSON with
 * 7-digit fractional timestamps.
 */
class LiveTimingTest {
    @Test fun malformedControlSiblingAndOffsetCannotHideRedFlagInterval() {
        val archive = LiveTimingArchive("fixture","fixture")
        val stream = """00:00:01.000{"Messages":[{"Utc":"2026-01-01T01:01:00+01:00","Flag":"GREEN"},null,42,{"Utc":"2026-01-01T00:00:00","Flag":"RED"}]}"""
        val start = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        assertEquals(listOf(start to start + 60000L), archive.parseRedFlags(stream, 0L))
        assertEquals(start, timingInstantMs("2025-12-31T21:00:00-03:00"))
    }

    @Test fun malformedPositionCellsDoNotCreateEmptyTracksOrHideValidSiblings() {
        val tracks = mutableMapOf<String,TrackBuilder>()
        LiveTimingArchive("fixture","fixture").addPositions(org.json.JSONObject("""
            {"Position":[null,{"Timestamp":"2026-01-01T00:00:00Z","Entries":{
                "1":null,"2":{"X":1},"3":{"X":1,"Y":2}}}]}
        """),tracks)
        assertEquals(setOf("3"), tracks.keys)
        val archive = LiveTimingArchive("fixture","fixture")
        val geometry = TrackGeometry(floatArrayOf(0f,0f,0f,100f,100f,100f,100f,0f))
        val corrupt = DriverTrack(longArrayOf(Long.MIN_VALUE,Long.MAX_VALUE), FloatArray(2), FloatArray(2),2)
        assertNull(archive.findGrid(geometry,(1..20).associate { it.toString() to corrupt },null))
    }

    @Test fun optionalSubscriptionFailureAndReactivationRejectStaleReplies() {
        val state = LiveOptionalSubscription()
        val first = requireNotNull(state.begin(0))
        assertNull(state.begin(1))
        assertTrue(state.reply(first,false,2))
        assertNull(state.begin(15001))
        val next = requireNotNull(state.begin(15002))
        state.withdraw()
        val current = requireNotNull(state.begin(15003))
        assertTrue(!state.reply(next, true, 15004))
        assertTrue(state.reply(current, true, 15005))
        assertNull(state.begin(100000))
    }

    @Test fun socketAndJournalRaceDoesNotDuplicateOrSkipLiveUpdates() {
        val received = mutableListOf<Long>()
        val cursor = LiveDeliveryCursor()
        cursor.begin(3)
        for (sequence in listOf(5L,4L,5L,6L,6L,3L,7L)) cursor.deliver(sequence) { received += sequence }
        assertEquals(listOf(4L,5L,6L,7L),received)
    }

    @Test fun speedObserverFailureDoesNotRefetchSuccessfulRequest() = kotlinx.coroutines.runBlocking {
        val coordinator = TimingWorkCoordinator()
        coordinator.begin(1L)
        var reads = 0
        val error = kotlinx.coroutines.CompletableDeferred<Exception>()
        coordinator.loadSpeeds(this,"race", {
            reads++
            mapOf("1" to SpeedBuilder().apply { add(100L,150,3) }.build())
        }, { throw IllegalArgumentException("observer") }, { error.complete(it) })
        assertTrue(kotlinx.coroutines.withTimeout(2000L) { error.await() } is IllegalArgumentException)
        assertEquals(1, reads)
        coordinator.close()
    }
    @Test fun timingIndexDoesNotPublishAReplayFromAnAmbiguousSessionKey() {
        val archive = LiveTimingArchive("fixture","fixture")
        val index = org.json.JSONObject("""{"Meetings":[
            {"Key":1,"Circuit":{"Key":77},"Sessions":[{"Key":42,"Path":"2026/RaceA/","Name":"Race","Type":"Race",
            "StartDate":"2026-07-10T14:00:00","GmtOffset":"00:00:00"}]},
            {"Key":2,"Circuit":{"Key":88},"Sessions":[{"Key":42,"Path":"2026/RaceB/","Name":"Race","Type":"Race",
            "StartDate":"2026-07-10T14:00:00","GmtOffset":"00:00:00"}]}]}""")
        assertNull(archive.exactArchiveSession(42,index))
        val ref = SessionRef(year=2026,meetingKey=null,sessionKey=42,circuitKey=77,meetingName="",title="Race",
            sessionStartUtcMs=Instant.parse("2026-07-10T14:00:00Z").toEpochMilli())
        assertEquals("2026/RaceA/" to "Race",archive.findSession(ref,null,index,probeUnlisted=false))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            archive.findSession(ref.copy(circuitKey=null),null,index,probeUnlisted=false)
        }
    }

    @Test fun malformedPositionsDoNotPoisonNativeOrReferenceTrack() {
        for (native in listOf(false,true)) {
            val builder=TrackBuilder(native)
            builder.add(1L,1f,2f)
            builder.add(2L,Float.NaN,3f)
            builder.add(3L,4f,Float.POSITIVE_INFINITY)
            builder.add(4L,5f,6f)
            assertEquals(2,builder.size)
            assertEquals(4L,builder.build().endMs)
        }
    }

    @Test fun outlineScanCooperatesWithCancellation() {
        val track = TrackBuilder()
        repeat(4096) { track.add(it.toLong(), it.toFloat(), 0f) }
        var checks = 0
        val cancelled = java.util.concurrent.CancellationException("retired")
        try {
            track.loopFrom(0) { checks++; throw cancelled }
            org.junit.Assert.fail("Expected cancellation")
        } catch (actual: java.util.concurrent.CancellationException) {
            org.junit.Assert.assertSame(cancelled, actual)
        }
        org.junit.Assert.assertEquals(1, checks)
    }
    @Test fun publishedMapFitSharesExactDrawAndInputTransformButHonoursRotation() {
        val outline = floatArrayOf(-20f, 2f, 45f, 63f, 172f, 40f, 110f, -65f)
        for (turn in listOf(0f, 38.7f, -41f, 0f)) {
            val cached = MapFit.published(outline, 823f, 317f, 26f, turn)!!
            org.junit.Assert.assertSame(cached, MapFit.published(outline, 823f, 317f, 26f, turn))
            val reference = MapFit.of(outline, 823f, 317f, 26f, turn)!!
            for (i in outline.indices step 2)
                assertEquals(reference.map(outline[i], outline[i + 1]), cached.map(outline[i], outline[i + 1]))
        }
    }

    @Test fun flagCacheChangesAtEveryEffectiveBoundaryIncludingAnnouncementExpiryAndSeek() {
        val restart = Resumption(10, 9_000_000, "Restart")
        val flags = TrackFlags(listOf(SectorFlag(11, 1, 2), SectorFlag(14, 0, 0)),
            listOf(10L to 4, 20L to 1), listOf(12L), listOf(restart), listOf(15L to 18L))
        val frame = flags.at(12)
        org.junit.Assert.assertSame(frame, flags.at(13))
        assertEquals(TrackCondition.SAFETY_CAR_ENDING, frame.track)
        assertEquals(2, frame.yellow[1])
        assertEquals(emptyMap<Int,Int>(), flags.at(14).yellow)
        assertEquals(TrackCondition.RED, flags.at(15).track)
        assertEquals(TrackCondition.SAFETY_CAR_ENDING, flags.at(18).track)
        assertEquals(TrackCondition.CLEAR, flags.at(20).track)
        assertEquals(restart, flags.at(3_600_009).resumption)
        assertNull(flags.at(3_600_010).resumption)
        assertEquals(TrackCondition.SAFETY_CAR, flags.at(10).track)
    }

    @Test fun boundedLiveFrameInboxFailsInsteadOfDroppingDeltas() {
        val inbox = LiveFrameInbox(2, 8)
        assertTrue(inbox.offer("abcd"))
        assertTrue(inbox.offer("efgh"))
        assertEquals(false, inbox.offer("i"))
        assertEquals("abcd", inbox.frames.tryReceive().getOrNull())
        inbox.consumed("abcd")
        assertEquals("efgh", inbox.frames.tryReceive().getOrNull())
        inbox.consumed("efgh")
        assertTrue(inbox.frames.tryReceive().exceptionOrNull() is java.io.IOException)
        assertEquals(false, inbox.offer("j"))
        inbox.cancel()
    }
    @Test fun liveFrameQueueReleasesBudgetWhenConsumedAndBoundsCount() {
        val inbox = LiveFrameInbox(1, 4)
        assertTrue(inbox.offer("abcd"))
        assertEquals("abcd", inbox.frames.tryReceive().getOrNull())
        inbox.consumed("abcd")
        assertTrue(inbox.offer("a"))
        assertEquals(false, inbox.offer("b"))
        inbox.cancel()
    }
    @Test fun liveFrameQueueCountsAFrameUntilItsConsumerFinishes() {
        val countBound = LiveFrameInbox(1, 20)
        assertTrue(countBound.offer("in-flight"))
        val frame = requireNotNull(countBound.frames.tryReceive().getOrNull())
        assertEquals(false, countBound.offer("x"))
        countBound.consumed(frame)
        assertEquals(false, countBound.offer("x")) // Overflow closes the queue; reconnect is required.
        countBound.cancel()

        val byteBound = LiveFrameInbox(3, 8)
        assertTrue(byteBound.offer("abcdef"))
        val first = requireNotNull(byteBound.frames.tryReceive().getOrNull())
        assertTrue(byteBound.offer("gh"))
        assertEquals(false, byteBound.offer("i"))
        byteBound.consumed(first)
        byteBound.cancel()

        val released = LiveFrameInbox(1, 8)
        assertTrue(released.offer("first"))
        val completed = requireNotNull(released.frames.tryReceive().getOrNull())
        released.consumed(completed)
        assertTrue(released.offer("next"))
        released.cancel()
    }
    private val archive = LiveTimingArchive("token", "test")
    private val t0 = Instant.parse("2026-10-24T20:00:00Z").toEpochMilli()

    @Test
    fun cachedSeasonIndexNeedsTheExactPublishedSession() {
        val index = org.json.JSONObject(
            """{"Meetings":[{"Sessions":[{"Key":42,"Type":"Race","Path":"2026/Race/"},{"Key":43,"Type":"Practice"}]}]}"""
        )
        assertEquals("2026/Race/" to "Race", archive.exactArchiveSession(42, index))
        assertNull(archive.exactArchiveSession(43, index))
        assertNull(archive.exactArchiveSession(44, index))
    }

    @Test
    fun positionPreviewFollowsACorrectedArchiveClock() {
        val window = ReplayPositionWindow(4_781_048L)
        assertEquals(4_901_048L, window.lastMs)
        assertEquals(false, window.retarget(4_782_000L))
        assertTrue(window.retarget(7_644_032L))
        assertEquals(7_554_032L, window.firstMs)
        assertEquals(7_764_032L, window.lastMs)
        assertTrue(window.retarget(5_000L))
        assertEquals(0L, window.firstMs)
    }

    @Test
    fun leavingThePitsWithoutPitOutStillCountsAsOut() {
        val stream = listOf(
            "00:00:01.000{\"Lines\":{\"4\":{\"InPit\":true,\"NumberOfLaps\":0}}}",
            "00:05:00.000{\"Lines\":{\"4\":{\"InPit\":false}}}",
        ).joinToString("\n")
        val states = archive.parseStates(stream, t0).states.getValue("4")
        assertEquals(LapState.PIT, states.at(t0 + 60_000))
        assertEquals(LapState.OUT_LAP, states.at(t0 + 400_000))
    }

    private fun stamp(offsetMs: Long): String {
        val s = offsetMs / 1000
        return "%02d:%02d:%02d.%03d".format(s / 3600, s / 60 % 60, s % 60, offsetMs % 1000)
    }

    private fun deflate(text: String): String {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(text.toByteArray())
        deflater.finish()
        val buffer = ByteArray(64 * 1024)
        val n = deflater.deflate(buffer)
        deflater.end()
        return Base64.getEncoder().encodeToString(buffer.copyOf(n))
    }

    /** Car [number] lapping a circle of radius 10000 (1 km) every [lapMs], sampled every 220 ms. */
    private fun circle(number: String, lapMs: Long, atMs: Long): String {
        val a = 2 * PI * (atMs % lapMs) / lapMs
        val x = 10_000 * cos(a)
        val y = 10_000 * sin(a)
        return "\"$number\":{\"Status\":\"OnTrack\",\"X\":${x.toInt()},\"Y\":${y.toInt()},\"Z\":0}"
    }

    private fun positionStream(): String {
        val lines = StringBuilder()
        var at = 0L
        while (at < 400_000) {
            // Two samples per line, like the real feed batches them.
            val samples = listOf(at, at + 220).joinToString(",") { ms ->
                val ts = Instant.ofEpochMilli(t0 + ms).toString().replace("Z", "0000Z").let {
                    if (it.contains('.')) it else it.replace("0000Z", ".0000000Z")
                }
                val garage = "\"99\":{\"Status\":\"OffTrack\",\"X\":5,\"Y\":5,\"Z\":0}"
                "{\"Timestamp\":\"$ts\",\"Entries\":{${circle("44", 80_000, ms)},${circle("1", 90_000, ms)},$garage}}"
            }
            lines.append(stamp(at)).append('"').append(deflate("{\"Position\":[$samples]}")).append("\"\r\n")
            at += 440
        }
        return lines.toString()
    }

    @Test
    fun positionsDecodeAndInterpolate() {
        val tracks = archive.parsePositions(positionStream())
        assertEquals(setOf("44", "1"), tracks.keys) // OffTrack car 99 is dropped

        val track = tracks.getValue("44").build()
        val p = assertNotNullAndGet(track.at(t0 + 20_000)) // a quarter lap in: (0, 10000)
        assertTrue("x was ${p.first}", kotlin.math.abs(p.first) < 300)
        assertTrue("y was ${p.second}", kotlin.math.abs(p.second - 10_000) < 300)
        assertNull(track.at(t0 - 1_000))
    }

    @Test
    fun outlineIsOneClosedLapOfTheFastestCar() {
        val tracks = archive.parsePositions(positionStream())
        val outline = archive.traceOutline(tracks.values.toList())
        val points = outline.size / 2
        // Car 44 laps in 80 s at 220 ms per sample: about 364 points.
        assertTrue("points: $points", points in 340..380)
        val gap = hypot(outline[0] - outline[outline.size - 2], outline[1] - outline[outline.size - 1])
        assertTrue("loop gap $gap", gap < 300)
    }

    @Test
    fun blankPositionTopicAndMalformedRowsAreNotVerifiedEmptyData() {
        val blank = archive.parsePositionsDetailed("\uFEFF\n  \n")
        assertEquals(0, blank.inputRecords)
        assertEquals(false, blank.verifiedEmpty)
        val malformed = archive.parsePositionsDetailed("not-a-record\n00:00:00.000\"not-base64!\"\n")
        assertEquals(2, malformed.inputRecords)
        assertEquals(2, malformed.malformedRecords)
        assertEquals(false, malformed.verifiedEmpty)
        val emptyPositions = stamp(0) + "\"" + deflate("""{"Position":[]}""") + "\""
        assertTrue(archive.parsePositionsDetailed(emptyPositions).verifiedEmpty)
        assertEquals(false, archive.parsePositionsDetailed(emptyPositions + "\nbad-row").verifiedEmpty)
    }

    @Test
    fun positionParserReportsMalformedRecordsWithoutDiscardingValidCars() {
        val report = archive.parsePositionsDetailed(positionStream() + "00:00:00.000\"not-base64!\"\n")

        assertTrue(report.inputRecords > report.decodedRecords)
        assertTrue(report.decodedRecords > 0)
        assertEquals(1, report.malformedRecords)
        assertTrue(report.positionSamples > 0)
        assertEquals(setOf("44", "1"), report.tracks.keys)
    }

    @Test
    fun heartbeatGivesStreamStart() {
        val heartbeat = stamp(5_000) + "{\"Utc\":\"2026-10-24T20:00:05.0000000Z\",\"_kf\":true}\r\n"
        assertEquals(t0, archive.parseStreamStart(heartbeat))
    }

    @Test
    fun aStreamPastADayKeepsItsLines() {
        // F1's recorder can run across a weekend; past a day its offsets gain a "d." in front.
        val radio = listOf(
            "23:59:59.000{\"Captures\":[{\"Utc\":\"2026-11-01T19:55:24.566Z\",\"RacingNumber\":\"50\",\"Path\":\"TeamRadio/A.mp3\"}]}",
            "1.02:36:53.637{\"Captures\":{\"1\":{\"Utc\":\"2026-11-01T19:59:28.007Z\",\"RacingNumber\":\"1\",\"Path\":\"TeamRadio/B.mp3\"}}}",
        ).joinToString("\r\n")
        assertEquals(listOf("TeamRadio/A.mp3", "TeamRadio/B.mp3"), archive.parseRadio(radio).map { it.path })
        assertEquals(((24 + 2) * 3600 + 36 * 60 + 53) * 1000L + 637, streamOffsetMs("1.02:36:53.637{}"))
        assertEquals(5_000L, streamOffsetMs("﻿00:00:05.000{}"))
    }

    @Test
    fun oneOddBeatDoesntMoveTheStreamStart() {
        val heartbeat = listOf(
            stamp(5_000) + "{\"Utc\":\"2026-10-26T05:00:05.0000000Z\"}",
            stamp(10_000) + "{\"Utc\":\"2026-10-24T20:00:10.0000000Z\"}",
            stamp(15_000) + "{\"Utc\":\"2026-10-24T20:00:15.0000000Z\"}",
        ).joinToString("\r\n")
        assertEquals(t0, archive.parseStreamStart(heartbeat))
    }

    @Test
    fun theCarsOwnTimesGiveTheStreamStartToo() {
        // Each line's newer sample is 220 ms after its offset.
        val start = assertNotNullAndGet(archive.positionsStreamStart(positionStream()))
        assertEquals(t0 + 220, start)
        assertEquals(start, archive.positionsStreamStart(positionStream().lineSequence()))
        assertNull(archive.positionsStreamStart(emptySequence()))
    }

    @Test
    fun lapStatesFollowPitAndLapCount() {
        val timing = listOf(
            stamp(1_000) + "{\"Lines\":{\"44\":{\"InPit\":true,\"NumberOfLaps\":0}},\"_kf\":true}",
            stamp(60_000) + "{\"Lines\":{\"44\":{\"InPit\":false,\"PitOut\":true}}}",
            stamp(120_000) + "{\"Lines\":{\"44\":{\"NumberOfLaps\":1}}}",
            stamp(210_000) + "{\"Lines\":{\"44\":{\"NumberOfLaps\":2}}}",
            stamp(300_000) + "{\"Lines\":{\"44\":{\"InPit\":true}}}",
        ).joinToString("\r\n")
        val parsed = archive.parseStates(timing, t0)
        val log = parsed.states.getValue("44")
        assertEquals(LapState.PIT, log.at(t0 + 30_000))
        assertEquals(LapState.OUT_LAP, log.at(t0 + 90_000))
        assertEquals(LapState.PUSH, log.at(t0 + 150_000))
        assertEquals(LapState.COOL_DOWN, log.at(t0 + 250_000))
        assertEquals(LapState.PIT, log.at(t0 + 310_000))
        assertEquals(listOf("44" to t0 + 120_000, "44" to t0 + 210_000), parsed.crossings)
    }

    @Test
    fun startFinishIsWhereLapsTickOver() {
        val tracks = archive.parsePositions(positionStream())
        val outline = archive.traceOutline(tracks.values.toList())
        val built = tracks.mapValues { it.value.build() }
        // Both cars cross at angle 0, the point (10000, 0): car 44 every 80 s, car 1 every 90 s.
        val crossings = (1..4).map { "44" to t0 + it * 80_000L } + (1..4).map { "1" to t0 + it * 90_000L }
        val index = archive.findStartFinish(outline, crossings, built)!!
        val x = outline[index * 2]
        val y = outline[index * 2 + 1]
        assertTrue("line at ($x, $y)", hypot(x - 10_000, y) < 400)
    }

    @Test
    fun progressGoesRoundTheLapSmoothly() {
        val square = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
        val g = TrackGeometry(square)
        assertEquals(400f, g.length, 0.01f)
        assertEquals(0.125f, g.progress(50f, -5f), 0.01f)  // halfway along the first side
        assertEquals(0.375f, g.progress(105f, 50f), 0.01f)
        assertEquals(0.875f, g.progress(-3f, 50f), 0.01f)  // closing side, back to the start
    }

    @Test
    fun mapFitKeepsTrackOnScreen() {
        val outline = archive.traceOutline(archive.parsePositions(positionStream()).values.toList())
        val fit = MapFit.of(outline, 2000f, 1000f, 50f)!!
        for (i in outline.indices step 2) {
            val p = fit.map(outline[i], outline[i + 1])
            assertTrue("x ${p.x}", p.x in 49f..1951f)
            assertTrue("y ${p.y}", p.y in 49f..951f)
        }
    }

    @Test
    fun archiveLinesGoInFrontOfALiveSessionCountedFromItsStart() {
        val archive = "\uFEFF00:00:01.000{\"a\":1}\n00:00:09.000{\"c\":3}\n1.00:00:02.000{\"b\":2}\n"
        // The archive counts from 10 000; the live session from 5 000 and joined at 15 000.
        val rebased = rebaseStream(archive, 10_000L, 5_000L, 15_000L)
        assertEquals("00:00:06.000{\"a\":1}\n", rebased)
        val dayLater = rebaseStream(archive, 10_000L, 5_000L, 10_000L + 86_400_000L + 5_000L)
        assertEquals("00:00:06.000{\"a\":1}\n00:00:14.000{\"c\":3}\n24:00:07.000{\"b\":2}\n", dayLater)
    }

    @Test
    fun aLiveCarsTrackStartsWithTheArchivesSamplesFromBeforeIt() {
        val past = TrackBuilder().apply { add(1_000L, 1f, 1f); add(2_000L, 2f, 2f); add(3_000L, 3f, 3f) }
        val live = TrackBuilder().apply { add(3_000L, 30f, 30f); add(4_000L, 40f, 40f) }
        val track = live.build(past)
        assertEquals(1_000L, track.startMs)
        assertEquals(4_000L, track.endMs)
        assertEquals(1.5f, track.at(1_500L)!!.first, 0.001f)
        // The live sample wins where both have one.
        assertEquals(30f, track.at(3_000L)!!.first, 0.001f)
        assertEquals(3_000L, TrackBuilder().apply { add(3_000L, 0f, 0f) }.build(null).startMs)
    }

    @Test
    fun aKeptLiveMessageReadsBackAsItWasReceived() {
        val change = LiveConnection.parse("TimingData\t1700000000000\t0\t{\"Lines\":{}}")!!
        assertEquals("TimingData", change.topic)
        assertEquals(1_700_000_000_000L, change.utc)
        assertTrue(change.data is org.json.JSONObject)
        val state = LiveConnection.parse("Position.z\t5\t1\t\"abc=\"")!!
        assertTrue(state.opening)
        assertEquals("\"abc=\"", state.data)
        assertNull(LiveConnection.parse("#session\t2026/x/"))
        assertNull(LiveConnection.parse("broken"))
    }

    @Test
    fun carDataStreamReusesDecoderAcrossMalformedRecordsAndIndependentChannels() {
        fun record(offset: Long, channels: String): String {
            val utc = Instant.ofEpochMilli(t0 + offset).toString()
            val payload = """{"Entries":[{"Utc":"$utc","Cars":{"1":{"Channels":$channels}}}]}"""
            return stamp(offset) + "\"" + deflate(payload) + "\""
        }
        val lines = sequenceOf(
            "\uFEFF" + record(0L, """{"2":250,"3":7}"""),
            stamp(500L) + "\"not-base64!\"",
            record(1000L, """{"3":8}"""),
            record(2000L, """{"2":300}"""),
            record(1500L, """{"2":100,"3":4}"""),
            record(3000L, """{"2":999,"3":99}""")
        )
        var checks = 0
        val log = archive.parseCarDataRecords(lines) { checks++ }.getValue("1")
        assertEquals(7, checks) // one check per record plus final driver publication
        assertEquals(250, log.kmhAt(t0 + 1000L))
        assertEquals(8, log.gearAt(t0 + 1000L))
        assertEquals(300, log.kmhAt(t0 + 2000L))
        // Independent gear series accepts a newer gear-only time even when
        // the speed sample in that same record is older than the last speed.
        assertEquals(4, log.gearAt(t0 + 2000L))
        assertNull(log.kmhAt(t0 + 7001L))
        assertNull(log.gearAt(t0 + 6501L))
    }

    @Test
    fun carDataStreamCancellationStopsBeforePublishingPartialHistory() {
        var checks = 0
        var cancelled = false
        try {
            archive.parseCarDataRecords(sequenceOf("invalid", "invalid", "invalid")) {
                if (++checks == 2) throw java.util.concurrent.CancellationException()
            }
        } catch (_: java.util.concurrent.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(2, checks)
    }

    @Test
    fun liveSpeedPublicationDoesNotCopyGrowingHistoryAndOldCountsStayFrozen() {
        val builder = SpeedBuilder()
        builder.add(t0, 100, 1)
        val first = builder.build()
        repeat(100) { i -> builder.add(t0 + (i + 1) * 250L, 200, 2) }
        val second = builder.build()
        assertTrue(first.speedTimes === second.speedTimes)
        assertTrue(first.gearTimeSeries === second.gearTimeSeries)
        assertEquals(1, first.speedCount)
        assertEquals(1, first.validGearCount)
        assertEquals(101, second.speedCount)
        assertEquals(100, first.kmhAt(t0 + 250L))
        assertEquals(1, first.gearAt(t0 + 250L))
        assertEquals(200, second.kmhAt(t0 + 250L))
        assertEquals(2, second.gearAt(t0 + 250L))
        repeat(4096) { i -> builder.add(t0 + (i + 101) * 250L, 300, 3) }
        assertTrue(first.speedTimes !== builder.build().speedTimes)
        assertEquals(1, first.speedCount)
        assertEquals(100, first.kmhAt(t0))
        val compact = builder.build(SpeedTimestampPool())
        assertEquals(compact.speedCount, compact.speedTimes.size)
    }

    @Test
    fun completedMapTracksShareOnlyIdenticalTimestampsAndRetainExactCoordinates() {
        val pool = SpeedTimestampPool()
        val a = TrackBuilder()
        val b = TrackBuilder()
        val different = TrackBuilder()
        repeat(4101) { i ->
            val now = t0 + i * 250L
            a.add(now, i.toFloat(), i * 2f)
            b.add(now, i * 3f, i * 4f)
            different.add(now + if (i == 4100) 1L else 0L, i.toFloat(), i.toFloat())
        }
        val old = a.build()
        val first = a.finishArchive(pool)
        val second = b.finishArchive(pool)
        val other = different.finishArchive(pool)
        assertEquals(4101, first.t.size)
        assertTrue(first.t === second.t)
        assertTrue(first.t !== other.t)
        assertTrue(first.x !== second.x)
        assertTrue(first.y !== second.y)
        assertEquals(old.at(t0 + 3125L), first.at(t0 + 3125L))
        assertEquals(37.5f to 50f, second.at(t0 + 3125L))
        // Even an unexpected append after finishing grows the full shared
        // timestamp backing instead of modifying the other track's history.
        a.add(t0 + 4101 * 250L, 1f, 2f)
        assertEquals(4101, first.n)
        assertEquals(t0 + 4100 * 250L, second.endMs)
        assertEquals(4102, a.build().n)
    }

    @Test
    fun archiveSpeedPublicationCompactsAndSharesExactTimestamps() {
        val pool = SpeedTimestampPool()
        val firstBuilder = SpeedBuilder()
        val secondBuilder = SpeedBuilder()
        repeat(4101) { i ->
            val now = t0 + i * 250L
            firstBuilder.add(now, 100 + i % 200, i % 9)
            secondBuilder.add(now, 200 + i % 100, i % 9)
        }
        val first = firstBuilder.build(pool)
        val second = secondBuilder.build(pool)
        assertEquals(4101, first.speedTimes.size)
        assertEquals(4101, first.gearTimeSeries.size)
        assertTrue(first.speedTimes === first.gearTimeSeries)
        assertTrue(first.speedTimes === second.speedTimes)
        assertTrue(second.speedTimes === second.gearTimeSeries)
        val last = t0 + 4100 * 250L
        assertEquals(100, first.kmhAt(t0))
        // Different drivers must keep their own value arrays.
        assertEquals(200, second.kmhAt(t0))
        assertEquals(100 + 4100 % 200, first.kmhAt(last))
        assertEquals(200 + 4100 % 100, second.kmhAt(last))
        assertEquals(4100 % 9, first.gearAt(last))
        assertNull(first.kmhAt(last + 5_001L))
        assertNull(first.gearAt(last + 5_001L))
        firstBuilder.add(last + 250L, 350, 8)
        assertEquals(4101, first.speedTimes.size)
        assertEquals(4102, firstBuilder.build(pool).speedTimes.size)
        assertEquals(100 + 4100 % 200, first.kmhAt(last + 250L))
    }

    @Test
    fun archiveSpeedPublicationKeepsIndependentAndEmptySeries() {
        val pool = SpeedTimestampPool()
        val builder = SpeedBuilder()
        builder.add(t0, 200)
        builder.add(t0 + 1000, null, 5)
        builder.add(t0 + 2000, 220, 6)
        val log = builder.build(pool)
        assertTrue(log.speedTimes !== log.gearTimeSeries)
        assertEquals(listOf(t0, t0 + 2000), log.speedTimes.toList())
        assertEquals(listOf(t0 + 1000, t0 + 2000), log.gearTimeSeries.toList())
        assertNull(log.gearAt(t0))
        assertEquals(200, log.kmhAt(t0 + 1000))
        assertEquals(5, log.gearAt(t0 + 1000))
        assertEquals(6, log.gearAt(t0 + 2000))
        val gearOnly = SpeedBuilder().apply { add(t0, null, 0) }.build(pool)
        assertEquals(0, gearOnly.speedTimes.size)
        assertEquals(1, gearOnly.gearTimeSeries.size)
        assertNull(gearOnly.kmhAt(t0))
        assertEquals(0, gearOnly.gearAt(t0))
        val empty = SpeedBuilder().build(pool)
        assertNull(empty.kmhAt(t0))
        assertNull(empty.gearAt(t0))
    }

    @Test
    fun reusedTimingInflaterRecoversAfterInvalidAndOversizedRecords() {
        fun compress(text: String): String {
            val bytes = java.io.ByteArrayOutputStream()
            val deflater = java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)
            try {
                java.util.zip.DeflaterOutputStream(bytes, deflater).use { it.write(text.toByteArray()) }
            } finally {
                deflater.end()
            }
            return java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        LiveTimingArchive.ArchiveInflater().use { inflater ->
            val large = "x".repeat(160_000)
            assertEquals(large, inflater.decode(compress(large)))
            assertTrue(runCatching { inflater.decode("!") }.isFailure)
            assertEquals("next", inflater.decode(compress("next")))
        }
    }

    @Test
    fun exactTimelineComparisonChecksOnlyThePublishedPrefix() {
        val pool = SpeedTimestampPool()
        val first = pool.freezeTimeline(longArrayOf(1000, 2000, 9999), 2)
        assertTrue(first === pool.freezeTimeline(longArrayOf(1000, 2000, 7), 2))
        assertTrue(first !== pool.freezeTimeline(longArrayOf(1001, 1969), 2))
        assertTrue(!first.matches(longArrayOf(1000), 2))
        assertTrue(!first.matches(longArrayOf(1000, 2000), 1))
    }

    @Test
    fun speedTimestampPoolDoesNotConfuseHashCollisionsOrUnusedCapacity() {
        val pool = SpeedTimestampPool()
        val a = longArrayOf(1000, 2000, 9999)
        val b = longArrayOf(1001, 1969)
        val first = pool.freeze(a, 2)
        val collision = pool.freeze(b, 2)
        assertTrue(first !== collision)
        assertEquals(listOf(1000L, 2000L), first.toList())
        assertEquals(listOf(1001L, 1969L), collision.toList())
        assertTrue(first === pool.freeze(longArrayOf(1000, 2000), 2))
        assertTrue(first !== SpeedTimestampPool().freeze(longArrayOf(1000, 2000), 2))
    }

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
