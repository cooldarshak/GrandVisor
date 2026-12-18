package app.grandvisor

import app.grandvisor.scene.VideoWindow
import org.junit.Assert.*
import org.junit.Test

class PlanA31ViewportTest {
    private val direct = PlanA31PlaybackEndpoint(1,"DIRECT_SURFACE_VIEW",2,0,1,1,1,1,1,1,1,0,0,true)
    private val main = VideoWindow(1,0,0f,0f,800f,500f,0f)
    private val onboard = VideoWindow(3,1,800f,0f,200f,100f,1f)
    private fun capture(owner:PlanA31PlaybackEndpoint, windows:List<VideoWindow>, revision:Long?=null) =
        PlanA31Viewport.capture(owner,1000f,500f,windows,mapOf(1 to 2),revision,900L)

    @Test fun singleAndComposedKeepTheirOwnGeometryAndPriorIdentity() {
        val one = requireNotNull(capture(direct,listOf(main)))
        assertEquals(2,one.getLong("surfaceGeneration"))
        assertTrue(one.isNull("sourceRevision"))
        val pair = requireNotNull(capture(direct.copy(output="COMPOSED_TEXTURE_VIEW"),listOf(main,onboard),4))
        val rows = pair.getJSONArray("windows")
        assertEquals(2,rows.getJSONObject(0).getInt("priorTile"))
        assertTrue(rows.getJSONObject(1).isNull("priorTile"))
        assertEquals(800,rows.getJSONObject(1).getJSONArray("xywh").getInt(0))
    }

    @Test fun failClosedOnUnattachedInvalidOrAmbiguousLayout() {
        assertNull(capture(direct,listOf(main,onboard)))
        assertNull(capture(direct.copy(output="UNATTACHED"),listOf(main)))
        assertNull(capture(direct.copy(displayId=null),listOf(main)))
        assertNull(capture(direct.copy(videoDecoders=2),listOf(main)))
        val scene = direct.copy(output="COMPOSED_SURFACE_VIEW")
        assertNull(capture(scene,listOf(main)))
        for (bad in listOf(onboard.copy(id=1),onboard.copy(source=0),onboard.copy(width=0f),
            onboard.copy(x=Float.NaN),onboard.copy(y=500f)))
            assertNull(capture(scene,listOf(main,bad),5))
    }
}
