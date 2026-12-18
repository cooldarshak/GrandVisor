package app.grandvisor.cast

/** Exact replay clock coverage, independent of wall time and live-edge mapping. */
internal object PreparedCastClock{
    fun covers(startUs:Long,endUs:Long,positionMs:Long,durationMs:Long):Boolean{
        if(startUs<0L||endUs<=startUs||positionMs<0L||positionMs>Long.MAX_VALUE/1000L)return false
        if(durationMs>0L&&positionMs>=durationMs)return false
        val target=positionMs*1000L
        return target>=startUs&&target<endUs
    }
}
