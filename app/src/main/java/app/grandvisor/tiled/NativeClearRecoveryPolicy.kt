package app.grandvisor.tiled

/** Called exclusively by the archive producer. Two consecutive distinct
 * rejected media groups stop native retries. Previously rejected groups are
 * not retried within the same generation. Never bypass exact validation. */
internal class NativeClearRecoveryPolicy {
    private var generation=Long.MIN_VALUE
    private val rejected=LinkedHashSet<Long>()
    private var consecutive=0
    private fun enter(epoch:Long) {
        if(epoch!=generation){generation=epoch;rejected.clear();consecutive=0}
    }
    fun skip(epoch:Long,sequence:Long):Boolean {
        enter(epoch)
        return sequence in rejected
    }
    fun reject(epoch:Long,sequence:Long):Boolean {
        enter(epoch)
        if(sequence in rejected)return consecutive<2
        if(rejected.size>=16)return false
        rejected.add(sequence)
        consecutive++
        return consecutive<2
    }
    fun accepted(epoch:Long,sequence:Long){
        enter(epoch)
        if(sequence !in rejected)consecutive=0
    }
}
