package app.grandvisor

import app.grandvisor.tiled.MetadataIndexShadow
import java.io.File
import kotlin.random.Random

private fun replay(lines:Sequence<String>):Int {
    data class Trace(val handle:Long,var seq:Int=0,var closed:Boolean=false,
                     var baseEpoch:Long?=null,var controls:Long=0)
    val traces=mutableMapOf<Long,Trace>()
    var controls=0
    val version=NativeSessionShadow.VERSION
    try {
        for(line in lines) {
            if("A2_SHADOW_TRACE" in line && "UNQUALIFIED" in line)error("truncated trace")
            val kind=listOf("A31_SESSION_CONTROL","A2_SELECTION_SHADOW","A3_SESSION","A2_SEEK_SHADOW","A3_SEEK","A2_CONTROL_SHADOW","A3_CONTROL").firstOrNull{"$it " in line}?:continue
            val fields=line.substringAfter(kind).trim().split(' ').mapNotNull{
                val p=it.split('=',limit=2);if(p.size==2)p[0] to p[1] else null
            }.toMap()
            check(fields["verdict"] !in setOf("UNQUALIFIED","UNAVAILABLE")){"unqualified live observation"}
            if(kind=="A2_CONTROL_SHADOW"||kind=="A3_CONTROL"){
                fun n(k:String)=fields.getValue(k).toInt()
                check(NativeSessionShadow.nativeControlDecision(version,n("op"),n("first"),n("second"),n("flags"))==n(if(kind=="A3_CONTROL")"actual" else "expected"))
                if(kind=="A3_CONTROL")check(fields["verdict"]=="AUTHORITATIVE")
                controls++;continue
            }
            val id=fields.getValue("trace").toLong()
            if (kind=="A31_SESSION_CONTROL") {
                val trace=traces.getValue(id)
                val epoch=fields.getValue("epoch").toLong()
                val base=checkNotNull(trace.baseEpoch)
                val serial=fields.getValue("sequence").toLong()
                check(!trace.closed && epoch>=base && serial==trace.controls+1)
                fun n(key:String)=fields.getValue(key).toInt()
                val wire=NativeSessionShadow.nativeSessionControl(version,trace.handle,epoch-base,serial,
                    n("op"),n("first"),n("second"),n("flags"))
                check(wire in 1..4 && wire==n("wire")){"session replay differs at trace=$id serial=$serial"}
                trace.controls=serial
                controls++
                continue
            }
            val close=fields["close"]
            if(close!=null){
                val trace=traces.getValue(id)
                check(!trace.closed&&fields.getValue("events").toInt()==trace.seq)
                if (trace.controls>0L || "controls" in fields)
                    check(trace.controls==fields.getValue("controls").toLong()){"truncated control stream"}
                if(close=="DEFERRED")continue
                check(close=="CONFIRMED")
                check(NativeSessionShadow.nativeClose(version,trace.handle)==1)
                trace.closed=true
                continue
            }
            val trace=traces.getOrPut(id){
                check(traces.size<64)
                Trace(NativeSessionShadow.nativeOpen(version).also{check(it>0)})
            }
            check(!trace.closed&&fields.getValue("seq").toInt()==++trace.seq)
            if(trace.seq==1 && fields["authority"]=="CANDIDATE") {
                check(kind=="A2_SELECTION_SHADOW" && fields["op"]=="4")
                trace.baseEpoch=fields.getValue("epoch").toLong().also { check(it>=0) }
            }
            val expected=fields.getValue(if(kind=="A3_SESSION"||kind=="A3_SEEK")"state" else "expected").split(',').map(String::toLong).toLongArray()
            check(fields["verdict"]==when(kind){"A3_SESSION"->"AUTHORITATIVE";"A3_SEEK"->"RESULT";else->"MATCH"})
            val out=LongArray(expected.size)
            val op=fields.getValue("op").toInt();val arg=fields.getValue("arg").toLong()
            val result=if(kind=="A2_SELECTION_SHADOW"||kind=="A3_SESSION")
                NativeSessionShadow.nativeCommand(version,trace.handle,op,arg,fields.getValue("request").toLong(),out)
            else NativeSessionShadow.nativeSeekCommand(version,trace.handle,op,arg,out)
            check(result==1&&out.contentEquals(expected)){"native replay differs at trace=$id seq=${trace.seq}"}
        }
        check(traces.isNotEmpty()&&traces.values.all{it.closed}){"missing exact terminal receipt"}
        return traces.values.sumOf{it.seq}+controls
    }finally{traces.values.filterNot{it.closed}.forEach{NativeSessionShadow.nativeRetireAfterDrain(version,it.handle)}}
}

/** Replay exact recorded scalar scheduler/index commands against actual JNI.
 * Every trace must begin with OPEN and end with CLOSE. No live provider,
 * deadlines absent in original metadata calls, or physical evidence claimed. */
private fun replayModels(lines:Sequence<String>):Int {
    data class Model(val kind:String,val handle:Long,var seq:Int=0,
                     var closed:Boolean=false,val outstanding:MutableSet<Long> = mutableSetOf())
    val models=mutableMapOf<Long,Model>()
    val version=NativeSessionShadow.VERSION
    try {
        for(line in lines) {
            if("A2_MODEL_TRACE" !in line)continue
            val fields=line.substringAfter("A2_MODEL_TRACE").trim().split(' ').mapNotNull {
                val p=it.split('=',limit=2);if(p.size==2)p[0] to p[1] else null
            }.toMap()
            check(fields["verdict"]=="MATCH"){"unqualified model capture"}
            fun n(key:String)=fields.getValue(key).toLong()
            fun int(key:String)=Math.toIntExact(n(key))
            val kind=fields.getValue("model")
            val id=n("trace")
            val cmd=fields.getValue("cmd")
            val seq=int("seq")
            if(cmd=="OPEN"){
                check(seq==1&&id>0&&id !in models&&models.size<64)
                val h=when(kind){
                    "GROUP"->NativeSessionShadow.nativeSchedulerOpen(version,n("epoch"))
                    "METADATA"->NativeSessionShadow.nativeSchedulerOpenMetadata(version,n("epoch"),
                        fields["workers"]?.toInt()?:4)
                    "INDEX"->NativeSessionShadow.nativeMetadataIndexOpen(version)
                    else->error("unknown model type")
                }
                check(h>0)
                models[id]=Model(kind,h,1)
                continue
            }
            val model=models.getValue(id)
            check(!model.closed&&kind==model.kind&&seq==++model.seq&&seq<=4096)
            val h=model.handle
            when(cmd){
                "ADMIT"->{
                    val opt=int("optional")
                    check(opt in 0..1)
                    val result=when(kind){
                        "GROUP"->NativeSessionShadow.nativeSchedulerAdmit(version,h,n("epoch"),int("group"),opt==1,n("now"),n("deadline"),n("charge"))
                        "METADATA"->NativeSessionShadow.nativeSchedulerAdmitMetadata(version,h,n("epoch"),int("kind"),n("source"),opt==1,n("now"),n("charge"))
                        else->error("unexpected admission")
                    }
                    check(result==n("ticket")&&result>0&&model.outstanding.add(result))
                }
                "EVENT"->{
                    check(kind!="INDEX")
                    val ticket=n("ticket")
                    val op=int("op")
                    val argument=n("arg")
                    check(ticket in model.outstanding&&op in 1..2)
                    if(op==2)check(argument in 0L..1L)
                    check(NativeSessionShadow.nativeSchedulerEvent(version,h,op,ticket,argument)==1)
                    if(op==2)check(model.outstanding.remove(ticket))
                }
                "INDEX"->{
                    check(kind=="INDEX")
                    val keys=fields.getValue("keys").let{if(it=="-")LongArray(0) else it.split(',').map(String::toLong).toLongArray()}
                    check(keys.size<=MetadataIndexShadow.MAX_PLAYLISTS+MetadataIndexShadow.MAX_INITS&&keys.all{it>0}&&keys.toSet().size==keys.size)
                    val result=NativeSessionShadow.nativeMetadataIndexCommand(version,h,int("op"),int("kind"),n("key"),n("scope"),n("at"),n("weight"),int("flags"),keys)
                    if(fields["expected"]=="NATIVE")check(result==int("actual")&&result in 2..3)
                    else check(result==int("expected"))
                }
                "CLOSE"->{
                    check(model.outstanding.isEmpty())
                    val result=if(kind=="INDEX")NativeSessionShadow.nativeMetadataIndexClose(version,h)
                        else NativeSessionShadow.nativeSchedulerEvent(version,h,3,0,0)
                    check(result==1);model.closed=true
                }
                else->error("unknown command")
            }
        }
        check(models.isNotEmpty()&&models.values.all{it.closed&&it.seq>=3}){"missing complete model observations"}
        return models.values.sumOf{it.seq}
    } finally {
        models.values.filterNot{it.closed}.forEach{
            if(it.kind=="INDEX")NativeSessionShadow.nativeMetadataIndexClose(version,it.handle)
            else NativeSessionShadow.nativeSchedulerEvent(version,it.handle,3,0,0)
        }
    }
}

