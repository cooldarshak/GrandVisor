package app.grandvisor

import org.json.JSONObject

/** Small, independently timestamped timing fields. This is not a second feed,
 * a second full timing parser, or a new subscription. Mutated only by the
 * existing live feed lock; immutable bounded windows cross publication. */
internal data class OvertakeLiveRow(
    val utc:Long,val rank:Int?=null,val lap:Int?=null,val gap:Int?=null,
    val gapUtc:Long?=null,val inPit:Boolean?=null,val stopped:Boolean?=null,
    val retired:Boolean?=null,val pitChangedUtc:Long?=null,val primaryUtc:Long?=null,
    val gapKnown:Boolean=false,val subscriptionUtc:Long?=null,
    val primaryLapUtc:Long?=null,val primaryPitUtc:Long?=null,
    val primaryStoppedUtc:Long?=null,val primaryRetiredUtc:Long?=null,
    val primaryRankUtc:Long?=null,val primaryGapUtc:Long?=null,
    val rankUtc:Long?=null,val lapUtc:Long?=null,val pitUtc:Long?=null,
    val stoppedUtc:Long?=null,val retiredUtc:Long?=null,
)
internal class OvertakeLiveHistory {
    private val rows=HashMap<String,ArrayDeque<OvertakeLiveRow>>()
    private val driverId=Regex("[0-9]{1,3}")
    private var latest=Long.MIN_VALUE
    var thresholdMs = 200
    var incidentRevision=0L
        private set
    private var cached:Map<String,List<OvertakeLiveRow>>?=null
    private val publishedRows=HashMap<String,List<OvertakeLiveRow>>()
    private val dirty=HashSet<String>()
    fun clear(){rows.clear();publishedRows.clear();dirty.clear();latest=Long.MIN_VALUE;cached=null}
    /** Wake on a classification or gap threshold crossing, never on opening. */
    fun accept(data:JSONObject,utc:Long,opening:Boolean,primary:Boolean):Boolean{
        if(utc<=0)return false
        if(latest!=Long.MIN_VALUE&&utc<latest-WINDOW_MS)return false
        latest=maxOf(latest,utc)
        val lines=data.optJSONObject("Lines")?:return false
        var classificationChanged=false
        val ids=lines.keys()
        while(ids.hasNext()){
            val id=ids.next();if(!driverId.matches(id))continue
            val d=lines.optJSONObject(id)?:continue
            val existing=rows[id]
            if(existing==null&&rows.size>=32)continue
            val old=existing?.lastOrNull()
            if(old!=null&&utc<old.utc)continue
            val rank=d.optString("Position").toIntOrNull()?.takeIf{it in 1..32 && (primary||old?.primaryRankUtc!=utc)}
            val rawLap=d.optString("NumberOfLaps").toIntOrNull()?.takeIf{it in 0..200}?.plus(1)
            val staleLap=rawLap!=null&&old?.lap?.let{rawLap<it}==true
            // A delayed lap cannot veto an independent pit, interval or
            // classification update in the same packet.
            val lap=rawLap.takeIf{!staleLap && (primary||old?.primaryLapUtc!=utc)}
            val interval=d.optJSONObject("IntervalToPositionAhead")
            val gapPresent=(interval?.has("Value")==true || d.has("TimeDiffToPositionAhead")) &&
                (primary || old?.primaryGapUtc != utc)
            val rawGap=if(d.has("TimeDiffToPositionAhead"))d.optString("TimeDiffToPositionAhead")else interval?.optString("Value")
            val pitPresent=(d.has("InPit")||d.has("PitOut"))&&(primary||old?.primaryPitUtc!=utc)
            val stoppedPresent=d.has("Stopped")&&(primary||old?.primaryStoppedUtc!=utc)
            val retiredPresent=d.has("Retired")&&(primary||old?.primaryRetiredUtc!=utc)
            if(!opening&&rank==null&&lap==null&&!gapPresent&&!pitPresent&&!stoppedPresent&&!retiredPresent)continue
            val pit=if(pitPresent&&d.optBoolean("PitOut"))false else if(pitPresent&&d.has("InPit"))d.optBoolean("InPit")else old?.inPit
            val crossing=lap!=null&&old?.lap?.let{lap>it}==true
            val moving=(crossing||pitPresent&&d.optBoolean("PitOut"))&&(primary||old?.primaryStoppedUtc!=utc)
            val stopped=if(stoppedPresent)d.optBoolean("Stopped")else if(moving)false else old?.stopped
            val row=OvertakeLiveRow(utc,rank?:old?.rank,lap?:old?.lap,
                if(gapPresent)OvertakeGap.feed(rawGap)else old?.gap,
                if(opening)null else if(gapPresent)utc else old?.gapUtc,
                pit,stopped,
                if(retiredPresent)d.optBoolean("Retired")else old?.retired,
                if(pitPresent&&old?.inPit!=pit)utc else old?.pitChangedUtc,
                if(primary)utc else old?.primaryUtc,gapPresent||old?.gapKnown==true,
                if(opening)utc else old?.subscriptionUtc,
                if(primary&&lap!=null)utc else old?.primaryLapUtc,
                if(primary&&pitPresent)utc else old?.primaryPitUtc,
                if(primary&&stoppedPresent)utc else old?.primaryStoppedUtc,
                if(primary&&retiredPresent)utc else old?.primaryRetiredUtc,
                if(primary&&rank!=null)utc else old?.primaryRankUtc,
                if(primary&&gapPresent)utc else old?.primaryGapUtc,
                if(rank!=null)utc else old?.rankUtc,
                if(lap!=null)utc else old?.lapUtc,
                if(pitPresent)utc else old?.pitUtc,
                if(stoppedPresent||moving)utc else old?.stoppedUtc,
                if(retiredPresent)utc else old?.retiredUtc)
            val list=existing?:ArrayDeque<OvertakeLiveRow>().also{rows[id]=it}
            if(list.lastOrNull()?.utc==utc)list.removeLast()
            list.addLast(row)
            while(list.size>MAX_ROWS||list.size>1&&list.first().utc<latest-WINDOW_MS)list.removeFirst()
            if(!opening&&old?.rank!=null&&row.rank!=old.rank)classificationChanged=true
            if (!opening && gapPresent) {
                val wasClose = old?.gapUtc?.let { utc-it in 0..2500L && old.gap?.let { gap -> gap in 0..thresholdMs } == true } == true
                val close = row.gap?.let { it in 0..thresholdMs } == true
                if (wasClose != close) classificationChanged = true
            }
            if (!opening && ((row.inPit == true) != (old?.inPit == true) ||
                    (row.stopped == true) != (old?.stopped == true) ||
                    (row.retired == true) != (old?.retired == true))) incidentRevision++
            dirty.add(id)
            cached=null
        }
        return classificationChanged
    }
    fun snapshot():Map<String,List<OvertakeLiveRow>> {
        cached?.let{return it}
        for(id in dirty)rows[id]?.let{publishedRows[id]=it.toList()}
        dirty.clear()
        return HashMap(publishedRows).also{cached=it}
    }
    companion object {
        const val WINDOW_MS=180_000L
        const val MAX_ROWS=768
        fun at(rows:List<OvertakeLiveRow>?,utc:Long):OvertakeLiveRow?{
            if(rows.isNullOrEmpty())return null
            var lo=0;var hi=rows.size
            while(lo<hi){val mid=(lo+hi) ushr 1;if(rows[mid].utc<=utc)lo=mid+1 else hi=mid}
            return rows.getOrNull(lo-1)?.takeIf{utc-it.utc in 0..5000}
        }
    }
}
