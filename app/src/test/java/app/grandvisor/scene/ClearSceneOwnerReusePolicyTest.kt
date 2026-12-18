package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class ClearSceneOwnerReusePolicyTest {
    private val a=VideoScene(800f,600f,1920,1080,2,
        listOf(VideoWindow(1,0,0f,0f,800f,450f,0f)),
        atlasGeneration=1L,codecFormatId="archive-1",sourceFrameRate=50.0)
    @Test fun compatibleHostStillRequiresDistinctProducerFormatAndGeneration() {
        val b=a.copy(atlasGeneration=2,codecFormatId="archive-2",windows=listOf(VideoWindow(1,1,0f,0f,800f,450f,0f)))
        assertTrue(ClearSceneOwnerReusePolicy.compatible(a,b))
        assertFalse(ClearSceneOwnerReusePolicy.compatible(a,b.copy(codecFormatId=a.codecFormatId)))
        assertFalse(ClearSceneOwnerReusePolicy.compatible(a,b.copy(atlasGeneration=1L)))
        assertFalse(ClearSceneOwnerReusePolicy.compatible(a,b.copy(atlasGeneration=0L)))
        assertFalse(ClearSceneOwnerReusePolicy.compatible(a,b.copy(atlasWidth=1280)))
        assertFalse(ClearSceneOwnerReusePolicy.compatible(a,b.copy(sourceFrameRate=60.0)))
    }
}
