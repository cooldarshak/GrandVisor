package app.grandvisor

import android.util.Log
import app.grandvisor.tiled.ArchiveFragmentLease
import app.grandvisor.tiled.ArchiveGop
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.HevcCatchUpProof
import app.grandvisor.tiled.HevcClearCmafGridComposer
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Shared qualification for the owned clear video graph. A protected or
 * receiver-owned stream never supplies a clear archive lease to this path. */
internal enum class RecoveryEdit { MANUAL, DIRECTOR, COMPARISON }

internal fun recoveryEdit(
    comparison: Boolean, director: Boolean, ownedClearReplay: Boolean, advancing: Boolean,
    decoderCount: Int, bufferedMs: Long, pressure: Boolean, speed: Float,
): RecoveryEdit? {
    if (!ownedClearReplay || !advancing || decoderCount != 1 || pressure || speed != 1f ||
        bufferedMs < (if (comparison) 4_000L else 8_000L)) return null
    return when {
        comparison -> RecoveryEdit.COMPARISON
        director -> RecoveryEdit.DIRECTOR
        else -> RecoveryEdit.MANUAL
    }
}

internal fun sameProgrammeAddition(
    previous: Map<String, Pair<Int, Int>>, next: Map<String, Pair<Int, Int>>, programme: String,
    director: Boolean = false,
): Boolean = programme in previous &&
    (next.size == previous.size + 1 || director && next.size <= 8 && next.size == previous.size + 2) &&
    previous.all { (label, dimensions) -> next[label] == dimensions }

/** A single camera edit. Only clear composed video reaches this loader.
 * Retain the normal read at cutUs. Use only retained bytes here. Never block the Media3 loader on a network read. */
internal class CatchUpRequest(
    val source: HevcArchiveVodSession, val group:Int, val cutUs:Long,
    val edit: RecoveryEdit = RecoveryEdit.COMPARISON,
    val commit:(Long)->Boolean,
) {
    private val started = AtomicBoolean()
    @Volatile var plan: RecoveryPictures? = null
        private set
    @Volatile var outcome = "AWAITING_PARENT"
    @Volatile var maxReady = 0
    @Volatile var swapUs = -1L
    @Volatile var savedUs = 0L
    @Volatile var maskCount = 0
    var burstLogged=false

    // The adapter retains its own Run until the next IDR. Do not keep the
    // reconstructed access units alive through the rest of the playback.
    fun releasePictures() { plan = null }

    fun record(stage:String,details:String="") {
        outcome = stage
        if (DiagnosticLogs.recording) Log.i("PitwallPlanT",
            "A7_CATCH_UP stage=$stage group=$group cutUs=$cutUs maxDecoded=$maxReady edit=$edit $details")
    }

    fun unavailable() {
        if (started.compareAndSet(false,true)) record("PREVIOUS_PARENT_UNAVAILABLE")
    }

    fun prepare(pieces:List<ArchiveGop>,lease:ArchiveFragmentLease) {
        if (!started.compareAndSet(false,true)) return
        val previous = pieces.singleOrNull { it.endUs==cutUs }
            ?: return record("NO_RETAINED_PREVIOUS")
        if (previous.size !in 1..(4 shl 20) || source.frameRate != 50.0 ||
            cutUs-previous.startUs != RecoveryPictures.GROUP_US) return record("UNSUPPORTED_GOP")
        val now=System.nanoTime()
        try {
            val fragment=ByteArray(previous.size)
            previous.read(lease,fragment,0,0,fragment.size)
            val init=source.initialization()
            // Ask Rust to mark disposable pictures over the maximum hidden
            // prefix. The actual reveal can only shorten that prefix.
            val proof=HevcCatchUpProof.inspect(fragment,95,init)
            val samples=proof.samples ?: return record("RUST_REJECT",proof.reason)
            val sets=HevcClearCmafGridComposer.extractParameterSets(init,samples.first().nalLengthSize)
            val result=RecoveryPictures.build(previous.startUs,proof.media,samples,sets)
                ?: return record("INVALID_PRELUDE")
            record("PREPARED","bytes=${fragment.size} proofUs=${(System.nanoTime()-now)/1000} disposable=${samples.count{!it.keep}} ${proof.reason}")
            plan=result
        } catch (e:Exception) {
            record("PREPARE_DECLINED","cause=${e.javaClass.simpleName}")
        }
    }
}

/** Prebuilt Annex B units. Index by *decode* order. B pictures make
 * decode order different from the presentation order in the same GOP. */
