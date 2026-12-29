package app.grandvisor.tiled

import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import app.grandvisor.ManifestProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class F1DashFeedCaptureTest {
    private fun capture(body: String) = F1DashFeedCapture(
        "GrandVisor-test", "test-auth", "test-entitlement",
        dataSourceFactory = DataSource.Factory { ByteArrayDataSource(body.toByteArray()) }
    )
    private fun feeds(suffix: String = "") = listOf("channel-1004", "channel-1033").map {
        F1DashFeedCapture.Feed(it, "https://example.test/$it$suffix?token=NEVER_LOG")
    }

    @Test fun extensionlessHlsResponseFailsPermanentlyWithoutDecoderHandoff() = runBlocking {
        val capture = capture("#EXTM3U\n#EXT-X-VERSION:7\n")
        val snapshot = capture.captureAtPosition("test-hls", feeds(), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("actual manifest is HLS"))
        assertFalse(snapshot.detail.orEmpty().contains("NEVER_LOG"))
        assertTrue(snapshot.actualManifests.values.contains(ManifestProtocol.HLS))
    }

    @Test fun mpdUrlReturningHlsIsNotPassedToTheDashParser() = runBlocking {
        val snapshot = capture("#EXTM3U\n#EXT-X-VERSION:7\n").captureAtPosition("test-mpd-hls", feeds(".mpd"), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("actual manifest is HLS"))
    }

    @Test fun dashWithoutHevcFailsBeforeAnyInitializationOrDecoderRelease() = runBlocking {
        val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="avc1.640028">
            <Representation id="avc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>"""
        val snapshot = capture(body).captureAtPosition("test-no-hevc", feeds(".mpd"), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty(), snapshot.detail.orEmpty().contains("no supported HEVC"))
    }

    @Test fun independentDashInitializationOverlapsOtherManifestsAndRejectsInvalidInit() = runBlocking {
        val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>""".toByteArray()
        for (live in listOf(false,true)) {
            val incomingInit = java.util.concurrent.CountDownLatch(1)
            val overlap = java.util.concurrent.CountDownLatch(1)
            val incomingManifest = java.util.concurrent.atomic.AtomicInteger()
            val media = java.util.concurrent.atomic.AtomicInteger()
            val factory = DataSource.Factory {
                val delegate = ByteArrayDataSource(body)
                object : DataSource by delegate {
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        when (spec.uri.lastPathSegment) {
                            "channel-1033.mpd" -> incomingManifest.incrementAndGet()
                            "channel-1004.mpd" -> {
                                check(incomingInit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                overlap.countDown()
                            }
                            "init.mp4" -> {
                                incomingInit.countDown()
                                check(overlap.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            }
                            else -> media.incrementAndGet()
                        }
                        return delegate.open(spec)
                    }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            val selected = feeds(".mpd").mapIndexed { i, feed ->
                if (i == 1) feed.copy(preferredHeight = 540) else feed
            }
            try {
                val snapshot = if (live) capture.captureNext("independent", selected)
                    else capture.captureAtPosition("independent", selected, 0)
                assertEquals(1, incomingManifest.get())
                assertEquals(0L, overlap.count)
                assertNotNull(snapshot.failure)
                assertEquals(0, snapshot.capturedFeeds)
                assertEquals(0, media.get())
            } finally { capture.reset() }
        }
    }

    @Test fun htmlResponseIsAnActionablePermanentFailure() = runBlocking {
        val snapshot = capture("<html>Access denied</html>").captureAtPosition("test-html", feeds(), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("not a DASH manifest"))
    }

    @Test fun networkReadCanRetryWithoutLeakingItsSignedUrl() = runBlocking {
        val capture = F1DashFeedCapture("GrandVisor-test", "test-auth", "test-entitlement",
            dataSourceFactory = DataSource.Factory { throw IOException("https://example.test/?token=NEVER_LOG") })
        val snapshot = capture.captureAtPosition("test-network", feeds(), 0)
        assertEquals(true, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("network read failed"))
        assertFalse(snapshot.detail.orEmpty().contains("NEVER_LOG"))
    }
}
