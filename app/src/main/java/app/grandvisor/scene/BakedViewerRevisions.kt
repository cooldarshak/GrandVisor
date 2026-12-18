package app.grandvisor.scene

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableLongStateOf

/** Main-thread ownership, not a hash of the root RenderNode. Unknown content,
 * duplicate roles, incomplete layout and uncommitted descendant revisions all
 * prohibit reuse. Bound the registry even while old transitions are exiting. */
internal const val MAX_BAKED_VISUAL_OWNERS=192
internal class BakedViewerRevisions {
    private data class Child(val role:String?,val supplemental:Boolean,val read:()->Long?,val ready:()->Boolean,val diagnostic:(()->String)?)
    private val children=LinkedHashMap<Any,Child>()
    private var overflow=0
    private var generation=0L
    private var rootKey:List<Any?>?=null
    private var expected:Set<String> = emptySet()
    private var recorded:List<Long>?=null
    private var recordedGeneration=-1L
    private val rootWake=mutableLongStateOf(0L)
    private var wakeSerial=0L
    // Observed in the actual root draw, not in composition. A changed child
    // RenderNode can independently redraw without the parent draw lambda.
    // Wake that parent once to reseal the complete ordered picture.
    fun observeRootWake():Long=rootWake.longValue
    fun childChanged(){recorded=null;recordedGeneration=-1L;rootWake.longValue=++wakeSerial}
    // Unknown-but-drawn content can submit fresh. An incomplete replacement
    // sprite plane cannot submit even a fresh partial frame.
    fun captureReady():Boolean=rootKey!=null&&recordedGeneration==generation&&children.values.all{try{it.ready()}catch(_:RuntimeException){false}}
    private var nextRole=0L
    fun allocateRole(prefix:String):String="$prefix:${++nextRole}"
    fun configure(key:List<Any?>,roles:Set<String>){
        if(rootKey!=key || expected!=roles){
            rootKey=key.toList();expected=roles.toSet();generation++;topology=null;topologyGeneration=-1;childChanged()
        }
    }
    fun add(token:Any,role:String?,read:()->Long?):Boolean=register(token,role,false,read,{true})
    fun addFrameOwner(token:Any,role:String,read:()->Long?,ready:()->Boolean):Boolean=register(token,role,false,read,ready)
    fun addSupplementalFrameOwner(token:Any,role:String,read:()->Long?,ready:()->Boolean):Boolean=register(token,role,true,read,ready)
    // Supplemental owners are instantiated at actual visual branches. They
    // cannot satisfy a required map/tower slot or silently replace one.
    fun addSupplemental(token:Any,role:String,read:()->Long?):Boolean=register(token,role,true,read,{true})
    fun addSupplemental(token:Any,role:String,read:()->Long?,diagnostic:()->String):Boolean=register(token,role,true,read,{true},diagnostic)
    private fun register(token:Any,role:String?,supplemental:Boolean,read:()->Long?,ready:()->Boolean,diagnostic:(()->String)?=null):Boolean{
        check(token !in children)
        val required=role!=null&&!supplemental&&role in expected
        if(children.size>=MAX_BAKED_VISUAL_OWNERS||(!required&&children.size>=MAX_BAKED_VISUAL_OWNERS-2)){overflow++;generation++;topology=null;topologyGeneration=-1;childChanged();return false}
        children[token]=Child(role,supplemental,read,ready,diagnostic);generation++;topology=null;topologyGeneration=-1;childChanged();return true
    }
    fun remove(token:Any,admitted:Boolean){
        if(admitted){check(children.remove(token)!=null)}else{check(overflow>0);overflow--}
        generation++;topology=null;topologyGeneration=-1;childChanged()
    }
    private var topologyGeneration=-1L
    private var topology:List<Child>?=null
    private fun validatedTopology():List<Child>? {
        if(topologyGeneration==generation)return topology
        topologyGeneration=generation
        topology=null
        if(rootKey==null||overflow!=0)return null
        val seen=HashSet<String>()
        val required=HashSet<String>()
        val ordered=ArrayList<Child>(children.size)
        // Static role/membership proof is tied to the exact topology
        // generation. Dynamic child readiness/revision is NEVER cached.
        for(child in children.values) {
            val role=child.role?:return null
            if(!seen.add(role))return null
            if(child.supplemental){if(role in expected)return null}
            else{if(role !in expected)return null;required.add(role)}
            ordered+=child
        }
        if(required!=expected)return null
        topology=ordered
        return topology
    }
    private fun current():List<Long>?{
        val ordered=validatedTopology()?:return null
        val result=ArrayList<Long>(1+ordered.size)
        result+=generation
        for(child in ordered)
            result+=try{child.read()?:return null}catch(_:RuntimeException){return null}
        return result
    }
    fun invalidate(){recorded=null;recordedGeneration=-1L}
    fun recorded(){recordedGeneration=generation;recorded=current()}
    fun revision():List<Long>?=if(captureReady())current()?.takeIf{it==recorded}else null
    /** A child may finish independently after the parent recorded. Once
     * every owner has a revision, a new root draw can seal that exact vector.
     * Unknown or missing owners must never cause repeated recording attempts. */
    fun canReseal():Boolean = captureReady() && current()?.let { it != recorded } == true
    fun diagnostic():String="generation=$generation recorded=$recordedGeneration overflow=$overflow expected=$expected topologyValid=${validatedTopology()!=null} sealed=${recorded!=null} unresolved="+
        children.values.filter{try{it.read()==null}catch(_:RuntimeException){true}}.map{child->child.role+(child.diagnostic?.let{read->":"+runCatching{read()}.getOrDefault("diagnostic-unavailable")}?:"")}
}
internal val LocalBakedViewerRevisions=compositionLocalOf<BakedViewerRevisions?>{null}

/** Explicit negative ownership for an actual, independently drawn subtree.
 * Its lifetime includes outgoing animations; it does not alter the picture. */
@Composable
internal fun BakedUnknownLayer(){
    val tree=LocalBakedViewerRevisions.current?:return
    val token=remember(tree){Any()}
    DisposableEffect(tree,token){
        val admitted=tree.add(token,null){null}
        onDispose{tree.remove(token,admitted)}
    }
}


/** A supported real painter whose independent animation is deliberately
 * submitted fresh while visible. Never certify unchanged animated pixels.
 * Leaving the actual visual branch retires the owner and permits reuse. */
@Composable
internal fun BakedLiveLayer(role:String){
    val tree=LocalBakedViewerRevisions.current?:return
    val token=remember(tree,role){Any()}
    DisposableEffect(tree,token){
        val admitted=tree.addSupplemental(token,role){null}
        onDispose{tree.remove(token,admitted)}
    }
}
