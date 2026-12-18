package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanA2QualificationTest {
    private val identity=PlanA2Qualification.Identity("a".repeat(40),"b".repeat(64))
    private val scope=PlanA2Qualification.Scope("device-run","c".repeat(64),"network",1,60_000,500)

    private fun receipts(seed:Long=5)=PlanA2Qualification.schedule(seed,4).map{
        val comparison=it.arm==PlanA2Qualification.Arm.COMPARISON
        PlanA2Qualification.Receipt(it,identity,scope,PlanA2Qualification.Outcome.OBSERVED,
            comparison,"STANDARD",true,false,false,60_000L,
            if(comparison)110L else 100L,if(comparison)105L else 100L)
    }

    @Test fun balancedOrderAndCompleteAaNoise() {
        val schedule=PlanA2Qualification.schedule(5,4)
        assertEquals(schedule,PlanA2Qualification.schedule(5,4))
        assertEquals(2,schedule.filterIndexed { i,_->i%2==0 }.count{it.arm==PlanA2Qualification.Arm.REFERENCE})
        assertEquals(8,schedule.distinct().size)
        val result=PlanA2Qualification.compare(PlanA2Qualification.Mode.OBSERVER_AA,5,4,identity,identity,receipts(),60_000)
        assertEquals(1L,result.observerNoiseCpuBasisPoints!!)
        assertEquals(5L,result.observerNoisePictureMs!!)
    }

    @Test fun unequalMeasuredWindowsUseCpuRateNotRawDelta() {
        val rows=receipts().map {
            if(it.cell.arm==PlanA2Qualification.Arm.COMPARISON)
                it.copy(durationMs=120_000L,cpuMs=200L)
            else it
        }
        val result=PlanA2Qualification.compare(PlanA2Qualification.Mode.OBSERVER_AA,5,4,identity,identity,rows,60_000)
        assertEquals(0L,result.observerNoiseCpuBasisPoints!!)
        assertEquals(15_000L,PlanA2Qualification.cpuBasisPoints(90_000,60_000))
        assertNull(PlanA2Qualification.cpuBasisPoints(1,0))
    }

    @Test fun failedMissingUnmatchedAndUnknownRemainUnqualified() {
        val rows=receipts()
        fun compare(value:List<PlanA2Qualification.Receipt>)=PlanA2Qualification.compare(
            PlanA2Qualification.Mode.OBSERVER_AA,5,4,identity,identity,value,60_000)
        assertNull(compare(rows.drop(1)).observerNoiseCpuBasisPoints)
        assertNull(compare(rows+rows[0]).observerNoiseCpuBasisPoints)
        assertNull(compare(rows.reversed()).observerNoiseCpuBasisPoints)
        val failure=rows.toMutableList().apply{this[0]=this[0].copy(outcome=PlanA2Qualification.Outcome.FAILED)}
        assertTrue(compare(failure).pairs.any{it.status=="FAILED_OR_UNAVAILABLE"})
        val notVisible=rows.toMutableList().apply{this[0]=this[0].copy(visiblePictureWitness=false)}
        assertTrue(compare(notVisible).pairs.any{it.status=="PICTURE_UNKNOWN"})
        val changed=rows.toMutableList().apply{this[0]=this[0].copy(networkChanged=true)}
        assertTrue(compare(changed).pairs.any{it.status=="UNMATCHED_SCOPE"})
    }
}
