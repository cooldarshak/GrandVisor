package app.grandvisor

import kotlin.math.abs
import kotlin.math.max

internal data class OvertakeOptions(
    val predictor: Boolean = true, val confirmed: Boolean = true, val thresholdMs: Int = 200,
    val sc: Boolean = true, val vsc: Boolean = true, val favouriteOnly: Boolean = false,
    val favourites: Set<String> = emptySet(), val sound: Boolean = false,
    val size: Int = 100, val opacity: Int = 90,
    val durationMs: Int = OvertakeDuration.DEFAULT,
) {
    val enabled get() = predictor || confirmed
    fun permits(a: String, b: String) = !favouriteOnly || a in favourites || b in favourites

    fun detectionOptions() = OvertakeOptions(predictor, confirmed, thresholdMs, sc, vsc,
        favouriteOnly, if (favouriteOnly) favourites else emptySet())
}
internal object OvertakeDuration {
    const val DEFAULT=1000
    const val ENTER=120
    const val EXIT=180
    const val MIN=1000
    const val MAX=3000
    const val STEP=100
    val choices=(MIN..MAX step STEP).toList()
    fun valid(ms:Int)=ms in MIN..MAX && ms%STEP==0
    fun normalize(ms:Int)=if(valid(ms))ms else DEFAULT
    fun label(ms:Int):String {
        val value=normalize(ms)
        val fraction=(value%1000)/100
        return (value/1000).toString()+(if(fraction==0)"" else "."+fraction)+" sec"
    }
    fun fromSlider(value:Float):Int=if(value.isFinite()) (kotlin.math.round(value).toInt().coerceIn(MIN/STEP,MAX/STEP))*STEP else DEFAULT
    fun hold(ms:Int)=normalize(ms)-ENTER-EXIT
}
internal object OvertakeGap {
    private val setting = Regex("[0-9]+(?:[.,][0-9]{1,3})?")
    private val feed = Regex("\\+?[0-9]+(?:\\.[0-9]{1,3})?")
    private fun parse(s: String): Int? {
        val pieces = s.removePrefix("+").replace(',', '.').split('.')
        val whole = pieces[0].toIntOrNull()?.takeIf { it in 0..1000 } ?: return null
        return whole * 1000 + (pieces.getOrNull(1)?.padEnd(3, '0')?.toIntOrNull() ?: 0)
    }
    fun setting(s: String): Int? = s.trim().takeIf(setting::matches)?.let(::parse)?.takeIf { it in 1..5000 }
    fun feed(s: String?): Int? = s?.trim()?.takeIf(feed::matches)?.let(::parse)
    fun format(ms: Int) = (ms / 1000).toString() + "." + (ms % 1000).toString().padStart(3, '0')
}
internal enum class OvertakeCondition { CLEAR, SC, VSC, RED }
internal enum class OvertakeKind { PREDICTION, CONFIRMED }
internal data class OvertakeHint(val driver: String, val utc: Long, val count: Int)
internal data class OvertakeCar(val id: String, val rank: Int, val distance: Double,
    val gap: Int?, val timingUtc: Long, val active: Boolean,
    val gapUtc: Long? = timingUtc)
internal data class OvertakeFrame(val utc: Long, val cars: List<OvertakeCar>, val condition: OvertakeCondition,
    val hints: List<OvertakeHint> = emptyList(), val subscriptionUtc: Long? = null)
internal data class OvertakeEvent(val kind: OvertakeKind, val driver: String, val opponent: String,
    val utc: Long, val gap: Int? = null, val fromRank: Int? = null, val toRank: Int? = null,
    val condition: OvertakeCondition = OvertakeCondition.CLEAR, val provider: Boolean = false,
    val physicalUtc:Long?=null)

/** Fail closed if rank, lap-distance, or fresh physical evidence is missing.
 * A provider count is not proof of the identity of a passed car. */
