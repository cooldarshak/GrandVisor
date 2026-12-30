package app.grandvisor

import android.graphics.Bitmap
import android.graphics.Canvas
import java.util.concurrent.atomic.AtomicBoolean

/** All experimental overlay workers share one raster cache. A pending or
 * in-flight frame pins its immutable rasters; only idle entries may be
 * recycled. Admission happens before allocation, not after publication.
 * Byte totals describe app-owned ARGB pixels, not vendor graphics PSS. */
internal object OverlayRasterOwnership {
    private const val MAX_BYTES=16L*1024*1024
    private const val MAX_ENTRIES=512
    private class Entry(val bitmap:Bitmap,val bytes:Long,val tower:Boolean,var readers:Int=0) {
        fun record(metric: PlanA2ActivationEvidence.Metric) {
            if (tower) PlanA2ActivationEvidence.record(metric,bytes)
        }
        fun recycle() {
            bitmap.recycle()
            record(PlanA2ActivationEvidence.Metric.TOWER_RASTER_RECYCLED_BYTES)
        }
    }
    private val entries=LinkedHashMap<Long,Entry>(128,.75f,true)
    private var reservedBytes = 0L
    private var reservedEntries = 0
    private var bytes=0L
    private var peak=0L
    private var pinned=0L
    private var peakPinned=0L

    class Lease internal constructor(val bitmap:Bitmap,private val release:()->Unit):AutoCloseable {
        private val closed=AtomicBoolean()
        override fun close(){if(closed.compareAndSet(false,true))release()}
    }

    // The painter stays on its publishing owner. Only a duplicate request
    // for the same immutable damage ID waits for it. A GL worker can return
    // leases and unrelated assets can be pinned while the owner paints.
    private fun pin(asset: OverlaySpriteAsset): Entry = synchronized(asset) {
        val key = asset.damageId
        val need = asset.bytes
        synchronized(this) {
            entries[key]?.let { return retain(it) }
            require(need in 1..OVERLAY_SPRITE_BYTE_BUDGET)
            while (entries.size + reservedEntries >= MAX_ENTRIES || need > MAX_BYTES - bytes - reservedBytes) {
                val candidate = entries.entries.firstOrNull { it.value.readers == 0 }
                    ?: error("HUD raster budget pinned")
                entries.remove(candidate.key)
                bytes -= candidate.value.bytes
                candidate.value.recycle()
            }
            reservedEntries++
            reservedBytes += need
        }
        var bitmap: Bitmap? = null
        var published = false
        try {
            val raster = Bitmap.createBitmap(asset.width, asset.height, Bitmap.Config.ARGB_8888)
            bitmap = raster
            val start = if (asset.isTowerAsset) PlanA2ActivationEvidence.boundaryStart() else 0L
            asset.paintRaster(Canvas(raster))
            if (start != 0L) PlanA2ActivationEvidence.record(
                PlanA2ActivationEvidence.Metric.TOWER_RASTER_PAINT_NS, System.nanoTime() - start)
            val entry = Entry(raster, raster.allocationByteCount.toLong(), asset.isTowerAsset)
            synchronized(this) {
                check(asset.damageId == key && key !in entries)
                check(entry.bytes <= MAX_BYTES - bytes - (reservedBytes - need))
                entries[key] = entry
                reservedEntries--
                reservedBytes -= need
                published = true
                bytes += entry.bytes
                peak = maxOf(peak, bytes)
                entry.record(PlanA2ActivationEvidence.Metric.TOWER_RASTER_CREATED_BYTES)
                retain(entry)
            }
        } finally {
            if (!published) {
                bitmap?.recycle()
                synchronized(this) { reservedEntries--; reservedBytes -= need }
            }
        }
    }

    private fun retain(entry: Entry): Entry {
        if(entry.readers++==0){
            pinned+=entry.bytes
            peakPinned=maxOf(peakPinned,pinned)
            entry.record(PlanA2ActivationEvidence.Metric.TOWER_RASTER_PIN_BYTES)
        }
        return entry
    }
    private fun unpin(entry:Entry){
        check(entry.readers>0)
        if(--entry.readers==0) {
            pinned-=entry.bytes
            entry.record(PlanA2ActivationEvidence.Metric.TOWER_RASTER_UNPIN_BYTES)
        }
    }
    fun acquire(asset:OverlaySpriteAsset):Lease {
        val entry=pin(asset)
        return Lease(entry.bitmap){synchronized(this){unpin(entry)}}
    }
    // One immutable frame lease instead of a lease, closure and atomic flag
    // per glyph. The frame is visible only after every asset is pinned.
    fun acquireFrame(frame:OverlaySpriteFrame):FrameLease {
        val owned=LinkedHashMap<Long,Entry>()
        var size=0L
        try{
            for(sprite in frame.sprites){
                val asset=sprite.asset
                if(asset.damageId in owned)continue
                size=Math.addExact(size,asset.bytes)
                check(owned.size<128&&size<=OVERLAY_SPRITE_BYTE_BUDGET)
                owned[asset.damageId]=pin(asset)
            }
            return FrameLease({asset->checkNotNull(owned[asset.damageId]).bitmap}){
                synchronized(this){owned.values.forEach{unpin(it)}}
            }
        }catch(error:Throwable){synchronized(this){owned.values.forEach{unpin(it)}};throw error}
    }
    class FrameLease internal constructor(private val lookup:(OverlaySpriteAsset)->Bitmap,
        private val release:()->Unit):AutoCloseable{
        private val closed=AtomicBoolean()
        fun bitmap(asset:OverlaySpriteAsset):Bitmap{
            check(!closed.get())
            return lookup(asset)
        }
        override fun close(){if(closed.compareAndSet(false,true))release()}
    }
    @Synchronized fun trimIdle(){
        val iterator=entries.entries.iterator()
        while(iterator.hasNext()){
            val entry=iterator.next().value
            if(entry.readers==0){iterator.remove();bytes-=entry.bytes;entry.recycle()}
        }
    }
    @Synchronized fun fields()=" hudRasterBytes=$bytes hudRasterPinnedBytes=$pinned hudRasterPeakBytes=$peak hudRasterPeakPinnedBytes=$peakPinned hudRasterEntries=${entries.size} hudRasterCapBytes=$MAX_BYTES hudRasterCapEntries=$MAX_ENTRIES"
}

