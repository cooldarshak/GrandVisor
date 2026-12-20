package app.grandvisor.tiled

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** One Android decode session per generated multiplex. This checks decoded
 * images and ordering only. Surface presentation and real-time speed are separate. */
@RunWith(AndroidJUnit4::class)
class AvcTemporalDecoderAndroidTest {
    @Test fun twoCameras() = decode(2)
    @Test fun fourCameras() = decode(4)

    private fun decode(lanes: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val path = "avc-temporal-$lanes"
        val expected = assets.open("$path.sha256").bufferedReader().use { it.readLines() }
        assertEquals(50 * lanes, expected.size)
        val file = File.createTempFile(path, ".mp4", instrumentation.targetContext.cacheDir)
        val extractor = MediaExtractor()
        try {
            assets.open("$path.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
            extractor.setDataSource(file.path)
            assertEquals(1, extractor.trackCount)
            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, format.getString(MediaFormat.KEY_MIME))
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                val deadline = SystemClock.elapsedRealtime() + 30_000
                var ended = false
                var seen = 0
                while (true) {
                    check(SystemClock.elapsedRealtime() < deadline) { "Timed out after $seen pictures" }
                    if (!ended) {
                        val slot = decoder.dequeueInputBuffer(5000)
                        if (slot >= 0) {
                            val buffer = requireNotNull(decoder.getInputBuffer(slot))
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                ended = true
                                decoder.queueInputBuffer(slot, 0, 0, 1_000_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else {
                                decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val slot = decoder.dequeueOutputBuffer(info, 5000)
                    if (slot < 0) continue
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val label = "camera ${seen % lanes} picture ${seen / lanes}"
                            assertEquals(label, seen * 20_000L / lanes, info.presentationTimeUs)
                            requireNotNull(decoder.getOutputImage(slot)).use { image ->
                                assertEquals(label, expected[seen], pixelHash(image))
                            }
                            seen++
                        }
                    } finally {
                        decoder.releaseOutputBuffer(slot, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                assertEquals(expected.size, seen)
                decoder.stop()
            } finally {
                decoder.release()
            }
        } finally {
            extractor.release()
            file.delete()
        }
    }

    private fun pixelHash(image: Image): String {
        assertEquals(ImageFormat.YUV_420_888, image.format)
        val crop = image.cropRect
        assertEquals(128, crop.width())
        assertEquals(96, crop.height())
        val digest = MessageDigest.getInstance("SHA-256")
        val row = ByteArray(crop.width())
        image.planes.forEachIndexed { index, plane ->
            val sub = if (index == 0) 1 else 2
            val width = crop.width() / sub
            val data = plane.buffer
            for (y in 0 until crop.height() / sub) {
                val start = data.position() + (crop.top / sub + y) * plane.rowStride + crop.left / sub * plane.pixelStride
                for (x in 0 until width) row[x] = data.get(start + x * plane.pixelStride)
                digest.update(row, 0, width)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
