package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.grandvisor.ManifestProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class F1HlsFeedCaptureTest {
    @Test fun qualityChangeKeepsOnlyIdenticalProgrammeTextTracks() {
        val master = Uri.parse("https://media.test/authorised/master.m3u8")
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="cc",NAME="English",LANGUAGE="en",URI="en.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="cc",NAME="French",LANGUAGE="fr",URI="fr.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,SUBTITLES="cc"
            1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,SUBTITLES="cc"
            720.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=960x540,SUBTITLES="cc"
            540.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=480x270,SUBTITLES="cc"
            270.m3u8
        """.trimIndent()
        val playlist = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
            .parse(master, manifest.byteInputStream()) as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        val texts = playlist.subtitles.map {
            ArchiveCaptionRendition(requireNotNull(it.url), requireNotNull(it.format.language), requireNotNull(it.format.label))
        }
        assertEquals(2, texts.size)
        fun source(height: Int): ArchiveCaptionSource {
            val variant = playlist.variants.indexOfFirst { it.format.height == height && it.subtitleGroupId == "cc" }
            check(variant >= 0)
            val keys = listOf(androidx.media3.common.StreamKey(
                androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, variant)) +
                texts.indices.map { androidx.media3.common.StreamKey(
                    androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.GROUP_INDEX_SUBTITLE, it) }
            return ArchiveCaptionSource(master, keys, texts)
        }
        for ((from, to) in listOf(1080 to 540, 540 to 720, 720 to 540, 540 to 270, 270 to 1080)) {
            val active = source(from)
            val next = source(to)
            assertNotEquals(active, next)
            assertTrue(ArchiveCaptionSource.canRetain(active, next))
        }
        val current = source(1080)
        val next = source(540)
        assertTrue(ArchiveCaptionSource.canRetain(null, null))
        assertFalse(ArchiveCaptionSource.canRetain(null, next))
        assertFalse(ArchiveCaptionSource.canRetain(current, null))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(masterUri = Uri.parse("https://other.test/master.m3u8"))))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(renditions = texts.reversed())))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(renditions =
            listOf(texts.first().copy(uri = Uri.parse("https://media.test/other.m3u8")), texts.last()))))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(streamKeys =
            listOf(next.streamKeys[0], next.streamKeys[2], next.streamKeys[1]))))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(streamKeys = next.streamKeys.drop(1))))
        assertFalse(ArchiveCaptionSource.canRetain(current, next.copy(streamKeys =
            listOf(androidx.media3.common.StreamKey(1,0,1)) + next.streamKeys.drop(1))))
    }

    @Test fun warmVideoSignalDoesNotJoinTheOptionalCompanionTail() = runBlocking<Unit> {
        val job = kotlinx.coroutines.Job()
        val progress = F1HlsFeedCapture.WarmProgress()
        try {
            progress.published(true)
            val signal = async(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { progress.awaitVideo(job) }
            assertFalse(signal.isCompleted)
            progress.videoReady()
            kotlinx.coroutines.withTimeout(1000) { signal.await() }
            assertTrue(job.isActive)
            job.cancel()
            kotlinx.coroutines.withTimeout(1000) { F1HlsFeedCapture.WarmProgress().awaitVideo(job) }
        } finally { job.cancel() }
    }

    @Test fun metadataJoinEndsWithoutWaitingForMediaOrClaimingACancelledRead() = runBlocking<Unit> {
        val job = kotlinx.coroutines.Job()
        try {
            val progress = F1HlsFeedCapture.WarmProgress()
            progress.matched()
            progress.published(true)
            kotlinx.coroutines.withTimeout(1000) { progress.awaitMetadata(job) }
            assertTrue(job.isActive)
            assertTrue(progress.published)
            val interrupted = F1HlsFeedCapture.WarmProgress()
            interrupted.matched()
            job.cancel()
            kotlinx.coroutines.withTimeout(1000) { interrupted.awaitMetadata(job) }
            assertFalse(interrupted.published)
        } finally { job.cancel() }
    }

    @Test fun exactBodyParseCannotServeAnHttpHitOrCrossScopes() {
        var now=100L
        val cache=FiniteArchiveMetadataReuse { now }
        val scope=cache.scope("ua","auth","entitlement")
        val uri=Uri.parse("https://fixture.test/video.m3u8")
        val raw="#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns.m4s\n#EXT-X-ENDLIST\n".toByteArray()
        val parsed=androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri,raw.inputStream())
        val key=FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(),null)
        val typed=key.forBody(raw)
        assertFalse(scope.rememberParse(key,parsed,raw,"wifi"))
        assertTrue(scope.rememberParse(typed,parsed,raw,"wifi"))
        assertNull(scope.playlistHit(key))
        assertNull(scope.playlistHit(typed))
        assertNull(scope.verifiedParse(typed,raw,"mobile"))
        assertNull(scope.verifiedParse(typed,raw+1.toByte(),"wifi"))
        assertSame(parsed,scope.verifiedParse(key.forBody(raw),raw,"wifi"))
        assertEquals(0L,cache.lookupTotals()["PLAYLIST_HIT"])
        now+=FiniteArchiveMetadataReuse.MAX_TTL
        assertNull(scope.verifiedParse(typed,raw,"wifi"))
        assertTrue(scope.rememberParse(typed,parsed,raw,"wifi"))
        cache.scope("ua","other","entitlement")
        assertNull(scope.verifiedParse(typed,raw,"wifi"))
        cache.clear()
    }

    @Test fun pickerCanSaveParsingButNeverSkipAReadWithoutFreshness() = runBlocking<Unit> {
        val net = Network(network(2).files,emptyMap())
        val cache = FiniteArchiveMetadataReuse()
        val scope = cache.scope("ua","auth","entitlement")
        val warm = F1HlsFeedCapture(net.factory,finiteReuse=scope.withWarmReceipt().first,
            speculativeMetadata=true,metadataScope={"wifi"})
        val foreground = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={"wifi"})
        try {
            assertFalse(warm.warmMetadata(feeds(2).first(),100,540){true})
            assertTrue(cache.lookupTotals().getValue("PARSE_BODY_STORED")>0)
            foreground.prepareVod(feeds(2),100,"channel-0").close()
            assertEquals(2,net.requested.count { it=="https://media.test/f0/master.m3u8" })
            assertTrue(cache.lookupTotals().getValue("PARSE_BODY_REUSED")>0)
            assertEquals(0L,cache.lookupTotals().getValue("PLAYLIST_HIT"))
        } finally { foreground.reset(); warm.reset(); cache.clear() }
    }

    private fun installFixtureHevcDecoder(): String {
        // Robolectric starts without an accelerated HEVC decoder. Expose a
        // declared decoder to the real Android size/rate preflight and also
        // verify that a different active decoder cannot borrow its capability.
        val decoder = "fixture.hevc.hardware"
        val profile = android.media.MediaCodecInfo.CodecProfileLevel().apply {
            this.profile = android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            level = android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        }
        val caps = org.robolectric.shadows.MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(android.media.MediaFormat().apply { setString(android.media.MediaFormat.KEY_MIME,"video/hevc") })
            .setProfileLevels(arrayOf(profile))
            .setColorFormats(intArrayOf(android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface))
            .setIsEncoder(false).build()
        val codec = org.robolectric.shadows.MediaCodecInfoBuilder.newBuilder()
            .setName(decoder).setIsEncoder(false).setIsHardwareAccelerated(true).setIsSoftwareOnly(false)
            .setCapabilities(caps).build()
        org.robolectric.shadows.ShadowMediaCodecList.addCodec(codec)
        HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
        return decoder
    }

    @Test fun incomingPreviewReusesItsAdvertisedSmallTrackAndKeepsProgrammeAndExplicitPins() = runBlocking<Unit> {
        val dir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue("HEVC picker fixtures are not configured",dir != null)
        val root = "https://media.test/f1/"
        val master = root + "master.m3u8"
        val decoder = installFixtureHevcDecoder()
        try {
            assertTrue("fixture capacity",HevcArchiveDecoderCapability.supportsClearAtlas(1024,960,25.0,decoder))
            for (scenario in listOf("default","preview","pin","rate","geometry","decoder","period",
                "samePeriod","mismatchedInit","badInit","missingPlaylist","timeout","cancel","pressure","sameMap","revoked","shorter")) {
                val aligned = scenario != "geometry"
                val anchor = if (aligned) File(dir!!,"feed_aligned_programme.hevc") else null
                val files = network(2,annexBFile=anchor).files.toMutableMap()
                val low = network(2,alternateAnnexBFile=File(dir!!,
                    if (aligned) "feed_aligned_onboard.hevc" else "feed_preview.hevc")).files
                for ((url,data) in low) if (url.startsWith(root) && url != master)
                    files[root + "small/" + url.removePrefix(root)] = data
                files[master] = (files.getValue(master).decodeToString() + low.getValue(master).decodeToString()
                    .substringAfter("#EXTM3U\n").replace("video.m3u8","small/video.m3u8")).toByteArray()
                val periodProbe = scenario in setOf("period","samePeriod","mismatchedInit","badInit",
                    "missingPlaylist","timeout","cancel","pressure","sameMap","revoked","shorter")
                if (periodProbe) {
                    val key = root + "video.m3u8"
                    files[key] = files.getValue(key).decodeToString().replace(
                        "#EXTINF:1.0,\ns1.m4s", "#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\ns1.m4s").toByteArray()
                }
                if (scenario == "samePeriod") {
                    val key = root + "small/video.m3u8"
                    files[key] = files.getValue(key).decodeToString().replace(
                        "#EXTINF:1.0,\ns1.m4s", "#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\ns1.m4s").toByteArray()
                }
                if (scenario == "shorter") {
                    val key = root + "small/video.m3u8"
                    files[key] = (files.getValue(key).decodeToString().substringBefore("s0.m4s") +
                        "s0.m4s\n#EXT-X-ENDLIST\n").toByteArray()
                }
                if (scenario == "sameMap") {
                    val key = root + "small/video.m3u8"
                    files[key] = files.getValue(key).decodeToString().replace("init.mp4","../init.mp4").toByteArray()
                }
                if (scenario == "badInit") files[root + "small/init.mp4"] = byteArrayOf(1,2,3)
                if (scenario == "mismatchedInit") files[root + "small/init.mp4"] = files.getValue(root + "init.mp4").copyOf()
                val pin = scenario == "pin"
                val mismatch = scenario == "rate"
                val input = if (!mismatch) files else files.mapValues { (url, data) ->
                    if (url != master) data else data.decodeToString()
                        .replace("RESOLUTION=960x540","RESOLUTION=960x540,FRAME-RATE=50.0")
                        .replace("RESOLUTION=480x270","RESOLUTION=480x270,FRAME-RATE=25.0").toByteArray()
                }
                val ceiling = if (scenario == "preview" || scenario == "geometry") 270 else 540
                val net = Network(input,mapOf("Cache-Control" to listOf("max-age=30")))
                net.beforeOpen = { spec ->
                    val url = spec.uri.toString()
                    if (url == root+"small/video.m3u8" && scenario=="missingPlaylist") throw java.io.IOException("offline")
                    if (url == root+"small/init.mp4") when (scenario) {
                        "timeout" -> throw java.net.SocketTimeoutException("alternate")
                        "cancel" -> throw java.io.InterruptedIOException("alternate")
                    }
                }
                val cache = FiniteArchiveMetadataReuse(replaySnapshots = true)
                if (scenario=="revoked") net.afterClose = { uri ->
                    if (uri.toString()==root+"small/init.mp4") cache.clear()
                }
                val scope = cache.scope("ua","auth","entitlement")
                val (mirror, receipt) = scope.withWarmReceipt()
                val warm = F1HlsFeedCapture(net.factory,finiteReuse=mirror,speculativeMetadata=true,metadataScope={"wifi"})
                try {
                    val progress = F1HlsFeedCapture.WarmProgress()
                    assertTrue(warm.warmMetadata(feeds(2).last(),100,ceiling,progress=progress,
                        sharedCamera=true,smallOnboard=!pin){true})
                    assertEquals(ceiling, progress.sharedHeight)
                } finally { warm.reset(); receipt.retireReads() }
                val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={"wifi"})
                try {
                    val targets = mapOf("channel-0" to 540,"channel-1" to ceiling)
                    val before = SpeculativeMemoryAdmission.process.snapshot().first
                    val pressure = if (scenario=="pressure") requireNotNull(
                        SpeculativeMemoryAdmission.process.tryReserve(8L*1024*1024,64L*1024*1024)) else null
                    val prepared = try { runCatching { capture.prepareVod(feeds(2),100,"channel-0",preferredHeight=540,
                        preferredHeights=targets, incumbentLabels=setOf("channel-0"),
                        exactHeights=if (pin) targets else mapOf("channel-0" to 540),
                        quickOnboards=setOf("channel-1"),runningFrameRate=25.0,
                        wideDecoderName=if (scenario == "decoder") "other.decoder" else decoder) } } finally { pressure?.close() }
                    assertEquals(scenario, before, SpeculativeMemoryAdmission.process.snapshot().first)
                    if (scenario=="cancel" || scenario=="revoked") {
                        val error = prepared.exceptionOrNull()
                        assertTrue("$scenario: $error", if (scenario=="cancel") error is java.io.InterruptedIOException
                            else error is kotlinx.coroutines.CancellationException)
                        continue
                    }
                    if (scenario == "decoder" || scenario == "geometry") {
                        prepared.getOrNull()?.close()
                        assertTrue(scenario, prepared.exceptionOrNull() is PermanentCaptureException)
                        if (scenario == "geometry") assertFalse(root + "video.m3u8" in net.requested)
                        continue
                    }
                    val session = prepared.getOrThrow()
                    val expected = if (scenario == "default" || pin || (periodProbe && scenario!="period")) 540 else 270
                    try {
                        assertEquals(540,session.actualSourceDimensions["channel-0"]?.second)
                        assertEquals(scenario,expected,session.actualSourceDimensions["channel-1"]?.second)
                        assertTrue(session.segment(0).isNotEmpty())
                        if (periodProbe) {
                            val uri = root + if (expected == 540) "init.mp4" else "small/init.mp4"
                            val expectedBytes = files.getValue(uri).copyOf()
                            val source = HevcArchiveVodSession::class.java.getDeclaredField("sourceInitialization")
                                .apply { isAccessible=true }.get(session) as ArchiveInitializationBacking
                            source.read { bytes ->
                                assertArrayEquals(scenario,expectedBytes,bytes[1])
                                assertTrue(CmafBoxInspector.inspect(bytes[1]).initializationSegmentPresent)
                            }
                            if (expected == 540) {
                                val key = FiniteArchiveMetadataReuse.InitKey(uri,0L,-1L)
                                val cached = requireNotNull(scope.initializationHit(key,networkScope="wifi"))
                                try { assertArrayEquals(scenario,expectedBytes,cached.bytes) }
                                finally { cached.bytes.fill(0) }
                            }
                            if (scenario in setOf("pressure","samePeriod","shorter"))
                                assertFalse(net.requested.contains(root+"small/init.mp4"))
                        }
                        if (scenario == "preview") System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let { out ->
                            File(out).mkdirs()
                            File(out, "a7-mixed-preview.mp4").outputStream().use { output ->
                                output.write(session.initialization())
                                for (number in 0 until session.segmentCount) output.write(session.segment(number))
                            }
                        }
                    } finally { session.close() }
                    assertEquals(1,net.requested.count { it == master })
                    assertEquals(if (expected == 540 && !periodProbe) 0 else 1,net.requested.count { it == root+"small/video.m3u8" })
                    assertEquals(scenario,if (scenario == "preview") 0 else 1,net.requested.count { it == root+"video.m3u8" })
                    assertEquals(1,net.requested.count { it == "https://media.test/f0/video.m3u8" })
                    if (scenario == "sameMap") {
                        capture.reset()
                        val initReads=net.requested.count { it == root+"init.mp4" }
                        val retry=F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={"wifi"})
                        try {
                            val again=retry.prepareVod(feeds(2),100,"channel-0",preferredHeight=540,
                                preferredHeights=targets, incumbentLabels=setOf("channel-0"),
                                exactHeights=mapOf("channel-0" to 540),quickOnboards=setOf("channel-1"),
                                runningFrameRate=25.0,wideDecoderName=decoder)
                            try {
                                assertEquals(540,again.actualSourceDimensions["channel-1"]?.second)
                                assertTrue(again.segment(0).isNotEmpty())
                                assertEquals(initReads,net.requested.count { it == root+"init.mp4" })
                            } finally { again.close() }
                        } finally { retry.reset() }
                    }
                } finally { capture.reset(); cache.clear() }
            }
        } finally {
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
        }
    }

    @Test fun coldRestartRetriesOnlyInheritedCamerasAfterInspectingTheActualCodedSize() = runBlocking<Unit> {
        val dir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue("HEVC picker fixtures are not configured",dir != null)
        // A one-column decoder cannot hold four padded 1024×640 pictures.
        // Keep the programme and one manual pin, then fit two 512×320s.
        val files = network(4, annexBFile = File(dir!!, "feed_aligned_programme.hevc")).files.toMutableMap()
        val low = network(4, annexBFile = File(dir, "feed_aligned_onboard.hevc")).files
        for (i in 0 until 4) {
            val root = "https://media.test/f$i/"
            val master = root + "master.m3u8"
            for ((url,data) in low) if (url.startsWith(root) && url != master)
                files[root + "small/" + url.removePrefix(root)] = data
            files[master] = (files.getValue(master).decodeToString() + low.getValue(master).decodeToString()
                .substringAfter("#EXTM3U\n").replace("video.m3u8","small/video.m3u8")).toByteArray()
        }
        installFixtureHevcDecoder()
        try {
            for (width in listOf(1024,2048)) {
                val net = Network(files)
                val reader = F1HlsFeedCapture(net.factory, maximumOutputWidth = width)
                try {
                    val desired = feeds(4).associate { it.label to 540 }
                    reader.prepareVod(feeds(4),100,"channel-0",preferredHeight=540,
                        preferredHeights=desired, exactHeights=mapOf("channel-0" to 540,"channel-2" to 540),
                        coldFitOnboards=desired.keys).use { session ->
                        val target = if (width == 1024) 270 else 540
                        assertEquals(listOf(540,target,540,target), feeds(4).map { session.actualSourceDimensions[it.label]?.second })
                        assertEquals(if (width == 1024) 2 else 0,net.requested.count { "/small/video.m3u8" in it })
                        assertTrue(net.requested.none { "/f0/small/" in it || "/f2/small/" in it })
                    }
                } finally { reader.reset() }
            }
        } finally {
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
        }
    }

    @Test fun addingCamerasReusesOnlyTheAuthorizedFiniteReplaySnapshot() = runBlocking<Unit> {
        val files = network(4).files
        for (policy in listOf("", "no-store", "no-cache", "max-age=0")) {
            val net = Network(files, if (policy.isEmpty()) emptyMap() else mapOf("Cache-Control" to listOf(policy)))
            val cache = FiniteArchiveMetadataReuse(replaySnapshots=true)
            suspend fun prepare(count: Int, network: String, token: String = "auth") {
                val capture = F1HlsFeedCapture(net.factory, finiteReuse=cache.scope("ua",token,"entitlement"),
                    metadataScope={ network })
                try {
                    val session = capture.prepareVod(feeds(count),100,"channel-0")
                    try { assertTrue(session.segment(0).isNotEmpty()) } finally { session.close() }
                } finally { capture.reset() }
            }
            try {
                prepare(2,"wifi")
                prepare(4,"wifi")
                val expected = if (policy.isEmpty()) 1 else 2
                for (resource in listOf("master.m3u8","video.m3u8","init.mp4")) {
                    assertEquals("$policy $resource",expected,net.requested.count { it=="https://media.test/f0/$resource" })
                    assertEquals(1,net.requested.count { it=="https://media.test/f3/$resource" })
                }
                prepare(4,"mobile")
                prepare(4,"mobile","other")
                assertEquals(expected+2,net.requested.count { it=="https://media.test/f0/master.m3u8" })
                assertEquals(expected+2,net.requested.count { it=="https://media.test/f0/init.mp4" })
            } finally { cache.clear() }
        }
    }

    @Test fun build28ProgrammeProofRequiresUnexpiredExactGraphNetworkAndOwner() {
        var now = 100L
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true, nowMs = { now })
        val scope = owner.scope("ua","auth","ticket")
        val uri = Uri.parse("https://fixture.test/master.m3u8")
        val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
        val master = parser.parse(uri,"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=20000\nvideo.m3u8\n".byteInputStream())
            as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        fun parse(end: Boolean = true) = parser.parse(uri,
            ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns.m4s\n" +
                if (end) "#EXT-X-ENDLIST\n" else "").byteInputStream())
            as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        val video = parse()
        val clock = parse()
        fun request(selected: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist = video,
                    kind: ArchiveProgrammeProofs.Kind = ArchiveProgrammeProofs.Kind.CAPTION) =
            ArchiveProgrammeProofs.Request("https://fixture.test/text.m3u8",master,selected,clock,kind)
        try {
            scope.rememberProgramme(request(),"wifi",200L,parse(false))
            assertFalse(scope.programmeVerified(request(),"wifi"))
            scope.rememberProgramme(request(),"wifi",200L,parse())
            assertTrue(scope.programmeVerified(request(),"wifi"))
            assertFalse(scope.programmeVerified(request(),"mobile"))
            assertFalse(scope.programmeVerified(request(parse()),"wifi"))
            assertFalse(scope.programmeVerified(request(kind=ArchiveProgrammeProofs.Kind.REQUIRED_AUDIO),"wifi"))
            now = 200L
            assertFalse(scope.programmeVerified(request(),"wifi"))
            scope.rememberProgramme(request(),"wifi",300L,parse())
            assertTrue(scope.programmeVerified(request(),"wifi"))
            val replacement = owner.scope("ua","other","ticket")
            assertFalse(scope.programmeVerified(request(),"wifi"))
            assertFalse(replacement.programmeVerified(request(),"wifi"))
        } finally { owner.clear() }
    }

    @Test fun build28AlreadyCachedFirstCameraPermitsNextPickWithoutInventingAStore() = runBlocking<Unit> {
        val net = network(2)
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true)
        val scope = owner.scope("ua","auth","ticket")
        suspend fun warm(network: String, reused: Boolean) {
            val (picker, receipt) = scope.withWarmReceipt()
            val capture = F1HlsFeedCapture(net.factory,finiteReuse=picker,speculativeMetadata=true,
                metadataScope={network})
            val progress = F1HlsFeedCapture.WarmProgress()
            try {
                val stored = capture.warmMetadata(feeds(2).first(),0,540,progress=progress) { true }
                assertEquals(!reused,stored)
                assertEquals(!reused,progress.published)
                assertEquals(reused,progress.reusedPrerequisites)
                assertEquals(if (reused) 0 to 0 else 2 to 1,receipt.residentMetadata(network))
            } finally { capture.reset() }
        }
        try {
            warm("wifi",false)
            warm("wifi",true)
            warm("mobile",false)
            assertEquals(2,net.requested.count { it.endsWith("master.m3u8") })
        } finally { owner.clear() }
    }

    @Test fun build28SupersededBatchKeepsOnlyIndependentValidatedLaneMetadata() = runBlocking<Unit> {
        val net = network(2)
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true)
        val scope = owner.scope("ua","auth","ticket")
        suspend fun edit(network: String) {
            val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={network})
            try {
                capture.prepareVod(feeds(2),100,"channel-0",incumbentLabels=setOf("channel-0"),
                    programmeReserveMs=7700L).close()
            } finally { capture.reset() }
        }
        try {
            net.beforeOpen = { spec ->
                if (spec.uri.toString().endsWith(".m4s")) throw kotlinx.coroutines.CancellationException("new edit")
            }
            assertTrue(runCatching { edit("wifi") }.isFailure)
            assertTrue(net.requested.any { it.endsWith(".m4s") })
            net.beforeOpen = null
            edit("wifi")
            for (file in listOf("/master.m3u8","/video.m3u8","/init.mp4"))
                assertEquals(file,2,net.requested.count { it.endsWith(file) })
            edit("mobile")
            for (file in listOf("/master.m3u8","/video.m3u8","/init.mp4"))
                assertEquals(file,4,net.requested.count { it.endsWith(file) })
        } finally { owner.clear() }
    }

    @Test fun refreshAtRawCapacityReplacesOnlyItsOwnBytes() {
        val owner = FiniteArchiveMetadataReuse { 100L }
        val scope = owner.scope("ua","auth","ticket")
        val uri = Uri.parse("https://fixture.test/video.m3u8")
        val raw = ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns.m4s\n#EXT-X-ENDLIST\n#")
            .padEnd(512 * 1024,'x').encodeToByteArray()
        val media = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri,raw.inputStream())
        fun key(i:Int) = FiniteArchiveMetadataReuse.PlaylistKey("https://fixture.test/$i.m3u8",null)
        fun store(i:Int) = scope.rememberPlaylistUntil(key(i),media,200L,false,raw,"wifi")
        try {
            repeat(4) { assertTrue(store(it)) }
            val before = owner.lookupSnapshot()
            assertTrue(store(0))
            assertEquals(0L,owner.lookupTotals(before)["PLAYLIST_RAW_CAPACITY_DENIED"])
            assertTrue(store(4))
            assertEquals(1L,owner.lookupTotals(before)["PLAYLIST_RAW_CAPACITY_DENIED"])
            assertNull(scope.playlistHit(key(4))?.raw)
            repeat(4) { assertArrayEquals(raw,scope.playlistHit(key(it))?.raw) }
        } finally { owner.clear() }
    }

    @Test fun build28WideEditsKeepEightLongCameraPlaylistsAndVerifiedProgrammeTracks() = wideReplay(1302)

    @Test fun eightFeedReturnKeepsProgrammeAndVideoAt1396Segments() = wideReplay(1396)

    @Test fun longReplayKeepsEightVideoPlaylistsAt1800Segments() = wideReplay(1800)

    @Test fun tenClearCamerasKeepAllNineOptionalAudioOffersOffTheStartupPath() = runBlocking<Unit> {
        val dir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue("Aligned HEVC fixtures are not configured", dir != null)
        val cameras = feeds(10)
        val files = network(cameras.size, annexBFile = File(dir!!, "feed_aligned.hevc")).files.toMutableMap()
        for (index in cameras.indices) {
            val base = "https://media.test/f$index/"
            val video = files.getValue(base + "video.m3u8").decodeToString()
            val audio = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n"
            files[base + "master.m3u8"] = files.getValue(base + "master.m3u8").decodeToString()
                .replace("#EXTM3U\n", "#EXTM3U\n$audio")
                .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").encodeToByteArray()
            val stamp = "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n"
            files[base + "video.m3u8"] = video.replace("#EXT-X-MAP:", stamp + "#EXT-X-MAP:").encodeToByteArray()
            files[base + "en.m3u8"] = video.lineSequence().filterNot { it.startsWith("#EXT-X-MAP:") }
                .joinToString("\n").replace("#EXTINF:", stamp + "#EXTINF:").replace(".m4s", ".aac").encodeToByteArray()
        }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        try {
            val programme = cameras.first().label
            capture.prepareVod(cameras, 0, programme, commentary = "en",
                startupClock = { ArchiveStartupClock(0, 1f, advancing = false) }).use { session ->
                assertEquals(cameras.map { it.label }, session.sourceLabels)
                assertEquals(10, session.encodedSlotCount)
                assertEquals(10, session.audioUris.size)
                assertEquals(setOf(requireNotNull(session.audioUri)), session.stableAudioUris)
                assertEquals(listOf("https://media.test/f0/en.m3u8"), network.requested.filter { it.endsWith("/en.m3u8") })
                val last = cameras.last().label
                assertTrue(session.programmePending(last))
                session.awaitProgramme(last)
                assertTrue(session.audioUris.getValue(last) in session.stableAudioUris)
                assertTrue(requireNotNull(session.audioUri) in session.stableAudioUris)
            }
        } finally { capture.reset() }
    }

    private fun wideReplay(segments:Int) = runBlocking<Unit> {
        val dir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Full-CTB tiled source fixtures are not configured", dir != null)
        val source = File(dir!!,"source_vod_tiled_2x2.hevc")
        val files = network(8,samplesPerFragment=50,annexBFile=source).files.toMutableMap()
        val base = "https://media.test/f0/"
        files[base+"master.m3u8"] = files.getValue(base+"master.m3u8").decodeToString()
            .replace("#EXTM3U\n","#EXTM3U\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n" +
                "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"cc\",NAME=\"English\",LANGUAGE=\"en\",URI=\"text.m3u8\"\n" +
                "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"cc\",NAME=\"French\",LANGUAGE=\"fr\",URI=\"fr.m3u8\"\n")
            .replace("BANDWIDTH=1000000,","BANDWIDTH=1000000,AUDIO=\"aud\",SUBTITLES=\"cc\",").encodeToByteArray()
        val stamp = "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n"
        fun longPlaylist(suffix:String,map:String = "") = buildString {
            append("#EXTM3U\n#EXT-X-TARGETDURATION:2\n$stamp$map")
            repeat(segments) { append("#EXTINF:2.0,\ns$it.$suffix\n") }
            append("#EXT-X-ENDLIST\n")
        }.encodeToByteArray()
        for (i in 0..7) files["https://media.test/f$i/video.m3u8"] =
            longPlaylist("m4s","#EXT-X-MAP:URI=\"init.mp4\"\n")
        files[base+"en.m3u8"] = longPlaylist("aac")
        files[base+"text.m3u8"] = longPlaylist("vtt")
        files[base+"fr.m3u8"] = longPlaylist("vtt")
        val net = Network(files)
        val owner = FiniteArchiveMetadataReuse(replaySnapshots=true)
        val scope = owner.scope("ua","auth","ticket")
        suspend fun select(count:Int, prior:Int) {
            val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={"wifi"})
            try {
                capture.prepareVod(feeds(count),100,"channel-0",commentary="en",
                    incumbentLabels=feeds(prior).mapTo(mutableSetOf()) { it.label },programmeReserveMs=7_600L).use {
                    assertTrue(requireNotNull(it.audioUri) in it.stableAudioUris)
                    assertEquals(2,it.captionSources.getValue("channel-0").renditions.size)
                }
            } finally { capture.reset() }
        }
        try {
            select(4,1)
            select(8,4)
            select(1,8)
            select(8,1)
            for (resource in listOf("master.m3u8","video.m3u8","init.mp4"))
                assertEquals(resource,8,net.requested.count { it.endsWith(resource) })
            for (resource in listOf("en.m3u8","text.m3u8","fr.m3u8"))
                assertEquals(resource,1,net.requested.count { it.endsWith(resource) })
        } finally { owner.clear() }
    }

    @Test fun build27TraceNineReusesFinitePrerequisitesAtTwentyPointTwoSecondsOnlyUntilOriginalDeadline() = runBlocking<Unit> {
        for ((policy, expectedReads) in listOf("" to 1, "max-age=10" to 2, "no-store" to 2)) {
            val headers = if (policy.isEmpty()) emptyMap() else mapOf("Cache-Control" to listOf(policy))
            val net = Network(network(2).files, headers)
            var now = android.os.SystemClock.elapsedRealtime()
            val cache = FiniteArchiveMetadataReuse(replaySnapshots = true, nowMs = { now })
            val scope = cache.scope("ua","auth","entitlement")
            suspend fun edit() {
                val capture = F1HlsFeedCapture(net.factory, finiteReuse = scope, metadataScope = { "wifi" })
                try { capture.prepareVod(feeds(2), 100, "channel-0").close() }
                finally { capture.reset() }
            }
            try {
                edit()
                val start = android.os.SystemClock.elapsedRealtime()
                now = start + 20_249L
                edit()
                fun checkRequests(expected: Int) {
                    for (feed in 0..1) for (resource in listOf("master.m3u8","video.m3u8","init.mp4"))
                        assertEquals("$policy $resource",expected,net.requested.count { it=="https://media.test/f$feed/$resource" })
                }
                checkRequests(expectedReads)
                val local = policy.isEmpty()
                if (local) {
                    now = start + 38_180L
                    edit()
                    checkRequests(1)
                }
                now = start + (if (local) FiniteArchiveMetadataReuse.REPLAY_METADATA_MS else FiniteArchiveMetadataReuse.MAX_TTL)
                edit()
                checkRequests(expectedReads + 1)
                if (local) {
                    assertTrue(cache.lookupTotals().getValue("PLAYLIST_EXPIRED") >= 4L)
                    assertTrue(cache.lookupTotals().getValue("INIT_EXPIRED") >= 2L)
                }
            } finally { cache.clear() }
        }
    }

    @Test fun pickerBorrowsExactFreshVideoWithoutTyingItToThePickerLifetime() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua", "account", "entitlement")
        val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
        val root = "https://fixture.test/"
        val url = root + "master.m3u8"
        val master = parser.parse(Uri.parse(url),
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvideo.m3u8\n".byteInputStream())
            as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        val variant = root + "video.m3u8"
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\nsegment.m4s\n#EXT-X-ENDLIST\n"
        val media = parser.parse(Uri.parse(variant), playlist.byteInputStream())
            as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        val init = FiniteArchiveMetadataReuse.InitKey(root + "init.mp4", 0, -1)
        val key = FiniteArchiveMetadataReuse.FragmentKey(root + "segment.m4s", 0, 2, "digest", 0, 2_000_000, 0)
        val bytes = byteArrayOf(1, 2)
        val network = "wifi"
        assertTrue(scope.rememberPlaylistUntil(FiniteArchiveMetadataReuse.PlaylistKey(url, null),
            master, 500L, false, null, network))
        assertTrue(scope.rememberPlaylistUntil(FiniteArchiveMetadataReuse.PlaylistKey(variant, master),
            media, 500L, false, null, network))
        assertTrue(scope.rememberInitUntil(init, bytes, 500L, networkScope = network))
        assertTrue(scope.rememberReplayFragment(key, bytes, 400L, 16L, scope.fragmentTicket()!!,
            network, false, expiresAtMs = 300L))
        val (_, receipt) = scope.withWarmReceipt()
        val time = 42_000_000L
        fun source(net: String = network, requested: FiniteArchiveMetadataReuse.FragmentKey = key) =
            PickerFragmentTransfer.Source(requested, net, "driver", 540, variant, time)
        val counters = cache.lookupSnapshot()
        assertFalse(receipt.noteResident(source("mobile"), url, master, media, init, 2))
        assertFalse(receipt.noteResident(source(requested = key.copy(initDigest = "other")), url, master, media, init, 2))
        assertFalse(receipt.noteResident(source(), url, master, media, init, 1))
        assertTrue(receipt.noteResident(source(), url, master, media, init, 2))
        assertTrue(receipt.hasPreparedFragment)
        assertEquals(0L, cache.lookupTotals(counters)["FRAGMENT_COPY_OUT_BYTES"])
        val requests = mapOf("driver" to (url to 540))
        assertTrue(receipt.readyBefore(network, System.nanoTime(), time, 2_000_000L, requests))
        assertFalse(receipt.readyBefore(network, System.nanoTime(), time + 2_000_000L, 2_000_000L, requests))
        receipt.retireReads()
        assertArrayEquals(bytes, scope.fragment(key, networkScope = network))
        now = 300L
        assertFalse(scope.withWarmReceipt().second.noteResident(source(), url, master, media, init, 2))
    }

    @Test fun wideEditRetainsExactMasterWithoutExtendingExpiryOrClaimingAHit() {
        var now = 100L
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true, nowMs = { now })
        val scope = owner.scope("ua","auth","ticket")
        val uri = Uri.parse("https://fixture.test/master.m3u8")
        val key = FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(),null)
        val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
        val master = parser.parse(uri,"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=20000\nvideo.m3u8\n".byteInputStream())
            as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        val body = buildString {
            append("#EXTM3U\n#EXT-X-TARGETDURATION:1\n")
            repeat(1396) { append("#EXTINF:1,\ns$it.m4s\n") }
            append("#EXT-X-ENDLIST\n")
        }
        val media = parser.parse(uri,body.byteInputStream())
        fun addTrack(i:Int) = assertTrue(scope.rememberPlaylistUntil(
            key.copy(uri="https://fixture.test/$i.m3u8",master=master),media,300L,false,null,"wifi"))
        try {
            assertTrue(scope.rememberPlaylistUntil(key,master,200L,false,null,"wifi"))
            repeat(5,::addTrack)
            scope.prioritizeMasters(setOf(uri.toString()),"wifi")
            val before = owner.lookupSnapshot()
            for (i in 5..11) addTrack(i)
            assertEquals(1L,owner.lookupTotals(before)["PLAYLIST_CAPACITY_EVICTED"])
            assertEquals(0L,owner.lookupTotals()["PLAYLIST_HIT"])
            assertSame(master,scope.playlist(key))
            now = 200L
            assertNull(scope.playlist(key))
        } finally { owner.clear() }
    }

    @Test fun missingLifetimeRefetchesAndReusesOnlyIdenticalFiniteParses() = runBlocking {
        for (policy in listOf("", "no-store", "no-cache", "max-age=0")) {
            val net=Network(network(4).files,if(policy.isEmpty()) emptyMap() else mapOf("Cache-Control" to listOf(policy)))
            val cache=FiniteArchiveMetadataReuse()
            val scope=cache.scope("ua","auth","entitlement")
            try {
                repeat(2) {
                    val capture=F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={"wifi"})
                    try {
                        val session=capture.prepareVod(feeds(4),100,"channel-0")
                        try { assertTrue(session.segment(0).isNotEmpty()) } finally { session.close() }
                    } finally { capture.reset() }
                }
                assertEquals(2,net.requested.count { it=="https://media.test/f0/master.m3u8" })
                assertEquals(0L,cache.lookupTotals()["PLAYLIST_HIT"])
                assertEquals(policy,policy.isEmpty(),cache.lookupTotals().getValue("PARSE_BODY_REUSED")>0)
                assertEquals(policy,policy.isEmpty(),cache.lookupTotals().getValue("PARSE_BODY_STORED")>0)
            } finally { cache.clear() }
        }
    }

    @Test fun parsedPlaylistCarriesIndependentRawBytesAndOriginalDeadline() {
        var now=100L
        val cache=FiniteArchiveMetadataReuse { now }
        val scope=cache.scope("ua", "auth", "entitlement")
        val uri=Uri.parse("https://fixture.test/video.m3u8")
        val raw="#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns.m4s\n#EXT-X-ENDLIST\n".toByteArray()
        val parsed=androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri,raw.inputStream())
        val key=FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(),null)
        val networkScope=Any()
        assertTrue(scope.rememberPlaylistUntil(key,parsed,500L,true,raw,networkScope))
        raw.fill(0)
        now=300L
        val parsedOnly=scope.playlistHit(key,networkScope=networkScope,requireNetworkScope=true,includeRaw=false)!!
        assertSame(parsed,parsedOnly.value)
        assertNull(parsedOnly.raw)
        assertEquals(500L,parsedOnly.expiresAtMs)
        assertNull(scope.playlistHit(key,networkScope=Any(),requireNetworkScope=true,includeRaw=false))
        val hit=scope.playlistHit(key)!!
        assertEquals(500L,hit.expiresAtMs)
        assertSame(networkScope,hit.rawScope)
        assertTrue(hit.raw!!.isNotEmpty())
        hit.raw.fill(0)
        assertNotEquals(0,scope.playlistHit(key)!!.raw!![0].toInt())
        assertNull(scope.playlistHit(key.copy(uri="https://fixture.test/other")))
        assertNull(scope.playlistHit(key,networkScope=Any(),requireNetworkScope=true))
        assertNull(scope.playlistHit(key,networkScope=null,requireNetworkScope=true))
        assertNotNull(scope.playlistHit(key,networkScope=networkScope,requireNetworkScope=true))
        now=500L
        assertNull(scope.playlistHit(key))
        assertFalse(scope.rememberPlaylistUntil(key,parsed,500L,false,byteArrayOf(1),networkScope))
    }
    @Test fun warmReceiptRequiresExactForegroundNetworkAndAuthScope() {
        val cache = FiniteArchiveMetadataReuse { 100L }
        val scope = cache.scope("ua", "auth", "entitlement")
        val (warmScope, receipt) = scope.withWarmReceipt()
        val uri = Uri.parse("https://fixture.test/playlist.m3u8")
        val raw = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns.m4s\n#EXT-X-ENDLIST\n".toByteArray()
        val playlist = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri, raw.inputStream())
        val key = FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(), null)
        val network = Any()
        val consumingScope = scope.expectingReceipt(receipt)
        assertTrue(warmScope.rememberPlaylistUntil(key, playlist, 500, true, raw, network))
        assertNull(scope.playlistHit(key, networkScope = Any(), requireNetworkScope = true))
        assertNull(scope.playlistHit(key, networkScope = null, requireNetworkScope = true))
        assertEquals(0, receipt.consumedPlaylists())
        assertNotNull(scope.playlistHit(key, speculative = true, networkScope = network, requireNetworkScope = true))
        assertEquals(0, receipt.consumedPlaylists())
        // An unrelated foreground can use the entry without claiming this action.
        assertNotNull(scope.playlistHit(key, networkScope = network, requireNetworkScope = true))
        assertEquals(0, receipt.consumedPlaylists())
        assertNotNull(consumingScope.playlistHit(key, networkScope = network, requireNetworkScope = true))
        assertEquals(1, receipt.consumedPlaylists())
        assertNotNull(consumingScope.playlistHit(key, networkScope = network, requireNetworkScope = true))
        assertEquals(1, receipt.consumedPlaylists())
        val (oldScope, staleReceipt) = scope.withWarmReceipt()
        assertTrue(oldScope.rememberPlaylistUntil(key, playlist, 500, true, raw, network))
        cache.scope("ua", "different-auth", "entitlement")
        assertNull(scope.playlistHit(key, networkScope = network, requireNetworkScope = true))
        assertEquals(0, staleReceipt.consumedPlaylists())
        cache.clear()
    }

    @Test fun movingProbeReusesValidatedManifestButReadsTheNewGroup() = runBlocking {
        val network = network(2)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 100, "channel-0")
        try {
            val manifest = requireNotNull(session.preparedStaticManifest())
            assertTrue(network.requested.none { it.endsWith("s1.m4s") })
            session.prepare(1100)
            assertSame(manifest, session.preparedStaticManifest())
            assertEquals(2, network.requested.count { it.endsWith("s1.m4s") })
            assertTrue(session.segment(1).isNotEmpty())
        } finally { session.close(); capture.reset() }
    }

    @Test fun relayProbeUsesCurrentPositionForBothTheMapAndFirstMediaGroup() = runBlocking {
        val files = network(2).files.toMutableMap()
        for (index in 0 until 2) {
            val prefix = "https://media.test/f$index/"
            files[prefix + "later.mp4"] = files.getValue(prefix + "init.mp4")
            files[prefix + "video.m3u8"] = files.getValue(prefix + "video.m3u8").decodeToString()
                .replace("#EXTINF:1.0,\ns1.m4s", "#EXT-X-MAP:URI=\"later.mp4\"\n#EXTINF:1.0,\ns1.m4s")
                .encodeToByteArray()
        }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        try {
            capture.prepareVod(feeds(2), 100, "channel-0", relayProbePosition = {
                assertEquals(2, network.requested.count { it.endsWith("/video.m3u8") })
                assertTrue(network.requested.none { it.endsWith(".m4s") })
                1_100L
            }).use { session ->
                assertEquals(2, network.requested.count { it.endsWith("/later.mp4") })
                assertEquals(2, network.requested.count { it.endsWith("/s1.m4s") })
                assertTrue(network.requested.none { it.endsWith("/init.mp4") || it.endsWith("/s0.m4s") })
                val cancelled = try {
                    Thread.currentThread().interrupt()
                    runCatching { session.checkRelayTimeline(1_100L) }.exceptionOrNull()
                } finally {
                    Thread.interrupted()
                }
                assertTrue(cancelled is java.io.InterruptedIOException)
                // Cancelling a validation does not invalidate the installed media.
                session.checkRelayTimeline(1_100L)
            }
        } finally { capture.reset() }
    }

    @Test fun mismatchedFuturePeriodBlocksMovingHandoffBeforeTheNextRead() = runBlocking {
        val original = network(2)
        val files = original.files.mapValues { (uri, data) ->
            if (uri.endsWith("f1/video.m3u8")) data.toString(Charsets.UTF_8).replace(
                "#EXTINF:1.0,\ns1.m4s", "#EXT-X-DISCONTINUITY\n#EXTINF:1.0,\ns1.m4s"
            ).toByteArray() else data
        }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        try {
            val clock = ArchiveStartupClock(100, 1f, true, upcomingCameraChange = true)
            val session = capture.prepareVod(feeds(2), 100, "channel-0")
            try {
                assertTrue(session.segment(0).isNotEmpty())
                try {
                    if (session.adaptiveVideoEligible) session.prepareMovingCamera(clock, { clock })
                    else session.prepare(100, clock)
                    fail("An incoming camera cannot inherit an incompatible timeline")
                } catch (expected: ArchiveVodMediaException) {
                    assertTrue(expected.reason, expected.reason.contains("PERIOD"))
                    assertEquals(ArchiveTimelineBarrier("channel-1",1000),expected.barrier)
                    assertFalse(expected.retryable)
                }
                assertTrue(network.requested.none { it.endsWith("s1.m4s") })
            } finally { session.close() }
        } finally { capture.reset() }
    }

    @Test fun distantPeriodAllowsMovingHandoffButCannotBeReadOrRelayed() = runBlocking<Unit> {
        val original = network(2)
        val files = original.files.mapValues { (uri, data) ->
            if (!uri.endsWith("video.m3u8")) data else {
                val extra = buildString {
                    for (n in 2..126) {
                        if (n == 120 && uri.endsWith("f1/video.m3u8")) append("#EXT-X-DISCONTINUITY\n")
                        append("#EXTINF:1.0,\ns$n.m4s\n")
                    }
                }
                data.decodeToString().replace("#EXTINF:1.0,\ns0.m4s",
                    "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXTINF:1.0,\ns0.m4s")
                    .replace("#EXT-X-ENDLIST", extra + "#EXT-X-ENDLIST").encodeToByteArray()
            }
        }
        val net = Network(files)
        val capture = F1HlsFeedCapture(net.factory)
        try {
            val session = capture.prepareVod(feeds(2), 100, "channel-0")
            try {
                assertTrue(session.adaptiveVideoEligible)
                session.prepare(100, ArchiveStartupClock(100, 1f, true, upcomingCameraChange = true))
                assertTrue(session.timelineBarriers(100).isEmpty())
                val barrier = mapOf("channel-1" to 120_000L)
                assertEquals(barrier, session.timelineBarriers(29_000))
                assertEquals(barrier, session.timelineBarriers(120_000))
                assertTrue(session.timelineBarriers(100).isEmpty())
                for (attempt in listOf<() -> Unit>({ session.checkRelayTimeline(100) }, { session.segment(120) })) {
                    try { attempt(); fail("An incompatible period must fail closed") }
                    catch (failure: ArchiveVodMediaException) {
                        assertTrue(failure.reason, failure.reason.contains("PERIOD"))
                        assertFalse(failure.retryable)
                    }
                }
                assertTrue(net.requested.none { it.endsWith("s120.m4s") })
                assertTrue(session.segment(0).isNotEmpty())
            } finally { session.close() }
        } finally { capture.reset() }
    }

    @Test fun unrelatedFutureDiscontinuityAndGapDoNotRejectTheCurrentReplayPeriod() = runBlocking {
        val original = network(2)
        val changed = original.files.mapValues { (uri, data) ->
            if (uri.endsWith("video.m3u8")) data.toString(Charsets.UTF_8).replace(
                "#EXTINF:1.0,\ns1.m4s", "#EXT-X-DISCONTINUITY\n#EXT-X-GAP\n#EXTINF:1.0,\ns1.m4s"
            ).toByteArray() else data
        }
        val network = Network(changed)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 100, "channel-0")
        try {
            assertEquals(2, session.sourceLabels.size)
            assertTrue(session.segment(0).isNotEmpty())
            assertTrue(network.requested.none { it.endsWith("s1.m4s") })
            try { session.segment(1); fail("A requested HLS gap must fail closed") }
            catch (expected: ArchiveVodMediaException) {
                assertTrue(expected.reason.contains("gap", ignoreCase = true))
            }
        } finally { session.close(); capture.reset() }
    }

    @Test fun changedMapIsCheckedAtUseAndMustMatchTheValidatedInitializationExactly() = runBlocking {
        val original = network(2)
        val changed = original.files.toMutableMap()
        for (i in 0..1) {
            val playlistUri = "https://media.test/f$i/video.m3u8"
            changed[playlistUri] = changed.getValue(playlistUri).toString(Charsets.UTF_8).replace(
                "#EXTINF:1.0,\ns1.m4s", "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"rotated-init.mp4\"\n#EXTINF:1.0,\ns1.m4s"
            ).toByteArray()
            changed["https://media.test/f$i/rotated-init.mp4"] =
                changed.getValue("https://media.test/f$i/init.mp4").copyOf().apply {
                    this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
                }
        }
        val network = Network(changed)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 100, "channel-0")
        try {
            try { session.segment(1); fail("Changed init bytes must never be fed under the old decoder configuration") }
            catch (expected: ArchiveVodMediaException) {
                assertTrue(expected.reason, expected.reason.contains("initialization changed"))
                assertFalse(expected.retryable)
            }
            assertTrue(network.requested.any { it.endsWith("rotated-init.mp4") })
        } finally { session.close(); capture.reset() }
    }

    @Test fun finiteAdmissionHandsUnfinishedDataFeedToRollingWithoutCreatingVod() = runBlocking {
        val original = network(2)
        val files = original.files.mapValues { (uri, bytes) ->
            if (uri.endsWith("f1/video.m3u8")) bytes.toString(Charsets.UTF_8)
                .replace("#EXT-X-ENDLIST", "").toByteArray() else bytes
        }
        val net = Network(files)
        val capture = F1HlsFeedCapture(net.factory)
        try {
            try {
                capture.prepareVod(feeds(2), 100, "channel-0").close()
                fail("An unfinished playlist must never be published as finite VOD")
            } catch (expected: GrowingArchiveBackendRequired) { }
            assertFalse(net.requested.any { it.endsWith(".m4s") || it.endsWith(".key") })
        } finally { capture.reset() }
    }

    @Test fun growingMixedEndedAndOpenPlaylistsUseVerifiedAudioClockAndRealCmaf() = runBlocking {
        val original = network(2)
        val epoch = java.time.Instant.parse("2026-11-28T16:00:00Z").toEpochMilli() * 1000L
        val files = original.files.mapValues { (uri, bytes) ->
            if (uri.endsWith("video.m3u8")) bytes.toString(Charsets.UTF_8)
                .replace("#EXT-X-MAP:", "#EXT-X-PROGRAM-DATE-TIME:2026-11-28T16:00:00Z\n#EXT-X-MAP:")
                .let { if (uri.endsWith("f1/video.m3u8")) it.replace("#EXT-X-ENDLIST", "") else it }
                .toByteArray() else bytes
        }
        val net = Network(files)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", net.factory)
        val reference = GrowingHlsClock.Reference("channel-0", epoch)
        try {
            val missing = capture.captureAtPosition("growing", feeds(2), 100, allowGrowing = true)
            assertTrue(missing.failure?.retryable == true)
            assertFalse(net.requested.any { it.endsWith(".m4s") })
            val first = capture.captureAtPosition("growing", feeds(2), 100,
                growingReference = reference, allowGrowing = true)
            assertNull(first.detail, first.failure)
            assertTrue(capture.clearOutput)
            assertEquals(2, first.capturedFeeds)
            val next = capture.captureAtPosition("growing", feeds(2), 1100,
                growingReference = reference, allowGrowing = true)
            assertNull(next.detail, next.failure)
            assertEquals(CmafWindowTiming(0, 2_000_000), next.outputTiming)
            capture.outputWindow("growing")!!.zero()
            assertTrue(net.requested.none { it.contains("license") || it.endsWith(".key") })
        } finally { capture.reset() }
    }

    private class Network(val files: Map<String, ByteArray>,
                          val headers: Map<String,List<String>> = emptyMap()) {
        private val requestLog = java.util.Collections.synchronizedList(mutableListOf<String>())
        // Parallel capture/metadata workers write while tests inspect the
        // log. synchronizedList protects add, not iteration. Give every
        // assertion one immutable snapshot taken under the same monitor.
        val requested: List<String> get() = synchronized(requestLog) { requestLog.toList() }
        var onlyCacheMedia = false
        var beforeOpen: ((DataSpec) -> Unit)? = null
        var afterClose: ((Uri) -> Unit)? = null
        val factory = DataSource.Factory {
            object : DataSource {
                private var delegate: ByteArrayDataSource? = null
                override fun addTransferListener(listener: TransferListener) {}
                override fun open(spec: DataSpec): Long {
                    requestLog += spec.uri.toString()
                    beforeOpen?.invoke(spec)
                    delegate = ByteArrayDataSource(files[spec.uri.toString()] ?: error("Unexpected media request"))
                    return delegate!!.open(spec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = delegate!!.read(buffer, offset, length)
                override fun getUri(): Uri? = delegate?.uri
                override fun getResponseHeaders(): Map<String,List<String>> =
                    if (onlyCacheMedia && !uri.toString().endsWith(".m4s")) emptyMap() else headers
                override fun close() {
                    val read = delegate?.uri
                    delegate?.close()
                    if (read != null) afterClose?.invoke(read)
                }
            }
        }
    }

    @Test fun fourCameraVodPreparationFetchesIndependentOffersAndFragmentsConcurrently() = runBlocking {
        val network = network(4)
        val manifests = java.util.concurrent.CountDownLatch(4)
        val fragments = java.util.concurrent.CountDownLatch(4)
        network.beforeOpen = { spec ->
            val barrier = when {
                spec.uri.toString().endsWith("master.m3u8") -> manifests
                spec.uri.toString().endsWith(".m4s") -> fragments
                else -> null
            }
            if (barrier != null) {
                barrier.countDown()
                check(barrier.await(8, java.util.concurrent.TimeUnit.SECONDS)) { "Independent feeds were loaded serially" }
            }
        }
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(4), 100, "channel-0")
        try {
            assertEquals(0L, manifests.count)
            assertEquals(0L, fragments.count)
            assertEquals(3840, session.width)
        } finally { session.close(); capture.reset() }
    }

    @Test fun exactArchiveActionRecordsFirstProbeBodyAndInspectionLanes() = runBlocking {
        val net = network(2)
        val trace = app.grandvisor.SelectionPresentationTrace(7, 1, System.nanoTime(),
            setOf("channel-0", "channel-1"), null)
        val capture = F1HlsFeedCapture(net.factory, actionTrace = trace)
        val session = capture.prepareVod(feeds(2), 100, "channel-0")
        try {
            val spans = trace.report("IN_PROGRESS").getJSONObject("actionStages").getJSONArray("spans")
            fun matches(stage: String, lane: Int): Int = (0 until spans.length()).count {
                val span = spans.getJSONObject(it)
                span.getString("stage") == stage && span.getInt("lane") == lane && span.getString("result") == "COMPLETE"
            }
            for (lane in 0..1) {
                assertEquals(1, matches("BODY", lane))
                assertEquals(1, matches("INSPECTION", lane))
            }
        } finally { session.close(); capture.reset() }
    }

    @Test fun eightSourceForegroundJoinsDelayedWarmGroupWithoutDuplicateRequests() = runBlocking {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Full-CTB tiled source fixtures are not configured", tileDir != null)
        val source = File(tileDir!!, "source_vod_tiled_2x2.hevc")
        val alternate = File(tileDir, "source_vod_alt_tiled_2x2.hevc")
        assumeTrue("Full-CTB tiled source fixtures are missing", source.isFile && alternate.isFile)
        val net = network(8, samplesPerFragment = 50, annexBFile = source, alternateAnnexBFile = alternate, repeatIndependentGroups = 2)
        assertTrue("Fixture needs a second independently decodable group",
            (0 until 8).all { "https://media.test/f$it/s1.m4s" in net.files })
        val entered = java.util.concurrent.CountDownLatch(4)
        val release = java.util.concurrent.CountDownLatch(1)
        val capture = F1HlsFeedCapture(net.factory)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var session: HevcArchiveVodSession? = null
        try {
            val acquired = capture.prepareVod(feeds(8), 100, "channel-0")
            session = acquired
            net.beforeOpen = { spec ->
                if (spec.uri.toString().endsWith("/s1.m4s")) {
                    entered.countDown()
                    check(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            acquired.segment(0).fill(0) // Actual request permits bounded following warmup.
            assertTrue("four bounded prefetch workers should reach their source opens",
                entered.await(8, java.util.concurrent.TimeUnit.SECONDS))
            val demand = executor.submit<ByteArray> {
                acquired.segment(1)
            }
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4)
            while (!demand.isDone && acquired.segmentSubscribers(1) < 2) {
                assertTrue("foreground did not join production", System.nanoTime() < deadline)
                Thread.sleep(5)
            }
            assertFalse("foreground completed before warm group release", demand.isDone)
            release.countDown()
            demand.get(12, java.util.concurrent.TimeUnit.SECONDS).fill(0)
            for (i in 0 until 8) assertEquals("source $i must be fetched exactly once", 1,
                net.requested.count { it == "https://media.test/f$i/s1.m4s" })
        } finally {
            release.countDown()
            executor.shutdownNow()
            session?.close()
            capture.reset()
        }
    }

    @Test fun duplicateClearRollingLabelsCannotPublishAmbiguousSourceSizes() {
        val files = network(2).files
        val composition = ClearCmafArchiveComposition()
        val sources = (0..1).map { i ->
            val root = "https://media.test/f$i/"
            HevcClearCmafGridComposer.Feed(files.getValue(root + "init.mp4"),
                listOf(files.getValue(root + "s0.m4s")), "same-camera")
        }
        try {
            composition.compose(sources)
            fail("Duplicate source labels must fail before publication")
        } catch (error: IllegalArgumentException) {
            assertEquals("Clear rolling source labels must be unique", error.message)
            assertFalse(composition.hasOutput())
        } finally { composition.reset() }
    }

    private fun fixtureSourceSizes(network: Network, count: Int) = (0 until count).associate { i ->
        val master = network.files.getValue("https://media.test/f$i/master.m3u8").decodeToString()
        val (width, height) = master.substringAfter("RESOLUTION=").substringBefore('\n').split('x').map { it.toInt() }
        "channel-$i" to (width to height)
    }

    @Test fun webDashPlayerTmHlsFeedsReachARealClearComposedOutput() = runBlocking {
        for (count in 2..4) {
            val network = network(count)
            val capture = F1ArchiveFeedCapture("test", "authorised-test", "entitled-test", network.factory)
            val feeds = feeds(count)
            val snapshot = capture.captureAtPosition("native-hls-$count", feeds, 100)
            assertNull(snapshot.detail, snapshot.failure)
            assertEquals(count, snapshot.capturedFeeds)
            assertEquals(setOf(ManifestProtocol.HLS), snapshot.actualManifests.values.toSet())
            assertTrue(capture.clearOutput)
            val output = capture.outputWindow("native-hls-$count")!!
            val version = requireNotNull(output.publicationVersion)
            assertTrue(version > 0)
            assertEquals(version, capture.latestOutputVersion("native-hls-$count"))
            // The fixture data source supplies bytes without a verified origin identity.
            assertNull(capture.protectedSourceRead("native-hls-$count", version, 1))
            assertEquals(1, output.fragments.size)
            assertEquals(fixtureSourceSizes(network, count), output.fragments.single().sourceSizes)
            assertEquals(960 * count, output.fragments.single().width)
            assertEquals(540, output.fragments.single().height)
            val packaged = ProtectedHevcComposedDashPackageBuilder.build(output, null,
                output.fragments.first().baseDecodeTimeTicks, System.currentTimeMillis(), clearOutput = true)
            assertEquals(1, Regex("<Representation ").findAll(packaged.manifest).count())
            assertFalse(packaged.manifest.contains("ContentProtection"))
            assertEquals(1, CmafBoxInspector.inspect(output.initializationSegment).tracks.size)
            assertTrue(network.requested.none { it.contains("CONTENT/PLAY") || it.contains("license") })
            packaged.zero(); output.zero(); capture.reset()
        }
    }

    @Test fun singleVariantCommonLiveRungsOverlapButNeverReadAcrossGaps() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"hvc1.1.6.L93.B0\",RESOLUTION=960x540\nvideo.m3u8\n"
        val video = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n#EXT-X-GAP\n#EXTINF:2,\nv.m4s\n"
        val net = Network(buildMap {
            repeat(2) { i ->
                put("https://media.test/f$i/master.m3u8", master.toByteArray())
                put("https://media.test/f$i/video.m3u8", video.toByteArray())
            }
        })
        val incomingPlaylist = java.util.concurrent.CountDownLatch(1)
        net.beforeOpen = { spec ->
            when (spec.uri.toString()) {
                "https://media.test/f0/master.m3u8" -> check(incomingPlaylist.await(5, java.util.concurrent.TimeUnit.SECONDS))
                "https://media.test/f1/video.m3u8" -> incomingPlaylist.countDown()
            }
        }
        val common = feeds(2)
        val capture = F1HlsFeedCapture(net.factory)
        try {
            val result = capture.captureAtPosition("live-common", common, 0, live = true)
            assertEquals(0L, incomingPlaylist.count)
            assertTrue(result.detail.orEmpty().contains("gap"))
            assertEquals(0, result.capturedFeeds)
            assertEquals(4, net.requested.count { it.endsWith(".m3u8") })
            assertTrue(net.requested.none { it.endsWith(".m4s") })
        } finally { capture.reset() }
    }

    @Test fun rollingHlsCarryThroughApplyUsesFreshAuthorizedMasterAndPlaylistOnce() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"hvc1.1.6.L93.B0\",RESOLUTION=960x540\nvideo.m3u8\n"
        val video = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n" +
            "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\nv.m4s\n"
        val sources = feeds(2)
        val files = buildMap {
            repeat(2) { i ->
                put("https://media.test/f$i/master.m3u8", master.toByteArray())
                put("https://media.test/f$i/video.m3u8", video.toByteArray())
            }
        }
        val networkEpoch = app.grandvisor.DefaultNetworkEpochReducer.Snapshot(1, true, 7)
        for (mode in listOf("max-age=8", "no-store", "handover")) {
            val directive = if (mode == "handover") "max-age=8" else mode
            val epoch = java.util.concurrent.atomic.AtomicReference(networkEpoch)
            val net = Network(files, mapOf("Cache-Control" to listOf(directive)))
            val authority = RollingFeedAuthority("ua", "account", "offer", net.factory) { epoch.get() }
            val probe = F1HlsFeedCapture(net.factory, rollingAuthority = authority)
            val prepared = try { requireNotNull(probe.preparePublishedFeed(sources[1])) }
                finally { probe.reset() }
            assertEquals(2, net.requested.count { it.contains("/f1/") && it.endsWith(".m3u8") })
            if (mode == "handover") net.beforeOpen = { spec ->
                if (spec.uri.toString().endsWith("/f0/master.m3u8"))
                    epoch.set(app.grandvisor.DefaultNetworkEpochReducer.Snapshot(2,true,8))
            }
            val apply = F1HlsFeedCapture(net.factory, rollingAuthority = authority)
            try {
                val result = apply.captureAtPosition("rolling-handoff", sources, 0L, live = true,
                    published = listOf(prepared))
                assertEquals(0, result.capturedFeeds)
                assertTrue(net.requested.any { it.contains("/f1/") && it.endsWith("/init.mp4") } ||
                    net.requested.any { it.contains("/f0/") && it.endsWith("/init.mp4") })
                assertEquals(if (mode == "max-age=8") 2 else 4,
                    net.requested.count { it.contains("/f1/") && it.endsWith(".m3u8") })
                val before = net.requested.count { it.endsWith("/f1/master.m3u8") }
                apply.captureAtPosition("rolling-handoff", sources, 0L, live = true)
                assertEquals(before, net.requested.count { it.endsWith("/f1/master.m3u8") })
                assertTrue(net.requested.count { it.endsWith("/f1/video.m3u8") } >= 2)
            } finally {
                prepared.close()
                apply.reset()
            }
        }
    }

    @Test fun rollingHlsJoinsAnOpenedOfferWhileTheProgrammeManifestContinues() = runBlocking<Unit> {
        val sources = feeds(2)
        val net = Network(network(2).files, mapOf("Cache-Control" to listOf("max-age=8")))
        val authority = RollingFeedAuthority("ua", "account", "offer", net.factory) {
            app.grandvisor.DefaultNetworkEpochReducer.Snapshot(1, true, 7)
        }
        val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        net.beforeOpen = { spec ->
            when (spec.uri.toString()) {
                sources[1].manifestUrl -> {
                    opened.complete(Unit)
                    check(release.await(4, java.util.concurrent.TimeUnit.SECONDS))
                }
                sources[0].manifestUrl -> release.countDown()
            }
        }
        val owner = this
        val pool = PublishedReadPool(1)
        pool.retain(sources, android.os.SystemClock.elapsedRealtime())
        val probe = F1HlsFeedCapture(net.factory, rollingAuthority = authority)
        val capture = F1HlsFeedCapture(net.factory, rollingAuthority = authority)
        val producer = async {
            pool.acquire(owner, sources[1], 4_000L) { probe.preparePublishedFeed(sources[1], replay = true) }
        }
        try {
            kotlinx.coroutines.withTimeout(4_000L) { opened.await() }
            val snapshot = capture.captureAtPosition("joined-rolling", sources, 100,
                openedOffer = { feed, protocol ->
                    assertEquals(app.grandvisor.ManifestProtocol.HLS, protocol)
                    kotlinx.coroutines.withContext(owner.coroutineContext.minusKey(kotlinx.coroutines.Job)) {
                        pool.takeOpened(feed, 4_000L) { true }
                    }
                })
            assertNull(snapshot.detail, snapshot.failure)
            assertEquals(2, snapshot.capturedFeeds)
            assertEquals(1, net.requested.count { it == sources[1].manifestUrl })
            producer.await()
        } finally {
            release.countDown()
            producer.cancelAndJoin()
            pool.close()
            probe.reset()
            capture.reset()
        }
    }

    @Test fun preparedRollingMasterKeepsUncappedInventoryWithoutSelectingAboveReceiverLimit() = runBlocking {
        val sources = feeds(2)
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS="hvc1.1.6.L93.B0",RESOLUTION=960x540
            video.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,CODECS="hvc1.1.6.L93.B0",RESOLUTION=1280x720
            higher.m3u8
        """.trimIndent()
        val video = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n" +
            "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\nv.m4s\n"
        val files = buildMap {
            for (feed in sources) {
                put(feed.manifestUrl, master.toByteArray())
                put(feed.manifestUrl.replace("master", "video"), video.toByteArray())
            }
        }
        val net = Network(files, mapOf("Cache-Control" to listOf("max-age=8")))
        val authority = RollingFeedAuthority("ua", "account", "offer", net.factory) {
            app.grandvisor.DefaultNetworkEpochReducer.Snapshot(1, true, 7)
        }
        val probe = F1HlsFeedCapture(net.factory, maximumHeight = 540, rollingAuthority = authority)
        val prepared = try { requireNotNull(probe.preparePublishedFeed(sources[1])) } finally { probe.reset() }
        val capture = F1HlsFeedCapture(net.factory, maximumHeight = 540, rollingAuthority = authority)
        try {
            capture.captureAtPosition("capped", sources, 0L, live = true, published = listOf(prepared))
            assertEquals(1, net.requested.count { it == sources[1].manifestUrl })
            assertEquals(listOf(960 to 540, 1280 to 720), capture.offeredSourceDimensions[sources[1].label])
            assertTrue(net.requested.none { it.endsWith("/higher.m3u8") })
            assertTrue(net.requested.any { it.endsWith("/init.mp4") })
        } finally {
            prepared.close()
            capture.reset()
        }
    }

    @Test fun mixedLiveRungsResolveIndependentlyButNoGapCanReachTheDecoder() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"hvc1.1.6.L93.B0\",RESOLUTION=960x540\nvideo.m3u8\n"
        val video = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n#EXT-X-GAP\n#EXTINF:2,\nv.m4s\n"
        val net = Network(buildMap {
            repeat(2) { i ->
                put("https://media.test/f$i/master.m3u8", master.toByteArray())
                put("https://media.test/f$i/video.m3u8", video.toByteArray())
            }
        })
        val incomingPlaylist = java.util.concurrent.CountDownLatch(1)
        net.beforeOpen = { spec ->
            when (spec.uri.toString()) {
                "https://media.test/f0/master.m3u8" -> check(incomingPlaylist.await(5, java.util.concurrent.TimeUnit.SECONDS))
                "https://media.test/f1/video.m3u8" -> incomingPlaylist.countDown()
            }
        }
        val mixed = feeds(2).mapIndexed { i, feed -> if (i == 1) feed.copy(preferredHeight = 540) else feed }
        val capture = F1HlsFeedCapture(net.factory)
        try {
            val result = capture.captureAtPosition("live-independent", mixed, 0, live = true)
            assertNotNull(result.failure)
            assertEquals(0, result.capturedFeeds)
            assertEquals(4, net.requested.count { it.endsWith(".m3u8") })
            assertTrue(net.requested.none { it.endsWith(".m4s") })
        } finally { capture.reset() }
    }

    @Test fun reservedProgrammeSingleLaneReachesProtectionGateWithoutDuplicateReads() = runBlocking {
        val network = network(1)
        val capture = F1HlsFeedCapture(network.factory, fullPictures = true)
        val group = "reserved-single-hls"
        val programme = feeds(1).single()
        ProtectedHevcLiveComposition.selectFeeds(group, listOf(programme.label),
            fullPictures = true, reserveProgrammeSlot = true)
        try {
            val result = capture.captureAtPosition(group, listOf(programme), 0)
            assertEquals(0, result.capturedFeeds)
            assertTrue(result.failure?.reason.orEmpty().contains("requires a CBCS source"))
            assertEquals(1, network.requested.count { it.endsWith("master.m3u8") })
            assertEquals(1, network.requested.count { it.endsWith("video.m3u8") })
            assertEquals(1, network.requested.count { it.endsWith("init.mp4") })
            assertEquals(1, network.requested.count { it.endsWith("s0.m4s") })
            assertNull(ProtectedHevcLiveComposition.outputWindow(group))
        } finally {
            capture.reset()
            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
        }
    }

    @Test fun positionedLiveHlsCutUsesTheProgrammeClock() = runBlocking {
        val base = 1_735_689_600_000L
        val original = network(2)
        val network = Network(original.files.mapValues { (url, bytes) ->
            if (!url.endsWith("video.m3u8")) bytes else bytes.decodeToString()
                .replace("#EXT-X-MAP:", "#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n#EXT-X-MAP:")
                .replace("#EXT-X-ENDLIST", "").encodeToByteArray()
        })
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        val clock = app.grandvisor.cast.CastLiveProgrammeClock(base, 0L, -base)
        try {
            val missing = capture.captureLiveProgramme("exact-live-hls", feeds(2), clock, 500L,
                exactStartUs = 500_000L)
            assertEquals(0, missing.capturedFeeds)
            assertTrue(missing.failure?.retryable == true)
            assertTrue(network.requested.none { it.endsWith("init.mp4") || it.endsWith(".m4s") })
            val exact = capture.captureLiveProgramme("exact-live-hls", feeds(2), clock, 0L,
                exactStartUs = 0L)
            assertNull(exact.detail, exact.failure)
            assertEquals(2, exact.capturedFeeds)
            assertEquals(0L, exact.outputTiming?.startUs)
            assertTrue(network.requested.any { it.endsWith("s0.m4s") })
            assertTrue(network.requested.none { it.endsWith("s1.m4s") })
        } finally {
            capture.reset()
            ProtectedHevcLiveComposition.clearSelection("exact-live-hls", discardInitialization = true)
        }
    }

    @Test fun exactReplayCutRejectsWrongBoundaryBeforeReadingMediaAndCanRetry() = runBlocking {
        val network = network(2)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        try {
            val missing = capture.captureAtPosition("exact-cut", feeds(2), 500, exactStartUs = 500_000L)
            assertEquals(0, missing.capturedFeeds)
            assertTrue(missing.failure?.retryable == true)
            assertTrue(network.requested.none { it.endsWith("init.mp4") || it.endsWith(".m4s") })
            val exact = capture.captureAtPosition("exact-cut", feeds(2), 0, exactStartUs = 0L)
            assertNull(exact.detail, exact.failure)
            assertEquals(2, exact.capturedFeeds)
            assertEquals(0L, exact.alignedSegmentTimeUs)
            assertTrue(network.requested.any { it.endsWith("s0.m4s") })
            assertTrue(network.requested.none { it.endsWith("s1.m4s") })
        } finally {
            capture.reset()
            ProtectedHevcLiveComposition.clearSelection("exact-cut", discardInitialization = true)
        }
    }

    @Test fun capturesNextContiguousHlsSegmentAndReusesTheVodManifests() = runBlocking {
        val network = network(2)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        val first = capture.captureAtPosition("hls-next", feeds(2), 100)
        assertNull(first.detail, first.failure)
        val earlier = requireNotNull(capture.outputWindow("hls-next", shareNative = true))
        val firstVersion = earlier.publicationVersion
        assertEquals(1L, firstVersion)
        val second = capture.captureAtPosition("hls-next", feeds(2), 1100)
        assertNull(second.detail, second.failure)
        assertEquals(2, second.capturedFeeds)
        val output = capture.outputWindow("hls-next")!!
        assertEquals(2L, output.publicationVersion)
        assertEquals(capture.latestOutputVersion("hls-next"), output.publicationVersion)
        try {
            val detached = earlier.detached()
            try {
                assertEquals(firstVersion, detached.publicationVersion)
                assertEquals(listOf(1L), detached.fragments.map { it.sequenceNumber })
            } finally { detached.zero() }
        } finally { earlier.zero() }
        assertEquals(2, output.fragments.size)
        assertEquals(listOf(1L, 2L), output.fragments.map { it.sequenceNumber })
        val expectedSizes = fixtureSourceSizes(network, 2)
        output.fragments.forEach { assertEquals(expectedSizes, it.sourceSizes) }
        assertEquals(4, network.requested.count { it.endsWith(".m3u8") }) // two masters and two media playlists
        val evidence = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
        if (evidence != null) {
            evidence.mkdirs()
            File(evidence, "native_hls_archive_grid.mp4").writeBytes(
                output.fragments.fold(output.initializationSegment) { bytes, fragment -> bytes + fragment.mediaFragment })
            val packaged = ProtectedHevcComposedDashPackageBuilder.build(output, null, 0, System.currentTimeMillis(), clearOutput = true)
            File(evidence, "native_hls_archive_grid.mpd").writeText(packaged.manifest)
            packaged.zero()
        }
        output.zero(); capture.reset()
    }

    @Test fun rollingLocalMediaStartsTheProgrammeAndBothSelectedCamerasInTheFirstWave() = runBlocking<Unit> {
        val selected = feeds(5)
        val sources = selected.map { it.label }
        val decision = app.grandvisor.CameraDecision { _, _ -> -1 }
        assertTrue(decision.begin(77, 0, System.nanoTime(), 3, 18L, app.grandvisor.CameraPlaybackOwner.PROTECTED_ATLAS))
        val request = requireNotNull(decision.current(77, 0))
        val priority = app.grandvisor.CameraDemand.rollingEditPrerequisites(
            listOf(sources[0], sources[2], sources[3]), sources, sources[2], request)
        assertEquals(setOf(1, 2, 4), priority)

        val net = network(5)
        val ready = java.util.concurrent.CountDownLatch(priority.size)
        val first = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        net.beforeOpen = { spec ->
            if (spec.uri.lastPathSegment == "s0.m4s") {
                val lane = spec.uri.pathSegments.first().removePrefix("f").toInt()
                if (first.add(lane) && lane in priority) ready.countDown()
                check(ready.await(4, java.util.concurrent.TimeUnit.SECONDS)) {
                    "The selected media missed the first four rolling reads"
                }
            }
        }
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", net.factory)
        try {
            val snapshot = capture.captureAtPosition("local-media-order", selected, 100,
                prerequisiteLanes = priority, mediaPriority = priority)
            assertEquals(snapshot.detail, 0L, ready.count)
            assertEquals(snapshot.detail, selected.size, snapshot.capturedFeeds)
            assertEquals(5, net.requested.count { it.endsWith("/s0.m4s") })
        } finally { capture.reset() }
    }

    @Test fun pausedArchiveCanPrefetchBeforeTheNextSegmentBoundary() = runBlocking {
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network(2).factory)
        val first = capture.captureAtPosition("hls-prefetch", feeds(2), 100)
        val next = capture.captureAtPosition("hls-prefetch", feeds(2), 100)
        assertNull(first.detail, first.failure)
        assertNull(next.detail, next.failure)
        assertEquals(2, next.capturedFeeds)
        assertEquals(CmafWindowTiming(0, 2_000_000), next.outputTiming)
        assertTrue(ArchiveBufferPolicy.ready(next.outputTiming, 100_000, 2_000_000))
        capture.reset()
    }

    @Test fun epochDecodeTimesAndPrefetchDoNotMoveTheArchiveTimelineOrigin() = runBlocking {
        val epochTicks = 1_700_000_000L * 90_000L
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network(2, epochTicks).factory)
        val first = capture.captureAtPosition("hls-epoch", feeds(2), 100)
        val next = capture.captureAtPosition("hls-epoch", feeds(2), 100)
        assertNull(first.detail, first.failure)
        assertNull(next.detail, next.failure)
        assertEquals(CmafWindowTiming(0, 1_000_000), first.outputTiming)
        assertEquals(CmafWindowTiming(0, 2_000_000), next.outputTiming)
        assertEquals(1_000_000L, next.alignedSegmentTimeUs)
        capture.reset()
    }

    @Test fun startupSelectsTheCurrentSegmentInsteadOfTheCloserFutureSegment() = runBlocking {
        val network = network(2)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        val snapshot = capture.captureAtPosition("hls-no-future-start", feeds(2), 900)
        assertNull(snapshot.detail, snapshot.failure)
        assertEquals(0L, snapshot.alignedSegmentTimeUs)
        assertTrue(network.requested.none { it.endsWith("s1.m4s") })
        capture.reset()
    }

    @Test fun extensionlessOffersRouteFromBodyDetectionIntoNativeHls() = runBlocking {
        val original = network(2)
        val files = original.files.toMutableMap()
        for (i in 0..1) files["https://media.test/f$i/offer"] = files.getValue("https://media.test/f$i/master.m3u8")
        val network = Network(files)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        val snapshot = capture.captureAtPosition("hls-extensionless", feeds(2).mapIndexed { i, feed -> feed.copy(manifestUrl = "https://media.test/f$i/offer") }, 100)
        assertNull(snapshot.detail, snapshot.failure)
        assertNotNull(capture.outputWindow("hls-extensionless")?.also { it.zero() })
        capture.reset()
    }

    @Test fun hlsWithoutHevcFailsBeforeAnySegmentRead() = runBlocking {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS=\"avc1.640028\",RESOLUTION=960x540\navc.m3u8\n"
        val files = feeds(2).associate { it.manifestUrl to master.toByteArray() }
        val network = Network(files)
        val snapshot = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory).captureAtPosition("hls-avc", feeds(2), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("no supported HEVC"))
        assertTrue(network.requested.all { it.endsWith("master.m3u8") })
    }

    @Test fun aes128NeverRequestsAKeyOrReleasesSourceDecoders() = runBlocking {
        val media = """#EXTM3U
#EXT-X-TARGETDURATION:2
#EXT-X-KEY:METHOD=AES-128,URI="never-request.key",IV=0x00000000000000000000000000000001
#EXT-X-MAP:URI="init.mp4"
#EXTINF:2,
seg.m4s
#EXT-X-ENDLIST
"""
        val network = Network(feeds(2).associate { it.manifestUrl to media.toByteArray() })
        var released = false
        try {
            ArchiveCompositionStartup().start<Unit>(preflight = {
                val snapshot = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory).captureAtPosition("hls-aes", feeds(2), 0)
                assertEquals(false, snapshot.failure?.retryable)
                throw PermanentCaptureException(snapshot.detail.orEmpty())
            }, releaseSources = { released = true }, replaceHost = {}, restoreSources = {}, dispose = {})
        } catch (error: PermanentCaptureException) { assertTrue(error.message.orEmpty().contains("AES-128")) }
        assertFalse(released)
        assertTrue(network.requested.none { it.endsWith(".key") || it.endsWith(".m4s") })
    }

    @Test fun byteRangesArePassedToTheDataSource() {
        val network = Network(mapOf("https://media.test/file" to byteArrayOf(1, 2, 3, 4, 5, 6)))
        val result = CmafHttpReader(network.factory).read(Uri.parse("https://media.test/file"), 8, 2, 3)
        assertArrayEquals(byteArrayOf(3, 4, 5), result.bytes)
    }

    @Test fun cancelledCmafReadStopsBeforeConsumingResponseBytes() {
        val network = Network(mapOf("https://media.test/file" to byteArrayOf(1, 2, 3)))
        val alreadyInterrupted = Thread.interrupted()
        try {
            Thread.currentThread().interrupt()
            try {
                CmafHttpReader(network.factory).read(Uri.parse("https://media.test/file"), 8)
                fail("An interrupted warm-up must not keep reading")
            } catch (_: java.io.InterruptedIOException) { }
        } finally {
            Thread.interrupted()
            if (alreadyInterrupted) Thread.currentThread().interrupt()
        }
    }

    @Test fun seekCancelsAnUnrelatedFragmentWarmup() = runBlocking {
        val network = network(2)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0")
        val entered = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        network.beforeOpen = { spec ->
            if (spec.uri.toString().endsWith("s1.m4s")) {
                entered.countDown()
                try { release.await() } catch (error: InterruptedException) { cancelled.countDown(); throw error }
            }
        }
        try {
            session.segment(0).fill(0) // schedules segment 1 on the warm-ahead worker
            assertTrue("Warm-ahead did not start", entered.await(8, java.util.concurrent.TimeUnit.SECONDS))
            session.prioritizeSeek(0)
            assertTrue("Stale download was not cancelled", cancelled.await(8, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            release.countDown(); session.close(); capture.reset()
        }
    }

    @Test fun protectedPackageModeRejectsAClearInitialization() {
        // The existing protected writers/composer tests cover ciphertext preservation. The
        // clear adapter must keep its own independent metadata guard enabled as well.
        val network = network(2)
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
        runBlocking { assertNull(capture.captureAtPosition("mode-guard", feeds(2), 0).failure) }
        val output = capture.outputWindow("mode-guard")!!
        try {
            ProtectedHevcComposedDashPackageBuilder.build(output, null, 0, System.currentTimeMillis())
            fail("A clear source must not silently take the protected-package route")
        } catch (expected: IllegalArgumentException) { assertTrue(expected.message.orEmpty().contains("CBCS")) }
        output.zero(); capture.reset()
    }

    @Test fun programDateTimeMisalignmentFailsBeforeReadingInitOrMedia() = runBlocking {
        val original = network(2)
        val files = original.files.toMutableMap()
        for (i in 0..1) {
            val uri = "https://media.test/f$i/video.m3u8"
            files[uri] = files.getValue(uri).toString(Charsets.UTF_8).replace("#EXTINF:1.0,",
                "#EXT-X-PROGRAM-DATE-TIME:2026-11-16T00:00:00.${if (i == 0) "000" else "300"}Z\n#EXTINF:1,")
                .toByteArray()
        }
        val network = Network(files)
        val snapshot = F1ArchiveFeedCapture("test", "auth", "entitled", network.factory)
            .captureAtPosition("hls-misaligned", feeds(2), 100)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("alignment failure"))
        assertTrue(network.requested.all { it.endsWith(".m3u8") })
    }

    @Test fun acceptsCmafPrefixBoxesTfhdDefaultsAndVersionZeroTruns() = runBlocking {
        val original = network(2)
        val files = original.files.mapValues { (uri, bytes) -> if (uri.endsWith(".m4s")) compactFragment(bytes) else bytes }
        val capture = F1ArchiveFeedCapture("test", "auth", "entitled", Network(files).factory)
        val snapshot = capture.captureAtPosition("hls-defaults", feeds(2), 0)
        assertNull(snapshot.detail, snapshot.failure)
        val output = capture.outputWindow("hls-defaults")!!
        assertEquals(25, output.fragments.single().sampleCount)
        output.zero(); capture.reset()
    }

    @Test fun nativeVodHasOneFiniteVideoTrackAndSupportsNonSequentialReads() = runBlocking {
        val network = network(2, 1_700_000_000L * 90_000L)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 1100, "channel-0")
        try {
            val manifest = androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(
                HevcArchiveVodSession.MANIFEST_URI, session.manifest().inputStream())
            assertFalse(manifest.dynamic)
            assertEquals(2000L, manifest.durationMs)
            assertEquals(1, manifest.getPeriod(0).adaptationSets.size)
            assertEquals(1, manifest.getPeriod(0).adaptationSets.single().representations.size)
            val codecs = manifest.getPeriod(0).adaptationSets.single().representations.single().format.codecs
            assertEquals(session.codecString(), codecs)
            assertTrue(codecs.orEmpty().startsWith("hvc1."))
            assertEquals(2, session.segmentCount)
            assertEquals(0, session.segmentAt(999_999))
            assertEquals(1, session.segmentAt(1_000_000))
            val init = session.initialization()
            val report = CmafBoxInspector.inspect(init)
            assertEquals(1, report.tracks.size)
            assertFalse(report.tracks.single().encrypted)
            for (number in listOf(1, 0, 1)) {
                val bytes = session.segment(number)
                val fragment = CmafBoxInspector.inspect(bytes, report).fragments.single()
                assertEquals(25, fragment.sampleCount)
                assertEquals(1_700_000_000L * 90_000L + number * 90_000L, fragment.baseDecodeTimeTicks)
                bytes.fill(0)
            }
            assertFalse(session.manifest().toString(Charsets.UTF_8).contains("ContentProtection"))
            init.fill(0)
        } finally { session.close(); capture.reset() }
        assertTrue(network.requested.none { it.contains("CONTENT/PLAY") || it.contains("license") || it.endsWith(".key") })
    }

    @Test fun nativeVodPreservesVerifiedHlsEpochForTimingAndMapReplay() = runBlocking {
        val original = network(2)
        val files = original.files.mapValues { (uri, bytes) -> if (uri.endsWith("video.m3u8"))
            bytes.toString(Charsets.UTF_8).replace("#EXT-X-MAP:", "#EXT-X-PROGRAM-DATE-TIME:2026-11-16T14:00:00.000Z\n#EXT-X-MAP:").toByteArray() else bytes }
        val capture = F1HlsFeedCapture(Network(files).factory)
        val session = capture.prepareVod(feeds(2), 1100, "channel-0")
        try {
            val expected = java.time.Instant.parse("2026-11-16T14:00:00Z").toEpochMilli()
            assertEquals(expected, session.archiveStartTimeMs)
            val manifest = androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(
                HevcArchiveVodSession.MANIFEST_URI, session.manifest().inputStream())
            assertEquals(expected, manifest.availabilityStartTimeMs)
            assertFalse(manifest.dynamic)
            assertEquals(2000L, manifest.durationMs)
        } finally { session.close(); capture.reset() }
    }

    @Test fun fixedProbeDoesNotChaseAnAdvancingSourceClock() = runBlocking {
        val network = network(3)
        val clockMs = java.util.concurrent.atomic.AtomicLong(100)
        network.beforeOpen = { spec -> if (spec.uri.toString().endsWith(".m4s")) clockMs.addAndGet(10_000) }
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(3), clockMs.get(), "channel-0")
        try {
            assertTrue(clockMs.get() > 2_000)
            assertEquals(3, network.requested.count { it.endsWith("s0.m4s") })
            assertTrue(network.requested.none { it.endsWith("s1.m4s") })
            assertEquals(2880, session.width)
            assertEquals(540, session.height)
            // The source's actual cropped SPS dimensions are separate from a requested
            // quality ceiling and from its CTB-aligned coded storage dimensions.
            assertEquals((960 to 540), session.actualSourceDimensions.getValue("channel-0"))
            assertEquals((960 to 540), session.actualSourceDimensions.getValue("channel-1"))
        } finally { session.close(); capture.reset() }
    }

    @Test fun incomingBodyCanFinishBeforeItsOwnMapButOnlyAValidMapCanPublishIt() = runBlocking<Unit> {
        val files = archiveSwitchInputs(groupCount = 3)
        val base = "https://media.test/f1/"
        val uri = base + "s1.m4s"
        val map = base + "init.mp4"
        val digest = ClearCompositionCertificates.digest(files.getValue(map))
        val key = FiniteArchiveMetadataReuse.FragmentKey(uri,0,C.LENGTH_UNSET.toLong(),digest,2_000_000,2_000_000,0)
        val start = java.time.Instant.parse("2026-01-01T00:00:02Z").epochSecond * 1_000_000L
        val target = F1HlsFeedCapture.PickerMediaWindow(2_000,start,2_000_000)
        val budget = 12L * 1024 * 1024
        for (scenario in listOf("clear","bad-map","changed-network","low-reserve","hot")) {
            val net = Network(if (scenario == "bad-map") files + (map to ByteArray(16)) else files)
            val cache = FiniteArchiveMetadataReuse(replaySnapshots = true)
            val scope = cache.scope("ua","auth","ticket")
            val network = java.util.concurrent.atomic.AtomicReference("wifi")
            val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope=network::get)
            val closed = java.util.concurrent.CountDownLatch(1)
            val allow = scenario != "hot" && scenario != "low-reserve"
            assertNull(scope.fragment(key,budget,"wifi"))
            net.afterClose = { if (it.toString() == uri) closed.countDown() }
            net.beforeOpen = { spec ->
                if (spec.uri.toString() == map && allow) {
                    assertTrue("Incoming body waited for its own map", closed.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    assertFalse(scope.hasCameraFragments(listOf(key),budget,"wifi"))
                    assertNull(scope.activeTransfers()!!.join(ArchiveFragmentFlights.Key(key,"wifi","channel-1",start),budget))
                    if (scenario == "changed-network") network.set("mobile")
                }
            }
            try {
                try {
                    capture.prepareVod(feeds(2),0,"channel-0",commentary="en",incumbentLabels=setOf("channel-0"),
                        initialThermalStatus=if (scenario == "hot") 3 else 0,
                        programmeReserveMs=if (scenario == "low-reserve") 11_000L else 20_000L,
                        earlyWindow={target}, startupClock={
                            if (scenario == "clear") kotlinx.coroutines.withTimeout(3_000) {
                                while (!scope.hasCameraFragments(listOf(key),budget,"wifi")) kotlinx.coroutines.delay(2)
                            }
                            ArchiveStartupClock(0,1f,false)
                        }).close()
                    assertNotEquals("bad-map",scenario)
                } catch (invalid: PermanentCaptureException) {
                    if (scenario != "bad-map") throw invalid
                }
                assertEquals(scenario,if (allow) 1 else 0,net.requested.count { it == uri })
                assertEquals(1,net.requested.count { it == map })
                assertEquals(scenario == "clear",scope.hasCameraFragments(listOf(key),budget,"wifi"))
                assertFalse(scope.hasCameraFragments(listOf(key.copy(initDigest="old")),budget,"wifi"))
                assertFalse(scope.hasCameraFragments(listOf(key),budget,"mobile"))
            } finally { capture.reset(); cache.clear() }
        }
    }

    @Test fun onlyRungForIncumbentCanLoadDuringIncomingMasterWithoutRepeatingInit() = runBlocking<Unit> {
        val net = network(2)
        val firstInit = java.util.concurrent.CountDownLatch(1)
        net.beforeOpen = { spec ->
            when (spec.uri.path) {
                "/f0/init.mp4" -> firstInit.countDown()
                "/f1/master.m3u8" -> assertTrue("Incumbent must not wait at the master barrier",
                    firstInit.await(5,java.util.concurrent.TimeUnit.SECONDS))
                else -> Unit
            }
        }
        val capture = F1HlsFeedCapture(net.factory)
        try {
            capture.prepareVod(feeds(2), 0, "channel-0", programmeReserveMs = 11_000L,
                incumbentLabels = setOf("channel-0")).use {
                assertEquals(2,net.requested.count { uri -> uri.endsWith("init.mp4") })
                assertEquals(2,net.requested.count { uri -> uri.endsWith("video.m3u8") })
            }
        } finally { capture.reset() }
    }

    @Test fun committedColdCameraGetsTheFirstMetadataSlotWhenIncumbentMastersAreResident() = runBlocking<Unit> {
        val all = feeds(4)
        val incumbent = all.dropLast(1)
        val net = Network(archiveSwitchInputs())
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true)
        val scope = cache.scope("ua","account","entitlement")
        val capture = F1HlsFeedCapture(net.factory,finiteReuse = scope,metadataScope = { "wifi" })
        try {
            val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
            for (feed in incumbent) {
                val uri = Uri.parse(feed.manifestUrl)
                val master = parser.parse(uri,net.files.getValue(feed.manifestUrl).inputStream())
                assertTrue(scope.rememberPlaylist(FiniteArchiveMetadataReuse.PlaylistKey(feed.manifestUrl,null),
                    master,30_000L,rawScope = "wifi"))
            }
            capture.prepareVod(all,0,incumbent.first().label,preferredHeight = 128,
                preferredHeights = mapOf(incumbent.first().label to 128,all.last().label to 540),
                incumbentLabels = incumbent.mapTo(mutableSetOf()) { it.label },
                programmeReserveMs = 900L,currentReserve = { 900L }).use { session ->
                assertEquals(all.map { it.label },session.sourceLabels)
                assertEquals(all.last().manifestUrl,net.requested.first())
                assertEquals(1,net.requested.count { it == all.last().manifestUrl })
            }
        } finally { capture.reset(); cache.clear() }
    }

    @Test fun relayReplacementStartsTheAuthorizedCameraBeforeIncumbentMetadataAndResamplesTheClock() = runBlocking<Unit> {
        val all = feeds(2)
        val programme = all.first()
        val camera = all.last()
        val net = Network(archiveSwitchInputs())
        val capture = F1HlsFeedCapture(net.factory, metadataScope = { "wifi" })
        var ownerChecks = 0
        try {
            capture.prepareVod(all,0,programme.label,preferredHeight = 128,commentary = "en",
                programmeReserveMs = 900L,relayCameraLabels = setOf(programme.label,camera.label),
                relayProbePosition = {
                    if (ownerChecks++ == 0) {
                        assertTrue(net.requested.isEmpty())
                        0L
                    } else {
                        assertTrue(programme.manifestUrl in net.requested)
                        2_000L
                    }
                }).use { session ->
                val requested = net.requested
                val cameraVideo = camera.manifestUrl.replace("master.m3u8","video.m3u8")
                assertEquals(camera.manifestUrl,requested.first())
                assertTrue(requested.indexOf(cameraVideo) in 1 until requested.indexOf(programme.manifestUrl))
                assertEquals(1,requested.count { it == cameraVideo })
                assertEquals(all.map { it.label },session.sourceLabels)
                assertTrue(ownerChecks >= 2)
            }
        } finally { capture.reset() }
    }

    @Test fun relayReplacementDoesNotFetchAnythingAfterItsReceiverLoadIsRetired() = runBlocking<Unit> {
        val all = feeds(2)
        val net = Network(emptyMap())
        val capture = F1HlsFeedCapture(net.factory, metadataScope = { "wifi" })
        val retired = kotlinx.coroutines.CancellationException("Receiver load changed")
        try {
            val error = runCatching {
                capture.prepareVod(all,0,all.first().label,relayCameraLabels = setOf(all.last().label),
                    relayProbePosition = { throw retired }).close()
            }.exceptionOrNull()
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertTrue(net.requested.isEmpty())
        } finally { capture.reset() }
    }

    @Test fun selectedBodyCanOpenWhileItsInitIsStillBlockedOnAMeasuredPair() =
        verifySelectedBodyOverlapsInit(refill = false)

    @Test fun selectedBodyResumesOnProgrammeReleaseWhileInitIsStillBlocked() =
        verifySelectedBodyOverlapsInit(refill = true)

    @Test fun ordinaryBodyResumesOnProgrammeReleaseWithOtherMetadataStillBlocked() =
        verifySelectedBodyOverlapsInit(refill = true, ordinary = true)

    @Test fun optionalEarlierHandoffKeepsThePreparedStreamingSuccessor() = runBlocking<Unit> {
        val net = Network(archiveSwitchInputs(groupCount = 4))
        val capture = F1HlsFeedCapture(net.factory)
        try {
            capture.prepareVod(feeds(1), 2_000L, "channel-0", preferredHeight = 128).use { session ->
                assertNull(session.cachedProbeSegment(0))
                val snapshot = session.cachedProbeSegment(1)
                assertNotNull(snapshot)
                snapshot?.close()
                val type = HevcArchiveVodSession::class.java
                type.getDeclaredField("preparedMovingCameraGroup").apply { isAccessible = true }.set(session, 2)
                @Suppress("UNCHECKED_CAST")
                val prepared = type.getDeclaredField("coldPrepared").apply { isAccessible = true }
                    .get(session) as java.util.concurrent.atomic.AtomicReference<ProgressiveCmafLocalRead?>
                var interrupted = false
                ProgressiveCmafLocalRead(2, 0, 0, -1, { true }, { interrupted = true }).use { reader ->
                    val body = ByteArray(119) { it.toByte() }
                    assertTrue(reader.offer(0, HeapFragmentLease.take(body.copyOf())))
                    assertTrue(prepared.compareAndSet(null, reader))
                    val clock = ArchiveStartupClock(100L, 1f, true, upcomingCameraChange = true)
                    val before = net.requested.toList()
                    assertThrows(java.io.IOException::class.java) {
                        session.prepareHandoffAt(0, retainForDecoder = true, cameraClock = clock)
                    }
                    assertSame(reader, prepared.get())
                    assertTrue(session.hasRetainedHandoffAt(4_000))
                    session.prepareHandoffAt(2_000, retainForDecoder = true, cameraClock = clock)
                    assertTrue(session.hasRetainedHandoffAt(2_000))
                    assertSame(reader, prepared.get())
                    assertEquals(before, net.requested.toList())
                    val delivered = ByteArray(body.size)
                    assertEquals(body.size, reader.read(delivered, 0, delivered.size))
                    assertArrayEquals(body, delivered)
                    assertFalse(interrupted)

                    session.prepareHandoffAt(6_000, retainForDecoder = true, cameraClock = clock)
                    assertNull(prepared.get())
                    assertTrue(interrupted)
                    assertTrue(session.hasRetainedHandoffAt(6_000))
                }
            }
        } finally { capture.reset() }
    }

    private fun verifySelectedBodyOverlapsInit(refill: Boolean, ordinary: Boolean = false) = runBlocking<Unit> {
        val directory = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue(directory != null)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        manager.setIsLowRamDevice(false)
        manager.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        val capacity = if (ordinary) 6 else 5
        assumeTrue("A $capacity-connection foreground budget is required",
            ArchiveNetworkParallelism.measured(context,capacity) == capacity)
        val all = feeds(if (ordinary) 6 else 2)
        val high = File(directory!!,"feed_aligned_programme.hevc")
        val low = File(directory,"feed_aligned_onboard.hevc")
        val firstUtcUs = java.time.Instant.parse("2026-01-01T00:00:00Z").epochSecond * 1_000_000L
        val target = F1HlsFeedCapture.PickerMediaWindow(0L,firstUtcUs,2_000_000L)
        val files = network(all.size,samplesPerFragment = 50,annexBFile = high,alternateAnnexBFile = low,
            repeatIndependentGroups = 2).files.mapValues { (name, data) ->
            if (!name.endsWith("/video.m3u8")) data else data.decodeToString().replace("#EXT-X-MAP:",
                "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXT-X-MAP:").encodeToByteArray()
        }
        // Warm the fragment budget without warming any of the ordinary
        // edit's metadata lanes that the fixture will deliberately block.
        val budgetFeed = if (!ordinary) all.first() else
            F1DashFeedCapture.Feed("budget-programme","https://media.test/f6/master.m3u8")
        val budgetFiles = if (!ordinary) emptyMap() else
            files.filterKeys { "/f0/" in it }.mapKeys { it.key.replace("/f0/", "/f6/") }
        val net = Network(files + budgetFiles)
        val initOpened = java.util.concurrent.CountDownLatch(1)
        val bodyOpened = java.util.concurrent.CountDownLatch(1)
        val otherMetadataAllowed = java.util.concurrent.CountDownLatch(1)
        val editing = java.util.concurrent.atomic.AtomicBoolean(false)
        val refillArmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val refillReleased = java.util.concurrent.atomic.AtomicBoolean(false)
        val programmeReads = app.grandvisor.MediaOriginRecovery.programmeReads
        fun releaseRefill() {
            if (refillArmed.get() && refillReleased.compareAndSet(false, true))
                app.grandvisor.MediaOriginRecovery.releaseRead(programmeReads)
        }
        net.beforeOpen = { spec ->
            when (spec.uri.path) {
                "/f1/video.m3u8" -> if (refill && refillArmed.compareAndSet(false, true)) programmeReads.incrementAndGet()
                "/f1/init.mp4" -> {
                    initOpened.countDown()
                    assertTrue("The selected body did not start with init blocked",bodyOpened.await(5,java.util.concurrent.TimeUnit.SECONDS))
                }
                "/f1/s0.m4s" -> {
                    assertTrue(initOpened.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    if (refill) assertTrue("The programme still owned its transport slot", refillReleased.get())
                    bodyOpened.countDown()
                    otherMetadataAllowed.countDown()
                }
                else -> if (ordinary && editing.get() && !spec.uri.path.orEmpty().startsWith("/f1/"))
                    assertTrue("A sibling metadata worker finished before the selected body opened",
                        otherMetadataAllowed.await(5,java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true)
        val scope = cache.scope("ua","account","entitlement")
        val capture = F1HlsFeedCapture(net.factory,finiteReuse = scope,metadataScope = { "wifi" })
        val incumbent = F1HlsFeedCapture(net.factory,finiteReuse = scope,metadataScope = { "wifi" })
        installFixtureHevcDecoder()
        try {
            incumbent.prepareVod(listOf(budgetFeed),0,budgetFeed.label,preferredHeight = 540).use { session ->
                session.configureNativeBudget(context)
                session.prepareHandoffAt(2_000L)
                assertTrue(scope.pickerBudget() >= app.grandvisor.PickerWarmSelectionPolicy.videoLimit(270) * 2L)
            }
            val heights = all.mapIndexed { index, feed -> feed.label to if (index % 2 == 0) 540 else 270 }.toMap()
            val retained = all.mapTo(mutableSetOf()) { it.label } - "channel-1"
            val reserve = if (ordinary) 14_000L else 10_000L
            val currentReserve: (suspend () -> Long)? = if (ordinary) null else ({ reserve })
            // Stop at the clock handoff so this JVM fixture checks acquisition
            // without requiring Android's native decoder.
            val stopAtHandoff = java.io.IOException("Fixture reached clock handoff")
            val result = kotlinx.coroutines.coroutineScope {
                val attempt = async {
                    runCatching {
                        editing.set(true)
                        capture.prepareVod(all,0,"channel-0",preferredHeight = 540,preferredHeights = heights,
                            exactHeights = heights,incumbentLabels = retained,initialThermalStatus = 0,
                            programmeReserveMs = reserve,currentReserve = currentReserve,earlyWindow = { target },
                            startupClock = { throw stopAtHandoff },startupContext = context).close()
                    }
                }
                if (refill) {
                    val waiting = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        initOpened.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    assertTrue("Selected init did not reach its gate", waiting)
                    assertTrue(refillArmed.get())
                    releaseRefill()
                }
                attempt.await()
            }
            assertSame(stopAtHandoff,result.exceptionOrNull())
            assertEquals(0L,bodyOpened.count)
        } finally {
            otherMetadataAllowed.countDown()
            releaseRefill()
            incumbent.reset()
            capture.reset()
            cache.clear()
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
        }
    }

    @Test fun independentRenditionsLoadInitWhileAnotherMasterIsStillPending() = runBlocking {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixture is not configured", tileDir != null)
        val net = network(2, samplesPerFragment = 50, annexBFile = File(tileDir!!, "source_vod_tiled_2x2.hevc"))
        val firstInit = java.util.concurrent.CountDownLatch(1)
        net.beforeOpen = { spec ->
            when (spec.uri.path) {
                "/f0/init.mp4" -> firstInit.countDown()
                "/f1/master.m3u8" -> assertTrue("One slow master must not block other feeds",
                    firstInit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                else -> Unit
            }
        }
        val capture = F1HlsFeedCapture(net.factory)
        try {
            capture.prepareVod(feeds(2), 0, "channel-0",
                preferredHeights = mapOf("channel-0" to 720, "channel-1" to 540)).use {
                assertEquals(listOf("channel-0", "channel-1"), it.sourceLabels)
                assertEquals(2, net.requested.count { path -> path.endsWith("video.m3u8") })
                assertEquals(2, net.requested.count { path -> path.endsWith("init.mp4") })
            }
        } finally { capture.reset() }
    }

    @Test fun sourceReadsRunInParallelWithABoundedFourRequestLimit() = runBlocking {
        val network = network(4)
        val latch = java.util.concurrent.CountDownLatch(4)
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        network.beforeOpen = { spec ->
            if (spec.uri.toString().endsWith(".m4s")) {
                val current = inFlight.incrementAndGet()
                peak.updateAndGet { maxOf(it, current) }
                latch.countDown()
                try { assertTrue("Four source reads must overlap", latch.await(8, java.util.concurrent.TimeUnit.SECONDS)) }
                finally { inFlight.decrementAndGet() }
            }
        }
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(4), 0, "channel-0")
        try { assertEquals(4, peak.get()); assertEquals(4, network.requested.count { it.endsWith(".m4s") }) }
        finally { session.close(); capture.reset() }
    }

    @Test fun incompatiblePartialCtbEightFeedPreflightFailsBeforeMedia() = runBlocking {
        val network=network(8)
        val capture=F1HlsFeedCapture(network.factory,maximumOutputWidth=4096)
        try{
            val desired=feeds(8).associate{it.label to 1080}
            val error=runCatching {
                capture.prepareVod(feeds(8),0,"channel-0",preferredHeight=1080,preferredHeights=desired,
                    allowLocalCompatibleRung=true).close()
            }.exceptionOrNull()
            assertNotNull(error)
            assertTrue(error!!.message.orEmpty().contains("No offered HEVC rendition fits"))
            assertTrue(network.requested.none{it.endsWith(".m4s")})
        }finally{capture.reset()}
    }

    @Test fun eightFeedLocalManual1080UsesAuthorizedFittingRungWithoutFetchingImpossibleVariant() = runBlocking {
        val directory=System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue(directory!=null)
        val aligned=File(directory!!,"feed_aligned.hevc")
        assumeTrue(aligned.isFile)
        val original=network(8,annexBFile=aligned)
        val network=Network(original.files.mapValues { (uri,bytes)->
            if(uri.endsWith("master.m3u8"))bytes.toString(Charsets.UTF_8).replace("#EXTM3U\n",
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1.1.6.L123.B0\",RESOLUTION=1920x1080\nhigh.m3u8\n").toByteArray()
            else bytes
        })
        val capture=F1HlsFeedCapture(network.factory,maximumOutputWidth=4096)
        val desired=feeds(8).associate{it.label to 1080}
        try{
            capture.prepareVod(feeds(8),0,"channel-0",preferredHeight=1080,preferredHeights=desired,
                allowLocalCompatibleRung=true).use { session->
                assertEquals(8,session.sourceLabels.size)
                assertEquals(128,session.selectedHeight)
                assertTrue(network.requested.none{it.contains("high.m3u8")})
            }
        }finally{capture.reset()}
    }

    @Test fun exactCameraPinRejectsMissingRungAndMisdeclaredSpsBeforeMedia() = runBlocking<Unit> {
        val files = network(2).files
        val main = "https://media.test/f0/master.m3u8"
        val reported1080 = files.getValue(main).decodeToString()
            .replace(Regex("RESOLUTION=[0-9]+x[0-9]+"),"RESOLUTION=1920x1080").toByteArray()
        val desired = mapOf("channel-0" to 1080, "channel-1" to 540)
        for ((variant,reason) in listOf(
            files to "not offered",
            (files + (main to reported1080)) to "does not match the actual",
        )) {
            val net = Network(variant)
            val capture = F1HlsFeedCapture(net.factory)
            try {
                val error = runCatching {
                    capture.prepareVod(feeds(2),0,"channel-0",preferredHeight=1080,
                        preferredHeights=desired,exactHeights=mapOf("channel-0" to 1080)).close()
                }.exceptionOrNull()
                assertTrue("Expected ${reason}, got $error", error is PermanentCaptureException &&
                    error.message.orEmpty().contains(reason))
                assertTrue(net.requested.none { it.endsWith(".m4s") })
            } finally { capture.reset() }
        }
    }

    @Test fun choosesCommon540RungInsteadOfHighestAvailable1080ForThreeFeeds() = runBlocking {
        val original = network(3)
        val files = original.files.mapValues { (uri, bytes) -> if (uri.endsWith("master.m3u8")) {
            bytes.toString(Charsets.UTF_8).replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1.1.6.L123.B0\",RESOLUTION=1920x1080\nhigh.m3u8\n").toByteArray()
        } else bytes }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(3), 0, "channel-0")
        try { assertEquals(540, session.selectedHeight); assertTrue(network.requested.none { it.contains("high.m3u8") }) }
        finally { session.close(); capture.reset() }
    }

    @Test fun unavailableLegalRenditionFailsBeforeSourceDecoderRelease() = runBlocking {
        val original = network(4)
        val files = original.files.mapValues { (uri, bytes) -> if (uri.endsWith("master.m3u8"))
            bytes.toString(Charsets.UTF_8).replace("960x540", "3840x2160").toByteArray() else bytes }
        val network = Network(files)
        var released = false
        val capture = F1HlsFeedCapture(network.factory)
        try {
            ArchiveCompositionStartup().start(
                preflight = { capture.prepareVod(feeds(4), 0, "channel-0") },
                releaseSources = { released = true }, replaceHost = { fail("No legal rendition") },
                restoreSources = { fail("Sources must be unchanged") }, dispose = { it.close() })
            fail("Expected rendition rejection")
        } catch (expected: PermanentCaptureException) {
            assertTrue(expected.message.orEmpty().contains("common HEVC rendition"))
        } finally { capture.reset() }
        assertFalse(released)
        assertTrue(network.requested.all { it.endsWith("master.m3u8") })
    }

    @Test fun nativeAudioIsSelectedFromTheSameAuthorizedOfferWithoutReadingVideoTwice() = runBlocking {
        val original = network(2)
        val files = original.files.toMutableMap()
        for (i in 0..1) {
            val uri = "https://media.test/f$i/master.m3u8"
            files[uri] = files.getValue(uri).toString(Charsets.UTF_8).replace("#EXTM3U\n", "#EXTM3U\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"French\",LANGUAGE=\"fr\",URI=\"fr.m3u8\"\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
                .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").toByteArray()
            files["https://media.test/f$i/en.m3u8"] = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\na0.aac\n#EXTINF:1,\na1.aac\n#EXT-X-ENDLIST\n".toByteArray()
        }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-1", commentary = "en")
        try {
            assertEquals("https://media.test/f1/en.m3u8", session.audioUri.toString())
            assertTrue(network.requested.none { it.endsWith("fr.m3u8") || it.endsWith(".aac") || it.contains("CONTENT/PLAY") })
        } finally { session.close(); capture.reset() }
    }

    @Test fun independentlyFittedProgrammeStartsAudioBeforeVideoInitializationFinishes() = runBlocking {
        val base = "https://media.test/f0"
        val files = network(1).files.toMutableMap()
        val master = "$base/master.m3u8"
        val audio = "$base/en.m3u8"
        files[master] = files.getValue(master).decodeToString()
            .replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
            .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").toByteArray()
        files[audio] = files.getValue("$base/video.m3u8").decodeToString().lineSequence()
            .filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n").replace(".m4s", ".aac").toByteArray()
        val preflight = java.util.concurrent.CountDownLatch(2)
        val network = Network(files)
        network.beforeOpen = { spec ->
            if (spec.uri.toString() == audio || spec.uri.toString() == "$base/init.mp4") {
                preflight.countDown()
                check(preflight.await(8, java.util.concurrent.TimeUnit.SECONDS)) {
                    "Programme audio and video initialization were serialized"
                }
            }
        }
        val capture = F1HlsFeedCapture(network.factory, metadataScope = { "test-session" })
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.ActivityManager::class.java)!!
        org.robolectric.Shadows.shadowOf(manager).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        try {
            capture.prepareVod(feeds(1), 0, "channel-0", commentary = "en",
                coldFitOnboards = setOf("channel-0"), initialThermalStatus = 0,
                startupContext = context).use { session ->
                assertEquals(audio, session.audioUri.toString())
                assertEquals(0L, preflight.count)
                assertEquals(1, network.requested.count { it == audio })
            }
        } finally { capture.reset() }
    }

    @Test fun missingSeparateAudioUsesTheSameAuthorizedOfferForMedia3Audio() = runBlocking {
        val network = network(2)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en")
        try {
            assertEquals("https://media.test/f0/master.m3u8", session.audioUri.toString())
            assertEquals(session.audioUri, session.audioUris["channel-0"])
            assertEquals(1920, session.width)
            assertTrue(network.requested.none { it.contains("CONTENT/PLAY") || it.contains("license") })
        } finally { session.close(); capture.reset() }
    }

    @Test fun multiviewStartupOpensProgrammeAudioWhileAnotherCamerasInitIsBlocked() = runBlocking<Unit> {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        manager.setIsLowRamDevice(false)
        manager.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        assumeTrue("A five-connection foreground budget is required",ArchiveNetworkParallelism.measured(context,5) == 5)
        val selected = feeds(2)
        val programme = selected.last()
        val base = "https://media.test/f1/"
        val otherInit = "https://media.test/f0/init.mp4"
        val audio = base + "en.m3u8"
        val files = network(2).files.toMutableMap()
        files[programme.manifestUrl] = files.getValue(programme.manifestUrl).decodeToString()
            .replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
            .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").encodeToByteArray()
        files[audio] = files.getValue(base + "video.m3u8").decodeToString().lineSequence()
            .filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n").replace(".m4s", ".aac").encodeToByteArray()
        val opened = java.util.concurrent.CountDownLatch(2)
        val net = Network(files).apply {
            beforeOpen = { spec ->
                if (spec.uri.toString() == otherInit || spec.uri.toString() == audio) {
                    opened.countDown()
                    assertTrue("The programme audio waited behind the other camera's init",
                        opened.await(5,java.util.concurrent.TimeUnit.SECONDS))
                }
            }
        }
        val capture = F1HlsFeedCapture(net.factory,metadataScope = { "fixture" })
        try {
            val stopAtHandoff = java.io.IOException("Fixture reached clock handoff")
            val result = runCatching {
                capture.prepareVod(selected,0,programme.label,preferredHeight = 540,commentary = "en",
                    coldFitOnboards = setOf(selected.first().label),initialThermalStatus = 0,
                    startupClock = { throw stopAtHandoff },startupContext = context).close()
            }
            assertSame(stopAtHandoff,result.exceptionOrNull())
            assertEquals(1,net.requested.count { it == audio })
            assertEquals(0L,opened.count)
        } finally { capture.reset() }
    }

    @Test fun coldStartupOpensSuccessorWhileCaptionsAreStillLoading() = runBlocking<Unit> {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        manager.setIsLowRamDevice(false)
        manager.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        val fixtureDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Full-CTB tiled source fixtures are not configured", fixtureDir != null)
        val source = File(requireNotNull(fixtureDir), "source_vod_tiled_2x2.hevc")
        val base = "https://media.test/f0/"
        val files = castArchiveNetwork().files.toMutableMap().apply {
            val media = network(1, samplesPerFragment = 50, annexBFile = source, repeatIndependentGroups = 2).files
            for (name in listOf("init.mp4", "s0.m4s", "s1.m4s", "video.m3u8"))
                this[base + name] = media.getValue(base + name)
            val resolution = Regex("RESOLUTION=[0-9]+x[0-9]+")
            val actual = requireNotNull(resolution.find(media.getValue(base + "master.m3u8").decodeToString())).value
            this[base + "master.m3u8"] = getValue(base + "master.m3u8").decodeToString()
                .replace(resolution, actual).encodeToByteArray()
            this[base + "video.m3u8"] = getValue(base + "video.m3u8").decodeToString()
                .replaceFirst("#EXTINF:", "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXTINF:").encodeToByteArray()
            this[base + "en.m3u8"] = getValue(base + "video.m3u8").decodeToString().lineSequence()
                .filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n").replace(".m4s", ".aac").encodeToByteArray()
            this[base + "cc.m3u8"] = getValue(base + "en.m3u8").decodeToString()
                .replace(Regex("s[01]\\.aac"), "cc0.vtt").encodeToByteArray()
        }
        val captionsStarted = java.util.concurrent.CountDownLatch(1)
        val successorOpened = java.util.concurrent.CountDownLatch(1)
        val net = Network(files).apply {
            beforeOpen = { spec ->
                when (spec.uri.toString()) {
                    base + "cc.m3u8" -> {
                        captionsStarted.countDown()
                        check(successorOpened.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            "The next programme group still waits for captions"
                        }
                    }
                    base + "s0.m4s" -> check(captionsStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    base + "s1.m4s" -> successorOpened.countDown()
                }
            }
        }
        val capture = F1HlsFeedCapture(net.factory, metadataScope = { "fixture" })
        try {
            capture.prepareVod(feeds(1), 1_900, "channel-0", commentary = "en", initialThermalStatus = 0,
                startupContext = context,
                startupClock = { ArchiveStartupClock(1_900, 1f, advancing = false, coldLocalStart = true) }).use { session ->
                assertTrue(session.audioUri in session.stableAudioUris)
                assertEquals("The successor did not open while captions were blocked", 0L, successorOpened.count)
                assertTrue("channel-0" in session.captionSources)
            }
        } finally { capture.reset() }
    }

    @Test fun silentSecondaryFeedDoesNotBlockTheSelectedFeedsAudio() = runBlocking {
        val original = network(2)
        val files = original.files.toMutableMap()
        val first = "https://media.test/f0/master.m3u8"
        files[first] = files.getValue(first).toString(Charsets.UTF_8).replace("#EXTM3U\n", "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
            .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").toByteArray()
        files["https://media.test/f0/en.m3u8"] = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\na0.aac\n#EXTINF:1,\na1.aac\n#EXT-X-ENDLIST\n".toByteArray()
        val capture = F1HlsFeedCapture(Network(files).factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en")
        try {
            assertEquals("https://media.test/f0/en.m3u8", session.audioUri.toString())
            assertFalse(session.audioUris.containsKey("channel-1"))
        } finally { session.close(); capture.reset() }
    }

    @Test fun nativeVodRejectsDeclaredProtectionOnClearTracksBeforeReadingMedia() = runBlocking {
        val original = network(2)
        val files = original.files.mapValues { (uri, bytes) -> if (uri.endsWith("video.m3u8"))
            bytes.toString(Charsets.UTF_8).replace("#EXT-X-MAP:", "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://not-a-key-request\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXT-X-MAP:").toByteArray() else bytes }
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        try { capture.prepareVod(feeds(2), 0, "channel-0"); fail("Protection cannot be discarded") }
        catch (expected: IllegalArgumentException) { assertTrue(expected.message.orEmpty().contains("declares protection")) }
        finally { capture.reset() }
        assertTrue(network.requested.none { it.endsWith(".m4s") || it.contains("not-a-key") })
    }

    @Test fun midGopProbeFailsBeforeReleaseInsteadOfAdvertisingAnUndecodableSeekPoint() = runBlocking {
        val network = network(2, samplesPerFragment = 10)
        val capture = F1HlsFeedCapture(network.factory)
        var released = false
        try {
            ArchiveCompositionStartup().start(preflight = { capture.prepareVod(feeds(2), 600, "channel-0") },
                releaseSources = { released = true }, replaceHost = { fail("Missing decoder reference pictures") },
                restoreSources = { fail("Sources must remain playing") }, dispose = { it.close() })
            fail("Expected random-access rejection")
        } catch (expected: java.io.IOException) { assertTrue(expected.message.orEmpty().contains("mid-GOP")) }
        finally { capture.reset() }
        assertFalse(released)
        assertEquals(2, network.requested.count { it.endsWith("s1.m4s") })
    }

    @Test fun containerSyncFlagCannotTurnAPictureWithReferencesIntoAnIrap() = runBlocking {
        val capture = F1HlsFeedCapture(network(2, samplesPerFragment = 10, forceSyncFlags = true).factory)
        try { capture.prepareVod(feeds(2), 600, "channel-0"); fail("An IRAP NAL must be verified") }
        catch (expected: ArchiveVodMediaException) {
            assertFalse(expected.retryable)
            assertTrue(expected.reason, expected.reason.contains("IRAP"))
        } finally { capture.reset() }
    }

    @Test fun permanentCompositionFailureIsNotRetriedButTransientReadFailureIs() {
        val policy = ArchiveVodLoadErrorPolicy()
        fun info(retryable: Boolean) = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
            androidx.media3.exoplayer.source.LoadEventInfo(1, DataSpec(Uri.parse("grandvisor-archive:///s-0.m4s")), 0),
            androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA),
            ArchiveVodMediaException("Safe diagnostic", retryable), 2)
        assertEquals(androidx.media3.common.C.TIME_UNSET, policy.getRetryDelayMsFor(info(false)))
        assertTrue(policy.getRetryDelayMsFor(info(true)) >= 0)
    }

    @Test fun nativeVodExposesFiniteResourcesAndCannotReadAfterClose() = runBlocking {
        val capture = F1HlsFeedCapture(network(2).factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0")
        val manifest = session.manifest()
        val source = session.dataSourceFactory().createDataSource()
        try {
            assertEquals(16L, source.open(DataSpec.Builder().setUri(HevcArchiveVodSession.MANIFEST_URI).setPosition(5).setLength(16).build()))
            val bytes = ByteArray(16)
            assertEquals(16, source.read(bytes, 0, bytes.size))
            assertArrayEquals(manifest.copyOfRange(5, 21), bytes)
            assertEquals(androidx.media3.common.C.RESULT_END_OF_INPUT, source.read(bytes, 0, bytes.size))
        } finally { source.close(); session.close(); capture.reset() }
        try { session.initialization(); fail("Closed session must not expose retained media") } catch (_: java.io.IOException) {}
    }

    @Test fun nativeVodOutputIsStagedForIndependentFfmpegPixelComparison() = runBlocking {
        for (count in 2..4) {
            val capture = F1HlsFeedCapture(network(count).factory)
            val session = capture.prepareVod(feeds(count), 0, "channel-0")
            try {
                val evidence = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
                if (evidence != null) {
                    evidence.mkdirs()
                    File(evidence, "native_vod_${count}_feeds.mp4").outputStream().use { output ->
                        output.write(session.initialization())
                        for (number in 0 until session.segmentCount) output.write(session.segment(number))
                    }
                    File(evidence, "native_vod_${count}_feeds.mpd").writeBytes(session.manifest())
                }
                assertEquals(960 * count, session.width)
                assertEquals(540, session.height)
            } finally { session.close(); capture.reset() }
        }
    }

    @Test fun tiledSourcePreservesEveryTileOfBothFullFeeds() = runBlocking {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixture is not configured", tileDir != null)
        val source = File(tileDir!!, "source_vod_tiled_2x2.hevc")
        assertTrue(source.isFile)
        val capture = F1HlsFeedCapture(network(2, samplesPerFragment = 50, annexBFile = source).factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0")
        try {
            val report = CmafBoxInspector.inspect(session.initialization())
            val config = report.tracks.single().hevcConfiguration!!
            assertEquals(4, config.pps.single().numTileColumns)
            assertEquals(2, config.pps.single().numTileRows)
            assertEquals(512, session.width)
            assertEquals(128, session.height)
            val evidence = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
            if (evidence != null) {
                File(evidence, "native_vod_full_tiled_feeds.mp4").outputStream().use { output ->
                    output.write(session.initialization())
                    for (number in 0 until session.segmentCount) output.write(session.segment(number))
                }
            }
        } finally { session.close(); capture.reset() }
    }

    // Exercise the actual Media3 extractor and sample queue, including the
    // case where a previous layout has already filled the whole replay.
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun providerParentKeepsOriginalPayloadAndSwitchesToGridAtFirstQueuedIdr() = runBlocking<Unit> {
        val files = archiveSwitchInputs().toMutableMap()
        val prefix = ByteBuffer.allocate(16).putInt(16).putInt(0x73747970).putInt(0x636d6673).putInt(0).array()
        for (lane in 0..1) {
            val base = "https://media.test/f$lane/"
            val init = files.getValue(base + "init.mp4")
            val original = files.getValue(base + "s0.m4s")
            val metadata = CmafBoxInspector.inspect(init)
            val frames = CmafBoxInspector.inspect(original, metadata).fragments.single().sampleTimings
            var offset = original.size - frames.sumOf { requireNotNull(it.sampleSizeBytes).toInt() }
            // Three independent 1.92 s picture groups inside a 5.76 s provider
            // parent. Include an AUD before the first slice of each IDR.
            val group = frames.take(48).mapIndexed { index, frame ->
                val end = offset + requireNotNull(frame.sampleSizeBytes).toInt()
                val aud = if (index == 0) byteArrayOf(0,0,0,3,70,1,16) else byteArrayOf()
                val data = aud + original.copyOfRange(offset,end)
                offset = end
                HevcClearCmafFragmentWriter.Sample(data,3600,0,requireNotNull(frame.sampleFlags))
            }
            val samples = group + group + group
            fun parent(index: Int) = prefix + HevcClearCmafFragmentWriter.write(lane + 1L,
                index + 1L, index * 518400L, samples, false, false)
            for (index in 0..1) files[base + "s$index.m4s"] = parent(index)
            for (name in listOf("video.m3u8", "en.m3u8")) {
                files[base + name] = files.getValue(base + name).decodeToString()
                    .replace("TARGETDURATION:2", "TARGETDURATION:6")
                    .replace(Regex("#EXTINF:2(?:[.]0)?,"), "#EXTINF:5.76,").encodeToByteArray()
            }
            val bytes = files.getValue(base + "s1.m4s")
            fun direct(body: ByteArray, duration: Long = 5_760_000L) = HevcClearCmafGridComposer.passThrough(
                HevcClearCmafGridComposer.Feed(init,listOf(body),"channel-$lane"),true,
                ArchiveGop.Window(5_760_000L,duration))
            val output = direct(bytes)
            assertSame(bytes,output.mediaFragments.single())
            assertEquals(listOf(5_760_000L,7_680_000L,9_600_000L),output.sourcePieces.map { it.startUs })
            val folder = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
            if (folder != null) File(folder,"source-$lane.mp4").writeBytes(init + bytes)
            ArchiveFragmentLease(bytes) {}.use { body ->
                output.sourcePieces.forEachIndexed { index, part ->
                    val out = ByteArray(part.size)
                    part.read(body,out,0,0,out.size)
                    val report = CmafBoxInspector.inspect(out,metadata).fragments.single()
                    assertEquals(48,report.sampleCount)
                    assertEquals(lane + 1L,report.trackId)
                    assertEquals(518400L + index * 172800L,report.baseDecodeTimeTicks)
                    assertEquals(2,ByteBuffer.wrap(out).getInt(20))
                    val payload = ByteArrayOutputStream()
                    group.forEach { payload.write(it.data) }
                    assertArrayEquals(payload.toByteArray(),out.copyOfRange(out.size - payload.size(),out.size))
                    if (folder != null) File(folder,"piece-$lane-$index.mp4").writeBytes(init + out)
                }
            }
            for (version in 0..1) {
                val size = 44 + version*8
                val index = ByteBuffer.allocate(size).putInt(size).putInt(0x73696478)
                    .putInt(version shl 24).putInt(lane+1).putInt(90000)
                if (version == 0) index.putInt(0).putInt(0) else index.putLong(0).putLong(0)
                index.putInt(1).putInt(128).putInt(518400).putInt(0x90000000.toInt())
                // Also run the real adaptive Media3 queue below with a v0
                // trailer on group zero and a v1 trailer on group one.
                fun box(type:String, payload:ByteArray) = ByteBuffer.allocate(payload.size+8)
                    .putInt(payload.size+8).put(type.toByteArray()).put(payload).array()
                val type = box("styp","msdh".toByteArray()+ByteArray(4)+"msdhmsix".toByteArray())
                val combo = if(version==0) type+index.array() else index.array()+type
                files[base+"s$version.m4s"] = parent(version) + combo
                assertEquals(3,direct(bytes+type).sourcePieces.size)
                assertTrue(direct(bytes+type+type).sourcePieces.isEmpty())
                assertTrue(direct(bytes+box("styp",ByteArray(8))).sourcePieces.isEmpty())
                assertTrue(direct(bytes+box("styp","msdh12345".toByteArray())).sourcePieces.isEmpty())
                assertTrue(direct(bytes+box("styp","fake1234".toByteArray())).sourcePieces.isEmpty())
                val clock=ByteBuffer.allocate(28).putInt(28).putInt(0x70726674)
                    .putInt(0).putInt(lane+1).putLong(123L).putInt(518400).array()
                for (leading in listOf(false,true)) {
                    val timed=if(leading) clock+bytes+combo else bytes+combo+clock
                    val timedParts=direct(timed).sourcePieces
                    assertEquals(3,timedParts.size)
                    ArchiveFragmentLease(timed) {}.use { body ->
                        val part=if(leading) timedParts.first() else timedParts.last()
                        val out=ByteArray(part.size)
                        part.read(body,out,0,0,out.size)
                        assertArrayEquals(clock,if(leading) out.copyOf(clock.size) else out.takeLast(clock.size).toByteArray())
                        assertEquals(48,CmafBoxInspector.inspect(out,metadata).fragments.single().sampleCount)
                    }
                    assertTrue(direct(timed+clock).sourcePieces.isEmpty())
                }
                val indexed = bytes + combo
                assertSame(indexed,direct(indexed).mediaFragments.single())
                val parts = direct(indexed).sourcePieces
                assertEquals(3,parts.size)
                ArchiveFragmentLease(indexed) {}.use { body ->
                    parts.forEachIndexed { i, piece ->
                        val out = ByteArray(piece.size)
                        piece.read(body,out,0,0,out.size)
                        val local = ByteBuffer.wrap(out)
                        assertEquals(0x73696478,local.getInt(4))
                        assertEquals(out.size-52,local.getInt(40))
                        assertEquals(518400L+i*172800L,local.getLong(20))
                        assertEquals(172800,local.getInt(44))
                        if (folder != null) File(folder,"indexed-$version-$lane-$i.mp4").writeBytes(init+out)
                        assertEquals(48,CmafBoxInspector.inspect(out,metadata).fragments.single().sampleCount)
                    }
                }
                assertTrue(direct(indexed + index.array()).sourcePieces.isEmpty())
                for ((offset,value) in listOf(8 to 1,12 to 0,16 to 0,size-16 to 2,size-12 to -1,size-8 to 0)) {
                    val bad = index.array().copyOf()
                    ByteBuffer.wrap(bad).putInt(offset,value)
                    assertTrue(direct(bytes + bad).sourcePieces.isEmpty())
                }
            }
            val padded=bytes+ByteBuffer.allocate(12).putInt(12).putInt(0x66726565).putInt(0).array()
            assertEquals(output.sourcePieces.map { it.startUs },direct(padded).sourcePieces.map { it.startUs })
            assertTrue(direct(bytes,5_759_999L).sourcePieces.isEmpty())
            val falseSync = bytes.copyOf()
            ByteBuffer.wrap(falseSync).putInt(prefix.size + 92 + 16 + 8,0x02000000)
            assertTrue(direct(falseSync).sourcePieces.isEmpty())
            val auxiliary = ByteBuffer.allocate(20).putInt(20).putInt(0x70726674).array() + bytes
            assertTrue(direct(auxiliary).sourcePieces.isEmpty())
            for (version in 0..1) {
                val length = 28 + 4 * version
                val ref = ByteBuffer.allocate(length).putInt(length).putInt(0x70726674)
                    .putInt(version shl 24).putInt(lane + 1).putLong(123L)
                    .apply { if (version == 0) putInt(518400) else putLong(518400L) }.array()
                val timed = ref + bytes
                val pieces = direct(timed).sourcePieces
                assertEquals(3,pieces.size)
                ArchiveFragmentLease(timed) {}.use { body ->
                    pieces.forEachIndexed { index, piece ->
                        val out = ByteArray(piece.size)
                        piece.read(body,out,0,0,out.size)
                        if (index == 0) assertArrayEquals(ref,out.copyOf(length))
                        else assertEquals(0x6d6f6f66,ByteBuffer.wrap(out).getInt(4))
                        assertEquals(48,CmafBoxInspector.inspect(out,metadata).fragments.single().sampleCount)
                    }
                }
                val appended = padded + ref
                val trailing = direct(appended).sourcePieces
                assertEquals(3,trailing.size)
                ArchiveFragmentLease(appended) {}.use { body ->
                    val last = trailing.last()
                    val out = ByteArray(last.size)
                    last.read(body,out,0,0,out.size)
                    assertArrayEquals(ref,out.copyOfRange(out.size-length,out.size))
                    val cross = ByteArray(length + 3)
                    last.read(body,cross,0,out.size-cross.size,cross.size)
                    assertArrayEquals(out.takeLast(cross.size).toByteArray(),cross)
                    val end = ByteArray(3)
                    last.read(body,end,0,out.size-3,3)
                    assertArrayEquals(ref.takeLast(3).toByteArray(),end)
                    assertEquals(48,CmafBoxInspector.inspect(out,metadata).fragments.single().sampleCount)
                }
                assertTrue(direct(ref + timed).sourcePieces.isEmpty())
                assertTrue(direct(timed + ref).sourcePieces.isEmpty())
                ByteBuffer.wrap(ref).putInt(12,lane+2)
                assertTrue(direct(ref + bytes).sourcePieces.isEmpty())
                assertTrue(direct(bytes + ref).sourcePieces.isEmpty())
            }
        }
        val net = Network(files)
        val primary = F1HlsFeedCapture(net.factory)
        val added = F1HlsFeedCapture(net.factory)
        try {
            primary.prepareVod(feeds(1),0,"channel-0",commentary="en").use { root ->
                added.prepareVod(feeds(2),0,"channel-0",commentary="en").use { grid ->
                    assertTrue(root.adaptiveTimelineMatches(grid,"channel-0"))
                    assertTrue(root.hasIndexedGops())
                    assertEquals(listOf(0L,1_920_000L,3_840_000L),grid.pieces(0).map { it.startUs })
                    val returning = F1HlsFeedCapture(net.factory)
                    try {
                        returning.prepareVod(feeds(1),2520L,"channel-0",commentary="en").use { clipped ->
                            verifyAdaptiveSampleStream(clipped,grid,startUs=2_520_000L)
                        }
                        returning.prepareVod(feeds(1),0,"channel-0",commentary="en").use { single ->
                            verifyAdaptiveSampleStream(root, grid, continued=listOf(single), internalCut=true)
                        }
                    } finally { returning.reset() }
                }
            }
        } finally { primary.reset(); added.reset() }
    }

    private fun verifyAdaptiveSampleStream(root: HevcArchiveVodSession, expanded: HevcArchiveVodSession,
        interrupt: String? = null, continued: List<HevcArchiveVodSession> = emptyList(),
        internalCut: Boolean = false, startUs: Long = 0L) {
        val manifest = requireNotNull(root.preparedStaticManifest())
        val format = manifest.getPeriod(0).adaptationSets.single().representations.single().format
        val selection = androidx.media3.exoplayer.trackselection.FixedTrackSelection(
            androidx.media3.common.TrackGroup(format),0)
        val source = AdaptiveArchiveChunks(root).createDashChunkSource(
            object : androidx.media3.exoplayer.upstream.LoaderErrorThrower {
                override fun maybeThrowError() = Unit
                override fun maybeThrowError(minRetryCount: Int) = Unit
            },manifest,androidx.media3.exoplayer.dash.BaseUrlExclusionList(),0,intArrayOf(0),
            selection,C.TRACK_TYPE_VIDEO,C.TIME_UNSET,false,emptyList(),null,null,
            androidx.media3.exoplayer.analytics.PlayerId.UNSET,null)
        val samples = androidx.media3.exoplayer.source.SampleQueue.createWithoutDrm(
            androidx.media3.exoplayer.upstream.DefaultAllocator(true,64 * 1024))
        val output = androidx.media3.exoplayer.source.chunk.BaseMediaChunkOutput(
            intArrayOf(C.TRACK_TYPE_VIDEO),arrayOf(samples))
        val info = androidx.media3.exoplayer.LoadingInfo.Builder().setPlaybackPositionUs(startUs).build()
        val queue = mutableListOf<androidx.media3.exoplayer.source.chunk.MediaChunk>()
        fun loadVideo() {
            val holder = androidx.media3.exoplayer.source.chunk.ChunkHolder()
            repeat(2) {
                holder.clear()
                source.getNextChunk(info,queue.lastOrNull()?.endTimeUs ?: startUs,queue,holder)
                val chunk = requireNotNull(holder.chunk)
                when (chunk) {
                    is androidx.media3.exoplayer.source.chunk.InitializationChunk -> chunk.init(output)
                    is androidx.media3.exoplayer.source.chunk.BaseMediaChunk -> chunk.init(output)
                    else -> error("Unexpected chunk")
                }
                chunk.load()
                source.onChunkLoadCompleted(chunk)
                if (chunk is androidx.media3.exoplayer.source.chunk.MediaChunk) {
                    queue += chunk
                    return
                }
            }
            error("Media not delivered after initialization")
        }
        try {
            loadVideo()
            val retained = samples.writeIndex
            assertTrue(retained > 0)
            assertEquals(root.codecFormatId,samples.upstreamFormat?.id)
            val slots=root.sourceLabels.indices.filterTo(mutableSetOf()) { slot ->
                root.sourceLabels[slot] == expanded.sourceLabels.getOrNull(slot)
            }
            if (startUs > 0) {
                val prefix = queue.single() as ArchiveGopChunk
                assertEquals(1_920_000L,prefix.startTimeUs)
                assertEquals(startUs,prefix.clippedStartTimeUs)
                assertEquals(3_840_000L,prefix.endTimeUs)
                assertTrue(samples.seekTo(startUs,false))
                loadVideo()
                assertEquals(listOf(3_840_000L),root.queuedCutsUs)
                assertEquals(3_840_000L,queue.last().startTimeUs)
                assertEquals(5_760_000L,queue.last().endTimeUs)
                assertEquals(3_840_000L,root.nextSplice(expanded,startUs/1000L,slots)?.startUs)
                return
            }
            if (internalCut) {
                assertEquals(48,retained)
                assertEquals(5_760_000L,root.nextSplice(expanded,1000,slots)?.startUs)
                loadVideo()
                assertEquals(96,samples.writeIndex)
                // The second chunk is complete, and the last one is still pending.
                val pending = androidx.media3.exoplayer.source.chunk.ChunkHolder()
                source.getNextChunk(info,queue.last().endTimeUs,queue,pending)
                assertEquals(listOf(1_920_000L,3_840_000L),root.queuedCutsUs)
                // Keep the real decoded parent and replacement. Extend only
                // the incumbent index to reproduce a 51.84 s buffered queue.
                val observed=root.queuedCutsUs
                val longQueue=List(27) { index -> index*1_920_000L }
                val artificialCuts=ArchiveCameraChange.completedCuts(longQueue) {
                    it.takeIf { time -> time%5_760_000L!=0L }
                }
                assertTrue(root.publishQueue(root.currentQueue(),emptyList(),artificialCuts))
                val cut = requireNotNull(root.nextSplice(expanded,1000,slots))
                assertEquals(3_840_000L,root.nextSplice(expanded,1570,slots)?.startUs)
                assertTrue(root.publishQueue(root.currentQueue(),emptyList(),observed))
                assertTrue(cut.internalCut)
                assertEquals(1_920_000L,cut.startUs)
                // Reproduce #9. A continuation carries the parent's index,
                // but cancelling it cannot recreate a consumed first piece.
                val missed = cut.copy(startUs=0L,internalCut=false)
                val tail = pending.chunk as ArchiveGopChunk
                assertTrue(root.localVideoSplice.arm(missed))
                repeat(60) {
                    assertFalse(source.shouldCancelLoad(1_000_000L,tail,queue + tail))
                }
                assertTrue(root.localVideoSplice.cancelBeforeRead(expanded))
                assertEquals(3_840_000L,root.nextSplice(expanded,1620,slots)?.startUs)
                root.rendererReadUs=1_910_000L
                assertEquals(3_840_000L,root.nextSplice(expanded,1620,slots)?.startUs)
                root.rendererReadUs=1_500_000L
                // The replacement and incumbent independently indexed these
                // IDRs. Exercise each playback rate across both sides of the fence.
                for (speed in listOf(.25f,.5f,1f,1.5f,2f)) {
                    assertEquals(cut,root.retryQueuedCut(missed,1000,speed))
                    assertTrue(expanded.hasRetainedHandoffAt(1920L))
                    val leadUs=if (speed==1f) 225_000L else (350_000.0*speed).toLong()
                    // Sweep both the original and pinned thresholds. The
                    // unpinned 350 ms rule above still applies at every speed.
                    for (delta in -145L..20L) {
                        val at=1920L-leadUs/1000+delta
                        assertEquals("speed=$speed positionMs=$at",
                            if (at*1000+leadUs < 1_920_000L) 1_920_000L else 3_840_000L,
                            root.nextSplice(expanded,at,slots,speed)?.startUs)
                    }
                }
                val pinned = requireNotNull(root.nextSplice(expanded,1620,slots))
                assertTrue(pinned.pinnedIdr)
                assertEquals(pinned,root.retryQueuedCut(missed,1620,1f))
                assertEquals(pinned,root.retryQueuedCut(missed,1694,1f))
                val streamed = missed.copy(progressiveEpoch = 9L, lateProgressive = true)
                assertEquals(pinned,root.retryQueuedCut(streamed,1694,1f))
                assertEquals(3_840_000L,root.retryQueuedCut(missed,1695,1f)?.startUs)
                assertEquals(3_840_000L,root.retryQueuedCut(missed,1620,1.5f)?.startUs)
                root.rendererReadUs=-1L
                assertEquals(3_840_000L,root.retryQueuedCut(missed,1620,1f)?.startUs)
                root.rendererReadUs=1_860_000L
                assertEquals(3_840_000L,root.retryQueuedCut(missed,1620,1f)?.startUs)
                root.rendererReadUs=1_500_000L
                assertTrue(expanded.holdsIndexedCut(pinned.group,pinned.startUs,pinned.endUs))
                assertFalse(expanded.holdsIndexedCut(pinned.group,pinned.startUs+1,pinned.endUs))
                assertFalse(expanded.holdsIndexedCut(pinned.group,pinned.startUs,pinned.endUs+1))
                assertNull(root.retryQueuedCut(missed,1000,Float.NaN))
                assertNull(root.retryQueuedCut(cut,1000,1f))
                // Build 26. The renderer crossed the cut while the playback clock
                // still had 470 ms left. Recover the next verified IDR in this parent.
                root.rendererReadUs=2_040_000L
                val recovered = requireNotNull(root.retryQueuedCut(cut,1450,1f))
                assertEquals(cut.group,recovered.group)
                assertEquals(3_840_000L,recovered.startUs)
                root.rendererReadUs=3_780_000L
                assertNull(root.retryQueuedCut(cut,1450,1f))
                root.rendererReadUs=1_500_000L
                val next = requireNotNull(root.retryQueuedCut(missed,1900,1f))
                assertEquals(3_840_000L,next.startUs)
                assertEquals(next,root.retryQueuedCut(cut,1920,1f))
                assertTrue(root.localVideoSplice.arm(next))
                assertTrue(source.shouldCancelLoad(1_920_000L,tail,queue + tail))
                assertFalse(source.shouldCancelLoad(1_920_000L,tail,queue + tail))
                assertTrue(root.localVideoSplice.cancelBeforeRead(expanded))
                assertNull(root.retryQueuedCut(missed,3800,1f))
                assertEquals(cut,root.retryQueuedCut(missed,1000,1f))
                assertTrue(expanded.hasRetainedHandoffAt(1920L))
                assertTrue(root.localVideoSplice.arm(cut))
                assertEquals(1,source.getPreferredQueueSize(1_000_000L,queue))
                samples.discardUpstreamSamples(retained)
                queue.removeAt(1)
                loadVideo()
                assertEquals(96,samples.writeIndex)
                assertEquals(expanded.codecFormatId,samples.upstreamFormat?.id)
                assertEquals(cut.startUs,queue.last().startTimeUs)
                assertTrue(root.localVideoSplice.submitted(cut.startUs,System.nanoTime()))
                assertNotNull(root.localVideoSplice.publish(expanded))
                loadVideo()
                assertEquals(144,samples.writeIndex)
                assertEquals(5_760_000L,queue.last().endTimeUs)

                // #24 returned to one camera, then sought behind a retained
                // prefix. Trim the first GOP with the real SampleQueue, claim
                // the last GOP, and verify that the old grid is unreachable.
                val single = continued.single()
                samples.discardTo(1_920_000L,true,false)
                assertEquals(retained,samples.firstIndex)
                queue.removeAt(0)
                val last = requireNotNull(root.nextSplice(single,2500L,slots))
                assertEquals(3_840_000L,last.startUs)
                assertTrue(root.localVideoSplice.arm(last))
                assertEquals(1,source.getPreferredQueueSize(2_500_000L,queue))
                samples.discardUpstreamSamples(2*retained)
                queue.removeAt(1)
                loadVideo()
                assertEquals(single.codecFormatId,samples.upstreamFormat?.id)
                assertTrue(root.localVideoSplice.submitted(last.startUs,System.nanoTime()))
                assertSame(expanded,root.localVideoSplice.publish(single)?.retiredSource)
                assertFalse(root.localVideoSplice.rebaseForSeek(single,2_000_000L))
                assertFalse(samples.seekTo(0L,false))
                assertTrue(root.localVideoSplice.rebaseForSeek(single,0L))
                single.prioritizeSeek(0L)
                samples.reset(false)
                queue.clear()
                loadVideo()
                assertTrue(samples.writeIndex>0)
                assertEquals(0L,queue.single().startTimeUs)
                assertEquals(single.codecFormatId,samples.upstreamFormat?.id)
                assertTrue(samples.seekTo(0L,false))
                assertFalse(root.localVideoSplice.acceptsReader(root,expanded))
                return
            }
            val change = requireNotNull(root.nextSplice(expanded,1000,slots))
            // Compare admissible boundaries on the actual two-second fixture.
            // The former minimum of 350 ms of media skipped the next IDR at 0.5x.
            if (continued.isNotEmpty()) {
                assertTrue(root.segmentCount >= 3)
                assertEquals(2_000_000L,change.startUs)
                val oldGroup = root.segmentAt(1_800_000L+350_000L)+1
                val now = requireNotNull(root.nextSplice(expanded,1800,slots,0.5f))
                val later = requireNotNull(root.nextSplice(expanded,1800,slots,1f))
                assertEquals(oldGroup,later.group)
                assertEquals(400_000L,(now.startUs-1_800_000L)*2L)
                assertEquals(4_000_000L,(later.startUs-now.startUs)*2L)
            }
            // A pending Media3 tail load must yield to an armed replacement
            // without cancelling the predecessor, or a claimed new reader.
            val waiting = androidx.media3.exoplayer.source.chunk.ChunkHolder()
            source.getNextChunk(info,queue.last().endTimeUs,queue,waiting)
            val tail = waiting.chunk as androidx.media3.exoplayer.source.chunk.MediaChunk
            val pending = queue + tail
            assertFalse(source.shouldCancelLoad(1_000_000L,tail,pending))
            assertTrue(root.localVideoSplice.arm(change))
            assertTrue(source.shouldCancelLoad(1_000_000L,tail,pending))
            assertFalse(source.shouldCancelLoad(1_000_000L,tail,pending))
            assertFalse(source.shouldCancelLoad(tail.startTimeUs,tail,pending))
            assertFalse(source.shouldCancelLoad(1_000_000L,tail,listOf(tail)))
            assertFalse(source.shouldCancelLoad(1_000_000L,queue.first(),pending))
            assertTrue(root.localVideoSplice.cancelBeforeRead(expanded))
            assertFalse(source.shouldCancelLoad(1_000_000L,tail,pending))
            assertEquals(retained,samples.writeIndex)
            loadVideo()
            assertEquals(2 * retained,samples.writeIndex)
            assertTrue(root.localVideoSplice.arm(change))
            assertEquals(1,source.getPreferredQueueSize(1_000_000L,queue))
            if (continued.isNotEmpty()) {
                // A later load can hold up discarding the ready boundary. Build
                // the old tail without consuming the armed replacement.
                val laterHolder = androidx.media3.exoplayer.source.chunk.ChunkHolder()
                source.getNextChunk(info,queue.last().endTimeUs,queue,laterHolder)
                val later = laterHolder.chunk as androidx.media3.exoplayer.source.chunk.MediaChunk
                assertTrue(change.startUs in root.queuedParentsUs)
                assertTrue(expanded.tryRetainCachedHandoffAt(2000))
                val near = requireNotNull(root.nextSplice(expanded,1750,slots,readUs=1_800_000L))
                assertTrue("Expected queued 2s parent, got $near",near.pinnedParent)
                assertEquals(change.startUs,near.startUs)
                val snapshot=root.currentQueue()
                val sampled=expanded.nextSplice(expanded,1750,slots,startupCuts=snapshot.cuts,
                    readUs=1_800_000L,startupParents=snapshot.parents)
                assertEquals(near,sampled)
                root.invalidateCameraQueue()
                assertFalse(root.publishQueue(snapshot,snapshot.parents,snapshot.cuts))
                assertTrue(root.queuedParentsUs.isEmpty() && root.queuedCutsUs.isEmpty())
                assertFalse(requireNotNull(root.nextSplice(expanded,1750,slots,readUs=1_800_000L)).pinnedParent)
                assertTrue(root.publishQueue(root.currentQueue(),snapshot.parents,snapshot.cuts))
                assertFalse(requireNotNull(root.nextSplice(expanded,1750,slots,readUs=1_950_000L)).pinnedParent)
                val full = queue + later
                assertFalse(source.shouldCancelLoad(change.startUs,later,full))
                assertFalse(source.shouldCancelLoad(1_000_000L,later,full.drop(1)))
                assertTrue(source.shouldCancelLoad(1_000_000L,later,full))
                assertFalse(source.shouldCancelLoad(1_000_000L,later,full))
            }
            if (interrupt=="BEFORE_CLAIM") {
                assertTrue(root.localVideoSplice.cancelBeforeRead(expanded))
                assertEquals(queue.size,source.getPreferredQueueSize(1_000_000L,queue))
                source.maybeThrowError()
                assertEquals(2*retained,samples.writeIndex)
                assertEquals(root.codecFormatId,samples.upstreamFormat?.id)
                return
            }
            samples.discardUpstreamSamples(retained)
            queue.removeAt(1)
            if (interrupt!=null) {
                val prior=root.videoChunkDataSource(root).createDataSource()
                val next=expanded.videoChunkDataSource(root).createDataSource()
                val segment=DataSpec(Uri.parse("grandvisor-archive:///s-1.m4s"))
                val bytes=ByteArray(32)
                try {
                    prior.open(segment)
                    assertEquals(bytes.size,prior.read(bytes,0,bytes.size))
                    assertThrows(java.io.IOException::class.java) { next.open(segment) }
                    val holder=androidx.media3.exoplayer.source.chunk.ChunkHolder()
                    source.getNextChunk(info,queue.last().endTimeUs,queue,holder)
                    val init=requireNotNull(holder.chunk)
                    assertFalse(root.localVideoSplice.cancelBeforeRead(expanded))
                    assertThrows(java.io.IOException::class.java) { prior.read(bytes,0,bytes.size) }
                    assertThrows(java.io.IOException::class.java) { next.open(DataSpec(Uri.parse("grandvisor-archive:///s-0.m4s"))) }
                    if(interrupt!="AFTER_CLAIM") {
                        next.open(segment)
                        assertEquals(bytes.size,next.read(bytes,0,bytes.size))
                        if(interrupt=="AFTER_SUBMISSION")
                            assertTrue(root.localVideoSplice.submitted(change.startUs,System.nanoTime()))
                    }
                    assertTrue(root.localVideoSplice.rejectClaim(expanded))
                    if (init is androidx.media3.exoplayer.source.chunk.InitializationChunk) init.init(output)
                    assertThrows(java.io.IOException::class.java) { init.load() }
                    assertThrows(java.io.IOException::class.java) { next.read(bytes,0,bytes.size) }
                    assertThrows(java.io.IOException::class.java) { next.open(segment) }
                    assertThrows(java.io.IOException::class.java) { source.maybeThrowError() }
                    source.getNextChunk(info,queue.last().endTimeUs,queue,holder)
                    assertNull(holder.chunk)
                    assertFalse(root.localVideoSplice.submitted(change.startUs,System.nanoTime()))
                    assertNull(root.localVideoSplice.publish(expanded))
                    assertEquals(retained,samples.writeIndex)
                } finally { prior.close(); next.close() }
                return
            }
            loadVideo()
            assertEquals(2 * retained,samples.writeIndex)
            assertEquals(expanded.codecFormatId,samples.upstreamFormat?.id)
            assertEquals(expanded.width,samples.upstreamFormat?.width)
            assertEquals(change.startUs,queue.last().startTimeUs)
            assertNull(root.localVideoSplice.discardFrom())
            assertTrue(root.localVideoSplice.submitted(change.startUs,System.nanoTime()))
            assertNotNull(root.localVideoSplice.publish(expanded))
            var installed = expanded
            continued.forEachIndexed { index, next ->
                val boundaryGroup = index + 2
                val positionMs = boundaryGroup * 2_000L - 1_000L
                val boundary = requireNotNull(root.nextSplice(next,positionMs,setOf(0)))
                assertEquals(boundaryGroup,boundary.group)
                assertNull(root.adaptiveTimelineBlock(next,"channel-0"))
                assertTrue(next.tryRetainCachedHandoffAt(boundary.startUs/1_000L))
                val prefix = samples.writeIndex
                loadVideo()
                assertEquals(prefix+retained,samples.writeIndex)
                assertEquals(installed.codecFormatId,samples.upstreamFormat?.id)
                assertTrue(root.localVideoSplice.arm(boundary))
                assertEquals(boundaryGroup,source.getPreferredQueueSize(positionMs*1_000L,queue))
                samples.discardUpstreamSamples(prefix)
                queue.removeAt(queue.lastIndex)

                loadVideo()
                assertEquals(prefix+retained,samples.writeIndex)
                assertEquals(boundary.startUs,queue.last().startTimeUs)
                assertEquals(next.codecFormatId,samples.upstreamFormat?.id)
                assertEquals(next.width,samples.upstreamFormat?.width)
                assertFalse(root.localVideoSplice.acceptsReader(root,installed,boundaryGroup))
                assertSame(installed,root.localVideoSplice.active())
                assertTrue(root.localVideoSplice.submitted(boundary.startUs,System.nanoTime()))
                assertSame(installed,root.localVideoSplice.publish(next)?.retiredSource)
                installed=next
            }
        } finally {
            samples.release()
            source.release()
        }
    }

    private fun archiveSwitchInputs(groupCount: Int = 2): Map<String,ByteArray> {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixtures are not configured", tileDir != null)
        val primary = File(tileDir!!, "source_vod_tiled_2x2.hevc")
        val secondary = File(tileDir, "source_vod_alt_tiled_2x2.hevc")
        val files = network(8, samplesPerFragment = 50, annexBFile = primary,
            alternateAnnexBFile = secondary, repeatIndependentGroups = groupCount).files.toMutableMap()
        for (i in 0 until 8) {
            val base = "https://media.test/f$i/"
            val start = "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n"
            val playlist = files.getValue(base + "video.m3u8").decodeToString()
                .replace("#EXT-X-MAP:", start + "#EXT-X-MAP:")
            files[base + "video.m3u8"] = playlist.encodeToByteArray()
            files[base + "master.m3u8"] = files.getValue(base + "master.m3u8").decodeToString()
                .replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
                .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").encodeToByteArray()
            val audioGroups = (0 until groupCount).joinToString("") { "#EXTINF:2,\na$it.aac\n" }
            files[base + "en.m3u8"] = ("#EXTM3U\n#EXT-X-TARGETDURATION:2\n" + start +
                audioGroups + "#EXT-X-ENDLIST\n").encodeToByteArray()
        }
        return files
    }

    @Test fun bakedCameraUpgradeAcceptsChangedOnboardGeometryButKeepsTheProgrammesExactMedia() = runBlocking<Unit> {
        val dir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue(dir != null)
        val high = File(dir!!,"feed_aligned_programme.hevc")
        val low = File(dir,"feed_aligned_onboard.hevc")
        val programme = "https://media.test/f0/"
        val start = "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n"
        fun fixture(onboard: File, changeProgrammeFragment: Boolean): Network {
            val files = network(2,samplesPerFragment = 50,annexBFile = high,
                alternateAnnexBFile = onboard,repeatIndependentGroups = 2).files.toMutableMap()
            for (lane in 0..1) {
                val url = "https://media.test/f$lane/video.m3u8"
                files[url] = files.getValue(url).decodeToString().replace("#EXT-X-MAP:",start + "#EXT-X-MAP:")
                    .encodeToByteArray()
            }
            val master = programme + "master.m3u8"
            files[master] = files.getValue(master).decodeToString()
                .replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n")
                .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",").encodeToByteArray()
            files[programme + "en.m3u8"] = ("#EXTM3U\n#EXT-X-TARGETDURATION:2\n" + start +
                "#EXTINF:2,\na0.aac\n#EXTINF:2,\na1.aac\n#EXT-X-ENDLIST\n").encodeToByteArray()
            if (changeProgrammeFragment) {
                val playlist = programme + "video.m3u8"
                files[playlist] = files.getValue(playlist).decodeToString().replace("s1.m4s", "new.m4s").encodeToByteArray()
                files[programme + "new.m4s"] = files.getValue(programme + "s1.m4s")
            }
            return Network(files)
        }
        val clock = "channel-0"
        val camera = "channel-1"
        val initial = F1HlsFeedCapture(fixture(low,false).factory)
        installFixtureHevcDecoder()
        try {
            val installedHeights = mapOf(clock to 540,camera to 270)
            initial.prepareVod(feeds(2),0,clock,preferredHeight = 540,commentary = "en",
                preferredHeights = installedHeights, exactHeights = installedHeights).use { root ->
                assertEquals(270,root.actualSourceDimensions[camera]?.second)
                for (changed in listOf(false,true)) {
                    val candidate = F1HlsFeedCapture(fixture(high,changed).factory)
                    try {
                        candidate.prepareVod(feeds(2),0,clock,preferredHeight = 540,commentary = "en",
                            exactHeights = mapOf(clock to 540,camera to 540)).use { next ->
                            assertEquals(540,next.actualSourceDimensions[camera]?.second)
                            assertNull(root.adaptiveTimelineBlock(next,clock))
                            assertEquals(!changed, root.preservesBakedUpgradeInputs(next,clock,camera))
                            assertFalse(root.preservesBakedUpgradeInputs(next,clock,clock))
                            assertEquals(root.audioUris[clock],next.audioUris[clock])
                        }
                    } finally { candidate.reset() }
                }
            }
        } finally {
            initial.reset()
            org.robolectric.shadows.ShadowMediaCodecList.reset()
            HevcArchiveDecoderCapability.invalidateAfterRuntimeRejection()
        }
    }

    @Test fun interruptedAdaptiveClaimRetiresQueuedAndOpenMedia3Readers() = runBlocking<Unit> {
        val files=archiveSwitchInputs()
        for(phase in listOf("BEFORE_CLAIM","AFTER_CLAIM","PARTIAL_READ","AFTER_SUBMISSION")) {
            val network=Network(files)
            val primary=F1HlsFeedCapture(network.factory)
            val added=F1HlsFeedCapture(network.factory)
            try {
                primary.prepareVod(feeds(3),0,"channel-0",commentary="en").use { root ->
                    added.prepareVod(feeds(4),0,"channel-0",commentary="en",
                        startupClock={ ArchiveStartupClock(0,1f,true,upcomingCameraChange=true) }).use { target ->
                        assertTrue(target.tryRetainCachedHandoffAt(2_000L))
                        verifyAdaptiveSampleStream(root,target,phase)
                    }
                }
            } finally { primary.reset(); added.reset() }
        }
    }

    @Test fun missingHeightRefundsOneStaleNetworkReadWithoutBypassingCooldownOrAuthorization() {
        for (failure in listOf(null, java.io.InterruptedIOException("handover"), java.net.SocketTimeoutException())) {
            val lane = RollingRungBudget()
            assertTrue(lane.reserve(0))
            lane.finish(true, failure)
            assertFalse(lane.reserve(29_999))
            assertTrue(lane.reserve(30_000))
            lane.finish(true, failure)
            assertTrue(lane.reserve(60_000))
            lane.finish(true, failure)
            assertFalse(lane.reserve(90_000))
        }
        for (failure in listOf(javax.net.ssl.SSLException("tls"), PermanentCaptureException("invalid"))) {
            val lane = RollingRungBudget()
            assertTrue(lane.reserve(0))
            lane.finish(true, failure)
            assertFalse(lane.reserve(30_000))
        }
        val stable = RollingRungBudget()
        assertTrue(stable.reserve(0))
        stable.finish(false, java.io.IOException("temporary"))
        assertTrue(stable.reserve(30_000))
        stable.finish(false)
        assertFalse(stable.reserve(60_000))
    }

    @Test fun rollingIdleProbeRevalidatesOnlyAuthorizedMissingHeightWithoutSwitchingTheGraph() = runBlocking {
        val original = network(2).files
        val camera = feeds(2)[1]
        val primary = camera.manifestUrl
        val low = primary.replace("master", "low")
        val sibling = primary.replace("master", "sibling")
        val base = original.getValue(primary).decodeToString()
        val target = base.replace("960x540", "1280x720").replace("video.m3u8", "higher.m3u8")
        for (mode in listOf("original", "timeout", "offline", "tls", "explicit", "unknownEpoch")) {
            val alternative = mode == "timeout" || mode == "offline" || mode == "tls"
            val probe = if (alternative) sibling else primary
            val files = java.util.concurrent.ConcurrentHashMap(original)
            if (alternative) {
                files[primary] = base.replace("hvc1.1.6.L93.B0", "avc1.640028").toByteArray()
                files[low] = base.toByteArray()
                files[sibling] = target.toByteArray()
            }
            val net = Network(files)
            val epoch = java.util.concurrent.atomic.AtomicReference(
                app.grandvisor.DefaultNetworkEpochReducer.Snapshot(1, mode != "unknownEpoch", 7))
            val authority = RollingFeedAuthority("ua", "account", "offer", net.factory) { epoch.get() }
            val capture = F1HlsFeedCapture(net.factory, rollingAuthority = authority)
            val request = camera.copy(preferredHeight = if (mode == "explicit") 540 else 720,
                alternativeManifestUrls = if (alternative) listOf(low, sibling) else emptyList())
            val sources = listOf(feeds(2)[0], request)
            val blocked = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            net.beforeOpen = { spec ->
                if (spec.uri.toString() == probe) {
                    if (calls.incrementAndGet() == 1) {
                        if (mode == "timeout") throw java.net.SocketTimeoutException("optional")
                        if (mode == "offline") throw java.io.IOException("optional")
                        if (mode == "tls") throw javax.net.ssl.SSLException("permanent")
                    } else {
                        blocked.countDown()
                        check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    }
                }
            }
            try {
                suspend fun poll() = capture.captureAtPosition("retry-$mode", sources, 100)
                val first = poll()
                assertNull(first.detail, first.failure)
                assertEquals(2, first.capturedFeeds)
                assertEquals(1, calls.get())
                if (!alternative) files[primary] = target.toByteArray()
                // Consume the fixture up to its first genuine idle poll.
                var next = poll()
                repeat(8) { if (next.capturedFeeds > 0) next = poll() }
                assertEquals(0, next.capturedFeeds)
                assertNull(next.detail, next.failure)
                assertEquals(0L, capture.recoveredOfferRevision)
                val version = requireNotNull(capture.latestOutputVersion("retry-$mode"))
                val mediaReads = net.requested.count { it.endsWith(".m4s") }
                if (mode == "explicit" || mode == "unknownEpoch" || mode == "tls") {
                    assertEquals(1, calls.get())
                    assertEquals(listOf(960 to 540), capture.offeredSourceDimensions[request.label])
                    continue
                }
                assertTrue(blocked.await(3, java.util.concurrent.TimeUnit.SECONDS))
                // Another poll can finish while the metadata server is stalled.
                assertNull(poll().failure)
                assertEquals(2, calls.get())
                assertEquals(listOf(960 to 540), capture.offeredSourceDimensions[request.label])
                release.countDown()
                kotlinx.coroutines.withTimeout(3000) {
                    while ((1280 to 720) !in capture.offeredSourceDimensions[request.label].orEmpty())
                        kotlinx.coroutines.delay(5)
                }
                repeat(2) { assertNull(poll().failure) }
                assertEquals(2, calls.get())
                assertEquals(1L, capture.recoveredOfferRevision)
                assertEquals(version, capture.latestOutputVersion("retry-$mode"))
                assertTrue(net.requested.none { it.endsWith("/higher.m3u8") })
                assertEquals(mediaReads, net.requested.count { it.endsWith(".m4s") })
                assertEquals(listOf(960 to 540, 1280 to 720), capture.offeredSourceDimensions[request.label])
                // The new network inherits the active producer, never the idle discovery.
                epoch.set(app.grandvisor.DefaultNetworkEpochReducer.Snapshot(2, true, 8))
                assertEquals(2L, capture.recoveredOfferRevision)
                assertEquals(listOf(960 to 540), capture.offeredSourceDimensions[request.label])
                assertEquals(version, capture.latestOutputVersion("retry-$mode"))
                assertEquals(2, calls.get())
            } finally {
                release.countDown()
                capture.reset()
            }
        }
    }

    @Test fun rollingHlsChecksRemainingAuthorizedMasterForRequestedHeightAndPreservesLowerFallback() = runBlocking {
        val camera = feeds(2)[1]
        val first = camera.manifestUrl.replace("master", "first")
        val second = camera.manifestUrl.replace("master", "second")
        fun master(size:String, rendition:String) = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"hvc1.1.6.L93.B0\",RESOLUTION=$size\n$rendition.m3u8\n"
        val video = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z\n" +
            "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\nv.m4s\n"
        val files = mapOf(
            camera.manifestUrl to master("960x540","avc").replace("hvc1.1.6.L93.B0","avc1.640028"),
            first to master("480x270","low"), second to master("960x540","target"),
            camera.manifestUrl.replace("master","low") to video,
            camera.manifestUrl.replace("master","target") to video
        ).mapValues { it.value.toByteArray() }
        for (mode in listOf("recover","explicitLow","offline","timeout","interrupted","quickVod")) {
            val net = Network(files + mapOf(
                "https://media.test/f0/master.m3u8" to master("960x540","programme").toByteArray(),
                "https://media.test/f0/programme.m3u8" to video.toByteArray()
            ))
            net.beforeOpen = { spec ->
                if (spec.uri.toString() == second) when (mode) {
                    "offline" -> throw java.io.IOException("offline")
                    "timeout" -> throw java.net.SocketTimeoutException("optional sibling")
                    "interrupted" -> throw java.io.InterruptedIOException("cancelled")
                }
            }
            val capture = F1HlsFeedCapture(net.factory)
            val request = camera.copy(alternativeManifestUrls = listOf(first,second),
                preferredHeight = if (mode == "explicitLow") 270 else 540)
            try {
                if (mode == "quickVod") {
                    val programme = feeds(2).first()
                    // The intentionally growing playlists cannot become a finite
                    // session. Verify which camera was opened before that gate.
                    val result = runCatching {
                        capture.prepareVod(listOf(programme, request), 0, programme.label,
                            preferredHeight = 540, quickOnboards = setOf(camera.label),
                            exactHeights = mapOf(programme.label to 540)).close()
                    }
                    assertTrue(result.isFailure)
                    assertTrue(net.requested.any { it.endsWith("/target.m3u8") })
                    assertFalse(net.requested.any { it.endsWith("/low.m3u8") })
                    continue
                }
                if (mode == "interrupted") {
                    val failure = runCatching { capture.preparePublishedFeed(request)?.close() }.exceptionOrNull()
                    assertTrue(failure is java.io.InterruptedIOException)
                    assertFalse(net.requested.any { it.endsWith("/low.m3u8") })
                    continue
                }
                requireNotNull(capture.preparePublishedFeed(request)).close()
                assertEquals(if (mode == "explicitLow") 0 else 1,net.requested.count { it == second })
                assertEquals(if (mode == "recover") 1 else 0,net.requested.count { it.endsWith("/target.m3u8") })
                assertEquals(if (mode == "recover") 0 else 1,net.requested.count { it.endsWith("/low.m3u8") })
            } finally { capture.reset() }
        }
    }

    @Test fun legacyAvcUsesSecondMasterOnlyForIncompatibleFirstLadder() = runBlocking<Unit> {
        val main = feeds(2).first()
        val first = main.manifestUrl.replace("master", "first")
        val second = main.manifestUrl.replace("master", "second")
        val request = main.copy(alternativeManifestUrls=listOf(first,second))
        val inputs = archiveSwitchInputs(4)
        val original = inputs.getValue(main.manifestUrl).decodeToString()
        val height = Regex("RESOLUTION=[0-9]+x([0-9]+)").find(original)!!.groupValues[1].toInt()
        val wrong = original.replace(Regex("RESOLUTION=[0-9]+x[0-9]+"),"RESOLUTION=320x180")
            .replace("video.m3u8","wrong.m3u8")
        assertNotEquals(180,height)
        for (mode in listOf("first","common","exact","neither")) {
            val files = inputs.toMutableMap()
            files[main.manifestUrl] = original.replace("hvc1.1.6.L93.B0","avc1.640028").encodeToByteArray()
            files[first] = (if (mode=="first") original else wrong).encodeToByteArray()
            files[second] = (if (mode=="neither") wrong else original).encodeToByteArray()
            val net=Network(files)
            val capture=F1HlsFeedCapture(net.factory)
            try {
                val exact=if (mode=="exact") mapOf(main.label to height) else emptyMap()
                try {
                    capture.prepareVod(listOf(request,feeds(2).last()),0,main.label,commentary="en",
                        exactHeights=exact).close()
                    assertNotEquals("neither",mode)
                } catch (failure: AvcOnlyHlsOffer) {
                    assertEquals("neither",mode)
                    assertEquals(request,failure.source)
                }
                assertEquals(1,net.requested.count { it==first })
                assertEquals(if (mode=="first") 0 else 1,net.requested.count { it==second })
                assertFalse(net.requested.any { it.endsWith("wrong.m3u8") })
            } finally { capture.reset() }
        }
    }

    @Test fun ordinaryAvcCanUseSameChannelHevcButCannotReuseItAfterWithdrawal() = runBlocking<Unit> {
        val main = feeds(2).first()
        val other = main.manifestUrl.replace("master", "alternate")
        val files = archiveSwitchInputs(4).toMutableMap()
        files[other] = files.getValue(main.manifestUrl)
        val unsupported = main.manifestUrl.replace("master", "unsupported")
        files[unsupported] = """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS="vp09.00.40.08"
unsupported-video.m3u8
""".toByteArray()
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS=\"avc1.640028,mp4a.40.2\"\nvideo.m3u8\n"
        files[main.manifestUrl] = master.toByteArray()
        val network = Network(files)
        val capture = F1HlsFeedCapture(network.factory)
        try {
            val withAlternate = main.copy(alternativeManifestUrls = listOf(unsupported, other))
            capture.prepareVod(listOf(withAlternate,feeds(2).last()), 0, main.label, commentary="en").close()
            assertEquals(1,network.requested.count { it == unsupported })
            assertEquals(1,network.requested.count { it == other })
            try {
                capture.prepareVod(listOf(main), 0, main.label).close()
                fail("Withdrawn HEVC alternative reused")
            } catch (error: AvcOnlyHlsOffer) {
                assertEquals(main, error.source)
            }
            assertEquals(1,network.requested.count { it == other })
        } finally { capture.reset() }
    }

    @Test fun legacyAvcMasterReportsTheExactOrdinaryOfferWithoutTryingCmaf() = runBlocking<Unit> {
        val main = feeds(2).first()
        for ((codec, expectedAvc) in listOf("avc1.640028" to true, "avc3.640028" to true, "vp09.00.40.08" to false)) {
            val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS=\"$codec,mp4a.40.2\"\nvideo.m3u8\n"
            val network = Network(mapOf(main.manifestUrl to master.toByteArray()))
            val capture = F1HlsFeedCapture(network.factory)
            try {
                val error = try {
                    capture.prepareVod(listOf(main), 0, main.label).close()
                    fail("Non-HEVC master accepted for composition")
                    error("Expected permanent capture failure")
                } catch (error: PermanentCaptureException) { error }
                assertEquals(expectedAvc, error is AvcOnlyHlsOffer)
                if (error is AvcOnlyHlsOffer) assertEquals(main, error.source)
                assertFalse(CaptureFailure.from(error).retryable)
                assertEquals(listOf(main.manifestUrl), network.requested)
            } finally { capture.reset() }
        }
    }

    @Test fun compactCameraManifestPreservesEveryMedia3Segment() {
        val count = 1396
        val offset = 90_000L * 1_700_000_000L
        val lengths = LongArray(count) { if (it == count - 1) 90_000L else 518_400L }
        val starts = LongArray(count)
        for (i in 1 until count)
            starts[i] = starts[i-1] + lengths[i-1] + if (i == 611) 1 else 0
        val template = cameraSegmentTemplate(count,90_000L,offset,{starts[it]},{lengths[it]})
        val timeline = starts.indices.joinToString("") { """<S t="${offset + starts[it]}" d="${lengths[it]}"/>""" }
        val urls = starts.indices.joinToString("") { """<SegmentURL media="s-$it.m4s"/>""" }
        val list = """<SegmentList timescale="90000" presentationTimeOffset="$offset" startNumber="0"><Initialization sourceURL="init.mp4"/><SegmentTimeline>$timeline</SegmentTimeline>$urls</SegmentList>"""
        assertTrue(template.length * 100 < list.length)
        fun parse(addressing: String) = androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(
            HevcArchiveVodSession.MANIFEST_URI,
            """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT8037S">
                <Period start="PT0S"><AdaptationSet mimeType="video/mp4"><Representation id="0" bandwidth="1000000">
                $addressing</Representation></AdaptationSet></Period></MPD>""".byteInputStream()
        ).getPeriod(0).adaptationSets.single().representations.single()
        val before = parse(list)
        val after = parse(template)
        assertEquals(before.initializationUri,after.initializationUri)
        val old = requireNotNull(before.index)
        val new = requireNotNull(after.index)
        assertEquals(0L,new.firstSegmentNum)
        val period = 8037_000_000L
        assertEquals(count.toLong(),new.getSegmentCount(period))
        for (i in 0L until count.toLong()) {
            assertEquals(old.getTimeUs(i),new.getTimeUs(i))
            assertEquals(old.getDurationUs(i,period),new.getDurationUs(i,period))
            assertEquals(old.getSegmentUrl(i),new.getSegmentUrl(i))
            assertEquals(i,new.getSegmentNum(old.getTimeUs(i),period))
        }
    }

    @Test fun initialCameraProbeRetiresAnOvertakenReadAndUsesTheNextBoundary() = runBlocking<Unit> {
        val net = Network(archiveSwitchInputs(groupCount = 3))
        val playbackMs = java.util.concurrent.atomic.AtomicLong(0)
        val oldReadClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        net.beforeOpen = { spec ->
            when (spec.uri.toString()) {
                "https://media.test/f0/s1.m4s" -> {
                    playbackMs.set(1_700L)
                    try {
                        check(java.util.concurrent.CountDownLatch(1).await(8, java.util.concurrent.TimeUnit.SECONDS)) {
                            "An overtaken camera probe kept reading"
                        }
                    } finally {
                        // Future.cancel(true) has already returned to the producer.
                        // Model a transport whose close takes another scheduling turn.
                        try { Thread.sleep(80) } finally { oldReadClosed.set(true) }
                    }
                }
                "https://media.test/f0/s2.m4s" -> assertTrue(oldReadClosed.get())
            }
        }
        val capture = F1HlsFeedCapture(net.factory)
        try {
            capture.prepareVod(feeds(2),0,"channel-0",commentary="en",
                startupClock = { ArchiveStartupClock(playbackMs.get(),1f,true,upcomingCameraChange=true) }).use { session ->
                assertTrue(oldReadClosed.get())
                assertTrue(session.manifest().decodeToString().contains("<SegmentTemplate "))
                assertTrue(session.tryRetainCachedHandoffAt(4_000L))
                assertFalse(session.hasPreparedSeek(2_000L))
                assertEquals(2_000L,session.nextPickerMediaWindow(1_500L,1f)?.positionMs)
                assertEquals(4_000L,session.nextPickerMediaWindow(1_500L,1.5f)?.positionMs)
                assertTrue(session.publishQueue(session.currentQueue(),emptyList(),listOf(1_850_000L,1_900_000L,1_950_000L)))
                val current = checkNotNull(session.nextPickerMediaWindow(1_500L,1f))
                assertEquals(0L,current.positionMs)
                assertEquals(1_900L,current.queueBoundaryMs)
                assertEquals(2_000L,session.nextPickerMediaWindow(1_600L,1f)?.positionMs)
                assertEquals(4_000L,session.nextPickerMediaWindow(1_500L,1.5f)?.positionMs)
                assertTrue(session.publishQueue(session.currentQueue(), listOf(2_000_000L, 4_000_000L),
                    listOf(2_080_000L, 2_800_000L)))
                assertEquals(2_000L,session.nextPickerMediaWindow(1_500L,1f)?.queueBoundaryMs)
                val nextParentInternal = checkNotNull(session.nextPickerMediaWindow(1_800L,1f))
                assertEquals(2_000L, nextParentInternal.positionMs)
                assertEquals(2_800L, nextParentInternal.queueBoundaryMs)
            }
            assertFalse(net.requested.any { it.endsWith("s0.m4s") })
        } finally { capture.reset() }
    }

    @Test fun committedCameraChangesReplaceQueuedSamplesAtActualArchiveSizes() = runBlocking<Unit> {
        val files = archiveSwitchInputs()
        val path = listOf(1,3,4,3,1,8,4,4,8,1,7,8,5,1)
        for ((before,after) in path.zipWithNext()) {
            val network=Network(files)
            val primary=F1HlsFeedCapture(network.factory)
            val added=F1HlsFeedCapture(network.factory)
            try {
                primary.prepareVod(feeds(before),0,"channel-0",commentary="en").use { root ->
                    // A replacement reuses slot three but switches from the
                    // alternate stream to the independently encoded primary.
                    val requested=if (before==after) feeds(3)+feeds(5).last() else feeds(after)
                    added.prepareVod(requested,0,"channel-0",commentary="en",
                        startupClock={ ArchiveStartupClock(0,1f,true,upcomingCameraChange=true) }).use { target ->
                        assertNull("$before to $after",root.adaptiveTimelineBlock(target,"channel-0"))
                        assertEquals(before,root.encodedSlotCount)
                        assertEquals(after,target.encodedSlotCount)
                        assertTrue(target.tryRetainCachedHandoffAt(2_000L))
                        verifyAdaptiveSampleStream(root,target)
                        System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let { directory ->
                            for ((index,session) in listOf(root,target).withIndex()) {
                                File(directory,"a31_switch_${before}_${after}_$index.mp4").outputStream().use { out ->
                                    out.write(session.initialization())
                                    out.write(session.segment(index))
                                }
                            }
                        }
                    }
                }
            } finally {
                primary.reset()
                added.reset()
            }
        }
    }

    @Test fun preparedPickerRequiresAnIndexedPinnedGroupAndAnUnreadQueuedParent() = runBlocking<Unit> {
        val network = Network(archiveSwitchInputs(groupCount = 3))
        val primary = F1HlsFeedCapture(network.factory)
        val addition = F1HlsFeedCapture(network.factory)
        try {
            primary.prepareVod(feeds(1), 0, "channel-0", commentary = "en").use { root ->
                addition.prepareVod(feeds(2), 2_000, "channel-0", commentary = "en").use { next ->
                    assertNull(root.adaptiveTimelineBlock(next, "channel-0"))
                    root.rendererReadUs = 1_800_000L
                    assertTrue(root.publishQueue(root.currentQueue(), listOf(2_000_000L), emptyList()))
                    assertNull(root.preparedPickerSplice(next, 1, 1750, 1f))
                    assertTrue(next.retainPreparedPickerGroup(1, 2_000))
                    root.rendererReadUs = 1_100_000L
                    val early = requireNotNull(root.preparedPickerSplice(next, 1, 850, 1f))
                    assertEquals(2_000_000L, early.startUs)
                    assertFalse(early.internalCut)
                    assertFalse(early.pinnedParent)
                    root.rendererReadUs = 1_800_000L
                    val cut = requireNotNull(root.preparedPickerSplice(next, 1, 1750, 1f))
                    assertTrue(cut.pinnedParent)
                    assertEquals(2_000_000L, cut.startUs)
                    assertNull(root.preparedPickerSplice(next, 1, 1750, 1.5f))
                    root.rendererReadUs = 1_950_000L
                    assertNull(root.preparedPickerSplice(next, 1, 1750, 1f))
                    root.invalidateCameraQueue()
                    root.rendererReadUs = 1_800_000L
                    assertNull(root.preparedPickerSplice(next, 1, 1750, 1f))
                }
            }
        } finally {
            addition.reset()
            primary.reset()
        }
    }

    @Test fun terminalPlayerReleaseFencesTheGraphBeforeBackgroundCleanup() = runBlocking<Unit> {
        val capture = F1HlsFeedCapture(Network(archiveSwitchInputs()).factory)
        val tasks = mutableListOf<Runnable>()
        val cleanup = ArchiveSpliceCleanup { tasks.add(it) }
        try {
            capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en").use { session ->
                val pin = session.initializationLease()
                val before = ByteArray(pin.size)
                pin.readInto(before, 0, 0, before.size)
                try {
                    session.retireAfterPlayerRelease(cleanup)
                    assertFalse(session.localVideoSplice.allowsLoad())
                    assertThrows(java.io.IOException::class.java) { session.initializationLease().close() }
                    session.retireAfterPlayerRelease(cleanup)
                    session.close()
                    assertEquals(1, tasks.size)
                    tasks.single().run()
                    val after = ByteArray(pin.size)
                    pin.readInto(after, 0, 0, after.size)
                    assertArrayEquals(before, after)
                } finally {
                    pin.close()
                }
            }
        } finally {
            capture.reset()
        }
    }

    @Test fun preparedPickerUsesPublishedLanesAndOriginalMedia3Queue() = runBlocking<Unit> {
        val network = Network(archiveSwitchInputs(groupCount = 4))
        val captures = List(3) { F1HlsFeedCapture(network.factory) }
        try {
            captures[0].prepareVod(feeds(4), 0, "channel-0", commentary = "en").use { root ->
                captures[1].prepareVod(feeds(2), 2_000, "channel-0", commentary = "en").use { active ->
                    captures[2].prepareVod(feeds(3), 4_000, "channel-0", commentary = "en").use { next ->
                        assertNull(root.adaptiveTimelineBlock(next, "channel-0"))
                        assertTrue(next.retainPreparedPickerGroup(2, 4_000))
                        root.rendererReadUs = 3_800_000L
                        assertTrue(root.publishQueue(root.currentQueue(), listOf(4_000_000L), emptyList()))
                        assertNull(root.preparedPickerSplice(next, 2, 3_750, 1f))

                        val splice = root.localVideoSplice
                        assertTrue(splice.arm(ArchiveVideoSplice.Spec(active, 1, 2_000_000L, 4_000_000L,
                            setOf(0, 1), adaptive = true)))
                        assertSame(active, splice.claimBoundary(1))
                        val opened = System.nanoTime()
                        splice.opened(active, 1, opened)
                        assertTrue(splice.submitted(2_000_000L, opened))
                        assertNotNull(splice.publish(active))

                        val cut = requireNotNull(root.preparedPickerSplice(next, 2, 3_750, 1f))
                        assertTrue(cut.pinnedParent)
                        assertEquals(4_000_000L, cut.startUs)
                        assertEquals(setOf(0, 1), cut.retainedSlots)
                        assertNull(active.preparedPickerSplice(next, 2, 3_750, 1f))
                        root.invalidateCameraQueue()
                        assertNull(root.preparedPickerSplice(next, 2, 3_750, 1f))
                    }
                }
            }
        } finally {
            captures.asReversed().forEach(F1HlsFeedCapture::reset)
        }
    }

    @Test fun multipleCameraChangesKeepOneMedia3QueueAcrossExpansionAndShrink() = runBlocking<Unit> {
        val net = Network(archiveSwitchInputs(groupCount = 4))
        val counts = listOf(1,4,1,8)
        val captures = counts.map { F1HlsFeedCapture(net.factory) }
        val sessions = mutableListOf<HevcArchiveVodSession>()
        try {
            for ((index,count) in counts.withIndex()) {
                val session = captures[index].prepareVod(feeds(count),index*2_000L,"channel-0",commentary="en")
                sessions.add(session)
                assertEquals(count,session.encodedSlotCount)
            }
            verifyAdaptiveSampleStream(sessions[0],sessions[1],continued=sessions.drop(2))
        } finally {
            sessions.asReversed().forEach { it.close() }
            captures.asReversed().forEach { it.reset() }
        }
    }

    @Test fun fixedArchiveFirstCameraAndLargerSelectionsShareOneStream() = runBlocking<Unit> {
        val files=archiveSwitchInputs()
        val dynamic = Network(files)
        val directCapture = F1HlsFeedCapture(dynamic.factory)
        val expandedCapture = F1HlsFeedCapture(dynamic.factory)
        try {
            directCapture.prepareVod(feeds(1), 0, "channel-0", commentary = "en").use { direct ->
                // The existing camera owns group zero. Check that the new source
                // validates the future boundary itself, even with a moving clock.
                expandedCapture.prepareVod(feeds(2), 0, "channel-0", commentary = "en",
                    startupClock = { ArchiveStartupClock(0, 1f, true, upcomingCameraChange = true) }).use { expanded ->
                    assertFalse(expanded.hasPreparedSeek(0L))
                    assertTrue(expanded.tryRetainCachedHandoffAt(2_000L))
                    assertTrue(expanded.hasRetainedHandoffAt(2_000L))
                    assertEquals(1, direct.encodedSlotCount)
                    assertEquals(2, expanded.encodedSlotCount)
                    assertEquals(2 * direct.width, expanded.width)
                    assertFalse(direct.matchesInitialization(expanded))
                    assertTrue(direct.adaptiveTimelineMatches(expanded,"channel-0"))
                    assertTrue(expanded.adaptiveTimelineMatches(direct,"channel-0"))
                    assertTrue(requireNotNull(direct.nextSplice(expanded, 1000, setOf(0))).adaptive)
                    verifyAdaptiveSampleStream(direct, expanded)
                    System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let { directory ->
                        for ((index, session) in listOf(direct, expanded, direct).withIndex()) {
                            File(directory, "a26_resize_$index.mp4").outputStream().use { output ->
                                output.write(session.initialization())
                                output.write(session.segment(index % 2))
                            }
                        }
                    }
                }
            }
        } finally { directCapture.reset(); expandedCapture.reset() }
        for (capacity in listOf(2, 4, 8)) {
            val net = Network(files)
            val rootCapture = F1HlsFeedCapture(net.factory)
            val candidateCapture = F1HlsFeedCapture(net.factory)
            try {
                rootCapture.prepareVod(feeds(1), 0, "channel-0", commentary = "en", reservedAtlasSlots = capacity).use { root ->
                    assertEquals(listOf("channel-0"), root.sourceLabels)
                    assertEquals(capacity, root.encodedSlotCount)
                    assertEquals(256 * capacity, root.width)
                    assertEquals(capacity, root.mixedSourceRects.size)
                    assertTrue(net.requested.all { it.contains("/f0/") })
                    candidateCapture.prepareVod(feeds(capacity), 2_000, "channel-0", commentary = "en", reservedAtlasSlots = capacity).use { next ->
                        assertEquals((0 until capacity).map { "channel-$it" }, next.sourceLabels)
                        assertTrue(root.spliceCompatible(next, "channel-0"))
                        assertArrayEquals(root.initialization(), next.initialization())
                        root.rendererReadUs = 1_800_000L
                        assertTrue(root.publishQueue(root.currentQueue(), listOf(2_000_000L), emptyList()))
                        assertNull(root.preparedPickerSplice(next, 1, 1_750, 1f))
                        assertTrue(next.retainPreparedPickerGroup(1, 2_000))
                        val prepared = requireNotNull(root.preparedPickerSplice(next, 1, 1_750, 1f))
                        assertEquals(2_000_000L, prepared.startUs)
                        assertEquals(setOf(0), prepared.retainedSlots)
                        assertFalse(prepared.adaptive)
                        assertTrue(next.hasRetainedHandoffAt(2_000L))
                        assertNull(root.preparedPickerSplice(next, 1, 2_000, 1f))
                        root.invalidateCameraQueue()
                        val first = root.segment(0)
                        val replacement = next.segment(1)
                        assertFalse(root.segment(1).contentEquals(replacement))
                        val splice = requireNotNull(root.nextSplice(next, 1_000, setOf(0)))
                        assertTrue(root.localVideoSplice.arm(splice))
                        val ds = root.dataSourceFactory().createDataSource()
                        try {
                            val length = ds.open(DataSpec(Uri.parse("content://pitwall-archive/s-1.m4s")))
                            val decodedInput = ByteArray(length.toInt())
                            var offset = 0
                            while (offset < decodedInput.size) {
                                val read = ds.read(decodedInput, offset, decodedInput.size - offset)
                                check(read > 0)
                                offset += read
                            }
                            assertArrayEquals(replacement, decodedInput)
                            assertTrue(root.localVideoSplice.submitted(splice.startUs, System.nanoTime()))
                            assertNotNull(root.localVideoSplice.publish(next))
                            assertNull(root.preparedPickerSplice(next, 1, 1_750, 1f))
                        } finally { ds.close() }
                        System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let { directory ->
                            File(directory, "a25_fixed_archive_switch_$capacity.mp4").outputStream().use { output ->
                                output.write(root.initialization())
                                output.write(first)
                                output.write(replacement)
                            }
                        }
                    }
                }
            } finally { rootCapture.reset(); candidateCapture.reset() }
        }
    }

    @Test fun fiveTiledSourcesProduceOneFiniteTrackWithoutDiscardingCameraTiles() = runBlocking {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixture is not configured", tileDir != null)
        val source = File(tileDir!!, "source_vod_tiled_2x2.hevc")
        val capture = F1HlsFeedCapture(network(5, samplesPerFragment = 50, annexBFile = source).factory)
        val session = capture.prepareVod(feeds(5), 0, "channel-0")
        try {
            val report = CmafBoxInspector.inspect(session.initialization())
            val config = report.tracks.single().hevcConfiguration!!
            assertEquals(10, config.pps.single().numTileColumns)
            assertEquals(2, config.pps.single().numTileRows)
            assertEquals(1280, session.width)
            assertEquals(128, session.height)
            val evidence = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
            if (evidence != null) File(evidence, "native_vod_five_tiled_feeds.mp4").outputStream().use { output ->
                output.write(session.initialization())
                for (number in 0 until session.segmentCount) output.write(session.segment(number))
            }
        } finally { session.close(); capture.reset() }
    }

    @Test fun fiveTiledSourcesCanComposeAcrossMultipleEncodedRows() = runBlocking {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixture is not configured", tileDir != null)
        val source = File(tileDir!!, "source_vod_tiled_2x2.hevc")
        val alternate = File(tileDir, "source_vod_alt_tiled_2x2.hevc")
        val capture = F1HlsFeedCapture(network(5, samplesPerFragment = 50, annexBFile = source,
            alternateAnnexBFile = alternate).factory,
            maximumOutputWidth = 1024)
        val session = capture.prepareVod(feeds(5), 0, "channel-0")
        try {
            assertEquals(2, session.atlasColumns)
            assertEquals(3, session.atlasRows)
            assertEquals(512, session.width)
            assertEquals(384, session.height)
            val report = CmafBoxInspector.inspect(session.initialization())
            assertEquals(1, report.tracks.size)
            assertEquals(4, report.tracks.single().hevcConfiguration!!.pps.single().numTileColumns)
            assertEquals(6, report.tracks.single().hevcConfiguration!!.pps.single().numTileRows)
            val evidence = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")?.let(::File)
            if (evidence != null) File(evidence, "native_vod_five_tiled_rows.mp4").outputStream().use { output ->
                output.write(session.initialization())
                for (number in 0 until session.segmentCount) output.write(session.segment(number))
            }
        } finally { session.close(); capture.reset() }
    }

    @Test fun relayVideoFenceDoesNotInferVerifiedGopsOrContiguousDelivery() {
        val fence = app.grandvisor.cast.RelayVideoFence()
        fence.admit(4, 5_000_000)
        fence.admit(1, 2_000_000)
        fence.served(4, 5_000_000, null)
        assertEquals(-1L, fence.snapshot().verifiedEndUs)
        fence.served(4, 5_000_000, 4_999_999)
        assertEquals(-1L, fence.snapshot().verifiedEndUs)
        fence.served(1, 2_000_000, 2_000_000)
        val result = fence.snapshot()
        assertEquals(4, result.admittedGroup)
        assertEquals(4, result.servedGroup)
        assertEquals(2_000_000L, result.verifiedEndUs)
        fence.served(4, 5_000_000, 5_000_000)
        assertEquals(5_000_000L, fence.snapshot().verifiedEndUs)
        assertEquals(2_000_000L, result.verifiedEndUs)
    }

    private fun castArchiveNetwork(headers: Map<String, List<String>> = emptyMap()): Network {
        val files = network(2).files.toMutableMap()
        val primary = "https://media.test/f0/master.m3u8"
        files[primary] = files.getValue(primary).toString(Charsets.UTF_8).replace("#EXTM3U\n", "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"cc\",NAME=\"English\",LANGUAGE=\"en\",URI=\"cc.m3u8\"\n")
            .replace("BANDWIDTH=1000000,", "BANDWIDTH=1000000,AUDIO=\"audio\",SUBTITLES=\"cc\",").toByteArray()
        files["https://media.test/f0/en.m3u8"] = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\na0.aac\n#EXTINF:1,\na1.aac\n#EXT-X-ENDLIST\n".toByteArray()
        files["https://media.test/f0/cc.m3u8"] = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ncc0.vtt\n#EXTINF:1,\ncc0.vtt\n#EXT-X-ENDLIST\n".toByteArray()
        val caption = "WEBVTT\n\n00:00.000 --> 00:01.000\nCommentary\n".toByteArray()
        files["https://media.test/f0/cc0.vtt"] = caption
        val audio = app.grandvisor.cast.BakedAacAdts.wrap(byteArrayOf(1, 2, 3), 48_000, 2)
        files["https://media.test/f0/a0.aac"] = audio
        files["https://media.test/f0/a1.aac"] = audio
        return Network(files, headers)
    }

    @Test fun castRelayServesOnlyCapabilityScopedVideoResources() = runBlocking {
        val network = castArchiveNetwork()
        val caption = network.files.getValue("https://media.test/f0/cc0.vtt")
        val audio = network.files.getValue("https://media.test/f0/a0.aac")
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en")
        val relay = app.grandvisor.cast.SceneCastRelay(session, CmafHttpReader(network.factory), "127.0.0.1")
        try {
            val base = relay.googleCastMediaUrl.substringBeforeLast('/') + "/"
            assertEquals(404, relayRequest(base.replace(Regex("/s/[^/]+/"), "/s/guessed/") + "init.mp4").first)
            // Even a valid capability is not published until the selected audio
            // has passed validation, exactly as in the production Cast startup.
            assertEquals(404, relayRequest(base + "video.m3u8").first)
            assertEquals(404, relayRequest(base + "init.mp4").first)
            assertEquals(404, relayRequest(relay.googleCastMediaUrl).first)
            session.awaitProgramme("channel-0")
            val audioOpened = java.util.concurrent.CountDownLatch(1)
            val captionOpened = java.util.concurrent.CountDownLatch(1)
            network.beforeOpen = { spec ->
                if (spec.uri.lastPathSegment == "en.m3u8") {
                    audioOpened.countDown()
                    check(captionOpened.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Captions waited for audio" }
                }
                if (spec.uri.lastPathSegment == "cc0.vtt") {
                    check(audioOpened.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "Audio waited for captions" }
                    assertEquals(404, relayRequest(relay.googleCastMediaUrl).first)
                    captionOpened.countDown()
                }
            }
            relay.validateAudio()
            network.beforeOpen = null
            val master = relayRequest(relay.googleCastMediaUrl)
            assertEquals(200, master.first)
            assertTrue(master.second.decodeToString().contains("cc-0.m3u8"))
            assertArrayEquals(caption, relayRequest(base + "cc-0-0.vtt").second)
            val manifest = relayRequest(base + "video.m3u8")
            assertEquals(200, manifest.first)
            assertFalse(manifest.second.toString(Charsets.UTF_8).contains("media.test"))
            val init = relayRequest(base + "init.mp4")
            assertEquals(200, init.first)
            assertArrayEquals(session.initialization(), init.second)
            val audioManifest = relayRequest(base + "audio.m3u8")
            assertEquals(200, audioManifest.first)
            val rewritten = audioManifest.second.toString(Charsets.UTF_8)
            assertFalse(rewritten.contains("media.test"))
            val audioNames = rewritten.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
            assertEquals(2, audioNames.size)
            for (name in audioNames) {
                assertTrue(name.matches(Regex("a-[0-9a-f]{24}")))
                val response = relayRequest(base + name)
                assertEquals(200, response.first)
                assertArrayEquals(audio, response.second)
            }
            assertEquals(404, relayRequest(base.replace(Regex("/s/[^/]+/"), "/s/guessed/") + "init.mp4").first)
            assertEquals(404, relayRequest(base + "http://unlisted.test/token").first)
            val fence = relay.videoFence
            assertEquals(-1, fence.snapshot().admittedGroup)
            assertEquals(404, relayRequest(base.replace(Regex("/s/[^/]+/"), "/s/guessed/") + "s-1.m4s").first)
            assertEquals(-1, fence.snapshot().admittedGroup)
            val last = base + "s-1.m4s"
            val head = relayRequest(last, method = "HEAD")
            assertEquals(200, head.first)
            assertTrue(head.second.isEmpty())
            assertEquals(1, fence.snapshot().admittedGroup)
            assertEquals(2_000_000L, fence.snapshot().admittedEndUs)
            assertEquals(416, relayRequest(last, range = "bytes=5-2").first)
            val partial = relayRequest(last, range = "bytes=0-9")
            assertEquals(206, partial.first)
            assertEquals(10, partial.second.size)
            assertEquals(-1, fence.snapshot().servedGroup)
            assertEquals(-1L, fence.snapshot().verifiedEndUs)
            assertEquals(200, relayRequest(base + "s-0.m4s").first)
            assertEquals(1_000_000L, fence.snapshot().servedEndUs)
            assertEquals(1, fence.snapshot().admittedGroup)
            val entire = relayRequest(last, range = "bytes=0-")
            assertEquals(206, entire.first)
            assertArrayEquals(session.segment(1), entire.second)
            assertArrayEquals(entire.second.copyOf(10), partial.second)
            assertEquals(200, relayRequest(base + "s-0.m4s").first)
            assertEquals(1, fence.snapshot().servedGroup)
            assertEquals(2_000_000L, fence.snapshot().servedEndUs)
        } finally { relay.close(); session.close(); capture.reset() }
    }

    @Test fun castRelayReusesFreshProgrammePlaylistsOnlyWithinTheirScope() = runBlocking {
        val network = castArchiveNetwork(mapOf("Cache-Control" to listOf("max-age=30")))
        var scope = Any()
        val capture = F1HlsFeedCapture(network.factory, metadataScope = { scope },
            programmeStoreFactory = { PreparedArchivePlaylistStore(currentScope = { scope }) })
        val audio = "https://media.test/f0/en.m3u8"
        val captions = "https://media.test/f0/cc.m3u8"
        val sample = "https://media.test/f0/cc0.vtt"
        fun requests() = listOf(audio, captions, sample).map { uri -> network.requested.count { it == uri } }
        try {
            capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en").use { session ->
                session.awaitProgramme("channel-0")
                assertEquals(listOf(1, 1, 0), requests())
                app.grandvisor.cast.SceneCastRelay(session, CmafHttpReader(network.factory), "127.0.0.1").use {
                    it.validateAudio()
                    assertEquals(listOf(1, 1, 1), requests())
                    val master = relayRequest(it.googleCastMediaUrl)
                    assertEquals(200, master.first)
                    assertTrue(master.second.decodeToString().contains("cc-0.m3u8"))
                }
                scope = Any()
                app.grandvisor.cast.SceneCastRelay(session, CmafHttpReader(network.factory), "127.0.0.1").use {
                    it.validateAudio()
                    assertEquals(listOf(2, 2, 2), requests())
                    assertEquals(200, relayRequest(it.googleCastMediaUrl).first)
                }
            }
        } finally { capture.reset() }
    }

    @Test fun castRelayReusesOnlyTheFreshStandaloneAudioInitialization() = runBlocking {
        fun box(type: String, payload: ByteArray): ByteArray = ByteBuffer.allocate(8 + payload.size)
            .putInt(8 + payload.size).put(type.encodeToByteArray()).put(payload).array()
        val ftyp = box("ftyp", "iso6".encodeToByteArray() + ByteArray(4) + "iso6cmfc".encodeToByteArray())
        val handler = box("hdlr", ByteArray(8) + "soun".encodeToByteArray() + ByteArray(12))
        val sample = box("mp4a", ByteArray(28))
        val descriptions = box("stsd", ByteArray(4) + byteArrayOf(0, 0, 0, 1) + sample)
        val init = ftyp + box("moov", box("trak", box("mdia", handler + box("minf", box("stbl", descriptions)))))
        val programme = "https://media.test/f0/en.m3u8"
        val initializer = "https://media.test/f0/audio-init.mp4"

        for ((cacheControl, range) in listOf("max-age=30" to "", "no-store" to "", "max-age=30" to ",BYTERANGE=\"${init.size}@0\"")) {
            val files = castArchiveNetwork().files.toMutableMap()
            val map = "#EXT-X-MAP:URI=\"audio-init.mp4\"$range\n"
            files[programme] = files.getValue(programme).decodeToString().replaceFirst("#EXTINF:", map + "#EXTINF:").encodeToByteArray()
            files[initializer] = init
            val network = Network(files, mapOf("Cache-Control" to listOf(cacheControl)))
            val capture = F1HlsFeedCapture(network.factory)
            val scope = java.util.concurrent.atomic.AtomicReference(Any())
            val reuse = cacheControl != "no-store" && range.isEmpty()
            fun reads() = network.requested.count { it == initializer }
            try {
                capture.prepareVod(feeds(2), 0, "channel-0", commentary = "en").use { session ->
                    app.grandvisor.cast.SceneCastRelay(session, CmafHttpReader(network.factory), "127.0.0.1", metadataScope = scope::get).use { relay ->
                        val base = relay.googleCastMediaUrl.substringBeforeLast('/') + "/"
                        relay.validateAudio()
                        assertEquals(1, reads())
                        val manifest = relayRequest(base + "audio.m3u8")
                        assertEquals(200, manifest.first)
                        val path = manifest.second.decodeToString().lineSequence().first { it.startsWith("#EXT-X-MAP:") }
                            .substringAfter("URI=\"").substringBefore('"')
                        assertTrue(path.matches(Regex("a-[0-9a-f]{24}")))
                        val address = base + path
                        val body = relayRequest(address)
                        assertEquals(200, body.first)
                        assertArrayEquals(init, body.second)
                        assertEquals(if (reuse) 1 else 2, reads())
                        if (reuse) {
                            val head = relayRequest(address, method = "HEAD")
                            assertEquals(200, head.first)
                            assertTrue(head.second.isEmpty())
                            assertEquals(1, reads())

                            val partial = relayRequest(address, range = "bytes=0-7")
                            assertEquals(206, partial.first)
                            assertArrayEquals(init.copyOf(8), partial.second)
                            assertEquals(2, reads())

                            scope.set(Any())
                            assertArrayEquals(init, relayRequest(address).second)
                            assertEquals(3, reads())
                        }
                    }
                }
            } finally { capture.reset() }
        }
    }

    @Test fun castLeaseKeepsTheEncodedSourceAliveUntilTheLastConsumerStops() = runBlocking {
        val capture = F1HlsFeedCapture(network(2).factory)
        val session = capture.prepareVod(feeds(2), 0, "channel-0")
        val lease = session.acquireLease()
        session.close(); session.close()
        try { assertTrue(session.initialization().isNotEmpty()) }
        finally { lease.close(); lease.close(); capture.reset() }
        try { session.initialization(); fail("The final receiver release must close the source") }
        catch (_: java.io.IOException) {}
    }

    @Test fun castHlsIndexIsFiniteAndItsCodecStringIsParsedByMedia3() = runBlocking {
        val capture = F1HlsFeedCapture(network(2).factory)
        val session = capture.prepareVod(feeds(2), 1100, "channel-0")
        try {
            val playlist = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(Uri.parse("http://receiver.test/video.m3u8"),
                session.hlsPlaylist().byteInputStream()) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
            assertTrue(playlist.hasEndTag)
            assertEquals(2, playlist.segments.size)
            assertEquals(2_000_000L, playlist.durationUs)
            val format = androidx.media3.common.Format.Builder().setSampleMimeType("video/hevc").setCodecs(session.codecString()).build()
            assertNotNull(androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getCodecProfileAndLevel(format))
            assertFalse(session.hlsPlaylist().contains("media.test"))
        } finally { session.close(); capture.reset() }
    }

    @Test fun oneCameraCastKeepsTheOriginalClearCmafBytesAndDoesNotInventAnotherFeed() = runBlocking {
        val network = network(1)
        val capture = F1HlsFeedCapture(network.factory)
        val session = capture.prepareVod(feeds(1), 0, "channel-0")
        try {
            assertEquals(listOf("channel-0"), session.sourceLabels)
            assertEquals(960, session.width)
            assertArrayEquals(network.files.getValue("https://media.test/f0/s0.m4s"), session.segment(0))
            assertArrayEquals(network.files.getValue("https://media.test/f0/init.mp4"), session.initialization())
        } finally { session.close(); capture.reset() }
    }

    private fun relayRequest(address: String, body: String? = null,
                             method: String = if (body == null) "GET" else "POST",
                             range: String? = null): Pair<Int, ByteArray> {
        val uri = java.net.URI(address)
        return java.net.Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 10_000
            val bytes = body?.toByteArray() ?: byteArrayOf()
            val headers = range?.let { "Range: $it\r\n" }.orEmpty()
            socket.getOutputStream().write(("$method ${uri.rawPath} HTTP/1.1\r\nHost: ${uri.host}\r\n${headers}Content-Length: ${bytes.size}\r\n\r\n").toByteArray() + bytes)
            val response = socket.getInputStream().readBytes()
            val separator = "\r\n\r\n".toByteArray()
            val at = (0..response.size - separator.size).first { index -> separator.indices.all { response[index + it] == separator[it] } }
            val code = response.copyOfRange(0, at).toString(Charsets.US_ASCII).lineSequence().first().split(' ')[1].toInt()
            code to response.copyOfRange(at + 4, response.size)
        }
    }

    private fun compactFragment(bytes: ByteArray): ByteArray {
        fun children(parent: ByteArray): List<ByteArray> {
            val result = mutableListOf<ByteArray>()
            var at = 8
            while (at < parent.size) {
                val size = ByteBuffer.wrap(parent, at, 4).int
                result += parent.copyOfRange(at, at + size)
                at += size
            }
            return result
        }
        fun type(box: ByteArray) = box.copyOfRange(4, 8).toString(Charsets.US_ASCII)
        fun box(type: String, payload: ByteArray) = ByteBuffer.allocate(payload.size + 8).putInt(payload.size + 8)
            .put(type.toByteArray(Charsets.US_ASCII)).put(payload).array()
        fun full(type: String, flags: Int, payload: ByteArray) = box(type, ByteBuffer.allocate(payload.size + 4).putInt(flags).put(payload).array())
        val moofSize = ByteBuffer.wrap(bytes, 0, 4).int
        val parts = children(bytes.copyOfRange(0, moofSize))
        val mfhd = parts.single { type(it) == "mfhd" }
        val traf = children(parts.single { type(it) == "traf" })
        val oldHeader = traf.single { type(it) == "tfhd" }
        val tfdt = traf.single { type(it) == "tfdt" }
        val oldRun = ByteBuffer.wrap(traf.single { type(it) == "trun" })
        val count = oldRun.getInt(12)
        oldRun.position(20)
        val entries = ByteBuffer.allocate(count * 8)
        repeat(count) {
            assertEquals(3600, oldRun.int)
            val size = oldRun.int
            val flags = oldRun.int
            assertEquals(0, oldRun.int)
            entries.putInt(size).putInt(flags)
        }
        val tfhd = full("tfhd", 0x02000A, ByteBuffer.allocate(12).putInt(ByteBuffer.wrap(oldHeader).getInt(12)).putInt(1).putInt(3600).array())
        fun moof(offset: Int): ByteArray {
            val trun = full("trun", 0x000601, ByteBuffer.allocate(8 + entries.capacity()).putInt(count).putInt(offset).put(entries.array()).array())
            return box("moof", mfhd + box("traf", tfhd + tfdt + trun))
        }
        val provisional = moof(0)
        val styp = box("styp", "msdh".toByteArray() + ByteArray(4) + "msdhmsix".toByteArray())
        return styp + moof(provisional.size + 8) + bytes.copyOfRange(moofSize, bytes.size)
    }

    @Test fun castFloorRejectsMisadvertised720BeforeMediaComposition() = runBlocking {
        val original = network(4)
        val network = Network(original.files.mapValues { (uri, bytes) ->
            if (uri.endsWith("master.m3u8")) bytes.toString(Charsets.UTF_8)
                .replace(Regex("RESOLUTION=\\d+x\\d+"), "RESOLUTION=1280x720").toByteArray() else bytes
        })
        val capture = F1HlsFeedCapture(network.factory)
        try {
            capture.prepareVod(feeds(4), 0, "channel-0", preferredHeight = 720, minimumHeight = 720)
            fail("Actual 540p pictures must not pass a 720p manifest declaration")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("actual HEVC pictures"))
        } finally { capture.reset() }
        assertTrue(network.requested.none { it.endsWith(".m4s") })
    }

    private fun feeds(count: Int) = (0 until count).map { F1DashFeedCapture.Feed("channel-$it", "https://media.test/f$it/master.m3u8") }

    private fun network(count: Int, decodeOffsetTicks: Long = 0, samplesPerFragment: Int = 25, annexBFile: File? = null,
                        forceSyncFlags: Boolean = false, alternateAnnexBFile: File? = null,
                        repeatIndependentGroups: Int = 1): Network {
        val dir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue("Independent HEVC source fixtures are not configured", dir != null)
        val files = mutableMapOf<String, ByteArray>()
        for (i in 0 until count) {
            val input = if (i % 2 == 1 && alternateAnnexBFile != null) alternateAnnexBFile
                else annexBFile ?: File(dir!!, if (i % 2 == 0) "feed_a.hevc" else "feed_b.hevc")
            val nals = HevcBitstream.splitAnnexB(input.readBytes())
            val init = HevcClearCmafInitSegmentWriter.writeSource(i + 1L, 90_000,
                nals.first { it.type == 32 }.bytes, nals.first { it.type == 33 }.bytes, nals.first { it.type == 34 }.bytes)
            val pictures = mutableListOf<MutableList<ByteArray>>()
            nals.filter { it.type in 0..31 }.forEach { nal ->
                if ((nal.bytes[2].toInt() and 0x80) != 0) pictures += mutableListOf<ByteArray>()
                pictures.last() += nal.bytes
            }
            val samples = pictures.map { picture ->
                val bytes = ByteArrayOutputStream()
                picture.forEach { nal -> bytes.write(ByteBuffer.allocate(4).putInt(nal.size).array()); bytes.write(nal) }
                HevcClearCmafFragmentWriter.Sample(bytes.toByteArray(), 3600, 0,
                    if (forceSyncFlags || HevcBitstream.parseNalHeader(picture.first()).type in 16..23) 0x02000000L else 0x01010000L)
            }
            val sourceSps = HevcParameterSets.parseSps(nals.first { it.type == 33 }.bytes)
            files["https://media.test/f$i/master.m3u8"] = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"hvc1.1.6.L93.B0\",RESOLUTION=${sourceSps.displayWidth}x${sourceSps.displayHeight}\nvideo.m3u8\n".toByteArray()
            val originalChunks = samples.chunked(samplesPerFragment)
            // Repeat a complete synthetic independently decodable group, never
            // invent random access or mark a dependent picture as sync.
            val chunks = if (repeatIndependentGroups == 1) originalChunks else {
                require(repeatIndependentGroups in 2..4 && originalChunks.size == 1 &&
                    samples.size == samplesPerFragment && !forceSyncFlags &&
                    HevcBitstream.parseNalHeader(pictures.first().first()).type in 16..23)
                List(repeatIndependentGroups) { originalChunks.single() }
            }
            files["https://media.test/f$i/video.m3u8"] = ("#EXTM3U\n#EXT-X-TARGETDURATION:${kotlin.math.ceil(samplesPerFragment * 0.04).toInt()}\n#EXT-X-MAP:URI=\"init.mp4\"\n" +
                chunks.mapIndexed { index, chunk -> "#EXTINF:${chunk.size * 0.04},\ns$index.m4s\n" }.joinToString("") + "#EXT-X-ENDLIST\n").toByteArray()
            files["https://media.test/f$i/init.mp4"] = init
            chunks.forEachIndexed { index, chunk ->
                files["https://media.test/f$i/s$index.m4s"] = HevcClearCmafFragmentWriter.write(i + 1L,
                    index + 1L, decodeOffsetTicks + index * samplesPerFragment * 3600L, chunk, false, false)
            }
        }
        return Network(files)
    }

    @Test fun speculativelyWarmedMetadataUsesOnlyExistingClearOfferAndNeverFetchesMedia() = runBlocking {
        val net = Network(network(2).files, mapOf("Cache-Control" to listOf("max-age=30")))
        val cache = FiniteArchiveMetadataReuse()
        val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val feed = feeds(2).first()
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,speculativeMetadata=true)
        try {
            val progress = F1HlsFeedCapture.WarmProgress()
            assertFalse(progress.published)
            assertTrue(capture.warmMetadata(feed,100,540,progress=progress){true})
            assertTrue(progress.offerMatched)
            assertTrue(progress.published)
            assertTrue(net.requested.any { it.endsWith("init.mp4") })
            assertFalse(net.requested.any { it.endsWith(".m4s") })
            assertNotNull(scope.initialization(FiniteArchiveMetadataReuse.InitKey(
                "https://media.test/f0/init.mp4",0,androidx.media3.common.C.LENGTH_UNSET.toLong())))
            assertEquals(1L,cache.lookupTotals().getValue("WARMED_INIT_USED"))
        } finally { capture.reset(); cache.clear() }
    }

    @Test fun directReplayUsesOnlyACorroboratedProgramClockForWarmVideo() = runBlocking<Unit> {
        checkPickerMedia(false,direct=true)
    }

    @Test fun pickerWarmsOnlyTheMatchingProgrammedFragmentAndHandsItOverOnce() = runBlocking<Unit> {
        checkPickerMedia(false)
    }

    @Test fun freshFragmentCanBeReusedAfterMetadataRequiresRevalidation() = runBlocking<Unit> {
        checkPickerMedia(true)
    }

    @Test fun pickerUsesScopedFiniteSnapshotWithoutExplicitLifetime() = runBlocking<Unit> {
        checkPickerMedia(false,true)
    }

    @Test fun pickerEditsCoalesceAndPromotionWakesTheWaitingLane() = runBlocking<Unit> {
        val progress = F1HlsFeedCapture.WarmProgress()
        progress.selectionChanged()
        progress.selectionChanged()
        assertTrue(progress.awaitSelectionChange())
        progress.promoted()
        assertFalse(progress.awaitSelectionChange())
        progress.selectionChanged()
        assertFalse(progress.awaitSelectionChange())
    }

    @Test fun secondChoiceAfterPrimaryCompletionWakesPickerUntilApply() = runBlocking<Unit> {
        val progress = F1HlsFeedCapture.WarmProgress()
        progress.published(true)
        val primary = kotlinx.coroutines.Job().also { it.complete() }
        progress.awaitMetadata(primary)
        assertTrue(progress.published)
        val waiter = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { progress.awaitSelectionChange() }
        progress.selectionChanged()
        assertTrue(waiter.await())
        val after = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { progress.awaitSelectionChange() }
        progress.promoted()
        assertFalse(after.await())
    }

    @Test fun sevenSelectedOnboardsUsesOneReceiptAndKeepsEachMediaIdentitySeparate() = runBlocking<Unit> {
        val dir=System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixtures are not configured",dir!=null)
        val files=network(7,samplesPerFragment=50,annexBFile=File(dir!!,"source_vod_tiled_2x2.hevc"),
            repeatIndependentGroups=2).files.toMutableMap()
        val roots=List(7){"https://media.test/f$it/"}
        for (root in roots) files[root+"video.m3u8"]=files.getValue(root+"video.m3u8").decodeToString()
            .replace("#EXT-X-MAP:","#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXT-X-MAP:").encodeToByteArray()
        val net=Network(files,mapOf("Cache-Control" to listOf("max-age=30")))
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true)
        val scope=cache.scope("ua","auth","entitlement")
        val (warm,receipt)=scope.withWarmReceipt()
        val network=Any()
        try {
            val pdt=java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()*1000L
            val upcoming=F1HlsFeedCapture.PickerMediaWindow(2000L,pdt+2000000L,2000000L)
            for (feed in feeds(7)) {
                val capture=F1HlsFeedCapture(net.factory,finiteReuse=warm,speculativeMetadata=true,metadataScope={network})
                try { assertTrue(capture.warmMetadata(feed,100,128,upcoming){true}) }
                finally { capture.reset() }
            }
            assertEquals(roots.map { it+"s1.m4s" },net.requested.filter { it.endsWith(".m4s") })
            val foreground=scope.expectingReceipt(receipt)
            for (root in roots.reversed()) {
                val digest=ClearCompositionCertificates.digest(files.getValue(root+"init.mp4"))
                val key=FiniteArchiveMetadataReuse.FragmentKey(root+"s1.m4s",0,C.LENGTH_UNSET.toLong(),digest,2000000L,2000000L,0)
                assertNull(scope.fragment(key,networkScope=network))
                assertArrayEquals(files.getValue(root+"s1.m4s"),foreground.fragment(key,networkScope=network))
                assertNull(foreground.fragment(key,networkScope=network))
            }
            assertEquals(7,receipt.consumedFragments())
        } finally { cache.clear() }
    }

    @Test fun build26RechecksWindowBeforeFirstPickerVideoRead() = runBlocking<Unit> {
        checkPickerMedia(onlyMedia=false,advance=true)
    }

    @Test fun parallelCameraCanBeConsumedByASeparateCutInTheSameReplayOnly() = runBlocking<Unit> {
        checkPickerMedia(onlyMedia=false,snapshot=true,shared=true)
    }

    private suspend fun checkPickerMedia(onlyMedia: Boolean,snapshot:Boolean=false,advance:Boolean=false,
                                         direct:Boolean=false,shared:Boolean=false) {
        val tileDir = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")?.let(::File)
        assumeTrue("Tiled VOD fixtures are not configured", tileDir != null)
        val files = network(1,samplesPerFragment=50,annexBFile=File(tileDir!!,"source_vod_tiled_2x2.hevc"),
            repeatIndependentGroups=2).files.toMutableMap()
        val root = "https://media.test/f0/"
        files[root+"video.m3u8"] = files.getValue(root+"video.m3u8").decodeToString()
            .replace("#EXT-X-MAP:","#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXT-X-MAP:").encodeToByteArray()
        val net = Network(files,if(snapshot)emptyMap() else mapOf("Cache-Control" to listOf("max-age=30")))
        net.onlyCacheMedia = onlyMedia
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=snapshot)
        val scope = cache.scope("ua","auth","entitlement")
        val (speculative,receipt) = scope.withWarmReceipt()
        val network = Any()
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=speculative,speculativeMetadata=true,metadataScope={network})
        try {
            val pdt = java.time.Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()*1_000L
            val expected = F1HlsFeedCapture.PickerMediaWindow(2_000L,pdt+2_000_000L,2_000_000L)
            val upcoming = if (!direct) expected else {
                val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
                val media = parser.parse(Uri.parse(root+"video.m3u8"),files.getValue(root+"video.m3u8").inputStream())
                    as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
                val policy = app.grandvisor.PickerWarmSelectionPolicy
                assertNull(policy.directWindow(media,null,1500,1f))
                assertNull(policy.directWindow(media,pdt/1000+1,1500,1f))
                assertNull(policy.directWindow(media,pdt/1000,1500,2f))
                assertEquals(expected,policy.directWindow(media,pdt/1000,1200,1.5f))
                assertEquals(0L,policy.directWindow(media,pdt/1000,1200,1f)?.positionMs)
                assertNull(policy.directWindow(media,pdt/1000,4000,1f))
                requireNotNull(policy.directWindow(media,pdt/1000,1500,1f)).also { assertEquals(expected,it) }
            }
            if (shared) {
                val digest = ClearCompositionCertificates.digest(files.getValue(root+"init.mp4"))
                val key = FiniteArchiveMetadataReuse.FragmentKey(root+"s1.m4s",0,C.LENGTH_UNSET.toLong(),digest,
                    2_000_000L,2_000_000L,0)
                val cap = 16L*1024*1024
                assertNull(scope.fragment(key,cap,network))
                val camera = feeds(1).first()
                val reads=app.grandvisor.MediaOriginRecovery.programmeReads
                val checked=java.util.concurrent.atomic.AtomicBoolean()
                val progress=F1HlsFeedCapture.WarmProgress().apply {
                    spareVideoRead={ checked.set(true); reads.get()==1 }
                }
                reads.incrementAndGet()
                try {
                    assertTrue(capture.warmMetadata(camera,100,128,upcoming,progress,sharedCamera=true) { true })
                    assertTrue(checked.get())
                } finally { app.grandvisor.MediaOriginRecovery.releaseRead(reads) }
                assertEquals(listOf(root+"s1.m4s"),net.requested.filter { it.endsWith(".m4s") })
                receipt.retireReads()
                val next = scope.expectingReceipt(scope.withWarmReceipt().second)
                assertNull(next.fragment(key,cap,Any()))
                assertNull(next.fragment(key.copy(initDigest="other"),cap,network))
                assertArrayEquals(files.getValue(root+"s1.m4s"),next.fragment(key,cap,network))
                assertNull(cache.scope("ua","other","entitlement").fragment(key,cap,network))
                return
            }
            if (advance) {
                val first=F1HlsFeedCapture.PickerMediaWindow(0,pdt,2_000_000L)
                assertTrue(capture.warmMetadata(feeds(1).first(),100,128,first,refreshWindow={
                    assertEquals(first,it)
                    assertTrue(net.requested.none { uri -> uri.endsWith(".m4s") })
                    upcoming
                }) { true })
            } else assertTrue(capture.warmMetadata(feeds(1).first(),100,128,upcoming) { true })
            assertEquals(listOf(root+"s1.m4s"),net.requested.filter { it.endsWith(".m4s") })
            assertTrue(receipt.hasPreparedFragment)
            val digest = ClearCompositionCertificates.digest(files.getValue(root+"init.mp4"))
            val key = FiniteArchiveMetadataReuse.FragmentKey(root+"s1.m4s",0,C.LENGTH_UNSET.toLong(),digest,
                2_000_000L,2_000_000L,0)
            val foreground = scope.expectingReceipt(receipt)
            assertNull(scope.fragment(key,networkScope=network))
            assertNull(foreground.fragment(key,networkScope=Any()))
            val transfer=checkNotNull(foreground.fragmentHit(key,4L*1024*1024,network))
            assertArrayEquals(files.getValue(root+"s1.m4s"),transfer.bytes)
            assertEquals(receipt.id,transfer.pickerId)
            assertEquals(receipt.epoch,transfer.cacheEpoch)
            assertEquals(1,receipt.consumedFragments())
            assertNull(foreground.fragment(key,networkScope=network))
        } finally { capture.reset(); cache.clear() }
    }

    @Test fun build29CameraUsesThePickersActiveCmafBodyWithOneNetworkOpen() = runBlocking<Unit> {
        val net = Network(archiveSwitchInputs(groupCount=3))
        val owner = FiniteArchiveMetadataReuse(replaySnapshots=true)
        val scope = owner.scope("ua","auth","ticket")
        val (picker,receipt) = scope.withWarmReceipt()
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope.expectingReceipt(receipt),metadataScope={"wifi"})
        val warmer = F1HlsFeedCapture(net.factory,finiteReuse=picker,speculativeMetadata=true,metadataScope={"wifi"})
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val device = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        device.setIsLowRamDevice(false)
        device.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        try {
            capture.prepareVod(feeds(3),0,"channel-0",commentary="en").use { session ->
                session.configureNativeBudget(context)
                val programme = java.time.Instant.parse("2026-01-01T00:00:02Z").epochSecond * 1_000_000L
                val upcoming = F1HlsFeedCapture.PickerMediaWindow(2_000L,programme,2_000_000L)
                val uri = "https://media.test/f2/s1.m4s"
                val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                net.beforeOpen = { spec ->
                    if (spec.uri.toString()==uri && opened.complete(Unit))
                        check(release.await(2,java.util.concurrent.TimeUnit.SECONDS))
                }
                val warm = async(kotlinx.coroutines.Dispatchers.IO) {
                    warmer.warmMetadata(feeds(3).last(),100,128,upcoming) { true }
                }
                try {
                    kotlinx.coroutines.withTimeout(3_000) { opened.await() }
                    val next = async(kotlinx.coroutines.Dispatchers.IO) {
                        session.prepareHandoffAt(2_000L,cameraChange=true,cameraClock=ArchiveStartupClock(
                            0,1f,true,true,programmeBufferMs=20_000L))
                    }
                    kotlinx.coroutines.withTimeout(3_000) {
                        while (receipt.media?.waiting != true && !next.isCompleted && !warm.isCompleted)
                            kotlinx.coroutines.delay(2)
                    }
                    assertTrue(receipt.media?.waiting == true)
                    release.countDown()
                    next.await()
                    assertTrue(warm.await())
                    assertTrue(session.segment(1).isNotEmpty())
                    assertEquals(1,net.requested.count { it==uri })
                    assertEquals(1,receipt.consumedFragments())
                    assertEquals(0,receipt.residentFragments("wifi"))
                } finally { release.countDown() }
            }
        } finally { warmer.reset(); capture.reset(); owner.clear() }
    }

    @Test fun completedFourCameraReadsLeaveOnlyTheFifthSegmentToDownload() = runBlocking<Unit> {
        val files = archiveSwitchInputs(groupCount=3)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val device = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        device.setIsLowRamDevice(false)
        device.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        for (denied in listOf(false,true)) {
            val net = Network(files, if (denied) mapOf("Cache-Control" to listOf("no-store")) else emptyMap())
            val cache = FiniteArchiveMetadataReuse(replaySnapshots=true)
            val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
            val network = Any()
            try {
                for (count in 4..5) {
                    val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={ network })
                    try {
                        capture.prepareVod(feeds(count),0,"channel-0",commentary="en").use { session ->
                            session.configureNativeBudget(context)
                            assertTrue(session.adaptiveVideoEligible)
                            val before = net.requested.size
                            session.prepareHandoffAt(2_000L,cameraChange=true)
                            assertTrue(session.segment(1).isNotEmpty())
                            val reads = net.requested.drop(before).filter { it.endsWith("/s1.m4s") }
                            if (count == 5 && !denied)
                                assertEquals(listOf("https://media.test/f4/s1.m4s"),reads)
                            else assertEquals(count,reads.size)
                        }
                    } finally { capture.reset() }
                }
            } finally { cache.clear() }
        }
    }

    @Test fun retainedCameraInputsAreAvailableBeforeTheOnlyNetworkReadReturns() = runBlocking<Unit> {
        val files = archiveSwitchInputs(groupCount=3)
        val net = Network(files)
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true)
        val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val network = Any()
        val trace = app.grandvisor.SelectionPresentationTrace(43,1,System.nanoTime(),
            setOf("channel-0","channel-1","channel-2"),null)
        val primary = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={network})
        val addition = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={network},actionTrace=trace)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val device = org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.ActivityManager::class.java)!!)
        device.setIsLowRamDevice(false)
        device.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        try {
            primary.prepareVod(feeds(2),0,"channel-0",commentary="en").use { source ->
                source.configureNativeBudget(context)
                source.prepareHandoffAt(2_000L)
            }
            addition.prepareVod(feeds(3),0,"channel-0",commentary="en").use { session ->
                session.configureNativeBudget(context)
                val incoming = "https://media.test/f2/s1.m4s"
                val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
                val release = java.util.concurrent.CountDownLatch(1)
                net.beforeOpen = { spec ->
                    if (spec.uri.toString() == incoming && opened.complete(Unit))
                        check(release.await(6,java.util.concurrent.TimeUnit.SECONDS))
                }
                val start = net.requested.size
                val handoff = async(kotlinx.coroutines.Dispatchers.IO) {
                    session.prepareHandoffAt(2_000L,cameraChange=true,cameraClock=ArchiveStartupClock(
                        0,1f,true,true,programmeBufferMs=3_500L,incumbentLabels=setOf("channel-0","channel-1")))
                }
                try {
                    fun residentLanes(): Set<Int> {
                        val reads = trace.report("IN_PROGRESS").getJSONObject("switchTiming").getJSONArray("reads")
                        return (0 until reads.length()).mapNotNull {
                            val read = reads.getJSONObject(it)
                            read.optInt("lane").takeIf { read.optString("source") == "CACHE" && read.optInt("group") == 1 }
                        }.toSet()
                    }
                    kotlinx.coroutines.withTimeout(3_000L) {
                        opened.await()
                        while (residentLanes() != setOf(0,1)) kotlinx.coroutines.delay(5L)
                    }
                    assertFalse(handoff.isCompleted)
                    release.countDown()
                    handoff.await()
                    assertTrue(session.segment(1).isNotEmpty())
                    assertEquals(listOf(incoming),net.requested.drop(start).filter { it.endsWith("/s1.m4s") })
                } finally { release.countDown() }
            }
        } finally { addition.reset(); primary.reset(); cache.clear() }
    }

    @Test fun fifthFeedNeedsOnlyOneNewSegmentWhileFourMatchingReadsAreActive() = runBlocking<Unit> {
        val files = archiveSwitchInputs(groupCount=3)
        val net = Network(files)
        val cache = FiniteArchiveMetadataReuse()
        val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val network = Any()
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={network})
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.ActivityManager::class.java)!!
        val device = org.robolectric.Shadows.shadowOf(manager)
        device.setIsLowRamDevice(false)
        device.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 4L * 1024 * 1024 * 1024
            threshold = 256L * 1024 * 1024
        })
        try {
            capture.prepareVod(feeds(5),0,"channel-0",commentary="en").use { session ->
                session.configureNativeBudget(context)
                assertTrue(session.adaptiveVideoEligible)
                val flights = scope.activeTransfers()!!
                val programme = java.time.Instant.parse("2026-01-01T00:00:02Z").epochSecond * 1_000_000L
                val active = (0..3).associate { index ->
                    val root = "https://media.test/f$index/"
                    val init = ClearCompositionCertificates.digest(files.getValue(root+"init.mp4"))
                    val media = FiniteArchiveMetadataReuse.FragmentKey(root+"s1.m4s",0,
                        C.LENGTH_UNSET.toLong(),init,2_000_000L,2_000_000L,0)
                    val key = ArchiveFragmentFlights.Key(media,network,"channel-$index",programme)
                    checkNotNull(flights.publish(key)) to files.getValue(root+"s1.m4s")
                }.toMutableMap()
                val next = async(kotlinx.coroutines.Dispatchers.IO) {
                    session.prepareHandoffAt(2_000L,cameraChange=true)
                }
                try {
                    kotlinx.coroutines.withTimeout(4000) {
                        while (active.isNotEmpty() && !next.isCompleted) {
                            for ((source,bytes) in active.toMap()) {
                                if (synchronized(flights) { source.waiting.isNotEmpty() }) {
                                    source.finish(bytes,ArchiveResponseFreshness.Outcome.MISSING_LIFETIME,network)
                                    active.remove(source)
                                }
                            }
                            kotlinx.coroutines.delay(2)
                        }
                    }
                    next.await()
                    assertTrue(session.segment(1).isNotEmpty())
                    assertEquals(listOf("https://media.test/f4/s1.m4s"),
                        net.requested.filter { it.endsWith("/s1.m4s") })
                    assertTrue(active.isEmpty())
                } finally { active.keys.forEach { it.close() } }
            }
        } finally { capture.reset(); cache.clear() }
    }

    @Test fun applyJoinsOnlyTheActiveMasterReadWithoutCachingAnUnfreshResponse() = runBlocking<Unit> {
        checkMasterTransfer(false)
    }

    @Test fun deniedMasterSharingFallsBackToForegroundValidation() = runBlocking<Unit> {
        checkMasterTransfer(true)
    }

    private suspend fun checkMasterTransfer(noStore: Boolean) = kotlinx.coroutines.coroutineScope {
        val headers = if (noStore) mapOf("Cache-Control" to listOf("no-store")) else emptyMap()
        val net = Network(network(2).files, headers)
        val cache = FiniteArchiveMetadataReuse()
        val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val networkScope = Any()
        val (warmScope, receipt) = scope.withWarmReceipt()
        val warmer = F1HlsFeedCapture(net.factory,finiteReuse=warmScope,speculativeMetadata=true,metadataScope={networkScope})
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope.expectingReceipt(receipt),metadataScope={networkScope})
        val selected = feeds(2).last()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        net.beforeOpen = { spec ->
            if (spec.uri.toString() == selected.manifestUrl && first.compareAndSet(true,false)) {
                started.complete(Unit)
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!receipt.masterRead.waiting && System.nanoTime() < deadline) Thread.sleep(2)
                assertTrue("Apply never subscribed to the picker request",receipt.masterRead.waiting)
            }
        }
        try {
            val preparation = async(kotlinx.coroutines.Dispatchers.IO) {
                warmer.warmMetadata(selected,100,540){ true }
            }
            kotlinx.coroutines.withTimeout(3000) { started.await() }
            assertFalse(receipt.masterRead.promote("https://other.test"))
            assertTrue(receipt.masterRead.promote(selected.manifestUrl))
            assertFalse(receipt.masterRead.promote(selected.manifestUrl))
            capture.prepareVod(feeds(2),100,"channel-0").use { session ->
                assertTrue(session.segment(0).isNotEmpty())
            }
            assertFalse(preparation.await())
            assertEquals(if (noStore) 2 else 1,net.requested.count { it == selected.manifestUrl })
            assertEquals(1,net.requested.count { it == "https://media.test/f1/video.m3u8" })
            assertEquals(0, receipt.consumedPlaylists())
            assertNull(receipt.masterRead.join(Uri.parse(selected.manifestUrl),networkScope,1))
        } finally { capture.reset(); warmer.reset(); cache.clear() }
    }

    @Test fun promotedInitFinishingBeforeWorkerRemainsSingleUseWithExactRangeAndNetwork() {
        val read=PickerMasterRead()
        val uri=Uri.parse("https://media.test/f1/init.mp4")
        val range=10L to 20L
        assertTrue(read.begin(uri,"wifi",range))
        assertTrue(read.promoteActive())
        read.finish(CmafHttpReader.Response(uri,ByteArray(20),0L,0L,null,0L,
            ArchiveResponseFreshness.Outcome.MISSING_LIFETIME),"wifi")
        assertNull(read.join(uri,"cell",1,range))
        assertNull(read.join(uri,"wifi",1,0L to 20L))
        assertEquals(20,read.join(uri,"wifi",1,range)?.bytes?.size)
        assertNull(read.join(uri,"wifi",1,range))
    }

    @Test fun applyAdoptsSlowVariantAndInitRequestsWithFreshnessChecks() = runBlocking {
        for(resource in listOf("video.m3u8","init.mp4")) for(noStore in listOf(false,true))
            checkStageTransfer(resource,noStore)
    }

    @Test fun build23JoiningVariantOrInitAlsoTransfersParsedParentsOnce() = runBlocking<Unit> {
        for (resource in listOf("video.m3u8", "init.mp4")) {
            checkStageTransfer(resource, false, replaySnapshots = true)
            checkStageTransfer(resource, true, replaySnapshots = true)
        }
    }

    @Test fun stagedParentNeedsExactPromotionAndCannotOutliveItsOrigin() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true, nowMs = { now })
        val scope = cache.scope("ua","auth","entitlement")
        val uri = Uri.parse("https://fixture.test/master.m3u8")
        val raw = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=10000\nv.m3u8\n".toByteArray()
        val parsed = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(uri,raw.inputStream())
        val key = FiniteArchiveMetadataReuse.PlaylistKey(uri.toString(),null)
        fun staged(): FiniteArchiveMetadataReuse.WarmReceipt {
            val (_, receipt) = scope.withWarmReceipt()
            receipt.stageParent(key, parsed, 200L, "wifi")
            assertNull(receipt.takeParent(key,"wifi"))
            assertTrue(receipt.variantRead.begin(Uri.parse("https://fixture.test/v.m3u8"),"wifi"))
            assertTrue(receipt.promoteActive())
            return receipt
        }
        val selected = staged()
        assertNull(selected.takeParent(key.copy(uri="other"),"wifi"))
        assertNull(selected.takeParent(key,"mobile"))
        val hit = checkNotNull(selected.takeParent(key,"wifi"))
        assertSame(parsed,hit.value)
        assertNull(hit.raw)
        assertEquals(200L,hit.expiresAtMs)
        assertNull(selected.takeParent(key,"wifi"))
        assertNull(scope.playlistHit(key))
        val cancelled = staged()
        cancelled.retireReads()
        assertNull(cancelled.takeParent(key,"wifi"))
        val expired = staged()
        now = 200
        assertNull(expired.takeParent(key,"wifi"))
        now = 100
        val stale = staged()
        cache.scope("ua","new account","entitlement")
        assertNull(stale.takeParent(key,"wifi"))
        cache.clear()
    }

    @Test fun build22ApplyDuringSlowInitRetainsTheOriginalRead() = runBlocking<Unit> {
        // Group 206, lane 4 took 2247 ms for initialization. Adopt it
        // 600 ms into the read and allow the normal foreground consumer
        // to subscribe while the original server response is pending.
        checkStageTransfer("init.mp4",false,responseMs=2247,applyMs=600)
    }

    private suspend fun checkStageTransfer(resource:String, noStore: Boolean,
        responseMs:Long=260, applyMs:Long=0, replaySnapshots:Boolean=false) = kotlinx.coroutines.coroutineScope {
        val headers = if (noStore) mapOf("Cache-Control" to listOf("no-store")) else emptyMap()
        val net = Network(network(2).files, headers)
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = replaySnapshots)
        val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val networkScope = Any()
        val (warmScope, receipt) = scope.withWarmReceipt()
        val warmer = F1HlsFeedCapture(net.factory,finiteReuse=warmScope,speculativeMetadata=true,metadataScope={networkScope})
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=scope.expectingReceipt(receipt),metadataScope={networkScope})
        val selected = feeds(2).last()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val url="https://media.test/f1/$resource"
        val stage=if(resource=="init.mp4")receipt.initRead else receipt.variantRead
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        net.beforeOpen = { spec ->
            if (spec.uri.toString() == url && first.compareAndSet(true,false)) {
                started.complete(Unit)
                Thread.sleep(responseMs) // outlast the previous foreground cancellation budget
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!stage.waiting && System.nanoTime() < deadline) Thread.sleep(2)
                assertTrue("Apply never subscribed to the picker request",stage.waiting)
            }
        }
        try {
            val preparation = async(kotlinx.coroutines.Dispatchers.IO) {
                warmer.warmMetadata(selected,100,540){ true }
            }
            kotlinx.coroutines.withTimeout(3000) { started.await() }
            kotlinx.coroutines.delay(applyMs)
            assertTrue(receipt.promoteActive())
            capture.prepareVod(feeds(2),100,"channel-0").use { session ->
                assertTrue(session.segment(0).isNotEmpty())
            }
            preparation.await()
            assertEquals(if(noStore)2 else 1,net.requested.count { it == url })
            assertEquals(if(noStore)0 else 1,receipt.joinedReads())
            if (replaySnapshots) {
                val expected = if (noStore) 2 else 1
                assertEquals(expected, net.requested.count { it == selected.manifestUrl })
                assertEquals(expected, net.requested.count { it == "https://media.test/f1/video.m3u8" })
                assertEquals(if (noStore) 0 else if (resource == "init.mp4") 2 else 1, receipt.consumedPlaylists())
            }
        } finally { capture.reset(); warmer.reset(); cache.clear() }
    }

    @Test fun warmedMetadataIsConsumedByActualVodPreparation() = runBlocking {
        val expiry = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(90)
            .format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        val net = Network(network(2).files, mapOf("Expires" to listOf(expiry)))
        val cache=FiniteArchiveMetadataReuse()
        val scope=cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val networkScope=Any()
        val (warmScope, receipt) = scope.withWarmReceipt()
        val warmer=F1HlsFeedCapture(net.factory,finiteReuse=warmScope,speculativeMetadata=true,metadataScope={networkScope})
        val capture=F1HlsFeedCapture(net.factory,finiteReuse=scope.expectingReceipt(receipt),metadataScope={networkScope})
        var session:HevcArchiveVodSession?=null
        try {
            assertTrue(warmer.warmMetadata(feeds(2).first(),100,540){true})
            assertEquals(0, receipt.consumedPlaylists())
            val before=net.requested.groupingBy { it }.eachCount()
            val acquired=capture.prepareVod(feeds(2),100,"channel-0")
            session=acquired
            assertEquals(2,acquired.sourceLabels.size)
            assertTrue(acquired.segment(0).isNotEmpty())
            val after=net.requested.groupingBy { it }.eachCount()
            for (name in listOf("master.m3u8","video.m3u8","init.mp4")) {
                val uri="https://media.test/f0/$name"
                assertEquals("Unexpected warm source request: $name",before[uri],after[uri])
            }
            assertTrue(cache.lookupTotals().getValue("WARMED_PLAYLIST_USED")>0)
            assertTrue(receipt.consumedPlaylists()>0)
            assertTrue(cache.lookupTotals().getValue("WARMED_INIT_USED")>0)
            assertTrue(receipt.consumedInitializations()>0)
        } finally { session?.close(); capture.reset(); warmer.reset(); cache.clear() }
    }

    @Test fun selectedPlaylistRequiresItsLiveExactParentAndKeepsItsDeadline() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
        val scope = cache.scope("ua","token","entitlement")
        val (warm,receipt) = scope.withWarmReceipt()
        val masterUri = android.net.Uri.parse("https://fixture.test/master.m3u8")
        val variantUri = android.net.Uri.parse("https://fixture.test/variant.m3u8")
        val rawMaster = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=10000\nvariant.m3u8\n".toByteArray()
        val rawMedia = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\ns0.m4s\n#EXT-X-ENDLIST\n".toByteArray()
        val parser = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser()
        val parent = parser.parse(masterUri,rawMaster.inputStream()) as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        val other = parser.parse(masterUri,rawMaster.inputStream()) as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
        val variant = androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser(parent,null)
            .parse(variantUri,rawMedia.inputStream())
        val masterKey = FiniteArchiveMetadataReuse.PlaylistKey(masterUri.toString(),null)
        val variantKey = FiniteArchiveMetadataReuse.PlaylistKey(variantUri.toString(),parent)
        assertFalse(warm.publishSelectedPlaylist(variantKey,variant,300L,null,"wifi"))
        assertTrue(warm.publishSelectedPlaylist(masterKey,parent,200L,null,"wifi"))
        assertFalse(warm.publishSelectedPlaylist(variantKey.copy(master=other),variant,300L,null,"wifi"))
        assertFalse(warm.publishSelectedPlaylist(variantKey,variant,300L,null,"mobile"))
        assertFalse(warm.publishSelectedPlaylist(variantKey.copy(uri="https://fixture.test/other"),variant,300L,null,"wifi"))
        assertTrue(warm.publishSelectedPlaylist(variantKey,variant,300L,null,"wifi"))
        assertEquals(200L,scope.playlistHit(variantKey,networkScope="wifi",requireNetworkScope=true)?.expiresAtMs)
        assertFalse(warm.publishSelectedPlaylist(masterKey,parent,400L,null,"wifi"))
        now = 200L
        assertNull(scope.playlistHit(variantKey,networkScope="wifi",requireNetworkScope=true))
        receipt.retireReads()
        assertFalse(warm.publishSelectedPlaylist(masterKey,parent,400L,null,"wifi"))
        cache.clear()
    }

    @Test fun acceptedCameraSharesParsedPrerequisitesBeforeItsInitializationCompletes() = runBlocking<Unit> {
        for (lifetime in listOf(null, "max-age=30", "no-store")) {
            val headers = lifetime?.let { mapOf("Cache-Control" to listOf(it)) }.orEmpty()
            val net = Network(network(2).files,headers)
            val cache = FiniteArchiveMetadataReuse(replaySnapshots=true)
            val scope = cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
            val (warm,receipt) = scope.withWarmReceipt()
            val networkScope = Any()
            val warmer = F1HlsFeedCapture(net.factory,finiteReuse=warm,speculativeMetadata=true,
                metadataScope={networkScope},shareSelectedPrerequisites={true})
            val foreground = F1HlsFeedCapture(net.factory,finiteReuse=scope,metadataScope={networkScope})
            val selected = feeds(2).last()
            val variantUri = "https://media.test/f1/video.m3u8"
            val initUri = "https://media.test/f1/init.mp4"
            val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            net.beforeOpen = { spec ->
                if (spec.uri.toString() == initUri && entered.complete(Unit))
                    check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))
            }
            try {
                val preparation = async { warmer.warmMetadata(selected,100,540,sharedCamera=true) { true } }
                kotlinx.coroutines.withTimeout(5_000L) { entered.await() }
                val key = FiniteArchiveMetadataReuse.PlaylistKey(selected.manifestUrl,null)
                fun master(network: Any) = scope.playlistHit(key,networkScope=network,
                    requireNetworkScope=true,includeRaw=false)?.value
                assertNull(master(Any()))
                if (lifetime == "no-store") {
                    assertNull(master(networkScope))
                } else {
                    val parent = requireNotNull(master(networkScope)) as androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
                    assertNotNull(scope.playlistHit(FiniteArchiveMetadataReuse.PlaylistKey(variantUri,parent),
                        networkScope=networkScope,requireNetworkScope=true,includeRaw=false))
                }
                assertNull(scope.initializationHit(FiniteArchiveMetadataReuse.InitKey(initUri,0,C.LENGTH_UNSET.toLong()),
                    networkScope=networkScope,requireNetworkScope=true))
                release.countDown()
                preparation.await()
                assertTrue(net.requested.none { it.endsWith(".m4s") })
                foreground.prepareVod(feeds(2),100,"channel-0").use { session ->
                    assertTrue(session.segment(0).isNotEmpty())
                }
                val opens = if (lifetime == "no-store") 2 else 1
                assertEquals(lifetime,opens,net.requested.count { it == selected.manifestUrl })
                assertEquals(lifetime,opens,net.requested.count { it == variantUri })
            } finally {
                release.countDown()
                foreground.reset()
                warmer.reset()
                receipt.retireReads()
                cache.clear()
            }
        }
    }

    @Test fun warmedSourceRemainsUsableWithAdditionalSelectedCameras() = runBlocking {
        val net=Network(network(4).files,mapOf("Cache-Control" to listOf("max-age=30")))
        val cache=FiniteArchiveMetadataReuse()
        val scope=cache.scope("fixture-agent","fixture-auth","fixture-entitlement")
        val networkScope=Any()
        val (warmScope, receipt) = scope.withWarmReceipt()
        val warmer=F1HlsFeedCapture(net.factory,finiteReuse=warmScope,speculativeMetadata=true,metadataScope={networkScope})
        val capture=F1HlsFeedCapture(net.factory,finiteReuse=scope.expectingReceipt(receipt),metadataScope={networkScope})
        var session:HevcArchiveVodSession?=null
        try {
            assertTrue(warmer.warmMetadata(feeds(3).first(),100,540){true})
            assertEquals(0, receipt.consumedPlaylists())
            val before=net.requested.groupingBy { it }.eachCount()
            val acquired=capture.prepareVod(feeds(4).map { it.copy(preferredHeight=540) },100,"channel-0")
            session=acquired
            assertEquals(4,acquired.sourceLabels.size)
            assertTrue(acquired.segment(0).isNotEmpty())
            val after=net.requested.groupingBy { it }.eachCount()
            for (name in listOf("master.m3u8","video.m3u8","init.mp4")) {
                val uri="https://media.test/f0/$name"
                assertEquals("Unexpected warm source request: $name",before[uri],after[uri])
            }
            assertTrue(cache.lookupTotals().getValue("WARMED_PLAYLIST_USED")>0)
            assertTrue(receipt.consumedPlaylists()>0)
            assertTrue(cache.lookupTotals().getValue("WARMED_INIT_USED")>0)
            assertTrue(receipt.consumedInitializations()>0)
        } finally { session?.close(); capture.reset(); warmer.reset(); cache.clear() }
    }

    @Test fun warmRawPlaylistIsActuallyConsumedByPreparedProgrammeLoader() = runBlocking {
        val net = Network(network(2).files, mapOf("Cache-Control" to listOf("max-age=30")))
        val cache = FiniteArchiveMetadataReuse()
        val scope = cache.scope("fixture-agent", "fixture-auth", "fixture-entitlement")
        val networkScope = Any()
        val warmer = F1HlsFeedCapture(net.factory, finiteReuse = scope, speculativeMetadata = true,
            metadataScope = { networkScope })
        val capture = F1HlsFeedCapture(net.factory, finiteReuse = scope, metadataScope = { networkScope },
            programmeStoreFactory = { PreparedArchivePlaylistStore(currentScope = { networkScope }) })
        var session: HevcArchiveVodSession? = null
        try {
            assertTrue(warmer.warmMetadata(feeds(2).first(), 100, 540) { true })
            val acquired = capture.prepareVod(feeds(2), 100, "channel-0")
            session = acquired
            val master = "https://media.test/f0/master.m3u8"
            val before = net.requested.count { it == master }
            val loader = acquired.preparedProgrammeDataSourceFactory(net.factory).createDataSource()
            try {
                val length = loader.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse(master)))
                val result = ByteArray(length.toInt())
                var offset = 0
                while (offset < result.size) {
                    val count = loader.read(result, offset, result.size - offset)
                    assertTrue(count > 0)
                    offset += count
                }
                assertArrayEquals(net.files.getValue(master), result)
                assertEquals(before, net.requested.count { it == master })
            } finally { loader.close() }
        } finally { session?.close(); capture.reset(); warmer.reset(); cache.clear() }
    }

    @Test fun noStoreMetadataCannotReportASuccessfulWarmup() = runBlocking {
        val net = Network(network(2).files, mapOf("Cache-Control" to listOf("no-store")))
        val cache = FiniteArchiveMetadataReuse()
        val capture = F1HlsFeedCapture(net.factory,finiteReuse=cache.scope("ua","auth","entitlement"),
            speculativeMetadata=true)
        try {
            assertFalse(capture.warmMetadata(feeds(2).first(),100,540){true})
            assertEquals(0L,cache.lookupTotals().getValue("WARMED_PLAYLIST_STORED"))
            assertEquals(0L,cache.lookupTotals().getValue("WARMED_INIT_STORED"))
            assertFalse(net.requested.any { it.endsWith(".m4s") })
        } finally { capture.reset(); cache.clear() }
    }

    @Test fun obsoleteWarmupStopsBeforeTheNextRequest() = runBlocking {
        val net=Network(network(2).files,mapOf("Cache-Control" to listOf("max-age=30")))
        val cache=FiniteArchiveMetadataReuse()
        val capture=F1HlsFeedCapture(net.factory,finiteReuse=cache.scope("ua","auth","entitlement"),
            speculativeMetadata=true)
        var current=true
        net.beforeOpen={current=false}
        try {
            assertFalse(capture.warmMetadata(feeds(2).first(),100,540){current})
            assertEquals(1,net.requested.size)
        } finally { capture.reset(); cache.clear() }
    }
}