internal class OvertakeEngine(private val options: OvertakeOptions) {
    private data class Battle(var latched: Boolean, var apart: Long? = null)
    private data class Evidence(var sign: Int = 0, var physical: Long? = null,
        var rank: Long? = null, var from: Int? = null, var to: Int? = null,
        var lastA: OvertakeCar? = null, var lastB: OvertakeCar? = null, var seen: Long = 0L,
        var classifiedBehind: Boolean? = null, var behindRank: Int? = null)
    private val reconciliationMs=10_000L
    var physicalReversals=0;private set
    var rankReversals=0;private set
    var evidenceExpired=0;private set
    var evidenceBlocked=0;private set
    var pairChecks=0L;private set
    private val battles = HashMap<Pair<String,String>,Battle>()
    private val evidence = HashMap<Pair<String,String>,Evidence>()
    private var previous: OvertakeFrame? = null
    private var subscriptionUtc: Long? = null
    var predictions = 0; private set
    var confirmations = 0; private set
    var providerMatches = 0; private set
    var suppressed = 0; private set
    fun reset() { previous = null; subscriptionUtc = null; battles.clear(); evidence.clear() }
    fun allowed(c: OvertakeCondition) = when(c) {
        OvertakeCondition.RED -> false
        OvertakeCondition.SC -> options.sc
        OvertakeCondition.VSC -> options.vsc
        else -> true
    }
    private fun valid(c: OvertakeCar,t: Long) = c.active && c.rank > 0 && c.distance.isFinite() &&
        t - c.timingUtc in 0..5000L
    private fun near(a: OvertakeCar,b: OvertakeCar) = abs(a.distance-b.distance) <= .045
    private fun sign(d: Double) = when { d > .00035 -> 1; d < -.00035 -> -1; else -> 0 }
    fun advance(frame: OvertakeFrame): List<OvertakeEvent> {
        if (!options.enabled || !allowed(frame.condition)) { reset(); return emptyList() }
        val baseline=frame.subscriptionUtc
        if(baseline!=null&&(subscriptionUtc==null||baseline>requireNotNull(subscriptionUtc))){
            reset();subscriptionUtc=baseline
        }
        if (previous?.utc == frame.utc) return emptyList()
        if (previous?.let { frame.utc < it.utc || frame.utc-it.utc > 1500 } == true) {
            val retainedSubscription=subscriptionUtc
            reset();subscriptionUtc=retainedSubscription
        }
        val before = previous
        if(baseline!=null)subscriptionUtc=maxOf(subscriptionUtc?:baseline,baseline)
        previous = frame
        val old = if (options.predictor) before?.cars?.associateBy { it.id }.orEmpty() else emptyMap()
        val ranked = if (options.predictor) {
            // A rank slot becomes ambiguous on the second occurrence and stays
            // ambiguous. No per-rank lists or intermediate filtered car list.
            val slots = HashMap<Int, OvertakeCar?>()
            for (car in frame.cars) if (valid(car,frame.utc)) {
                if (slots.containsKey(car.rank)) slots[car.rank] = null else slots[car.rank] = car
            }
            slots.values.filterNotNull().sortedBy { it.rank }
        } else emptyList()
        val events = ArrayList<OvertakeEvent>()
        if (options.predictor) for (i in 1 until ranked.size) {
            val a=ranked[i]; val b=ranked[i-1]; val pair=a.id to b.id; val gap=a.gap
            val state=battles[pair]
            if (a.rank != b.rank+1 || gap == null || !options.permits(a.id,b.id)) {
                state?.apart = null
                suppressed++
                continue
            }
            val gapAt=a.gapUtc
            // Separation can exceed the spatial gate for an approach. Count
            // elapsed timing evidence, never repeated display of one sample.
            if (state?.latched == true) {
                if (gap > options.thresholdMs+max(50,options.thresholdMs/4) &&
                    gapAt != null && frame.utc-gapAt in 0..2500L) {
                    val since = state.apart ?: gapAt.also { state.apart = it }
                    if (gapAt-since >= 1000L) { state.latched=false; state.apart=null }
                } else state.apart=null
                continue
            }
            if (!near(a,b) || a.distance > b.distance+.001) { suppressed++; continue }
            val close=gap<=options.thresholdMs
            val fresh=before!=null&&gapAt!=null&&frame.utc-gapAt in 0..2500L&&
                gapAt> (old[a.id]?.gapUtc?:Long.MIN_VALUE)&&gapAt>before.utc-200L
            fun emit() {
                events += OvertakeEvent(OvertakeKind.PREDICTION,a.id,b.id,frame.utc,gap=gap,condition=frame.condition)
                predictions++
            }
            if (state == null) {
                battles[pair]=Battle(close&&(before==null||fresh||gapAt==null)); if(close && fresh) emit()
            }
            else if (close && fresh) { state.latched=true; emit() }
        }
        // A short missing/stale timing row must not re-arm a close battle.
        val knownRanks=ranked.associate{it.id to it.rank}
        battles.keys.removeAll{pair->
            val a=knownRanks[pair.first];val b=knownRanks[pair.second]
            if (a == null || b == null) battles[pair]?.apart = null
            a!=null&&b!=null&&a!=b+1
        }
        if (!options.confirmed) return events
        // Classification can remain unchanged for several seconds. The
        // sampler independently enforces fresh physical position brackets.
        val participants=frame.cars.filter{it.active&&it.rank>0&&it.distance.isFinite()&&frame.utc-it.timingUtc in 0..30_000L}
        val byId=participants.associateBy{it.id}
        val blocked=frame.cars.filter{!it.active}.mapTo(HashSet()){it.id}
        val confirmationRanks=participants.groupingBy{it.rank}.eachCount()
        val candidates=LinkedHashSet<Pair<String,String>>()
        val ordered=participants.sortedBy{it.distance}
        for(i in ordered.indices){
            val first=ordered[i]
            for(k in i+1 until ordered.size){
                val second=ordered[k]
                if(second.distance-first.distance>.045)break
                if(options.permits(first.id,second.id)){
                    candidates.add(first.id to second.id);candidates.add(second.id to first.id)
                }
            }
        }
        // Keep already observed close-pair reversals while classification
        // catches up, even after the two cars pull away. Do not bridge pits.
        evidence.entries.removeAll{(pair,ev)->
            val invalid=pair.first in blocked||pair.second in blocked
            val stale=frame.utc-ev.seen>700L
            if(invalid)evidenceBlocked++ else if(stale)evidenceExpired++
            invalid||stale
        }
        evidence.forEach{(pair,ev)->if(ev.physical!=null||ev.rank!=null)candidates.add(pair)}
        for(pair in candidates){
            val a=byId[pair.first]?:continue
            val b=byId[pair.second]?:continue
            if(abs(a.distance-b.distance)>.15){evidence.remove(pair);evidenceBlocked++;continue}
            pairChecks++
            val direction=sign(a.distance-b.distance)
            val rankValid=confirmationRanks[a.rank]==1 && confirmationRanks[b.rank]==1
            fun seed()=Evidence(sign=direction,lastA=a,lastB=b,seen=frame.utc,
                classifiedBehind=if(rankValid) a.rank>b.rank else null,
                behindRank=a.rank.takeIf{rankValid&&a.rank>b.rank})
            val ev=evidence[pair]
            val pa=ev?.lastA;val pb=ev?.lastB
            if(ev==null||pa==null||pb==null||frame.utc-ev.seen>1500||
                abs(a.distance-pa.distance)>.06||abs(b.distance-pb.distance)>.06){
                evidence[pair]=seed();continue
            }
            ev.lastA=a;ev.lastB=b;ev.seen=frame.utc
            // Rank and position may arrive in either order or at separate ticks.
            // Preserve the last unambiguous order across duplicate rank deltas.
            if(ev.physical?.let{frame.utc-it>reconciliationMs}==true){ev.physical=null;evidenceExpired++}
            if(ev.rank?.let{frame.utc-it>reconciliationMs}==true){ev.rank=null;evidenceExpired++}
            if(direction>0 && ev.sign<0 && near(a,b) && (ev.classifiedBehind==true||ev.rank!=null)){ev.physical=frame.utc;physicalReversals++}
            if(direction<0)ev.physical=null
            if(direction!=0)ev.sign=direction
            if(rankValid){
                val behind=a.rank>b.rank
                if(ev.classifiedBehind==true&&!behind){
                    val prior=ev.behindRank
                    if(prior!=null&&a.rank<prior){ev.rank=frame.utc;ev.from=prior;ev.to=a.rank;rankReversals++}
                }
                if(behind){
                    if(ev.classifiedBehind==false){ev.rank=null;ev.physical=null}
                    ev.behindRank=a.rank
                }
                ev.classifiedBehind=behind
            }
            val physical=ev.physical?:continue;val rank=ev.rank?:continue
            if(!rankValid||abs(physical-rank)>reconciliationMs||direction<=0||a.rank>=b.rank)continue
            val provider=frame.hints.any{it.driver==a.id&&abs(it.utc-physical)<=2500}
            events+=OvertakeEvent(OvertakeKind.CONFIRMED,a.id,b.id,frame.utc,fromRank=ev.from,toRank=ev.to,
                condition=frame.condition,provider=provider,physicalUtc=physical)
            confirmations++;if(provider)providerMatches++
            // Both reversals must recur before a legitimate re-pass; duplicate
            // samples or repeated provider counts cannot emit another event.
            ev.physical=null;ev.rank=null
        }
        // Expired/blocked evidence was already removed before candidate
        // evaluation; no second map traversal on every 100 ms sample.
        if(events.none{it.kind==OvertakeKind.CONFIRMED}) return events
        val passed=events.filter{it.kind==OvertakeKind.CONFIRMED}.map{it.driver to it.opponent}.toSet()
        return events.filterNot{it.kind==OvertakeKind.PREDICTION && (it.driver to it.opponent) in passed}
            .sortedByDescending{it.kind==OvertakeKind.CONFIRMED}
    }
}

