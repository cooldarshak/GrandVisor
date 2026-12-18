package app.grandvisor

/** Ordered placements are appended in painter order. A separate label lane
 * supports the Track map's final label pass without sorting the driver dots. */
internal fun interface OverlayPoseSink {
    fun place(asset: OverlaySpriteAsset, x: Float, y: Float)
}

internal class OverlayPoseSlots(private val nativeLanes: Boolean = false) {
    internal class Slot(nativeLanes: Boolean = false) : AbstractList<OverlaySpritePlacement>(), java.util.RandomAccess {
        // The leased buffer is the sole position store on the native path.
        // Labels grow backwards so no pass is needed to concatenate lanes.
        val lanes = if (nativeLanes) java.nio.ByteBuffer.allocateDirect(OVERLAY_MAX_PLACEMENTS * 8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN) else null
        val markerCount: Int get() = dots.count
        private class Pose(asset: OverlaySpriteAsset, val data: java.nio.ByteBuffer?, val at: Int) :
            OverlaySpritePlacement(asset, 0f, 0f) {
            override var x = 0f
                get() = data?.getFloat(at) ?: field
                set(value) { if (data != null) data.putFloat(at, value) else field = value }
            override var y = 0f
                get() = data?.getFloat(at + 4) ?: field
                set(value) { if (data != null) data.putFloat(at + 4, value) else field = value }
        }
        private inner class Lane(val reverse: Boolean) : OverlayPoseSink {
            val poses = ArrayList<Pose>(32)
            var count = 0
            override fun place(asset: OverlaySpriteAsset, x: Float, y: Float) {
                check(x.isFinite() && y.isFinite() && this@Slot.size < OVERLAY_MAX_PLACEMENTS)
                val pose = poses.getOrNull(count)?.takeIf { it.asset === asset } ?: Pose(asset, lanes, 8 * (if (reverse) OVERLAY_MAX_PLACEMENTS - 1 - count else count)).also {
                    if (count == poses.size) poses.add(it) else poses[count] = it
                }
                pose.x = x
                pose.y = y
                count++
            }
            fun finish() {
                if (count < poses.size) poses.subList(count, poses.size).clear()
            }
        }
        private val dots = Lane(false)
        private val labels = Lane(true)
        private var readers = 0
        private var retiring = false
        override val size get() = dots.count + labels.count
        override fun get(index: Int): OverlaySpritePlacement =
            if (index < dots.count) dots.poses[index] else labels.poses[index - dots.count]

        @Synchronized fun tryAcquire(): Boolean {
            if (readers != 0) return false
            readers = 1
            dots.count = 0
            labels.count = 0
            return true
        }
        fun fill(time: Long, draw: (Long, OverlayPoseSink, OverlayPoseSink) -> Unit) {
            draw(time, dots, labels)
            dots.finish()
            labels.finish()
            check(size <= OVERLAY_MAX_PLACEMENTS)
        }
        @Synchronized fun retain() { check(readers > 0); readers++ }
        @Synchronized fun release() {
            check(readers > 0)
            readers--
            if (readers == 0 && retiring) clearIdle()
        }
        @Synchronized fun clearIdle() {
            retiring = readers > 0
            if (!retiring) {
                dots.poses.clear()
                labels.poses.clear()
                dots.count = 0
                labels.count = 0
            }
        }
    }

    // Producer, pending/in-flight worker, and last successfully drawn geometry
    // may each own a distinct pose. Never wait on GPU or overwrite an old pose.
    private val slots = Array(3) { Slot(nativeLanes) }
    fun capture(topology: OverlaySpriteTopology.Frames, time: Long, width: Int, height: Int,
                draw: (Long, OverlayPoseSink, OverlayPoseSink) -> Unit): OverlaySpriteFrame? {
        val slot = slots.firstOrNull { it.tryAcquire() } ?: return null
        try {
            slot.fill(time, draw)
            return OverlaySpriteFrame(width, height, topology.snapshot(slot))
        } catch (error: Throwable) {
            slot.release()
            throw error
        }
    }
    fun clearIdle() { slots.forEach { it.clearIdle() } }
}

internal fun mapSpriteSource(clock: () -> Long, prepend: ((MutableList<OverlaySpritePlacement>) -> Unit)?,
                            draw: (Long, OverlayPoseSink, OverlayPoseSink) -> Unit): OverlaySpriteSource {
    val topology = OverlaySpriteTopology.Frames()
    val source = OverlaySpriteSource(clock) { time, width, height ->
        val dots = ArrayList<OverlaySpritePlacement>(48)
        val labels = ArrayList<OverlaySpritePlacement>(24)
        draw(time, OverlayPoseSink { a, x, y -> dots.add(OverlaySpritePlacement(a, x, y)) },
            OverlayPoseSink { a, x, y -> labels.add(OverlaySpritePlacement(a, x, y)) })
        dots.addAll(labels)
        prepend?.invoke(dots)
        OverlaySpriteFrame(width, height, topology.snapshot(dots))
    }
    // A combined raw background can insert scaled/clipped assets. It keeps
    // the ordinary immutable frame path, as do native, Canvas and baked hosts.
    if (prepend == null) source.leasedBuild = { pool, time, width, height ->
        pool.capture(topology, time, width, height, draw)
    }
    return source
}
