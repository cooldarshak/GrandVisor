package app.grandvisor

import kotlin.math.exp
import kotlin.math.sqrt

/** Draw-owned bounded jitter damping, without advancing the media clock. */
internal class MapDotMotion {
    internal class Point(var x: Float, var y: Float, var time: Long, var frame: Long,
        var rawX: Float = x, var rawY: Float = y)
    private val points = HashMap<String, Point>(32)
    private var frame = 0L
    private var time = Long.MIN_VALUE
    private var alphaDt = Long.MIN_VALUE
    private var alphaValue = 0f
    private var epoch=Long.MIN_VALUE
    fun beginFrame(mediaTimeMs: Long,mediaEpoch:Long=0L) {
        if (epoch!=mediaEpoch || time != Long.MIN_VALUE && (mediaTimeMs < time || mediaTimeMs - time > 350L)) points.clear()
        epoch=mediaEpoch
        time = mediaTimeMs
        frame++
    }
    fun sample(number: String, x: Float, y: Float, maxLagPx: Float): Point {
        val old = points[number]
        if (old == null || old.frame < frame - 1 || !old.x.isFinite() || !old.y.isFinite() || !x.isFinite() || !y.isFinite()) {
            val next = Point(x, y, time, frame)
            if (points.size >= 32) points.entries.removeAll { it.value.frame < frame - 1 }
            if (points.size < 32 || old != null) points[number] = next
            return next
        }
        val dt = time - old.time
        val previousX=old.x; val previousY=old.y
        val rawDx=x-old.rawX; val rawDy=y-old.rawY
        if (dt > 0L && dt <= 350L && maxLagPx > 0f) {
            // Normally every driver shares this frame's exact dt. Compute the
            // expensive exponential once without quantizing media time.
            if (alphaDt != dt) {
                alphaValue = (1.0 - exp(-dt.toDouble() / 32.0)).toFloat()
                alphaDt = dt
            }
            val alpha = alphaValue
            val sx = old.x + (x - old.x) * alpha
            val sy = old.y + (y - old.y) * alpha
            val dx = sx - x; val dy = sy - y
            val lag = sqrt(dx * dx + dy * dy)
            val scale = if (lag > maxLagPx) maxLagPx / lag else 1f
            old.x = x + dx * scale; old.y = y + dy * scale
        } else if (dt != 0L || x != old.rawX || y != old.rawY) {
            // A new immutable timing publication can correct coordinates at
            // the same paused playback time. Do not freeze the old point.
            old.x = x; old.y = y
        }
        if(PlanIHudTrace.enabled()){
            val lag=kotlin.math.hypot((old.x-x).toDouble(),(old.y-y).toDouble())
            PlanIHudTrace.quality("map-dot-lag-px",lag,lag>maxLagPx.coerceAtLeast(0f)+0.001)
            if(dt>0L && dt<=350L){
                val step=kotlin.math.hypot((old.x-previousX).toDouble(),(old.y-previousY).toDouble())
                val expected=kotlin.math.hypot(rawDx.toDouble(),rawDy.toDouble())
                val residual=kotlin.math.hypot((old.x-previousX-rawDx).toDouble(),(old.y-previousY-rawDy).toDouble())
                PlanIHudTrace.quality("map-dot-step-residual-px",residual)
                if(expected>0.001)PlanIHudTrace.quality("map-dot-advancing-step-px",step,step<=0.001)
            }
        }
        old.rawX = x; old.rawY = y
        old.time = time; old.frame = frame
        return old
    }
}
