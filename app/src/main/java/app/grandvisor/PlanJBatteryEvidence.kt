package app.grandvisor

/**
 * Whole-device battery observations, never attribution to Pitwall alone.
 * Android's documented CURRENT_NOW sign is negative for discharge. Positive
 * values while unplugged are not inverted to make a candidate look valid.
 * Pure JVM policy: no Android dependency and no wall-clock integration.
 */
internal data class PlanJBatterySample(
    val elapsedMs: Long,
    val energyNWh: Long? = null,
    val chargeUAh: Long? = null,
    val currentUA: Long? = null,
    val averageCurrentUA: Long? = null,
    val voltageMV: Int? = null,
    val level: Int? = null,
    val scale: Int? = null,
    val temperatureTenthsC: Int? = null,
    val plugged: Int? = null,
    val status: Int? = null,
    val thermal: Int? = null,
) {
    // BatteryManager.BATTERY_STATUS_DISCHARGING = 3.
    val discharging: Boolean get() = plugged == 0 && status == 3
    val percent: Double? get() = if (level != null && scale != null && scale > 0 &&
        level in 0..scale) level * 100.0 / scale else null
    val dischargePowerMW: Double? get() = if (discharging && currentUA != null &&
        currentUA in -30_000_000L..0L && voltageMV != null && voltageMV in 1_000..20_000)
        -currentUA.toDouble() * voltageMV / 1_000_000.0 else null
}

internal data class PlanJBatteryMethod(
    val value: Double?, val validMs: Long, val reason: String,
)
internal data class PlanJBatteryResult(
    val durationMs: Long, val dischargeMs: Long, val sampleCount: Int,
    val dropped: Int, val sealed: Boolean, val continuous: Boolean,
    val energyCounter: PlanJBatteryMethod, val chargeCounter: PlanJBatteryMethod,
    val voltageEstimate: PlanJBatteryMethod, val integratedCurrent: PlanJBatteryMethod,
    val selectedSource: String, val selectedMWh: Double?, val averageMW: Double?,
    val gaugeAgreement: String, val gaugeMaxRatio: Double?,
    val meanDischargeUA: Double?, val medianDischargeUA: Double?, val p95DischargeUA: Double?,
    val meanSampleMW: Double?, val medianSampleMW: Double?, val p95SampleMW: Double?,
    val startPercent: Double?, val endPercent: Double?,
    val startTempC: Double?, val maxTempC: Double?, val endTempC: Double?,
    val thermalTransitions: Int, val maxThermal: Int?,
)

internal object PlanJBatteryEvidence {
    const val CADENCE_MS = 2_000L
    const val MAX_GAP_MS = 6_000L
    const val MAX_SAMPLES = 1_801
    fun intProperty(raw: Int): Long? = if (raw == Int.MIN_VALUE) null else raw.toLong()
    fun energyProperty(raw: Long): Long? = if (raw == Long.MIN_VALUE || raw <= 0L) null else raw

    private fun percentile(values: List<Double>, p: Double): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val index = (kotlin.math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }

