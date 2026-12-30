package app.grandvisor

import kotlin.math.abs

internal data class OvertakeRestriction(val utc:Long,val driver:String?)

/** Preserve continuous race distance across the asynchronous lap counter
 * and the physical finish-line crossing. Never infer a whole lap away from
 * the boundary or from another driver's lap count. */
internal class OvertakeDistance {
    private data class Previous(val utc:Long,val distance:Double)
    private val previous=HashMap<String,Previous>()
    fun clear(){previous.clear()}
    fun at(id:String,utc:Long,lap:Int,progress:Double):Double?{
        if(lap<1||!progress.isFinite()||progress !in 0.0..1.0)return null
        val raw=lap-1+progress
        val p=previous[id]
        if(p==null||utc<=p.utc||utc-p.utc>1500){
            if(progress<.025||progress>.975){previous.remove(id);return null}
            previous[id]=Previous(utc,raw)
            return raw
        }
        val nearLine=progress<.075||progress>.925
        val d=if(nearLine){
            val low=raw-1; val high=raw+1
            val lowGap=abs(low-p.distance); val rawGap=abs(raw-p.distance); val highGap=abs(high-p.distance)
            if(lowGap<=rawGap&&lowGap<=highGap)low else if(rawGap<=highGap)raw else high
        }else raw
        if(d<0||abs(d-p.distance)>.060001){
            previous.remove(id);return null
        }
        previous[id]=Previous(utc,d)
        return d
    }
}

/** A separate, bounded clock cursor; process only newly available media-time
 * samples, including a short live publication catch-up. No permanent event
 * thread, independent timer, or extrapolation beyond received positions. */