/** One process's complete observed lane transcripts: reject fallback,
 * unconfirmed retirement, omitted transitions, and incomplete active work. */
private fun replayLanes(lines:Sequence<String>):Int {
    data class Lane(val handle:Long,var seq:Int=0,var closing:Boolean=false,var retired:Boolean=false,
                    var active:Long?=null,val queued:MutableSet<Long> = mutableSetOf())
    val lanes=mutableMapOf<Long,Lane>()
    val version=NativeSessionShadow.VERSION
    try {
        for(line in lines) {
            if("A3_NATIVE_ARCHIVE_LANE" !in line)continue
            val pairs=line.substringAfter("A3_NATIVE_ARCHIVE_LANE").trim().split(' ').map {
                val p=it.split('=',limit=2);check(p.size==2);p[0] to p[1]
            }
            val fields=pairs.toMap();check(fields.size==pairs.size)
            fun n(k:String)=fields.getValue(k).toLong()
            fun int(k:String)=Math.toIntExact(n(k))
            val id=n("trace");check(id>0)
            if(fields["op"]=="OPEN"){
                check(fields.keys==setOf("trace","op","cap","verdict"))
                check(id !in lanes&&lanes.size<64&&fields["verdict"]=="ACTIVE")
                val cap=int("cap");check(cap in 0..16)
                val handle=NativeSessionShadow.nativeLaneOpen(version,cap);check(handle>0)
                lanes[id]=Lane(handle);continue
            }
            val lane=lanes.getValue(id);check(!lane.retired)
            if(fields.containsKey("close")){
                check(fields.keys==setOf("trace","events","close","scope"))
                check(fields["close"]=="CONFIRMED"&&fields["scope"]=="ADMISSION_AUTHORITY")
                check(int("events")==lane.seq&&lane.closing&&lane.active==null&&lane.queued.isEmpty())
                check(NativeSessionShadow.nativeLaneRetire(version,lane.handle)==1)
                lane.retired=true;continue
            }
            check(fields.keys==setOf("trace","seq","op","ticket","actual","verdict","authority"))
            check(fields["verdict"]=="APPLIED"&&fields["authority"]=="RUST"&&int("seq")==++lane.seq&&lane.seq<=4096)
            val op=int("op");val ticket=n("ticket");val actual=int("actual")
            check(actual in 1..7)
            check(NativeSessionShadow.nativeLaneEvent(version,lane.handle,op,ticket)==actual)
            when(op){
                1->when(actual){1->{check(lane.active==null);lane.active=ticket};2->check(lane.queued.add(ticket));3,4->Unit;else->error("bad enter")}
                2->check(ticket in lane.queued&&actual in setOf(4,5,6))
                3->{check(actual==1&&lane.active==null&&lane.queued.remove(ticket));lane.active=ticket}
                4->check(actual==7&&lane.queued.remove(ticket))
                5->{check(actual==7&&lane.active==ticket);lane.active=null}
                6->{check(actual==7&&ticket==0L&&!lane.closing);lane.closing=true}
                7->if(actual==1){check(lane.active==null&&lane.queued.remove(ticket));lane.active=ticket}
                    else check(actual in setOf(4,6)&&ticket in lane.queued)
                else->error("unknown lane operation")
            }
        }
        check(lanes.isNotEmpty()&&lanes.values.all{it.retired}){"missing complete lane terminal receipt"}
        return lanes.values.sumOf{it.seq}
    } finally { lanes.values.filterNot{it.retired}.forEach{NativeSessionShadow.nativeLaneRetire(version,it.handle)} }
}

/** Actual production Kotlin lane owner plus actual native candidate, with
 * controlled local callable effects only (no provider/physical claim). */
private fun probeArchiveLaneOwner() {
    val candidate=app.grandvisor.tiled.ArchiveLaneCandidate.Companion
    val previous=candidate.enabled
    candidate.enabled=true
    val pool=java.util.concurrent.Executors.newFixedThreadPool(3)
    val seconds=java.util.concurrent.TimeUnit.SECONDS
    val limit=seconds.toNanos(5)
    fun queued(owner:app.grandvisor.tiled.ArchiveWorkAdmission,expected:Int) {
        val start=System.nanoTime()
        while(owner.queued()!=expected){
            check(System.nanoTime()-start<limit){"lane wait did not reach $expected"}
            Thread.yield()
        }
    }
    val logsStart=android.util.Log.events.size
    try {
        app.grandvisor.tiled.ArchiveWorkAdmission(2).use { owner->
            val active=java.util.concurrent.CountDownLatch(1)
            val release=java.util.concurrent.CountDownLatch(1)
            val order=java.util.Collections.synchronizedList(mutableListOf<Int>())
            try {
                val first=pool.submit<Int>{owner.run(limit){active.countDown();check(release.await(5,seconds));order.add(0);0}}
                check(active.await(5,seconds))
                val second=pool.submit<Int>{owner.run(limit){order.add(1);1}}
                queued(owner,1)
                val third=pool.submit<Int>{owner.run(limit){order.add(2);2}}
                queued(owner,2)
                val full=runCatching{owner.run(limit){error("full queue ran work")}}.exceptionOrNull()
                check(full is app.grandvisor.tiled.ArchiveVodMediaException && full.retryable)
                release.countDown()
                check(first.get(5,seconds)==0 && second.get(5,seconds)==1 && third.get(5,seconds)==2)
                check(order==listOf(0,1,2))
            } finally { release.countDown() }
        }
        app.grandvisor.tiled.ArchiveWorkAdmission(1).use { owner->
            val active=java.util.concurrent.CountDownLatch(1)
            val release=java.util.concurrent.CountDownLatch(1)
            try {
                val first=pool.submit<Int>{owner.run(limit){active.countDown();check(release.await(5,seconds));7}}
                check(active.await(5,seconds))
                val waiter=pool.submit<Int>{owner.run(limit){error("closed waiter ran work")}}
                queued(owner,1)
                owner.close()
                val closed=runCatching{waiter.get(5,seconds)}.exceptionOrNull()
                check(closed is java.util.concurrent.ExecutionException && closed.cause is java.io.IOException)
                check(!first.isDone)
                release.countDown()
                check(first.get(5,seconds)==7)
            } finally { release.countDown() }
        }
        val normalLogs=android.util.Log.events.drop(logsStart).filter{"A3_NATIVE_ARCHIVE_LANE" in it}
        check(normalLogs.count{"op=7 " in it && "actual=1 " in it && "verdict=APPLIED" in it}==2)
        check(normalLogs.none{"op=3 " in it || "op=2 " in it})
        check(normalLogs.any{"op=4 " in it && "verdict=APPLIED" in it})
        check(normalLogs.count{"close=CONFIRMED" in it}==2)
        check(normalLogs.none{"FALLBACK" in it || "UNAVAILABLE" in it || "UNCONFIRMED" in it})
        check(replayLanes(normalLogs.asSequence())==normalLogs.count{"seq=" in it})
        check(runCatching{replayLanes(normalLogs.dropLast(1).asSequence())}.isFailure)
        check(runCatching{replayLanes(normalLogs.map{if("seq=1 " in it)it.replace("actual=1","actual=2")else it}.asSequence())}.isFailure)
        // Deliberately corrupt the JNI return after its real native mutation.
        // The validated Kotlin owner must retire that model and run once.
        var modelCalls=0
        var effects=0
        val v=NativeSessionShadow.VERSION
        val divergent=app.grandvisor.tiled.ArchiveLaneCandidate(1,event={h,op,ticket->
            val actual=NativeSessionShadow.nativeLaneEvent(v,h,op,ticket)
            modelCalls++
            if(op==candidate.ENTER) { check(actual==candidate.ACTIVE);candidate.QUEUED } else actual
        })
        app.grandvisor.tiled.ArchiveWorkAdmission(1,divergent).use { owner->
            check(owner.run(limit){++effects}==1)
            check(owner.run(limit){++effects}==2)
        }
        check(effects==2&&modelCalls==1)
        val divergenceLogs=android.util.Log.events.drop(logsStart+normalLogs.size)
        check(divergenceLogs.any{"verdict=FALLBACK" in it})
        check(divergenceLogs.any{"close=CONFIRMED" in it})
        check(runCatching{replayLanes(divergenceLogs.asSequence())}.isFailure)
    } finally {
        candidate.enabled=previous
        pool.shutdownNow()
        check(pool.awaitTermination(5,seconds))
    }
    println("A2_ARCHIVE_LANE_OWNER_HOST_PASS scope=ACTUAL_KOTLIN_JNI_FIFO_CLOSE_FALLBACK")
}

