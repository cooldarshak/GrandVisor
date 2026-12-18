package app.grandvisor

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject

/** One opt-in diagnostics generation. Caller owns serialization and writes.
 * No new worker, wake lock, sysfs read or battery-management override.
 */
internal class PlanJBatteryCapture(context: Context, private val captureId: String) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(BatteryManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val samples = ArrayList<PlanJBatterySample>(256)
    private var dropped = 0
    val firstElapsedMs:Long? get()=samples.firstOrNull()?.elapsedMs
    fun missed(){dropped++}

    private fun read(): PlanJBatterySample {
        fun property(id: Int) = runCatching {
            manager?.getIntProperty(id)?.let(PlanJBatteryEvidence::intProperty)
        }.getOrNull()
        val battery = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        fun extra(key: String): Int? = battery?.getIntExtra(key, Int.MIN_VALUE)
            ?.takeUnless { it == Int.MIN_VALUE }
        return PlanJBatterySample(
            elapsedMs = SystemClock.elapsedRealtime(),
            energyNWh = runCatching { manager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
                ?.let(PlanJBatteryEvidence::energyProperty) }.getOrNull(),
            chargeUAh = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0L },
            currentUA = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            averageCurrentUA = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            voltageMV = extra(BatteryManager.EXTRA_VOLTAGE),
            level = extra(BatteryManager.EXTRA_LEVEL),
            scale = extra(BatteryManager.EXTRA_SCALE),
            temperatureTenthsC = extra(BatteryManager.EXTRA_TEMPERATURE),
            plugged = extra(BatteryManager.EXTRA_PLUGGED),
            status = extra(BatteryManager.EXTRA_STATUS),
            thermal = runCatching { power?.currentThermalStatus }.getOrNull(),
        )
    }

    private fun json() = JSONObject().put("schema",1).put("captureId",captureId)
    private fun JSONObject.field(name: String, value: Any?): JSONObject = put(name,value ?: JSONObject.NULL)

    fun sample(write: (String) -> Unit) {
        if (samples.size >= PlanJBatteryEvidence.MAX_SAMPLES) { dropped++; return }
        val s = read()
        if (samples.lastOrNull()?.elapsedMs == s.elapsedMs) return
        val data = json().put("index",samples.size).put("elapsedMs",s.elapsedMs)
            .field("energyNWh",s.energyNWh).field("chargeUAh",s.chargeUAh)
            .field("currentUA",s.currentUA).field("averageCurrentUA",s.averageCurrentUA)
            .field("voltageMV",s.voltageMV).field("level",s.level).field("scale",s.scale)
            .field("temperatureTenthsC",s.temperatureTenthsC).field("plugged",s.plugged)
            .field("batteryStatus",s.status).field("thermalStatus",s.thermal)
            .field("dischargePowerMW",s.dischargePowerMW)
            .put("source","BatteryManager_ACTION_BATTERY_CHANGED_PowerManager")
            .put("availability","null=unsupported_missing_or_invalid")
        write("PLAN_J_BATTERY_SAMPLE $data")
        samples.add(s)
    }

    fun finish(sealed: Boolean, write: (String) -> Unit):PlanJBatteryResult {
        if (sealed) sample(write)
        val s = PlanJBatteryEvidence.summarize(samples,sealed,dropped)
        fun method(m: PlanJBatteryMethod, unit: String) = JSONObject().field("value",m.value)
            .put("unit",unit).put("validMs",m.validMs).put("reason",m.reason)
        val data = json().put("durationMs",s.durationMs).put("dischargeMs",s.dischargeMs)
            .put("sampleCount",s.sampleCount).put("dropped",s.dropped)
            .put("sealed",s.sealed).put("continuous",s.continuous)
            .put("status",when {
                !s.sealed || s.dropped > 0 -> "INCOMPLETE"
                s.gaugeAgreement=="UNIT_OR_GAUGE_DISAGREEMENT" -> "INCONCLUSIVE_GAUGE_DISAGREEMENT"
                s.selectedMWh == null -> "INCONCLUSIVE"
                else -> "QUALIFIED_GAUGE_WINDOW"
            })
            .put("energyCounter",method(s.energyCounter,"mWh"))
            .put("chargeCounter",method(s.chargeCounter,"mAh"))
            .put("chargeVoltageEstimate",method(s.voltageEstimate,"mWh"))
            .put("currentIntegrationEstimate",method(s.integratedCurrent,"mWh"))
            .put("selectedSource",s.selectedSource).field("selectedMWh",s.selectedMWh)
            .field("averageMW",s.averageMW)
            .field("meanDischargeUA",s.meanDischargeUA).field("medianDischargeUA",s.medianDischargeUA)
            .field("p95DischargeUA",s.p95DischargeUA).field("meanSampleMW",s.meanSampleMW)
            .field("medianSampleMW",s.medianSampleMW).field("p95SampleMW",s.p95SampleMW)
            .field("startPercent",s.startPercent).field("endPercent",s.endPercent)
            .field("startTempC",s.startTempC).field("maxTempC",s.maxTempC).field("endTempC",s.endTempC)
            .put("thermalTransitions",s.thermalTransitions).field("maxThermalStatus",s.maxThermal)
            .put("attribution","WHOLE_DEVICE").put("cadenceMs",PlanJBatteryEvidence.CADENCE_MS)
            .put("currentSign","ANDROID_NEGATIVE_DISCHARGE").put("maxGapMs",PlanJBatteryEvidence.MAX_GAP_MS)
        val charge=s.voltageEstimate.value
        val current=s.integratedCurrent.value
        val ratio=if(charge!=null&&current!=null&&charge>0.0&&current>0.0)charge/current else null
        data.field("chargeCurrentRatio",ratio)
            .put("gaugeAgreement",s.gaugeAgreement)
            .field("gaugeMaxRatio",s.gaugeMaxRatio)
            .put("unitPolicy","DOCUMENTED_ANDROID_UNITS_NO_VENDOR_RESCALE")
            .put("vendorGaugeSuspect",s.gaugeMaxRatio?.let{it in 500.0..2000.0}==true)
        write("PLAN_J_BATTERY_SUMMARY $data")
        return s
    }
}