internal class OvertakeFrameSampler {
    enum class Progress { SAMPLING, AT_FRONTIER, NO_POSITION, STALE_POSITION, DISCONTINUITY }
    var progress = Progress.SAMPLING
        private set
    private val hintWindow = OvertakeEventWindow<OvertakeHint> { it.utc }
    private val restrictionWindow = OvertakeEventWindow<OvertakeRestriction> { it.utc }
    private var geometry:TrackGeometry?=null
    private var projection:NativeCircuitProjection?=null
    private var native=false
    private val distance=OvertakeDistance()
    private var last:OvertakeFrame?=null
    private var sampledUtc:Long?=null
    private data class Row(val car:Car,val rank:Int,val lap:Int,val gap:Int?,val utc:Long,
        val active:Boolean,val gapUtc:Long?)
    data class Batch(val frame: OvertakeFrame, val events: List<OvertakeEvent>,
                     val directorEvents: List<OvertakeEvent> = emptyList())
    fun reset(){last=null;sampledUtc=null;distance.clear()}
    /** Historical snapshots only retain changed values. A subsequent sector,
     * lap or rank change is not a new gap measurement. Fail closed if the
     * last observed gap change is not recent or cannot be recovered. */
    private fun historicalGapUtc(h:DriverLaps,index:Int,utc:Long):Long?{
        val gap=h.states.getOrNull(index)?.ahead?:return null
        var i=index
        while(i>=0&&utc-h.snapshotTimeline[i]<=2500L){
            if(i>0&&h.states[i-1].ahead!=gap)return h.snapshotTimeline[i]
            i--
        }
        return null
    }
    private fun recentlyInPit(h:DriverLaps,index:Int,utc:Long):Boolean{
        var i=index
        while(i>=0){
            val at=h.snapshotTimeline[i]
            if(utc-at>2500L)return h.states[i].inPit
            if(h.states[i].inPit)return true
            i--
        }
        return false
    }
    fun through(t:SessionTiming,mediaUtc:Long,nativeRequested:Boolean,engine:OvertakeEngine,
                director: OvertakeEngine? = null):Batch?{
        val separateDirector = director?.takeUnless { it === engine }
        fun resetSignals() {
            reset()
            engine.reset()
            separateDirector?.reset()
        }
        val frontier = t.lastTrackUtc
        if (t.live && frontier == null) {
            progress = Progress.NO_POSITION
            return null
        }
        val target = if (t.live) minOf(mediaUtc, requireNotNull(frontier)) else mediaUtc
        if(target<=0||mediaUtc-target>2500L){
            progress = Progress.STALE_POSITION
            resetSignals()
            return null
        }
        progress = if (t.live && target == frontier) Progress.AT_FRONTIER else Progress.SAMPLING
        if(geometry!=null&&(geometry!==t.geometry||native!=nativeRequested))resetSignals()
        val prior=sampledUtc
        if(prior==null||target<prior||target-prior>2500L){
            if (prior != null) progress = Progress.DISCONTINUITY
            resetSignals()
            val frame=sample(t,target,nativeRequested)?:return null
            sampledUtc=target;last=frame;engine.advance(frame)
            separateDirector?.advance(frame)
            return Batch(frame,emptyList())
        }
        if(target-prior<100L)return last?.let{Batch(it,emptyList())}
        var cursor:Long=prior
        val events=ArrayList<OvertakeEvent>()
        val directorEvents = separateDirector?.let { ArrayList<OvertakeEvent>() }
        while(target-cursor>=100L){
            cursor+=100L
            val frame=sample(t,cursor,nativeRequested)
            if(frame==null){resetSignals();return null}
            if(!engine.allowed(frame.condition))events.clear()
            events+=engine.advance(frame)
            if (separateDirector != null && directorEvents != null) {
                if (!separateDirector.allowed(frame.condition)) directorEvents.clear()
                directorEvents += separateDirector.advance(frame)
            }
            last=frame;sampledUtc=cursor
        }
        val alerts = events.filter { mediaUtc - it.utc in 0..2000L }
        val coverage = if (director === engine) alerts
            else directorEvents?.filter { mediaUtc - it.utc in 0..2000L }.orEmpty()
        return last?.let { Batch(it, alerts, coverage) }
    }
    fun sample(t:SessionTiming,utc:Long,nativeRequested:Boolean):OvertakeFrame?{
        if ((!t.isRace && !t.type.equals("Sprint",true)) || t.name.contains("Qualifying",true) ||
            t.archivePartial || !t.hasStartFinish || t.outline.size<8 || t.beforePositions(utc) ||
            t.startedUtc?.let{utc>=it}!=true || t.finishedUtc?.let{utc>=it}==true)return null
        val condition=when(t.flags.at(utc,nativeRequested).track){
            TrackCondition.SAFETY_CAR,TrackCondition.SAFETY_CAR_ENDING->OvertakeCondition.SC
            TrackCondition.VSC,TrackCondition.VSC_ENDING->OvertakeCondition.VSC
            TrackCondition.RED->OvertakeCondition.RED
            TrackCondition.CLEAR->OvertakeCondition.CLEAR
        }
        if(geometry!==t.geometry||native!=nativeRequested){
            geometry=t.geometry;native=nativeRequested
            projection=if(native)NativeCircuitProjection(t.geometry)else null
            distance.clear()
        }
        val restrictions=restrictionWindow.at(t.overtakeRestrictions, utc, 2500L)
        val ids=if(t.overtakeLiveRows.isEmpty())t.laps.keys else (t.laps.keys+t.overtakeLiveRows.keys)
        var subscriptionUtc:Long?=null
        val rows=ids.mapNotNull{id->
            val h=t.laps[id]
            val idx=h?.snapshotTimeline?.floorIndex(utc)?:-1
            val at=h?.snapshotTimeline?.getOrNull(idx)
            val state=h?.atSnapshot(idx,utc)
            val raw=OvertakeLiveHistory.at(t.overtakeLiveRows[id],utc)
            raw?.subscriptionUtc?.let{subscriptionUtc=maxOf(subscriptionUtc?:it,it)}
            val rank=raw?.rank?:state?.position?:return@mapNotNull null
            val lap=raw?.lap?:h?.lapAt(utc)?:return@mapNotNull null
            val track=t.tracks[id]?:return@mapNotNull null
            val pi=track.timeline.floorIndex(utc)
            val left=track.timeline.getOrNull(pi)?:return@mapNotNull null
            val right=track.timeline.getOrNull(pi+1)?:left
            if(utc-left>1000||right-utc>1500||utc>track.endMs)return@mapNotNull null
            val point=track.at(utc)?:return@mapNotNull null
            val gap=if(raw?.gapKnown==true)raw.gap else OvertakeGap.feed(state?.ahead)
            val gapUtc=if(raw?.gapKnown==true)raw.gapUtc else h?.let{historicalGapUtc(it,idx,utc)}
            val pit=raw?.inPit?:state?.inPit
            val stopped=raw?.stopped?:state?.stopped
            val retired=raw?.retired?:state?.retired
            val active=pit==false&&stopped!=true&&retired!=true&&
                t.states[id]?.at(utc)!=LapState.PIT&&
                raw?.pitChangedUtc?.let{utc-it in 0..2500L}!=true&&
                h?.let{recentlyInPit(it,idx,utc)}!=true&&
                restrictions.none{it.driver==null||it.driver==id}
            Row(Car(id,point.first,point.second,LapState.UNKNOWN),rank,lap,gap,
                if (raw?.rank != null) raw.rankUtc ?: raw.utc else at ?: 0L,active,gapUtc)
        }
        val projector=projection
        val nativeProjected=projector?.project(rows.map{it.car})==true
        val cars=rows.mapIndexedNotNull{i,row->
            val car=row.car
            val progress=if(nativeProjected)requireNotNull(projector).fractions[i]else t.geometry.progress(car.x,car.y)
            if(!progress.isFinite())return@mapIndexedNotNull null
            val centre=if(nativeProjected)projector?.pointAt(progress)?:t.geometry.pointAt(progress) else t.geometry.pointAt(progress)
            val dx=car.x-centre[0];val dy=car.y-centre[1]
            if(!dx.isFinite()||!dy.isFinite()||dx*dx+dy*dy>400f*400f)return@mapIndexedNotNull null
            val d=distance.at(car.number,utc,row.lap,progress.toDouble())?:return@mapIndexedNotNull null
            OvertakeCar(car.number,row.rank,d,row.gap,row.utc,row.active,row.gapUtc)
        }
        return OvertakeFrame(utc,cars,condition,hintWindow.at(t.overtakeHints, utc, 12_500L),subscriptionUtc)
    }
}


