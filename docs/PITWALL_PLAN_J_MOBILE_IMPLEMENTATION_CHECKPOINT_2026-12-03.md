# Plan J mobile implementation checkpoint (partial, not build authorization)

Base: 4f6d0e411ec8293d9d3e4808fa0696d9758eb667. Authoritative handover and Plan J remain unchanged.

## Source changes in this batch

- PlanJBatteryEvidence: bounded pure JVM qualification of real Android gauge windows; separate energy counter, charge, voltage estimate, signed trapezoid current integration; incomplete/gapped/charging/reset/quantized observations cannot qualify as full-window energy.
- PlanJBatteryCapture: BatteryManager, sticky battery broadcast and PowerManager, monotonic raw samples and sealed summary in existing opt-in DiagnosticLogs. Existing capture timer and generation/lock reused; no new worker or wake lock. TV omitted. Samples every 2 s, cap 1801 (about one hour); truncation prevents qualification. Log fields are raw device gauge observations, not app-only attribution. No physical results yet.
- PlanJProfileRegistry: canonical requested preset definitions and aliases, with historical explicit Compose reference distinct from legacy. Granular design remains unresolved. No setting or renderer activation is claimed. Named vector dependency tests added.
- JVM tests added for battery and registry. Not executed in CI; Android integration compilation and actual gauge behavior are unverified.

## Physical capture (interim)

Use the existing in-app Diagnostic Logging switch; start with the phone unplugged and a stable replay workload, then turn logging off to seal the capture. Export all rotated Download/Pitwall log segments. PLAN_J_BATTERY_SAMPLE and PLAN_J_BATTERY_SUMMARY are correlated by captureId. Battery sample fields use nWh, microAh, signed microA, mV, tenths C, Android thermal/status enums and elapsedRealtime ms. Null is missing/unavailable/invalid. A QUALIFIED_GAUGE_WINDOW is a gauge-window quality check only, not physical acceptance or proof of matching playback. Current integration and charge+voltage are estimates. Counter values are not added together. No physical renderer comparison should be attempted until production routing, workload identity and full evidence validation are ready.

## Outstanding gates

J-COM-A partial: requested registry only; scoped immutable production flags, persistence and effective resolution outstanding.
J-MOB-A not complete: settings UI, custom editor, granular vector, apply/cancel/recovery and baseline routing outstanding.
J-MOB-B not complete: actual map/tower routing, safe lifecycle transaction, memory/ownership audit and full activation tests outstanding.
J-MOB-C partial: battery/thermal sampling and JVM qualification code; raw archive seal/checksums, identity/profile/route manifests, stage/performance/ownership integration, offline comparison parser and physical device validation outstanding.
Historical evidence and all 28 requirement crosswalk not yet re-audited. No CI changes, no new workflow dispatch, no TV-specific implementation or default change.
