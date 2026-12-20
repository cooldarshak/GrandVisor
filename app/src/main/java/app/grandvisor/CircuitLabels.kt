package app.grandvisor

internal data class LabelCell(val x: Float, val y: Float, val w: Float, val h: Float)

/** Fixed upper-left callout: identical direction and geometry at every valid driver position. */
internal class CircuitLabels(
    private val outline: FloatArray, private val width: Float, private val height: Float,
    private val labelWidth: Float, private val labelHeight: Float, private val clearance: Float,
    @Suppress("UNUSED_PARAMETER") exclusions: List<LabelCell> = emptyList(),
    val diagonalX: Float = maxOf(2f, labelHeight * 0.65f),
    val diagonalY: Float = maxOf(clearance + 1f, labelHeight * 0.55f),
    val underlineInset: Float = 1f,
) {
    private val valid = outline.size >= 6 && outline.size % 2 == 0 && outline.all { it.isFinite() } &&
        width > 0f && height > 0f && labelWidth > 0f && labelHeight > underlineInset &&
        diagonalX > 0f && diagonalY > 0f && underlineInset >= 0f && clearance >= 0f
    // The reference uses a single upper-left callout pose. Moving through a
    // turn translates this whole shape; crossing the racing line is permitted.
    // Neither other cars nor track annotations may change the pose.
    @Suppress("UNUSED_PARAMETER")
    fun beginFrame(mediaTimeMs: Long = Long.MIN_VALUE) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun block(x: Float, y: Float, w: Float, h: Float) = Unit

    val diagonalLength = kotlin.math.hypot(diagonalX,diagonalY)
    inline fun withPlacement(x:Float,y:Float,paint:(Float,Float,Float,Float)->Unit) {
        if (valid && x.isFinite() && y.isFinite())
            paint(x-diagonalX-labelWidth,y-diagonalY-labelHeight+underlineInset,labelWidth,labelHeight)
    }

    @Suppress("UNUSED_PARAMETER")
    fun place(number: String, x: Float, y: Float): LabelCell? {
        withPlacement(x,y) { left,top,w,h -> return LabelCell(left,top,w,h) }
        return null
    }
    /** Diagnostic only: compare the actual text rectangle in screen coordinates.
     * Uses the same placement as the renderer and never changes its geometry. */
    fun audit(number:String,x:Float,y:Float,textWidth:Int,textHeight:Int,padding:Float,projected:FloatArray){
        if(!PlanIHudTrace.enabled())return
        val c=place(number,x,y)
        PlanIHudTrace.quality("map-label-present",if(c==null)0.0 else 1.0,c==null)
        if(c==null)return
        val text=LabelCell(c.x,c.y+c.h-underlineInset-textHeight-padding,textWidth.toFloat(),textHeight.toFloat())
        val overlap=!clearsTrack(projected,text,0f)
        val clipped=text.x<0f||text.y<0f||text.x+text.w>width||text.y+text.h>height
        PlanIHudTrace.quality("map-label-track-overlap",if(overlap)1.0 else 0.0,overlap)
        PlanIHudTrace.quality("map-label-clipped",if(clipped)1.0 else 0.0,clipped)
        val error=kotlin.math.hypot((x-c.x-c.w-diagonalX).toDouble(),(y-(c.y+c.h-underlineInset)-diagonalY).toDouble())
        PlanIHudTrace.quality("map-label-diagonal-error-px",error,error>0.01)
    }
    companion object {
        /** Segment/expanded-rectangle intersection. Boundary contact is unsafe. */
        private fun touches(ax: Float, ay: Float, bx: Float, by: Float,
            l: Float, t: Float, r: Float, b: Float): Boolean {
            if (maxOf(ax,bx) < l || minOf(ax,bx) > r || maxOf(ay,by) < t || minOf(ay,by) > b) return false
            // Separating axis perpendicular to segment; axis-aligned bounds were checked above.
            val dx = bx - ax; val dy = by - ay
            val cx = (l + r) * 0.5f; val cy = (t + b) * 0.5f
            val distance = kotlin.math.abs(dx * (cy - ay) - dy * (cx - ax))
            val reach = kotlin.math.abs(dx) * (b - t) * 0.5f + kotlin.math.abs(dy) * (r - l) * 0.5f
            return distance <= reach
        }
        fun clearsTrack(outline: FloatArray, cell: LabelCell, clearance: Float): Boolean {
            if (outline.size < 6 || outline.size % 2 != 0 || cell.w <= 0f || cell.h <= 0f) return false
            var j = outline.size - 2
            for (i in outline.indices step 2) {
                if (touches(outline[j], outline[j+1], outline[i], outline[i+1], cell.x - clearance,
                        cell.y - clearance, cell.x + cell.w + clearance, cell.y + cell.h + clearance)) return false
                j = i
            }
            return true
        }
    }
}
