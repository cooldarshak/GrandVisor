package app.grandvisor.tiled

import app.grandvisor.DiagnosticLogs
import app.grandvisor.NativeSessionShadow

/** One bounded independently modeled LRU/expiry membership index. Never
 * retains a media body, raw authorization or any source ID outside Kotlin. */
internal class MetadataIndexShadow(private val backend:Backend=JniBackend):AutoCloseable {
    companion object {
        @Volatile var candidateEnabled=false
        // JNI wire limits mirror metadata_index.rs. Init weights are bytes.
        const val MAX_PLAYLISTS = 24
        const val MAX_INITS = 11
        const val MAX_INIT_ENTRY_BYTES = 64 * 1024
        const val MAX_INIT_BYTES = 8 * MAX_INIT_ENTRY_BYTES
        private const val MAX_MEMBERS = MAX_PLAYLISTS + MAX_INITS
    }
    internal interface Backend {
        fun open():Long
        fun command(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,ids:LongArray):Int
        val supportsOwnedMutations:Boolean get()=false
        fun mutate(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,out:LongArray):Boolean=false
        fun close(handle:Long):Boolean
    }
    private object JniBackend:Backend {
        override fun open()=NativeSessionShadow.nativeMetadataIndexOpen(NativeSessionShadow.VERSION)
        override fun command(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,ids:LongArray):Int{
            val start=app.grandvisor.PlanA2ActivationEvidence.boundaryStart()
            val result=NativeSessionShadow.nativeMetadataIndexCommand(NativeSessionShadow.VERSION,handle,op,kind,key,scope,at,weight,flags,ids)
            app.grandvisor.PlanA2ActivationEvidence.boundaryFinish(app.grandvisor.PlanA2ActivationEvidence.BoundaryOp.INDEX_JNI,
                start,result in 1..3,56L+ids.size*8L,4L)
            return result
        }
        override val supportsOwnedMutations=true
        override fun mutate(handle:Long,op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,out:LongArray):Boolean{
            val start=app.grandvisor.PlanA2ActivationEvidence.boundaryStart()
            val accepted=NativeSessionShadow.nativeMetadataIndexMutate(NativeSessionShadow.VERSION,handle,op,kind,key,scope,at,weight,flags,out)==1
            app.grandvisor.PlanA2ActivationEvidence.boundaryFinish(app.grandvisor.PlanA2ActivationEvidence.BoundaryOp.INDEX_MUTATION_JNI,
                start,accepted,56L,out.size*8L)
            return accepted
        }
        override fun close(handle:Long)=NativeSessionShadow.nativeMetadataIndexClose(NativeSessionShadow.VERSION,handle)==1
    }
    private val trace=ArchiveModelTrace("INDEX")
    private val keys=HashMap<Any,Long>()
    private val scopes=HashMap<Any,Long>()
    private val noMembership=LongArray(0)
    private var serial=0L
    private var handle=try{backend.open()}
        catch(_:Exception){0L}catch(_:LinkageError){0L}
    private var events=0L
    private fun note(verdict:String,op:Int) {
        if(DiagnosticLogs.recording)android.util.Log.i("PitwallPlanA2",
            "A2_METADATA_INDEX op=$op events=$events verdict=$verdict scope=VALIDATED_TTL_LRU_ONLY")
    }
    init{trace.record("OPEN","",handle>0);if(handle<=0)note("UNAVAILABLE",0)}
    fun put(kind:Int,key:Any,scope:Any?,expires:Long,weight:Int,warm:Boolean,playlists:Set<*>,inits:Set<*>) {
        if(handle<=0)return
        val id=keys.getOrPut(key){++serial}
        command(1,kind,id,scopeId(scope),expires,weight.toLong(),if(warm)1 else 0,1,playlists,inits)
    }
    data class Mutation(val retired:List<Any>,val survivors:Int,val nextExpiry:Long)
    val ownedMutations get()=handle>0&&backend.supportsOwnedMutations
    private val mutationOut=LongArray(3 + MAX_MEMBERS)
    fun putOwned(kind:Int,key:Any,scope:Any?,expires:Long,weight:Int,warm:Boolean):Mutation? {
        if(!ownedMutations)return null
        val id=keys.getOrPut(key){++serial}
        return mutate(7,kind,id,scopeId(scope),expires,weight.toLong(),if(warm)1 else 0)
    }
    fun pruneOwned(now:Long):Mutation? = if(ownedMutations)mutate(8,0,0,0,now,0,0)else null
    fun discardOwned():Mutation? = if(ownedMutations)mutate(9,0,0,0,0,0,0)else null
    private fun mutate(op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int):Mutation? {
        if(!ownedMutations)return null
        events++
        val accepted=try{backend.mutate(handle,op,kind,key,scope,at,weight,flags,mutationOut)}
            catch(_:Exception){false}catch(_:LinkageError){false}
        val removed=mutationOut[0];val survivors=mutationOut[1];val expires=mutationOut[2]
        val ids=if(accepted&&removed in 0L..MAX_MEMBERS.toLong())mutationOut.copyOfRange(3,3+removed.toInt())else LongArray(0)
        val mapped=if(accepted)ids.asSequence().mapNotNull{id->keys.entries.firstOrNull{it.value==id}?.key}.toList()else emptyList()
        if(!accepted||removed !in 0L..MAX_MEMBERS.toLong()||survivors !in 0L..MAX_MEMBERS.toLong()||expires<=0||
            mapped.size!=removed.toInt()||mapped.distinct().size!=mapped.size||keys.size-removed.toInt()!=survivors.toInt()||
            (survivors==0L)!=(expires==Long.MAX_VALUE)||op==7&&key in ids){
            trace.invalidate();note("UNQUALIFIED_OWNED_MUTATION",op);close();return null
        }
        mapped.forEach{keys.remove(it)}
        // Replay uses the equivalent legacy mutation with the exact committed
        // native survivor IDs. This is diagnostic serialization, not a Kotlin
        // cache eviction decision or per-lookup membership reconstruction.
        val legacy=when(op){7->1;8->3;else->4}
        trace.record("INDEX",true) {
            "op=$legacy kind=$kind key=$key scope=$scope at=$at weight=$weight flags=$flags expected=1 actual=1 keys=${keys.values.joinToString(",").ifEmpty{"-"}}"
        }
        note("OWNED_MUTATION",op)
        return Mutation(mapped,survivors.toInt(),expires)
    }