fun main(args:Array<String>) {
    if(args.contentEquals(arrayOf("--control-restart"))){
        probeControlDispatch()
        probeReboundSeek()
        probeLeanArchiveOwners()
        return
    }
    if(args.size==2&&args[0]=="--lanes"){
        val events=File(args[1]).useLines { replayLanes(it) }
        println("A2_ARCHIVE_LANE_REPLAY_PASS events=$events scope=SCALAR_LANE_DECISIONS_NOT_PHYSICAL")
        return
    }
    if(args.size==2&&args[0]=="--models"){
        val events=File(args[1]).useLines { replayModels(it) }
        println("A2_ARCHIVE_MODEL_REPLAY_PASS events=$events scope=SCALAR_MODEL_NOT_PHYSICAL")
        return
    }
    if(args.isNotEmpty()){
        val events=File(args.single()).useLines { replay(it) }
        println("A2_SESSION_RECORDED_REPLAY_PASS events=$events scope=SCALAR_EFFECTS_NOT_PHYSICAL")
        return
    }
    val lines=mutableListOf<String>()
    val scheduler=SelectionTransitionCoordinator<Any,String>()
    val old=Any();scheduler.publishInstalled(old)
    // Start from a nonzero base epoch.
    repeat(5){scheduler.cancel(scheduler.begin(old,"prelude"))}
    check(scheduler.enableNativeShadow{lines+=it})
    val seek=ControlSeekBatch()
    seek.setObserver{op,arg,ret,pending,effect->check(scheduler.observeSeek(op,arg,ret,pending,effect))}
    val random=Random(20261210)
    val tokens=mutableListOf<Long>()
    val owners=listOf(old,Any(),Any(),null)
    repeat(2400){
        when(random.nextInt(7)){
            0->tokens+=scheduler.begin(scheduler.installed,"selection")
            1->if(tokens.isNotEmpty())scheduler.accept(tokens.random(random))
            2->if(tokens.isNotEmpty())scheduler.cancel(tokens.random(random))
            3->scheduler.publishInstalled(owners.random(random))
            4->seek.offer(random.nextLong(-100,500_000))
            5->seek.take()
            6->seek.clear()
        }
    }
    scheduler.cancelPending();seek.clear();seek.setObserver(null);scheduler.disableNativeShadow()
    check(lines.none{"UNQUALIFIED" in it})
    val v=NativeSessionShadow.VERSION
    fun control(op:Int,a:Int,b:Int,f:Int,decision:PlaybackControlEffectPolicy.Decision) {
        val expected=decision.ordinal+1
        check(NativeSessionShadow.nativeControlDecision(v,op,a,b,f)==expected)
        lines+="A2_CONTROL_SHADOW op=$op first=$a second=$b flags=$f expected=$expected verdict=MATCH"
    }
    for(f in 0..7)control(5,0,0,f,PlaybackControlEffectPolicy.castPrepare(f and 1!=0,f and 2!=0,f and 4!=0))
    for(f in 0..15)control(4,0,0,f,PlaybackControlEffectPolicy.decoder(f and 1!=0,f and 2!=0,f and 4!=0,f and 8!=0))
    for(f in 0..3)control(2,0,0,f,PlaybackControlEffectPolicy.audio(f and 1!=0,f and 2!=0))
    for(a in 0..3)for(b in 0..3)for(f in 0..1)control(1,a,b,f,PlaybackControlEffectPolicy.quality(a,b,f!=0))
    val replayed=replay(lines.asSequence())
    check(replayed>2000)
    println("A2_SESSION_HOST_JNI_PASS events=$replayed scope=ACTUAL_KOTLIN_NATIVE_SHADOW_SYNTHETIC_REORDER")
    // The production coordinator and seek batch consume native outputs
    // before committing scalar state in the expressly enabled candidate.
    val recoverySession=PlanA2ActivationEvidence.begin()
    val recoveryGate=OriginRecoveryGate(cooldownMs=0)
    val networkSequence=java.util.concurrent.atomic.AtomicLong()
    fun network()=OriginRecoveryGate.Observation(networkSequence.incrementAndGet(),1)
    val failed=recoveryGate.acquire("fixture",::network)
    recoveryGate.complete(failed,OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,network())
    val elected=recoveryGate.acquire("fixture",::network,nativeAdmission=true)
    check(elected.probe)
    val waiter=java.util.concurrent.FutureTask {
        recoveryGate.acquire("fixture",::network,nativeAdmission=true)
    }
    val worker=Thread(waiter,"a31-admission").also { it.start() }
    val deadline=System.nanoTime()+1_000_000_000L
    while (recoveryGate.waitingCount("fixture")==0 && System.nanoTime()<deadline) Thread.yield()
    check(recoveryGate.waitingCount("fixture")==1)
    recoveryGate.complete(elected,OriginRecoveryGate.Outcome.CANCELLED,network())
    val retry=waiter.get(2,java.util.concurrent.TimeUnit.SECONDS)
    worker.join(1000)
    check(!worker.isAlive && recoveryGate.waitingCount("fixture")==0)
    check(retry.probe)
    recoveryGate.complete(retry,OriginRecoveryGate.Outcome.REACHABLE,network())
    check(!recoveryGate.acquire("fixture",::network,nativeAdmission=true).probe)
    check(NativeSessionShadow.nativeRecoveryAdmission(1,4,100,10,10,false,2,longArrayOf(1,50))==5)
    check(NativeSessionShadow.nativeRecoveryAdmission(1,4,100,10,10,false,2,longArrayOf(1))==0)
    fun ranked(id: Long, busy: Boolean, priority: Int, waiters: LongArray) =
        NativeSessionShadow.nativeRankedRecoveryAdmission(1,id,if (id == 2L) 20L else 30L,
            11L,10L,busy,2,priority,waiters)
    val candidate=longArrayOf(2,20,1)
    val rankedQueue=longArrayOf(3,30,0,2,20,1)
    check(ranked(3,true,1,candidate)==1)
    check(ranked(3,true,0,candidate)==4)
    check(ranked(3,false,0,rankedQueue)==3 && ranked(2,false,1,rankedQueue)==2)
    check(ranked(2,false,1,longArrayOf(2,20,1,3,30,0))==0)
    recoveryGate.complete(recoveryGate.acquire("fixture", ::network),
        OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, network())
    val cameraProbe = recoveryGate.acquire("fixture", ::network, nativeAdmission = true,
        priority = OriginRecoveryPriority.PREPARATION)
    val programmeProbe = recoveryGate.acquire("fixture", ::network, nativeAdmission = true)
    check(cameraProbe.probe && programmeProbe.probe)
    check(!recoveryGate.progressed(cameraProbe, network()).probe)
    check(!recoveryGate.progressed(programmeProbe, network()).probe)
    val recoveryOps=recoverySession.boundaryRows().filter { it.op==PlanA2ActivationEvidence.BoundaryOp.ORIGIN_RECOVERY_JNI }
    check(recoveryOps.sumOf{it.accepted}>=5 && recoveryOps.all { it.accepted==it.calls })
    val referenceDecision = PlanA2ActivationEvidence.Metric.ORIGIN_RECOVERY_REFERENCE_DECISION.ordinal
    check(recoverySession.metrics.get(referenceDecision) == 0L)
    recoveryGate.complete(recoveryGate.acquire("fixture",::network),
        OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,network())
    var checks = 0
    val unwind = runCatching {
        recoveryGate.acquire("fixture",::network,nativeAdmission=true,cancelled={
            if (++checks == 2) error("lost owner")
            false
        })
    }.exceptionOrNull()
    check(unwind?.message == "lost owner")
    check(recoverySession.metrics.get(referenceDecision) == 0L)
    // A forced reference operation proves the negative guard observes real decisions.
    val reference = recoveryGate.acquire("fixture",::network,nativeAdmission=false)
    check(reference.probe && recoverySession.metrics.get(referenceDecision) == 1L)
    recoveryGate.complete(reference,OriginRecoveryGate.Outcome.REACHABLE,network())
    PlanA2ActivationEvidence.end(recoverySession)
    println("A31_RECOVERY_HOST_JNI_PASS cancellation_and_restoration=true waiters=0 fallback=0")
    for (operation in 1..3) {
        val nested=SelectionTransitionCoordinator<Any,String>()
        nested.publishInstalled(old)
        var reenter=false
        var replacement=-1L
        check(nested.enableNativeCandidate { line ->
            if (reenter && " op=$operation " in line && "verdict=AUTHORITATIVE" in line) {
                reenter=false
                replacement=nested.begin(old,"replacement")
            }
        })
        val before=nested.referenceDecisions
        val original=nested.begin(old,"first")
        reenter=true
        when(operation) {
            1 -> check(nested.begin(old,"obsolete") < 0L)
            2 -> check(!nested.accept(original))
            3 -> nested.cancel(original)
        }
        check(replacement>original && nested.pending?.request=="replacement")
        check(nested.accept(replacement) && nested.referenceDecisions==before)
        nested.retireSession()
    }
    println("A31_REENTRANT_SELECTION_HOST_JNI_PASS begin=true accept=true cancel=true")
    val candidateLines=mutableListOf<String>()
    val candidateSelection=SelectionTransitionCoordinator<Any,String>()
    candidateSelection.publishInstalled(old)
    check(candidateSelection.enableNativeCandidate{candidateLines+=it})
    val referenceBefore=candidateSelection.referenceDecisions
    val candidateSeek=ControlSeekBatch()
    candidateSeek.setAuthority(candidateSelection::reduceSeek,candidateSelection::disableNativeShadow)
    check(candidateSelection.reduceControl(1,0,1,0)?.wire==NativeSessionShadow.nativeControlDecision(1,1,0,1,0))
    val firstSelection=candidateSelection.begin(old,"first")
    val nextSelection=candidateSelection.begin(old,"replacement")
    check(!candidateSelection.accept(firstSelection))
    check(candidateSelection.accept(nextSelection))
    check(candidateSelection.reduceControl(2,0,0,1)?.wire==NativeSessionShadow.nativeControlDecision(1,2,0,0,1))
    check(candidateSelection.reduceControl(6,1,1,0)?.wire==2)
    check(candidateSelection.reduceControl(6,1,1,8)?.wire==1)
    val quality=SelectionTransitionCoordinator.DelayedEffect.QUALITY
    val commentary=SelectionTransitionCoordinator.DelayedEffect.COMMENTARY
    val prior=checkNotNull(candidateSelection.reserveEffect(quality))
    val audioTicket=checkNotNull(candidateSelection.reserveEffect(commentary))
    val currentQuality=checkNotNull(candidateSelection.reserveEffect(quality))
    check(!candidateSelection.claimEffect(prior))
    check(candidateSelection.claimEffect(audioTicket))
    check(!candidateSelection.claimEffect(audioTicket))
    check(candidateSelection.claimEffect(currentQuality))
    val replaced=checkNotNull(candidateSelection.reserveEffect(quality))
    candidateSelection.publishInstalled(owners[1])
    candidateSelection.publishInstalled(old)
    check(!candidateSelection.claimEffect(replaced))
    val staleEpoch=checkNotNull(candidateSelection.reserveEffect(commentary))
    val obsolete=candidateSelection.begin(old,"obsolete")
    check(candidateSelection.reserveEffect(quality)==null)
    check(!candidateSelection.claimEffect(staleEpoch))
    println("A31_DELAYED_CONTROLS_HOST_JNI_PASS stale=true duplicate=true superseded=true replacedOwner=true")
    candidateSelection.publishInstalled(owners[1])
    candidateSelection.publishInstalled(old)
    check(!candidateSelection.claimRestore(obsolete,old))
    val restore=candidateSelection.begin(old,"restore")
    check(!candidateSelection.claimRestore(obsolete,old))
    check(candidateSelection.claimRestore(restore,old))
    check(!candidateSelection.claimRestore(restore,old))
    check(candidateSelection.accept(restore))
    check(!candidateSelection.accept(restore))
    println("A31_RESTORE_HOST_JNI_PASS stale_rejected=true duplicate_rejected=true")
    println("A31_SESSION_CONTROLS_HOST_JNI_PASS shared_selection_epoch=true")
    check(candidateSelection.installed===old&&candidateSelection.pending==null)
    candidateSelection.publishInstalled(owners[1])
    check(candidateSelection.installed===owners[1])
    check(candidateSelection.referenceDecisions==referenceBefore)
    println("A3_SELECTION_AUTHORITY_HOST_JNI_PASS reference_commit_decisions=0 platform_owner_checks=RETAINED")
    check(candidateSeek.offer(1000));check(!candidateSeek.offer(2000))
    check(candidateSeek.take()==2000L)
    check(candidateSeek.offer(-10));check(candidateSeek.targetMs==0L);candidateSeek.clear()
    check(candidateSeek.referenceDecisions==0L)
    val controlVectors=listOf(
        intArrayOf(1,1,2,0,1),intArrayOf(1,2,2,0,2),
        intArrayOf(2,0,0,0,3),intArrayOf(2,0,0,1,1),intArrayOf(2,0,0,3,2),
        intArrayOf(3,1f.toRawBits(),1f.toRawBits(),0,2),
        intArrayOf(3,1f.toRawBits(),Float.NaN.toRawBits(),0,4),
        intArrayOf(4,0,0,3,2),intArrayOf(4,0,0,7,1),
        intArrayOf(6,1,1,0,2),intArrayOf(6,1,1,1,1),intArrayOf(6,3,2,0,1))
    for(v in controlVectors){
        val result=NativeSessionShadow.nativeControlDecision(NativeSessionShadow.VERSION,v[0],v[1],v[2],v[3])
        check(PlaybackControlEffectPolicy.nativeReceipt(v[0],v[1],v[2],v[3],result)?.ordinal==v[4]-1)
    }
    println("A3_CONTROL_AUTHORITY_HOST_JNI_PASS vectors=${controlVectors.size} scope=ELIGIBLE_PRE_EFFECT_ONLY")
    println("A3_SEEK_AUTHORITY_HOST_JNI_PASS kotlin_reference_decisions=0 scope=LATEST_TARGET_ONLY")
    candidateSeek.setAuthority(null)
    candidateSelection.disableNativeShadow()
    check(candidateLines.any{"authority=CANDIDATE" in it})
    check(candidateLines.any{"A3_SESSION" in it&&"verdict=AUTHORITATIVE" in it&&"state=" in it})
    check(replay(candidateLines.asSequence())>=10)
    val receiptIndex=candidateLines.indexOfFirst { "A31_SESSION_CONTROL " in it && " op=9 " in it && " wire=1" in it }
    val finalControl=candidateLines.indexOfLast { "A31_SESSION_CONTROL " in it }
    check(receiptIndex>=0 && finalControl>receiptIndex)
    for (broken in listOf(
        candidateLines.filterIndexed { i,_ -> i!=receiptIndex },
        candidateLines.filterIndexed { i,_ -> i!=finalControl },
        candidateLines.mapIndexed { i,line -> if(i==receiptIndex)line.replace("wire=1","wire=3") else line },
        candidateLines.mapIndexed { i,line -> if(i==receiptIndex)line.replace(Regex("flags=[0-9-]+"),"flags=0") else line }
    )) check(runCatching { replay(broken.asSequence()) }.isFailure)
    println("A31_SESSION_ACK_REPLAY_HOST_JNI_PASS dropped=REJECTED tail=REJECTED stale=REJECTED substituted=REJECTED")
    // Reopen the identical picture at the same epoch. Only the new handle
    // distinguishes the old delayed effect from an otherwise identical one.
    val boundary=SelectionTransitionCoordinator<Any,String>()
    val retirement=mutableListOf<String>()
    boundary.publishInstalled(old)
    val beforeRetire=boundary.referenceDecisions
    repeat(32){
        check(boundary.enableNativeCandidate{retirement+=it})
        val obsoleteTicket=checkNotNull(boundary.reserveEffect(quality))
        boundary.retireSession()
        boundary.retireSession()
        check(boundary.enableNativeCandidate{retirement+=it})
        val currentTicket=checkNotNull(boundary.reserveEffect(quality))
        check(!boundary.claimEffect(obsoleteTicket))
        check(boundary.claimEffect(currentTicket))
        val stopped=boundary.begin(old,"cancel")
        boundary.retireSession()
        check(boundary.pending==null && boundary.installed===old)
        check(!boundary.claimRestore(stopped,old))
    }
    check(boundary.referenceDecisions==beforeRetire)
    check(retirement.count{"close=CONFIRMED" in it}==64)
    check(retirement.none{"UNQUALIFIED" in it})
    check(replay(retirement.asSequence())>=64)
    println("A31_SESSION_RETIRE_HOST_JNI_PASS closes=64 stale=REJECTED pending=0 reference=0")
    // Exhaust the bounded diagnostic shadow transcript. The shadow retires
    // and ordinary selection intent still commits once.
    val limited=SelectionTransitionCoordinator<Any,String>()
    val limitedLines=mutableListOf<String>()
    check(limited.enableNativeShadow{limitedLines+=it})
    repeat(4096){limited.publishInstalled(old)}
    val fallbackToken=limited.begin(old,"fallback")
    check(limited.isPending(fallbackToken)&&limited.accept(fallbackToken))
    check(limitedLines.any{"UNQUALIFIED" in it})
    limited.disableNativeShadow()
    println("A2_SELECTION_CANDIDATE_HOST_PASS scope=ACTUAL_PRE_EFFECT_KOTLIN_JNI_WITH_FALLBACK")
    val owner=NativeSessionShadow.nativeSchedulerOpen(v,1)
    check(owner>0)
    fun admit(ep:Long,n:Int,opt:Boolean)=NativeSessionShadow.nativeSchedulerAdmit(v,owner,ep,n,opt,1,100,8).also{check(it>0)}
    fun event(op:Int,t:Long,a:Long)=check(NativeSessionShadow.nativeSchedulerEvent(v,owner,op,t,a)==1)
    val warm=admit(1,1,true);event(1,warm,2)
    val demand=admit(1,2,false);event(1,demand,3)
    val queued=admit(1,3,false);val newer=admit(2,2,false)
    event(2,queued,0);event(2,warm,1);event(1,newer,4);event(2,demand,1);event(2,newer,1);event(3,0,0)
    check(NativeSessionShadow.nativeSchedulerEvent(v,owner,1,warm,5)==0)
    println("A2_SCHEDULER_HOST_JNI_PASS scope=GROUP_FORECAST_NO_WIRE_EFFECTS")
    val meta=NativeSessionShadow.nativeSchedulerOpenMetadata(v,1,4)
    check(meta>0)
    val manifest=NativeSessionShadow.nativeSchedulerAdmitMetadata(v,meta,1,1,8,false,10,2048)
    val init=NativeSessionShadow.nativeSchedulerAdmitMetadata(v,meta,1,2,8,false,10,2048)
    check(manifest>0&&init>0&&manifest!=init)
    check(NativeSessionShadow.nativeSchedulerEvent(v,meta,1,manifest,10)==1)
    check(NativeSessionShadow.nativeSchedulerEvent(v,meta,1,init,10)==1)
    check(NativeSessionShadow.nativeSchedulerAdmitMetadata(v,meta,1,1,8,false,10,2048)==0L)
    check(NativeSessionShadow.nativeSchedulerEvent(v,meta,2,manifest,1)==1)
    check(NativeSessionShadow.nativeSchedulerEvent(v,meta,2,init,1)==1)
    check(NativeSessionShadow.nativeSchedulerEvent(v,meta,3,0,0)==1)
    val wideMeta=NativeSessionShadow.nativeSchedulerOpenMetadata(v,2,8)
    check(wideMeta>0)
    val wide=(1L..8L).map{source->NativeSessionShadow.nativeSchedulerAdmitMetadata(v,wideMeta,2,1,source,false,10,2048).also{check(it>0)}}
    wide.forEach{check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,1,it,10)==1)}
    val ninth=NativeSessionShadow.nativeSchedulerAdmitMetadata(v,wideMeta,2,1,9,false,10,2048)
    check(ninth>0L&&NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,1,ninth,10)==0)
    check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,2,wide.first(),1)==1)
    check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,1,ninth,10)==1)
    wide.drop(1).forEach{check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,2,it,1)==1)}
    check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,2,ninth,1)==1)
    check(NativeSessionShadow.nativeSchedulerEvent(v,wideMeta,3,0,0)==1)
    println("A2_METADATA_SCHEDULER_HOST_JNI_PASS scope=CALLABLE_LANE_ONLY")
    app.grandvisor.tiled.ArchiveSchedulerShadow.enabled=true
    val traceStart=android.util.Log.events.size
    app.grandvisor.tiled.ArchiveSchedulerShadow().use { group->
        val first=group.admit(0,1,false,1_000_000_000L,2048)!!
        group.start(first,1);group.finish(first,1,true)
        val second=group.admit(0,2,true,1_000_000_000L,2048)!!
        group.finish(second,2,false)
    }
    app.grandvisor.tiled.ArchiveMetadataSchedulerShadow().use { metadata->
        val key=Any()
        val scope=Any()
        val ticket=metadata.begin(1,key,scope,false,2048)
        check(ticket>0);metadata.end(1,key,ticket)
    }
    val empty=emptySet<String>()
    app.grandvisor.tiled.MetadataIndexShadow().use { index->
        index.put(1,"fixture","scope",100,1,true,setOf("fixture"),empty)
        index.lookup(1,"fixture","scope",true,false,true,setOf("fixture"),empty)
        index.prune(100,empty,empty)
    }
    val modelLines=android.util.Log.events.drop(traceStart).filter{"A2_MODEL_TRACE" in it}
    check(replayModels(modelLines.asSequence())>=12)
    check(runCatching{replayModels(modelLines.dropLast(1).asSequence())}.isFailure)
    check(runCatching{replayModels(modelLines.map{if("cmd=ADMIT" in it)it.replace("ticket=1","ticket=9")else it}.asSequence())}.isFailure)
    println("A2_ARCHIVE_MODEL_HOST_REPLAY_PASS scope=EXACT_ADAPTER_TRANSCRIPT")
    app.grandvisor.tiled.ArchiveMetadataSchedulerShadow().use { actual->
        val scope=Any()
        val first=actual.begin(1,"exact-key",scope,false,2048)
        check(first>0)
        actual.end(1,"exact-key",first)
        actual.cacheHit(1,false)
        val next=actual.begin(2,"exact-init",scope,false,2048)
        check(next>0)
        check(actual.begin(2,"exact-init",scope,false,2048)==0L)
        actual.end(2,"exact-init",next)
    }
    val receipts=android.util.Log.events
    check(receipts.any{"LOCAL_CACHE_HIT" in it||"FINITE_CACHE_HIT" in it})
    check(receipts.any{"CALLABLE_EXIT" in it&&"MATCH" in it})
    check(receipts.any{"ADMISSION_OR_LANE" in it&&"UNQUALIFIED" in it})
    println("A2_METADATA_ADAPTER_HOST_PASS scope=EXACT_KOTLIN_JNI_OBSERVATION")
    val initialLogs=android.util.Log.events.size
    app.grandvisor.tiled.MetadataIndexShadow().use { index->
        val none=emptySet<String>()
        index.prune(1,none,none)
        index.put(1,"manifest","wifi",100,100,true,setOf("manifest"),none)
        index.lookup(1,"manifest","mobile",true,false,false,setOf("manifest"),none)
        index.lookup(1,"manifest","wifi",true,false,true,setOf("manifest"),none)
        index.put(2,"init","wifi",200,1,true,setOf("manifest"),setOf("init"))
        index.discardWarm(setOf("manifest"),none)
        index.prune(100,none,none)
    }
    check(android.util.Log.events.drop(initialLogs).none{"UNQUALIFIED" in it||"UNAVAILABLE" in it})
    app.grandvisor.tiled.MetadataIndexShadow().use { divergent->
        divergent.put(1,"manifest",null,100,100,false,emptySet<String>(),emptySet<String>())
    }
    check(android.util.Log.events.last{it.contains("A2_METADATA_INDEX")&&it.contains("op=1")}.contains("UNQUALIFIED"))
    println("A2_METADATA_INDEX_HOST_PASS scope=EXACT_TTL_LRU_MEMBERSHIP_ONLY")

    val candidateTraceStart=android.util.Log.events.size
    app.grandvisor.tiled.MetadataIndexShadow().use { index->
        val none=emptySet<String>()
        val retained=setOf("manifest")
        index.prune(1,none,none)
        index.put(1,"manifest","wifi",100,10,true,retained,none)
        index.prune(50,retained,none)
        check(index.lookup(1,"manifest","wifi",true,true,true,retained,none,candidate=true,prunedAt=50)==true)
        check(index.lookup(1,"manifest","mobile",true,false,false,retained,none,candidate=true,prunedAt=50)==false)
        check(index.lookup(1,"missing","wifi",true,false,false,retained,none,candidate=true,prunedAt=50)==false)
        check(index.lookup(1,"manifest","wifi",true,false,true,retained,none,candidate=true,prunedAt=50)==true)
        index.prune(100,none,none)
        check(index.lookup(1,"manifest","wifi",true,false,false,none,none,candidate=true,prunedAt=100)==false)
    }
    val candidateTrace=android.util.Log.events.drop(candidateTraceStart).filter{"A2_MODEL_TRACE" in it}
    check(candidateTrace.count{"op=6 " in it}==5)
    check(replayModels(candidateTrace.asSequence())==candidateTrace.size)
    check(runCatching{replayModels(candidateTrace.map{if("op=6 " in it)it.replace("at=50","at=100")else it}.asSequence())}.isFailure)
    app.grandvisor.tiled.MetadataIndexShadow().use { divergent->
        val none=emptySet<String>()
        val retained=setOf("manifest")
        divergent.prune(1,none,none)
        divergent.put(1,"manifest","wifi",100,10,false,retained,none)
        divergent.prune(50,retained,none)
        check(divergent.lookup(1,"manifest","wifi",true,false,false,retained,none,candidate=true,prunedAt=50)==true)
        check(divergent.lookup(1,"missing","wifi",true,false,true,retained,none,candidate=true,prunedAt=50)==false)
        divergent.lookup(1,"manifest","wifi",true,false,false,retained,none,candidate=false,prunedAt=50)
        check(divergent.lookup(1,"manifest","wifi",true,false,true,retained,none,candidate=true,prunedAt=50)==null)
        println("A3_METADATA_SHADOW_MISMATCH_HOST_JNI_PASS candidate_authority=EXACT shadow_disagreement=RETIRED")
    }
    // Reproduce the real scope-rejected access-order corner case: Kotlin
    // does not touch a payload after native rejects its network scope.
    val lruTraceStart=android.util.Log.events.size
    app.grandvisor.tiled.MetadataIndexShadow().use { index ->
        val retained=linkedSetOf<String>()
        val none=emptySet<String>()
        for (n in 1..24) {
            val key="playlist-$n";retained.add(key)
            index.put(1,key,"wifi",100,1,false,retained,none)
        }
        check(index.lookup(1,"playlist-1","mobile",true,false,false,retained,none,candidate=true,prunedAt=50)==false)
        retained.remove("playlist-1");retained.add("playlist-25")
        index.put(1,"playlist-25","wifi",100,1,false,retained,none)
        check(index.lookup(1,"playlist-1","wifi",true,false,false,retained,none,candidate=true,prunedAt=50)==false)
        check(index.lookup(1,"playlist-2","wifi",true,false,true,retained,none,candidate=true,prunedAt=50)==true)
    }
    check(android.util.Log.events.drop(lruTraceStart).none { "UNQUALIFIED" in it || "UNAVAILABLE" in it })
    println("A2_METADATA_INDEX_CANDIDATE_HOST_PASS scope=VALIDATED_LOOKUP_TRACE_AND_FALLBACK")

    check(NativeSessionShadow.nativeLaneOpen(v+1,1)==0L)
    check(NativeSessionShadow.nativeLaneOpen(v,17)==0L)
    val lane=NativeSessionShadow.nativeLaneOpen(v,2).also{check(it>0)}
    fun laneEvent(op:Int,ticket:Long)=NativeSessionShadow.nativeLaneEvent(v,lane,op,ticket)
    try {
        check(laneEvent(1,1)==1)
        check(laneEvent(1,2)==2 && laneEvent(1,3)==2)
        check(laneEvent(1,4)==3 && laneEvent(1,2)==0)
        check(laneEvent(2,2)==6 && laneEvent(3,2)==0)
        check(laneEvent(5,1)==7)
        check(laneEvent(2,2)==5 && laneEvent(2,3)==6)
        check(laneEvent(4,2)==7)
        check(laneEvent(2,3)==5 && laneEvent(3,3)==1)
        check(laneEvent(1,5)==2 && laneEvent(6,0)==7)
        check(laneEvent(2,5)==4 && laneEvent(3,5)==0)
        check(laneEvent(4,5)==7 && laneEvent(5,3)==7)
    } finally { check(NativeSessionShadow.nativeLaneRetire(v,lane)==1) }
    check(laneEvent(1,6)==0)
    check(NativeSessionShadow.nativeLaneRetire(v,lane)==0)
    println("A2_LANE_CANDIDATE_HOST_JNI_PASS scope=BOUNDED_FIFO_CANCELLATION_AND_CLOSE")
    probeArchiveLaneOwner()
    probeDemandPolicy()
    probeForegroundWorkerPolicy()
    probeOwnedMetadataMutation()
    probeControlDispatch()
    probeReboundSeek()
    probeLeanArchiveOwners()

}

