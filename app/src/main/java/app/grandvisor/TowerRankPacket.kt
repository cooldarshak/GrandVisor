package app.grandvisor

/** Owned by one sampler. A rejected retained attempt may give the same
 * immutable rank inputs to the existing batch owner. Acceptance is terminal. */
internal class TowerRankPacket(capacity:Int) {
    private val positions=IntArray(capacity)
    private var count=-1
    private var accepted=false

    fun begin() {
        count=-1
        accepted=false
    }

    inline fun prepare(size:Int,rank:(Int)->Int):IntArray {
        check(!accepted) { "Tower frame already ranked" }
        if (count>=0) {
            check(count==size)
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_RANK_PACKET_REUSE)
            return positions
        }
        require(size in 0..positions.size)
        for (i in 0 until size) positions[i]=rank(i)
        count=size
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_RANK_PACK)
        return positions
    }

    fun accept() {
        check(count>=0 && !accepted)
        accepted=true
    }

    fun beforeReference() {
        check(!accepted) { "Reference sort after native tower acceptance" }
        accepted=true
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.TOWER_REFERENCE_SORT)
    }
}
