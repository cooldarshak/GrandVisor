package app.grandvisor.tiled

import android.content.Context
import android.util.Log
import app.grandvisor.PlanRProduction
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The reader transfers only an exact bounded owner and committed byte
 * prefixes. A declined speculative owner must be retired before its array
 * can be zeroed or replaced by the complete-response fallback. */
internal interface ProgressiveReadObserver {
    fun buffer(bytes:ByteArray)
    // Backward compatible for ordinary observers; provisional framing-only
    // allocations are never mistaken for an exact response declaration.
    fun declaredBuffer(bytes:ByteArray,exactExtent:Boolean){buffer(bytes)}
    fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long)
    fun decline()
    fun beforeRead() {}
    fun acceptsTail():Boolean = false
    fun tail(bytes:ByteArray) {}
    fun singleBody(end:Int):Boolean = false
}

/** Optional reads may pass a measured boundary, never issue range I/O. */
internal interface CameraPrefixObserver : ProgressiveReadObserver

/** An opt-in clear, finite replay producer using the existing decoder's exact
 * proven geometry. Actual HTTP reads supply monotonically committed prefixes;
 * only a complete, independently matched fragment may reach the cache.
 * An unknown transfer length may use a bounded explicit terminal mdat
 * extent; actual EOF and complete independent byte proof remain mandatory.
 * Other unknown extents, cancellation or insufficient headroom
 * retire this optional path without changing mandatory playback. */
