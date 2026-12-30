package app.grandvisor

/** The transport can repeat its short history; a future event is retained
 * until the receiver's own media clock reaches it. No wall-clock comparison
 * to the sender. A null payload or pause retires all active cells. */
internal class OvertakeReceiverPresentation(capacity:Int) {
    private val queue=OvertakeQueue(capacity)
    private val seen=LinkedHashSet<OvertakeEvent>()
    private val future=LinkedHashSet<OvertakeEvent>()
    private var epoch:Long?=null
    private var primed=false
    private var lastMedia:Long?=null
    private var active=emptyList<OvertakeQueue.Visible>()
    val needsTick get()=future.isNotEmpty()||active.isNotEmpty()
    private fun suspendPresentation(){
        queue.reset();future.clear();active=emptyList();primed=false;lastMedia=null
    }
    fun update(events:List<OvertakeEvent>?,media:Long,now:Long,owner:Long,ready:Boolean,durationMs:Int=OvertakeDuration.DEFAULT):List<OvertakeQueue.Visible>{
        if(epoch!=owner){suspendPresentation();seen.clear();epoch=owner}
        if(events==null||!ready){suspendPresentation();return emptyList()}
        val previous=lastMedia
        if(previous!=null&&(media<previous-100||media-previous>2500)){
            suspendPresentation();seen.clear()
        }
        lastMedia=media
        if(!primed){
            // Pre-roll history must not replay on attachment. An event at the
            // exact first displayed timestamp is due on this frame.
            events.filter{it.utc<media}.forEach{seen.add(it)}
            primed=true
        }
        // A sender can withdraw a prediction that is no longer a battle.
        // Confirmed events are retained until their short freshness deadline.
        future.removeAll{it.kind==OvertakeKind.PREDICTION&&it !in events}
        queue.withdrawPredictions(events)
        for(e in events){
            if(e in seen||e in future||media-e.utc !in -2000L..2000L)continue
            if(e.kind==OvertakeKind.CONFIRMED)future.removeAll{
                it.kind==OvertakeKind.PREDICTION&&it.driver==e.driver&&it.opponent==e.opponent
            }
            future.add(e)
        }
        future.removeAll{media-it.utc>2000L}
        val due=future.filter{it.utc<=media}
        future.removeAll(due.toSet())
        due.forEach{seen.add(it)}
        while(seen.size>128)seen.remove(seen.first())
        while(future.size>16){
            val drop=future.lastOrNull{it.kind==OvertakeKind.PREDICTION}?:future.last()
            future.remove(drop);seen.add(drop)
        }
        queue.offer(due)
        active=queue.advance(media,now,durationMs=durationMs)
        return active
    }
}

internal data class OvertakeStripFit(val size:Int,val capacity:Int)
internal fun overtakeStripFit(widthDp:Float,requestedSize:Int,fontScale:Float=1f):OvertakeStripFit{
    val available=(widthDp-14f).coerceAtLeast(1f)
    val textScale=fontScale.coerceIn(1f,2f)
    val size=minOf(requestedSize.coerceIn(60,150),(available/(1.55f*textScale)).toInt().coerceAtLeast(1))
    val cell=(155f*size/100f*textScale).coerceAtLeast(1f)
    return OvertakeStripFit(size,(available/cell).toInt().coerceIn(1,3))
}
