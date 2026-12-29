package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import org.junit.Assert.*
import org.junit.Test

class DirectorLatencyTest {
    private val pair = DirectorShot(DirectorView.BATTLE_PAIR, listOf("5", "51"), 10_000L)

    @Test fun pairedLiveUsesItsOwnAtlasAndOtherOutputsStayGated() {
        fun observe(live: Boolean = true, paired: Boolean = false, baked: Boolean = false,
                    controller: Boolean = true, independent: Boolean = false, rolling: Boolean = false,
                    editable: Boolean = false) =
            directorObservesOnly(live, independent, rolling, editable, controller, paired, baked)
        assertFalse(observe(paired = true))
        assertTrue(observe())
        assertTrue(observe(independent = true))
        assertTrue(observe(baked = true))
        assertTrue(observe(paired = true, rolling = true))
        assertTrue(observe(controller = false))
        assertFalse(observe(controller = false, independent = true))
        assertFalse(observe(controller = false, rolling = true, editable = true))
        assertFalse(observe(live = false, paired = true))
        assertFalse(observe(live = false, baked = true))
        assertTrue(observe(live = false))
    }

    @Test fun cameraSignalsIncludeNonOvertakeViewsWithoutLoggingEveryTick() {
        val signals = DirectorSignalLog()
        fun sample(epoch: Long = 1L, alerts: Int = 0, moments: Int = 0,
                   shots: List<DirectorShot> = emptyList(), pits: List<DirectorPitVisit> = emptyList(),
                   observe: Boolean = false) = signals.reason(epoch, DirectorMode.AUTO, observe, alerts, moments, shots, pits)
        val incident = listOf(DirectorShot(DirectorView.INCIDENT, listOf("14"), 10_050L))
        val visits = listOf(DirectorPitVisit("12", 10_100L))
        assertNull(sample())
        assertEquals("EVALUATED", sample(shots = incident))
        assertNull(sample(shots = incident))
        assertEquals("EVALUATED", sample(alerts = 1, shots = incident))
        assertEquals("EVALUATED", sample(pits = visits))
        assertNull(sample(pits = visits))
        assertEquals("EVALUATED", sample(pits = visits + DirectorPitVisit("6", 10_200L)))
        assertEquals("OBSERVE_ONLY", sample(shots = listOf(pair), observe = true))
        assertEquals("EVALUATED", sample(epoch = 2, shots = listOf(pair)))
        assertEquals("ALERT_ONLY", sample(alerts = 1))
        assertEquals("NO_ELIGIBLE_SHOT", sample(moments = 1))
    }

    @Test fun confirmedShotsAndAlreadyPreparedPredictionsHaveNoExtraDwell() {
        for (view in DirectorView.entries - DirectorView.CLOSE_BATTLES)
            assertFalse(pair.copy(view = view).needsObservation(10_000, 10_000, 500, prepared = false))
        val preview = pair.copy(view = DirectorView.CLOSE_BATTLES)
        assertTrue(preview.needsObservation(10_499, 10_000, 500, prepared = false))
        assertFalse(preview.needsObservation(10_500, 10_000, 500, prepared = false))
        assertFalse(preview.needsObservation(10_000, 10_000, 500, prepared = true))
    }

    @Test fun aWaitingPairGetsTheNextMediaCutButNeverDisplacesAnImmediateRevealOrAnIncident() {
        val other = DirectorShot(DirectorView.BATTLE_PAIR, listOf("30", "27"), 11_000L)
        val incident = DirectorShot(DirectorView.INCIDENT, listOf("16"), 11_500L)
        val detected = mapOf(pair to 10_000L, other to 11_000L, incident to 11_500L)
        fun choose(at: Long, installed: Set<String> = emptySet(), urgent: Boolean = false, room: Int = 2): DirectorShot? {
            val shots = if (urgent) listOf(incident, pair, other) else listOf(pair, other)
            val candidates = directorCameraCandidates(shots, emptySet(), room) { it }
            return directorWholeShots(candidates, room, canBatch = true, programmeUtc = at,
                prepared = other.drivers::contains, ready = installed::contains, detectedAt = detected::get)
                .firstOrNull()?.first
        }
        assertEquals(other, choose(11_499))
        assertEquals(pair, choose(11_500))
        assertEquals(incident, choose(11_500, urgent = true))
        assertEquals(other, choose(11_500, installed = other.drivers.toSet()))
        // The already-moving member can be revealed without taking a
        // media cut. The waiting pair remains first when none is moving.
        assertEquals(other, choose(11_500, installed = setOf("30")))
        assertNull(choose(11_500, room = 1))
    }

