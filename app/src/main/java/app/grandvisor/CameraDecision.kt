package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.tiled.ArchiveTimelineSearch
import app.grandvisor.tiled.RollingAtlasClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal enum class CameraPlaybackOwner(val wire: Long, val remote: Boolean = false) {
    OTHER(0), CLEAR_ATLAS(1), PROTECTED_ATLAS(2), GRANDVISOR_CAST(3, true), GOOGLE_CAST(4, true);

    companion object {
        fun resolve(handedOff: Boolean, receiverConnected: Boolean, paired: Boolean,
                    protectedAtlas: Boolean, clearAtlas: Boolean): CameraPlaybackOwner = when {
            handedOff && !receiverConnected -> OTHER
            handedOff && paired -> GRANDVISOR_CAST
            handedOff -> GOOGLE_CAST
            protectedAtlas -> PROTECTED_ATLAS
            clearAtlas -> CLEAR_ATLAS
            else -> OTHER
        }
    }
}

/** Both Rust decision and shadow event have room for 28 entries. The
 * queues may be unordered or overlap. Scan both without materialising
 * their union, keeping only the earliest distinct unread timestamps. */
internal fun cameraEntryTimes(clock:ArchiveStartupClock,start:Long,end:Long,
                              readyMs:Long = -1, speedMilli:Long = 0):LongArray {
    // Use the same strict media fence as Rust before truncating the
    // candidate list. An early, unread IDR can still be too soon to load.
    val position=ArchiveTimelineSearch.msToUs(clock.positionMs)
    val fence=if (readyMs in 0..300_000 && speedMilli in 1..8_000) {
        val cost=readyMs*speedMilli
        position.coerceAtMost(Long.MAX_VALUE-cost)+cost
    } else -1L
    val cuts=LongArray(28)
    var count=0
    fun include(times:List<Long>) {
        for (time in times) {
            if (time<start || time>=end || time<=fence || time<=clock.reservedThroughUs ||
                !ArchiveCameraChange.unread(time,clock.rendererReadUs)) continue
            if (count==cuts.size && time>=cuts.last()) continue
            val index=cuts.binarySearch(time,0,count)
            if (index>=0) continue
            val slot=index.inv()
            val last=minOf(count,cuts.lastIndex)
            if (slot<last) cuts.copyInto(cuts,slot+1,slot,last)
            cuts[slot]=time
            if (count<cuts.size) count++
        }
    }
    include(clock.queuedParentsUs)
    include(clock.queuedCutsUs)
    return if (count==cuts.size) cuts else cuts.copyOf(count)
}

/** Per playback owner. Selection is serialized by AppState. Media workers
 * can never revive a superseded edit or refresh its deadline on retry. */
