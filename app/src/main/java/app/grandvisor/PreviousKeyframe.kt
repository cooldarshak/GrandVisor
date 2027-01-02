package app.grandvisor

import android.util.Log
import app.grandvisor.tiled.ArchiveFragmentLease
import app.grandvisor.tiled.ArchiveGop
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.HevcCatchUpProof
import app.grandvisor.tiled.HevcClearCmafGridComposer
import java.nio.ByteBuffer
import java.lang.ref.WeakReference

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
    (next.size == previous.size + 1 || director && next.size <= 10 && next.size == previous.size + 2) &&
    previous.all { (label, dimensions) -> next[label] == dimensions }

/** Large additions need health evidence from the current visible scene. */
internal fun largePairReady(previous: Int, next: Int, reserveMs: Long, sustained: Boolean): Boolean =
    next - previous != 2 || next <= 8 || next <= 10 && reserveMs >= 12_000L && sustained

/** The worker and the loader can arrive in either order. A speculative
 * result never grants the decoder permission to change its input. Neither
 * identity keeps an evicted fragment alive after its lease is closed. */
internal class RecoveryParents(val epoch: Long, normal: Any, previous: Any) {
    private val candidate = WeakReference(normal)
    private val prefix = WeakReference(previous)
    fun matches(other: RecoveryParents): Boolean =
        epoch == other.epoch && candidate.get()?.let { it === other.candidate.get() } == true &&
            prefix.get()?.let { it === other.prefix.get() } == true
}

/** One already indexed predecessor on the pending clear session. The
 * loader gets the exact immutable lease and index even if its cache entry
 * has since been retired. Calls are serialized by the session's cache lock. */
internal class RecoveryPredecessor(private val nowMs: () -> Long) {
    class Proof(val lease: ArchiveFragmentLease, val index: List<ArchiveGop>) : AutoCloseable {
        override fun close() = lease.close()
    }
    private data class Entry(val successor: Int, val cutUs: Long, val epoch: Long, val network: Any,
                             val expiresMs: Long, val proof: Proof, val claimed: Boolean = false)
    private var entry: Entry? = null
    val holding get() = entry != null

    fun install(successor: Int, cutUs: Long, epoch: Long, network: Any, lease: ArchiveFragmentLease,
                index: List<ArchiveGop>): Boolean {
        if (successor <= 0 || cutUs < RecoveryPictures.GROUP_US ||
            lease.size !in 1..MAX_PARENT_BYTES ||
            index.count { it.endUs == cutUs && cutUs - it.startUs == RecoveryPictures.GROUP_US } != 1)
            return false
        clear()
        entry = Entry(successor, cutUs, epoch, network, nowMs() + TTL_MS, Proof(lease, index))
        return true
    }

    fun expire(epoch: Long, network: Any?) {
        val current = entry ?: return
        if (nowMs() >= current.expiresMs || current.epoch != epoch || current.network != network)
            clear()
    }

    fun identity(successor: Int, cutUs: Long, epoch: Long, network: Any?): Any? =
        match(successor, cutUs, epoch, network)?.proof?.lease?.storageIdentity

    // Transfer the live proof from preflight to the matching commit. A
    // queued loader gets its own bounded window, even when preflight used
    // most of the original TTL. Retries cannot keep extending this lease.
    fun claim(successor: Int, cutUs: Long, epoch: Long, network: Any?): Boolean {
        val active = match(successor, cutUs, epoch, network) ?: return false
        if (!active.claimed) entry = active.copy(expiresMs = nowMs() + TTL_MS, claimed = true)
        return true
    }

    /** A fresh cut can move after preflight. Rebind only to an exact,
     * already indexed resident parent, after releasing the stale lease. */
    fun claimOrPin(successor: Int, cutUs: Long, epoch: Long, network: Any, open: () -> Proof?): Boolean {
        if (claim(successor, cutUs, epoch, network)) return true
        clear()
        val prior = open() ?: return false
        if (!install(successor, cutUs, epoch, network, prior.lease, prior.index)) {
            prior.close()
            return false
        }
        return claim(successor, cutUs, epoch, network)
    }