    @Test fun simultaneousPitsShareVerifiedMediaButNeverWaitForAColdEntrant() {
        val visits = listOf("63", "27", "23", "10").map { DirectorPitVisit(it, 1_000) }
        val available = setOf("27", "23", "10")
        val batch = directorPitBatch(visits, emptySet(), available, 4)
        assertEquals(visits.slice(1..2), batch)
        assertEquals(visits.take(1), directorPitBatch(visits, setOf("63"), available, 4))
        assertEquals(batch.take(1), directorPitBatch(visits, emptySet(), available, 1))
        assertTrue(directorPitBatch(visits, emptySet(), available, 0).isEmpty())
        val admission = DirectorPitAdmission()
        admission.observe(1, DirectorPitFrame(visits, emptyMap()), emptySet())
        admission.requested(batch)
        val remaining = DirectorPitFrame(visits - batch.first(), mapOf("27" to 1_400L))
        admission.observe(1, remaining, emptySet())
        assertEquals(listOf("23", "10"), admission.available(remaining, available, 4).map { it.driver })
    }

    @Test fun mixedNineFeedCloseAndImmediateReaddKeepTheExactProgramme() {
        // Build 171 edit 44, seven surviving feeds and a returning pair.
        val labels = listOf("main", "a", "b", "c", "d", "e", "f", "5", "51")
        val ids = labels.indices.toList()
        val overrides = setOf("a", "b", "c")
        val requested = labels.associateWith { if (it in overrides) 540 else 1080 }
        val packed = ArchiveCameraChange.localHeights(requested, overrides)
        val binding = InstalledClearTileBinding(labels, ids.zip(labels))
        assertEquals(540, packed.getValue("main"))
        val feeds = labels.mapIndexed { index, label ->
            val automatic = if (index > 3) 270 else null
            val actual = automatic ?: requested.getValue(label)
            val expected = RetainedArchiveProjection.projectedHeight(
                requested.getValue(label), actual, packed[label], automatic)
            RetainedArchiveProjection.Feed(index, label, expected, actual)
        }
        assertEquals(1080, feeds.first().requestedHeight)
        assertTrue(RetainedArchiveProjection.admitted(binding, 9, feeds.take(7), 540, 540))
        assertTrue(RetainedArchiveProjection.admitted(binding, 9, feeds, 540, 540, restoring = true))
        // A zero-length undo budget dispatches retirement promptly. It cannot
        // invalidate a verified restoration of the still-installed sources.
        val close = RetainedArchiveProjection.adaptiveRetention(1_000, null, 11_461, 1f, 0,
            9, 7, emptyList(), emptyList(), outgoingCount = 2)
        assertEquals(1_000L, close?.retireAtMs)
        val returning = RetainedArchiveProjection.adaptiveRetention(1_160, close?.retireAtMs,
            11_301, 1f, 0, 9, 9, listOf(7,8), listOf(7,8))
        assertNotNull(returning)
        assertNull(returning?.retireAtMs)
        val changed = feeds.toMutableList()
        changed[1] = changed[1].copy(requestedHeight = RetainedArchiveProjection.projectedHeight(720, 540, 720, null))
        assertFalse(RetainedArchiveProjection.admitted(binding, 9, changed, 540, 540, restoring = true))
    }
}
