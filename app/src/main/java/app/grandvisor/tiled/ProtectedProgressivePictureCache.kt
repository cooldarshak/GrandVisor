package app.grandvisor.tiled

/**
 * Private, bounded staging of already validated picture plans. A prefix proof
 * is provisional: the complete-window proof must attest the same exact
 * match, offset map, geometry epoch and sample objects before ownership moves.
 * No source payload is copied or exposed by this cache.
 */
internal class ProtectedProgressivePictureCache<T:Any,V:AutoCloseable>(
    private val maxEntries:Int=32, private val maxBytes:Long=8L*1024*1024
):AutoCloseable {
    init { require(maxEntries>0&&maxBytes>0) }
    private data class Entry<T:Any,V:AutoCloseable>(
        val match:HevcPictureSequenceAligner.PictureMatch,
        val offsets:Map<String,HevcPictureSequenceAligner.ExactOffset>,
        val owners:List<T>,val epoch:Long,val bytes:Long,val value:V,val slices:Int,val direct:Boolean)
    data class Taken<V:AutoCloseable>(val value:V,val slices:Int)
    private val entries=linkedMapOf<Long,Entry<T,V>>()
    var matched=0
        private set
    private var used=0L
    private var closed=false
    val hasCapacity get()=!closed&&entries.size<maxEntries&&used<maxBytes
    fun contains(ordinal:Long)=entries.containsKey(ordinal)
    /** Caller retains the value on rejection; successful admission transfers it. */
    fun add(ordinal:Long,match:HevcPictureSequenceAligner.PictureMatch,
            proof:HevcPictureSequenceAligner.Result,owners:List<T>,epoch:Long,
            bytes:Long,value:V,slices:Int,direct:Boolean=true):Boolean{
        val master=proof.masterFeedId?:return false
        if(!hasCapacity||ordinal in entries||bytes !in 1..(maxBytes-used)||slices<=0||
            !proof.compatible||!HevcPictureSequenceAligner.isAuthentic(proof)||
            proof.reasons.isNotEmpty()||match !in proof.matches||
            owners.size!=match.sampleEvidenceByFeed.size||
            match.sampleEvidenceByFeed[master]?.sequenceSampleOrdinal!=ordinal)return false
        entries[ordinal]=Entry(match,proof.offsetsByFeed.toMap(),owners.toList(),epoch,bytes,value,slices,direct)
        used+=bytes
        return true
    }
    fun take(ordinal:Long,match:HevcPictureSequenceAligner.PictureMatch,
             proof:HevcPictureSequenceAligner.Result,owners:List<T>,epoch:Long,direct:Boolean=true):Taken<V>?{
        val entry=entries[ordinal]?:return null
        if(closed||!proof.compatible||!HevcPictureSequenceAligner.isAuthentic(proof)||
            proof.reasons.isNotEmpty()||match !in proof.matches)return null
        if(entry.epoch!=epoch||entry.direct!=direct||entry.match!=match||entry.offsets!=proof.offsetsByFeed||
            owners.size!=entry.owners.size||
            owners.indices.any{owners[it]!==entry.owners[it]})return null
        entries.remove(ordinal)
        used-=entry.bytes
        matched++
        return Taken(entry.value,entry.slices)
    }
    override fun close(){
        if(closed)return
        closed=true
        try{entries.values.forEach{it.value.close()}}
        finally{entries.clear();used=0L}
    }
}