    fun borrow(successor: Int, cutUs: Long, epoch: Long, network: Any?,
               open: (Any) -> ArchiveFragmentLease?): Proof? {
        val current = match(successor, cutUs, epoch, network) ?: return null
        val lease = open(current.proof.lease.storageIdentity) ?: return null
        return Proof(lease, current.proof.index)
    }

    fun take(successor: Int, cutUs: Long, epoch: Long, network: Any?): Proof? {
        val match = match(successor, cutUs, epoch, network) ?: return null
        entry = null
        return match.proof
    }

    private fun match(successor: Int, cutUs: Long, epoch: Long, network: Any?): Entry? {
        expire(epoch, network)
        return entry?.takeIf { it.successor == successor && it.cutUs == cutUs }
    }

    fun clear() {
        val current = entry
        entry = null
        current?.proof?.close()
    }

    private companion object {
        const val TTL_MS = 4_000L
        // One complete indexed parent and no duplicate media allocation.
        const val MAX_PARENT_BYTES = 24 * 1024 * 1024
    }
}

internal class RecoveryProofGate<T : Any> {
    enum class Action { BUILD, JOIN, STALE }
    private var owner: RecoveryParents? = null
    private var opened = false
    private var retired = false
    private var result: T? = null
    val ready: T? get() = if (opened && !retired) result else null

    // All access is serialized by the request, never around the actual proof.
    fun enter(key: RecoveryParents, loader: Boolean): Action {
        if (retired) return Action.STALE
        val running = owner
        if (running != null && !running.matches(key)) {
            if (loader) retire()
            return Action.STALE
        }
        if (loader) opened = true
        if (running != null) return Action.JOIN
        owner = key
        return Action.BUILD
    }

    fun finish(value: T): Boolean {
        if (retired || owner == null) return false
        result = value
        return true
    }

    fun retire() {
        retired = true
        owner = null
        result = null
    }
}

/** Preserve the deepest failed guard on a normal swap. A later input
 * poll can see an open B-picture prefix, or be too near the normal cut.
 * Neither explains why an earlier complete prefix could not be used. */
internal fun recoveryBlock(previous: String, current: String): String {
    fun depth(stage: String) = when (stage) {
        "FENCE_OR_PRESSURE", "ACCESS_UNIT_SIZE" -> 5
        "BURST_HEADROOM" -> 4
        "FORMAT_BARRIER", "RENDERER_INACTIVE", "RESERVE_GAP", "RESERVE_POSITION" -> 3
        "RESERVE_SHORT", "NORMAL_CUT_NEAR" -> 2
        "NO_CONTIGUOUS_PREFIX" -> 1
        else -> 0
    }
    return if (depth(previous) > depth(current)) previous else current
}

/** A single camera edit. Only clear composed video reaches this loader.
 * Retain the normal read at cutUs. Use only retained bytes here. Never block the Media3 loader on a network read. */
