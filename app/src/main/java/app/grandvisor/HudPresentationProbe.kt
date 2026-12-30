package app.grandvisor

/** A stamp describes the main-thread source sample of an actual HUD frame.
 * Some producers use a scene revision instead of media UTC as their clock. */
internal data class HudFrameStamp(val sequence:Long,val sceneClock:Long,val revision:Long,val mediaTimeMs:Long?,
    val codecIdentity:app.grandvisor.scene.SceneCodecTimestampCorrelation.FrameIdentity?=null,
    val selectionScene:app.grandvisor.scene.VideoScene?=null)

/** Bounded, nonwaiting query of compositor-reported presentation for one
 * independent clear window. Frame IDs are never reused across EGL owners.
 * Pending/invalid/expired/failed are distinct from completed. */
internal class HudPresentationProbe(private val owner:Long,
    private val nextId:()->Long,private val query:(Long)->Long,
    private val now:()->Long=System::nanoTime,
    private val trace:(String)->Unit={android.util.Log.i("PitwallHudPresent",it)},
    private val observed:((Long,Long)->Unit)?=null,
    private val deferSceneQueries:Boolean=false):AutoCloseable {
    private data class Pending(val id:Long,val submitted:Long,val stamp:HudFrameStamp?,
        var retryAfter:Long = 0L, var accessRetries:Int = 0)
    private val pendingLimit = 8
    private val pending = ArrayDeque<Pending>(pendingLimit)
    private var backlogSkipped = 0L
    var observedStamped:((HudFrameStamp,Long,Long)->Unit)?=null
    private var requested=0L
    private var completed=0L
    private var invalid=0L
    private var failed=0L
    private var expired=0L
    private var idFailed=0L
    private var consecutiveIdFailures=0
    private var consecutiveQueryFailures=0
    private var nextQueryAttemptNs=Long.MIN_VALUE
    private var nextIdAttemptNs=Long.MIN_VALUE
    private var maxDelay=0L
    private var allCompleted=0L
    private var totalRequested=0L
    private var totalInvalid=0L
    private var totalFailed=0L
    private var totalExpired=0L
    private var totalIdFailed=0L
    private var abandoned=0L
    private val statuses=linkedMapOf<String,Long>()
    private var otherStatuses=0L
    private var closed=false
    private var unsupported=false
    // Keep diagnostic cardinality bounded, including unknown vendor codes.
    private fun status(kind:String, code:Long) {
        val label=when {
            code==-4L -> "unsupported"
            code==-8L -> "no_current_egl_context"
            code==-3L -> "generic"
            code<=-0x10000L && code>=-0x1ffffL -> "egl_0x"+(-code-0x10000L).toString(16)
            else -> "unknown"
        }
        val key="${kind}_$label"
        val prior=statuses[key]
        if(prior!=null||statuses.size<16) statuses[key]=(prior?:0L)+1L else otherStatuses++
    }
    fun counters():String =
        "totalRequested=$totalRequested totalCompleted=$allCompleted totalInvalid=$totalInvalid " +
            "totalQueryFailed=$totalFailed totalExpired=$totalExpired totalIdFailed=$totalIdFailed " +
            "abandoned=$abandoned pending=${pending.size} backlogSkipped=$backlogSkipped capability=${if(unsupported) "UNSUPPORTED" else "UNKNOWN_OR_AVAILABLE"} statuses=${statuses.entries.joinToString(","){ "${it.key}:${it.value}" }} otherStatuses=$otherStatuses"
    private var start=0L
    fun beforeSwap():Long? {
        if(closed||unsupported)return null
        poll()
        if(unsupported)return null
        start=now()
        if(start<nextIdAttemptNs||start<nextQueryAttemptNs)return null
        // Keep admitted frame IDs until an actual observation or expiry.
        // A full diagnostic queue says nothing about the displayed picture.
        if (pending.size >= pendingLimit) {
            backlogSkipped++
            return null
        }
        val id=nextId()
        if(id<0){
            idFailed++;totalIdFailed++;status("id",id)
            if(id == -4L) { unsupported=true; return null }
            // Unsupported drivers may reject every query. Back off only
            // diagnostics, never rendering, and retry periodically.
            consecutiveIdFailures=(consecutiveIdFailures+1).coerceAtMost(6)
            nextIdAttemptNs=start+(50_000_000L shl (consecutiveIdFailures-1))
            return null
        }
        consecutiveIdFailures=0;nextIdAttemptNs=Long.MIN_VALUE
        return id
    }
    fun afterSwap(id:Long?,stamp:HudFrameStamp?){
        if(closed||id==null)return
        requested++;totalRequested++
        if (pending.size >= pendingLimit) {
            abandoned++
            return
        }
        // Texture consumers may only publish the frame record on a later refresh.
        pending.addLast(Pending(id,start,stamp,if (deferSceneQueries) now()+32_000_000L else 0L))
        poll()
    }
    fun failedSwap(){ /* The frame ID was not committed. Never query it. */ }
    fun hasPending()=pending.isNotEmpty()
    fun poll(){
        if(closed||unsupported)return
        val count=pending.size
        repeat(count){
            if(unsupported) return@repeat
            val frame=pending.removeFirst()
            if (deferSceneQueries && now() < frame.retryAfter) {
                pending.addLast(frame)
                return@repeat
            }
            val value=query(frame.id)
            if (deferSceneQueries && value == -0x13002L && frame.accessRetries < 2 &&
                now() - frame.submitted < 400_000_000L) {
                frame.accessRetries++
                frame.retryAfter = now() + 32_000_000L
                status("retry", value)
                pending.addLast(frame)
                return@repeat
            }
            when {
                value==-2L && now()-frame.submitted<500_000_000L -> pending.addLast(frame)
                value==-2L -> { expired++;totalExpired++ }
                value==-1L -> { invalid++;totalInvalid++ }
                value<0L -> {
                    failed++;totalFailed++;status("query",value)
                    if(value == -4L || (deferSceneQueries && value == -0x13002L && consecutiveQueryFailures >= 2)) {
                        trace("owner=$owner status=TIMESTAMP_UNAVAILABLE fallback=SUBMISSION_ONLY physicalPresentation=UNVERIFIED")
                        unsupported=true
                        abandoned+=pending.size
                        pending.clear()
                        return@repeat
                    }
                    consecutiveQueryFailures=(consecutiveQueryFailures+1).coerceAtMost(8)
                    // EGL frame IDs can succeed while every timestamp query
                    // fails. Stop issuing new diagnostic IDs temporarily.
                    if(consecutiveQueryFailures>=3)nextQueryAttemptNs=now()+
                        (100_000_000L shl (consecutiveQueryFailures-3))
                }
                // These times share Android CLOCK_MONOTONIC. A timestamp
                // before the swap request is inconsistent with this frame.
                value<frame.submitted -> { failed++;totalFailed++;status("clock",0) }
                else -> {
                    consecutiveQueryFailures=0;nextQueryAttemptNs=Long.MIN_VALUE
                    completed++;allCompleted++
                    observed?.invoke(frame.submitted,value)
                    frame.stamp?.let { observedStamped?.invoke(it,frame.submitted,value) }
                    maxDelay=maxOf(maxDelay,value-frame.submitted)
                    // Retain bounded sampled attribution plus full counters.
                    if(allCompleted==1L||allCompleted%32L==0L)
                        trace("owner=$owner frameId=${frame.id} sequence=${frame.stamp?.sequence?:-1} "+
                            "sceneClock=${frame.stamp?.sceneClock?:-1} revision=${frame.stamp?.revision?:-1} "+
                            "mediaTimeMs=${frame.stamp?.mediaTimeMs?:-1} submitNs=${frame.submitted} presentNs=$value" +
                            (frame.stamp?.selectionScene?.let { scene ->
                                " atlasGeneration=${scene.atlasGeneration} geometry=${scene.width}x${scene.height} " +
                                    "windows=${scene.windows.joinToString(";"){ w -> "${w.id}:${w.source}:${w.x}:${w.y}:${w.width}:${w.height}" }}"
                            } ?: ""))
                }
            }
        }
    }
    fun take():OverlayAtlasProof {
        val proof=OverlayAtlasProof(presentSupported=if(unsupported) 0 else 1,presentRequested=requested,presentCompleted=completed,
            presentInvalid=invalid,presentQueryFailed=failed,presentExpired=expired,presentIdFailed=idFailed,
            maxPresentDelayNs=maxDelay)
        requested=0;completed=0;invalid=0;failed=0;expired=0;idFailed=0;maxDelay=0
        return proof
    }
    /** Surface lifetime already ended: do not issue EGL queries on a retired owner. */
    fun abandon(){
        if(closed)return
        abandoned+=pending.size
        pending.clear();closed=true
        trace("owner=$owner terminal=ABANDONED ${counters()}")
    }
    override fun close(){
        if(closed)return
        poll()
        expired+=pending.size;totalExpired+=pending.size;pending.clear();closed=true
        trace("owner=$owner terminal=CLOSED ${counters()}")
    }
}