internal class ProgressiveNetworkCapture(
    private val context:Context,
    val epoch:Long,
    private val sequence:Long,
    private val track:Long,
    val rate:Pair<Int,Int>,
    val geometry:NativeClearArchiveJob.Geometry,
    private var inits:List<ByteArray>,
    private val expectedInit:ByteArray,
    private val inputLimit:Int,
    private val outputLimit:Int,
    private val trial:PlanRProduction.Trial?,
    private val fullParentPreviouslyQualified: Boolean = false,
    private val isCurrent:()->Boolean
):AutoCloseable {
    private var traceStage: ((String) -> Unit)? = null
    fun bindDeliveryTrace(intent: Long, atlas: Long, group: Int) {
        if (!app.grandvisor.A12Trace.acceptingDelivery(intent)) return
        traceStage = { step ->
            app.grandvisor.A12Trace.event(intent, step, System.nanoTime(),
                "atlas" to atlas, "group" to group.toLong())
        }
    }
    private val buffers=arrayOfNulls<ByteArray>(inits.size)
    private val exactExtents=BooleanArray(inits.size)
    private val cacheOwners=arrayOfNulls<Any>(inits.size)
    private val encodedLane = IntArray(inits.size) { it }
    private var prebaked: Pair<PrebuiltCameraCut, PrebuiltCameraCut.Window>? = null

    @Synchronized fun adoptPrebuilt(store: PrebuiltCameraCut, window: PrebuiltCameraCut.Window) {
        if (trial == null && handle == 0L && !retired && window.lanes.size == buffers.size)
            prebaked = store to window
    }

    private val bodyEnds=IntArray(inits.size)
    private val tails=arrayOfNulls<ByteArray>(inits.size)
    private val phone by lazy { !app.grandvisor.isTvDevice(context) }
    private var firstUnitProbeAttempted=false
    @Volatile private var deliveryOrdinal=0
    @Volatile private var diagnosticFaultScope:app.grandvisor.PlanSProgressiveFault.Scope?=null
    private var deliveryRejected = false
    private var attemptedOrdinal=-1
    private var attemptedPictures=-1
    private var attemptedCompletedSources=-1
    private var completedSources=0
    private var deliveryStart=0L
    private var deliveryDuration=0L
    private var deliveryStep=0L
    private var deliverySink:((Int,NativeFragmentLease,Long,ByteArray)->Boolean)?=null
    private var deliveryCapacity:(()->Boolean)?=null
    private var deliveryReceived:((Long)->Unit)?=null
    private var deliveryForecast: ((Long?, Long) -> Unit)? = null
    private var receivedRecorded=false
    private val deliveryDeclines = mutableSetOf<String>()

    // Called under the capture lock. Count each stage at most once per group,
    // so a small-read network profile cannot flood diagnostic counters.
    private fun recordDeliveryDecline(reason: String) {
        if (deliveryDeclines.add(reason)) {
            trial?.progressiveDeclined(reason)
            if (app.grandvisor.DiagnosticLogs.recording)
                Log.i("PitwallPlanS","S37_PREFIX_DECLINE trial=${trial?.id ?: "production"} sequence=$sequence epoch=$epoch " +
                    "stage=$reason ordinal=$deliveryOrdinal pictures=$latestPictures exactExtents=${exactExtents.count{it}} feeds=${buffers.size}")
        }
    }
    private val arrivalElapsed=java.util.concurrent.atomic.AtomicLongArray(inits.size)
    private val firstArrivalElapsed = java.util.concurrent.atomic.AtomicLongArray(inits.size)
    private val firstArrivalBytes = java.util.concurrent.atomic.AtomicIntegerArray(inits.size)
    /** No heap media crosses JNI. The cold caller must independently admit
     * the exact generated initialization before the first unit is visible. */
    @Synchronized fun enableEarlyDelivery(start:Long,duration:Long,step:Long,
        capacity:()->Boolean,received:(Long)->Unit={},
        faultScope:app.grandvisor.PlanSProgressiveFault.Scope?=null,
        forecast: ((Long?, Long) -> Unit)? = null,
        sink:(Int,NativeFragmentLease,Long,ByteArray)->Boolean){
        if (retired) return
        if (start < -1L || duration <= 0L || step <= 0L || (start < 0L) != expectedInit.isEmpty()) {
            recordDeliveryDecline("LOCAL_UNIT_TIMELINE_NOT_ADMITTED")
            return
        }
        deliveryStart=start;deliveryDuration=duration;deliveryStep=step
        deliveryCapacity=capacity;deliverySink=sink;deliveryReceived=received
        deliveryForecast=forecast
        diagnosticFaultScope=faultScope
    }
    // Indexed edits have no incremental Media3 resource. Their only output
    // is a privately composed parent, adopted after exact EOF validation.
    @Volatile var indexed = false
        private set
    @Synchronized fun prepareIndexed() {
        check(trial == null && deliverySink == null && handle == 0L)
        indexed = true
    }

    /** Called after joining all source workers. Hold the same lock as
     * publication, so an accepted unit cannot race a change of ownership. */
    @Synchronized fun indexUnpublishedParent() {
        if (retired || handle <= 0L || trial != null || indexed || !isCurrent()) return
        if (!canIndexUnpublishedParent(deliveryOrdinal, deliveryRejected, latestPictures,
                exactExtents.all { it }, buffers.indices.all {
                    committed[it] == buffers[it]?.size && submitted[it] == committed[it]
                })) return
        indexed = true
    }

    // HTTP arrival advances independently of the capture monitor. Recheck
    // after JNI too: a unit prepared during EOF has no pre-EOF head start.
    private fun completeResponse(): Boolean {
        if (!buffers.indices.all { arrived.get(it) >= checkNotNull(buffers[it]).size }) return false
        if (!receivedRecorded) {
            receivedRecorded = true
            val at = buffers.indices.maxOf { arrivalElapsed.get(it) }
            if (at > 0L) deliveryReceived?.invoke(at)
        }
        return true
    }

    private fun publishAvailable(){
        if (indexed) return
        val sink=deliverySink
        if(sink==null){recordDeliveryDecline("LOCAL_UNIT_NO_ELIGIBLE_READER");return}
        if(!exactExtents.all{it}){recordDeliveryDecline("LOCAL_UNIT_UNKNOWN_RESPONSE_EXTENT");return}
        deliveryForecast?.let { report ->
            val now = android.os.SystemClock.elapsedRealtime()
            var longest: Long? = 0L
            for (i in buffers.indices) {
                val total = requireNotNull(buffers[i]).size
                val bytes = arrived.get(i)
                if (bytes >= total) continue
                val observed = arrivalElapsed.get(i)
                val elapsed = observed - firstArrivalElapsed.get(i)
                val advanced = bytes - firstArrivalBytes.get(i)
                if (elapsed <= 0L || advanced <= 0 || now - observed !in 0L..ArchiveCameraChange.QUEUE_LEAD_MS) {
                    longest = null
                    break
                }
                // Use the slowest remaining lane with a margin for variable
                // throughput. Missing samples never earn queue admission.
                longest = maxOf(requireNotNull(longest), (total - bytes).toLong() * elapsed * 2L / advanced + now - observed)
            }
            report(longest, now)
        }
        if (completeResponse()) return
        if (deliveryRejected) return
        // The native stream packages the IDR alone, then eight pictures
        // per continuation unit. The validated parent supplies a short tail.
        while (progressiveUnitReady(deliveryOrdinal, latestPictures)) {
            if (deliveryCapacity?.invoke() != true) {
                recordDeliveryDecline("LOCAL_UNIT_READER_NOT_ACCEPTING")
                return
            }
            if(attemptedOrdinal==deliveryOrdinal && attemptedPictures==latestPictures &&
                attemptedCompletedSources==completedSources)return
            attemptedOrdinal=deliveryOrdinal;attemptedPictures=latestPictures
            attemptedCompletedSources=completedSources
            // Bounded per-unit admission and existing native fragment arena;
            // a full local queue declines without blocking an HTTP reader.
            val descriptor=NativeStitchingDeviceBudget.admit {
                val h=NativeStitchingDeviceBudget.sample(context)
                val incremental=NativeStitchingDeviceBudget.fragmentHeadroom(h)
                if(h==null || h.lowRam || h.lowMemory || incremental<=0L){
                    recordDeliveryDecline("LOCAL_UNIT_DEVICE_HEADROOM_DECLINED")
                    null
                } else NativeProgressiveDownload.deliveryUnitOwned(handle,deliveryOrdinal,2*1024*1024,
                    deliveryStart,deliveryDuration,deliveryStep,incremental).also {
                        if (it == null) recordDeliveryDecline("LOCAL_UNIT_NATIVE_BRIDGE_NO_DESCRIPTOR")
                    }
            }
            if (descriptor == null) return
            if (descriptor.size == 1) {
                val reason = when (descriptor[0].toInt()) {
                    1 -> "LOCAL_UNIT_NATIVE_EXTENT"
                    2 -> "LOCAL_UNIT_NATIVE_UNSUPPORTED"
                    3 -> "LOCAL_UNIT_NATIVE_PROTECTED"
                    4 -> "LOCAL_UNIT_NATIVE_METADATA"
                    5 -> "LOCAL_UNIT_NATIVE_LIMIT"
                    6 -> "LOCAL_UNIT_NATIVE_CAPACITY"
                    7 -> "LOCAL_UNIT_NATIVE_TIMING"
                    8 -> "LOCAL_UNIT_NATIVE_NAL"
                    9 -> "LOCAL_UNIT_TIMING_REQUEST_INVALID"
                    10 -> "LOCAL_UNIT_REFERENCE_CLOCK_MISMATCH"
                    11 -> "LOCAL_UNIT_SAMPLE_STEP_MISMATCH"
                    12 -> "LOCAL_UNIT_WINDOW_DURATION_MISMATCH"
                    13 -> "LOCAL_UNIT_SOURCE_LAYOUT_MISMATCH"
                    14 -> "LOCAL_UNIT_SOURCE_TIMING_MISMATCH"
                    15 -> "LOCAL_UNIT_WAITING_FOR_SOURCE_SUFFIX"
                    else -> "LOCAL_UNIT_${progressiveAdoptionDecline(descriptor[0].toInt())}"
                }
                // Timing, protection and NAL type come from the fully parsed
                // moof and staged unit. Another HTTP chunk cannot change them.
                // Keep validating the complete parent on this same download.
                deliveryRejected = permanentProgressiveDeliveryDecline(descriptor[0].toInt())
                recordDeliveryDecline(reason)
                // Only a previously unqualified optional producer and no
                // published early unit can be retired here. The ordinary
                // source arrays and independently verified parent continue.
                // Keep established full-result qualification/periodic parity
                // work and every path with a unit already accepted intact.
                if (retireUnqualifiedProgressive(deliveryRejected, deliveryOrdinal, fullParentPreviouslyQualified))
                    reject("LOCAL_UNIT_PERMANENT_DECLINE_RETIRE_OPTIONAL")
                return
            }
            var lease:NativeFragmentLease?=null
            try{
                require(descriptor.size>=20)
                val header=ByteBuffer.wrap(descriptor).order(ByteOrder.BIG_ENDIAN)
                val owned=NativeFragmentLease.fromProgressive(header.long,header.int)
                lease=owned
                val clock=header.long
                val init=descriptor.copyOfRange(20,descriptor.size)
                try{
                    if (!isCurrent() || completeResponse()) return
                    if (!sink(deliveryOrdinal,owned,clock,init)) {
                        // This ordinal was already transferred by JNI. A refused
                        // lease cannot be replayed or skipped on a later callback.
                        deliveryRejected = true
                        recordDeliveryDecline("LOCAL_UNIT_HANDOFF_REJECTED")
                        return
                    }
                    lease=null
                    if (deliveryOrdinal == 0) traceStage?.invoke("prefixUnitPublished")
                    deliveryOrdinal++
                }finally{init.fill(0)}
            }finally{try{lease?.close()}finally{descriptor.fill(0)}}
        }
    }
    private val committed=IntArray(inits.size)
    private val arrived=java.util.concurrent.atomic.AtomicIntegerArray(inits.size)
    private val submitted=IntArray(inits.size)

    // Called from the first successfully packaged unit's sink. "arrived"
    // includes HTTP bytes still waiting for native parsing. Count only the
    // contiguous bytes accepted by this same native composition.
    @Synchronized internal fun submittedPrefixBytes(): IntArray? {
        if (retired || indexed || handle <= 0L || deliveryOrdinal != 0 || latestPictures <= 0 ||
            !isCurrent() || buffers.indices.any { !exactExtents[it] || submitted[it] <= 0 ||
                submitted[it] > committed[it] || submitted[it] > arrived.get(it) }) return null
        return submitted.copyOf()
    }
    private var groupBudget:SpeculativeMemoryAdmission.Group?=null
    @Synchronized fun useGroupBudget(group:SpeculativeMemoryAdmission.Group) {
        if (handle==0L && !retired && trial==null && declaredBytes==0L) groupBudget=group
    }
    private var reservation:AutoCloseable?=null
    private var reservationTransferred=false
    private var adoptedStage=0L
    private var handle=0L
    private var retired=false
    @Synchronized private fun reject(reason:String){
        if(!retired)recordDeliveryDecline(reason)
        close()
    }
    private val captureStartedNs=System.nanoTime()
    private val profilePrefix=app.grandvisor.DiagnosticLogs.recording
    private var declaredBytes=0L
    private var committedBytes=0L
    private var submittedBytes=0L
    private var reservationRequestedBytes=0L
    private var reservationAdmittedBytes=0L
    private var reservationLimitBytes=0L
    private var pushCalls=0L
    private var pushCpuNs=0L
    private var earlyPictures=0
    private var latestPictures=0
    private var firstPictureNs=0L
    private var lastArrivalNs=0L

    internal class Result(
        val epoch:Long,val sequence:Long,val track:Long,val rate:Pair<Int,Int>,
        val geometry:NativeClearArchiveJob.Geometry,val trial:PlanRProduction.Trial?,
        val earlyPictures:Int,val overlapMs:Long,private var initialization:ByteArray?,private var media:NativeFragmentLease?,
        private var reservation:AutoCloseable?,
        private var sourceInits:List<ByteArray>,
        private var sourceBuffers:List<ByteArray>,
        val indexed: Boolean = false, val stagedId:Long = 0L
    ):AutoCloseable {
        /** All source arrays remain owned by this exact completed fetch until
         * the caller finishes independent output inspection. Never match a
         * different cache entry by size, URI or hash alone. */
        fun matchesSources(inits:List<ByteArray>, media:List<List<ByteArray>>):Boolean =
            sourceInits.size == inits.size && sourceBuffers.size == media.size &&
                sourceInits.indices.all { sourceInits[it].contentEquals(inits[it]) } &&
                sourceBuffers.indices.all { media[it].size == 1 && sourceBuffers[it] === media[it][0] }

        fun takeWindow():NativeClearArchiveJob.WindowOutput {
            val init=checkNotNull(initialization)
            val owned=checkNotNull(media)
            initialization=null;media=null
            return NativeClearArchiveJob.WindowOutput(init,emptyList(),nativeMedia=owned)
        }
        fun matches(init:ByteArray,value:ByteArray)=initialization?.contentEquals(init)==true&&media?.matches(value)==true
        fun matchesNative(init:ByteArray, output:NativeClearArchiveJob.WindowOutput):Boolean =
            initialization?.contentEquals(init)==true && media?.let { own ->
                output.nativeMedia?.let { own.matches(it) }
                    ?: (output.media.size==1 && own.matches(output.media.single()))
            }==true
        override fun close(){
            // Result owns a completed native output and private init copies,
            // not an in-flight source producer. Detach every terminal owner
            // before a disposer can throw, and retire all independently.
            val outputInit=initialization;initialization=null
            val outputMedia=media;media=null
            val sourceInitOwners=sourceInits;sourceInits=emptyList()
            // The fetch owner alone wipes source media; release only our references.
            sourceBuffers=emptyList()
            val forecast=reservation;reservation=null
            val retirement=ArchiveRetirementSteps()
            retirement.run { outputInit?.fill(0) }
            retirement.run { outputMedia?.close() }
            sourceInitOwners.forEach { bytes -> retirement.run { bytes.fill(0) } }
            retirement.run { forecast?.close() }
            retirement.finish()
        }
    }
    internal inner class Feed(private val index:Int):AsyncClearPrefix {
        // TV may prove an isolated fragment from its existing request. A
        // separate suffix request is still restricted to eligible phones.
        internal fun allowsSuffixRead() = phone
        override fun acceptsTail():Boolean = synchronized(this@ProgressiveNetworkCapture) {
            !retired && trial==null && deliverySink!=null && !deliveryRejected && exactExtents[index] &&
                arrived.get(index)<(buffers[index]?.size ?: 0) && isCurrent()
        }
        override fun singleBody(end:Int) = synchronized(this@ProgressiveNetworkCapture) {
            if (!acceptsTail() || end <= 0 || end > (buffers[index]?.size ?: 0) ||
                tails[index]!=null || bodyEnds[index]!=0) false else {
                bodyEnds[index]=end
                // Opening lanes can complete out of order.
                if (handle>0L && submitted[index]>=committed[index]) admitBody(index) else true
            }
        }
        override fun tail(bytes:ByteArray) = synchronized(this@ProgressiveNetworkCapture) {
            if (bytes.size in 8..4096 && acceptsTail() && tails[index]==null && bodyEnds[index]==0) {
                tails[index]=bytes.copyOf()
                // Another lane may still be opening. Its registration drains
                // the prefix first, then applies this lane's proof.
                if (handle>0L && submitted[index]>=committed[index]) attest(index)
            }
        }
        override fun beforeRead(){
            val scope=diagnosticFaultScope?:return
            val run=app.grandvisor.PlanSProgressiveDiagnostics.forTrial(trial?.id ?: return)?:return
            if(app.grandvisor.PlanRProduction.current!==trial || !isCurrent() ||
                !run.fault.claim(scope,deliveryOrdinal>0))return
            // Explicit one-shot app-only transient fault, outside the native
            // capture lock. Never touch the device's radios or DRM requests.
            android.util.Log.i("PitwallPlanS","S_AUTO_FAULT_BEGIN segment=${scope.number} epoch=${scope.epoch}")
            Thread.sleep(app.grandvisor.PlanSProgressiveFault.STALL_MS)
            if(app.grandvisor.PlanRProduction.current===trial && isCurrent() && run.fault.markThrown(scope)){
                android.util.Log.i("PitwallPlanS","S_AUTO_FAULT_THROW segment=${scope.number} epoch=${scope.epoch} type=SOCKET_TIMEOUT")
                throw java.net.SocketTimeoutException("Plan S diagnostic media interruption")
            }
        }
        override fun buffer(bytes:ByteArray)=register(index,bytes,false)
        override fun declaredBuffer(bytes:ByteArray,exactExtent:Boolean)=register(index,bytes,exactExtent)
        override fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long){
            arrived(offset,count)
            consume(bytes,offset,count,arrivedAt)
        }
        override fun arrived(offset:Int,count:Int) {
            if (!contiguousArrival(arrived.get(index),offset,count)) {
                reject("NONCONTIGUOUS_ARRIVAL")
                return
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (offset == 0) {
                firstArrivalBytes.set(index, count)
                firstArrivalElapsed.set(index, now)
            }
            arrivalElapsed.set(index, now)
            arrived.set(index,offset+count)
        }
        override fun consume(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long) {
            append(index,bytes,offset,count,arrivedAt)
        }
        // A validated cache hit already owns a complete entity. Register it
        // as complete before any drain so it cannot invent network overlap.
        fun cached(bytes: ByteArray, cacheOwner: Any? = null) {
            // A joining fetch may already have supplied this exact private
            // allocation incrementally, including its validated final extent.
            synchronized(this@ProgressiveNetworkCapture) {
                if (buffers[index] === bytes && committed[index] == bytes.size) return
                cacheOwners[index] = cacheOwner
            }
            arrived.set(index,bytes.size)
            register(index,bytes,true)
            append(index,bytes,0,bytes.size,0L)
        }
        override fun decline()=this@ProgressiveNetworkCapture.reject("SOURCE_PREFIX_UNAVAILABLE")
    }
    fun feed(index:Int):Feed=Feed(index)

    @Synchronized private fun register(index:Int,bytes:ByteArray,exactExtent:Boolean){
        if(retired)return
        try{
            if(!isCurrent()||buffers[index]!=null||bytes.isEmpty()||bytes.size>inputLimit){reject("INVALID_BUFFER_OR_EPOCH");return}
            buffers[index]=bytes
            declaredBytes+=bytes.size
            exactExtents[index]=exactExtent
            if(buffers.any{it==null})return
            val sizes=IntArray(buffers.size){checkNotNull(buffers[it]).size}
            val total=sizes.sumOf{it.toLong()}
            val initBytes=inits.sumOf{it.size.toLong()}+expectedInit.size
            if (app.grandvisor.DiagnosticLogs.recording)
                Log.i("PitwallPlanS", "S37_PREFIX_GROUP_EXTENTS trial=${trial?.id ?: "production"} sequence=$sequence epoch=$epoch " +
                    "feeds=${sizes.size} exactExtents=${exactExtents.count{it}} inputBytes=$total initBytes=$initBytes")
            if(total>inputLimit||initBytes>NativeClearArchiveJob.MAX_PACKET){reject("INPUT_EXTENT_LIMIT");return}
            val h=NativeStitchingDeviceBudget.sample(context)
            if(h==null||h.lowRam||h.lowMemory||NativeStitchingDeviceBudget.observePressure(h)){reject("DEVICE_PRESSURE");return}
            // Reserve against the full output ceiling. A VBR parent can
            // still grow after its first units have reached the decoder.
            val charge=4L*total+3L*outputLimit+3L*initBytes+8L*1024*1024
            reservationRequestedBytes=charge
            reservationLimitBytes=SpeculativeMemoryAdmission.limit(h)
            val budget=groupBudget
            fun reserve() = if (budget==null) SpeculativeMemoryAdmission.process.tryReserve(charge,reservationLimitBytes)
                else budget.claim(charge,reservationLimitBytes)
            reservation=reserve()
            // Do not let optional empty-slot stages block foreground assembly.
            if (reservation==null && budget!=null && prebaked!=null) {
                prebaked?.first?.clear()
                prebaked=null
                reservation=reserve()
                if (app.grandvisor.DiagnosticLogs.recording) Log.i("PitwallPlanS",
                    "A11_STAGE_RECLAIM sequence=$sequence admitted=${reservation!=null}")
            }
            if(reservation==null){
                if (app.grandvisor.DiagnosticLogs.recording) Log.i("PitwallPlanS",
                    "S37_PREFIX_BUDGET sequence=$sequence requestedBytes=$charge availableBudgetBytes=$reservationLimitBytes outputCapBytes=$outputLimit")
                reject("MEMORY_ADMISSION");return
            }
            reservationAdmittedBytes=charge
            val packet=encodeProgressivePacket(track, sequence, rate, geometry, inits, expectedInit, sizes)
            try {
                val attempt = prebaked
                prebaked = null
                val binding = if (attempt != null && isCurrent()) attempt.first.resolve(attempt.second) else null
                if (attempt != null && binding == null && app.grandvisor.DiagnosticLogs.recording)
                    Log.i("PitwallPlanS", "A7_PREBUILD result=MISS sequence=$sequence feeds=${sizes.size} reason=NO_EXACT_WINDOW")
                if (binding != null && attempt != null) {
                    val store = attempt.first
                    val window = binding.window
                    val start = System.nanoTime()
                    var reason: PrebuiltCameraCut.Miss? = null
                    val order = binding.encodedToRequested
                    val owners = order.take(window.incumbents).map { cacheOwners[it] }
                    handle = store.adopt(window, owners, { reason = it }) { staged ->
                        try {
                            // Invert only the input labels. x/y, tile index,
                            // renderer mapping, programme clock and audio stay fixed.
                            val mapped = if (order.indices.all { order[it] == it }) packet
                                else encodeProgressivePacket(track, sequence, rate, binding.cells(geometry),
                                    order.map { inits[it] }, expectedInit, IntArray(order.size) { sizes[order[it]] })
                            try {
                                isCurrent() && NativeProgressiveDownload.bindStaged(staged, mapped, inputLimit, outputLimit,
                                    store.owner, window.startUs, window.durationUs)
                            } finally { if (mapped !== packet) mapped.fill(0) }
                        } catch (_: LinkageError) { false }
                          catch (_: RuntimeException) { false }
                    }
                    val adopted = handle > 0L
                    if (app.grandvisor.DiagnosticLogs.recording)
                        Log.i("PitwallPlanS", "A7_PREBUILD result=${if (adopted) "ADOPTED" else "MISS"} " +
                            "sequence=$sequence feeds=${sizes.size} slot=${binding.changed} encodedSlot=${window.vacantIndex} " +
                            "reusedBytes=${if (adopted) total - sizes[binding.changed] else 0L} " +
                            "bindUs=${(System.nanoTime()-start)/1_000} reason=${reason ?: "MATCH"} stage=$handle")
                }
                if (handle > 0L && binding != null) {
                    adoptedStage=handle
                    traceStage?.invoke("prefixStageBound")
                    binding.requestedToEncoded.copyInto(encodedLane)
                    for (i in sizes.indices) {
                        if (i == binding.changed) continue
                        submitted[i] = sizes[i]
                        submittedBytes += sizes[i]
                        completedSources++
                    }
                } else {
                    if (attempt != null) {
                        traceStage?.invoke(if (binding == null) "prefixStageWindowMiss" else "prefixStageAdoptionDeclined")
                    }
                    handle=NativeProgressiveDownload.open(packet,inputLimit,outputLimit)
                }
            } finally { packet.fill(0) }
            if(handle<=0L){reject("NATIVE_OPEN_REJECTED");return}
            for(i in buffers.indices){
                drain(i)
                if(retired)break
            }
        }catch(error:RuntimeException){reject("PREFIX_REGISTER_RUNTIME_FAILURE");Log.i("PitwallPlanR","PLAN_R_STREAM_DECLINED type=${error.javaClass.simpleName}")}
        catch(error:LinkageError){reject("PREFIX_REGISTER_LIBRARY_UNAVAILABLE")}
    }
    @Synchronized private fun append(index:Int,bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long){
        if(retired)return
        try{
            if(!isCurrent()||buffers[index]!==bytes||committed[index]!=offset||count<=0||count>bytes.size-offset){reject("NONCONTIGUOUS_PREFIX");return}
            committed[index]+=count
            committedBytes+=count
            lastArrivalNs=maxOf(lastArrivalNs,arrivedAt)
            if(handle>0L)drain(index)
        }catch(error:RuntimeException){reject("PREFIX_APPEND_RUNTIME_FAILURE");Log.i("PitwallPlanR","PLAN_R_STREAM_DECLINED type=${error.javaClass.simpleName}")}
        catch(error:LinkageError){reject("PREFIX_APPEND_LIBRARY_UNAVAILABLE")}
    }
    private fun admitBody(i: Int): Boolean {
        val end=bodyEnds[i]
        bodyEnds[i]=0
        if (end<=0 || !isCurrent() || retired || deliveryRejected) return false
        val accepted=try { NativeProgressiveDownload.singleBody(handle,encodedLane[i],end)==1 }
            catch (_: LinkageError) { false }
        if (app.grandvisor.DiagnosticLogs.recording) Log.i("PitwallPlanS",
            "A7_PREFIX sequence=$sequence lane=$i independent=$accepted pictures=$latestPictures")
        if (accepted) {
            attemptedPictures=-1
            publishAvailable()
        }
        return accepted
    }

    private fun attest(i:Int) {
        val bytes=tails[i] ?: return
        tails[i]=null
        val ok=try { NativeProgressiveDownload.attestTail(handle,encodedLane[i],bytes)==1 }
            catch (_:LinkageError) { false }
            finally { bytes.fill(0) }
        if (app.grandvisor.DiagnosticLogs.recording) Log.i("PitwallPlanS",
            "A7_SUFFIX sequence=$sequence lane=$i verified=$ok pictures=$latestPictures")
        if (ok) {
            attemptedPictures=-1
            publishAvailable()
        }
    }

    private fun drain(i:Int){
        // Registration catches up each feed once. Every subsequent callback
        // advances only its own committed prefix while holding the same lock.
        val bytes=checkNotNull(buffers[i])
        while(submitted[i]<committed[i]){
            if(!isCurrent()||Thread.currentThread().isInterrupted){reject("CANCELLED_OR_STALE");return}
            val count=minOf(64*1024,committed[i]-submitted[i])
            val cpuStart=if(profilePrefix)android.os.Debug.threadCpuTimeNanos() else 0L
            val pictures=NativeProgressiveDownload.push(handle,encodedLane[i],bytes,submitted[i],count)
            if(profilePrefix)pushCpuNs+=(android.os.Debug.threadCpuTimeNanos()-cpuStart).coerceAtLeast(0L)
            pushCalls++
            if(pictures<0){reject("NATIVE_PUSH_REJECTED");return}
            submitted[i]+=count
            submittedBytes+=count
            if (submitted[i] == bytes.size) completedSources++
            if(pictures>latestPictures){
                if (latestPictures==0 && app.grandvisor.DiagnosticLogs.recording) {
                    val prepared = NativeProgressiveDownload.incumbentRows(handle)
                    Log.i("PitwallPlanS","A7_ASSEMBLY sequence=$sequence incumbentRows=$prepared " +
                        "stage=$adoptedStage firstBatch=$pictures feeds=${buffers.size} completeInputs=$completedSources")
                }
                latestPictures=pictures
                if(buffers.indices.any{arrived.get(it)<checkNotNull(buffers[it]).size}){
                    earlyPictures=pictures
                    if(firstPictureNs==0L)firstPictureNs=System.nanoTime()
                    if (!firstUnitProbeAttempted && exactExtents.all{it} && trial?.claimPrefixUnitProbe() == true) {
                        firstUnitProbeAttempted=true
                        // This optional proof never changes the published
                        // parent, timeline, entitlement or error recovery.
                        val unitBytes=try {
                            NativeProgressiveDownload.proveFirstIndependentUnit(handle,1024*1024)
                        } catch (_: RuntimeException) { 0 }
                          catch (_: LinkageError) { 0 }
                        trial.recordPrefixUnitProbe(unitBytes)
                        if (unitBytes<=0) recordDeliveryDecline("FIRST_IDR_STANDALONE_PROBE_DECLINED")
                        if (unitBytes>0 && app.grandvisor.DiagnosticLogs.recording)
                            Log.i("PitwallPlanS","S37_PREFIX_INDEPENDENT_UNIT bytes=$unitBytes scope=PACKAGED_AND_REPARSED_IDR_NOT_PLAYBACK")
                    }
                }
            }
            if (submitted[i]==committed[i] && bodyEnds[i]!=0) admitBody(i)
            if (submitted[i]==committed[i] && tails[i]!=null) attest(i)
            if (retired) return
            publishAvailable()
            if (retired) return
        }
    }
    @Synchronized fun finish():Result?{
        if(retired||handle<=0L||!isCurrent()||buffers.indices.any{committed[it]!=buffers[it]?.size||submitted[it]!=committed[it]}){
            reject("INCOMPLETE_PREFIX");return null
        }
        // The exact indexed parent is already staged, including on a fast
        // one-read response. Network overlap is evidence, not a validation
        // condition. Rust still reparses every input before ownership moves.
        if (trial == null && deliveryOrdinal == 0 &&
            !(indexed && exactExtents.all { it } && latestPictures > 0)) {
            // No bytes escaped into Media3. Retire the optional arena before
            // whole-parent composition instead of building a duplicate output.
            reject("NO_LOCAL_UNIT_RELEASE_BEFORE_PARENT")
            return null
        }
        val owned=handle
        try{
            val descriptor=NativeStitchingDeviceBudget.admit {
                val h=NativeStitchingDeviceBudget.sample(context)
                val incremental=NativeStitchingDeviceBudget.fragmentHeadroom(h)
                if (h==null || h.lowRam || h.lowMemory || incremental<=0L) {
                    recordDeliveryDecline("NATIVE_OWNED_FINISH_HEADROOM_DECLINED"); null
                } else NativeProgressiveDownload.finishOwned(owned,incremental).also {
                    if (it == null) recordDeliveryDecline("NATIVE_OWNED_FINISH_REJECTED")
                }
            }?:return null
            handle=0L
            if (descriptor.size == 1) {
                // finishOwned consumed this stream but did not publish a lease.
                recordDeliveryDecline("NATIVE_OWNED_FINISH_${progressiveAdoptionDecline(descriptor[0].toInt())}")
                return null
            }
            // A native handle is transferred even if this generation expired
            // during finish. Adopt it first, then release on every rejection.
            var lease:NativeFragmentLease?=null
            try{
                require(descriptor.size>=12)
                val header=ByteBuffer.wrap(descriptor).order(ByteOrder.BIG_ENDIAN)
                val id=header.long
                val mediaSize=header.int
                lease=NativeFragmentLease.fromProgressive(id,mediaSize)
                if(!isCurrent()||descriptor.size<=12)return null
                val overlap=if(firstPictureNs>0L&&lastArrivalNs>firstPictureNs)(lastArrivalNs-firstPictureNs)/1_000_000L else 0L
                val transferredInitBytes=inits.sumOf{it.size.toLong()}
                val result=Result(epoch,sequence,track,rate,geometry,trial,earlyPictures,overlap,
                    descriptor.copyOfRange(12,descriptor.size),lease,reservation,
                    inits,buffers.map{checkNotNull(it)},indexed,adoptedStage)
                // The capture already owns private immutable initialization
                // copies. Transfer those exact arrays to the result instead
                // of duplicating them just before retirement.
                inits=emptyList()
                lease=null;reservation=null;reservationTransferred=true
                trial?.progressiveInitTransferred(transferredInitBytes)
                return result
            }finally{try{lease?.close()}finally{descriptor.fill(0)}}
        }catch(error:RuntimeException){recordDeliveryDecline("NATIVE_OWNED_FINISH_RUNTIME_FAILURE");return null}
        catch(error:LinkageError){recordDeliveryDecline("NATIVE_OWNED_FINISH_LIBRARY_UNAVAILABLE");return null}
        finally{close()}
    }
    @Synchronized override fun close(){
        if(retired)return
        retired=true
        val owned=handle;handle=0L
        var confirmed=owned<=0L
        try{
            // finish consumes the native handle; close is idempotent.
            if(owned>0L)confirmed=NativeProgressiveDownload.close(owned)
        }catch(error:RuntimeException){Log.w("PitwallPlanR","PLAN_R_STREAM_RETIRE_FAILED")}
        catch(error:LinkageError){Log.w("PitwallPlanR","PLAN_R_STREAM_RETIRE_FAILED")}
        finally{
            tails.forEach { it?.fill(0) }
            tails.fill(null)
            buffers.fill(null)
            deliverySink=null
            deliveryCapacity=null
            deliveryReceived=null
            deliveryForecast=null
            diagnosticFaultScope=null
            inits.forEach{it.fill(0)};expectedInit.fill(0)
            if(confirmed){reservation?.close();reservation=null}
            else Log.e("PitwallPlanR","PLAN_R_STREAM_RETIRE_UNCONFIRMED reservationBytesRetained=$reservationAdmittedBytes")
        }
        if(profilePrefix)Log.i("PitwallPlanS","V23_PREFIX_GROUP trial=${trial?.id ?: "production"} sequence=$sequence epoch=$epoch " +
            "declaredBytes=$declaredBytes committedBytes=$committedBytes submittedBytes=$submittedBytes " +
            "reservationRequestedBytes=$reservationRequestedBytes reservationAdmittedBytes=$reservationAdmittedBytes reservationLimitBytes=$reservationLimitBytes " +
            "reservationDisposition=${progressiveReservationDisposition(reservationTransferred,reservationAdmittedBytes,confirmed)} " +
            "pushCalls=$pushCalls pushCpuUs=${pushCpuNs/1000} latestPictures=$latestPictures earlyPictures=$earlyPictures " +
            "acceptedUnits=$deliveryOrdinal wallUs=${(System.nanoTime()-captureStartedNs)/1000} " +
            "declines=${deliveryDeclines.joinToString(",")}")
    }
}