    // Read immediately by the cache under its monitor. No URI, scope or
    // opaque ID leaves this owner. A closed handle never sends a command.
    enum class Probe { NONE, COLD, KNOWN }
    var lastProbe = Probe.NONE
        private set

    /** The native membership index owns candidate hit/miss decisions. Kotlin
     * still owns payload bytes and verifies network/auth scope before use.
     * Null means the index is unavailable or unqualified; use the Kotlin map. */
    fun lookup(kind:Int,key:Any,scope:Any?,required:Boolean,speculative:Boolean,hit:Boolean,
               playlists:Set<*>,inits:Set<*>,candidate:Boolean=false,prunedAt:Long=0):Boolean? {
        lastProbe = Probe.NONE
        if(handle<=0)return null
        val result=command(if(candidate)6 else 2,kind,keys[key]?:0L,scopeId(scope),
            if(candidate)prunedAt else 0,0,(if(required)1 else 0) or (if(speculative)2 else 0),
            if(candidate)null else if(hit)2 else 3,playlists,inits)
        return if(candidate&&result!=null)result==2 else null
    }
    fun prune(now:Long,playlists:Set<*>,inits:Set<*>)=command(3,0,0,0,now,0,0,1,playlists,inits)
    fun discardWarm(playlists:Set<*>,inits:Set<*>)=command(4,0,0,0,0,0,0,1,playlists,inits)
    private fun scopeId(scope:Any?):Long {
        if(scope==null)return 0L
        if(scopes.size>=64&&!scopes.containsKey(scope)){trace.invalidate();note("UNQUALIFIED_SCOPE_CAP",0);close();return 0L}
        return scopes.getOrPut(scope){++serial}
    }
    private fun command(op:Int,kind:Int,key:Long,scope:Long,at:Long,weight:Long,flags:Int,expected:Int?,playlists:Set<*>,inits:Set<*>):Int? {
        if(handle<=0)return null
        events++
        // Candidate lookups run inside the cache monitor. Every insert,
        // expiry and discard has already committed an exact reconciliation;
        // no membership copy is necessary for a read-only lookup.
        val actual=if(op==6)null else (playlists+inits).filterNotNull().toSet()
        val ids=actual?.map{keys[it]?:0L}?.toLongArray() ?: noMembership
        if (op == 2 || op == 6) lastProbe = if (key == 0L) Probe.COLD else Probe.KNOWN
        val result=try{backend.command(handle,op,kind,key,scope,at,weight,flags,ids)}
            catch(_:Exception){0}catch(_:LinkageError){0}
        val qualified=if(expected==null)result==2||result==3 else result==expected
        trace.record("INDEX",qualified) {
            "op=$op kind=$kind key=$key scope=$scope at=$at weight=$weight flags=$flags expected=${expected?:"NATIVE"} actual=$result keys=${ids.joinToString(",").ifEmpty{"-"}}"
        }
        if(!qualified){note("UNQUALIFIED",op);close();return null}
        if(actual!=null)keys.keys.retainAll(actual)
        note("MATCH",op)
        return result
    }
    override fun close(){
        if(handle<=0)return
        val old=handle;handle=0
        val done=try{backend.close(old)}
            catch(_:Exception){false}catch(_:LinkageError){false}
        trace.record("CLOSE","",done)
        keys.clear();scopes.clear();note(if(done)"RETIRED_MODEL_ONLY" else "UNCONFIRMED",0)
    }
}
