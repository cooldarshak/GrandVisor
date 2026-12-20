package app.grandvisor

import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import androidx.media3.exoplayer.drm.DrmSessionManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlanA401ProgrammeDrmTest {
    @Test fun clearAudioHasNoLateDrmReferenceAndProtectedTracksStillDelegate() {
        var prepared = 0
        var acquired = 0
        var released = 0
        val delegate = object : DrmSessionManager by DrmSessionManager.DRM_UNSUPPORTED {
            override fun prepare() { prepared++ }
            override fun release() { prepared-- }
            override fun preacquireSession(dispatcher:DrmSessionEventListener.EventDispatcher?,
                                           format:Format):DrmSessionManager.DrmSessionReference {
                acquired++
                return DrmSessionManager.DrmSessionReference { released++ }
            }
        }
        val drm = ArchiveProgrammeDrm(delegate)
        val clear = Format.Builder().setSampleMimeType("audio/mp4a-latm").build()
        drm.prepare()
        assertEquals(1,prepared)
        val audio = drm.preacquireSession(null,clear)
        assertEquals(0,acquired)
        val init = DrmInitData(DrmInitData.SchemeData(C.WIDEVINE_UUID,"audio/mp4",byteArrayOf(1)))
        drm.preacquireSession(null,clear.buildUpon().setDrmInitData(init).build()).release()
        assertEquals(1,acquired)
        drm.release()
        audio.release()
        assertEquals(1,released)
        assertEquals(0,prepared)
    }
}
