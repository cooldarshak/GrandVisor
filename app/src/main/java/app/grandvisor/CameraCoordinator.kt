package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.tiled.ArchiveTimelineSearch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * A12 measurement phase. This adapter cannot fetch, publish, or touch a decoder.
 * Each edit has a new generation. Only bounded primitive snapshots go to JNI,
 * never an Android player, a URL, protected bytes or an authorisation token.
 * JNI and logging run serially off Main, outside the enqueue monitor.
 */
internal object CameraCoordinator {
    enum class Candidate { BASELINE, ENTRY, QUEUE, PROGRESSIVE, ADMISSION, REUSE, ACQUISITION }
    // The runner validates the actual playback owner on Main. A different
    // display, recording, network, entitlement or generation disarms that
    // selection permanently, even if the same content later reappears.
    internal class Gate {
        private data class Selection(val generation:Long,val content:Long,val candidate:Candidate,
                                     val valid:()->Boolean)
        private val counter=AtomicLong()
        @Volatile private var selected:Selection?=null
        @Synchronized fun select(candidate:Candidate,content:Long,valid:()->Boolean):Long {
            val token=counter.incrementAndGet()
            selected=if (candidate==Candidate.BASELINE) null else Selection(token,content,candidate,valid)
            return token
        }
        @Synchronized fun rollback(token:Long) {
            if (selected?.generation==token) selected=null
        }
        fun resolve(content:Long,local:Boolean):Pair<Long,Candidate>? {
            val item=selected ?: return null
            if ((!local && item.candidate!=Candidate.ACQUISITION) || item.content!=content || !item.valid()) {
                rollback(item.generation)
                return null
            }
            return (item.generation to item.candidate).takeIf { selected===item }
        }
        fun owns(token:Long)=selected?.generation==token
    }
    private val gate=Gate()
    // The arm lasts for the entire trial, including baseline and successive
    // edits after the first trace has finished. Only the runner releases it.
    @Volatile private var isolatedTrial = 0L
    @Synchronized fun select(candidate:Candidate,owner:Long,production:Boolean=false,valid:()->Boolean):Long {
        val token = gate.select(candidate,owner,valid)
        isolatedTrial = if (production) 0L else token
        return token
    }
    @Synchronized fun rollback(token:Long) {
        gate.rollback(token)
        if (isolatedTrial == token) isolatedTrial = 0L
    }
    internal fun productionCandidate(candidate:Candidate) = when (candidate) {
        Candidate.ACQUISITION, Candidate.REUSE, Candidate.ENTRY, Candidate.QUEUE -> true
        else -> false
    }
    // This only permits an optimization. The session still checks its own
    // generation, authenticated media, decoder frontier and audio reserve.
    fun permitted(trace:SelectionPresentationTrace?,candidate:Candidate):Boolean =
        if (isolatedTrial == 0L) productionCandidate(candidate) else enabled(trace,candidate)
    // Called from the selection handler on Main before a trace exists.
    @androidx.annotation.MainThread
    fun acquisition(content:Long):Boolean =
        isolatedTrial == 0L || DiagnosticLogs.recording && gate.resolve(content,true)?.second==Candidate.ACQUISITION
    @Synchronized fun enabled(trace:SelectionPresentationTrace?,candidate:Candidate):Boolean {
        val active=current ?: return false
        return active.trace===trace && !active.dropped && active.candidate==candidate &&
            gate.owns(active.gateToken) && DiagnosticLogs.recording
    }
    private const val WORDS = 48
    private val generation = AtomicLong()
    private val worker = ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
        ArrayBlockingQueue(128), { task -> Thread(task,"CameraShadow").apply { isDaemon=true } })
        .apply { allowCoreThreadTimeOut(true) }
    private val state = LongArray(WORDS)
    private val replay = CameraReplay()
    private class Owner(val trace:SelectionPresentationTrace, val epoch:Long, val labels:List<String>,
                        val clockKnown:Boolean) {
        val id = generation.incrementAndGet()
        var plan = 0L
        var group = -1
        @Volatile var dropped = false
        var gateToken=0L
        var candidate = Candidate.BASELINE
        val assembly = AtomicLong(-1L)
    }
    internal data class Plan(val owner:Long, val version:Long, val group:Int)
    private var current:Owner? = null

    // Enqueue only while synchronized. Never wait on a previous JNI call. If
    // evidence is lost, suppress this generation and reset at the next BEGIN.
    private fun Owner.send(op:Int, vararg body:Long, note:String="") {
        if (dropped) return
        val event = LongArray(WORDS)
        event[0]=op.toLong()
        event[1]=id
        event[2]=epoch
        event[3]=trace.id
        event[4]=System.nanoTime()
        body.copyInto(event,5)
        try {
            worker.execute {
                // The first intact request after a saturated queue owns
                // a clean snapshot. Never reuse a missing completion.
                if (op==1 && state[5]!=6L) state.fill(0)
                val start=System.nanoTime()
                replay.observe(event)
                val result = try {
                    NativeSessionShadow.nativeCameraStep(1,state,event)
                } catch (_: LinkageError) { -1 }
                val mismatch = replay.compare(event[0], result, state)
                if (DiagnosticLogs.recording) {
                    mismatch?.let {
                        A12Trace.event(event[3],"REDUCER_DIFFERENCE",event[4],
                            "op" to it.op,"word" to it.word.toLong(),"expected" to it.expected,"actual" to it.actual)
                    }
                    if (op == 6 || op == 7) A12Trace.event(event[3],"REDUCER_FINAL",event[4],
                        "firstOp" to (replay.first?.op ?: 0L),"reference" to replay.row[11],
                        "native" to state[11],"referenceUs" to replay.row[30],"nativeUs" to state[30])
                }
                if (result<0 || result>0 && op==1) {
                    dropped=true
                    gate.rollback(gateToken)
                }
                if (DiagnosticLogs.recording) A12Trace.event(event[3],"COORDINATOR",event[4],
                    "op" to event[0],"owner" to id,"epoch" to epoch,"result" to result.toLong(),
                    "phase" to state[5],"plan" to state[6],"cutUs" to state[7],"estimateMs" to state[8],
                    "projectedMs" to state[9],"flags" to state[10],"verdict" to state[11],
                    "group" to state[14],"received" to state[15],"deadlineNs" to state[4],
                    "publishedUs" to state[30],"skip" to state[44])
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "A12_COORDINATOR mode=SHADOW op=$op owner=$id epoch=$epoch trace=${event[3]} status=$result " +
                        "queueNs=${start-event[4]} phase=${state[5]} deadlineNs=${state[4]} plan=${state[6]} " +
                        "cutUs=${state[7]} estimateMs=${state[8]} minimumMs=${state[9]} flags=${state[10]} " +
                        "group=${state[14]} bytes=${state[15]} observed=${state[19]} previousCutUs=${state[23]} " +
                        "firstDifference=${replay.first} referenceVerdict=${replay.row[11]} referenceCutUs=${replay.row[30]} " +
                        "latestCommitNs=${state[45]} actualCutUs=${state[30]} verdict=${state[11]} $note")
            }
        } catch (_:RejectedExecutionException) {
            dropped=true
            gate.rollback(gateToken)
            A12Trace.event(trace.id,"COORDINATOR_SATURATED")
            android.util.Log.w("PitwallPlanT","A12_COORDINATOR mode=SHADOW owner=$id status=SATURATED")
        }
    }

    // The picker activation snapshot is attached after registration.
    // Do not restart the shadow deadline at Apply.
    internal fun pickerSignal(first:Long?,handler:Long?,trace:Long):Long? =
        first?.takeIf { it in 1..(handler ?: trace) } ?: handler

    fun begin(trace:SelectionPresentationTrace,epoch:Long,labels:List<String>,
              previous:List<String>,positionMs:Long,firstChoiceNs:Long?=null) {
        val arm=gate.resolve(trace.contentId,trace.route=="LOCAL_ATLAS")
        register(trace,epoch,labels,previous,positionMs,arm,firstChoiceNs)
    }

    @Synchronized private fun register(trace:SelectionPresentationTrace,epoch:Long,labels:List<String>,
                                      previous:List<String>,positionMs:Long,arm:Pair<Long,Candidate>?,firstChoiceNs:Long?) {
        if (current?.trace===trace) return
        current?.send(7,note="reason=SUPERSEDED")
        current=null
        if (labels.size !in 1..10) return
        val handler=trace.inputSnapshot()?.optLong("handlerNs",-1L)?.takeIf { it in 1..trace.startNs }
        val wait=trace.directorWaitMs?.takeIf { it.isFinite() && it>=0 }
        val director=trace.controller=="DIRECTOR"
        val origin=if (director) wait?.let { trace.startNs-Math.round(it*1e6) }
            else pickerSignal(firstChoiceNs,handler,trace.startNs)
        val first=origin?.takeIf { it in 1..trace.startNs } ?: trace.startNs
        val owner=Owner(trace,epoch,labels.toList(),origin==first)
        owner.gateToken=arm?.first ?: 0L
        owner.candidate=arm?.second ?: Candidate.BASELINE
        current=owner
        val lanes = labels.indices.fold(0L) { mask,index ->
            if (labels[index] in previous) mask else mask or (1L shl index)
        }
        val route=when(trace.route) { "LOCAL_ATLAS"->1L; "SECURE"->2L; "SENDER_ONLY"->3L; else->0L }
        val kind=when(trace.controller) { "PICKER"->1L; "DIRECTOR"->2L; else->3L }
        owner.send(1,first,handler?.coerceAtLeast(first) ?: trace.startNs,trace.startNs,kind,lanes,route,
            trace.contentId,note="originNs=$first known=${owner.clockKnown} positionMs=$positionMs route=$route " +
                "controller=$kind candidate=${owner.candidate} preparation=${trace.preparation} requested=$lanes " +
                "sourceSlots=${labels.map { previous.indexOf(it) }.joinToString(",")}")
    }

    @Synchronized fun budget(trace:SelectionPresentationTrace?,reserve:Long,read:Long,thermal:Int,
                             decoders:Int,busy:Int,pressure:Boolean) {
        val owner=current?.takeIf { it.trace===trace } ?: return
        val runtime=Runtime.getRuntime()
        val spare=runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()
        owner.send(2,reserve,thermal.toLong(),decoders.toLong(),if (pressure || spare<=0) 0 else 1,
            note="reserveMs=$reserve recentMs=$read programmeReads=$busy thermal=$thermal decoders=$decoders heapSpare=$spare")
    }

    @Synchronized fun forecast(trace:SelectionPresentationTrace,group:Int,clock:ArchiveStartupClock,
                               startUs:Long,endUs:Long,workers:Int,busy:Int,estimate:Long,
                               observed:Boolean,skip:Boolean) {
        val owner=current?.takeIf { it.trace===trace } ?: return
        val assembly=owner.assembly.get()
        val speedMilli=kotlin.math.ceil(clock.speed.toDouble()*1000).toLong()
        val ready=estimate.coerceIn(0,120_000)+assembly.coerceIn(0,120_000)+ArchiveCameraChange.QUEUE_LEAD_MS
        val cuts=cameraEntryTimes(clock,startUs,endUs,ready,speedMilli)
        owner.group=group
        owner.plan++
        owner.send(3,group.toLong(),ArchiveTimelineSearch.msToUs(clock.positionMs),
            speedMilli,clock.rendererReadUs,clock.programmeBufferMs ?: -1,
            workers.toLong(),busy.toLong(),estimate.coerceIn(-1,120_000),0L,assembly.coerceIn(0,120_000),
            ArchiveCameraChange.QUEUE_LEAD_MS,PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS.toLong(),
            if(skip) 1 else 0,if(observed && assembly>=0 && clock.advancing) 1 else 0,
            cuts.size.toLong(),*cuts,
            note="skip=$skip workers=$workers busy=$busy rendererUs=${clock.rendererReadUs} alternatives=${cuts.joinToString(",")}")
    }

    @Synchronized fun plan(trace:SelectionPresentationTrace,group:Int):Plan? =
        current?.takeIf { it.trace===trace && it.group==group }?.let { Plan(it.id,it.plan,group) }

    @Synchronized fun received(plan:Plan,lane:Int,cache:Boolean,joined:Boolean,bytes:Int,queueMs:Long,readMs:Long) {
        val owner=current?.takeIf { it.id==plan.owner } ?: return
        val kind=when { cache->2L; joined->3L; else->1L }
        owner.send(4,plan.group.toLong(),plan.version,lane.toLong(),kind,bytes.toLong(),
            note="lane=$lane source=$kind queueMs=$queueMs readMs=$readMs received=$bytes version=${plan.version}")
    }

    @Synchronized fun usable(plan:Plan,assemblyMs:Long) {
        val owner=current?.takeIf { it.id==plan.owner } ?: return
        if (plan.version==owner.plan) owner.assembly.set(assemblyMs)
        owner.send(5,plan.group.toLong(),plan.version,1,note="assemblyMs=$assemblyMs")
    }

    // A stale version must reach the reducer as stale. Looking up the
    // current version here would give the newer edit credit for old output.
    @Synchronized fun staged(plan:Plan) {
        val owner=current?.takeIf { it.id==plan.owner } ?: return
        owner.send(5,plan.group.toLong(),plan.version,2)
    }

    @Synchronized fun submitted(plan:Plan,cutUs:Long) {
        val owner=current?.takeIf { it.id==plan.owner } ?: return
        owner.send(8,plan.group.toLong(),plan.version,cutUs,1,note="decoderCutUs=$cutUs")
    }

    @Synchronized fun end(trace:SelectionPresentationTrace,epoch:Long,report:JSONObject) {
        val owner=current?.takeIf { it.trace===trace } ?: return
        current=null
        if (epoch!=owner.epoch || report.optString("outcome") in setOf("OUTPUT_CHANGED","LOGGING_STOPPED")) {
            gate.rollback(owner.gateToken)
            owner.send(7,note="reason=OWNER_CHANGED")
            return
        }
        val evidence=report.optJSONObject("a7")
        val continuity=evidence?.optBoolean("continuityObserved")==true
        val receipts=report.optJSONObject("firstMovingFrameByFeed")
        val added=report.optJSONArray("addedSources")
        var moving=0L
        if (added!=null) for (i in 0 until minOf(10,added.length())) {
            val label=added.optString(i)
            val index=owner.labels.indexOf(label)
            val lane=receipts?.optJSONObject(label) ?: continue
            val first=lane.optDouble("tapToEglMs")
            val second=lane.optDouble("confirmationMs")
            if (index>=0 && first>=0 && second.isFinite() && second>first) moving=moving or (1L shl index)
        }
        val verified=owner.clockKnown && report.optString("outcome")=="MOVING_REQUESTED_ATLAS" &&
            report.optBoolean("hasMovingRequestedEglEdge") && report.optString("eglMotionEvidence")=="MATCHED_ATLAS_MOTION" &&
            report.optString("frameEvidenceScope")=="EGL_COMPOSITOR_TIMESTAMP"
        val first=report.optLong("firstMovingNs",-1)
        val second=report.optLong("confirmedMovingNs",-1)
        owner.send(6,first,second,moving,if(continuity) 1 else 0,if(verified) 1 else 0,
            note="firstNs=$first secondNs=$second moving=$moving continuity=$continuity outcome=${report.optString("outcome")}")
    }
}
