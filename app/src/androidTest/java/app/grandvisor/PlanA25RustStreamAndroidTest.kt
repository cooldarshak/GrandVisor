package app.grandvisor

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlanA25RustStreamAndroidTest {
    @Test fun rustRangeRecoveryFeedsIdenticalSeekableAndroidSamples() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        System.loadLibrary("pitwall_g0")
        val fixture = File.createTempFile("rust-stream-", ".mp4", context.cacheDir)
        try {
            fixture.outputStream().use { output ->
                instrumentation.context.assets.open("five-source-atlas.mp4").use { it.copyTo(output) }
            }
            val expected = MediaExtractor()
            try {
                expected.setDataSource(fixture.path)
                PlanA25LoopbackOrigin(fixture, disconnectOnce = true).use { origin ->
                    val window = ReplayBufferWindow(ReplayBufferWindow.inspect(fixture, 60))
                    PlanA25RustStream(context, origin.url, fixture.length(), window).use { source ->
                        val actual = MediaExtractor()
                        try {
                            actual.setDataSource(source.descriptor(), 0, fixture.length())
                            assertEquals(1, actual.trackCount)
                            assertEquals(expected.getTrackFormat(0).getString(MediaFormat.KEY_MIME),
                                actual.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
                            expected.selectTrack(0)
                            actual.selectTrack(0)
                            val bytes = ByteBuffer.allocateDirect(fixture.length().toInt())
                            fun sample(extractor: MediaExtractor): ByteArray {
                                bytes.clear()
                                val size = extractor.readSampleData(bytes, 0)
                                assertTrue(size > 0)
                                return ByteArray(size).also { bytes.get(it) }
                            }
                            while (expected.sampleTime >= 0) {
                                assertEquals(expected.sampleTime, actual.sampleTime)
                                assertArrayEquals(sample(expected), sample(actual))
                                assertEquals(expected.advance(), actual.advance())
                            }
                            window.freeze()
                            val delivered = org.json.JSONObject().also { window.write(it) }
                            assertEquals(60, delivered.getInt("httpClientSamples"))
                            assertTrue(origin.gapInjected)
                            assertTrue(origin.faultOffset >= 0)
                            assertEquals(origin.faultOffset, origin.firstResumeOffset)
                        } finally { actual.release() }
                    }
                }
            } finally { expected.release() }
        } finally { fixture.delete() }
    }
}