internal class CameraDecision(
    private val reduce:(LongArray,LongArray)->Int = { state,event ->
        NativeSessionShadow.nativeCameraStep(1,state,event)
    }
) {
    // The Rust reducer owns the production record. These two arrays belong
    // to this owner. Worker callbacks and the playback looper serialize only
    // the bounded reducer step. No media work or telemetry runs under this lock.
    private var state=LongArray(48)
    private var candidate=LongArray(48)
    data class Terminal(val intent:Long,val epoch:Long,val plan:Long,val group:Long,
                        val publishedUs:Long,val verdict:Long,val submitted:Boolean)
    @Volatile var lastTerminal:Terminal?=null
        private set
    private fun freeze(request:Request, revisionSubmitted:Boolean = false) {
        lastTerminal=Terminal(request.id,request.epoch,state[6],state[14],state[30],state[11],
            revisionSubmitted || request.awaitingMotion())
    }
    private val event=LongArray(48)
    private fun transition(op:Long,id:Long,epoch:Long,signal:Long=0,priority:Int=0,
                           content:Long=0,mask:Long=0,route:Long=0,body:LongArray?=null,target:LongArray=state):Int {
        event.fill(0)
        val now=System.nanoTime()
        event[0]=op; event[1]=id; event[2]=epoch; event[3]=id; event[4]=now
        if (op==1L) {
            event[5]=signal; event[6]=now; event[7]=now
            event[8]=if (priority==3) 1 else 2
            event[9]=mask; event[10]=route; event[11]=content
        }
        body?.copyInto(event,5)
        return try { reduce(target,event) }
            catch (_:LinkageError) { -1 }
    }
    @Volatile private var active:Request? = null
    // An arm is exclusive even when a retry selects the same parent and
    // cut. A delayed callback cannot consume an earlier reservation.
    @Volatile private var armed: Transfer? = null

    internal class RollingCut internal constructor(val publicationVersion: Long, val windowPositionMs: Long,
                                                   internal val reservation: Long)

    inner class Request(val content:Long, val epoch:Long, val signal:Long, val priority:Int, val id:Long, val deadline:Long,
                        val requiredMask:Long, val route:CameraPlaybackOwner,
                        val nativeActive:Boolean = false, val layoutOnly:Boolean = false) {
        // A completed watch can also mean retirement. Only a matched pair
        // of advancing local frames permits a post-motion quality change.
        @Volatile var matchedLocalFrames = false
            private set
        @Volatile private var committed=false
        private var observedRevision = -1L
        private var stagedNs = 0L
        private var revisionPending = false
        private var rollingCut: RollingCut? = null
        private var retiredSignal: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        internal fun noteCommit() { committed=true }
        fun awaitingMotion() = committed && current()
        // The renderer callback carries a submission, not proof of continuous
        // audio or physical display. Never upgrade it to a passing verdict.
        fun finishSubmission(firstNs:Long,secondNs:Long):Boolean = synchronized(this@CameraDecision) {
            if (!current() || !committed || firstNs<signal || secondNs<=firstNs || secondNs>System.nanoTime())
                return@synchronized false
            val result=transition(6,id,epoch,body=longArrayOf(firstNs,secondNs,requiredMask,0,0))
            if (result==0) {
                matchedLocalFrames = true
                freeze(this@Request)
                clearActive(this@Request)
            }
            result==0
        }

        // This only retires the coordinator's evidence after the reader
        // committed. The installed atlas and its decoder have separate owners.
        fun retireSubmission() = synchronized(this@CameraDecision) {
            if (awaitingMotion()) invalidate()
        }

        fun rollingReadMask(feedCount: Int, programme: Int): Long? = synchronized(this@CameraDecision) {
            if (!current() || route != CameraPlaybackOwner.PROTECTED_ATLAS || layoutOnly ||
                rollingCut != null || revisionPending || feedCount !in 2..8 || programme !in 0 until feedCount ||
                requiredMask <= 0 || requiredMask ushr feedCount != 0L || requiredMask and (1L shl programme) != 0L)
                return@synchronized null
            if (nativeActive) {
                if (transition(14L, id, epoch, body = longArrayOf(feedCount.toLong(), programme.toLong())) != 0)
                    return@synchronized null
                state[37]
            } else {
                if (state[35] != 0L && (state[35] != feedCount.toLong() || state[36] != programme.toLong()))
                    return@synchronized null
                val first = java.lang.Long.lowestOneBit(requiredMask)
                val second = java.lang.Long.lowestOneBit(requiredMask xor first)
                state[35] = feedCount.toLong()
                state[36] = programme.toLong()
                (1L shl programme) or first or second
            }
        }

        fun planRollingCut(version: Long, positionMs: Long, offsetMs: Long, durationMs: Long): RollingCut? =
            synchronized(this@CameraDecision) {
                if (!current() || route != CameraPlaybackOwner.PROTECTED_ATLAS || layoutOnly || revisionPending ||
                    version <= 0 || positionMs > Long.MAX_VALUE / 1000L) return@synchronized null
                if (nativeActive) {
                    if (transition(13L, id, epoch, body = longArrayOf(version, positionMs, offsetMs, durationMs)) != 0)
                        return@synchronized null
                    RollingCut(version, state[24] / 1000L, state[34])
                } else {
                    val relative = RollingAtlasClock.windowPosition(positionMs, offsetMs, durationMs)
                        ?: return@synchronized null
                    RollingCut(version, relative, 0L)
                }.also { rollingCut = it }
            }

        fun ownsRollingCut(cut: RollingCut?, version: Long): Boolean = synchronized(this@CameraDecision) {
            current() && !revisionPending && cut != null && rollingCut === cut &&
                cut.publicationVersion == version
        }

        fun stageRevision(revision:Long, remote:Boolean, stagedAt:Long = System.nanoTime()):Boolean =
            stageRevision(revision, remote, stagedAt, null, null)

        fun stageRollingRevision(revision: Long, cut: RollingCut, version: Long): Boolean =
            stageRevision(revision, false, System.nanoTime(), cut, version)

        private fun stageRevision(revision: Long, remote: Boolean, stagedAt: Long,
                                  cut: RollingCut?, version: Long?): Boolean =
            synchronized(this@CameraDecision) {
                if (!current() || revision <= 0L || revision <= observedRevision ||
                    route == CameraPlaybackOwner.OTHER || remote != route.remote ||
                    stagedAt < stagedNs || stagedAt !in signal..System.nanoTime() ||
                    rollingCut !== cut || cut?.publicationVersion != version) return@synchronized false
                if (nativeActive && transition(9L,id,epoch,
                        body=longArrayOf(route.wire,revision,content,requiredMask,stagedAt,
                            version ?: 0L, cut?.reservation ?: 0L)) != 0) {
                    return@synchronized false
                }
                observedRevision = revision
                stagedNs = stagedAt
                revisionPending = true
                true
            }

        // A failed send withdraws this revision. The same intent may stage
        // a newer one under its original deadline and revision high-water mark.
        fun withdrawRevision(revision: Long, remote: Boolean): Boolean = synchronized(this@CameraDecision) {
            if (!current() || !revisionPending || revision != observedRevision || remote != route.remote)
                return@synchronized false
            if (nativeActive && transition(12L,id,epoch,
                    body=longArrayOf(route.wire,revision,content,requiredMask)) != 0) return@synchronized false
            revisionPending = false
            true
        }

        // An exact local swap or sender-side receipt carries the caller's
        // monotonic timestamp. Receiver timestamps belong to a different clock.
        fun finishRevision(revision: Long, remote: Boolean, observedNs: Long): Boolean = synchronized(this@CameraDecision) {
            if (!current() || !revisionPending || revision != observedRevision || remote != route.remote ||
                observedNs !in stagedNs..System.nanoTime()) return@synchronized false
            if (nativeActive && transition(10L,id,epoch,
                    body=longArrayOf(route.wire,revision,content,requiredMask,observedNs)) != 0) {
                return@synchronized false
            }
            freeze(this@Request,revisionSubmitted=true)
            armed = null
            clearActive(this@Request)
            true
        }
        // A timed-out picture receipt revokes attribution only. It cannot
        // release a decoder, cancel a transfer or retire a subsequent edit.
        fun retireRevision(revision: Long, remote: Boolean): Boolean = synchronized(this@CameraDecision) {
            if (!current() || revision <= 0L || revision != observedRevision || remote != route.remote)
                return@synchronized false
            if (nativeActive) {
                if (transition(11L, id, epoch, body = longArrayOf(route.wire, revision, content, requiredMask)) != 0)
                    return@synchronized false
                freeze(this@Request)
                armed = null
                clearActive(this@Request)
            } else invalidate()
            true
        }
        /** A local candidate that never staged an output owns only its intent. */
        fun retireUnstagedProtectedEdit(): Boolean = synchronized(this@CameraDecision) {
            if (!current() || route != CameraPlaybackOwner.PROTECTED_ATLAS || layoutOnly ||
                observedRevision > 0L || committed) return@synchronized false
            invalidate()
            true
        }

        fun retireUnstagedPublication(): Boolean = synchronized(this@CameraDecision) {
            if (!current() || !route.remote || observedRevision > 0L || committed) return@synchronized false
            invalidate()
            true
        }
        // Layout observers can finish after an unrelated camera edit has begun.
        // A zero lane mask alone is insufficient: removals can also have one.
        fun retireLayout() = synchronized(this@CameraDecision) {
            if (layoutOnly && current()) invalidate()
        }
        fun current() = active === this
        suspend fun awaitRetirement() {
            val signal = synchronized(this@CameraDecision) {
                if (!current()) return
                retiredSignal ?: kotlinx.coroutines.CompletableDeferred<Unit>().also { retiredSignal = it }
            }
            signal.await()
        }

        /** Limit retirement cancellation to a private preflight read. The
         * listener ends before the candidate can be installed. */
        suspend fun <T> readWhileCurrent(read: suspend () -> T): T = coroutineScope {
            fun retired() = CancellationException("Camera preparation request retired")
            if (!current()) throw retired()
            val pending = async(start = CoroutineStart.LAZY) {
                if (!current()) throw retired()
                read()
            }
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitRetirement()
                // Retirement can resume this on the playback looper while
                // the coordinator is still installing the next request.
                yield()
                pending.cancel(retired())
            }
            try {
                pending.await().also { if (!current()) throw retired() }
            } finally {
                watcher.cancel()
            }
        }

        internal fun notifyRetired() {
            retiredSignal?.complete(Unit)
        }
        fun snapshot(epoch:Long, authorised:Boolean, decoders:Int, heat:Int, pressure:Boolean) =
            Snapshot(this,epoch,authorised,decoders,heat,pressure)
    }
    fun higherPriorityPending(content:Long, epoch:Long, priority:Int, nowNs:Long = System.nanoTime()):Boolean =
        current(content,epoch)?.let { it.priority > priority && nowNs < it.deadline } == true

    @Synchronized fun begin(content:Long,epoch:Long,signal:Long,priority:Int,mask:Long=0,
                            route:CameraPlaybackOwner=CameraPlaybackOwner.OTHER,
                            layoutOnly:Boolean=false):Boolean {
        if (layoutOnly && (mask != 0L || priority != 2 || active?.layoutOnly == false)) return false
        if (higherPriorityPending(content,epoch,priority)) return false
        if (epoch<0 || signal<=0 || signal>System.nanoTime() || priority !in 2..3 ||
            mask !in 0L..1023L) return false
        // Prepare on an unowned row. A rejected BEGIN must not retire the
        // committed reader or cancel the outstanding manual transfer.
        val id=serial.incrementAndGet()
        candidate.fill(0)
        val status=transition(1,id,epoch,signal,priority,content,mask,route.wire,target=candidate)
        if (status>0) return false
        if (status==0 && (candidate[1]!=epoch || candidate[2]!=id || candidate[3]!=signal ||
                candidate[4]!=signal.coerceAtMost(Long.MAX_VALUE-700_000_000L)+700_000_000L)) return false
        if (status<0) {
            candidate.fill(0)
            candidate[14]=-1
            candidate[30]=-1
        }
        invalidate()
        val retired=state
        state=candidate
        candidate=retired
        active=Request(content,epoch,signal,priority,id,
            signal.coerceAtMost(Long.MAX_VALUE-700_000_000L)+700_000_000L,mask,route,status==0,layoutOnly)
        return true
    }
    fun current(content:Long,epoch:Long) = active?.takeIf { it.content==content && it.epoch==epoch }
    private fun clearActive(request: Request) {
        active = null
        request.notifyRetired()
    }

    /** A handoff can complete without a seek or an epoch change. Keep
     * a request already created on the destination, if one exists. */
    @Synchronized fun retireDepartingOutput(remote: Boolean): Request? {
        val previous = active?.takeIf { it.route.remote == remote } ?: return null
        invalidate()
        return previous
    }

    @Synchronized fun invalidate() {
        val previous=active ?: return
        armed = null
        if (transition(7,previous.id,previous.epoch)!=0) state[11]=0
        freeze(previous)
        clearActive(previous)
    }

    // Bind callbacks to the exact plan that opened their parent. A retry
    // can use the same group number, so the group alone is insufficient.
    inner class Transfer internal constructor(private val request:Request,val group:Int,private val version:Long,
                                             private val armedUs:Long? = null,
                                             val networkRead: NetworkRead? = null) {
        internal fun issuedTo(owner:Request) = request === owner
        internal fun belongsTo(owner:Request) = issuedTo(owner) && request.current() &&
            state[6]==version && state[14]==group.toLong()
        // Storage publication uses the cache's lock. Only currentFor and
        // claimIfCurrent can authorize a reader to consume this reservation.
        internal fun ownsArmForPublication() = armed === this
        fun currentFor(group:Int,cutUs:Long):Boolean = synchronized(this@CameraDecision) {
            armed === this && this.group == group && armedUs == cutUs && belongsTo(request) && state[5] == 4L
        }

        // Only a reader ownership mutation may run here, never a network or
        // decoder operation. Serialize that mutation with begin/invalidate.
        fun claimIfCurrent(group:Int,cutUs:Long,action:()->Unit):Boolean = synchronized(this@CameraDecision) {
            if (!currentFor(group,cutUs)) return@synchronized false
            action()
            true
        }

        private fun send(op:Long,vararg args:Long):Boolean = synchronized(this@CameraDecision) {
            request.current() && state[6]==version && state[14]==group.toLong() &&
                transition(op,request.id,request.epoch,body=longArrayOf(group.toLong(),version,*args))==0
        }
        fun received(lane:Int,cached:Boolean,joined:Boolean,bytes:Int)=
            send(4,lane.toLong(),when { cached->2L; joined->3L; else->1L },bytes.toLong())
        fun usable()=send(5,1)
        fun staged()=send(5,2)
        fun submitted(cutUs:Long) = synchronized(this@CameraDecision) {
            // A concurrent finish or supersession must see both fields together.
            (if (armedUs == null) armed == null else currentFor(group,cutUs)) &&
                send(8,cutUs,1).also { if (it) { request.noteCommit(); armed = null } }
        }
    }

    data class Result(val acquisition:Long,val entryUs:Long,val flags:Long)
    data class NetworkRead(val traceIntent:Long,val group:Int,val lane:Int,val requestId:Long,val bytes:Int,
                           val prefix:Boolean = false)
    data class LaneReceipt(val cached:Boolean,val joined:Boolean,val bytes:Int,val networkRead:NetworkRead?=null)
    inner class Snapshot(private val request:Request, private val epoch:Long, private val authorised:Boolean,
                         private val decoders:Int, private val heat:Int, private val pressure:Boolean) {
        // A retry or earlier verified cut can select a different parent than
        // the startup probe. Bind the original intent to the actual lease,
        // without treating a cache lookup as a second network delivery.
        fun armVerified(group:Int,cutUs:Long,endUs:Long,clock:ArchiveStartupClock,
                        lanes:List<LaneReceipt>?,original:Transfer?):Transfer? = synchronized(this@CameraDecision) {
            if (request.route != CameraPlaybackOwner.CLEAR_ATLAS || !authorised || decoders!=1 || request.epoch!=epoch || !request.current() ||
                !clock.upcomingCameraChange || !clock.advancing || clock.rendererReadUs<0 ||
                cutUs<=clock.rendererReadUs || cutUs>=endUs || cutUs<=clock.reservedThroughUs ||
                cutUs<=ArchiveTimelineSearch.msToUs(clock.positionMs)) return@synchronized null
            if (original != null && (original.group != group || !original.issuedTo(request)))
                return@synchronized null
            fun bind(): Transfer {
                val lane = request.requiredMask.takeIf { java.lang.Long.bitCount(it) == 1 }
                    ?.let(java.lang.Long::numberOfTrailingZeros)
                val receipt = lane?.let { lanes?.getOrNull(it) }
                val read = receipt?.networkRead?.takeIf {
                    !receipt.cached && !receipt.joined && it.group == group && it.lane == lane &&
                        it.bytes == receipt.bytes
                }
                return Transfer(request,group,state[6],cutUs,read).also { armed = it }
            }
            // Streamed prefixes have no indexed parent. Keep only their
            // original transfer. Never synthesize a lane from queue state.
            if (lanes==null) return@synchronized original?.takeIf {
                it.group==group && it.belongsTo(request) && state[5]==4L && state[7]==cutUs
            }?.let { bind() }
            if (lanes.size !in 1..10 || request.requiredMask ushr lanes.size != 0L ||
                lanes.any { it.bytes<=0 }) return@synchronized null
            // Rust preserves lane origins on a same-group retry. A conflict
            // cannot be attributed to the same publication.
            val same = state[14]==group.toLong()
            if (same && lanes.indices.any { i ->
                    val existing=state[33+i]
                    val lane=lanes[i]
                    existing!=0L && existing!=when { lane.cached -> 2L; lane.joined -> 3L; else -> 1L }
                }) return@synchronized null
            if (original?.belongsTo(request) == true && same && state[5] == 4L && state[7] == cutUs &&
                lanes.indices.all { state[33+it] != 0L }) return@synchronized bind()
            // A verified boundary has already paid for acquisition and assembly.
            // A retained indexed parent may outlive a later plan for the same
            // intent. Reissue its claim from the immutable lane receipts.
            val transfer=planTransfer(group,clock,cutUs,endUs,1,0,0,true,0L) ?: return@synchronized null
            if (state[7]!=cutUs) return@synchronized null
            for ((i,lane) in lanes.withIndex()) {
                if (state[33+i]==0L && !transfer.received(i,lane.cached,lane.joined,lane.bytes))
                    return@synchronized null
            }
            if (!transfer.usable() || !transfer.staged()) return@synchronized null
            bind()
        }

        fun acquire(group:Int,clock:ArchiveStartupClock,start:Long,end:Long,workers:Int,busy:Int,
                    readMs:Long,measured:Boolean):Transfer? =
            planTransfer(group,clock,start,end,workers,busy,readMs,measured,ArchiveCameraChange.QUEUE_LEAD_MS)

        private fun planTransfer(group:Int,clock:ArchiveStartupClock,start:Long,end:Long,workers:Int,busy:Int,
                                 readMs:Long,measured:Boolean,lead:Long):Transfer? {
            if (request.route != CameraPlaybackOwner.CLEAR_ATLAS || !request.current() || !authorised ||
                request.epoch!=epoch || !clock.upcomingCameraChange ||
                !clock.advancing || group<0 || clock.rendererReadUs<0 || clock.positionMs<0) return null
            val speed=kotlin.math.ceil(clock.speed.toDouble()*1000).toLong()
            val estimate=readMs.coerceIn(-1,120000)
            val cuts=cameraEntryTimes(clock,start,end,estimate.coerceAtLeast(0)+lead,speed)
            val buffer=clock.programmeBufferMs ?: -1L
            val forecast=longArrayOf(group.toLong(),ArchiveTimelineSearch.msToUs(clock.positionMs),speed,
                clock.rendererReadUs,buffer,workers.toLong(),busy.toLong(),estimate,0,0,lead,
                PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong(),0,if (measured) 1 else 0,cuts.size.toLong(),*cuts)
            return synchronized(this@CameraDecision) {
                if (!request.current() || transition(2,request.id,epoch,body=longArrayOf(buffer,heat.toLong(),
                    decoders.toLong(),if (pressure) 0 else 1))!=0 ||
                    transition(3,request.id,epoch,body=forecast)!=0) null
                else Transfer(request,group,state[6]).also { armed = null }
            }
        }

        fun plan(clock:ArchiveStartupClock,start:Long,end:Long,workers:Int,resident:Boolean,estimate:Long,
                 invoke:(LongArray,LongArray)->Int = native):Result? {
            val live=active ?: return null
            if (request.route != CameraPlaybackOwner.CLEAR_ATLAS || live!==request || epoch!=request.epoch || !authorised || !clock.advancing ||
                clock.rendererReadUs<0 || clock.positionMs<0 || !clock.upcomingCameraChange) return null
            val ready=if (estimate in 1..119650 || resident && estimate==0L)
                estimate+ArchiveCameraChange.QUEUE_LEAD_MS else -1L
            val speedMilli=kotlin.math.ceil(clock.speed.toDouble()*1000).toLong()
            val cuts=cameraEntryTimes(clock,start,end,ready,speedMilli)
            val owner=request.id
            val mode=if (resident) 1L else 4L
            val input=longArrayOf(1,owner,request.epoch,request.id,owner,epoch,live.id,
                request.signal,request.deadline,System.nanoTime(),request.priority.toLong(),live.priority.toLong(),
                1,decoders.toLong(),clock.programmeBufferMs ?: -1L,PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong(),
                heat.toLong(),if (pressure) 0 else 1,workers.toLong(),mode,
                ArchiveTimelineSearch.msToUs(clock.positionMs),clock.rendererReadUs,
                ready,speedMilli,*cuts)
            val out=LongArray(8)
            val status=try { invoke(input,out) } catch (_:LinkageError) { return null }
            if (status!=0 || !request.current() || out[0]!=owner || out[1]!=epoch || out[2]!=request.id ||
                out[3]!=request.deadline || out[4]!=request.priority.toLong() ||
                out[5]!=0L && out[5]!=mode || out[6]!=-1L && (out[5]==0L || cuts.binarySearch(out[6])<0)) return null
            return Result(out[5],out[6],out[7])
        }
    }
    enum class ReadPriority(val code: Long) { SPECULATIVE(1), DIRECTOR(2), MANUAL(3) }

    companion object {
        private val serial=AtomicLong()
        private fun policy(op:Int,a:Long,b:Long=0,c:Long=0,d:Long=0,e:Long=0):Long? = try {
            NativeSessionShadow.nativeCameraPolicy(1,op,a,b,c,d,e).takeIf { it>=0 }
        } catch (_:LinkageError) { null }

        // Keep the reference implementation for host JVMs and unsupported
        // ABIs. Never apply it after a valid native refusal.
        enum class Splice(val code:Int) {
            ARM(7), CLAIM(8), REVEAL(9), SUBMIT(10), PUBLISH(11), CANCEL(12), RETIRE(13)
        }
        fun permits(op:Splice,phase:Long,b:Long=0,c:Long=0,d:Long=0,e:Long=0):Boolean {
            policy(op.code,phase,b,c,d,e)?.let { return it==1L }
            return when (op) {
                Splice.ARM -> phase==0L && b>c && b<d && e>0
                Splice.CLAIM -> phase==1L && b==c && d==e
                Splice.REVEAL -> phase==3L && b>d && b>=0 && b<c && e==0L
                Splice.SUBMIT -> phase==3L && b>=c && b<d && e==1L
                Splice.PUBLISH -> phase==4L && b>=0 && b<c
                Splice.CANCEL -> phase==1L
                Splice.RETIRE -> phase in 2L..4L
            }
        }

        fun receiverBudget(received:Long,now:Long,cap:Long)=policy(14,received,now,cap)
        fun receiverWait(target:Long,position:Long,dispatch:Long,pcmUs:Long,cap:Long)=
            policy(15,target,position,dispatch,pcmUs,cap)
        fun receiverReady(buffer:Long,cut:Long,dispatch:Long)=
            policy(16,buffer,cut,dispatch,PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong())?.let { it==1L }
        fun batch(count:Int)=policy(1,count.toLong())
        fun readOrder(priority: ReadPriority, startedMs: Long, budgetMs: Long): Long {
            val maxDeadline = (1L shl 61) - 1
            val start = startedMs.coerceIn(0L, maxDeadline)
            val deadline = start + budgetMs.coerceIn(0L, maxDeadline - start)
            return policy(20,priority.code,deadline) ?: (((3L - priority.code) shl 61) or deadline)
        }
        fun acquisition(hit:Boolean,joined:Boolean,room:Int,automatic:Boolean,manualPending:Boolean):Int {
            val mode=policy(2,if(hit) 1 else 0,if(joined) 1 else 0,room.toLong(),
                if(automatic) 2 else 3,if(manualPending) 3 else 0)
            return mode?.toInt() ?: when {
                hit -> 1
                joined -> 2
                room<=0 || automatic && manualPending -> 0
                else -> 4
            }
        }
        fun forecast(feeds:Int,hits:Int,workers:Int,read:Long)=
            policy(3,feeds.toLong(),hits.toLong(),workers.toLong(),read)
        fun predecessor(remaining:Long,read:Long,lanes:Int,hasNext:Boolean)=
            policy(4,remaining,read,lanes.toLong(),if(hasNext) 1 else 0)?.let { it==1L }
        fun replace(automatic:Boolean,previous:Boolean?)=
            policy(5,if(automatic) 2 else 3,when(previous) { true->2; false->3; null->0 })
                ?.let { it==1L } ?: (!automatic || previous!=false)
        fun workers(capacity:Int,left:Long,competing:Int,feeds:Int,read:Long)=
            policy(6,capacity.toLong(),left,competing.toLong(),feeds.toLong(),read)?.toInt()
        private val native:(LongArray,LongArray)->Int = { input,out ->
            NativeSessionShadow.nativeCameraDecision(1,input,out)
        }
        fun foregroundLimit(limit:Int,reserve:Long,reads:Int,constrained:Boolean,thermal:Int) =
            policy(19,limit.toLong(),reserve,reads.toLong(),if (constrained) 1 else 0,thermal.toLong())
                ?.takeIf { it <= limit }?.toInt()
        fun publishedSlots(reserve:Long?, constrained:Boolean, fast:Boolean, preparing:Int):Int =
            policy(18,reserve ?: -1,if (constrained) 1 else 0,if (fast) 1 else 0,preparing.toLong())
                ?.takeIf { it in 1..3 }?.toInt() ?: when {
                    constrained -> 1
                    fast && (reserve ?: 0L)>=8000L && preparing==0 -> 3
                    else -> 2
                }

        fun measuredSlots(reserve:Long, readMs:Long, constrained:Boolean, thermal:Int):Int? =
            policy(17,reserve,PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong(),readMs,
                if (constrained) 1 else 0,thermal.toLong())?.takeIf { it<=3 }?.toInt()

        fun slots(reserve:Long,constrained:Boolean,preparing:Int):Int? = try {
            NativeSessionShadow.nativeCameraSlots(1,reserve,PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong(),
                if (constrained) 1 else 0,preparing).takeIf { it in 0..3 }
        } catch (_:LinkageError) { null }

        // Null means no native ABI or a proof set outside the bounded ABI.
        // A successful empty ranking is final and never triggers a second plan.
        fun rank(times:LongArray,fence:Long,end:Long):Boolean = try {
            NativeSessionShadow.nativeCameraEntries(1,fence,end,times)==0
        } catch (_:LinkageError) { false }
    }
}
