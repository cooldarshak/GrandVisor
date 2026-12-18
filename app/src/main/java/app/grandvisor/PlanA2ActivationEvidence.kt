package app.grandvisor

import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/** Bounded observer for actual experimental effects, enabled only during an
 * automatic A2 arm. Process-scoped counts are not attribution to a particular
 * decoder/lease, scanout or proof of numerical parity across the entire run.
 * The independent owner/epoch transcripts remain the qualification evidence. */
internal object PlanA2ActivationEvidence {
    enum class Event {
        SELECTION_SHADOW_MATCH, SELECTION_CANDIDATE_MATCH, SEEK_SHADOW_MATCH, SEEK_CANDIDATE_MATCH,
        CONTROL_SHADOW_MATCH, CONTROL_CANDIDATE_MATCH, SELECTION_FALLBACK,
        ARCHIVE_GROUP_MATCH, ARCHIVE_METADATA_MATCH, ARCHIVE_MODEL_FALLBACK,
        INDEX_CANDIDATE_HIT, INDEX_CANDIDATE_MISS, INDEX_CANDIDATE_FALLBACK,
        LANE_APPLIED, LANE_FALLBACK, TOWER_ORDER_APPLIED, TOWER_ORDER_FALLBACK,
        DESCRIPTOR_ELIGIBLE, DESCRIPTOR_NOT_ELIGIBLE,
        DESCRIPTOR_CREATED, MAP_NATIVE_DRAW, MAP_FALLBACK,
        MAP_FUSED_DRAW, MAP_LEGACY_PACKET_DRAW, METADATA_NATIVE_PAYLOAD_READ, METADATA_PAYLOAD_FALLBACK, HUD_RETAINED_POSE_APPLIED, HUD_RETAINED_POSE_REJECTED, METADATA_NATIVE_MUTATION_APPLIED,
        SOURCE_TIMELINE_TRANSFERRED, SOURCE_TIMELINE_FALLBACK, SELECTION_NATIVE_PUBLICATION
    }
    /** Actual candidate boundary work; process-scoped, not proof that all
     * other JNI callers have been instrumented. Bytes are payload bytes and
     * do not claim total heap, GPU or platform copy sizes. */
    enum class Metric {
        HUD_PRESENCE_JNI_CALLS, HUD_PRESENCE_INPUT_BYTES, HUD_PRESENCE_OUTPUT_BYTES,
        HUD_UPLOAD_JNI_CALLS, HUD_UPLOAD_PIXEL_COPY_BYTES,
        HUD_DRAW_JNI_CALLS, HUD_PLACEMENT_PACKET_BYTES, HUD_KOTLIN_PLACEMENT_RECORDS, TOWER_ROW_INTERVAL_REUSE, HUD_LEASED_POSITION_FRAMES,
        TOWER_ROW_REPLAY, TOWER_ROW_REBUILT, TOWER_WIDTH_MEASURE, TOWER_WIDTH_HIT, TOWER_WIDTH_EVICT,
        TOWER_ASSET_EVICT_BYTES, TOWER_BASE_UPLOAD_BYTES, TOWER_SECTOR_UPLOAD_BYTES, TOWER_TYRE_UPLOAD_BYTES,
        HUD_NATIVE_UPLOAD_BYTES, HUD_ATLAS_UPLOAD_BYTES, HUD_STANDALONE_UPLOAD_BYTES,
        TOWER_ROW_REPOSITION, TOWER_ASSET_CREATED_BYTES,
        MAP_LABEL_REUSED, MAP_LABEL_CREATED_BYTES, MAP_LABEL_EVICT_BYTES,
        TOWER_RANK_PACK, TOWER_RANK_PACKET_REUSE, TOWER_REFERENCE_SORT,
        MAP_POSE_FUSED_FRAME, MAP_POSE_PACKET_FRAME, MAP_POSE_REFERENCE_FRAME,
        ORIGIN_RECOVERY_REFERENCE_DECISION,
        HUD_DESCRIPTOR_PACKS, HUD_DIRECT_TEXTURE_ACCEPTED, HUD_TEXTURE_CONVERSIONS,
        TOWER_BASELINE_HIT, TOWER_BASELINE_MEASURE, TOWER_TEXT_DRAW_CALLS,
        TOWER_TEXT_DRAW_NS, TOWER_TEXT_MEASURE_NS, TOWER_RASTER_PAINT_NS,
        TOWER_RASTER_CREATED_BYTES, TOWER_RASTER_PIN_BYTES, TOWER_RASTER_UNPIN_BYTES,
        TOWER_RASTER_RECYCLED_BYTES, TOWER_VISUAL_KEYS_REUSED, TOWER_VISUAL_KEYS_BUILT, TOWER_SPEED_INTERVAL_REUSE, CONTROL_REFERENCE_DECISION,
        CONTROL_QUALITY_REQUESTED, CONTROL_QUALITY_COMPLETED, CONTROL_QUALITY_FAILED, CONTROL_QUALITY_SKIPPED,
        CONTROL_AUDIO_REQUESTED, CONTROL_AUDIO_COMPLETED, CONTROL_AUDIO_FAILED, CONTROL_AUDIO_SKIPPED,
        CONTROL_SPEED_REQUESTED, CONTROL_SPEED_COMPLETED, CONTROL_SPEED_FAILED, CONTROL_SPEED_SKIPPED,
        CONTROL_DECODER_REQUESTED, CONTROL_DECODER_COMPLETED, CONTROL_DECODER_FAILED, CONTROL_DECODER_SKIPPED,
        CONTROL_CAST_REQUESTED, CONTROL_CAST_COMPLETED, CONTROL_CAST_FAILED, CONTROL_CAST_SKIPPED,
        CONTROL_LAYOUT_REQUESTED, CONTROL_LAYOUT_COMPLETED, CONTROL_LAYOUT_FAILED, CONTROL_LAYOUT_SKIPPED,
        CONTROL_DISCARDED,
        SELECTION_REFERENCE_DECISION, SELECTION_NATIVE_DECISION, SEEK_REFERENCE_DECISION, INDEX_REFERENCE_LOOKUP,
        LANE_NATIVE_ADMISSION, LANE_REFERENCE_ADMISSION
    }
    /** Bounded diagnostic-only boundary clocks; payload bytes are declared
     * lengths, not allocator or total copy counts. JNI wall time includes
     * native lock waits, not separately attributed contention. */
    enum class BoundaryOp { MAP_FUSED_JNI, MAP_LEGACY_JNI, CIRCUIT_OUTLINE_JNI, TOWER_ORDER_JNI,
        SEEK_JNI, CONTROL_JNI, SELECTION_JNI, LANE_JNI, INDEX_JNI, METADATA_DIRECT_READ, METADATA_DIRECT_WRITE, HUD_GL_POSE_JNI, HUD_GL_FULL_JNI, HUD_GL_PRESENCE_JNI, HUD_GL_UPLOAD_JNI, TIMING_BOUND_FLOOR_JNI, ARCHIVE_DEMAND_JNI, CAST_PREDICTION_JNI, INDEX_MUTATION_JNI, ARCHIVE_WORKERS_JNI, ORIGIN_RECOVERY_JNI, TOWER_BATCH_ORDER_JNI,
        EFFECT_RESERVE_JNI, EFFECT_CLAIM_JNI, RESTORE_CLAIM_JNI }
    internal data class BoundaryRow(val threadId:Long,val op:BoundaryOp,val calls:Long,val accepted:Long,
        val inputBytes:Long,val outputBytes:Long,val wallNs:Long,val threadName:String,val linuxTid:Int?)
    internal data class BoundarySnapshot(val rows:List<BoundaryRow>,val busyThreads:Set<Long>,val dropped:Long)
    private const val BOUNDARY_WORDS=5
    private class BoundaryThread(val name:String,val linuxTid:Int?) {
        val values=AtomicLongArray(BoundaryOp.entries.size*BOUNDARY_WORDS)
        val revision=java.util.concurrent.atomic.AtomicLong()
        /** One writer thread per row. Endpoint sampler never locks the writer. */
        fun stable():LongArray? {
            repeat(3){
                val before=revision.get()
                if(before and 1L==0L){
                    val copy=LongArray(values.length()){values.get(it)}
                    if(revision.get()==before)return copy
                }
            }
            return null
        }
    }
    class Session internal constructor(internal val startMonoNs:Long) {
        internal val counts=AtomicLongArray(Event.entries.size)
        internal val metrics=AtomicLongArray(Metric.entries.size)
        private val boundaryThreads=java.util.concurrent.ConcurrentHashMap<Long,BoundaryThread>()
        internal val droppedBoundaryCalls=java.util.concurrent.atomic.AtomicLong()
        private fun thread(id:Long):BoundaryThread? = boundaryThreads[id] ?: synchronized(boundaryThreads){
            boundaryThreads[id]?:if(boundaryThreads.size>=32)null else {
                val tid=try{android.os.Process.myTid().takeIf{it>0}}catch(_:RuntimeException){null}catch(_:LinkageError){null}
                BoundaryThread(Thread.currentThread().name.take(80),tid).also{boundaryThreads[id]=it}
            }
        }
        internal fun boundary(op:BoundaryOp,accepted:Boolean,input:Long,output:Long,elapsed:Long){
            val counter=thread(Thread.currentThread().id)?:run{droppedBoundaryCalls.incrementAndGet();return}
            val base=op.ordinal*BOUNDARY_WORDS
            counter.revision.incrementAndGet()
            try{
                counter.values.incrementAndGet(base)
                if(accepted)counter.values.incrementAndGet(base+1)
                counter.values.addAndGet(base+2,input)
                if(accepted)counter.values.addAndGet(base+3,output)
                counter.values.addAndGet(base+4,elapsed)
            }finally{counter.revision.incrementAndGet()}
        }
        internal fun boundarySnapshot():BoundarySnapshot {
            val rows=ArrayList<BoundaryRow>();val busy=HashSet<Long>()
            for((thread,counter) in boundaryThreads.entries.sortedBy{it.key}){
                val values=counter.stable()
                if(values==null){busy+=thread;continue}
                for(op in BoundaryOp.entries){
                    val base=op.ordinal*BOUNDARY_WORDS
                    val calls=values[base]
                    if(calls>0)rows+=BoundaryRow(thread,op,calls,values[base+1],values[base+2],values[base+3],values[base+4],counter.name,counter.linuxTid)
                }
            }
            return BoundarySnapshot(rows,busy,droppedBoundaryCalls.get())
        }
        internal fun boundaryRows():List<BoundaryRow> = boundarySnapshot().rows
    }
    private val active=AtomicReference<Session?>()
    fun begin():Session=Session(System.nanoTime()).also { check(active.compareAndSet(null,it)) }
    fun mark(event:Event) { active.get()?.counts?.incrementAndGet(event.ordinal) }
    /** Only nonnegative bounded increments are accepted; inactive = no work. */
    fun record(metric:Metric,amount:Long=1L) {
        if(amount<0L)return
        active.get()?.metrics?.addAndGet(metric.ordinal,amount)
    }
    // Capture this observer once. A reentrant effect can close it or open another.
    fun controlObserver():Session? = active.get()
    fun boundaryStart():Long {
        val session=active.get()?:return 0L
        val started=System.nanoTime()
        return if(active.get()===session)started else 0L
    }
    fun boundaryFinish(op:BoundaryOp,startNs:Long,accepted:Boolean,inputBytes:Long,outputBytes:Long){
        if(startNs==0L||inputBytes<0||outputBytes<0)return
        val session=active.get()?:return
        if(startNs<session.startMonoNs)return
        val elapsed=System.nanoTime()-startNs
        if(elapsed>=0)session.boundary(op,accepted,inputBytes,outputBytes,elapsed)
    }
    class Window internal constructor(internal val session:Session,internal val startMonoNs:Long,
        internal val before:LongArray,internal val metricsBefore:LongArray,internal val boundaryBefore:BoundarySnapshot)
    data class WindowResult(val startMonoNs:Long,val endMonoNs:Long,val counts:LongArray,
        val metrics:LongArray,internal val boundaryRows:List<BoundaryRow>,internal val busyBoundaryThreads:Int,internal val droppedBoundaryCalls:Long)
    fun beginWindow():Window?{
        val session=active.get()?:return null
        val start=System.nanoTime()
        return Window(session,start,LongArray(Event.entries.size){session.counts.get(it)},
            LongArray(Metric.entries.size){session.metrics.get(it)},session.boundarySnapshot())
    }
    fun finishWindow(window:Window):WindowResult?{
        if(active.get()!==window.session)return null
        val counts=LongArray(Event.entries.size){window.session.counts.get(it)-window.before[it]}
        val metrics=LongArray(Metric.entries.size){window.session.metrics.get(it)-window.metricsBefore[it]}
        val after=window.session.boundarySnapshot()
        val busy=window.boundaryBefore.busyThreads+after.busyThreads
        val before=window.boundaryBefore.rows.associateBy{it.threadId to it.op}
        val deltas=after.rows.mapNotNull{row->
            if(row.threadId in busy)return@mapNotNull null
            val prior=before[row.threadId to row.op]
            val calls=row.calls-(prior?.calls?:0L)
            if(calls==0L)return@mapNotNull null
            row.copy(calls=calls,accepted=row.accepted-(prior?.accepted?:0L),
                inputBytes=row.inputBytes-(prior?.inputBytes?:0L),outputBytes=row.outputBytes-(prior?.outputBytes?:0L),
                wallNs=row.wallNs-(prior?.wallNs?:0L))
        }
        val dropped=after.dropped-window.boundaryBefore.dropped
        val end=System.nanoTime()
        if(active.get()!==window.session||metrics.any{it<0}||counts.any{it<0}||dropped<0||deltas.any{it.calls<=0||it.accepted !in 0..it.calls||it.inputBytes<0||it.outputBytes<0||it.wallNs<0})return null
        return WindowResult(window.startMonoNs,end,counts,metrics,deltas,busy.size,dropped)
    }
    /** Perfetto slices are nested on the executing thread, so an offline
     * reader can match reference work to the specific render invocation. */
    internal inline fun <T> renderStage(name:String,work:()->T):T {
        if(!renderTracing())return work()
        android.os.Trace.beginSection(name)
        try { return work() } finally { android.os.Trace.endSection() }
    }

    internal fun renderTracing():Boolean = active.get()!=null && android.os.Trace.isEnabled()

    fun end(session:Session) { active.compareAndSet(session,null) }
}