private fun probeLeanArchiveOwners() {
    val candidate = app.grandvisor.tiled.ArchiveLaneCandidate.Companion
    val before = candidate.enabled
    val recording = DiagnosticLogs.recording
    val measurement = PlanA2ActivationEvidence.begin()
    try {
        DiagnosticLogs.recording = false
        candidate.enabled = true
        val selection = SelectionTransitionCoordinator<Any,String>()
        val installed = Any()
        selection.publishInstalled(installed)
        val traces = mutableListOf<String>()
        check(selection.enableOrdinaryCandidate { traces += it })
        val baseline = traces.size
        repeat(2_100) { selection.cancel(selection.begin(installed,"camera")) }
        check(traces.size == baseline)
        check(measurement.metrics.get(PlanA2ActivationEvidence.Metric.SELECTION_NATIVE_DECISION.ordinal)==4200L)
        check(measurement.metrics.get(PlanA2ActivationEvidence.Metric.SELECTION_REFERENCE_DECISION.ordinal)==1L)
        val authority = selection.authority()
        check(authority.mode == "RUST_CANDIDATE" && authority.native == 4_200L && authority.reference == 1L)
        selection.retireSession()
        // A callback may supersede the exact pending owner before the
        // destructive Android restore is applied.
        val race = SelectionTransitionCoordinator<Any,String>()
        race.publishInstalled(installed)
        var next = 0L
        check(race.enableNativeCandidate { line ->
            if ("A31_SESSION_CONTROL" in line && " op=7 " in line && next == 0L)
                next = race.begin(installed,"new")
        })
        val first = race.begin(installed,"old")
        check(!race.claimRestore(first,installed))
        check(next > first && race.isPending(next))
        check(race.claimRestore(next,installed))
        check(!race.claimRestore(next,installed))
        race.retireSession()
        val timeout = java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        app.grandvisor.tiled.ArchiveWorkAdmission(1).use { owner ->
            repeat(2_100) { index -> check(owner.run(timeout) { index } == index) }
        }
        check(measurement.counts.get(PlanA2ActivationEvidence.Event.LANE_APPLIED.ordinal) == 4_201L)
        check(measurement.counts.get(PlanA2ActivationEvidence.Event.LANE_FALLBACK.ordinal) == 0L)
        check(app.grandvisor.tiled.ArchiveForegroundWorkerPolicy.decide(8,8,false,false,0,1_000_000_000,300_000_000) == 8)
        check(measurement.boundaryRows().single { it.op == PlanA2ActivationEvidence.BoundaryOp.ARCHIVE_WORKERS_JNI }.accepted == 1L)

        app.grandvisor.tiled.MetadataIndexShadow().use { index ->
            check(index.putOwned(2,"init","scope",200,1,false)?.survivors == 1)
            repeat(4_200) {
                check(index.lookup(2,"init","scope",true,false,false,emptySet<Any>(),emptySet<Any>(),
                    candidate=true,prunedAt=100) == true)
            }
        }
    } finally {
        PlanA2ActivationEvidence.end(measurement)
        candidate.enabled = before
        DiagnosticLogs.recording = recording
    }
    println("A3_LEAN_ARCHIVE_OWNERS_HOST_JNI_PASS sessionDecisions=4200 fifoEvents=4201 metadataHits=4200")
}