internal fun encodeProgressivePacket(track: Long, sequence: Long, rate: Pair<Int,Int>,
                                 geometry: NativeClearArchiveJob.Geometry, inits: List<ByteArray>,
                                 expectedInit: ByteArray, sizes: IntArray): ByteArray {
    val ordered=geometry.cells.sortedWith(compareBy<HevcTizenGridComposer.CellSelection>{it.outputRow}.thenBy{it.outputColumn})
    require(track in 1..0xffffffffL&&sequence in 1..0xffffffffL)
    require(sizes.size in 2..24&&inits.size==sizes.size)
    val length=40L+4L*(geometry.columns.size+geometry.rows.size+ordered.size)+
        expectedInit.size+inits.sumOf{8L+it.size}
    require(length in 1..NativeClearArchiveJob.MAX_PACKET.toLong())
    val packet=ByteBuffer.allocate(length.toInt()).order(ByteOrder.BIG_ENDIAN)
    packet.put(byteArrayOf(0x47,0x42,0x53,0x31))
    packet.putInt(track.toInt()).putInt(sequence.toInt()).putInt(geometry.width).putInt(geometry.height)
    packet.putInt(rate.first).putInt(rate.second)
    packet.putShort(sizes.size.toShort()).putShort(geometry.columns.size.toShort()).putShort(geometry.rows.size.toShort())
        .putShort(progressivePictureFlags(geometry.loopAcrossTiles, geometry.fullCodedCanvas))
    geometry.columns.forEach{packet.putInt(it)};geometry.rows.forEach{packet.putInt(it)}
    ordered.forEach{packet.putShort(it.feedIndex.toShort()).putShort(it.sourceTileIndex.toShort())}
    packet.putInt(expectedInit.size).put(expectedInit)
    for(i in inits.indices)packet.putInt(inits[i].size).putInt(sizes[i]).put(inits[i])
    check(!packet.hasRemaining())
    return packet.array()
}

