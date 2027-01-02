package app.grandvisor.cast.local

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.DecoderReuseEvaluation
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiverReplayWindowTest {
    @Test fun manifestJoinChecksOriginalOwnerAtAdmissionAndCompletion() = runBlocking {
        val ready = ReceiverManifestSignal()
        ready.publish()
        ready.finish()
        assertTrue(ready.joinWithin(0) { true })
        assertFalse(ready.joinWithin(0) { false })
        val pending = ReceiverManifestSignal()
        assertFalse(pending.joinWithin(0) { true })
        assertFalse(pending.joinWithin(1) { true })
        assertTrue(pending.pending)
        var sameLoad = true
        val crossed = async(start = CoroutineStart.UNDISPATCHED) { pending.joinWithin(5000) { sameLoad } }
        val current = async(start = CoroutineStart.UNDISPATCHED) { pending.joinWithin(5000) { true } }
        assertFalse(current.isCompleted)
        sameLoad = false
        pending.publish()
        assertFalse(crossed.await())
        assertTrue(current.await())
        val discarded = ReceiverManifestSignal()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { discarded.joinWithin(5000) { true } }
        discarded.finish()
        discarded.publish()
        assertFalse(waiting.await())
    }

    @Test fun ordinaryStartupOverlapsVideoAndMissingMapAndReusesAudioMap() = runBlocking {
        val opened = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val bodyStarted = java.util.concurrent.CountDownLatch(1)
        val network = DataSource.Factory {
            val body = ByteArrayDataSource(ByteArray(16))
            object : DataSource by body {
                override fun open(dataSpec: DataSpec): Long {
                    val name = requireNotNull(dataSpec.uri.lastPathSegment)
                    opened.add(name)
                    if (name == "v1.m4s") bodyStarted.countDown()
                    if (name == "init.mp4") assertTrue("Video blocked on the missing initializer",
                        bodyStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return body.open(dataSpec)
                }
            }
        }
        val manifest = manifest()
        ReceiverReplayStartup { 0L }.use { cache ->
            val audio = Uri.parse("https://example.test/audio-init.mp4")
            cache.prepareArchiveResources(ReceiverReplayStartup.ArchiveStartup(setOf(audio), null), network, null) { 0 }
            assertTrue(cache.resident(audio))
            cache.prepare(manifest, 10_000L, 15_000L, 0, network)
            assertTrue(cache.coversCut(manifest, 10_000L, 15_000L, 0))
            cache.prepare(manifest, 10_000L, 15_000L, 0, network)
            assertEquals(4, opened.size)
            assertEquals(4, opened.distinct().size)
            assertEquals(64, cache.seal())
            cache.prepare(manifest, 10_000L, 16_000L, 0, network)
            assertEquals(4, opened.size)
        }
    }

    @Test fun ordinaryStartupNeverReportsAnAliasedOrRedirectedResourceAsAWholeCut() = runBlocking {
        val changed = Uri.parse("https://example.test/other.m4s")
        val aliased = DashManifestParser().parse(Uri.parse("https://example.test/manifest.mpd"),
            manifestXml().replace("v1.m4s", "a1.m4s").byteInputStream())
        val network = DataSource.Factory {
            val source = ByteArrayDataSource(ByteArray(8))
            object : DataSource by source {
                override fun getUri(): Uri? = if (source.uri?.lastPathSegment == "v1.m4s") changed else source.uri
            }
        }
        ReceiverReplayStartup { 0L }.use { cache ->
            cache.prepare(aliased, 10_000L, 15_000L, 0, network)
            assertFalse(cache.coversCut(aliased, 10_000L, 15_000L, 0))
            val original = manifest()
            cache.prepare(original, 10_000L, 15_000L, 0, network)
            assertFalse(cache.coversCut(original, 10_000L, 15_000L, 0))
            assertEquals(24, cache.seal())
        }
    }

    @Test fun explicitWorkWinsAndRetargetCannotRestartTheReceiverBudget() {
        assertFalse(ReceiverReplayWindow.mayReplace(true,false))
        assertTrue(ReceiverReplayWindow.mayReplace(true,null))
        assertTrue(ReceiverReplayWindow.mayReplace(true,true))
        assertTrue(ReceiverReplayWindow.mayReplace(false,false))
        assertTrue(ReceiverReplayWindow.mayReplace(false,true))
        assertEquals(350L,ReceiverReplayWindow.remainingOptionalMs(100,200,350))
        assertEquals(1L,ReceiverReplayWindow.remainingOptionalMs(100,799,350))
        assertEquals(0L,ReceiverReplayWindow.remainingOptionalMs(100,800,350))
        assertEquals(0L,ReceiverReplayWindow.remainingOptionalMs(100,99,350))
    }

    @Test fun pairedArchiveStagesOnlyTheLocalMapsAndVideoAtTheRequestedPosition() = runBlocking {
        val entry = Uri.parse("https://example.test/p/lease/master.m3u8")
        val audio = "a-0123456789abcdef01234567"
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Programme",DEFAULT=YES,URI="audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS="hvc1.1.6.L120,mp4a.40.2",AUDIO="audio"
            video.m3u8
        """.trimIndent()
        fun playlist(map: String, first: String, second: String) = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MAP:URI="$map"
            #EXTINF:1.92,
            $first
            #EXTINF:1.92,
            $second
            #EXT-X-ENDLIST
        """.trimIndent()
        val videoPlaylist = playlist("init.mp4", "s-0.m4s", "s-1.m4s")
        val resources = mutableMapOf("master.m3u8" to master, "video.m3u8" to videoPlaylist,
            "audio.m3u8" to playlist(audio, audio, audio), audio to "init audio", "init.mp4" to "init video",
            "s-0.m4s" to "before the cut", "s-1.m4s" to "at the cut")
        val opened = java.util.Collections.synchronizedList(mutableListOf<String>())
        var beforeRead: (String) -> Unit = {}
        val factory = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(byteArrayOf(1)) {
                private var source = ByteArrayDataSource(byteArrayOf(1))
                override fun open(dataSpec: DataSpec): Long {
                    val name = requireNotNull(dataSpec.uri.lastPathSegment)
                    opened.add(name)
                    beforeRead(name)
                    source = ByteArrayDataSource(resources.getValue(name).encodeToByteArray())
                    return source.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = source.read(buffer, offset, length)
                override fun getUri(): Uri? = source.uri
                override fun close() = source.close()
            }
        }
        ReceiverReplayStartup { 0L }.use { cache ->
            val startup = requireNotNull(cache.prepareArchiveHls(entry, factory) { 1_920L })
            assertEquals(setOf(audio, "init.mp4"), startup.initializers.map { it.lastPathSegment }.toSet())
            val video = requireNotNull(startup.video)
            assertEquals("s-1.m4s", video.lastPathSegment)
            cache.prepareArchiveResources(startup, factory, factory) { 2 * 1024 * 1024 }
            assertFalse(opened.contains("s-0.m4s"))
            cache.seal()
            val claimed = mutableListOf<Uri>()
            val prepared = cache.factory(factory) { claimed.add(it) }
            fun consume(uri: Uri) {
                val source = prepared.createDataSource()
                try { source.open(DataSpec.Builder().setUri(uri).build()) } finally { source.close() }
            }
            consume(entry)
            startup.initializers.forEach(::consume)
            consume(video)
            assertEquals(setOf(entry, video) + startup.initializers, claimed.toSet())
            assertEquals(6, opened.size)
            consume(video)
            assertEquals(2, opened.count { it == "s-1.m4s" })
        }
        ReceiverReplayStartup { 0L }.use { cache ->
            val startup = requireNotNull(cache.prepareArchiveHls(entry, factory) { 1_920L })
            val video = requireNotNull(startup.video)
            val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            val first = java.util.concurrent.atomic.AtomicBoolean(true)
            beforeRead = { name ->
                if (name == "s-1.m4s" && first.getAndSet(false)) {
                    reading.complete(Unit)
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            val warmup = async { cache.prepareArchiveResources(startup, factory, factory) { 2 * 1024 * 1024 } }
            try {
                kotlinx.coroutines.withTimeout(5_000L) { reading.await() }
                cache.seal()
                val playback = cache.factory(factory) { error("An unfinished video cannot replace a playback read") }.createDataSource()
                try { playback.open(DataSpec.Builder().setUri(video).build()) } finally { playback.close() }
            } finally {
                release.countDown()
                warmup.await()
                beforeRead = {}
            }
            assertFalse(cache.resident(video))
        }
        ReceiverReplayStartup { 0L }.use { cache ->
            val startup = requireNotNull(cache.prepareArchiveHls(entry, factory) { 3_840L })
            assertNull(startup.video)
        }
        resources["video.m3u8"] = videoPlaylist.replace("s-1.m4s", "../s-1.m4s")
        ReceiverReplayStartup { 0L }.use { cache ->
            assertNull(requireNotNull(cache.prepareArchiveHls(entry, factory) { 1_920L }).video)
        }
        resources["video.m3u8"] = videoPlaylist.replace("s-1.m4s", "#EXT-X-BYTERANGE:12@0\ns-1.m4s")
        ReceiverReplayStartup { 0L }.use { cache ->
            assertNull(requireNotNull(cache.prepareArchiveHls(entry, factory) { 1_920L }).video)
        }
        resources["video.m3u8"] = videoPlaylist.replace("s-1.m4s", "#EXT-X-GAP\ns-1.m4s")
        ReceiverReplayStartup { 0L }.use { cache ->
            assertNull(requireNotNull(cache.prepareArchiveHls(entry, factory) { 1_920L }).video)
        }
        resources["video.m3u8"] = videoPlaylist.replace("#EXTINF",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"private-key\"\n#EXTINF")
        ReceiverReplayStartup { 0L }.use { cache -> assertNull(cache.prepareArchiveHls(entry, factory) { 1_920L }) }
        assertFalse(opened.contains("private-key"))
    }

    @Test fun pairedArchivePlaysTheSameRelayResponseBeforeItsTailArrives() = runBlocking {
        val video = Uri.parse("https://example.test/relay/s-1.m4s")
        val media = byteArrayOf(11, 22, 33, 44, 55, 66)
        val waitingForTail = CompletableDeferred<Unit>()
        val releaseTail = java.util.concurrent.CountDownLatch(1)
        val networkOpens = java.util.concurrent.atomic.AtomicInteger()
        val preflight = DataSource.Factory {
            val source = ByteArrayDataSource(media)
            object : DataSource by source {
                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    if (offset == 3) {
                        waitingForTail.complete(Unit)
                        check(releaseTail.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return source.read(target, offset, if (offset == 0) minOf(length, 3) else length)
                }
            }
        }
        val network = DataSource.Factory {
            networkOpens.incrementAndGet()
            ByteArrayDataSource(media)
        }
        ReceiverReplayStartup(progressiveScope = this) { 0L }.use { cache ->
            val warming = async {
                cache.prepareArchiveResources(ReceiverReplayStartup.ArchiveStartup(emptySet(), video), preflight, preflight) {
                    2 * 1024 * 1024
                }
            }
            val player = cache.factory(network).createDataSource()
            val spec = DataSpec.Builder().setUri(video).build()
            try {
                withTimeout(5_000L) { waitingForTail.await() }
                assertFalse(cache.resident(video))
                assertEquals(3, cache.seal())
                warming.cancelAndJoin()
                cache.factory(network).createDataSource().let { other ->
                    try { other.open(spec.subrange(1)) } finally { other.close() }
                }
                assertEquals(6L, player.open(spec))
                assertEquals(video, player.uri)
                val output = ByteArray(6)
                assertEquals(3, withTimeout(2_000L) {
                    runInterruptible(Dispatchers.IO) { player.read(output, 0, output.size) }
                })
                assertEquals(1L, releaseTail.count)
                assertEquals(1, networkOpens.get())
                // Closing the unclaimed cache cannot close the current loader.
                cache.close()
                releaseTail.countDown()
                withTimeout(2_000L) {
                    runInterruptible(Dispatchers.IO) {
                        assertEquals(3, player.read(output, 3, 3))
                        assertEquals(C.RESULT_END_OF_INPUT, player.read(ByteArray(1), 0, 1))
                    }
                }
                assertArrayEquals(media, output)
                assertEquals(1, networkOpens.get())
            } finally {
                releaseTail.countDown()
                player.close()
                warming.cancelAndJoin()
            }
        }
    }

    @Test fun pairedArchiveFallsBackWhenThePreparedResponseHasNoBytesAtLoad() = runBlocking {
        val video = Uri.parse("https://example.test/relay/s-1.m4s")
        val started = CompletableDeferred<Unit>()
        val releaseRead = java.util.concurrent.CountDownLatch(1)
        val preflightClosed = CompletableDeferred<Unit>()
        val preflight = DataSource.Factory {
            val source = ByteArrayDataSource(byteArrayOf(1))
            object : DataSource by source {
                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    started.complete(Unit)
                    check(releaseRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    return source.read(target, offset, length)
                }

                override fun close() {
                    source.close()
                    preflightClosed.complete(Unit)
                }
            }
        }
        ReceiverReplayStartup(progressiveScope = this) { 0L }.use { cache ->
            val warming = async {
                cache.prepareArchiveResources(ReceiverReplayStartup.ArchiveStartup(emptySet(), video), preflight, preflight) {
                    2 * 1024 * 1024
                }
            }
            val player = cache.factory(DataSource.Factory { ByteArrayDataSource(byteArrayOf(2)) }).createDataSource()
            try {
                withTimeout(5_000L) { started.await() }
                assertEquals(0, cache.seal())
                assertEquals(1L, player.open(DataSpec.Builder().setUri(video).build()))
                val output = ByteArray(1)
                assertEquals(1, player.read(output, 0, 1))
                assertArrayEquals(byteArrayOf(2), output)
                withTimeout(2_000L) { preflightClosed.await() }
            } finally {
                releaseRead.countDown()
                player.close()
                warming.cancelAndJoin()
            }
        }
    }

    @Test fun pairedArchiveAdoptsItsExactFramedUnitBeforeRelayTail() = runBlocking {
        fun box(type: String, body: ByteArray = byteArrayOf()) =
            java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
                .put(type.toByteArray(Charsets.US_ASCII)).put(body).array()
        val unit = box("moof") + box("mdat", byteArrayOf(7))
        val payload = unit + box("free", byteArrayOf(3, 4))
        val video = Uri.parse("https://example.test/relay/s-1.m4s")
        val waitingForTail = CompletableDeferred<Unit>()
        val releaseTail = java.util.concurrent.CountDownLatch(1)
        val producerOpens = java.util.concurrent.atomic.AtomicInteger()
        val fallbackOpens = java.util.concurrent.atomic.AtomicInteger()
        val recording = app.grandvisor.DiagnosticLogs::class.java.getDeclaredField("recording").apply { isAccessible = true }
        val previousRecording = recording.getBoolean(app.grandvisor.DiagnosticLogs)
        fun receipts() = org.robolectric.shadows.ShadowLog.getLogsForTag("PitwallReceiver")
            .map { it.msg }.filter { it.startsWith("CAST_REPLAY_PROGRESSIVE_UNIT ") && it.endsWith("load=paired-load-17") }
        val relay = DataSource.Factory {
            val source = ByteArrayDataSource(payload)
            object : DataSource by source {
                override fun open(spec: DataSpec): Long {
                    producerOpens.incrementAndGet()
                    return source.open(spec)
                }
                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    if (offset == unit.size) {
                        waitingForTail.complete(Unit)
                        check(releaseTail.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return source.read(target, offset, if (offset == 0) unit.size else length)
                }
            }
        }
        val fallback = DataSource.Factory {
            fallbackOpens.incrementAndGet()
            ByteArrayDataSource(payload)
        }
        ReceiverReplayStartup(progressiveScope = this, loadId = "paired-load-17") { 0L }.use { cache ->
            val warming = async {
                cache.prepareArchiveResources(ReceiverReplayStartup.ArchiveStartup(emptySet(), video), relay, relay) {
                    2 * 1024 * 1024
                }
            }
            val player = cache.factory(fallback).createDataSource()
            try {
                recording.setBoolean(app.grandvisor.DiagnosticLogs, true)
                withTimeout(5_000L) { waitingForTail.await() }
                assertEquals(unit.size, cache.seal())
                warming.cancelAndJoin()
                assertEquals(payload.size.toLong(), player.open(DataSpec.Builder().setUri(video).build()))
                val actual = ByteArray(payload.size)
                assertEquals(unit.size - 1, player.read(actual, 0, unit.size - 1))
                assertTrue(receipts().isEmpty())
                assertEquals(1, player.read(actual, unit.size - 1, 1))
                assertEquals(listOf("CAST_REPLAY_PROGRESSIVE_UNIT bytes=${unit.size} beforeRelayEof=true scope=FRAMING load=paired-load-17"), receipts())
                assertEquals(1L, releaseTail.count)
                assertEquals(1, producerOpens.get())
                assertEquals(0, fallbackOpens.get())
                releaseTail.countDown()
                withTimeout(2_000L) {
                    runInterruptible(Dispatchers.IO) {
                        assertEquals(payload.size - unit.size, player.read(actual, unit.size, payload.size - unit.size))
                        assertEquals(C.RESULT_END_OF_INPUT, player.read(ByteArray(1), 0, 1))
                    }
                }
                assertArrayEquals(payload, actual)
                assertEquals(1, producerOpens.get())
                assertEquals(0, fallbackOpens.get())
                assertEquals(1, receipts().size)
            } finally {
                recording.setBoolean(app.grandvisor.DiagnosticLogs, previousRecording)
                releaseTail.countDown()
                player.close()
                warming.cancelAndJoin()
            }
        }
    }

    @Test fun relayReceiptRequiresTheWholeFramedUnitBeforeTheTail() = runBlocking {
        fun box(type: String, body: ByteArray = byteArrayOf()) =
            java.nio.ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
                .put(type.toByteArray(Charsets.US_ASCII)).put(body).array()
        val unit = box("moof") + box("mdat", byteArrayOf(7))
        val payload = unit + box("free")
        val video = Uri.parse("https://example.test/relay/s-1.m4s")
        val tailWaiting = CompletableDeferred<Unit>()
        val releaseTail = java.util.concurrent.CountDownLatch(1)
        val network = DataSource.Factory {
            val source = ByteArrayDataSource(payload)
            object : DataSource by source {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (offset == unit.size) {
                        tailWaiting.complete(Unit)
                        check(releaseTail.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return source.read(buffer, offset, if (offset == 0) unit.size else length)
                }
            }
        }
        ReceiverProgressiveRead(video, network, 1_024, this, loadId = "receiver-test").use { transfer ->
            val read = async { transfer.stage() }
            val player = transfer.playerSource()
            try {
                withTimeout(5_000L) { tailWaiting.await() }
                assertEquals(payload.size.toLong(), player.open(DataSpec.Builder().setUri(video).build()))
                val output = ByteArray(unit.size)
                assertEquals(unit.size - 1, player.read(output, 0, unit.size - 1))
                assertNull(transfer.framedBytesBeforeTail())
                assertEquals(1, player.read(output, unit.size - 1, 1))
                assertEquals(unit.size, transfer.framedBytesBeforeTail())
                assertArrayEquals(unit, output)
                assertFalse(transfer.complete())
            } finally {
                releaseTail.countDown()
                player.close()
                read.cancelAndJoin()
            }
        }
    }

    @Test fun anAdoptedRelayResponseReportsATruncatedTailInsteadOfCleanEof() = runBlocking {
        val video = Uri.parse("https://example.test/relay/s-1.m4s")
        val waiting = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val network = DataSource.Factory {
            val source = ByteArrayDataSource(byteArrayOf(7))
            object : DataSource by source {
                override fun open(spec: DataSpec): Long {
                    source.open(spec)
                    return 2L
                }

                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    if (offset > 0) {
                        waiting.complete(Unit)
                        check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return source.read(target, offset, length)
                }
            }
        }
        ReceiverProgressiveRead(video, network, 1_024, this).use { transfer ->
            val warm = async { transfer.stage() }
            val player = transfer.playerSource()
            try {
                withTimeout(5_000L) { waiting.await() }
                assertEquals(2L, player.open(DataSpec.Builder().setUri(video).build()))
                assertEquals(1, player.read(ByteArray(1), 0, 1))
                release.countDown()
                val failure = withTimeout(2_000L) {
                    runInterruptible(Dispatchers.IO) { runCatching { player.read(ByteArray(1), 0, 1) }.exceptionOrNull() }
                }
                assertTrue(failure is java.io.EOFException)
            } finally {
                release.countDown()
                player.close()
                warm.cancelAndJoin()
            }
        }
    }

    @Test fun preparesOneManifestAndOnlyTheExactProgrammeInitializersBeforeFinalPlayback() = runBlocking {
        val opens = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val preparedReads = mutableListOf<Uri>()
        val uri = Uri.parse("https://example.test/manifest.mpd")
        val manifestBytes = manifestXml().toByteArray()
        val factory = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(byteArrayOf(1, 2, 3)) {
                private var source = ByteArrayDataSource(byteArrayOf(1))

                override fun open(spec: DataSpec): Long {
                    opens += spec.uri.lastPathSegment
                    source = ByteArrayDataSource(if (spec.uri == uri) manifestBytes else byteArrayOf(1, 2, 3))
                    return source.open(spec)
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int) = source.read(bytes, offset, length)
                override fun getUri(): Uri? = source.uri
                override fun close() = source.close()
            }
        }
        var now = 0L
        ReceiverReplayStartup { now }.use { cache ->
            val staged = requireNotNull(cache.prepareManifest(uri, factory, 256_000) { it.dynamic })
            cache.prepareInitializers(staged, 0, factory)
            assertEquals("manifest.mpd", opens.first())
            assertEquals(3, opens.size)
            assertEquals(setOf("audio-init.mp4", "init.mp4"), opens.drop(1).toSet())
            val playback = cache.factory(factory) { preparedReads.add(it) }
            fun open(url: Uri) {
                val source = playback.createDataSource()
                try { source.open(DataSpec.Builder().setUri(url).build()) } finally { source.close() }
            }
            open(uri)
            open(uri)
            assertEquals(listOf(uri), preparedReads)
            assertEquals(2, opens.count { it == "manifest.mpd" })
            assertNotNull(cache.prepareManifest(uri, factory, 256_000) { it.dynamic })
            now = 750L
            open(uri)
            assertEquals(listOf(uri), preparedReads)
            assertEquals(4, opens.count { it == "manifest.mpd" })
        }
    }

    @Test fun pairedManifestExposesTheExactProgrammeAndItsSelectionLabel() {
        val manifest = manifest()
        assertTrue(NativeAudioControl.containsProgramme(manifest, 0))
        assertFalse(NativeAudioControl.containsProgramme(manifest, 1))
        val audio = manifest.getPeriod(0).adaptationSets.single { it.type == C.TRACK_TYPE_AUDIO }
        val format = audio.representations.single().format
        assertEquals("pitwall-audio-0", format.id)
        assertEquals("pitwall-audio-0", format.labels.single().value)
    }

    @Test fun retainedReplayUsesTheTvPositionWithinTheCommonMediaWindow() {
        val manifest = manifest()
        // The first available audio segment starts 4.2 s into the period
        // and establishes the Media3 window start, after the first video.
        assertEquals(800L, ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 15_000L))
        assertEquals(0L, ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 14_200L))
        assertNull(ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 14_199L))
        assertNull(ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 19_000L))
    }

    @Test fun retainedReplayRejectsPositionsBetweenPublishedSegments() {
        val manifest = manifest(videoSecond = 7_000)
        assertNull(ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 16_500L))
        assertEquals(2_800L, ReceiverReplayWindow.startPositionMs(manifest, 10_000L, 17_000L))
    }

    @Test fun recalculatesFromTheWindowMedia3ActuallyOpened() {
        val preflight = manifest()
        val loaded = manifest(videoSecond = 7_000)
        assertEquals(800L, ReceiverReplayWindow.startPositionMs(preflight, 10_000L, 15_000L))
        assertEquals(300L, ReceiverReplayWindow.startPositionMs(loaded, 10_000L, 15_000L, 4_700_000L))
        assertNull(ReceiverReplayWindow.startPositionMs(loaded, 10_000L, 15_000L, 5_000_001L))
        assertNull(ReceiverReplayWindow.startPositionMs(loaded, 10_000L, 16_500L, 4_700_000L))
    }

    @Test fun anExplicitSeekDuringReplacementUsesTheSameWindowCoverageCheck() {
        val candidate = PendingReceiverLoad("replacement", 15_000L, true, 1f, 1f)
        candidate.seek(16_500L)
        val explicit = candidate.snapshot(15_000L).positionMs
        assertEquals(2_300L, ReceiverReplayWindow.startPositionMs(manifest(), 10_000L, explicit))
        assertNull(ReceiverReplayWindow.startPositionMs(manifest(videoSecond = 7_000), 10_000L, explicit))
    }

    @Test fun aNearVideoBoundaryMustHaveAnExactIncumbentTailAndCandidateCoverage() {
        val incumbent = manifest()
        val origin = 10_000_000L
        fun cut(positionMs: Long = 15_700L, windowUs: Long = 4_200_000L,
                oldOriginUs: Long = origin, newOriginUs: Long = origin) = ReceiverReplayWindow.nextAlignedNativeCut(
            incumbent, oldOriginUs, manifest(), newOriginUs, positionMs, 4_600_000L, windowUs, 350L)?.programmePositionMs
        assertEquals(16_000L, cut())
        assertEquals(16_001L, cut(oldOriginUs = origin + 250L, newOriginUs = origin + 250L))
        assertNull(cut(oldOriginUs = origin + 250L))
        assertNull(cut(positionMs = 15_600L))
        assertNull(cut(windowUs = 6_100_000L))
        val shared = ReceiverReplayWindow.nextAlignedNativeCut(incumbent, origin, manifest(), origin,
            15_700L, 4_600_000L, 4_200_000L, 350L)
        assertEquals(ReceiverReplayWindow.AlignedCut(16_000_000L, 1_400_000L, 6_000_000L, 1_800_000L), shared)
        assertNull(ReceiverReplayWindow.nextAlignedNativeCut(incumbent, origin,
            manifest(videoSecond = 12_000), origin, 15_700L, 4_200_000L, 4_200_000L, 7_000L))
    }

    @Test fun aRoundedOrConflictingOriginCannotQualifyAnExactCut() {
        val stream = JSONObject().put("originMs", 10_000L)
        assertNull(ReceiverReplayWindow.programmeOriginUs(stream))
        assertEquals(10_000_250L, ReceiverReplayWindow.programmeOriginUs(stream.put("originUs", 10_000_250L)))
        assertNull(ReceiverReplayWindow.programmeOriginUs(stream.put("originUs", 10_001_250L)))
        assertNull(ReceiverReplayWindow.programmeOriginUs(stream.put("originUs", "10000250")))
    }

    @Test fun aPreparedMovingPlayerDoesNotSeekBackFromLegitimateProgress() {
        assertTrue(ReceiverTimeline.continuedPreparedPosition(800L, 800L, 806L, 6L))
        assertFalse(ReceiverTimeline.continuedPreparedPosition(800L, 803L, 806L, 6L))
        assertFalse(ReceiverTimeline.continuedPreparedPosition(800L, 800L, 808L, 6L))
        assertFalse(ReceiverTimeline.continuedPreparedPosition(800L, 800L, 799L, 6L))
    }

    @Test fun theQueuedCutRequiresAnExactEndAndStartForTheSameProgramme() {
        val originUs = 10_000_000L
        val cut = ReceiverReplayWindow.AlignedCut(16_000_000L, 3_000_000L, 6_000_000L, 3_000_000L)
        val aligned = manifest(audioFirstMs = 3_000)
        val shifted = manifest()
        assertTrue(ReceiverReplayWindow.programmeEdgesMatch(aligned, originUs, aligned, originUs, cut, 0))
        assertFalse(ReceiverReplayWindow.programmeEdgesMatch(shifted, originUs, aligned, originUs, cut, 0))
        assertFalse(ReceiverReplayWindow.programmeEdgesMatch(aligned, originUs, shifted, originUs, cut, 0))
        assertFalse(ReceiverReplayWindow.programmeEdgesMatch(aligned, originUs, aligned, originUs + 1L, cut, 0))
        assertFalse(ReceiverReplayWindow.programmeEdgesMatch(aligned, originUs, aligned, originUs, cut, 1))
    }

    @Test fun replacementStartupConsumesOnlyExactWholeResourcesOnceAndExpiresUnusedBytes() = runBlocking {
        var now = 0L
        val reads = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val network = DataSource.Factory {
            val body = ByteArrayDataSource(byteArrayOf(1, 2, 3, 4))
            object : DataSource by body {
                override fun open(dataSpec: DataSpec): Long {
                    reads += dataSpec.uri.lastPathSegment
                    return body.open(dataSpec)
                }
            }
        }
        val cache = ReceiverReplayStartup { now }
        try {
            val programme = manifest()
            assertFalse(cache.coversCut(programme, 10_000L, 15_000L, 0))
            cache.prepare(programme, 10_000L, 15_000L, 0, network)
            assertTrue(cache.coversCut(programme, 10_000L, 15_000L, 0))
            assertFalse(cache.coversCut(programme, 10_000L, 16_000L, 0))
            assertEquals(4, reads.size)
            assertEquals(setOf("audio-init.mp4", "init.mp4", "a1.m4s", "v1.m4s"), reads.toSet())
            assertEquals(16, cache.seal())
            reads.clear()
            val playback = cache.factory(network)
            fun open(name: String, start: Long = 0L): Long {
                val data = playback.createDataSource()
                return try {
                    data.open(DataSpec.Builder().setUri("https://example.test/$name").setPosition(start).build())
                } finally { data.close() }
            }

            assertEquals(3L, open("v1.m4s", start = 1L))
            assertTrue(cache.coversCut(programme, 10_000L, 15_000L, 0))
            assertEquals(4L, open("v1.m4s"))
            assertFalse(cache.coversCut(programme, 10_000L, 15_000L, 0))
            assertEquals(listOf("v1.m4s"), reads)
            assertEquals(4L, open("v1.m4s"))
            now += ReceiverReplayStartup.MAX_AGE_MS
            assertEquals(4L, open("a1.m4s"))
            assertEquals(listOf("v1.m4s", "v1.m4s", "a1.m4s"), reads)
        } finally { cache.close() }
    }

    @Test fun earlierAutomaticWindowKeepsTheIncumbentReserveAndStillRequiresAnExactAudioEdge() {
        assertEquals(0L, ReceiverReplayWindow.automaticCutWindowMs(-1L))
        assertEquals(0L, ReceiverReplayWindow.automaticCutWindowMs(2_000L))
        assertEquals(500L, ReceiverReplayWindow.automaticCutWindowMs(2_500L))
        assertEquals(1_920L, ReceiverReplayWindow.automaticCutWindowMs(10_000L))
        val aligned = manifest(audioFirstMs = 3_000)
        val origin = 10_000_000L
        fun cut(reserve: Long) = ReceiverReplayWindow.nextAlignedNativeCut(aligned, origin, aligned, origin,
            15_100L, 3_000_000L, 3_000_000L, ReceiverReplayWindow.automaticCutWindowMs(reserve))
        assertNull(cut(2_500L))
        val queued = checkNotNull(cut(5_000L))
        assertEquals(16_000L, queued.programmePositionMs)
        assertTrue(ReceiverReplayWindow.programmeEdgesMatch(aligned, origin, aligned, origin, queued, 0))
        assertFalse(ReceiverReplayWindow.programmeEdgesMatch(aligned, origin, manifest(), origin, queued, 0))
    }

    @Test fun firstVideoOnlyEdgeDoesNotHideTheFirstSafeProgrammeCut() {
        val origin = 10_000_000L
        val relay = burstManifest(audioMs = 1_000)
        fun cut(maxWait: Long, programme: Int? = 0, consumedUs: Long = 0L) =
            ReceiverReplayWindow.nextAlignedNativeCut(relay, origin, relay, origin, 13_400L,
                3_000_000L, 3_000_000L, maxWait, programme, consumedUs)?.programmePositionMs
        assertEquals(13_500L, cut(600L, programme = null))
        assertEquals(14_000L, cut(ReceiverReplayWindow.automaticCutWindowMs(2_600L)))
        assertNull(cut(ReceiverReplayWindow.automaticCutWindowMs(2_599L)))
        assertNull(cut(1_920L, programme = 1))
        // Once the TV has written that audio, prepare only the next complete A/V boundary.
        assertEquals(15_000L, cut(1_920L, consumedUs = 600_000L))
        assertNull(cut(1_920L, consumedUs = 1_600_000L))
    }

    @Test fun manualQueueUsesFirstWritableIndexedEdgeAfterPcmWithoutExtendingNetworkWait() {
        val relay = burstManifest(audioMs = 1_000)
        val origin = 10_000_000L
        val search = ReceiverReplayWindow.queuedCutWindowMs(4_000L, false, 350L)
        val cut = ReceiverReplayWindow.nextAlignedNativeCut(relay, origin, relay, origin, 13_400L,
            3_000_000L, 3_000_000L, search, 0, 610_000L)
        assertEquals(15_000L, cut?.programmePositionMs)
        assertEquals(350L, ReceiverReplayWindow.stageWaitMs(15_000L, 15_000L, 13_400L, 20L, 590_000L, 350L))
        assertEquals(100L, ReceiverReplayWindow.queuedCutWindowMs(2_100L, false, 350L))
        assertEquals(0L, ReceiverReplayWindow.queuedCutWindowMs(2_000L, false, 350L))
    }

    @Test fun aLaterCutRequiresTheSameProgrammeBoundaryInBothManifests() {
        val incoming = burstManifest(audioMs = 500)
        val installed = burstManifest(audioMs = 1_000)
        val origin = 10_000_000L
        val first = ReceiverReplayWindow.nextAlignedNativeCut(installed, origin, incoming, origin,
            13_400L, 3_000_000L, 3_000_000L, 1_920L, 0)
        assertEquals(14_000L, first?.programmePositionMs)
        assertNull(ReceiverReplayWindow.nextAlignedNativeCut(installed, origin, incoming, origin + 1,
            13_400L, 3_000_000L, 3_000_000L, 1_920L, 0))
    }

    @Test fun aLaterProgrammeCutCannotBridgeAMissingVideoSegment() {
        val gap = burstManifest(1_000, true)
        val full = burstManifest(1_000)
        val origin = 10_000_000L
        for ((old, next) in listOf(gap to full, full to gap)) {
            assertNull(ReceiverReplayWindow.nextAlignedNativeCut(old, origin, next, origin,
                13_400L, 3_000_000L, 3_000_000L, 1_920L, 0))
        }
    }

    private fun burstManifest(audioMs: Int, gap: Boolean = false) = DashManifestParser().parse(
        Uri.parse("https://example.test/manifest.mpd"),
        """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT6S" minBufferTime="PT1S">
          <Period start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4" codecs="hvc1.1.6.L123.B0">
              <Representation id="atlas" width="1280" height="720" bandwidth="3000000">
                <SegmentTemplate timescale="1000" initialization="v.mp4" media="v-${'$'}Time${'$'}.m4s">
                  <SegmentTimeline><S t="3000" d="500"/><S t="${if (gap) 4_000 else 3_500}" d="500" r="3"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4" codecs="mp4a.40.2">
              <Representation id="pitwall-audio-0" bandwidth="128000" audioSamplingRate="48000">
                <SegmentTemplate timescale="1000" initialization="a.mp4" media="a-${'$'}Time${'$'}.m4s">
                  <SegmentTimeline><S t="3000" d="$audioMs" r="${3000 / audioMs - 1}"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
        """.trimIndent().byteInputStream(),
    )

    @Test fun neverWaitForTheWrongReceiverCutOrSpendAlreadyWrittenPcm() {
        fun wait(staged: Long? = 5_600L, pcm: Long? = 99_001L, cap: Long = 1_920L) =
            ReceiverReplayWindow.stageWaitMs(staged, 5_600L, 5_000L, 20L, pcm, cap)
        assertEquals(0L, wait(null))
        assertEquals(0L, wait(5_480L))
        assertEquals(0L, wait(5_800L))
        assertEquals(480L, wait())
        assertEquals(350L, wait(cap = 350L))
        assertEquals(580L, wait(pcm = null))
        assertEquals(0L, wait(pcm = 580_000L))
        assertEquals(0L, wait(pcm = Long.MAX_VALUE))
        assertEquals(0L, wait(cap = -1L))
    }

    @Test fun manualMotionRequiresReceiverAuthorityAndTimeForTheExactProgrammeCut() {
        val full = 2L * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS
        fun allowed(same: Boolean = true, grant: Boolean = true, buffer: Long = full,
                    lead: Long = 180L, frame: Long = 40L) =
            ReceiverReplayWindow.manualMotionReady(same,grant,buffer,lead,frame)
        assertTrue(allowed())
        assertFalse(allowed(same=false))
        assertFalse(allowed(grant=false))
        assertFalse(allowed(buffer=full-1))
        assertFalse(allowed(lead=40L))
        assertFalse(allowed(frame=0L))
        assertFalse(allowed(lead=1_921L))
    }

    @Test fun pairedMotionBudgetRequiresHeadroomAndAllowsNoFlushOrRecreation() {
        val mib = 1_048_576L
        val healthy = NativeStitchingDeviceBudget.Headroom(false, false, 256*mib, 32*mib, 72*mib)
        assertEquals(8*mib, ReceiverReplayStartup.motionBudget(healthy).toLong())
        assertEquals(2*mib, ReceiverReplayStartup.motionBudget(healthy.copy(lowRam = true)).toLong())
        assertEquals(1*mib, ReceiverReplayStartup.motionBudget(healthy.copy(jvmHeadroom = 8*mib)).toLong())
        assertEquals(0, ReceiverReplayStartup.motionBudget(healthy.copy(lowMemory = true)))
        assertEquals(0, ReceiverReplayStartup.motionBudget(healthy.copy(available = healthy.threshold)))
        assertFalse(ReceiverCodecEnvelope.acceptsReuse(DecoderReuseEvaluation.REUSE_RESULT_NO, true))
        assertFalse(ReceiverCodecEnvelope.acceptsReuse(DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH, true))
        assertTrue(ReceiverCodecEnvelope.acceptsReuse(DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH, false))
        assertTrue(ReceiverCodecEnvelope.acceptsReuse(DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION, true))
        assertTrue(ReceiverCodecEnvelope.acceptsReuse(DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION, true))
    }

    @Test fun pairedMotionStagesOnlyTheExactCutAndNeverTreatsPartialDataAsReady() = runBlocking {
        val aligned = manifest(audioFirstMs = 3_000)
        val videoBytes = 3 * 1024 * 1024
        val network = DataSource.Factory {
            val delegate = ByteArrayDataSource(byteArrayOf(1))
            object : DataSource by delegate {
                private var data = delegate
                override fun open(dataSpec: DataSpec): Long {
                    data = ByteArrayDataSource(ByteArray(
                        if (dataSpec.uri.lastPathSegment == "v2.m4s") videoBytes else 8))
                    return data.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = data.read(buffer, offset, length)
                override fun getUri(): Uri? = data.uri
                override fun close() = data.close()
            }
        }
        var now = 100L
        for (budget in listOf(0, 2*1024*1024, ReceiverReplayStartup.MAX_MOTION_BYTES)) {
            val cache = ReceiverReplayStartup { now }
            try {
                cache.prepareMotion(aligned, 10_000L, 16_000L, 0, network, budget)
                assertEquals(budget > videoBytes, cache.coversCut(aligned, 10_000L, 16_000L, 0))
                assertFalse(cache.coversCut(aligned, 10_000L, 15_900L, 0))
                assertFalse(cache.coversCut(aligned, 10_000L, 16_000L, 1))
                val bytes = cache.seal()
                assertTrue(bytes <= budget)
                if (budget > videoBytes) assertEquals(videoBytes+24, bytes)
                now += ReceiverReplayStartup.MAX_AGE_MS
                assertFalse(cache.coversCut(aligned, 10_000L, 16_000L, 0))
            } finally { cache.close() }
        }
    }

    @Test fun receiverOverlapsVideoMapAndBodyAndRestagesOnlyChangedMotionResources() = runBlocking {
        for (budget in listOf(1024 * 1024, 2 * 1024 * 1024, ReceiverReplayStartup.MAX_MOTION_BYTES))
            verifyParallelMotion(budget)
    }

    private suspend fun verifyParallelMotion(budget: Int) {
        val manifest = manifest(audioFirstMs = 3_000)
        val opens = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val videoStarted = java.util.concurrent.CountDownLatch(1)
        val network = DataSource.Factory {
            val delegate = ByteArrayDataSource(ByteArray(32))
            object : DataSource by delegate {
                override fun open(dataSpec: DataSpec): Long {
                    val resource = requireNotNull(dataSpec.uri.lastPathSegment)
                    opens.add(resource)
                    if (resource == "v1.m4s") videoStarted.countDown()
                    if (resource == "init.mp4") {
                        assertTrue("Video read waited for the map", videoStarted.await(4,
                            java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return delegate.open(dataSpec)
                }
            }
        }
        val cache = ReceiverReplayStartup { 0L }
        try {
            cache.prepareMotion(manifest, 10_000L, 13_000L, 0, network, budget)
            assertTrue(cache.coversCut(manifest, 10_000L, 13_000L, 0))
            cache.prepareMotion(manifest, 10_000L, 16_000L, 0, network, budget)
            assertTrue(cache.coversCut(manifest, 10_000L, 16_000L, 0))
            assertFalse(cache.coversCut(manifest, 10_000L, 13_000L, 0))
            assertEquals(6, opens.size)
            assertEquals(1, opens.count { it == "init.mp4" })
            assertEquals(1, opens.count { it == "audio-init.mp4" })
            assertEquals(128, cache.seal())
            cache.prepareMotion(manifest, 10_000L, 13_000L, 0, network, budget)
            assertEquals(6, opens.size)
        } finally { cache.close() }
    }

    @Test fun tightReceiverSharesTheExactByteLimitWithoutOvercommitOrDuplicateReads() = runBlocking {
        val relay = manifest(audioFirstMs = 3_000)
        val limit = 2 * 1024 * 1024
        for (overshoot in 0..2) {
            val opened = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val network = DataSource.Factory {
                val delegate = ByteArrayDataSource(ByteArray(1))
                object : DataSource by delegate {
                    private var data = delegate
                    override fun open(dataSpec: DataSpec): Long {
                        val resource = requireNotNull(dataSpec.uri.lastPathSegment)
                        opened.add(resource)
                        val size = if (resource == "v2.m4s") limit - 24 + overshoot else 8
                        data = ByteArrayDataSource(ByteArray(size))
                        val length = data.open(dataSpec)
                        return if (overshoot == 2 && resource == "v2.m4s") C.LENGTH_UNSET.toLong() else length
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int) = data.read(buffer, offset, length)
                    override fun getUri(): Uri? = data.uri
                    override fun close() = data.close()
                }
            }
            ReceiverReplayStartup { 0L }.use { cache ->
                cache.prepareMotion(relay, 10_000L, 16_000L, 0, network, limit)
                assertEquals(overshoot == 0, cache.coversCut(relay, 10_000L, 16_000L, 0))
                val staged = cache.seal()
                if (overshoot == 0) assertEquals(limit, staged)
                if (overshoot == 2) assertEquals(24, staged)
                assertTrue(staged <= limit)
                assertEquals(4, opened.size)
                assertEquals(4, opened.distinct().size)
            }
        }
    }

    @Test fun nativePreflightUsesTheExactJointCutAndKeepsTheManifestForLoad() = runBlocking {
        val mpd = Uri.parse("https://example.test/manifest.mpd")
        val xml = manifestXml(videoSecond = 3_001, audioFirstMs = 3_000)
            .replace("d=\"3000\"", "d=\"1\"")
        val opened = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val factory = DataSource.Factory {
            var source = ByteArrayDataSource(byteArrayOf(1))
            object : DataSource by source {
                override fun open(spec: DataSpec): Long {
                    val name = requireNotNull(spec.uri.lastPathSegment)
                    opened.add(name)
                    source = ByteArrayDataSource(if (name == "manifest.mpd") xml.encodeToByteArray() else byteArrayOf(1))
                    return source.open(spec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int) = source.read(buffer, offset, length)
                override fun getUri(): Uri? = source.uri
                override fun close() = source.close()
            }
        }
        val originUs = 120_999L
        val cut = ReceiverReplayWindow.AlignedCut(originUs + 3_000_000L, 3_000_000L, 3_000_000L, 3_000_000L)
        ReceiverReplayStartup { 0L }.use { cache ->
            val timeline = requireNotNull(cache.prepareManifest(mpd, factory, 32_768) { true })
            val exact = requireNotNull(cache.planCut(timeline, originUs, cut, 0))
            assertTrue(cache.matchesCut(exact, timeline, originUs, cut, 0))
            assertFalse(cache.matchesCut(exact, timeline, originUs + 1L, cut, 0))
            val wrongResource = exact.copy(resources = exact.resources.dropLast(1) + Uri.parse("https://example.test/other.m4s"))
            assertFalse(cache.matchesCut(wrongResource, timeline, originUs, cut, 0))
            assertNull(cache.planCut(timeline, originUs, cut.copy(programmeTimeUs = cut.programmeTimeUs + 1L), 0))
            cache.prepareCut(exact, factory, 2 * 1024 * 1024, manifest = mpd)
            assertEquals(setOf("manifest.mpd", "init.mp4", "audio-init.mp4", "a1.m4s", "v1.m4s"), opened.toSet())
            assertTrue(cache.resident(mpd))
            assertTrue(cache.coversCut(exact))
            assertFalse(cache.coversCut(timeline, originUs / 1_000L, cut.programmePositionMs, 0))
            val next = requireNotNull(cache.planCut(timeline, originUs, cut.copy(programmeTimeUs = cut.programmeTimeUs + 1_000L), 0))
            cache.prepareCut(next, factory, 2 * 1024 * 1024, manifest = mpd)
            assertTrue(cache.resident(mpd))
            assertFalse(cache.coversCut(exact))
            assertTrue(cache.coversCut(next))
            assertEquals(1, opened.count { it == "init.mp4" })
            assertEquals(1, opened.count { it == "audio-init.mp4" })
            assertEquals(1, opened.count { it == "manifest.mpd" })
            assertEquals(1, opened.count { it == "v2.m4s" })
        }
    }

    @Test fun nativeManualCutCanReuseVideoInFlightWhileAQueuedCutStillRequiresEof() = runBlocking {
        val mpd = manifest(audioFirstMs = 3_000)
        val cut = ReceiverReplayWindow.AlignedCut(3_000_000L, 3_000_000L, 3_000_000L, 3_000_000L)
        val video = Uri.parse("https://example.test/v1.m4s")
        for (allowIncomplete in listOf(true, false)) {
            val waitingForTail = CompletableDeferred<Unit>()
            val releaseTail = java.util.concurrent.CountDownLatch(1)
            val relay = DataSource.Factory {
                val source = ByteArrayDataSource(byteArrayOf(7, 8))
                object : DataSource by source {
                    override fun read(target: ByteArray, offset: Int, length: Int): Int {
                        if (source.uri != video) return source.read(target, offset, length)
                        if (offset == 1) {
                            waitingForTail.complete(Unit)
                            check(releaseTail.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        }
                        return source.read(target, offset, minOf(length, 1))
                    }
                }
            }
            ReceiverReplayStartup(progressiveScope = this) { 0L }.use { cache ->
                val plan = requireNotNull(cache.planCut(mpd, 0L, cut, 0))
                val warming = async { cache.prepareCut(plan, relay, 4 * 1024 * 1024, progressiveVideo = true) }
                val fallbackOpens = java.util.concurrent.atomic.AtomicInteger()
                val player = cache.factory(DataSource.Factory {
                    fallbackOpens.incrementAndGet()
                    ByteArrayDataSource(byteArrayOf(9))
                }).createDataSource()
                try {
                    withTimeout(5_000L) { waitingForTail.await() }
                    assertFalse(cache.coversCut(plan))
                    assertNull(cache.sealCut(plan))
                    cache.seal(allowIncompleteMedia = allowIncomplete)
                    warming.cancelAndJoin()
                    assertEquals(if (allowIncomplete) 2L else 1L, player.open(DataSpec.Builder().setUri(video).build()))
                    val prefix = ByteArray(1)
                    assertEquals(1, player.read(prefix, 0, 1))
                    assertArrayEquals(byteArrayOf(if (allowIncomplete) 7 else 9), prefix)
                    assertEquals(if (allowIncomplete) 0 else 1, fallbackOpens.get())
                    assertEquals(1L, releaseTail.count)
                } finally {
                    releaseTail.countDown()
                    player.close()
                    warming.cancelAndJoin()
                }
            }
        }
    }

    @Test fun nativeVideoThatFinishesDuringPreparationCountsTowardAnExactQueuedCut() = runBlocking {
        val mpd = manifest(audioFirstMs = 3_000)
        val cut = ReceiverReplayWindow.AlignedCut(3_000_000L, 3_000_000L, 3_000_000L, 3_000_000L)
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val relay = DataSource.Factory {
            opened.incrementAndGet()
            ByteArrayDataSource(byteArrayOf(7))
        }
        ReceiverReplayStartup(progressiveScope = this) { 0L }.use { cache ->
            val plan = requireNotNull(cache.planCut(mpd, 0L, cut, 0))
            cache.prepareCut(plan, relay, 4 * 1024 * 1024, progressiveVideo = true)
            assertTrue(cache.coversCut(plan))
            assertEquals(4, cache.sealCut(plan))
            val player = cache.factory(relay).createDataSource()
            try {
                assertEquals(1L, player.open(DataSpec.Builder().setUri(Uri.parse("https://example.test/v1.m4s")).build()))
                assertEquals(4, opened.get())
                val output = ByteArray(1)
                assertEquals(1, player.read(output, 0, 1))
                assertArrayEquals(byteArrayOf(7), output)
            } finally { player.close() }
        }
    }

    @Test fun nativeRetargetWaitsForTheAbandonedRelayReadToRetire() = runBlocking {
        val mpd = manifest(audioFirstMs = 3_000)
        val first = ReceiverReplayWindow.AlignedCut(3_000_000L, 3_000_000L, 3_000_000L, 3_000_000L)
        val next = ReceiverReplayWindow.AlignedCut(6_000_000L, 6_000_000L, 6_000_000L, 6_000_000L)
        val readingOldTail = CompletableDeferred<Unit>()
        val retiringOldRead = CompletableDeferred<Unit>()
        val releaseOldRead = java.util.concurrent.Semaphore(0)
        val nextRead = CompletableDeferred<Unit>()
        val relay = DataSource.Factory {
            val source = ByteArrayDataSource(byteArrayOf(7, 8))
            object : DataSource by source {
                override fun open(spec: DataSpec): Long {
                    if (spec.uri.lastPathSegment == "v2.m4s") nextRead.complete(Unit)
                    return source.open(spec)
                }

                override fun read(target: ByteArray, offset: Int, length: Int): Int {
                    if (source.uri?.lastPathSegment != "v1.m4s") return source.read(target, offset, length)
                    if (offset > 0) {
                        readingOldTail.complete(Unit)
                        java.util.concurrent.CountDownLatch(1).await()
                    }
                    return source.read(target, offset, 1)
                }

                override fun close() {
                    if (source.uri?.lastPathSegment == "v1.m4s") {
                        retiringOldRead.complete(Unit)
                        releaseOldRead.acquireUninterruptibly()
                    }
                    source.close()
                }
            }
        }
        ReceiverReplayStartup(progressiveScope = this) { 0L }.use { cache ->
            val firstPlan = requireNotNull(cache.planCut(mpd, 0L, first, 0))
            val nextPlan = requireNotNull(cache.planCut(mpd, 0L, next, 0))
            val warm = async { cache.prepareCut(firstPlan, relay, 4 * 1024 * 1024, progressiveVideo = true) }
            try {
                withTimeout(5_000L) { readingOldTail.await() }
                warm.cancelAndJoin()
                withTimeout(5_000L) { retiringOldRead.await() }
                val retarget = async(start = CoroutineStart.UNDISPATCHED) {
                    cache.prepareCut(nextPlan, relay, 4 * 1024 * 1024, progressiveVideo = true)
                }
                assertNull(kotlinx.coroutines.withTimeoutOrNull(100L) { nextRead.await() })
                releaseOldRead.release()
                retarget.await()
                assertTrue(nextRead.isCompleted)
                assertTrue(cache.coversCut(nextPlan))
                assertFalse(cache.coversCut(firstPlan))
            } finally {
                releaseOldRead.release()
                warm.cancelAndJoin()
            }
        }
    }

    private fun manifest(videoSecond: Int = 6_000, audioFirstMs: Int = 4_200) = DashManifestParser().parse(
        Uri.parse("https://example.test/manifest.mpd"), manifestXml(videoSecond, audioFirstMs).byteInputStream(),
    )

    private fun manifestXml(videoSecond: Int = 6_000, audioFirstMs: Int = 4_200) = """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
             availabilityStartTime="2026-01-01T00:00:00Z" minBufferTime="PT1S">
          <Period start="PT0S">
            <AdaptationSet contentType="video" mimeType="video/mp4" codecs="hvc1.1.6.L123.B0">
              <Representation id="atlas" width="1280" height="720" bandwidth="3000000">
                <SegmentList timescale="1000" presentationTimeOffset="10000" startNumber="11">
                  <Initialization sourceURL="init.mp4"/>
                  <SegmentTimeline><S t="13000" d="3000"/><S t="${10_000 + videoSecond}" d="3000"/></SegmentTimeline>
                  <SegmentURL media="v1.m4s"/><SegmentURL media="v2.m4s"/>
                </SegmentList>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4" codecs="mp4a.40.2">
              <Label>pitwall-audio-0</Label>
              <Representation id="pitwall-audio-0" bandwidth="128000" audioSamplingRate="48000">
                <SegmentList timescale="1000" presentationTimeOffset="30000">
                  <Initialization sourceURL="audio-init.mp4"/>
                  <SegmentTimeline><S t="${30_000 + audioFirstMs}" d="3000" r="1"/></SegmentTimeline>
                  <SegmentURL media="a1.m4s"/><SegmentURL media="a2.m4s"/>
                </SegmentList>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
        """.trimIndent()
}