internal class CatchUpRequest(
    val source: HevcArchiveVodSession, val group:Int, val cutUs:Long,
    val edit: RecoveryEdit = RecoveryEdit.COMPARISON,
    val commit:(Long)->Boolean,
) {
    private val proofGate = RecoveryProofGate<RecoveryPictures>()
    @Volatile var plan: RecoveryPictures? = null
        private set
    // The codec never writes the loader's terminal result. A late poll
    // cannot erase a failed proof, even if the worker retired concurrently.
    @Volatile private var recorded = "AWAITING_PARENT"
    @Volatile private var blocker: String? = null
    val outcome: String get() = when (val stage = recorded) {
        "PREPARED", "BURST_HEADROOM" -> blocker ?: stage
        else -> stage
    }
    private var proofDeclined = false
    @Volatile var maxReady = 0
    @Volatile var swapUs = -1L
    @Volatile var savedUs = 0L
    @Volatile var maskCount = 0
    // An outstanding proof authorizes only a short head start on ordinary
    // incumbent output. It cannot insert or replace a picture. The worker
    // and loader share one expiry even if their order is reversed.
    private val armedNs = System.nanoTime()
    @Volatile private var retired = false
    fun stagingReserve() = !retired && plan == null && swapUs < 0L && savedUs == 0L &&
        System.nanoTime() - armedNs in 0L..85_000_000L
    var stagedPackets = 0
    var burstLogged=false
    // Playback thread only. One failed cover check can ask for up to three
    // additional ordinary packets, never count them as decoded pictures.
    var extraPackets = 0

    // The adapter retains its own Run until the next IDR. Do not keep the
    // reconstructed access units alive through the rest of the playback.
    @Synchronized fun releasePictures() {
        retired = true
        proofGate.retire()
        plan = null
    }

    fun record(stage:String,details:String="") {
        if (stage == "BURST_HEADROOM") blocked(stage)
        recorded = stage
        diagnostic(stage, details)
    }

    fun diagnostic(stage: String, details: String) {
        if (DiagnosticLogs.recording) Log.i("PitwallPlanT",
            "A7_CATCH_UP stage=$stage group=$group cutUs=$cutUs maxDecoded=$maxReady edit=$edit $details")
    }

    fun blocked(reason: String) {
        if (plan != null && swapUs < 0L && savedUs == 0L) blocker = recoveryBlock(outcome, reason)
    }

    // Multiple GOP opens can reach the same failed proof. Retire it once,
    // preserving the original cause and rejecting any racing worker result.
    @Synchronized private fun declineProof(reason: String, details: String = "") {
        if (proofDeclined) return
        proofDeclined = true
        releasePictures()
        if (swapUs < 0L && savedUs == 0L) record(reason, details)
    }

    fun unavailable(reason: String = "NO_PARENT") = declineProof("PREVIOUS_PARENT_UNAVAILABLE", "reason=$reason")

    fun prepare(pieces:List<ArchiveGop>,lease:ArchiveFragmentLease, key:RecoveryParents, loader:Boolean) {
        synchronized(this) {
            if (proofDeclined || swapUs >= 0 || savedUs != 0L) return
            when (proofGate.enter(key, loader)) {
                RecoveryProofGate.Action.JOIN -> {
                    plan = proofGate.ready
                    return
                }
                RecoveryProofGate.Action.STALE -> {
                    if (loader) declineProof("PARENT_CHANGED")
                    return
                }
                RecoveryProofGate.Action.BUILD -> Unit
            }
        }
        val previous = pieces.singleOrNull { it.endUs==cutUs }
            ?: return declineProof("NO_RETAINED_PREVIOUS")
        if (source.frameRate != 50.0) return declineProof("GOP_RATE","fps=${source.frameRate}")
        if (cutUs-previous.startUs != RecoveryPictures.GROUP_US)
            return declineProof("GOP_DURATION","durationUs=${cutUs-previous.startUs}")
        val runtime=Runtime.getRuntime()
        val room=runtime.maxMemory()-(runtime.totalMemory()-runtime.freeMemory())
        if (!RecoveryPictures.acceptSize(previous.size,room))
            return declineProof("GOP_SIZE","bytes=${previous.size} heapRoom=$room")
        val now=System.nanoTime()
        try {
            val fragment=ByteArray(previous.size)
            previous.read(lease,fragment,0,0,fragment.size)
            // Ask Rust to mark disposable pictures over the maximum hidden
            // prefix. The actual reveal can only shorten that prefix.
            val (init,proof)=source.inspectPrevious(key.epoch,previous,lease,fragment,this)
            val samples=proof.samples ?: return declineProof("RUST_REJECT",proof.reason)
            val sets=HevcClearCmafGridComposer.extractParameterSets(init,samples.first().nalLengthSize)
            val result=RecoveryPictures.build(previous.startUs,proof.media,samples,sets)
                ?: return declineProof("INVALID_PRELUDE")
            synchronized(this) {
                if (!proofGate.finish(result)) return
                record("PREPARED","bytes=${fragment.size} proofUs=${(System.nanoTime()-now)/1000} precomputed=${!loader} disposable=${samples.count{!it.keep}} ${proof.reason}")
                plan = proofGate.ready
            }
        } catch (e:Exception) {
            declineProof("PREPARE_DECLINED","cause=${e.javaClass.simpleName}")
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

    /** A request for two extra decoded pictures may end in the middle
     * of a three-picture reorder window. Only ask for a reachable closed
     * prefix, including any newly required references. This is a hint for
     * ordinary input pacing. The adapter must still see real decoded cover. */
    fun burstExtension(sent: Int, retained: Int, available: Int, gainUs: Long, rate: Double): Int {
        if (!closedPrefix(sent)) return 0
        val minimum = extraPackets(requiredReady(retained, rate), available, gainUs)
        if (minimum == 0) return 0
        var references = retained
        for (extra in 1..minOf(3, samples.size - sent)) {
            if (gainUs < MIN_GAIN_US + extra * STEP) break
            if (samples[sent + extra - 1].keep) references++
            if (extra < minimum || !closedPrefix(sent + extra)) continue
            val needed = requiredReady(references, rate) ?: break
            if (needed <= available + extra) return extra
        }
        return 0
    }

    /**
     * The existing decoder has already consumed [sent] incumbent inputs. Only
     * reissue a short suffix that still belongs to the adapter. Include every
     * newly visible non-reference picture and keep decode order intact. Charge
     * the entire burst against the shorter deadline, including reorder slack.
     */
    enum class QueueDecision {
        REPLACE, NO_OWNED_TAIL, OFF_CLOCK, OPEN_PREFIX, NO_OVERLAP, SHORT_LEAD, RESERVE, BURST_HEADROOM
    }

    class Schedule(val first: Int, val packets: List<Int>, val queue: QueueDecision)

    fun schedule(sent: Int, normal: List<Int>, normalLeadUs: Long, coverUs: Long,
                 lastOwnedUsBeforeBoundary: Long, rate: Double): Schedule {
        fun ordinary(reason: QueueDecision) = Schedule(sent, normal, reason)
        // #193 had a 140 ms owned tail with 300–320 ms of continuous
        // decoded output. Keep the ordinary six-frame path unchanged when
        // the extra runway or decoded coverage is absent.
        val overlapLimit = overlapLimit(normalLeadUs,coverUs)
        if (lastOwnedUsBeforeBoundary !in STEP until overlapLimit * STEP)
            return ordinary(QueueDecision.NO_OWNED_TAIL)
        if (lastOwnedUsBeforeBoundary % STEP != 0L) return ordinary(QueueDecision.OFF_CLOCK)
        if (!closedPrefix(sent)) return ordinary(QueueDecision.OPEN_PREFIX)
        val lastGap = (lastOwnedUsBeforeBoundary / STEP).toInt()
        var rejection = QueueDecision.NO_OVERLAP
        for (overlap in minOf(overlapLimit, sent - 1) downTo lastGap + 1) {
            val lead = normalLeadUs - overlap * STEP
            val blocked = when {
                lead < MIN_FRAMES * STEP -> QueueDecision.SHORT_LEAD
                lead > coverUs -> QueueDecision.RESERVE
                else -> null
            }
            if (blocked != null) {
                if (blocked.ordinal > rejection.ordinal) rejection = blocked
                continue
            }
            val first = sent - overlap
            // PTS can be reordered. A sample at decode index first-1 may
            // belong to the visible interval, so filter on the Rust PTS map.
            val packets = (0 until sent).filter { samples[it].keep || order[it] >= first }
            if (canFinish(lead, packets.size, rate)) return Schedule(first, packets, QueueDecision.REPLACE)
            rejection = QueueDecision.BURST_HEADROOM
        }
        return ordinary(rejection)
    }

    companion object {
        // Wide layouts can exceed 4 MiB per GOP. Budget input, optional
        // normalization and Annex B output before allocating the proof.
        fun acceptSize(size:Int,room:Long):Boolean = size in 1..(8 shl 20) &&
            (size<=(4 shl 20) || room >= (64L shl 20) + size*4L)

        const val MAX_OVERLAP = 6
        const val EXTENDED_OVERLAP = 10
        fun overlapLimit(leadUs: Long, coverUs: Long): Int =
            if (leadUs in 420_000L..520_000L && coverUs >= 300_000L) EXTENDED_OVERLAP else MAX_OVERLAP
        const val STEP = 20_000L
        const val GROUP_US = 96 * STEP
        const val MIN_FRAMES = 8
        const val MIN_GAIN_US = 160_000L
        // A large lead can put the last owned frame outside the replacement
        // window even when a normal burst fits. Poll only available output.
        fun reserveTarget(leadUs:Long, required:Int?):Int {
            val minimum = if (required!=null && leadUs>=required*STEP) required else DEFAULT_READY
            if (!CameraDeliveryPolicy.ADAPTIVE_RESERVE) return maxOf(DEFAULT_READY,minimum)
            val runway = ((leadUs.coerceIn(0L, GROUP_US)+STEP-1)/STEP).toInt()-MAX_OVERLAP
            return maxOf(DEFAULT_READY,minimum,runway).coerceAtMost(MAX_READY)
        }
        const val DEFAULT_READY = 12
        const val MAX_READY = 15

        // #178 pivots 64–82 retained 22–28 references. The normal 300 ms
        // input watermark only produced 10 decoded pictures at the first
        // admission check. Permit one reorder window while the proof runs.
        // Keep at least the existing minimum gain and a guard to the IDR.
        fun prefillPackets(toCutUs: Long, queuedLeadUs: Long): Int {
            if (toCutUs !in 240_001L..700_000L || queuedLeadUs !in 300_000L until 360_000L) return 0
            return ((360_000L - queuedLeadUs) / STEP).toInt().coerceIn(0, 3)
        }
        // Calendar time remaining before the first replacement picture.
        // The decoder needs the retained chain and headroom for output reordering.
        fun canFinish(leadUs:Long,units:Int,rate:Double):Boolean =
            leadUs in MIN_FRAMES*STEP..1_000_000L && units>0 && rate.isFinite() && rate>0 &&
                (units+5)*1_000_000.0 <= (leadUs-40_000L)*rate

        /** An unreachable chain cannot grow the queue. The actual available
         * count and lead are checked again, independently of this estimate. */
        fun requiredReady(units: Int, rate: Double): Int? {
            if (!canFinish(MAX_READY * STEP, units, rate)) return null
            return (MIN_FRAMES..MAX_READY).firstOrNull { canFinish(it * STEP, units, rate) }
        }

        fun extraPackets(need: Int?, available: Int, gainUs: Long): Int {
            if (need == null || available < MIN_FRAMES || need - available !in 1..3) return 0
            val extra = need - available
            return if (gainUs >= MIN_GAIN_US + extra * STEP) extra else 0
        }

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

/** Per decoder, in wall time. Two recent matching bursts may lower the
 * advertised capacity. An optimistic measurement can never raise it.
 * Timing includes the cost of submitting the hidden frames and polling
 * the first replacement, so this is a conservative pipeline observation. */
internal class RecoveryBurstRate {
    private var width = 0
    private var height = 0
    private var lastNs = 0L
    private var previous = 0.0
    private var latest = 0.0

    fun clear() { latest = 0.0; previous = 0.0; lastNs = 0L }

    private fun current(w: Int, h: Int, nowNs: Long) =
        w == width && h == height && latest > 0.0 && nowNs - lastNs in 0L..30_000_000_000L

    fun observe(w: Int, h: Int, units: Int, elapsedNs: Long, nowNs: Long): Double? {
        if (w <= 0 || h <= 0 || units !in 1..96 || elapsedNs <= 0L) return null
        val rate = units * 1_000_000_000.0 / elapsedNs
        // A tiny prefix is dominated by startup/reorder latency.
        if (units >= 8) {
            previous = if (current(w, h, nowNs)) latest else 0.0
            latest = rate
            width = w
            height = h
            lastNs = nowNs
        }
        return rate
    }

    fun bounded(w: Int, h: Int, nowNs: Long, advertised: Double): Double =
        if (current(w, h, nowNs) && previous > 0) minOf(advertised, previous, latest) else advertised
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
    fun decoded(ptsUs:Long, replaced:Boolean=false) {
        index(ptsUs)?.let { if(status[it]==1.toByte()) status[it]=if (replaced) 3 else 2 }
    }
    fun renderable(ptsUs:Long):Boolean = index(ptsUs)?.let { status[it].toInt() >= 2 }==true
    // Only the private input that actually won an unreleased queue slot
    // carries this tag. The logical presentation clock never includes it.
    fun codecTimeUs(ptsUs:Long):Long =
        if (index(ptsUs)?.let { status[it] == 3.toByte() } == true) ptsUs + REPLACEMENT_TAG else ptsUs

    companion object { const val REPLACEMENT_TAG = 2L }
}
