package app.grandvisor.tiled

import android.os.SystemClock
import app.grandvisor.DiagnosticLogs
import app.grandvisor.NativeSessionShadow

/** Explicit A2 diagnostic for a newly constructed archive session. Native
 * schedules a parallel model, never starts/cancels a real request. Any mismatch
 * or unavailable operation retires the observer with an unqualified receipt. */
internal class ArchiveSchedulerShadow : AutoCloseable {
    companion object { @Volatile var enabled=false }
    private val trace=ArchiveModelTrace("GROUP")
    private var handle=0L
    private var retired=false
    private var matches=0
    private val outstanding=HashSet<Long>()
    class Ticket internal constructor(val handle:Long,val native:Long)
    @Synchronized fun admit(epoch:Long,number:Int,optional:Boolean,remainingNs:Long,charge:Long):Ticket? {
        if(retired)return null
        if(!enabled||!DiagnosticLogs.recording){close();return null}
        if(remainingNs<=0||charge<=0){trace.invalidate();return null}
        if(handle==0L){
            handle=attempt { NativeSessionShadow.nativeSchedulerOpen(NativeSessionShadow.VERSION,epoch+1) }
            trace.record("OPEN","epoch=${epoch+1}",handle>0)
            if(handle<=0){decline("OPEN");return null}
        }
        val now=SystemClock.elapsedRealtime()
        val deadline=now+(remainingNs+999_999L)/1_000_000L
        val ticket=attempt { NativeSessionShadow.nativeSchedulerAdmit(NativeSessionShadow.VERSION,handle,epoch+1,number,optional,now,deadline,charge) }
        trace.record("ADMIT","epoch=${epoch+1} group=$number optional=${if(optional)1 else 0} now=$now deadline=$deadline charge=$charge ticket=$ticket",ticket>0)
        if(ticket<=0){decline("ADMIT");return null}
        outstanding+=ticket
        report("ADMIT",number,"MATCH")
        return Ticket(handle,ticket)
    }
    @Synchronized fun start(ticket:Ticket?,number:Int) {
        if(!owns(ticket))return
        val now=SystemClock.elapsedRealtime()
        val ok=event(1,ticket!!.native,now)
        trace.record("EVENT","op=1 ticket=${ticket.native} arg=$now",ok)
        if(ok)report("START",number,"MATCH") else decline("DISPATCH")
    }
    @Synchronized fun finish(ticket:Ticket?,number:Int,started:Boolean) {
        if(!owns(ticket))return
        val arg=if(started)1L else 0L
        val ok=event(2,ticket!!.native,arg)
        trace.record("EVENT","op=2 ticket=${ticket.native} arg=$arg",ok)
        if(ok){outstanding.remove(ticket.native);report(if(started)"CALLABLE_EXIT" else "QUEUED_CANCEL",number,"MATCH")}
        else decline("RETIREMENT")
    }
    private fun owns(ticket:Ticket?)=ticket!=null&&!retired&&handle>0&&ticket.handle==handle
    private fun event(op:Int,ticket:Long,arg:Long)=attempt { NativeSessionShadow.nativeSchedulerEvent(NativeSessionShadow.VERSION,handle,op,ticket,arg).toLong() }==1L
    private fun attempt(work:()->Long)=try{work()}catch(_:Exception){0L}catch(_:LinkageError){0L}
    private fun report(stage:String,number:Int,verdict:String){
        if(verdict=="MATCH")matches++
        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2","A2_ARCHIVE_SCHEDULER stage=$stage group=$number verdict=$verdict matchedEvents=$matches scope=GROUP_LANE_FORECAST_ONLY")
    }
    private fun decline(stage:String){trace.invalidate();report(stage,-1,"UNQUALIFIED");close()}
    @Synchronized override fun close(){
        if(retired)return
        retired=true
        if(handle>0){
            val released=event(3,0,0)
            trace.record("CLOSE","",released&&outstanding.isEmpty())
            outstanding.clear()
            report("SHADOW_REGISTRY_CLOSE",-1,if(released)"RETIRED_MODEL_ONLY" else "UNCONFIRMED")
        }
        handle=0
    }
}
