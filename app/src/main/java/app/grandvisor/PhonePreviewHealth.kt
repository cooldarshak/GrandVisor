package app.grandvisor

/** A slow overlay draw can poison the long GL window. Allow a small phone
 * probe only with independent, recent evidence of a moving programme.
 * Counters belong to one codec instance. A stalled output revokes it now. */
internal class PhonePreviewHealth {
    private var codec: Any? = null
    private var since = 0L
    private var last = 0L
    private var rendered = 0
    private var dropped = 0
    private var qualified = false

    fun sample(now: Long, identity: Any?, frames: Int, drops: Int, fps: Float,
               advancing: Boolean): Boolean {
        val valid = advancing && identity != null && fps in 20f..120f && frames >= 0 && drops >= 0
        if (!valid || identity !== codec || now - last !in 1..1500 ||
            frames < rendered || drops != dropped) {
            codec = if (valid) identity else null
            qualified = false
            rendered = frames
            dropped = drops
            since = now
        } else if (now - since >= 1000) {
            qualified = frames - rendered >= (now - since) * fps * 0.90 / 1000
            since = now
            rendered = frames
        }
        last = now
        return qualified
    }

    fun ready(now: Long, identity: Any?) = qualified && codec === identity && now - last in 0..750
}
