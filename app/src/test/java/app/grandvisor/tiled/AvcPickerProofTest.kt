package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.tiled.AvcHlsSegments.Group
import app.grandvisor.tiled.AvcHlsSegments.PickerProof
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.FragmentKey
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.InitKey
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.PlaylistKey
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AvcPickerProofTest {
    private var now = 100L
    private val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
    private val scope = cache.scope("agent", "account", "plan")
    private val network = "wifi"
    private val initBytes = byteArrayOf(1, 2, 3)
    private val utc = 1_735_689_600_000_000L
    private val schedule = listOf(Group(0, 2, 300), Group(40_000, 4, 500))
    private fun url(camera: Int) = "https://fixture.invalid/$camera/master"
    private fun init(camera: Int) = InitKey("https://fixture.invalid/$camera/init", 0, 3)
    private fun key(camera: Int) = FragmentKey("https://fixture.invalid/$camera/body", 0, 3,
        "avc1:$camera", 0, 120_000, 0)

    private fun store(camera: Int, digest: String = ClearMediaDigest.digest(initBytes),
                      initNetwork: String = network): FiniteArchiveMetadataReuse.AvcResidency? {
        val source = url(camera)
        val master = HlsPlaylistParser().parse(Uri.parse(source), """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=960x540,FRAME-RATE=50,CODECS="avc1.4d401f"
            video
        """.trimIndent().byteInputStream()) as HlsMultivariantPlaylist
        val media = HlsPlaylistParser(master, null).parse(master.variants.single().url, """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXT-X-MAP:URI="init",BYTERANGE="3@0"
            #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z
            #EXTINF:0.12,
            #EXT-X-BYTERANGE:3@0
            body
            #EXT-X-ENDLIST
        """.trimIndent().byteInputStream()) as HlsMediaPlaylist
        assertTrue(scope.rememberPlaylistUntil(PlaylistKey(source, null), master, 300, true, null, network))
        assertTrue(scope.rememberPlaylistUntil(PlaylistKey(media.baseUri, master), media, 200, true, null, network))
        assertTrue(scope.rememberInitUntil(init(camera), initBytes, 400, networkScope = initNetwork))
        return requireNotNull(scope.rememberAvcPicker(key(camera), byteArrayOf(4, 5, 6), 500, 64,
            requireNotNull(scope.fragmentTicket()), network, master, media, init(camera), digest)).residency
    }

    private fun proof(camera: Int, resident: FiniteArchiveMetadataReuse.AvcResidency,
                      groups: List<Group> = schedule, cadence: Long = 20_000, done: Long = 50) =
        PickerProof(camera, utc, 120_000, cadence, groups, resident, done)

    private fun attest(proofs: List<PickerProof>, start: Long = utc, owner: String = network,
                       requests: Map<Int, String> = mapOf(1 to url(1), 2 to url(2))) =
        AvcHlsSegments.attestPickerGroup(proofs, requests, owner, 51, start, 120_000, 4, 20_000)

    @Test fun fetchedBodiesAreSeparateFromSuccessorAndBoundToTheUnclaimedTurn() {
        val incoming = proof(1, requireNotNull(store(1)))
        val fence = AvcHlsSegments.PickerFence()
        val sizes = mutableListOf(100, 250)
        val variants = listOf("https://fixture.invalid/3/video", "https://fixture.invalid/7/video")
        val ticket = requireNotNull(scope.fragmentTicket())
        val epoch = requireNotNull(scope.avcBodyEpoch(network, ticket, 150))
        fun parent(start: Long) = AvcHlsSegments.Unread(start, utc + start, 120_000, listOf(3, 7))
        val first = parent(0)
        val successor = parent(120_000)
        val turn = requireNotNull(fence.begin(0))
        fence.fetching(turn, first)
        val held = AvcHlsSegments.Fetched(first, sizes, variants, epoch)
        fence.sampled(turn)
        assertNull(fence.fetched(network, Long.MAX_VALUE))
        fence.advance(turn, successor.startUs, successor, held)
        sizes.clear()
        assertEquals(listOf(100, 250), held.bodyBytes)
        assertSame(successor, fence.snapshot())
        assertNull(fence.fetched(network, held.publishedNs - 1))
        assertNull(fence.fetched("mobile", held.publishedNs))
        val task = FutureTask {
            fence.fetched(network, held.publishedNs) === held && held.matches(listOf(incoming))
        }
        synchronized(cache) {
            Thread(task).start()
            assertTrue(task.get(2, TimeUnit.SECONDS))
        }
        assertFalse(held.matches(listOf(proof(3, incoming.resident))))
        val duplicated = AvcHlsSegments.Fetched(first, held.bodyBytes,
            listOf("https://fixture.invalid/1/video", variants.last()), epoch)
        assertFalse(duplicated.matches(listOf(incoming)))
        fence.release(held)
        assertNull(fence.fetched(network, Long.MAX_VALUE))
        assertSame(successor, fence.snapshot())

        val next = requireNotNull(fence.begin(successor.startUs))
        val replacement = AvcHlsSegments.Fetched(successor, held.bodyBytes, variants, epoch)
        fence.sampled(next)
        fence.advance(next, 240_000, null, replacement)
        fence.release(held)
        assertSame(replacement, fence.fetched(network, Long.MAX_VALUE))
        assertFalse(replacement.matches(listOf(incoming)))
        now = 150
        assertNull(fence.fetched(network, Long.MAX_VALUE))
    }

    @Test fun fetchedReceiptRejectsRetirementAndCacheInvalidation() {
        for (reason in listOf("EVICT", "PRESSURE", "OWNER", "RETIRE")) {
            val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
            val scope = cache.scope("agent", "account", "plan")
            assertTrue(scope.rememberInitUntil(init(1), initBytes, 400, networkScope = network))
            val epoch = requireNotNull(scope.avcBodyEpoch(network, requireNotNull(scope.fragmentTicket()), 150))
            val fence = AvcHlsSegments.PickerFence()
            val parent = AvcHlsSegments.Unread(0, utc, 120_000, listOf(3, 7))
            val held = AvcHlsSegments.Fetched(parent, listOf(100, 250), listOf("a", "b"), epoch)
            val turn = requireNotNull(fence.begin(0))
            fence.sampled(turn)
            fence.advance(turn, 120_000, null, held)
            assertSame(held, fence.fetched(network, Long.MAX_VALUE))
            when (reason) {
                "EVICT" -> assertTrue(scope.rememberInitUntil(init(1), initBytes, 400, networkScope = network))
                "PRESSURE" -> cache.constrainMedia(true)
                "OWNER" -> cache.scope("agent", "another", "plan")
                "RETIRE" -> fence.retire()
            }
            assertNull(fence.fetched(network, Long.MAX_VALUE))
        }
    }

    @Test fun everyIncomingGroupMustAgreeAndFitIncludingWireHeader() {
        val first = proof(1, requireNotNull(store(1)))
        val second = requireNotNull(store(2))
        val valid = listOf(first, proof(2, second))
        val baseline = cache.lookupSnapshot()
        val task = FutureTask { attest(valid) }
        // Apply must not block on a concurrent cache writer.
        val group = synchronized(cache) {
            Thread(task).start()
            task.get(2, TimeUnit.SECONDS)
        }
        assertEquals(AvcHlsSegments.PickerGroup(20_000, 2, 4, 1008), group)
        assertTrue(cache.lookupTotals(baseline).values.all { it == 0L })
        assertNull(attest(valid, start = utc + 1))
        assertNull(attest(valid, owner = "mobile"))
        assertNull(attest(valid, requests = mapOf(1 to url(1), 2 to url(2) + "?changed")))
        assertNull(attest(listOf(first)))
        assertNull(attest(listOf(first, first)))
        assertNull(attest(listOf(first, proof(2, second, done = 52))))
        assertNull(attest(listOf(first, proof(2, second, cadence = 40_000))))
        assertNull(attest(listOf(first, proof(2, second, listOf(Group(0, 3, 300), Group(60_000, 3, 500))))))
        assertNull(attest(listOf(first, proof(2, second, listOf(schedule.first(), Group(40_001, 4, 500))))))
        val room = AvcArchiveSamples.inputBytes(4) - 8L - schedule.last().wireBytes
        fun groupAt(size: Long) = attest(listOf(first,
            proof(2, second, listOf(schedule.first(), Group(40_000, 4, size)))))
        assertNotNull(groupAt(room))
        assertNull(groupAt(room + 1))
        now = 200 // The media parent expires first.
        assertNull(attest(valid))
    }

    @Test fun staleOrReplacedPrerequisitesNeverCertifyStoredBytes() {
        assertNull(store(1, digest = "wrong-init"))
        assertNull(store(2, initNetwork = "mobile"))
        val resident = requireNotNull(store(3))
        assertTrue(resident.current(url(3), network))
        assertTrue(scope.rememberInitUntil(init(3), initBytes, 400, networkScope = network))
        assertFalse(resident.current(url(3), network))
        val replaced = requireNotNull(store(4))
        assertTrue(scope.rememberReplayFragment(key(4), byteArrayOf(7, 8, 9), 300, 64,
            requireNotNull(scope.fragmentTicket()), network, false))
        assertFalse(replaced.current(url(4), network))
        val pressured = requireNotNull(store(5))
        cache.constrainMedia(true)
        cache.constrainMedia(false)
        assertFalse(pressured.current(url(5), network))
        val previous = requireNotNull(store(6))
        cache.scope("agent", "other", "plan")
        assertFalse(previous.current(url(6), network))
    }
}