private fun probeForegroundWorkerPolicy(){
    val old=app.grandvisor.tiled.ArchiveLaneCandidate.enabled
    val session=PlanA2ActivationEvidence.begin()
    val p=app.grandvisor.tiled.ArchiveForegroundWorkerPolicy
    val random=Random(804)
    try{
        app.grandvisor.tiled.ArchiveLaneCandidate.enabled=true
        repeat(4000){
            val feeds=random.nextInt(1,9);val cores=random.nextInt(1,12)
            val lowRam=random.nextBoolean();val lowMemory=random.nextBoolean()
            val thermal=random.nextInt(-1,5)
            val os=random.nextLong(0,1024L*1024*1024)
            val jvm=random.nextLong(0,512L*1024*1024)
            check(p.decide(feeds,cores,lowRam,lowMemory,thermal,os,jvm)==
                p.reference(feeds,cores,lowRam,lowMemory,thermal,os,jvm))
        }
        val rows=session.boundaryRows().filter{it.op==PlanA2ActivationEvidence.BoundaryOp.ARCHIVE_WORKERS_JNI}
        check(rows.sumOf{it.calls}==4000L&&rows.sumOf{it.accepted}==4000L)
        check(session.counts.get(PlanA2ActivationEvidence.Event.LANE_FALLBACK.ordinal)==0L)
        println("A3_FOREGROUND_WORKERS_HOST_JNI_PASS vectors=4000 native_accepted=4000 reference_policy=PARITY_ONLY_TEST")
    }finally{PlanA2ActivationEvidence.end(session);app.grandvisor.tiled.ArchiveLaneCandidate.enabled=old}
}