    fun summarize(samples: List<PlanJBatterySample>, sealed: Boolean, dropped: Int = 0): PlanJBatteryResult {
        val first = samples.firstOrNull()
        val last = samples.lastOrNull()
        val duration = if (first != null && last != null && first.elapsedMs >= 0L &&
            last.elapsedMs >= first.elapsedMs) last.elapsedMs - first.elapsedMs else 0L
        var continuous = samples.size >= 2 && duration > 0
        var dischargeMs = 0L
        var currentMs = 0L
        var energyMs = 0L
        var chargeMs = 0L
        var voltageMs = 0L
        var currentMWh = 0.0
        var voltageTime = 0.0
        var energyNWh = 0.0
        var chargeUAh = 0.0
        var counterResetEnergy = false
        var counterResetCharge = false
        var transitions = 0
        var previousThermal: Int? = null
        for (sample in samples) {
            val currentThermal = sample.thermal ?: continue
            if (previousThermal != null && previousThermal != currentThermal) transitions++
            previousThermal = currentThermal
        }
        for ((a,b) in samples.zipWithNext()) {
            if (a.elapsedMs < 0 || b.elapsedMs <= a.elapsedMs) { continuous = false; continue }
            val dt = b.elapsedMs - a.elapsedMs
            if (dt > MAX_GAP_MS) { continuous = false; continue }
            if (!a.discharging || !b.discharging) continue
            dischargeMs += dt
            val hours = dt / 3_600_000.0
            val e1 = a.energyNWh
            val e2 = b.energyNWh
            if (e1 != null && e2 != null && e1 > 0 && e2 > 0) {
                val delta = (e1-e2).toDouble()
                // Wide physical sanity bound, with allowance for quantized gauges.
                if (delta < 0.0 || delta > (200_000.0 * hours + 10.0) * 1_000_000.0)
                    counterResetEnergy = true
                else { energyNWh += delta; energyMs += dt }
            }
            val c1 = a.chargeUAh
            val c2 = b.chargeUAh
            if (c1 != null && c2 != null && c1 > 0 && c2 > 0) {
                val delta = (c1-c2).toDouble()
                if (delta < 0.0 || delta > 30_000_000.0 * hours + 1_000.0)
                    counterResetCharge = true
                else { chargeUAh += delta; chargeMs += dt }
            }
            val v1 = a.voltageMV?.takeIf { it in 1_000..20_000 }
            val v2 = b.voltageMV?.takeIf { it in 1_000..20_000 }
            if (v1 != null && v2 != null) {
                voltageTime += (v1.toDouble() + v2) / 2.0 * dt
                voltageMs += dt
            }
            val p1 = a.dischargePowerMW
            val p2 = b.dischargePowerMW
            if (p1 != null && p2 != null) {
                currentMWh += (p1 + p2) / 2.0 * hours
                currentMs += dt
            }
        }
        val fullyDischarging = continuous && duration > 0 && dischargeMs == duration
        val complete = sealed && dropped == 0 && fullyDischarging
        fun method(value: Double, coverage: Long, reset: Boolean = false): PlanJBatteryMethod {
            val reason = when {
                reset -> "COUNTER_INCREASE_OR_IMPLAUSIBLE_DELTA"
                coverage == 0L -> "UNAVAILABLE"
                !sealed || dropped > 0 -> "INCOMPLETE_CAPTURE"
                !continuous -> "INVALID_TIME_OR_GAP"
                !fullyDischarging -> "NOT_CONTINUOUSLY_DISCHARGING"
                coverage != duration -> "PARTIAL_COVERAGE"
                value <= 0.0 -> "UNCHANGED_OR_QUANTIZED"
                else -> "QUALIFIED"
            }
            // Partial integration remains inspectable with its duration; a
            // reset or implausible counter is not a usable numeric result.
            return PlanJBatteryMethod(value.takeIf { !reset && coverage > 0L && it > 0.0 },
                coverage, reason)
        }
        val e = method(energyNWh / 1_000_000.0, energyMs, counterResetEnergy)
        val c = method(chargeUAh / 1_000.0, chargeMs, counterResetCharge)
        val v = if (chargeMs == duration && voltageMs == duration && duration > 0)
            method(chargeUAh / 1_000.0 * voltageTime / voltageMs / 1_000.0,
                minOf(chargeMs, voltageMs), counterResetCharge)
            else PlanJBatteryMethod(null, minOf(chargeMs, voltageMs), "INSUFFICIENT_MATCHED_CHARGE_VOLTAGE")
        val i = method(currentMWh, currentMs)
        val methods=listOf("ENERGY_COUNTER" to e, "CHARGE_VOLTAGE_ESTIMATE" to v,
            "CURRENT_INTEGRATION_ESTIMATE" to i)
        val qualified=methods.filter{it.second.reason=="QUALIFIED"}
        val values=qualified.mapNotNull{it.second.value}
        val ratio=if(values.size>=2)checkNotNull(values.maxOrNull())/checkNotNull(values.minOrNull()) else null
        val agreement=when {
            ratio==null -> "NOT_COMPARABLE"
            ratio>10.0 -> "UNIT_OR_GAUGE_DISAGREEMENT"
            else -> "WITHIN_WIDE_SANITY_RANGE"
        }
        // Never infer Samsung-specific scaling. Preserve each raw estimate and
        // withhold the selected value when qualified gauges disagree.
        val chosen=if(complete&&agreement!="UNIT_OR_GAUGE_DISAGREEMENT")qualified.firstOrNull() else null
        val energy = chosen?.second?.value
        val powers = samples.mapNotNull { it.dischargePowerMW }
        val currents = samples.mapNotNull { s ->
            s.currentUA?.takeIf { s.discharging && it in -30_000_000L..0L }?.let { -it.toDouble() }
        }
        val temperatures = samples.mapNotNull { it.temperatureTenthsC?.div(10.0) }
        return PlanJBatteryResult(duration,dischargeMs,samples.size,dropped,sealed,continuous,e,c,v,i,
            chosen?.first ?: "UNAVAILABLE",energy,
            energy?.let { it / (duration / 3_600_000.0) },agreement,ratio,
            currents.takeIf { it.isNotEmpty() }?.average(),percentile(currents,.5),percentile(currents,.95),
            powers.takeIf { it.isNotEmpty() }?.average(),percentile(powers,.5),percentile(powers,.95),
            first?.percent,last?.percent,first?.temperatureTenthsC?.div(10.0),temperatures.maxOrNull(),
            last?.temperatureTenthsC?.div(10.0),transitions,samples.mapNotNull { it.thermal }.maxOrNull())
    }
}
