package app.grandvisor

import android.media.MediaFormat
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[36])
class ReserveFormatTest {
    private fun raw() = MediaFormat.createVideoFormat("video/raw",1920,1088).apply {
        setInteger("color-range",2)
        setFloat("frame-rate",50f)
        setLong("vendor-counter",7L)
        setByteBuffer("hdr-static-info",ByteBuffer.wrap(byteArrayOf(1,2)))
    }

    @Test fun identicalNotificationFitsButNeverAdmitAChangedPictureOrVendorValue() {
        val old = raw()
        assertTrue(repeatedClearFormat(old,raw(),1920,1088))
        assertFalse(repeatedClearFormat(old,raw(),1920,1080))
        assertFalse(repeatedClearFormat(old,raw(),0,0))
        for (next in listOf(
            raw().apply { setInteger("width",1280) },
            raw().apply { setInteger("color-range",1) },
            raw().apply { setInteger("vendor-counter",7) },
            raw().apply { setLong("vendor-counter",8) },
            raw().apply { setFloat("frame-rate",25f) },
            raw().apply { setInteger("crop-left",2) },
            raw().apply { setByteBuffer("hdr-static-info",ByteBuffer.wrap(byteArrayOf(1,3))) }
        )) assertFalse(repeatedClearFormat(old,next,3840,2160))
    }

    @Test fun rejectSecureConfigAndUnknownOutput() {
        for (format in listOf(
            raw().apply { setFeatureEnabled("secure-playback",true) },
            raw().apply { setByteBuffer("csd-0",ByteBuffer.wrap(byteArrayOf(7))) },
            raw().apply { setString("mime","video/hevc") },
            MediaFormat()
        )) assertFalse(repeatedClearFormat(format,format,3840,2160))
    }
}
