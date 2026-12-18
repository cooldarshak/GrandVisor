package app.grandvisor

/** One immutable previous geometry stream. Index and painter order are exact.
 * A smaller frame needs no upload for removed trailing instances. Viewport
 * and atlas revisions invalidate all entries, including unchanged transforms.
 * The caller commits only after successful GL submission. */
internal class OverlayGeometryDelta<T>{
    private var previous:List<T>?=null
    private var width=0
    private var height=0
    private var revision=0L
    fun changed(items:List<T>,w:Int,h:Int,rev:Long):IntRange?{
        val old=previous
        if(items.isEmpty())return null
        if(old==null||width!=w||height!=h||revision!=rev)return items.indices
        var first=-1
        var last=-1
        for(i in items.indices){
            if(i>=old.size||items[i]!=old[i]){
                if(first<0)first=i
                last=i
            }
        }
        return if(first<0)null else first..last
    }
    fun commit(items:List<T>,w:Int,h:Int,rev:Long){
        if (previous !== items) {
            OverlaySpriteTopology.retain(items)
            previous?.let { OverlaySpriteTopology.release(it) }
            previous = items
        }
        width=w;height=h;revision=rev
    }
    fun invalidate(){previous?.let { OverlaySpriteTopology.release(it) };previous=null}
}
