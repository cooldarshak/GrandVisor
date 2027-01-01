package app.grandvisor.tiled

/**
 * Picks time-aligned VOD segments without jumping to the end of a finite DASH presentation.
 * After the first segment, only the next segment after [previousStartUs] is eligible. The
 * caller's maximum lead bounds prefetch. Startup always selects a segment at/before the clock.
 */
internal object ArchiveDashSegmentSelector {
    data class Candidate(val number: Long, val absoluteStartUs: Long)

    /** Immutable playlist starts; offset stays separate and does not rebuild
     * the source array on a growing-clock update. Only winning candidates
     * are allocated on an ordered timeline. */
    internal class IndexedWindow(private val starts: LongArray, private val offset: Long = 0L) {
        val size get()=starts.size
        fun start(index:Int)=Math.addExact(starts[index],offset)
        fun candidate(index:Int)=Candidate(index.toLong(),start(index))
        private val classification:Int by lazy(LazyThreadSafetyMode.NONE) {
            // One scan validates every adjusted start, even for an unordered
            // playlist. An overflow is not a valid unordered fallback.
            var sorted=true
            var previous=0L
            for(i in starts.indices){
                val next=try{start(i)}catch(_:ArithmeticException){return@lazy -1}
                if(i>0&&next<previous)sorted=false
                previous=next
            }
            if(sorted)1 else 0
        }
        val valid get()=classification>=0
        val ordered get()=classification==1
        fun lastAtOrBefore(value:Long):Int {
            if(!ordered) return (size-1 downTo 0).firstOrNull { start(it)<=value } ?: -1
            return upperBound(value)-1
        }
        private fun lowerBound(value:Long):Int {
            var lo=0;var hi=size
            while(lo<hi){val mid=(lo+hi) ushr 1;if(start(mid)<value)lo=mid+1 else hi=mid}
            return lo
        }
        private fun upperBound(value:Long):Int {
            var lo=0;var hi=size
            while(lo<hi){val mid=(lo+hi) ushr 1;if(start(mid)<=value)lo=mid+1 else hi=mid}
            return lo
        }
        fun firstAfter(value:Long)=upperBound(value)
        fun firstAt(value:Long)=lowerBound(value)
        fun nearest(value:Long):Int {
            val right=lowerBound(value)
            if(right==0)return 0
            if(right==size)return lowerBound(start(size-1))
            val left=lowerBound(start(right-1))
            // Earlier source index wins exactly equal distances.
            return if(distance(start(left),value)<=distance(start(right),value))left else right
        }
        fun asCandidates()=List(size,::candidate)
    }

    private fun distance(a:Long,b:Long):ULong =
        if(a>=b)a.toULong()-b.toULong()else b.toULong()-a.toULong()

    private fun latest(target:Long,lead:Long,previous:Long?):Long? =
        if(previous==null)target else try{Math.addExact(target,lead)}catch(_:ArithmeticException){null}

    fun selectIndexed(
        windows:List<IndexedWindow>, targetTimeUs:Long, previousStartUs:Long?,
        toleranceUs:Long,maximumLeadUs:Long=750_000L, allowSingle: Boolean = false
    ):List<Candidate>? {
        if(windows.size < (if (allowSingle) 1 else 2) || windows.any{it.size==0})return null
        require(toleranceUs>=0&&maximumLeadUs>=0)
        if(windows.any{!it.valid})return null
        if(windows.any{!it.ordered})return selectAligned(windows.map{it.asCandidates()},
            targetTimeUs,previousStartUs,toleranceUs,maximumLeadUs,allowSingle)
        val master=windows.first()
        val latest=latest(targetTimeUs,maximumLeadUs,previousStartUs)?:return null
        var index=if(previousStartUs==null)master.lastAtOrBefore(latest) else master.firstAfter(previousStartUs)
        while(index in 0 until master.size){
            val start=master.start(index)
            if(start>latest)return null
            // Duplicate master start: original stable sort/min selects the
            // first original index. Don't try identical timestamps twice.
            index=master.firstAt(start)
            val matches=ArrayList<Candidate>(windows.size)
            matches.add(master.candidate(index))
            for(i in 1 until windows.size){
                val peer=windows[i];val nearest=peer.nearest(start)
                if(distance(peer.start(nearest),start)>toleranceUs.toULong())break
                matches.add(peer.candidate(nearest))
            }
            if(matches.size==windows.size)return matches
            if(previousStartUs!=null)return null
            index--
        }
        return null
    }

    fun selectAligned(
        candidateWindows: List<List<Candidate>>,
        targetTimeUs: Long,
        previousStartUs: Long?,
        toleranceUs: Long,
        maximumLeadUs: Long = 750_000L,
        allowSingle: Boolean = false,
    ): List<Candidate>? {
        if (candidateWindows.size < (if (allowSingle) 1 else 2) || candidateWindows.any { it.isEmpty() }) return null
        require(toleranceUs >= 0L && maximumLeadUs >= 0L)

        val latestAllowedStartUs = latest(targetTimeUs,maximumLeadUs,previousStartUs) ?: return null
        val masterCandidates = candidateWindows.first().asSequence()
            .filter { it.absoluteStartUs <= latestAllowedStartUs }
            .filter { previousStartUs == null || it.absoluteStartUs > previousStartUs }

        // Steady-state capture only needs the next chronological master fragment.
        // Do not allocate and sort the entire archive candidate list every time
        // one six-second CMAF segment is requested, especially at 8 feeds/1.5x.
        // Startup/seek still orders earlier fallback windows by clock proximity.
        val eligible = if (previousStartUs == null) {
            masterCandidates.sortedBy { distance(it.absoluteStartUs,targetTimeUs) }
        } else {
            listOfNotNull(masterCandidates.minByOrNull { it.absoluteStartUs }).asSequence()
        }
        // Continuing across an unmatched fragment would skip HEVC references.
        for (master in eligible) {
            val matches = candidateWindows.drop(1).map { window ->
                window.minByOrNull { distance(it.absoluteStartUs,master.absoluteStartUs) }
            }
            if (matches.all {
                    it != null && distance(it.absoluteStartUs,master.absoluteStartUs) <= toleranceUs.toULong()
                }) {
                return listOf(master) + matches.filterNotNull()
            }
        }
        return null
    }
}
