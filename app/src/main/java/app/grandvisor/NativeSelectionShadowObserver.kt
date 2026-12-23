package app.grandvisor

/** Exact scalar reducer bridge. Shadow observes already applied Kotlin
 * effects; the isolated candidate obtains a result before the reducer commits.
 * Kotlin still owns platform effects and verifies every candidate snapshot. */
internal data class NativeSelectionResult(val effect:Int,val epoch:Long,val pendingEpoch:Long?)

internal class NativeSelectionShadowObserver private constructor(
    private val handle:Long,
    private val baseEpoch:Long,
    private val report:(String)->Unit,
    private val trace:Long,
    private val candidate:Boolean,
    private val traceSuccess: () -> Boolean,
) {
    private val words=LongArray(NativeSessionShadow.SNAPSHOT_WORDS)
    private val seekWords=LongArray(3)
    private var installedOwner:Any?=null
    private var installedId=0L
    private var ownerSerial=0L
    private var closed=false
    private var controlSequence = 0L
    // Captured under the coordinator lock before invoking the reporter.
    fun nextControlSerial():Long? = if(closed || controlSequence==Long.MAX_VALUE) null else controlSequence+1

    fun control(epoch:Long, op:Int, a:Int, b:Int, flags:Int):Int {
        if (!candidate || closed || epoch < baseEpoch || controlSequence == Long.MAX_VALUE) return 0
        val serial = ++controlSequence
        val result = try {
            NativeSessionShadow.nativeSessionControl(NativeSessionShadow.VERSION,handle,epoch-baseEpoch,serial,op,a,b,flags)
        } catch (_: Exception) { 0 } catch (_: LinkageError) { 0 }
        if (traceSuccess()) safeReport("A31_SESSION_CONTROL trace=$trace epoch=$epoch sequence=$serial op=$op first=$a second=$b flags=$flags wire=$result")
        return result
    }
    private var sequence=0L
    private fun nextEvent():Long? {
        if(!candidate&&sequence>=4096L){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            safeReport("A2_SHADOW_TRACE trace=$trace verdict=UNQUALIFIED reason=EVENT_LIMIT")
            close();return null
        }
        return ++sequence
    }
    private fun safeReport(message:String) { runCatching { report(message) } }

    private fun installedIdentity(owner:Any?):Long {
        if(owner !== installedOwner) {
            installedOwner=owner
            installedId=if(owner==null)0L else Math.incrementExact(ownerSerial).also{ownerSerial=it}
        }
        return installedId
    }

    fun decide(op:Int,argument:Long,actual:Any?,epoch:Long,pendingEpoch:Long?,effect:Int):NativeSelectionResult? {
        if(closed)return null
        val event=nextEvent()?:return null
        return try {
            val id=installedIdentity(actual)
            val arg=if(op==1||op==4)id else (argument-baseEpoch).coerceAtLeast(0L)
            val request=if(op==1)epoch else 0L
            val expectedPending=(pendingEpoch?.minus(baseEpoch)?:0L)
            val ok=NativeSessionShadow.nativeCommand(NativeSessionShadow.VERSION,handle,op,arg,request,words)==1 &&
                words[0]==effect.toLong() && words[1]==epoch-baseEpoch && words[2]==id &&
                words[3]==expectedPending && words[4]==(pendingEpoch?:0L)
            if (!ok || traceSuccess()) safeReport("A2_SELECTION_SHADOW trace=$trace seq=$event scope=SELECTION_ONLY epoch=$epoch op=$op arg=$arg request=$request "+
                "expected=$effect,${epoch-baseEpoch},$id,$expectedPending,${pendingEpoch?:0L} verdict=${if(ok)"MATCH" else "UNQUALIFIED"} authority=${if(candidate)"CANDIDATE" else "SHADOW"}")
            PlanA2ActivationEvidence.mark(if(!ok)PlanA2ActivationEvidence.Event.SELECTION_FALLBACK else if(!candidate)PlanA2ActivationEvidence.Event.SELECTION_SHADOW_MATCH else if(op==4)PlanA2ActivationEvidence.Event.SELECTION_NATIVE_PUBLICATION else PlanA2ActivationEvidence.Event.SELECTION_CANDIDATE_MATCH)
            if(!ok){close();null}
            else NativeSelectionResult(words[0].toInt(),Math.addExact(baseEpoch,words[1]),
                words[3].takeIf{it!=0L}?.let{Math.addExact(baseEpoch,it)})
        }catch(error:Exception){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            safeReport("A2_SELECTION_SHADOW verdict=UNQUALIFIED cause=${error.javaClass.simpleName}")
            close();null
        }catch(error:LinkageError){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            safeReport("A2_SELECTION_SHADOW verdict=UNQUALIFIED cause=${error.javaClass.simpleName}")
            close();null
        }
    }

    /** Mutating Rust-owned reducer path. No Kotlin expected decision is
     * supplied or recomputed; only the returned wire shape/effect is checked. */
    fun reduce(op:Int,argument:Long,actual:Any?,request:Long=0L):NativeSelectionResult? {
        if(closed||!candidate)return null
        val event=nextEvent()?:return null
        return try {
            val id=installedIdentity(actual)
            val arg=if(op==1||op==4)id else (argument-baseEpoch).coerceAtLeast(0L)
            if(op==1&&request<=0L||op!=1&&request!=0L){
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
                safeReport("A3_SESSION trace=$trace seq=$event op=$op verdict=UNQUALIFIED reason=INVALID_REQUEST")
                return null
            }
            val callStart=PlanA2ActivationEvidence.boundaryStart()
            val call=try{NativeSessionShadow.nativeCommand(NativeSessionShadow.VERSION,handle,op,arg,request,words)}
                catch(_:Exception){0}catch(_:LinkageError){0}
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.SELECTION_JNI,
                callStart,call==1,32L,words.size*8L)
            if(call!=1){
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
                safeReport("A3_SESSION trace=$trace seq=$event op=$op verdict=UNQUALIFIED reason=NATIVE_CALL")
                null
            }else{
                val effect=words[0].toInt()
                val valid=when(op){
                    1->effect==1&&words[1]>0&&words[2]==id&&words[3]==words[1]&&words[4]==request
                    2->words[1]>=0&&((effect==2&&words[3]==0L&&words[4]==0L)||
                        (effect==5&&(words[3]==0L)==(words[4]==0L)&&words[3]<=words[1]))
                    3->words[1]>=0&&((effect==3&&words[3]==0L&&words[4]==0L)||
                        (effect==5&&(words[3]==0L)==(words[4]==0L)&&words[3]<=words[1]))
                    4->words[0]==4L&&words[1]>=0&&words[2]==id&&(words[3]==0L)==(words[4]==0L)
                    else->false
                }
                val accepted=valid&&op!=4
                PlanA2ActivationEvidence.mark(if(accepted)PlanA2ActivationEvidence.Event.SELECTION_CANDIDATE_MATCH else if(!valid)PlanA2ActivationEvidence.Event.SELECTION_FALLBACK else PlanA2ActivationEvidence.Event.SELECTION_NATIVE_PUBLICATION)
                // The reporter can re-enter this observer and overwrite words.
                val receipt = if(valid)NativeSelectionResult(effect,Math.addExact(baseEpoch,words[1]),
                    words[3].takeIf{it!=0L}?.let{Math.addExact(baseEpoch,it)}) else null
                if (!valid || traceSuccess()) safeReport("A3_SESSION trace=$trace seq=$event op=$op arg=$arg request=$request state=${words.joinToString(",")} verdict=${if(valid)"AUTHORITATIVE" else "UNQUALIFIED"} evidence=${if(accepted)"SELECTION_CANDIDATE_MATCH" else "NONE"}")
                receipt
            }
        }catch(error:Exception){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            safeReport("A3_SESSION trace=$trace seq=$event op=$op verdict=UNQUALIFIED cause=${error.javaClass.simpleName}")
            null
        }catch(error:LinkageError){
            PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
            safeReport("A3_SESSION trace=$trace seq=$event op=$op verdict=UNQUALIFIED cause=${error.javaClass.simpleName}")
            null
        }
    }

    fun observe(op:Int,argument:Long,actual:Any?,epoch:Long,pendingEpoch:Long?,effect:Int):Boolean =
        decide(op,argument,actual,epoch,pendingEpoch,effect)!=null

    /** Actual candidate result: no Kotlin expected reducer crosses JNI.
     * The platform batch validates timer/target receipt before committing. */
    fun reduceSeek(op:Int,arg:Long):NativeSeekResult? {
        if(closed||!candidate)return null
        val event=nextEvent()?:return null
        val callStart=PlanA2ActivationEvidence.boundaryStart()
        val ok=try{NativeSessionShadow.nativeSeekCommand(NativeSessionShadow.VERSION,handle,op,arg,seekWords)==1}
            catch(_:Exception){false}catch(_:LinkageError){false}
        PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.SEEK_JNI,
            callStart,ok,24L,seekWords.size*8L)
        val result=if(ok)NativeSeekResult(seekWords[0].toInt(),seekWords[1],seekWords[2])else null
        val valid=result!=null&&seekWords[0]==result.effect.toLong()&&when(op){
            1->result.effect in 1..2&&result.returned==-1L&&result.pending>=0
            2->result.effect==3&&result.returned>=-1L&&result.pending==-1L
            3->result.effect==4&&result.returned==-1L&&result.pending==-1L
            else->false
        }
        if (!valid || traceSuccess()) safeReport("A3_SEEK trace=$trace seq=$event op=$op arg=$arg state=${seekWords.joinToString(",")} verdict=${if(valid)"RESULT" else "UNQUALIFIED"} scope=LATEST_TARGET_ONLY authority=CANDIDATE")
        if(!valid){PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK);close();return null}
        return result
    }

    private fun decideSeek(op:Int,arg:Long,expected:NativeSeekResult):NativeSeekResult? {
        if(closed)return null
        val event=nextEvent()?:return null
        val ok=try{NativeSessionShadow.nativeSeekCommand(NativeSessionShadow.VERSION,handle,op,arg,seekWords)==1&&
            seekWords[0]==expected.effect.toLong()&&seekWords[1]==expected.returned&&seekWords[2]==expected.pending}
            catch(_:Exception){false}catch(_:LinkageError){false}
        safeReport("A2_SEEK_SHADOW trace=$trace seq=$event op=$op arg=$arg expected=${expected.effect},${expected.returned},${expected.pending} verdict=${if(ok)"MATCH" else "UNQUALIFIED"} scope=LATEST_TARGET_ONLY authority=${if(candidate)"CANDIDATE" else "SHADOW"}")
        PlanA2ActivationEvidence.mark(if(!ok)PlanA2ActivationEvidence.Event.SELECTION_FALLBACK else PlanA2ActivationEvidence.Event.SEEK_SHADOW_MATCH)
        if(!ok){close();return null}
        return NativeSeekResult(seekWords[0].toInt(),seekWords[1],seekWords[2])
    }

    fun observeSeek(op:Int,arg:Long,returned:Long,pending:Long,effect:Int):Boolean =
        decideSeek(op,arg,NativeSeekResult(effect,returned,pending))!=null

    fun close() {
        if(closed)return
        closed=true
        installedOwner=null
        val released=try { NativeSessionShadow.nativeClose(NativeSessionShadow.VERSION,handle)==1 }
        catch(_:Exception){false}
        catch(_:LinkageError){false}
        if(released)safeReport("A2_SELECTION_SHADOW trace=$trace events=$sequence controls=$controlSequence close=CONFIRMED")
        else {
            // A short contended native registry must not leak capacity or
            // block a playback control on the main looper. Hold only this
            // exact scalar handle until the background close completes.
            try{
                safeReport("A2_SELECTION_SHADOW trace=$trace events=$sequence controls=$controlSequence close=DEFERRED")
                retirements.execute {
                    val done=try{NativeSessionShadow.nativeRetireAfterDrain(NativeSessionShadow.VERSION,handle)==1}
                        catch(_:Exception){false}catch(_:LinkageError){false}
                    safeReport("A2_SELECTION_SHADOW trace=$trace events=$sequence controls=$controlSequence close=${if(done)"CONFIRMED" else "UNCONFIRMED"} reason=DEFERRED_DRAIN")
                }
            }catch(_:java.util.concurrent.RejectedExecutionException){
                safeReport("A2_SELECTION_SHADOW trace=$trace events=$sequence controls=$controlSequence close=UNCONFIRMED reason=RETIREMENT_CAPACITY")
            }
        }
    }

    companion object {
        private val traceIds=java.util.concurrent.atomic.AtomicLong()
        private val retirements=java.util.concurrent.ThreadPoolExecutor(1,1,30L,
            java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.ArrayBlockingQueue(8),
            {task->Thread(task,"A2ShadowRetire").apply{isDaemon=true}}).apply{allowCoreThreadTimeOut(true)}

        fun open(epoch:Long,installed:Any?,report:(String)->Unit,candidate:Boolean=false,
                 traceSuccess:()->Boolean={true}):NativeSelectionShadowObserver? {
            val handle=try { NativeSessionShadow.nativeOpen(NativeSessionShadow.VERSION) }
            catch(_:Exception){0L}
            catch(_:LinkageError){0L}
            if(handle<=0L) {
                PlanA2ActivationEvidence.mark(PlanA2ActivationEvidence.Event.SELECTION_FALLBACK)
                runCatching { report("A2_SELECTION_SHADOW verdict=UNAVAILABLE") }
                return null
            }
            val observer=NativeSelectionShadowObserver(handle,epoch,report,traceIds.incrementAndGet(),candidate,traceSuccess)
            return observer.takeIf{it.observe(4,0L,installed,epoch,null,4)}
        }
    }
}
