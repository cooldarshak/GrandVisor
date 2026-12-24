package app.grandvisor

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.*
import org.junit.Test

class ViewerOutputTest {
    private fun scene(generation:Long,width:Float)=VideoScene(1920f,1080f,1920,1080,1,
        listOf(VideoWindow(7,0,0f,0f,width,width*9/16,0f)),atlasGeneration=generation)
    @Test fun localActivationSuppressionCannotHideIndependentCapturePainters(){
        fun visible(capture:Boolean=false,tracks:Boolean=false,submitted:Boolean=false,preview:Boolean=false,
                    hidden:Boolean=false,pipVisible:Boolean=true,awaiting:Boolean=true)=viewerTileControlVisible(
            hidden,pipVisible,tracks,submitted,capture,awaiting,preview)
        assertFalse(visible())
        assertTrue(visible(preview=true))
        assertTrue(visible(capture=true))
        assertTrue(visible(awaiting=false))
        assertFalse(visible(capture=true,tracks=true))
        assertFalse(visible(tracks=true,preview=true))
        assertTrue(visible(capture=true,tracks=true,submitted=true))
        assertFalse(visible(capture=true,tracks=true,submitted=true,hidden=true))
        assertFalse(visible(capture=true,tracks=true,submitted=true,pipVisible=false))
    }
    @Test fun onlyCurrentOwnerCanPublishOrInvalidatePresentedGeometry(){
        val output=ViewerOutput()
        val old=Any();val next=Any()
        output.claim(old)
        val first=scene(1,600f)
        output.publish(old,first)
        assertEquals(first,output.submitted)
        output.claim(next)
        assertNull(output.submitted)
        val second=scene(2,1700f)
        output.publish(next,second)
        output.publish(old,first)
        output.invalidate(old)
        output.clear(old)
        assertEquals(second,output.submitted)
        output.invalidate(next)
        assertNull(output.submitted)
    }

    @Test fun thePhoneAndReplacementPicturesCannotQualifyTheExternalPresentation() {
        val phone = ViewerOutput()
        val tv = ViewerOutput()
        val phoneOwner = Any()
        val tvOwner = Any()
        val installed = scene(12, 1600f).copy(sourceRevision = 27L)
        phone.claim(phoneOwner)
        phone.publish(phoneOwner, installed)
        tv.claim(tvOwner)
        assertFalse(tv.hasSubmitted(12L, 27L, 7))
        tv.publish(phoneOwner, installed)
        assertFalse(tv.hasSubmitted(12L, 27L, 7))
        tv.publish(tvOwner, installed.copy(sourceRevision = 26L))
        assertFalse(tv.hasSubmitted(12L, 27L, 7))
        tv.publish(tvOwner, installed)
        assertFalse(tv.hasSubmitted(12L, 27L, 8))
        assertTrue(tv.hasSubmitted(12L, 27L, 7))
        tv.invalidate(tvOwner)
        assertFalse(tv.hasSubmitted(12L, 27L, 7))
    }
}