// Match the full compositor's canvas flag, keeping the progressive
// packet's existing low bit for loop filtering.
internal fun progressivePictureFlags(filter: Boolean, fullCanvas: Boolean): Short =
    ((if (fullCanvas) 0x8000 else 0) or (if (filter) 1 else 0)).toShort()

internal fun contiguousArrival(previous: Int, offset: Int, count: Int): Boolean =
    previous >= 0 && previous == offset && count > 0 && count <= Int.MAX_VALUE - previous

internal fun progressiveUnitReady(ordinal: Int, stagedPictures: Int): Boolean =
    ordinal in 0..512 && stagedPictures >= 1 + ordinal * 8

internal fun retireUnqualifiedProgressive(permanent: Boolean, acceptedUnits: Int, previouslyQualified: Boolean): Boolean =
    permanent && acceptedUnits == 0 && !previouslyQualified

// Typed timing subcodes 9–14 refine the original permanent timing code 7;
// they do not change its retry policy.
internal fun permanentProgressiveDeliveryDecline(code: Int): Boolean =
    code == 2 || code == 3 || code == 7 || code == 8 || code in 9..14

// Keep typed complete-entity proof failures separate from resource pressure.
// Codes 16–23 come from Rust AdoptionError and may clear when readers retire.
internal fun progressiveAdoptionDecline(code: Int): String = when (code) {
    1 -> "EXTENT"
    2 -> "UNSUPPORTED"
    3 -> "PROTECTED"
    4 -> "METADATA"
    5 -> "LIMIT"
    6 -> "CAPACITY"
    7 -> "TIMING"
    8 -> "NAL"
    16 -> "ARENA_INVALID_PACKET"
    17 -> "ARENA_HEADROOM"
    18 -> "ARENA_SLOTS_PINNED"
    19 -> "ARENA_BYTE_LIMIT"
    20 -> "ARENA_UNAVAILABLE"
    21 -> "ARENA_UNIT_SLOTS_PINNED"
    22 -> "ARENA_UNIT_BYTE_LIMIT"
    23 -> "ARENA_PARENT_HANDOFF_BYTE_LIMIT"
    else -> "NATIVE_UNKNOWN_DECLINE"
}

internal fun progressiveReservationDisposition(transferred:Boolean,admittedBytes:Long,retireConfirmed:Boolean):String = when {
    transferred -> "TRANSFERRED_TO_COMPLETED_RESULT"
    admittedBytes<=0L -> "NO_CAPTURE_RESERVATION"
    retireConfirmed -> "RELEASED_AFTER_RETIRE_CONFIRMATION"
    else -> "RETAINED_UNCONFIRMED"
}
