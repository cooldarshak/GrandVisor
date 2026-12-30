package app.grandvisor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReplayCoreCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun unreadableCountsCannotReplaceAReadableCache() {
        val cache = ReplayCoreCache(temporary.root, 827)
        fun core(drivers: Int = 1, samples: Int = 1, outline: Int = 8): ReplayCore {
            val track = DriverTrack(LongArray(samples) { it.toLong() }, FloatArray(samples),
                FloatArray(samples), samples)
            val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
            return ReplayCore("2026/Race/", "Race", (1..drivers).associate {
                it.toString() to DriverInfo(it.toString(), "VER", 42)
            }, mapOf("1" to track), emptyMap(), FloatArray(outline), true, 0L,
                mapOf("1" to DriverLaps(longArrayOf(0L), listOf(row), longArrayOf())), emptyList())
        }
        assertTrue(cache.write(core(drivers = 64)) {})
        org.junit.Assert.assertFalse(cache.write(core(drivers = 65)) {})
        org.junit.Assert.assertFalse(cache.write(core(samples = 200_001)) {})
        org.junit.Assert.assertFalse(cache.write(core(outline = 8194)) {})
        assertEquals(64, requireNotNull(cache.read {}).drivers.size)
    }

    @Test fun cancelledLargeStateWriteDoesNotPublishAndCanRetry() {
        val cache = ReplayCoreCache(temporary.root, 809)
        val times = LongArray(4096) { it.toLong() }
        val track = DriverTrack(longArrayOf(0L), floatArrayOf(0f), floatArrayOf(0f), 1)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val core = ReplayCore("2026/Race/", "Race", mapOf("1" to DriverInfo("1", "VER", 42)),
            mapOf("1" to track), mapOf("1" to StateLog(times, Array(times.size) { LapState.PUSH })),
            floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f), true, 0L,
            mapOf("1" to DriverLaps(longArrayOf(0L), listOf(row), longArrayOf())), emptyList())
        var checks = 0
        try {
            cache.write(core) {
                if (++checks == 3) throw java.util.concurrent.CancellationException("retired")
            }
            org.junit.Assert.fail("Expected cancellation")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertNull(cache.read {})
        assertTrue(cache.write(core) {})
        assertEquals(4096, requireNotNull(cache.read {}).states.getValue("1").timeline.size)
    }

    @Test fun outOfClockPreviewIsRejectedFromHeaderBeforeReadingTheBody() {
        val messages = mutableListOf<String>()
        val cache = ReplayCoreCache(temporary.root,804,messages::add)
        val track = DriverTrack(longArrayOf(100_000L,101_000L),floatArrayOf(1f,2f),floatArrayOf(1f,2f),2)
        val session = SessionTiming("Race",mapOf("1" to DriverInfo("1","VER",42)),mapOf("1" to track),
            emptyMap(),floatArrayOf(0f,0f,0f,5f,5f,5f,5f,0f),true,emptyList(),1_000L,
            radioBase = LiveTimingArchive.BASE + "2026/Race/")
        assertTrue(cache.writePreview(session,99_500L,100_500L) {})
        assertNotNull(cache.readPreview(99_500L,playhead=ReplayPlayhead(99_500L,100_500L,0L)) {})
        messages.clear()
        assertNull(cache.readPreview(99_500L,playhead=ReplayPlayhead(99_500L,90_000L,0L)) {})
        assertTrue(messages.single().contains("outside-clock-header"))
    }

    @Test fun nearestCoveredMapAndTowerCanComeFromSeparateCheckpoints() {
        val cache = ReplayCoreCache(temporary.root, 805)
        val drivers = mapOf("1" to DriverInfo("1", "VER", 42))
        val times = LongArray(61) { 91_000L + it * 1000L }
        val track = DriverTrack(times, FloatArray(times.size) { it.toFloat() },
            FloatArray(times.size) { it.toFloat() }, times.size)
        val outline = floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val laps = mapOf("1" to DriverLaps(longArrayOf(91_000L), listOf(row), longArrayOf()))
        val map = SessionTiming("Race", drivers, mapOf("1" to track), emptyMap(), outline, true,
            emptyList(), 1000L, radioBase = LiveTimingArchive.BASE + "2026/Race/")
        val tower = SessionTiming("Race", drivers, emptyMap(), emptyMap(), FloatArray(0), false,
            emptyList(), 1000L, laps = laps, radioBase = LiveTimingArchive.BASE + "2026/Race/").apply {
            archivePartial = true
            previewTowerFromUtc = 91_000L
            towerThroughUtc = 250_000L
        }
        assertTrue(cache.writePreview(map, 100_000L, 101_000L) {})
        // The earlier map ends before the later write, so it cannot be copied
        // into that checkpoint. Both windows cover the intermediate playhead.
        assertTrue(cache.writePreview(tower, 180_000L, 181_000L) {})
        val preview = requireNotNull(cache.readPreview(140_000L,
            playhead = ReplayPlayhead(140_000L, 141_000L, 0L)) {})
        assertEquals(track.at(141_000L), preview.tracks.getValue("1").at(141_000L))
        assertEquals(1, preview.laps.getValue("1").at(141_000L)?.position)
        val original = ReplayPlayhead(140_000L, 141_000L, 0L)
        var hits = 0
        val reader = ReplayCoreCache(temporary.root, 805) { if ("result=hit" in it) hits++ }
        val corrected = requireNotNull(reader.readPreview(140_000L, playhead = original,
            latestPlayhead = { if (hits == 2) original.copy(videoUtcMs = 181_000L) else original }) {})
        assertTrue(corrected.tracks.isEmpty())
        assertTrue(corrected.laps.isNotEmpty())
        assertNull(reader.readPreview(140_000L, playhead = original,
            latestPlayhead = { original.copy(previewGeneration = 1L) }) {})
        // The same saved result must discard only the map after a later seek.
        val afterSeek = requireNotNull(preview.previewAt(181_000L))
        assertTrue(afterSeek.tracks.isEmpty())
        assertTrue(afterSeek.outline.isEmpty())
        assertEquals(1, afterSeek.laps.getValue("1").at(181_000L)?.position)
        assertNull(preview.previewAt(300_000L))
        // Exercise real checkpoint decoding and independent panel selection,
        // not only a previously decoded in-memory preview.
        repeat(100) { index ->
            val position = when (index % 3) {
                0 -> 140_000L
                1 -> 180_000L
                else -> 400_000L
            }
            val restored = cache.readPreview(position,
                playhead = ReplayPlayhead(position, position + 1_000L, 0L)) {}
            when (index % 3) {
                0 -> {
                    val both = requireNotNull(restored)
                    assertEquals(track.at(141_000L), both.tracks.getValue("1").at(141_000L))
                    assertEquals(1, both.laps.getValue("1").at(141_000L)?.position)
                }
                1 -> {
                    val towerOnly = requireNotNull(restored)
                    assertTrue(towerOnly.tracks.isEmpty())
                    assertEquals(1, towerOnly.laps.getValue("1").at(181_000L)?.position)
                }
                else -> assertNull(restored)
            }
        }
    }

    @Test fun separateCheckpointsWithDifferentSourceOrClockAreNeverCombined() {
        val times = LongArray(61) { 91_000L + it * 1000L }
        val outline = floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f)
        val driver = mapOf("1" to DriverInfo("1", "VER", 42))
        val track = DriverTrack(times, FloatArray(times.size), FloatArray(times.size), times.size)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val laps = mapOf("1" to DriverLaps(longArrayOf(91_000L), listOf(row), longArrayOf()))
        for ((index, variant) in listOf("path", "clock", "driver").withIndex()) {
            val cache = ReplayCoreCache(temporary.root, 810L + index)
            val map = SessionTiming("Race", driver, mapOf("1" to track), emptyMap(), outline, true,
                emptyList(), 1000L, radioBase = LiveTimingArchive.BASE + "2026/Race/")
            val otherDriver = if (variant == "driver") mapOf("1" to DriverInfo("1", "LEC", 42)) else driver
            val tower = SessionTiming("Race", otherDriver, emptyMap(), emptyMap(), FloatArray(0), false,
                emptyList(), if (variant == "clock") 1100L else 1000L, laps = laps,
                radioBase = LiveTimingArchive.BASE + if (variant == "path") "2026/Other/" else "2026/Race/").apply {
                archivePartial = true
                previewTowerFromUtc = 91_000L
                towerThroughUtc = 250_000L
            }
            assertTrue(cache.writePreview(map, 100_000L, 101_000L) {})
            assertTrue(cache.writePreview(tower, 180_000L, 181_000L) {})
            val result = requireNotNull(cache.readPreview(140_000L,
                playhead = ReplayPlayhead(140_000L, 141_000L, 0L)) {})
            assertTrue("$variant checkpoints were combined", result.tracks.isEmpty() || result.laps.isEmpty())
        }
    }

    @Test fun writingANewPanelDoesNotBorrowThePriorPanelWithConflictingDrivers() {
        val cache = ReplayCoreCache(temporary.root, 815)
        val times = LongArray(61) { 91_000L + it * 1000L }
        val track = DriverTrack(times, FloatArray(times.size), FloatArray(times.size), times.size)
        val outline = floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val map = SessionTiming("Race", mapOf("1" to DriverInfo("1", "VER", 42)),
            mapOf("1" to track), emptyMap(), outline, true, emptyList(), 1000L,
            radioBase = LiveTimingArchive.BASE + "2026/Race/")
        val tower = SessionTiming("Race", mapOf("1" to DriverInfo("1", "LEC", 42)),
            emptyMap(), emptyMap(), FloatArray(0), false, emptyList(), 1000L,
            laps = mapOf("1" to DriverLaps(longArrayOf(91_000L), listOf(row), longArrayOf())),
            radioBase = LiveTimingArchive.BASE + "2026/Race/").apply {
            archivePartial = true
            previewTowerFromUtc = 91_000L
            towerThroughUtc = 200_000L
        }
        assertTrue(cache.writePreview(map, 100_000L, 101_000L) {})
        assertTrue(cache.writePreview(tower, 140_000L, 141_000L) {})
        val restored = requireNotNull(cache.readPreview(140_000L,
            playhead = ReplayPlayhead(140_000L, 141_000L, 0L)) {})
        assertTrue(restored.tracks.isEmpty())
        assertEquals(1, restored.laps.getValue("1").at(141_000L)?.position)
    }

    @Test fun writingSkipsAConflictingNearestCheckpointToFindAnOlderValidPanel() {
        val cache = ReplayCoreCache(temporary.root, 816)
        val times = LongArray(61) { 91_000L + it * 1000L }
        val track = DriverTrack(times, FloatArray(times.size), FloatArray(times.size), times.size)
        val outline = floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val correct = mapOf("1" to DriverInfo("1", "VER", 42))
        val wrong = mapOf("1" to DriverInfo("1", "LEC", 42))
        val laps = mapOf("1" to DriverLaps(longArrayOf(91_000L), listOf(row), longArrayOf()))
        val map = SessionTiming("Race", correct, mapOf("1" to track), emptyMap(), outline, true,
            emptyList(), 1000L, radioBase = LiveTimingArchive.BASE + "2026/Race/")
        fun tower(drivers: Map<String, DriverInfo>) = SessionTiming("Race", drivers, emptyMap(), emptyMap(),
            FloatArray(0), false, emptyList(), 1000L, laps = laps,
            radioBase = LiveTimingArchive.BASE + "2026/Race/").apply {
            archivePartial = true
            previewTowerFromUtc = 91_000L
            towerThroughUtc = 250_000L
        }
        assertTrue(cache.writePreview(map, 100_000L, 101_000L) {})
        assertTrue(cache.writePreview(tower(wrong), 180_000L, 181_000L) {})
        // Make the incompatible checkpoint unambiguously the nearest one.
        assertTrue(cache.writePreview(tower(correct), 145_000L, 146_000L) {})
        val restored = requireNotNull(cache.readPreview(145_000L,
            playhead = ReplayPlayhead(145_000L, 146_000L, 0L)) {})
        assertTrue(restored.tracks.isNotEmpty())
        assertEquals("VER", restored.drivers.getValue("1").tla)
        assertEquals(1, restored.laps.getValue("1").at(146_000L)?.position)
    }

    @Test fun distantCheckpointsRemainAvailableAndCorruptNewestDoesNotDestroyOlder() {
        val cache = ReplayCoreCache(temporary.root, 802)
        val times = LongArray(601) { 1000L + it * 1000L }
        val outline = floatArrayOf(0f,0f,0f,5f,5f,5f,5f,0f)
        val driver = mapOf("1" to DriverInfo("1", "VER", 42))
        val track = DriverTrack(times, FloatArray(times.size) { it.toFloat() },
            FloatArray(times.size) { it.toFloat() }, times.size)
        val timing = SessionTiming("Race", driver, mapOf("1" to track), emptyMap(),
            outline, true, emptyList(), 1000L, radioBase = LiveTimingArchive.BASE + "2026/Race/")
        assertTrue(cache.writePreview(timing, 100_000L, 101_000L) {})
        assertTrue(cache.writePreview(timing, 400_000L, 401_000L) {})
        assertTrue(requireNotNull(cache.readPreview(100_000L) {}).tracks.getValue("1").hasPositionAt(101_000L))
        assertTrue(requireNotNull(cache.readPreview(400_000L) {}).tracks.getValue("1").hasPositionAt(401_000L))
        assertNotNull(cache.readPreview(100_000L, playhead = ReplayPlayhead(100_000L, 101_000L, 0L)) {})
        assertNull(cache.readPreview(100_000L, playhead = ReplayPlayhead(100_000L, 999_999L, 0L)) {})
        assertNull(cache.readPreview(250_000L) {})
        temporary.root.resolve("replay-previews/802.bin").writeBytes(byteArrayOf(1,2,3))
        assertTrue(requireNotNull(cache.readPreview(100_000L) {}).tracks.isNotEmpty())
        assertNull(cache.readPreview(400_000L) {})
        cache.deletePreview()
        assertNull(cache.readPreview(100_000L) {})
    }

    @Test fun rejectedLargePreviewDoesNotConsumeBudgetOfSmallerOlderCheckpoint() {
        val cache = ReplayCoreCache(temporary.root, 804)
        val folder = temporary.root.resolve("replay-previews").apply { mkdirs() }
        val tooLarge = folder.resolve("900.bin")
        java.io.RandomAccessFile(tooLarge, "rw").use { it.setLength(16L * 1024 * 1024) }
        val smaller = folder.resolve("901.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val now = System.currentTimeMillis()
        assertTrue(tooLarge.setLastModified(now - 1000))
        assertTrue(smaller.setLastModified(now - 2000))
        val times = longArrayOf(1000L, 2000L, 3000L)
        val timing = SessionTiming("Race", mapOf("1" to DriverInfo("1", "VER", 42)),
            mapOf("1" to DriverTrack(times, floatArrayOf(0f, 1f, 2f), floatArrayOf(0f, 1f, 2f), 3)),
            emptyMap(), floatArrayOf(0f,0f,0f,5f,5f,5f,5f,0f), true, emptyList(), 1000L,
            radioBase = LiveTimingArchive.BASE + "2026/Race/")
        assertTrue(cache.writePreview(timing, 1000L, 2000L) {})
        assertTrue(!tooLarge.exists())
        assertTrue(smaller.exists())
        assertNotNull(cache.readPreview(1000L) {})
    }

    @Test fun invalidCachedCoordinatesAndUnorderedHistoriesAreRejected() {
        val cache = ReplayCoreCache(temporary.root, 803)
        val driver = mapOf("1" to DriverInfo("1", "VER", 42))
        val outline = floatArrayOf(0f,0f,0f,5f,5f,5f,5f,0f)
        val row = DriverLaps.Snapshot(1, List(3) { null }, List(3) { null },
            null, null, false, null, null)
        fun core(times: LongArray, xs: FloatArray) = ReplayCore("2026/Race/", "Race", driver,
            mapOf("1" to DriverTrack(times, xs, FloatArray(times.size), times.size)), emptyMap(),
            outline, true, 1000L, mapOf("1" to DriverLaps(longArrayOf(1000L), listOf(row), longArrayOf())), emptyList())
        assertTrue(cache.write(core(longArrayOf(1000, 2000), floatArrayOf(1f, 2f))) {})
        assertTrue(!cache.write(core(longArrayOf(1000, 2000), floatArrayOf(Float.NaN, 2f))) {})
        assertTrue(!cache.write(core(longArrayOf(2000, 1000), floatArrayOf(1f, 2f))) {})
        val reversal = LongArray(4097) { if (it == 4096) 0L else it.toLong() }
        assertTrue(!cache.write(core(reversal, FloatArray(reversal.size))) {})
        assertEquals(2, requireNotNull(cache.read {}).tracks.getValue("1").n)
    }

    @Test
    fun cacheRoundTripSharesIdenticalPositionTimesWithoutSharingCoordinates() {
        val cache = ReplayCoreCache(temporary.root, 93)
        val times = longArrayOf(1000, 2000, 3000)
        val first = DriverTrack(times, floatArrayOf(0f, 10f, 20f), floatArrayOf(0f, 4f, 8f), 3)
        val second = DriverTrack(times.copyOf(), floatArrayOf(10f, 20f, 30f), floatArrayOf(4f, 8f, 12f), 3)
        val different = DriverTrack(longArrayOf(1000, 2000, 3001), first.x.copyOf(), first.y.copyOf(), 3)
        val snapshot = DriverLaps.Snapshot(1, listOf(null, null, null), listOf(null, null, null),
            null, null, false, null, null)
        val laps = DriverLaps(longArrayOf(1000), listOf(snapshot), longArrayOf(), longArrayOf(), intArrayOf())
        val source = ReplayCore("2026/Race/", "Race",
            mapOf("1" to DriverInfo("1", "VER", 42), "2" to DriverInfo("2", "TWO", 43),
                "3" to DriverInfo("3", "THR", 44)),
            linkedMapOf("1" to first, "2" to second, "3" to different), emptyMap(),
            floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f), true, 1000,
            mapOf("1" to laps), emptyList())
        assertTrue(cache.write(source) {})
        val tracks = requireNotNull(cache.read {}).tracks
        val a = tracks.getValue("1")
        val b = tracks.getValue("2")
        val c = tracks.getValue("3")
        assertTrue(a.t === b.t)
        assertTrue(a.t !== c.t)
        assertTrue(a.x !== b.x)
        assertEquals(first.at(1500), a.at(1500))
        assertEquals(second.at(1500), b.at(1500))
        assertEquals(different.endMs, c.endMs)
        assertTrue(a.t !== requireNotNull(cache.read {}).tracks.getValue("1").t)
    }

    @Test
    fun preservesIndexedReplayAndRejectsIncompleteFiles() {
        val cache = ReplayCoreCache(temporary.root, 17)
        val sector = SectorCell("28.002", Pace.GREEN, listOf(2049, 2051), "28.800")
        val snapshot = DriverLaps.Snapshot(
            4, listOf(sector, null, null), listOf(null, sector, null), sector,
            "+1.3", false, "+9.4", "+1.3", bestLap = sector, stopped = true,
        )
        val next = DriverLaps.Snapshot(
            3, snapshot.sectors, snapshot.lapSectors, sector,
            "+1.4", false, "+9.5", "+1.4", bestLap = sector,
        )
        val samples = 4097
        val track = DriverTrack(
            LongArray(samples) { (it + 1) * 1000L },
            FloatArray(samples) { it * 2f + 2f },
            FloatArray(samples) { it * 2f + 3f },
            samples,
        )
        val laps = DriverLaps(longArrayOf(1000, 2000), listOf(snapshot, next), longArrayOf(1200), longArrayOf(1200), intArrayOf(6))
        val source = ReplayCore(
            "2026/Race/", "Race", mapOf("16" to DriverInfo("16", "LEC", 42)),
            mapOf("16" to track), mapOf("16" to StateLog(longArrayOf(1000), arrayOf(LapState.PUSH))),
            floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f), true, 1000,
            mapOf("16" to laps), listOf(1000L to 1),
        )

        assertTrue(cache.write(source) {})
        val restored = requireNotNull(cache.read {})
        assertEquals(source.path, restored.path)
        assertArrayEquals(source.outline, restored.outline, 0f)
        assertEquals("LEC", restored.drivers.getValue("16").tla)
        val restoredTrack = restored.tracks.getValue("16")
        assertEquals(3f to 4f, restoredTrack.at(1500))
        assertEquals(8193f to 8194f, restoredTrack.at(4_096_500))
        assertEquals(LapState.PUSH, restored.states.getValue("16").at(1500))
        val history = restored.laps.getValue("16")
        assertEquals(7, history.lapAt(1500))
        val card = requireNotNull(history.at(1500))
        assertEquals(300L, card.runningMs)
        assertEquals(4, card.position)
        assertEquals("+9.4", card.toLeader)
        assertTrue(card.stopped)
        val later = requireNotNull(history.at(2500))
        assertTrue(!later.stopped)
        org.junit.Assert.assertSame(card.sectors, later.sectors)
        org.junit.Assert.assertSame(card.lapSectors, later.lapSectors)
        assertEquals(sector.segments, card.bestLap?.segments)
        assertEquals(sector.previousTime, card.sectors.first()?.previousTime)
        assertEquals(source.parts, restored.parts)
        assertNull(ReplayCoreCache(temporary.root, 18).read {})

        val targetUtc = 2_000_500L
        val targetPosition = 2_000_000L
        val timing = SessionTiming(
            source.type, source.drivers, source.tracks, source.states, source.outline,
            source.hasStartFinish, emptyList(), source.startUtc, laps = source.laps,
            radioBase = LiveTimingArchive.BASE + source.path,
        )
        // An initial progressive archive already has genuine map/tower samples;
        // it must be restart-cacheable without waiting minutes for full history.
        timing.archivePartial = true
        timing.towerThroughUtc = targetUtc - 1L
        // Stale rank coverage must not block the valid position checkpoint,
        // nor may it be persisted as an apparently ready tower.
        assertTrue(cache.writePreview(timing, targetPosition, targetUtc) {})
        val mapOnly = requireNotNull(cache.readPreview(targetPosition) {})
        assertTrue(mapOnly.laps.isEmpty())
        assertEquals(track.at(targetUtc), mapOnly.tracks.getValue("16").at(targetUtc))
        assertEquals(Long.MIN_VALUE, mapOnly.previewTowerThroughUtc)
        timing.towerThroughUtc = targetUtc + 30_000L
        assertTrue(cache.writePreview(timing, targetPosition, targetUtc) {})
        val preview = requireNotNull(cache.readPreview(targetPosition + 20_000L) {})
        assertEquals(targetUtc - 90_000L, preview.previewTowerFromUtc)
        assertEquals(targetUtc + 30_000L, preview.previewTowerThroughUtc)
        assertEquals(track.at(targetUtc), preview.tracks.getValue("16").at(targetUtc))
        assertEquals(3, preview.laps.getValue("16").at(targetUtc)?.position)
        assertEquals(1, preview.laps.getValue("16").at(targetUtc)?.positionChange)
        assertTrue(preview.tracks.getValue("16").n < track.n)
        assertEquals(laps.lapAt(targetUtc),preview.laps.getValue("16").lapAt(targetUtc))
        assertEquals(laps.lastCrossing(targetUtc),preview.laps.getValue("16").lastCrossing(targetUtc))
        assertNull(cache.readPreview(targetPosition + 46_000L) {})
        assertEquals(track.n, cache.read {}?.tracks?.get("16")?.n)
        // V6 full history is unchanged structurally; older retirement
        // semantics must not be republished from V3-V5 derived caches.
        assertNull(cache.read {}?.previewTowerThroughUtc)
        val previewFile = temporary.root.resolve("replay-previews/17.bin")
        for (legacy in 3..5) {
            java.io.RandomAccessFile(previewFile, "rw").use { it.writeInt(legacy) }
            assertNull(cache.readPreview(targetPosition) {})
        }

        val file = temporary.root.resolve("replay-timing/17.bin")
        java.io.RandomAccessFile(file, "rw").use { it.writeInt(3) }
        assertNull(cache.read {})
        java.io.RandomAccessFile(file, "rw").use { it.writeInt(2) }
        val reasons = mutableListOf<String>()
        assertNull(ReplayCoreCache(temporary.root, 17) { reasons.add(it) }.read {})
        assertTrue(reasons.single().contains("rebuild-version-2"))
        assertTrue(cache.write(source) {})
        try {
            cache.write(source) { throw java.util.concurrent.CancellationException() }
            throw AssertionError("Cancellation was swallowed")
        } catch (_: java.util.concurrent.CancellationException) { }
        assertEquals(source.path, cache.read {}?.path)
        file.outputStream().use { it.write(1) }
        assertNull(cache.read {})
    }

    @Test
    fun towerOnlyCheckpointDoesNotWaitForCircuitGeometryOrPositions() {
        val cache = ReplayCoreCache(temporary.root, 28)
        val snapshot = DriverLaps.Snapshot(4, List(3) { null }, List(3) { null },
            null, null, false, null, null)
        val timing = SessionTiming("Race", mapOf("16" to DriverInfo("16","LEC",42)),
            emptyMap(), emptyMap(), FloatArray(0), false, emptyList(), 1000L,
            laps = mapOf("16" to DriverLaps(longArrayOf(1000), listOf(snapshot), longArrayOf())),
            radioBase = LiveTimingArchive.BASE + "2026/Race/")
        timing.archivePartial = true
        timing.previewTowerFromUtc = 1000L
        timing.towerThroughUtc = 3000L
        assertEquals(ReplayPreviewCoverage.TOWER, ReplayPreviewCoverage.at(timing, 2000L))
        assertEquals(0, ReplayPreviewCoverage.at(timing, 4000L))
        assertTrue(cache.writePreview(timing, 1000L, 2000L) {})
        val restored = requireNotNull(cache.readPreview(1000L) {})
        assertTrue(restored.tracks.isEmpty())
        assertTrue(restored.outline.isEmpty())
        assertEquals(4, restored.laps.getValue("16").at(2000L)?.position)
        assertEquals(1000L, restored.previewTowerFromUtc)
        assertEquals(3000L, restored.previewTowerThroughUtc)
        assertNull(cache.read {})
    }

    @Test
    fun completedMapCheckpointSurvivesIncompleteTowerAndIsNotACompleteCore() {
        val cache = ReplayCoreCache(temporary.root, 42)
        val drivers = mapOf("16" to DriverInfo("16", "LEC", 42))
        val track = DriverTrack(longArrayOf(1000, 2000, 3000), floatArrayOf(0f, 10f, 20f),
            floatArrayOf(0f, 4f, 8f), 3)
        val map = ReplayCore("2026/Race/", "Race", drivers, mapOf("16" to track),
            emptyMap(), floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f), false, 1000L,
            emptyMap(), emptyList())
        assertTrue(cache.writeMap(map) {})
        assertNull(cache.read {})
        val restored = requireNotNull(cache.readMap {})
        assertEquals(map.path, restored.path)
        assertEquals(track.at(1500L), restored.tracks.getValue("16").at(1500L))
        assertTrue(restored.laps.isEmpty())
        val snapshot = DriverLaps.Snapshot(4, List(3) { null }, List(3) { null },
            null, null, false, null, null)
        val tower = mapOf("16" to DriverLaps(longArrayOf(1000L), listOf(snapshot), longArrayOf()))
        val full = ReplayCore(map.path, map.type, drivers, map.tracks, emptyMap(), map.outline,
            false, 1000L, tower, emptyList())
        assertTrue(!cache.writeMap(full) {})
        // Force primary replacement to fail after retiring the checkpoint.
        val obstructed = java.io.File(temporary.root, "replay-timing/42.bin")
        assertTrue(obstructed.mkdir())
        assertTrue(!cache.write(full) {})
        assertTrue(obstructed.delete())
        assertNotNull(cache.readMap {})
        val competing = ReplayCoreCache(temporary.root, 42)
        val reading = ReplayCoreCache(temporary.root, 42) {
            if ("result=hit" in it) {
                var challenged = false
                assertTrue(cache.write(full) {
                    if (!challenged && java.io.File(temporary.root,"replay-timing")
                            .listFiles().orEmpty().any { entry -> entry.extension == "tmp" }) {
                        challenged = true
                        val contender = java.util.concurrent.FutureTask { competing.writeMap(map) {} }
                        Thread(contender).start()
                        assertTrue(!contender.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                })
                assertTrue(challenged)
            }
        }
        // A map read from the old inode must not escape after a full commit.
        assertNull(reading.readMap {})
        assertNull(cache.readMap {})
        assertTrue(competing.writeMap(map) {})
        assertNotNull(cache.readMap {})
        assertTrue(cache.write(full) {})
        assertNull(cache.readMap {})
        assertEquals(4, cache.read {}?.laps?.get("16")?.at(1500L)?.position)
    }

    @Test
    fun alternatingPartialPreviewWritesRetainOnlyClockCoveredOtherPanel() {
        val cache = ReplayCoreCache(temporary.root, 43)
        val drivers = mapOf("16" to DriverInfo("16", "LEC", 42))
        val snapshot = DriverLaps.Snapshot(4, List(3) { null }, List(3) { null },
            null, null, false, null, null)
        val laps = mapOf("16" to DriverLaps(longArrayOf(1000L), listOf(snapshot), longArrayOf()))
        val track = DriverTrack(longArrayOf(1000, 2000, 3000), floatArrayOf(0f, 10f, 20f),
            floatArrayOf(0f, 4f, 8f), 3)
        val outline = floatArrayOf(0f, 0f, 0f, 5f, 5f, 5f, 5f, 0f)
        fun timing(map: Boolean, tower: Boolean, start: Long = 1000L) =
            SessionTiming("Race", drivers, if (map) mapOf("16" to track) else emptyMap(), emptyMap(),
                if (map) outline else FloatArray(0), false, emptyList(), start,
                laps = if (tower) laps else emptyMap(), radioBase = LiveTimingArchive.BASE + "2026/Race/").apply {
                archivePartial = true
                previewTowerFromUtc = 1000L
                towerThroughUtc = 3000L
            }
        assertTrue(cache.writePreview(timing(false, true), 1000L, 2000L) {})
        assertTrue(cache.writePreview(timing(true, false), 1000L, 2000L) {})
        val both = requireNotNull(cache.readPreview(1000L) {})
        assertEquals(4, both.laps.getValue("16").at(2000L)?.position)
        assertEquals(track.at(2000L), both.tracks.getValue("16").at(2000L))
        assertTrue(cache.writePreview(timing(true, false, 1100L), 1000L, 2000L) {})
        assertTrue(requireNotNull(cache.readPreview(1000L) {}).laps.isEmpty())
    }

    @Test
    fun reusesOnlyARecentPreviouslyObservedClock() {
        val saved = ReplayClockAnchor(baseMs = 1_791_719_700_480L, observedAtMs = 1_794_989_000_000L)
        val decoded = requireNotNull(ReplayClockAnchor.read(saved.encode(), saved.observedAtMs + 60_000))
        assertEquals(saved, decoded)
        val sample = ReplayPlayhead(12_000L, decoded.baseMs + 12_000L, -7_000L, cachedVideoClock = true)
        assertEquals(saved.baseMs + 5_000L, sample.utcAt(1))
        assertNull(ReplayClockAnchor.read(saved.encode(), saved.observedAtMs + 8 * 86_400_000L))
        assertNull(ReplayClockAnchor.read(saved.encode(), saved.observedAtMs - 1))
        assertNull(ReplayClockAnchor.read("0/${saved.observedAtMs}", saved.observedAtMs))
    }

    @Test
    fun correctingTheClockMovesAllReplayLookupsTogether() {
        val snapshot = DriverLaps.Snapshot(4, List(3) { null }, List(3) { null }, null, null, false, null, null)
        val history = DriverLaps(longArrayOf(1000), listOf(snapshot), longArrayOf(1200), longArrayOf(1200), intArrayOf(6))
        val shifted = history.shiftedBy(-500)
        assertNull(shifted.at(499))
        assertEquals(300L, shifted.at(1000)?.runningMs)
        assertEquals(7, shifted.lapAt(700))
        assertEquals(700L, shifted.lastCrossing(1000))
        val states = StateLog(longArrayOf(1000), arrayOf(LapState.OUT_LAP)).shiftedBy(-500)
        assertEquals(LapState.UNKNOWN, states.at(499))
        assertEquals(LapState.OUT_LAP, states.at(500))
    }
    @Test fun positionOnlyTransponderDoesNotPoisonMapCache(){
        val cache=ReplayCoreCache(temporary.root,77)
        val driver=mapOf("16" to DriverInfo("16","LEC",42))
        val track=DriverTrack(longArrayOf(1000,2000),floatArrayOf(0f,10f),floatArrayOf(0f,5f),2)
        val core=ReplayCore("2026/Race/","Race",driver,mapOf("16" to track,"0" to track),emptyMap(),
            floatArrayOf(0f,0f,0f,5f,5f,5f,5f,0f),false,1000L,emptyMap(),emptyList())
        assertTrue(cache.writeMap(core){})
        assertEquals(setOf("16"),requireNotNull(cache.readMap{}).tracks.keys)
    }
}