/** Published event lists are immutable. Preserve the provider order on unordered inputs. */
internal class OvertakeEventWindow<T>(private val utc: (T) -> Long) {
    private var owner: List<T>? = null
    private var ordered = false
    private var first = -1
    private var end = -1
    private var cached = emptyList<T>()

    fun at(events: List<T>, now: Long, radius: Long): List<T> {
        require(radius >= 0)
        if (owner !== events) {
            owner = events
            ordered = (1 until events.size).all { utc(events[it - 1]) <= utc(events[it]) }
            first = -1
            end = -1
            cached = emptyList()
        }
        val low = if (now < Long.MIN_VALUE + radius) Long.MIN_VALUE else now - radius
        val high = if (now > Long.MAX_VALUE - radius) Long.MAX_VALUE else now + radius
        if (!ordered) return events.filter { utc(it) in low..high }
        val begin = bound(events, low, false)
        val limit = bound(events, high, true)
        if (begin != first || limit != end) {
            first = begin
            end = limit
            cached = if (begin == limit) emptyList() else events.subList(begin, limit)
        }
        return cached
    }

    private fun bound(events: List<T>, time: Long, inclusive: Boolean): Int {
        var lo = 0
        var hi = events.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val stamp = utc(events[mid])
            if (stamp < time || inclusive && stamp == time) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