private fun probeDemandPolicy(){
    val prior=app.grandvisor.tiled.ArchiveLaneCandidate.enabled
    val random=Random(20512)
    val session=PlanA2ActivationEvidence.begin()
    try{
        app.grandvisor.tiled.ArchiveLaneCandidate.enabled=true
        var expectedNative=0L
        repeat(2000){
            val speed=listOf(0.5f,1f,1.5f,0.75f,Float.NaN,2f).random(random)
            val demand=app.grandvisor.tiled.ArchiveBufferPolicy.NativeDemand(1000,random.nextLong(0,60_000),speed,
                random.nextBoolean(),1000,random.nextLong(0,100),random.nextLong(0,100),random.nextLong(0,30_000))
            val now=random.nextLong(900,4000);val local=random.nextBoolean();val limit=random.nextInt(3)
            val cache=random.nextLong(0,100);val forecast=random.nextLong(-1,100).takeIf{it>=0}
            val p=app.grandvisor.tiled.ArchiveBufferPolicy
            check(p.demandWarmLimit(1,limit,demand,now,local)==p.localWarmLimit(limit,demand,now,local))
            check(p.demandWarmLimit(2,limit,demand,now,local,cache,forecast)==p.optionalWarmLimit(limit,demand,now,local,cache,forecast))
            // Production now short-circuits nonlocal and zero-capacity
            // requests, and op 1 cannot reduce a single-group limit.
            if (local && limit>0) expectedNative+=if (limit==2) 2L else 1L
            // Preserve the 4,000 eligible JNI comparisons in addition to
            // every mixed vector, including cases expected to skip JNI.
            check(p.demandWarmLimit(1,2,demand,now,true)==p.localWarmLimit(2,demand,now,true))
            check(p.demandWarmLimit(2,2,demand,now,true,cache,forecast)==p.optionalWarmLimit(2,demand,now,true,cache,forecast))
            expectedNative+=2
        }
        val rows=session.boundaryRows().filter{it.op==PlanA2ActivationEvidence.BoundaryOp.ARCHIVE_DEMAND_JNI}
        check(rows.sumOf{it.calls}==expectedNative && rows.sumOf{it.accepted}==expectedNative)
        check(session.counts.get(PlanA2ActivationEvidence.Event.LANE_FALLBACK.ordinal)==0L)
        println("A3_ARCHIVE_DEMAND_HOST_JNI_PASS vectors=8000 native_accepted=$expectedNative reference_policy=PARITY_ONLY_TEST scope=ELIGIBLE_OPTIONAL_WARM_LIMIT")
    }finally{PlanA2ActivationEvidence.end(session);app.grandvisor.tiled.ArchiveLaneCandidate.enabled=prior}
}

