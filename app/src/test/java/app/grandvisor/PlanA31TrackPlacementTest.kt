package app.grandvisor

import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the real fit, control and serialization code on both canvas
 * shapes. Actual input, Activity recreation and physical insets require devices. */
class PlanA31TrackPlacementTest {
    @Test fun diagnosticMatrixRequiresAllRestoredPositionsInBothOrientations() {
        val outline=floatArrayOf(0f,0f,137f,34f,119f,91f,16f,78f,0f,0f)
        val result=PlanA31MapGeometry.run(outline,Density(2.5f,1.3f),16f,1280f,600f,480f,330f)
        assertTrue(PlanA31MapGeometry.complete(org.json.JSONObject(result.toString())))
        val positions=result.getJSONArray("positions")
        assertEquals(108,positions.length())
        for ((field,value) in mapOf("orientation" to "PORTRAIT","turn" to 13,"restored" to false,
            "errorYPx" to 1.1,"inside" to false,"errorXPx" to -2.0)) {
            val last=positions.getJSONObject(107)
            val old=last.get(field)
            last.put(field,value)
            assertTrue(field,!PlanA31MapGeometry.complete(result))
            last.put(field,old)
        }
        assertTrue(PlanA31MapGeometry.complete(result))
    }

    @Test fun restoreVisibleCircuitAndControlsAcrossTheEntirePlacementMatrix() {
        val outline = floatArrayOf(0f,0f, 137f,34f, 119f,91f, 16f,78f, 0f,0f)
        val density = Density(2.5f, 1.3f)
        val targets = listOf(0f, .5f, 1f)
        var checked = 0
        for ((width,height) in listOf(1280f to 600f,600f to 1280f)) {
            // The safe playback canvas can be offset from the physical screen.
            val canvas = Area(37f,17f,width,height)
            fun fit(rect:Area, turn:Float) = fitTrackPanelInside(rect,canvas,outline,density,16f,turn)
            fun bounds(rect:Area, turn:Float) = MapFit.published(outline,rect.w,rect.h,
                exteriorMapMargin(density,rect.w,rect.h,16f),turn)!!.bounds(outline)
            for (scale in listOf(.5f,1f,1.5f)) for (turn in listOf(0f,90f)) {
                val panel = MapPanel()
                panel.place(Area(0f,0f,480f,330f))
                panel.scale(scale)
                panel.rotation=turn
                val sized=fit(Area(panel.x,panel.y,panel.w,panel.h),turn)
                val initial=bounds(sized,turn)
                for (x in targets) for (y in targets) {
                    fun drag(target:Float, length:Float, near:Float, far:Float) = when (target) {
                        0f -> -length*2
                        1f -> length*2
                        else -> (length-near-far)*.5f
                    }
                    val desired=sized.copy(x=canvas.x+drag(x,width,initial.left,initial.right),
                        y=canvas.y+drag(y,height,initial.top,initial.bottom))
                    panel.place(fit(desired,turn))
                    val saved=panel.toJson(width,height,.85f,canvas.x,canvas.y)
                    val reopened=MapPanel()
                    assertEquals(.85f,reopened.restore(saved,width,height,canvas.x,canvas.y)!!,.001f)
                    assertTrue(reopened.placed)
                    assertEquals(turn,reopened.rotation,.001f)
                    val placed=fit(Area(reopened.x,reopened.y,reopened.w,reopened.h),reopened.rotation)
                    val circuit=bounds(placed,reopened.rotation)
                    val left=placed.x-canvas.x+circuit.left
                    val top=placed.y-canvas.y+circuit.top
                    val right=placed.x-canvas.x+circuit.right
                    val bottom=placed.y-canvas.y+circuit.bottom
                    assertEquals(x*width,left+x*(right-left),.02f)
                    assertEquals(y*height,top+y*(bottom-top),.02f)
                    assertTrue(left>=-.02f && top>=-.02f && right<=width+.02f && bottom<=height+.02f)
                    for (corner in listOf(left to top,right to top,right to bottom)) {
                        val control=mapControlCenter(corner.first,corner.second,width,height,88f)
                        assertTrue(control.x in 44f..(width-44f) && control.y in 44f..(height-44f))
                    }
                    checked++
                }
            }
        }
        assertEquals(108,checked)
    }
}