internal class OvertakeQueue(private val capacity: Int, private val thresholdMs: Int = 200) {
    data class Visible(val id: Long,val event: OvertakeEvent,val since: Long,val durationMs:Int=OvertakeDuration.DEFAULT)
    private val pending=ArrayList<OvertakeEvent>()
    private val active=ArrayList<Visible>()
    private var serial=0L
    var expired=0;private set
    var overflow=0;private set
    fun reset(){pending.clear();active.clear()}
    fun offer(events:List<OvertakeEvent>){
        for(e in events){
            if(active.any{it.event==e}||e in pending)continue
            if(e.kind==OvertakeKind.CONFIRMED)pending.removeAll{
                it.kind==OvertakeKind.PREDICTION&&it.driver==e.driver&&it.opponent==e.opponent}
            pending+=e
        }
        pending.sortWith(compareByDescending<OvertakeEvent>{it.kind==OvertakeKind.CONFIRMED}.thenBy{it.utc})
        while(pending.size>16){pending.removeAt(pending.lastIndex);overflow++}
    }
    fun withdrawPredictions(eligible:List<OvertakeEvent>){
        val count=pending.size
        pending.removeAll{it.kind==OvertakeKind.PREDICTION&&it !in eligible}
        expired+=count-pending.size
    }
    fun advance(media:Long,now:Long,frame:OvertakeFrame?=null,durationMs:Int=OvertakeDuration.DEFAULT):List<Visible>{
        active.removeAll{now-it.since>=it.durationMs}
        val n=pending.size
        pending.removeAll{e->
            media-e.utc !in 0..2000 || (e.kind==OvertakeKind.PREDICTION && frame!=null &&
                !overtakeStillBattling(e,frame,thresholdMs))
        }
        expired+=n-pending.size
        val limit=capacity.coerceIn(1,3)
        // Confirmed passes replace the prediction for the same pair.
        // Under saturation replace predictions, never another confirmed pass.
        while(pending.firstOrNull()?.kind==OvertakeKind.CONFIRMED){
            val e=pending.first()
            val matching=active.indexOfFirst{it.event.kind==OvertakeKind.PREDICTION&&it.event.driver==e.driver&&it.event.opponent==e.opponent}
            val replace=if(matching>=0)matching else if(active.size>=limit)active.indexOfFirst{it.event.kind==OvertakeKind.PREDICTION}else -1
            if(replace>=0){
                pending.removeAt(0);active[replace]=Visible(++serial,e,now,OvertakeDuration.normalize(durationMs))
            }else if(active.size<limit){
                pending.removeAt(0);active+=Visible(++serial,e,now,OvertakeDuration.normalize(durationMs))
            }else break
        }
        while(active.size<limit&&pending.isNotEmpty())
            active+=Visible(++serial,pending.removeAt(0),now,OvertakeDuration.normalize(durationMs))
        return active.toList()
    }
}

internal fun overtakeStillBattling(e:OvertakeEvent,frame:OvertakeFrame,thresholdMs:Int):Boolean{
    val a=frame.cars.firstOrNull{it.id==e.driver&&it.active}?:return false
    val b=frame.cars.firstOrNull{it.id==e.opponent&&it.active}?:return false
    return a.rank==b.rank+1&&a.gapUtc?.let{frame.utc-it in 0..2500L}==true&&a.gap?.let{it<=thresholdMs}==true&&
        abs(a.distance-b.distance)<=.045&&a.distance<=b.distance+.001
}