private fun probeOwnedMetadataMutation(){
    val start=android.util.Log.events.size
    app.grandvisor.tiled.MetadataIndexShadow().use{index->
        check(index.ownedMutations)
        // The production playlist weight ceiling is now 16,384.
        // Prove exact-fit retention, then exceed it by one unit.
        val a=checkNotNull(index.putOwned(1,"a","wifi",100,8192,true));check(a.retired.isEmpty()&&a.survivors==1&&a.nextExpiry==100L)
        val b=checkNotNull(index.putOwned(2,"b",null,200,1,false));check(b.survivors==2&&b.nextExpiry==100L)
        val fit=checkNotNull(index.putOwned(1,"c","wifi",300,8192,false))
        check(fit.retired.isEmpty() && fit.survivors==3 && fit.nextExpiry==100L)
        val c=checkNotNull(index.putOwned(1,"c","wifi",300,8193,false));check(c.retired==listOf("a")&&c.survivors==2&&c.nextExpiry==200L)
        check(index.lookup(1,"a","wifi",true,false,false,emptySet<String>(),emptySet<String>(),candidate=true,prunedAt=50)==false)
        check(index.lookup(1,"c","wifi",true,false,false,emptySet<String>(),emptySet<String>(),candidate=true,prunedAt=50)==true)
        val d=checkNotNull(index.pruneOwned(200));check(d.retired==listOf("b")&&d.nextExpiry==300L)
        val e=checkNotNull(index.discardOwned());check(e.retired.isEmpty()&&e.survivors==1)
        val f=checkNotNull(index.pruneOwned(300));check(f.retired==listOf("c")&&f.survivors==0&&f.nextExpiry==Long.MAX_VALUE)
    }
    MetadataIndexShadow().use { index ->
        repeat(24) { i -> check(index.putOwned(1,"manifest-$i","scope",100,1,true)?.survivors == i+1) }
        repeat(11) { i ->
            val bytes = if(i < 7) 65536 else 16384
            check(index.putOwned(2,"init-$i","scope",100,bytes,true)?.survivors == 25+i)
        }
        check(index.discardOwned()?.retired?.size == 35)
    }
    val trace=android.util.Log.events.drop(start).filter{"A2_MODEL_TRACE" in it}
    check(replayModels(trace.asSequence())==trace.size)
    println("A3_METADATA_MUTATION_HOST_JNI_PASS eviction=EXACT prune=EXACT scope=OPAQUE_KEYS trace=REPLAYED kotlin_membership_inputs=0")
}


