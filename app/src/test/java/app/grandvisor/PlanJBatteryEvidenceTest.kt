package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJBatteryEvidenceTest {
    private fun sample(ms: Long, energy: Long? = null, charge: Long? = null,
        current: Long? = -1_000_000, voltage: Int? = 4000, plugged: Int = 0,
        status: Int = 3, temp: Int = 300, thermal: Int = 0) =
        PlanJBatterySample(ms,energy,charge,current,voltageMV=voltage,plugged=plugged,
            status=status,temperatureTenthsC=temp,thermal=thermal)
    private fun evaluate(vararg samples: PlanJBatterySample) =
        PlanJBatteryEvidence.summarize(samples.toList(),true)

    @Test fun energyIsPreferredAndUnitsAreSeparate() {
        val r = evaluate(sample(0,100_000_000,100_000),
            sample(3600,96_000_000,99_000,temp=320,thermal=2))
        assertEquals("ENERGY_COUNTER",r.selectedSource)
        assertEquals(4.0,r.selectedMWh!!,1e-9)
        assertEquals(4000.0,r.averageMW!!,1e-6)
        assertEquals(1.0,r.chargeCounter.value!!,1e-9)
        assertEquals(4.0,r.voltageEstimate.value!!,1e-9)
        assertEquals(4.0,r.integratedCurrent.value!!,1e-9)
        assertEquals(32.0,r.maxTempC!!,1e-9)
        assertEquals(1,r.thermalTransitions)
    }

    @Test fun fallbackUsesQualifiedCounterThenSignedIntegration() {
        val charge = evaluate(sample(0,charge=100_000),sample(3600,charge=99_000))
        assertEquals("CHARGE_VOLTAGE_ESTIMATE",charge.selectedSource)
        val current = evaluate(sample(0),sample(3600))
        assertEquals("CURRENT_INTEGRATION_ESTIMATE",current.selectedSource)
        assertEquals(4.0,current.selectedMWh!!,1e-9)
        assertEquals(1_000_000.0,current.p95DischargeUA!!,1e-9)
    }

    @Test fun quantizedAndUnsupportedAreNotZeroDrain() {
        val r = evaluate(sample(0,100_000_000,100_000,current=null),
            sample(2000,100_000_000,100_000,current=null))
        assertNull(r.selectedMWh)
        assertEquals("UNCHANGED_OR_QUANTIZED",r.energyCounter.reason)
        assertNull(PlanJBatteryEvidence.energyProperty(Long.MIN_VALUE))
        assertNull(PlanJBatteryEvidence.intProperty(Int.MIN_VALUE))
    }

    @Test fun chargingTransitionAndLargeGapInvalidateWholeWindow() {
        val charging = evaluate(sample(0),sample(2000,plugged=1,status=2),sample(4000))
        assertNull(charging.selectedMWh)
        assertEquals(0L,charging.dischargeMs)
        val gap = evaluate(sample(0),sample(2000),sample(15000))
        assertNull(gap.selectedMWh)
        assertEquals(2000L,gap.integratedCurrent.validMs)
        assertFalse(gap.continuous)
    }

    @Test fun positiveCurrentNotInvertedAndMissingIntervalNotFilled() {
        val positive = evaluate(sample(0,current=1_000_000),sample(2000,current=1_000_000))
        assertNull(positive.selectedMWh)
        assertNull(positive.meanDischargeUA)
        val missing = evaluate(sample(0),sample(2000),sample(4000,current=null))
        assertNull(missing.selectedMWh)
        assertEquals("PARTIAL_COVERAGE",missing.integratedCurrent.reason)
    }

    @Test fun resetAndImplausibleDischargeAreRejected() {
        val increasing = evaluate(sample(0,100_000_000,current=null),sample(2000,101_000_000,current=null))
        assertEquals("COUNTER_INCREASE_OR_IMPLAUSIBLE_DELTA",increasing.energyCounter.reason)
        assertNull(increasing.selectedMWh)
        val reset = evaluate(sample(0,10_000_000_000,current=null),sample(2000,1,current=null))
        assertNull(reset.energyCounter.value)
        assertNull(reset.selectedMWh)
    }

    @Test fun actualIntervalTrapezoidAndLargeRawValues() {
        val a = sample(0,Long.MAX_VALUE-10_000_000,current=-1_000_000)
        val b = sample(1800,Long.MAX_VALUE-12_000_000,current=-2_000_000)
        val r = evaluate(a,b)
        assertEquals(3.0,r.integratedCurrent.value!!,1e-9)
        assertEquals(2.0,r.energyCounter.value!!,.002)
    }

    @Test fun thousandfoldGaugeMismatchWithholdsSelectedEnergy() {
        val r=evaluate(sample(0,charge=100_000,current=-1000),
            sample(3600,charge=99_000,current=-1000))
        assertEquals("UNIT_OR_GAUGE_DISAGREEMENT",r.gaugeAgreement)
        assertEquals(1000.0,r.gaugeMaxRatio!!,1e-8)
        assertNull(r.selectedMWh)
        assertNull(r.averageMW)
        assertEquals("UNAVAILABLE",r.selectedSource)
        assertEquals(4.0,r.voltageEstimate.value!!,1e-8)
        assertEquals(0.004,r.integratedCurrent.value!!,1e-8)
    }

    @Test fun unsealedOrTruncatedWindowCannotWin() {
        val samples = listOf(sample(0),sample(2000))
        assertNull(PlanJBatteryEvidence.summarize(samples,false).selectedMWh)
        assertNull(PlanJBatteryEvidence.summarize(samples,true,1).selectedMWh)
        assertNull(evaluate(sample(2000),sample(1000)).selectedMWh)
    }
    @Test fun samsungThreeOrderDisagreementWithholdsSelectedEnergy(){
        val r=evaluate(sample(0,charge=100_000,current=-1_000),sample(3600,charge=99_000,current=-1_000))
        assertEquals("UNIT_OR_GAUGE_DISAGREEMENT",r.gaugeAgreement)
        assertEquals(1000.0,r.gaugeMaxRatio!!,1e-6)
        assertNull(r.selectedMWh)
        assertNull(r.averageMW)
        assertEquals(4.0,r.voltageEstimate.value!!,1e-9)
        assertEquals(0.004,r.integratedCurrent.value!!,1e-9)
    }
    @Test fun energyCounterAlsoParticipatesInAgreement(){
        val r=evaluate(sample(0,100_000_000,100_000),sample(3600,99_996_000,99_000))
        assertEquals("UNIT_OR_GAUGE_DISAGREEMENT",r.gaugeAgreement)
        assertNull(r.selectedMWh)
    }
}
