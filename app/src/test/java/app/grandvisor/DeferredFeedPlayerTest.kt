package app.grandvisor

import androidx.media3.common.C
import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.tiled.AvcHlsSegments
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 36])
class DeferredFeedPlayerTest {
    private fun descriptor() = FeedPlayer(RuntimeEnvironment.getApplication(),
        PlayInfo("https://127.0.0.1:1/unused.mpd", null, "DASH"),
        "", "", "Pitwall-test", false, false, "en", startWithVideo = false,
        deferClearOrdinaryPrepare = true, descriptorOnly = true)

    @Test fun warmWindowMustBelongToTheCurrentAvcDecoderAndPrecedeApply() {
        val cameras = (1..2).map { id ->
            val feed = descriptor()
            AvcCamera(Tile(id, 42L, Channel("Camera", id), feed), feed, id)
        }
        try {
            val source = """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:2
                #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:2,
                first.m4s
                #EXTINF:2,
                second.m4s
                #EXT-X-ENDLIST
            """.trimIndent()
            val programme = HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/race.m3u8"),
                source.byteInputStream()) as HlsMediaPlaylist
            val evidence = AvcHandoffEvidence()
            val owner = Any()
            assertTrue(evidence.begin(owner))
            for (phase in listOf(AvcHandoffEvidence.Phase.OVERLAP, AvcHandoffEvidence.Phase.HANDOFF,
                AvcHandoffEvidence.Phase.SINGLE_ACTIVE)) assertTrue(evidence.move(owner, phase))
            evidence.bind(owner, cameras, 1, 1f, cadenceUs = 20_000)
            val fence = AvcHlsSegments.PickerFence()
            val startUs = 2_000_000L
            val turn = requireNotNull(fence.begin(startUs))
            fence.fetching(turn, AvcHlsSegments.Unread(startUs, programme.startTimeUs + startUs, startUs, listOf(1, 2)))
            val published = requireNotNull(fence.snapshot()).publishedNs
            val network = DefaultNetworkEpochReducer.Snapshot(1L, true, 1L)
            fun read(epoch: Long = 1L, speed: Float = 1f, generation: Long = 9L, position: Long = 1500,
                     handler: Long = published, activeNetwork: DefaultNetworkEpochReducer.Snapshot = network) =
                evidence.pickerWindow(epoch, speed, generation, position, handler, activeNetwork)
            evidence.bindPickerFence(Any(), 9L, network, programme, fence)
            assertNull(read())
            evidence.bindPickerFence(owner, 9L, network, programme, fence)
            assertNull(read(handler = published - 1))
            assertNull(read(generation = 8L))
            assertNull(read(epoch = 2L))
            assertNull(read(speed = 1.5f))
            assertNull(read(position = 2000))
            assertNull(read(activeNetwork = network.copy(generation = 2L)))
            val (ownerPlaylist, window) = requireNotNull(read())
            assertSame(programme, ownerPlaylist)
            assertEquals(2000L, window.positionMs)
            assertEquals(programme.startTimeUs + startUs, window.programmeStartUs)
            fence.sampled(turn)
            assertNull(read(handler = Long.MAX_VALUE))
        } finally {
            cameras.forEach { it.feed.release() }
        }
    }

    @Test fun restoringTheOriginalCameraListAfterProjectionRequiresANewSurface() {
        val cameras = (1..3).map { id ->
            val feed = descriptor()
            AvcCamera(Tile(id, 42L, Channel("Camera", id), feed), feed, id)
        }
        val reopened = cameras.first().let { programme ->
            listOf(programme) + cameras.drop(1).map { camera ->
                val feed = descriptor()
                AvcCamera(Tile(camera.channel + cameras.size, 42L, Channel("Camera", camera.channel), feed), feed, camera.channel)
            }
        }
        try {
            val evidence = AvcHandoffEvidence()
            val owner = Any()
            val identity = AvcSurfaceIdentity()
            fun key(next: List<AvcCamera>) = evidence.retainedSurface(next, 1, 1f)
            val initial = identity.next(cameras, retaining = key(cameras) != null)
            identity.commit(cameras, initial)
            assertTrue(evidence.begin(owner, cameras.map { it.channel }))
            for (phase in listOf(AvcHandoffEvidence.Phase.OVERLAP, AvcHandoffEvidence.Phase.HANDOFF,
                AvcHandoffEvidence.Phase.SINGLE_ACTIVE)) assertTrue(evidence.move(owner, phase))
            evidence.bind(owner, cameras, 1, 1f, cadenceUs = 20_000)
            assertEquals(20_000L, evidence.verifiedCadenceUs(1, 1f))
            assertEquals(0L, evidence.verifiedCadenceUs(2, 1f))
            assertEquals(0L, evidence.verifiedCadenceUs(1, 1.5f))
            val programme = listOf(cameras.first())
            assertTrue(evidence.project(owner, programme, graceMs = 10_000, canRetain = { true }) { true })
            identity.commit(programme, initial)
            assertSame(cameras, key(cameras))
            assertEquals(initial, identity.next(cameras, retaining = key(cameras) != null))
            assertFalse(evidence.project(owner, reopened, graceMs = 0, canRetain = { true },
                claimRestored = { false }) { true })
            assertSame(cameras, key(reopened))
            assertTrue(evidence.project(owner, reopened, graceMs = 0, canRetain = { true }) { true })
            assertTrue(evidence.project(owner, programme, graceMs = 10_000, canRetain = { true }) { true })
            assertTrue(evidence.project(owner, cameras, graceMs = 0, canRetain = { true }) { true })
            identity.commit(cameras, initial)
            val subset = listOf(cameras.first(), cameras.last())
            assertSame(cameras, key(subset))
            assertNull(evidence.retainedSurface(subset, 2, 1f))
            assertNull(evidence.retainedSurface(subset, 1, 1.5f))
            assertEquals(initial, identity.next(subset, retaining = key(subset) != null))
            assertFalse(evidence.project(Any(), subset, graceMs = 0, canRetain = { true }) { true })
            assertTrue(evidence.project(owner, subset, graceMs = 0, canRetain = { true }) { true })
            identity.commit(subset, initial)
            assertFalse(evidence.project(owner, cameras, graceMs = 0, canRetain = { true }) { true })
            assertNull(key(cameras))
            val restored = identity.next(cameras, retaining = key(cameras) != null)
            assertNotEquals(initial, restored)
            assertEquals(restored, identity.next(cameras, retaining = key(cameras) != null))
            identity.commit(cameras, restored)
            assertEquals(restored, identity.next(cameras, retaining = key(cameras) != null))
            assertTrue(cameras.all { it.feed.playerOrNull == null })
        } finally {
            (cameras + reopened).distinctBy { it.feed }.forEach { it.feed.release() }
        }
    }

    @Test fun expansionKeepsOriginalSurfaceAndPublishesOnlyForTheCurrentOwner() {
        val cameras = (1..4).map { id ->
            val feed = descriptor()
            AvcCamera(Tile(id, 42L, Channel("Camera", id), feed), feed, id)
        }
        try {
            val root = cameras.take(2)
            val expanded = cameras.take(3)
            val evidence = AvcHandoffEvidence()
            val owner = Any()
            assertTrue(evidence.begin(owner))
            for (phase in listOf(AvcHandoffEvidence.Phase.OVERLAP, AvcHandoffEvidence.Phase.HANDOFF,
                AvcHandoffEvidence.Phase.SINGLE_ACTIVE)) assertTrue(evidence.move(owner, phase))
            evidence.bind(owner, root, 1, 1f, cadenceUs = 20_000, capacity = 3)
            assertSame(root, evidence.retainedSurface(expanded, 1, 1f))
            assertSame(root, evidence.whilePreparingLayout(expanded, 1, 1f))
            assertNull(evidence.retainedSurface(cameras, 1, 1f))
            assertFalse(evidence.changeAtBoundary(Any(), expanded, emptyMap()))
            assertTrue(evidence.changeAtBoundary(owner, expanded, emptyMap()))
            assertSame(root, evidence.retainedSurface(expanded, 1, 1f))
            assertFalse(evidence.canChangeAtBoundary(cameras, 1, 1f))
            assertNull(evidence.whilePreparingLayout(expanded, 2, 1f))
        } finally {
            cameras.forEach { it.feed.release() }
        }
    }

    @Test fun replacementUsesReservedSlotAndKeepsTheOriginalProgrammeSurface() {
        val cameras = (1..3).map { id ->
            val feed = descriptor()
            AvcCamera(Tile(id, 42L, Channel("Camera", id), feed), feed, id)
        }
        try {
            val root = cameras.take(2)
            val replacement = listOf(cameras[0], cameras[2])
            val evidence = AvcHandoffEvidence()
            val owner = Any()
            assertTrue(evidence.begin(owner))
            for (phase in listOf(AvcHandoffEvidence.Phase.OVERLAP, AvcHandoffEvidence.Phase.HANDOFF,
                AvcHandoffEvidence.Phase.SINGLE_ACTIVE)) assertTrue(evidence.move(owner, phase))
            evidence.bind(owner, root, 1, 1f, cadenceUs = 20_000, canReplace = true)
            assertSame(root, evidence.retainedSurface(replacement, 1, 1f))
            assertFalse(evidence.canChangeAtBoundary(replacement.reversed(), 1, 1f))
            assertFalse(evidence.canChangeAtBoundary(replacement, 2, 1f))
            assertFalse(evidence.canChangeAtBoundary(listOf(root[0], root[1].copy(feed = cameras[2].feed)), 1, 1f))
            assertTrue(evidence.changeAtBoundary(owner, replacement, emptyMap()))
            assertSame(root, evidence.retainedSurface(replacement, 1, 1f))
        } finally {
            cameras.forEach { it.feed.release() }
        }
    }

    @Test fun parkedDescriptorDoesNotAllocateAndReleaseIsTerminal() {
        val feed = descriptor()
        assertTrue(feed.isDescriptorOnly)
        assertFalse(feed.hasSourceResources)
        assertNull(feed.playerOrNull)
        feed.setAudible(false)
        feed.setProtectedCompositionVideoRole(false, 1, 1)
        feed.setBaseSpeed(1.25f)
        feed.refresh()
        feed.suspendForArchiveComposition()
        assertTrue(feed.isParkedArchiveProgramme)
        assertTrue(feed.deferredClearOrdinarySource)
        assertNull(feed.playerOrNull)
        feed.release()
        feed.release()
        assertFalse(feed.hasSourceResources)
        assertNull(feed.playerOrNull)
        assertFalse(feed.isDescriptorOnly)
    }

    @Test fun diagnosticsNeverMaterializeOrDereferenceDescriptor() {
        val feed=descriptor()
        try {
            feed.logPlaybackSample()
            assertUnmaterializedDiagnostics(feed, "DESCRIPTOR_ONLY")
            assertTrue(feed.isDescriptorOnly)
            assertNull(feed.playerOrNull)
        }finally{feed.release()}
        feed.logPlaybackSample()
        assertUnmaterializedDiagnostics(feed, "RETIRED")
        assertNull(feed.playerOrNull)
    }

    @Test fun legacyPlanJAdmissionDoesNotInspectAnAbsentPlayer() {
        val feed=descriptor()
        try {
            val tile=Tile(7,123L,Channel("Onboard",42),feed)
            assertFalse(PlanJAutoBenchmark.hasLiveMaterializedPlayer(listOf(tile)))
            assertTrue(feed.isDescriptorOnly)
            assertNull(feed.playerOrNull)
        } finally { feed.release() }
    }

    @Test fun planJDescriptorEvidenceKeepsSourceAndGeometryButNoFabricatedPlayer() {
        val feed=descriptor()
        try {
            val tile=Tile(7,123L,Channel("Onboard",42),feed).apply{
                x=100f;y=20f;w=320f;h=180f
                protectedCompositionHidden=true
            }
            val row=PlanJPlaybackEvidence.feedRow(3,tile,VideoQuality.P720,1280 to 720)
            assertTrue(row.getBoolean("descriptorOnly"))
            assertEquals(3,row.getInt("index"))
            assertEquals(123L,row.getLong("contentId"))
            assertEquals(42,row.getInt("channelId"))
            assertEquals(System.identityHashCode(feed),row.getInt("feedOwner"))
            assertEquals(VideoQuality.P720.name,row.getString("requested"))
            assertEquals(1280,row.getInt("actualWidth"))
            assertEquals(720,row.getInt("actualHeight"))
            assertTrue(row.getBoolean("hidden"))
            assertEquals(320.0,row.getJSONArray("geometry").getDouble(2),0.0)
            assertEquals(0,row.getInt("activeDecoders"))
            for(key in listOf("playerOwner","counterOwner","codedWidth","codedHeight","codedFps",
                "codedBitrate","playing","state","bufferedDurationMs","rendered","skipped","dropped")) {
                assertTrue("Missing null evidence for $key",row.has(key)&&row.isNull(key))
            }
            assertNull(feed.playerOrNull)
            // The same row helper must also retain real Media3 owner/state
            // evidence after demand, without confusing it with the descriptor.
            feed.materializeDeferredSource(500L,false,false)
            val player=requireNotNull(feed.playerOrNull)
            val materialized=PlanJPlaybackEvidence.feedRow(3,tile,VideoQuality.P720,null)
            assertFalse(materialized.getBoolean("descriptorOnly"))
            assertEquals(System.identityHashCode(player),materialized.getInt("playerOwner"))
            assertEquals(player.isPlaying,materialized.getBoolean("playing"))
            assertEquals(player.playbackState,materialized.getInt("state"))
            assertEquals(player.totalBufferedDuration,materialized.getLong("bufferedDurationMs"))
            assertTrue(materialized.isNull("actualWidth"))
        }finally{feed.release()}
    }

    private fun assertUnmaterializedDiagnostics(feed: FeedPlayer, scope: String) {
        feed.refresh()
        assertNull(feed.wallClockMs())
        assertNull(feed.windowStartMs())
        assertFalse(feed.participatesInClockSync)
        assertEquals(0, feed.renderedVideoFrames)
        assertTrue(feed.compositionPlaybackEvidence().contains("scope=$scope"))
        val programme = feed.planSProgrammeEvidence("English", false, false)
        assertEquals(scope, programme.getString("scope"))
        assertEquals("UNVERIFIED", programme.getString("verdict"))
    }

    @Test fun deferredSettingsAreAppliedWhenMaterialized() {
        val feed = descriptor()
        try {
            feed.setCaptions(true, "fr")
            feed.setVideoQuality(VideoQuality.P720)
            feed.setBaseSpeed(1.25f)
            assertNull(feed.playerOrNull)
            feed.materializeDeferredSource(500L, playWhenReady = false, enableVideo = false)
            assertTrue(feed.hasSourceResources)
            val player = requireNotNull(feed.playerOrNull)
            assertEquals(listOf("fr"), player.trackSelectionParameters.preferredTextLanguages)
            assertFalse(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            assertEquals(720, player.trackSelectionParameters.maxVideoHeight)
            assertEquals(1.25f, player.playbackParameters.speed, 0f)
        } finally { feed.release() }
    }

    @Test fun descriptorProgrammeWarmKeepsEveryTrackDisabledUntilHandoff() {
        val feed=descriptor()
        try {
            feed.setAudible(true)
            feed.setCaptions(true,"fr")
            feed.setBaseSpeed(1.25f)
            assertNull(feed.playerOrNull)
            feed.warmParkedArchiveProgramme(500L)
            val player=requireNotNull(feed.playerOrNull)
            assertEquals(1,player.mediaItemCount)
            assertFalse(player.playWhenReady)
            assertEquals(0f,player.volume,0f)
            for(type in listOf(C.TRACK_TYPE_VIDEO,C.TRACK_TYPE_AUDIO,C.TRACK_TYPE_TEXT))
                assertTrue(type in player.trackSelectionParameters.disabledTrackTypes)
            assertEquals(1.25f,player.playbackParameters.speed,0f)
            // Mirror the admitted rolling handoff: apply audible owner and caption
            // preference after the old scene has relinquished ownership.
            feed.setAudible(true)
            feed.setCaptions(true,"fr")
            assertFalse(C.TRACK_TYPE_AUDIO in player.trackSelectionParameters.disabledTrackTypes)
            assertFalse(C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes)
            assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
            assertEquals(listOf("fr"),player.trackSelectionParameters.preferredTextLanguages)
            assertEquals(1f,player.volume,0f)
        }finally{feed.release()}
    }

    @Test fun explicitFallbackMaterializesOnceWithTracksDisabled() {
        val feed = descriptor()
        try {
            feed.materializeDeferredSource(500L, playWhenReady = false, enableVideo = false)
            val player = requireNotNull(feed.playerOrNull)
            assertFalse(feed.isDescriptorOnly)
            assertFalse(feed.deferredClearOrdinarySource)
            assertEquals(1, player.mediaItemCount)
            assertFalse(player.playWhenReady)
            assertTrue(C.TRACK_TYPE_VIDEO in player.trackSelectionParameters.disabledTrackTypes)
            assertTrue(C.TRACK_TYPE_AUDIO in player.trackSelectionParameters.disabledTrackTypes)
            assertThrows(IllegalStateException::class.java) {
                feed.materializeDeferredSource(500L, false, false)
            }
            assertSame(player, feed.playerOrNull)
        } finally { feed.release() }
        assertUnmaterializedDiagnostics(feed, "RETIRED")
    }
}