internal class OverlayRasterFrame private constructor(val frame:OverlaySpriteFrame,
    private val shared:Shared, val surfaceRevision: Long):AutoCloseable {
    private val closed=AtomicBoolean()
    init { OverlaySpriteTopology.retain(frame.sprites) }
    fun bitmap(asset:OverlaySpriteAsset):Bitmap{
        check(!closed.get())
        return shared.lease.bitmap(asset)
    }
    override fun close(){
        if(closed.compareAndSet(false,true)) try { shared.release() }
        finally { OverlaySpriteTopology.release(frame.sprites) }
    }

    // The cache owns one reference; each mailbox/in-flight frame owns one.
    // A new asset set cannot recycle a bitmap still being uploaded by GL.
    private class Shared(val lease:OverlayRasterOwnership.FrameLease){
        private var refs=1
        @Synchronized fun retain(){check(refs>0);refs++}
        @Synchronized fun release(){check(refs>0);if(--refs==0)lease.close()}
    }
    class Cache:AutoCloseable{
        private var owner:Shared?=null
        // Keep IDs only: retaining asset painters here would retain old timing data.
        private val ids=LongArray(OVERLAY_MAX_PLACEMENTS)
        private var count=0
        private var topology: OverlaySpriteTopology? = null
        private var closed=false
        var rebuilds=0L
            private set
        private var revision = 0L
        fun acquire(frame:OverlaySpriteFrame, surfaceRevision: Long = 0L):OverlayRasterFrame? {
            check(frame.sprites.size <= ids.size)
            val nextTopology = OverlaySpriteTopology.of(frame.sprites)
            val request = synchronized(this) {
                if (closed) return null
                val current = owner
                if (current != null && (nextTopology != null && nextTopology === topology ||
                    count == frame.sprites.size && frame.sprites.indices.all { ids[it] == frame.sprites[it].asset.damageId })) {
                    topology = nextTopology
                    current.retain()
                    return OverlayRasterFrame(frame, current, surfaceRevision)
                }
                trim()
                revision
            }
            val next = Shared(OverlayRasterOwnership.acquireFrame(frame))
            synchronized(this) {
                if (closed || revision != request) {
                    next.release()
                    return null
                }
                owner = next
                count = frame.sprites.size
                for (i in 0 until count) ids[i] = frame.sprites[i].asset.damageId
                rebuilds++
                topology = nextTopology
                next.retain()
                return OverlayRasterFrame(frame, next, surfaceRevision)
            }
        }
        @Synchronized fun trim(){revision++;owner?.release();owner=null;count=0;topology=null}
        @Synchronized override fun close(){closed=true;trim()}
    }
    companion object {
        fun acquire(frame:OverlaySpriteFrame):OverlayRasterFrame =
            OverlayRasterFrame(frame,Shared(OverlayRasterOwnership.acquireFrame(frame)),0L)
    }
}

/** Reserve one full texture page and one staging extent per active or
 * retiring worker. Failed teardown deliberately retains its admission.
 * Vendor allocation size and BufferQueue buffers are separate metrics. */
internal object OverlayGpuAdmission {
    private const val MAX_OWNERS=4
    private val next=java.util.concurrent.atomic.AtomicLong()
    private val owners=LinkedHashSet<Long>()
    private var peak=0
    @Synchronized fun acquire():Long{
        check(owners.size<MAX_OWNERS){"HUD GPU owner budget exhausted"}
        return next.incrementAndGet().also{owners.add(it);peak=maxOf(peak,owners.size)}
    }
    @Synchronized fun release(owner:Long){check(owners.remove(owner))}
    // These buffers already existed; report them rather than claiming
    // texture-only reservations cover direct CPU and ES3 VBO storage.
    private const val LEGACY_GEOMETRY_BYTES=OVERLAY_MAX_PLACEMENTS*6L*32L
    private const val INSTANCE_GEOMETRY_BYTES=OVERLAY_MAX_PLACEMENTS*56L
    private const val GEOMETRY_WORST_CASE=(LEGACY_GEOMETRY_BYTES+INSTANCE_GEOMETRY_BYTES)*2L
    @Synchronized fun fields()=" hudGpuReservedOwners=${owners.size} hudGpuPeakOwners=$peak hudGpuReservedBytes=${owners.size*OVERLAY_SPRITE_BYTE_BUDGET*2L} hudGeometryReservedBytes=${owners.size*GEOMETRY_WORST_CASE} hudGpuOwnerCap=$MAX_OWNERS hudGpuReservationScope=LOGICAL"
}