/** Production AppState dispatcher and JNI, with platform calls counted at its consumer boundary. */
private fun probeControlDispatch() {
    val prior = DiagnosticLogs.recording
    DiagnosticLogs.recording = false
    var eligible = true
    var enabled = false
    val c = SelectionTransitionCoordinator<Any,String> { eligible }
    val installed = Any()
    c.publishInstalled(installed)
    fun retire() {
        enabled = false
        c.disableNativeShadow()
    }
    val router = PlaybackControlRouter(c, { enabled }, { false }, { eligible }, ::retire)
    var receipts = 0
    var replace = false
    fun open() {
        check(!enabled)
        enabled = c.enableNativeCandidate { event ->
            if (event.startsWith("A31_SESSION_CONTROL ")) {
                receipts++
                if (replace) {
                    replace = false
                    c.retireSession()
                    enabled = false
                }
            }
        }
        check(enabled)
    }
    val audit = PlanA2ActivationEvidence.begin()
    var reference = 0
    var effects = 0
    fun issue(op:Int, a:Int, b:Int, flags:Int, expected:Int, refs:Int=0, commands:Int=1) {
        val before = effects
        val calls = receipts
        val fallback = reference
        val result = router.dispatch(op,a,b,flags, fallback={
            reference++
            PlaybackControlEffectPolicy.Decision.APPLY
        }) {
            if (op==4 || op==5) check(!enabled)
            effects++
        }
        check(result.ordinal+1==expected && effects-before==(if (expected==1) 1 else 0)) { "effect op=$op result=$result" }
        check(receipts-calls==commands && reference-fallback==refs) { "dispatch op=$op commands=${receipts-calls} fallback=${reference-fallback}" }
    }
    try {
        repeat(16) {
            open()
            val baseline = c.referenceDecisions
            issue(1,1,2,0,1)
            issue(1,2,2,0,2)
            issue(1,2,2,1,1)
            issue(2,0,0,1,1)
            issue(2,0,0,0,3)
            issue(2,0,0,3,2)
            issue(3,1f.toRawBits(),2f.toRawBits(),0,1)
            issue(3,1f.toRawBits(),1f.toRawBits(),0,2)
            issue(3,1f.toRawBits(),Float.NaN.toRawBits(),0,4)
            issue(6,0,1,0,1)
            issue(6,1,1,0,2)
            issue(6,1,1,8,1)
            // The app no longer repeats setting equality after native dispatch.
            // Qualify the full flag domains against the actual JNI session.
            for (flags in 1..15) issue(6,1,1,flags,1)
            for (flags in 1..3) issue(3,1f.toRawBits(),1f.toRawBits(),flags,1)
            for (speed in listOf(-1f,0f,Float.POSITIVE_INFINITY))
                issue(3,1f.toRawBits(),speed.toRawBits(),0,4)
            issue(4,0,0,3,2)
            val seek = ControlSeekBatch()
            seek.setAuthority(c::reduceSeek, ::retire)
            check(seek.offer(1) && !seek.offer(2))
            check(seek.take()==2L && seek.take()==null)
            check(seek.offer(3))
            seek.clear()
            check(seek.take()==null && seek.referenceDecisions==0L)
            val cancelled = c.begin(installed,"remove")
            val obsolete = c.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.COMMENTARY)
            c.cancel(cancelled)
            check(!c.claimEffect(obsolete))
            val live = c.begin(installed,"add")
            check(!c.accept(cancelled))
            check(c.claimRestore(live,installed) && !c.claimRestore(live,installed))
            check(c.accept(live) && !c.accept(live))
            for (kind in SelectionTransitionCoordinator.DelayedEffect.entries) {
                val old = c.reservePlaybackEffect(kind)
                val new = c.reservePlaybackEffect(kind)
                check(old.owner!=null && new.owner!=null)
                check(!c.claimEffect(old) && c.claimEffect(new) && !c.claimEffect(new))
            }
            check(c.referenceDecisions==baseline)
            issue(4,0,0,4,1)
            check(!enabled)
            open()
            replace = true
            issue(1,1,2,0,3)
            check(!enabled)
            open()
            val failure = IllegalStateException("injected platform failure")
            val count = effects
            val caught = runCatching {
                router.dispatch(1,1,2,0,{error("duplicate reference")}) { effects++; throw failure }
            }.exceptionOrNull()
            check(caught===failure && effects==count+1)
            issue(5,0,0,0,1,refs=1,commands=0)
            open()
            eligible = false
            issue(1,1,2,0,1,refs=1,commands=0)
            eligible = true
            open()
            issue(4,0,0,16,1,refs=1)
            check(!enabled)
            c.retireSession()
        }
        check(reference==48)
        fun sum(suffix:String) = PlanA2ActivationEvidence.Metric.entries.filter {
            it.name.startsWith("CONTROL_") && it.name.endsWith(suffix)
        }.sumOf { audit.metrics.get(it.ordinal) }
        check(sum("_REQUESTED")==effects.toLong())
        check(sum("_COMPLETED")==effects-16L && sum("_FAILED")==16L)
        check(sum("_SKIPPED")>0L && sum("_DISCARDED")==16L)
        println("A31_CONTROL_DISPATCH_HOST_JNI_PASS cycles=16 effects=$effects receipts=$receipts explicitFallbacks=$reference stale=REJECTED duplicate=0")
    } finally {
        PlanA2ActivationEvidence.end(audit)
        c.retireSession()
        DiagnosticLogs.recording = prior
    }
}

private fun probeReboundSeek() {
    val recording=DiagnosticLogs.recording
    DiagnosticLogs.recording=false
    try {
        for (op in 1..3) {
            val old=SelectionTransitionCoordinator<Any,String>{ true }
            val fresh=SelectionTransitionCoordinator<Any,String>{ true }
            val seek=ControlSeekBatch()
            val installed=Any()
            old.publishInstalled(installed)
            fresh.publishInstalled(installed)
            var replacement=false
            var newReplies=0
            try {
                check(old.enableNativeCandidate { line ->
                    if(!replacement && line.startsWith("A3_SEEK ") && line.contains(" op=$op ")) {
                        replacement=true
                        old.retireSession()
                        seek.setObserver(null)
                        if(seek.targetMs!=null)seek.clear()
                        check(fresh.enableNativeCandidate { if(it.startsWith("A3_SEEK ")) newReplies++ })
                        seek.setAuthority(fresh::reduceSeek){ error("fresh receipt rejected") }
                        check(seek.offer(921))
                    }
                })
                seek.setAuthority(old::reduceSeek){ error("retired receipt replayed") }
                if(op!=1)check(seek.offer(20))
                when(op){
                    1->check(!seek.offer(21))
                    2->check(seek.take()==null)
                    3->seek.clear()
                }
                check(replacement && seek.targetMs==921L)
                check(seek.take()==921L && seek.take()==null && newReplies==3)
                // The sole platform decision discards the old timer when present.
                check(seek.referenceDecisions==(if(op==1)0L else 1L))
                val baseline=fresh.referenceDecisions
                val next=Any()
                val token=fresh.begin(installed,"restarted")
                check(fresh.accept(token))
                fresh.publishInstalled(next)
                check(fresh.installed===next && fresh.referenceDecisions==baseline)
            } finally {
                old.retireSession()
                fresh.retireSession()
            }
        }
        println("A31_REBOUND_SEEK_HOST_JNI_PASS offer=STALE take=STALE clear=STALE freshTargets=3 duplicate=0")
    } finally { DiagnosticLogs.recording=recording }
}
