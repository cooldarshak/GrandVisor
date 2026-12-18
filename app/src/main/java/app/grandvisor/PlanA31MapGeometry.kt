package app.grandvisor

import androidx.compose.ui.unit.Density
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Use the captured circuit in two reference canvases without rotating the activity,
 * changing the player's surface or touching any saved preferences. */
internal object PlanA31MapGeometry {
    private val anchors=listOf(0f,.5f,1f)
    private val scales=listOf(.5f,1f,1.5f)
    private val rotations=listOf(0f,90f)
    private val orientations=listOf("PORTRAIT","LANDSCAPE")

    fun run(outline:FloatArray, density:Density, labelSp:Float, width:Float, height:Float,
            panelWidth:Float, panelHeight:Float):JSONObject {
        val short=minOf(width,height)
        val long=if(width==height) short*16f/9f else maxOf(width,height)
        val rows=JSONArray()
        val report=JSONObject().put("scope","SIMULATED_CANVAS_AND_LAYOUT_RESTORE")
            .put("positions",rows).put("shortPx",short).put("longPx",long)
        for (orientation in orientations) {
            val w=if(orientation=="PORTRAIT") short else long
            val h=if(orientation=="PORTRAIT") long else short
            val canvas=Area(0f,0f,w,h)
            fun fit(area:Area,rotation:Float)=fitTrackPanelInside(area,canvas,outline,density,labelSp,rotation)
            fun bounds(area:Area,rotation:Float)=MapFit.published(outline,area.w,area.h,
                exteriorMapMargin(density,area.w,area.h,labelSp),rotation)?.bounds(outline)
            for (scale in scales) for (turn in rotations) {
                val panel=MapPanel()
                panel.place(Area(0f,0f,panelWidth,panelHeight))
                panel.rotation=turn
                panel.scale(scale)
                val sized=fit(Area(panel.x,panel.y,panel.w,panel.h),turn)
                val b=bounds(sized,turn) ?: continue
                for (y in anchors) for (x in anchors) {
                    val left=x*(w-b.width)-b.left
                    val top=y*(h-b.height)-b.top
                    val positioned=fit(sized.copy(x=left,y=top),turn)
                    panel.place(positioned)
                    val reopened=MapPanel()
                    val alpha=reopened.restore(panel.toJson(w,h,.85f),w,h)
                    val restored=fit(Area(reopened.x,reopened.y,reopened.w,reopened.h),reopened.rotation)
                    val visible=bounds(restored,reopened.rotation) ?: continue
                    val dx=restored.x+visible.left+x*visible.width-x*w
                    val dy=restored.y+visible.top+y*visible.height-y*h
                    val inside=restored.x+visible.left>=-1f && restored.x+visible.right<=w+1f &&
                        restored.y+visible.top>=-1f && restored.y+visible.bottom<=h+1f
                    val saved=alpha==.85f && reopened.placed && reopened.rotation==turn &&
                        abs(restored.w-positioned.w)<=1f && abs(restored.h-positioned.h)<=1f
                    rows.put(JSONObject().put("orientation",orientation).put("turn",turn).put("scale",scale)
                        .put("x",x).put("y",y).put("inside",inside).put("restored",saved)
                        .put("errorXPx",dx).put("errorYPx",dy))
                }
            }
        }
        return report
    }

    fun complete(report:JSONObject?):Boolean {
        val rows=report?.optJSONArray("positions") ?: return false
        if(report.optString("scope")!="SIMULATED_CANVAS_AND_LAYOUT_RESTORE" ||
            !(report.optDouble("shortPx")>0 && report.optDouble("longPx")>report.optDouble("shortPx")) ||
            rows.length()!=108) return false
        var i=0
        for(orientation in orientations) for(scale in scales) for(turn in rotations)
            for(y in anchors) for(x in anchors) {
                val row=rows.optJSONObject(i++) ?: return false
                fun matches(key:String,value:Float)=(row.opt(key) as? Number)?.toDouble()==value.toDouble()
                if(row.opt("orientation")!=orientation || !matches("turn",turn) || !matches("scale",scale) ||
                    !matches("x",x) || !matches("y",y) || row.opt("inside")!=true || row.opt("restored")!=true ||
                    !(abs(row.optDouble("errorXPx"))<=1 && abs(row.optDouble("errorYPx"))<=1)) return false
            }
        return true
    }
}