internal class RecoveryPictures private constructor(
    val startUs:Long, val samples:List<HevcCatchUpProof.Sample>, val units:List<ByteArray>
) {
    val maxBytes=units.maxOf { it.size }
    val order=IntArray(samples.size) { samples[it].ptsTick }
    fun closedPrefix(n:Int):Boolean = n in 1..samples.size && (0 until n).all { order[it] < n }
    fun prefix(n:Int):List<Int> {
        require(closedPrefix(n))
        return (0 until n).filter { samples[it].keep }
    }

    companion object {
        const val STEP = 20_000L
        const val GROUP_US = 96 * STEP
        const val MIN_FRAMES = 8
        const val MIN_GAIN_US = 160_000L
        // Calendar time remaining before the first replacement picture.
        // The decoder needs the retained chain and headroom for output reordering.
        fun canFinish(leadUs:Long,units:Int,rate:Double):Boolean =
            leadUs in MIN_FRAMES*STEP..1_000_000L && units>0 && rate.isFinite() && rate>0 &&
                (units+5)*1_000_000.0 <= (leadUs-40_000L)*rate

        fun build(startUs:Long,fragment:ByteArray,samples:List<HevcCatchUpProof.Sample>,
                  sets:List<ByteArray>):RecoveryPictures? {
            if(startUs<0 || samples.size!=96 || samples[0].ptsTick!=0 || !samples[0].keep ||
                samples.map { it.ptsTick }.sorted()!=(0..95).toList() || sets.isEmpty()) return null
            val units=samples.mapIndexed { i,s ->
                if(s.nalLengthSize !in 3..4 || s.offset<0 || s.length !in 1..fragment.size-s.offset) return null
                val headers=if(i==0) sets.sumOf { 4+it.size } else 0
                val data=ByteBuffer.allocate(headers+s.length+if (s.nalLengthSize==3) 256 else 0)
                if(i==0) for (set in sets) data.putInt(1).put(set)
                var off=s.offset
                val end=off+s.length
                while(off<end) {
                    if(end-off<s.nalLengthSize) return null
                    var len=0
                    repeat(s.nalLengthSize) { len=(len shl 8) or (fragment[off++].toInt() and 255) }
                    if(len !in 2..end-off || len>data.remaining()-4) return null
                    data.putInt(1).put(fragment,off,len)
                    off+=len
                }
                if (data.hasRemaining()) data.array().copyOf(data.position()) else data.array()
            }
            return RecoveryPictures(startUs,samples,units)
        }
    }
}

/** The renderer may retain its last dequeued picture while asking for more
 * inputs. Count it only while still owned, before its presentation time,
 * and exactly contiguous with the adapter's independently validated queue. */
internal class RendererHeldPicture {
    private var index = -1
    private var timeUs = -1L

    fun acquired(output: Int, ptsUs: Long) {
        index = output
        timeUs = ptsUs
    }

    fun released(output: Int) {
        if (index == output) clear()
    }

    fun clear() { index = -1 }

    fun extendsQueue(rendererUs: Long, firstReadyUs: Long): Boolean =
        index >= 0 && rendererUs >= 0L && timeUs >= rendererUs &&
            firstReadyUs - timeUs == RecoveryPictures.STEP
}

/** A bounded input journal, reset on flush. Only a prefix with no PTS holes
 * and exactly the same observed decode order can be replaced. */
internal class PictureHistory {
    private val pts=LongArray(128)
    private var next=0L
    fun clear(){next=0}
    fun add(time:Long){pts[(next++ and 127L).toInt()]=time}
    fun prefix(pictures:RecoveryPictures, offset:Long):Int? {
        if(next==0L || offset<0L) return null
        val base=pictures.startUs+offset
        var n=0
        while(n<96 && n<next) {
            val time=pts[((next-n-1) and 127L).toInt()]
            if(time<base)break
            if(time>=base+RecoveryPictures.GROUP_US)return null
            n++
        }
        if(!pictures.closedPrefix(n))return null
        for(i in 0 until n) if(pts[((next-n+i) and 127L).toInt()]!=
            base+pictures.order[i]*RecoveryPictures.STEP) return null
        return n
    }
}

/** Playback-looper receipts. Neither an elapsed deadline nor a planned PTS
 * is evidence that this output actually used a replacement sample. */
internal class RecoveryReceipts(private val fromUs:Long,val untilUs:Long) {
    private val status=ByteArray(96)
    private fun index(ptsUs:Long):Int? {
        if(ptsUs !in fromUs until untilUs)return null
        val delta=ptsUs-fromUs
        if(delta%RecoveryPictures.STEP!=0L)return null
        return (delta/RecoveryPictures.STEP).toInt().takeIf { it in status.indices }
    }
    fun submitted(ptsUs:Long) { index(ptsUs)?.let { status[it]=1 } }
    fun decoded(ptsUs:Long) { index(ptsUs)?.let { if(status[it]==1.toByte())status[it]=2 } }
    fun renderable(ptsUs:Long):Boolean = index(ptsUs)?.let { status[it]==2.toByte() }==true
}
