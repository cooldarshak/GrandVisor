package app.grandvisor.cast

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CastSidecarMetadataTest {
    @Test fun startupSidecarsStartAfterProgrammeAudioEvenIfVideoPackagingIsStillRunning() = runBlocking<Unit> {
        withTimeout(2_000L) {
            val videoStarted = CompletableDeferred<Unit>()
            val releaseVideo = CompletableDeferred<Unit>()
            val releaseAudio = CompletableDeferred<Unit>()
            val sidecarsStarted = CompletableDeferred<Unit>()
            val prepared = async {
                prepareNativeCastPackage(overlapVideo = true, prepareVideo = {
                    videoStarted.complete(Unit)
                    releaseVideo.await()
                    "composed video"
                }, capturePrimary = { releaseAudio.await() }, captureSidecars = {
                    sidecarsStarted.complete(Unit)
                })
            }
            videoStarted.await()
            assertFalse(sidecarsStarted.isCompleted)
            releaseAudio.complete(Unit)
            sidecarsStarted.await()
            assertFalse(prepared.isCompleted)
            releaseVideo.complete(Unit)
            assertEquals("composed video", prepared.await())
        }
    }

    @Test fun constrainedAndRollingPackagingPreservesSerialAdmission() = runBlocking<Unit> {
        val stages = mutableListOf<String>()
        val prepared = prepareNativeCastPackage(overlapVideo = false, prepareVideo = {
            stages += "video"
            "composed video"
        }, capturePrimary = { stages += "audio" }, captureSidecars = { stages += "sidecars" })
        assertEquals(listOf("audio", "sidecars", "video"), stages)
        assertEquals("composed video", prepared)
    }

    @Test fun absoluteFreshnessNeverExtendsPastOriginalDeadline() {
        assertTrue(castMetadataFresh(1000,999))
        assertFalse(castMetadataFresh(1000,1000))
        assertFalse(castMetadataFresh(1000,1100))
        assertFalse(castMetadataFresh(0,0))
    }
    @Test fun indexedSegmentPreservesNearestAndFirstTie() {
        val values=listOf(0L,100L,100L,200L,500L)
        for (target in -100L..700L) {
            val expected=values.indices.minByOrNull { kotlin.math.abs(values[it]-target) }
            assertEquals(expected,nearestCastSegment(values.size,target){values[it]})
        }
        assertNull(nearestCastSegment(0,0L){error("No segment")})
    }
}
