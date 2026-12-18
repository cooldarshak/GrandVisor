# Plan J mobile source checkpoint: 4 December 2026

Reviewed branch: feature/architecture-g-rust-stitching. Source checkpoint a652b1585e4cff7d2e53995a1ca2d15f099ef618, plus this commit's generation reset and raw tower interaction recovery. Authoritative plan remains docs/PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md and mobile-first handover. No change to agreed scope or default. No CI dispatch, main merge or physical claims.

## Explicit completion measure

The following are twelve separately auditable **source deliverables** derived from handover sections 5 A–E and 7. Equal-weight checklist completion is not an estimate of coding effort, elapsed time, line count, runtime reliability or release readiness. "Authored" means the corresponding source implementation exists and its source contract is substantially present, not that Android compilation or runtime behavior has passed. Partial items earn no completed credit. Do not silently reinterpret 100% to mean the presence of a settings menu.

| Deliverable | Status | Evidence / outstanding work |
|---|---|---|
| A1. Eight mobile options, seven TV menu definitions and canonical aliases | Authored | PlanJProfileRegistry.kt, PlanJProfileRegistryTest.kt; distinct granular vector and preserved historic Compose identity. |
| A2. Actual menu, separate Custom persistence and restore controls | Authored | Sheets.kt, Settings.kt, PlanJSelection.kt, shared local preference; named vectors immutable. |
| A3. Preserve Original renderer resolution | Authored | Viewer.kt, TrackMap.kt, Laptop.kt; null vector leaves prior resolver and preference untouched. Exact runtime parity pending validation. |
| B1. Production core named map/tower renderer routes | Authored | TrackMap.kt, Laptop.kt, TvTowerRow.kt, OverlaySpriteRenderer.kt; actual app renderers, not the synthetic proof host. |
| B2. Complete independent/combined/raw/Custom capability and feature compatibility | Partial | PlanJCombinedHud.kt, PlanJCombinedGeometry.kt, PlanJMapHost.kt, OverlayRawMarkerView.kt; real production paths exist. API/layout/z-order/interaction admission remains; independent retained circuit toggle and remaining Custom applicability/effective flag coverage need audit; no claim that every configuration activates in every layout. |
| B3. Safe generation switch, retirement, rollback, interaction recovery | Partial | PlanJSwitch.kt, PlanJRenderScope.kt, lease and first-draw invalidation; raw tower re-entry authored in this commit. Explicit reopen recovery, geometry/seek/orientation and real device lifecycle validation still need closure. |
| C1. Granular profile and shared clock/scheduling integration | Authored | Registry granular differs from GLES/HWUI by coordinated=true and rowOffscreen=false; existing static caches, shared media clock and retained regions. No measured improvement claimed. |
| C2. Full inherited memory/owner obligations and non-regression audit | Partial | Existing Rust/Media3 paths retained, bounded HUD workers/hosts, memory accounting; full traceable 28-obligation source/test mapping and actual sustained memory acceptance not complete. |
| D1. Opt-in actual battery, signed integration, thermal and bounded window | Authored | PlanJBatteryCapture.kt, PlanJBatteryEvidence.kt, DiagnosticLogs.kt, raw gauge validation and duration checks. |
| D2. Complete physical workload/metric/export and comparison harness | Partial | PlanJPlaybackEvidence.kt, ProcessMemoryDiagnostic.kt, plan_j_physical.py, plan_j_compare.py, existing phone shell exports. Repeat-block and gauge checks implemented; full source-to-APK provenance, startup/seek/buffer/latch/unique-submission metrics, per-window stage coverage, representative Custom physical inventory and complete real-capture end-to-end qualification still need closure. |
| E1. Dedicated consolidated proof CI and fail-closed compatible reuse | Authored | android-debug-apk.yml plan-j-mobile, plan_i_reuse.py; fresh source APK required; exact raw G0 gates, no previous research matrix rerun. No CI wall-time improvement established. |
| E2. Complete production functional/activation/performance coverage harness and audit | Partial | Existing PlanJProductionAndroidTest exercises real viewer with clear timing and renderer restoration; current host gate is mandatory. All named/representative custom x 1–8 x four scopes with real playback and applicable legacy regression coverage are not yet implemented/verified. |

**Source checklist: 7 of 12 authored (58.3%); 5 partial.** Do not interpret the remaining 41.7% as estimated coding time or dismiss the substantial code already in partial items. Prior informal 90% estimate is withdrawn. The exact accepted plan, not this reporting subdivision, controls completion.

## Executed verification

At exact source a652b1585e4cff7d2e53995a1ca2d15f099ef618:
- Python host suite: 410 tests, all passed, 53.738 seconds, exit 0.
- Targeted Plan J Python tests: 12 tests, all passed.
- Instrumentation runner shell syntax: passed.
- Android APK compilation, Android JVM tests and instrumentation: not executed.
- Physical S22 tests: not executed; battery/power winner unknown.
- New raw tower recovery and generation-reset source in this commit is not Android-compiled. Re-run host suite for this exact final commit.
- TV-specific activation and receiver work deferred in accordance with mobile-first gate.
- Platform capability checks are intentional, not a claim that the user requested restrictions. Do not remove them just to report a higher completion percentage. All ineligible configurations must retain functional inline HUD and be clearly reported as nonqualified.

The next consolidated source batch should close B2/B3, D2 and E2 alongside C2, not increment a percentage merely by adding more documentation. Actual Android compilation and physical acceptance remain distinct mandatory gates.
