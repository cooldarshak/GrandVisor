package app.grandvisor.tiled

import android.os.SystemClock
import app.grandvisor.DiagnosticLogs
import app.grandvisor.NativeSessionShadow

/** A2 observation only, scoped to one authorized HLS capture. Native gets
 * an opaque exact resource identity, kind and bounded byte forecast, never
 * the URI, authorization, body or cache. No actual caller deadline is known
 * at this layer; native lane model is not evidence of wire timing. */
internal class ArchiveMetadataSchedulerShadow : AutoCloseable {
    private data class Active(val source:Long,val ticket:Long)
    private val active=HashMap<Any,Active>()
    private var serial=0L
    private val trace=ArchiveModelTrace("METADATA")
    private var handle=0L
    private var scope:Any?=null
    private var retired=false
    private var events=0
    private var workerLimit=4
    enum class Observation { OFF, UNOPENED, OBSERVING, RETIRED }

    /** The model has fixed capacity after open. Retire only the observation
     * if it cannot represent a change to the real worker limit. */
    @Synchronized fun setWorkerLimit(workers:Int): Observation {
        require(workers in 1..8)
        if (retired) return Observation.RETIRED
        if (handle != 0L && workerLimit != workers) {
            trace.invalidate()
            close()
            return Observation.RETIRED
        }
        workerLimit=workers
        return if (handle == 0L) Observation.UNOPENED else Observation.OBSERVING
    }
    private fun report(stage:String,kind:Int,verdict:String){
        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",
            "A2_ARCHIVE_METADATA_SCHEDULER stage=$stage kind=$kind verdict=$verdict events=$events scope=CALLABLE_LANE_ONLY_DEADLINE_UNKNOWN")
    }
    @Synchronized fun begin(kind:Int,key:Any,networkScope:Any?,optional:Boolean,cap:Long):Long {
        if(retired)return 0
        if(!ArchiveSchedulerShadow.enabled||!DiagnosticLogs.recording){close();return 0}
        if(networkScope==null||scope!=null&&scope!=networkScope||events>=4096||active.size>=32){
            trace.invalidate();report("OWNER_OR_CAPACITY",kind,"UNQUALIFIED");close();return 0
        }
        scope=networkScope
        if(handle==0L){
            handle=attempt{NativeSessionShadow.nativeSchedulerOpenMetadata(NativeSessionShadow.VERSION,1,workerLimit)}
            trace.record("OPEN","epoch=1 workers=$workerLimit",handle>0)
            if(handle<=0){report("OPEN",kind,"UNQUALIFIED");close();return 0}
        }
        // Distinguish duplicate actual producer from native candidate join.
        val source=active[key]?.source?:++serial
        val now=SystemClock.elapsedRealtime()
        val ticket=attempt{NativeSessionShadow.nativeSchedulerAdmitMetadata(NativeSessionShadow.VERSION,
            handle,1,kind,source,optional,now,cap)}
        val admitted=ticket>0&&!active.containsKey(key)
        trace.record("ADMIT","epoch=1 kind=$kind source=$source optional=${if(optional)1 else 0} now=$now charge=$cap ticket=$ticket",admitted)
        val started=admitted&&event(1,ticket,now)
        if(admitted)trace.record("EVENT","op=1 ticket=$ticket arg=$now",started)
        if(!started){
            report("ADMISSION_OR_LANE",kind,"UNQUALIFIED");close();return 0
        }
        active[key]=Active(source,ticket)
        events++
        report("CALLABLE_ENTER",kind,"MATCH")
        return ticket
    }
    @Synchronized fun end(kind:Int,key:Any,ticket:Long){
        if(retired||ticket<=0)return
        val ok=active[key]?.ticket==ticket&&event(2,ticket,1)
        trace.record("EVENT","op=2 ticket=$ticket arg=1",ok)
        if(!ok){
            report("CALLABLE_EXIT",kind,"UNQUALIFIED");close();return
        }
        active.remove(key);events++
        report("CALLABLE_EXIT",kind,"MATCH")
    }
    @Synchronized fun cacheHit(kind:Int,local:Boolean){
        if(retired||!ArchiveSchedulerShadow.enabled||!DiagnosticLogs.recording)return
        if(++events>4096){trace.invalidate();report("TRACE_LIMIT",kind,"UNQUALIFIED");close();return}
        // Real Kotlin validated cache consumption, not a native cache hit.
        report(if(local)"LOCAL_CACHE_HIT" else "FINITE_CACHE_HIT",kind,"KOTLIN_CONSUMPTION_ONLY")
    }
    private fun attempt(work:()->Long)=try{work()}catch(_:Exception){0L}catch(_:LinkageError){0L}
    private fun event(op:Int,ticket:Long,arg:Long)=attempt{
        NativeSessionShadow.nativeSchedulerEvent(NativeSessionShadow.VERSION,handle,op,ticket,arg).toLong()
    }==1L
    @Synchronized override fun close(){
        if(retired)return
        retired=true
        if(handle>0){
            val clean=active.isEmpty()
            val released=event(3,0,0)
            trace.record("CLOSE","",clean&&released)
            report("SHADOW_CLOSE",0,if(released)"RETIRED_MODEL_ONLY" else "UNCONFIRMED")
        }
        handle=0;scope=null;active.clear()
    }
}
