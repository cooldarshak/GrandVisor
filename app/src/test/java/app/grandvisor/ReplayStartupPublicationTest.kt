package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ReplayStartupPublicationTest {
    private val outline = floatArrayOf(0f, 0f, 8f, 0f, 8f, 8f, 0f, 8f)
    private val drivers = (1..22).associate { "$it" to DriverInfo("$it", "D$it", it) }
    private val tracks = drivers.mapValues { DriverTrack(longArrayOf(1000, 4000),
        floatArrayOf(0f, 1f), floatArrayOf(0f, 1f), 2) }
    private val rows = drivers.mapValues { (number, _) ->
        val row = DriverLaps.Snapshot(number.toInt(), List(3) { null }, List(3) { null },
            null, null, false, null, null)
        DriverLaps(longArrayOf(1000), listOf(row), longArrayOf())
    }

    private fun window(stage: ReplayTimingStage, positions: Map<String, DriverTrack> = tracks,
                       laps: Map<String, DriverLaps> = rows, path: String = "race/", start: Long = 1000,
                       geometry: TrackGeometry = TrackGeometry(outline.copyOf()),
                       corners: List<Corner> = emptyList()) =
        SessionTiming("Race", drivers, positions, emptyMap(), geometry.outline, false, corners,
            start, laps = laps, radioBase = path, geometry = geometry).apply {
            publicationStage = stage
            towerThroughUtc = 4000
            archivePartial = true
        }

    private fun video(utc: Long) = ReplayPlayhead(utc - 1000, utc, 0)

    @Test fun savedWindowReceiptTracksExactAcceptedOwner() {
        val owner = ReplayStartupPublication()
        val saved = window(ReplayTimingStage.SAVED_WINDOW)
        owner.offer(saved, video(1200))
        assertTrue(owner.acceptedSavedWindow(saved))
        val complete = window(ReplayTimingStage.TOPICS).apply {
            positionsIndexed = true; towerIndexed = true
        }
        owner.offer(complete, video(1200))
        assertFalse(owner.acceptedSavedWindow(saved))
        val declined = window(ReplayTimingStage.SAVED_WINDOW)
        owner.offer(declined, video(1200))
        assertFalse(owner.acceptedSavedWindow(declined))
    }

    @Test fun circuitLabelsPublishAtTheSamePausedClockAndClearOnAnotherRace() {
        val owner = ReplayStartupPublication()
        val paused = video(2000)
        val first = owner.offer(window(ReplayTimingStage.TOPICS), paused)
        assertSame(first, owner.at(paused.copy()))
        val corners = listOf(Corner(1, 1f, 0f))
        val updated = window(ReplayTimingStage.TOPICS, geometry = first.geometry, corners = corners).apply {
            positionsIndexed = true
        }
        val published = owner.offer(updated, paused)
        assertSame(first.geometry, published.geometry)
        assertEquals(corners, published.corners)
        assertSame(rows, published.laps)
        assertSame(published, owner.at(paused.copy()))
        assertTrue(owner.offer(window(ReplayTimingStage.TOPICS, path = "another-race/"), paused).corners.isEmpty())
    }

    @Test fun previewGeometryReusesOnlyTheCurrentImmutableOutline() {
        val cache = ReplayPreviewGeometryCache()
        val first = cache.get(outline)
        assertSame(first, cache.get(outline))
        val replacement = outline.copyOf()
        val second = cache.get(replacement)
        assertNotSame(first, second)
        assertSame(replacement, second.outline)
        assertEquals(first.length, second.length, 0f)
        assertSame(second, cache.get(replacement))
        // A different outline replaces rather than accumulating geometry roots.
        assertNotSame(first, cache.get(outline))
    }

    @Test fun savedRowsSurvivePositionOnlyPublicationsAtThePlayhead() {
        val owner = ReplayStartupPublication()
        val saved = window(ReplayTimingStage.SAVED_WINDOW)
        val first = owner.offer(saved, video(1200))
        assertEquals(22, first.laps.size)
        val positions = window(ReplayTimingStage.TOPICS, laps = emptyMap())
        repeat(2) {
            val visible = owner.offer(positions, video(2000))
            assertSame(first.geometry, visible.geometry)
            assertSame(rows, visible.laps)
            assertSame(tracks, visible.tracks)
        }
        assertSame(rows, owner.at(video(3000))!!.laps)
        val newRows = rows - "22"
        assertSame(newRows, owner.offer(window(ReplayTimingStage.TOPICS, laps = newRows), video(3000)).laps)
        val core = window(ReplayTimingStage.CORE)
        assertSame(core, owner.offer(core, video(3500)))
        assertNull(owner.at(video(3500)))
    }

    @Test fun coldTopicsDoNotBlinkBetweenIndependentCoveredPanels() {
        val owner = ReplayStartupPublication()
        owner.offer(window(ReplayTimingStage.TOPICS, positions = emptyMap()), video(1200))
        val both = owner.offer(window(ReplayTimingStage.TOPICS, laps = emptyMap()), video(2000))
        assertSame(rows, both.laps)
        assertSame(tracks, both.tracks)
        val empty = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap()).apply {
            positionsIndexed = true; towerIndexed = true
        }
        assertTrue(owner.offer(empty, video(2000)).laps.isEmpty())
        assertTrue(owner.at(video(2000))!!.tracks.isEmpty())
    }

    @Test fun seekGapSessionSwitchAndAuthoritativeEmptyNeverBorrowOldRows() {
        val owner = ReplayStartupPublication()
        owner.offer(window(ReplayTimingStage.SAVED_WINDOW), video(2000))
        assertTrue(owner.at(video(9000))!!.laps.isEmpty())
        assertEquals(22, owner.at(video(2000))!!.laps.size)
        val gap = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap()).apply {
            positionsIndexed = true
            towerIndexed = true
        }
        assertTrue(owner.offer(gap, video(2000)).tracks.isEmpty())
        assertTrue(owner.at(video(2000))!!.laps.isEmpty())
        val next = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap(), "other/")
        assertTrue(owner.offer(next, video(2000)).laps.isEmpty())
        assertSame(next.geometry, owner.at(video(2000))!!.geometry)
    }

    @Test fun provisionalClockKeepsCorrectedTowerAndAcceptsAbsolutePositions() {
        val owner = ReplayStartupPublication()
        val estimate = ReplayPlayhead(1_000L, null, 0L)
        val saved = window(ReplayTimingStage.SAVED_WINDOW)
        val first = owner.offer(saved, estimate)
        val newerPositions = tracks - "22"
        val provisional = window(ReplayTimingStage.TOPICS, newerPositions, rows - "22", start = 60_000L)
        val visible = owner.offer(provisional, estimate)
        assertEquals(saved.startUtcMs, visible.startUtcMs)
        assertSame(rows, visible.laps)
        assertSame(newerPositions, visible.tracks)
        assertSame(first.geometry, visible.geometry)
        assertTrue(owner.at(video(60_000L))!!.laps.isEmpty())
        val corrected = window(ReplayTimingStage.CORE, newerPositions, rows - "22")
        assertSame(corrected, owner.offer(corrected, estimate))
    }

    @Test fun correctedCachedMapClockSurvivesProvisionalTowerAndRapidSeeks() {
        val owner = ReplayStartupPublication()
        val corrected = window(ReplayTimingStage.TOPICS, laps = emptyMap()).apply {
            positionsIndexed = true
            previewMapClockUtc = 1000
        }
        val estimate = ReplayPlayhead(1_000L, null, 0L)
        assertSame(tracks, owner.offer(corrected, estimate).tracks)
        val provisional = window(ReplayTimingStage.TOPICS, positions = emptyMap(), start = 60_000L).apply {
            towerIndexed = true
            previewTowerClockUtc = 60_000L
        }
        val visible = owner.offer(provisional, estimate)
        assertEquals(1000L, visible.startUtcMs)
        assertSame(tracks, visible.tracks)
        assertTrue(visible.laps.isEmpty())
        assertTrue(owner.at(video(9000))!!.laps.isEmpty())
        assertSame(tracks, owner.at(video(2000))!!.tracks)
        val updated = window(ReplayTimingStage.TOPICS, positions = emptyMap()).apply {
            towerIndexed = true
            previewTowerClockUtc = 1000L
        }
        assertSame(rows, owner.offer(updated, estimate).laps)
        assertSame(tracks, owner.at(estimate)!!.tracks)
    }

    @Test fun authoritativeEmptyTopicsCannotResurrectSavedDataAfterRetry() {
        val owner = ReplayStartupPublication()
        owner.offer(window(ReplayTimingStage.SAVED_WINDOW), video(2000))
        owner.offer(window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap()).apply {
            positionsIndexed = true
            towerIndexed = true
        }, video(2000))
        val retry = window(ReplayTimingStage.TOPICS, tracks, rows - "22")
        val visible = owner.offer(retry, video(2000))
        assertTrue(visible.tracks.isEmpty())
        assertTrue(visible.laps.isEmpty())
        assertTrue(owner.at(video(9000))!!.tracks.isEmpty())
        assertTrue(owner.at(video(2000))!!.laps.isEmpty())
    }

    @Test fun temporaryPositionGapDoesNotDropClockCoveredStandings() {
        val owner = ReplayStartupPublication()
        val sparse = DriverTrack(longArrayOf(1_000L, 15_000L), floatArrayOf(1f, 2f), floatArrayOf(1f, 2f), 2)
        val visible = owner.offer(window(ReplayTimingStage.SAVED_WINDOW, mapOf("1" to sparse)), video(6_000L))
        assertTrue(visible.tracks.isEmpty())
        assertSame(rows, visible.laps)
        assertTrue(owner.at(video(16_000L))!!.laps.isEmpty())
    }

    @Test fun independentSavedTowerCoverageSurvivesMapEndButNeverBeyondTowerEnd() {
        val owner = ReplayStartupPublication()
        val saved = window(ReplayTimingStage.SAVED_WINDOW).apply {
            previewTowerFromUtc = 1000L
            towerThroughUtc = 9000L
        }
        val visible = owner.offer(saved, video(6000L))
        assertTrue(visible.tracks.isEmpty())
        assertSame(rows, visible.laps)
        assertEquals(9000L, visible.towerThroughUtc)
        assertEquals(1000L, visible.previewTowerFromUtc)
        assertTrue(owner.at(video(9001L))!!.laps.isEmpty())
        assertTrue(owner.at(video(999L))!!.laps.isEmpty())
        assertSame(rows, owner.at(video(8000L))!!.laps)
    }

    @Test fun coldPanelCoverageSurvivesTemporarySeekGapWithoutInventingData() {
        val owner = ReplayStartupPublication()
        owner.offer(window(ReplayTimingStage.TOPICS, positions = emptyMap()), video(2000))
        owner.offer(window(ReplayTimingStage.TOPICS, laps = emptyMap()), video(2000))
        assertTrue(owner.at(video(9000))!!.tracks.isEmpty())
        assertTrue(owner.at(video(9000))!!.laps.isEmpty())
        assertSame(tracks, owner.at(video(2000))!!.tracks)
        assertSame(rows, owner.at(video(2000))!!.laps)
        val authoritative = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap()).apply {
            positionsIndexed = true; towerIndexed = true
        }
        owner.offer(authoritative, video(2000))
        assertTrue(owner.at(video(2000))!!.tracks.isEmpty())
        assertTrue(owner.at(video(2000))!!.laps.isEmpty())
    }

    @Test fun rollingPositionWindowPreservesInterpolationAndRejectsRealGaps() {
        val builder = TrackBuilder()
        for (time in 0L..100_000L step 1_000L) builder.add(time, time.toFloat(), 2f * time)
        builder.add(120_000L, 120_000f, 240_000f)
        val full = builder.build()
        val window = builder.previewWindow(30_500L, 90_500L, SpeedTimestampPool())!!
        assertEquals(30_000L, window.startMs)
        assertEquals(91_000L, window.endMs)
        for (time in 30_500L..90_500L step 250L) {
            assertEquals(full.at(time), window.at(time))
            assertEquals(full.hasPositionAt(time), builder.hasPositionAt(time))
        }
        assertFalse(builder.hasPositionAt(110_000L))
        assertNull(builder.previewWindow(130_000L, 150_000L, SpeedTimestampPool()))
        builder.add(121_000L, 121_000f, 242_000f)
        assertEquals(full.at(90_500L), window.at(90_500L))
    }

    @Test fun compactArchivePreservesOldReadersAndEverySeekSample() {
        val builder = TrackBuilder()
        repeat(100) { builder.add(it.toLong(), it.toFloat(), 2f * it) }
        val prefix = builder.build()
        val finished = builder.finishArchive()
        assertEquals(100, finished.t.size)
        assertNotSame(prefix.t, finished.t)
        for (at in 0L until 100) assertEquals(prefix.at(at), finished.at(at))
    }

    @Test fun compactIncomingTowerDoesNotClaimCoverageFromItsOldPredecessor() {
        val owner = ReplayStartupPublication()
        val saved = window(ReplayTimingStage.SAVED_WINDOW).apply {
            previewTowerFromUtc = 1000L
            towerThroughUtc = 3000L
        }
        owner.offer(saved, video(1500L))
        val newer = window(ReplayTimingStage.TOPICS, laps = rows - "22").apply {
            previewTowerFromUtc = 2500L
            towerThroughUtc = 9000L
        }
        assertSame(newer.laps, owner.offer(newer, video(2600L)).laps)
        assertSame(saved.laps, owner.at(video(2000L))!!.laps)
        assertSame(newer.laps, owner.at(video(6000L))!!.laps)
        assertTrue(owner.at(video(9001L))!!.laps.isEmpty())
        assertTrue(owner.at(video(999L))!!.laps.isEmpty())
    }
    @Test fun oneHundredMixedSeeksKeepOnlyIndependentCoveredPanels() {
        val owner=ReplayStartupPublication()
        val saved=window(ReplayTimingStage.SAVED_WINDOW).apply {
            previewTowerFromUtc=1000L
            towerThroughUtc=9000L
        }
        owner.offer(saved,video(2000))
        repeat(100) { step ->
            val utc=when(step%5) {
                0 -> 2000L
                1 -> 6000L
                2 -> 9001L
                3 -> 999L
                else -> 3000L
            }
            val visible=owner.at(video(utc))!!
            assertEquals(step.toString(), utc in 1000L..4000L,visible.tracks.isNotEmpty())
            assertEquals(step.toString(), utc in 1000L..9000L,visible.laps.isNotEmpty())
        }
        owner.offer(window(ReplayTimingStage.TOPICS,emptyMap(),emptyMap()).apply {
            positionsIndexed=true
            towerIndexed=true
        },video(2000))
        repeat(100) { step ->
            val visible=owner.at(video(if(step%2==0) 2000 else 6000))!!
            assertTrue(visible.tracks.isEmpty())
            assertTrue(visible.laps.isEmpty())
        }
    }

    @Test fun retryOfIncompleteArchiveRetainsOnlyCoveredPanelsUntilNewDataArrives() {
        val owner = ReplayStartupPublication()
        owner.offer(window(ReplayTimingStage.TOPICS), video(2000))
        val retry = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap())
        assertSame(tracks, owner.offer(retry, video(2000)).tracks)
        assertSame(rows, owner.at(video(2000))!!.laps)
        assertTrue(owner.at(video(9000))!!.tracks.isEmpty())
        assertTrue(owner.at(video(9000))!!.laps.isEmpty())
        assertSame(tracks, owner.at(video(3000))!!.tracks)
        val nextRace = window(ReplayTimingStage.TOPICS, emptyMap(), emptyMap(), path = "new-race/")
        assertTrue(owner.offer(nextRace, video(3000)).tracks.isEmpty())
        assertTrue(owner.at(video(3000))!!.laps.isEmpty())
    }
}
