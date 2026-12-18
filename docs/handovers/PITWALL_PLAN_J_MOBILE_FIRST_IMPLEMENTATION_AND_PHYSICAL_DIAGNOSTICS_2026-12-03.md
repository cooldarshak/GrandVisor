# New-chat handover — Execute Plan J, mobile first, complete physical performance and battery diagnostics

**Date:** 3 December 2026 (IST)
**Repository:** cooldarshak/the predecessor project
**Branch:** feature/architecture-g-rust-stitching
**Authoritative Plan J:** docs/PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md
**Plan J decision commit:** 655b0082e9b066334262967daae5e0a3b95cf945
**Plan J verified blob:** a8e8e10708c2fdc1a69a661100c6f519308fcb1d
**Phase:** Start consolidated implementation of the mobile part of Plan J and shared foundations needed for it. TV-specific implementation and subsequent work follow mobile, not in parallel as a distraction.
**Research checkpoint:** Build 1031, run 47108293590; measured APK source e9067408c9ead367da1d2b1702cac7cfa77fa445; recovery tooling 82e9906d766af82839f0d86d2e1bbcbfd1684fa1.
**Current status:** Plan J documentation is committed and verified. No Plan J production coding, CI build or physical acceptance had been performed when this handover was created. Recheck branch head and actual implementation before assuming this is still the state.

## 1. Governing prompt to the new chat

Read this entire handover and the entire authoritative Plan J directly from the stated GitHub branch. Follow the current Plan J, not the earlier version deleted by commit daabbd9cc5dff56ab672c6aaa06583f92a216945. Read all referenced plans, handovers, relevant actual production code, experimental implementation, tests, CI scripts and original research artifacts. Do not merely repeat prior assistant conclusions.

**I authorize you to begin implementing Plan J, starting with the complete mobile implementation and its necessary common foundation. Implement the agreed mobile renderer choices, safe settings/profile routing, deduplication and the complete physical diagnostics needed to determine the best renderer on my real phone. Include actual battery energy/charge/current and thermal measurements in the logs.**

Work in substantial consolidated batches. Do not stop after one small setting change, one experimental backend, a new document, a superficial code stub or 2–3% progress. Reuse what is already implemented; do not rewrite working components or restart the architecture. Complete the mobile coding and validation-harness scope, audit it thoroughly, and identify any real blocker with exact file/test evidence. Proceed with shared components needed by mobile and future TV/receiver use, but do not divert into the full TV or Cast remediation campaign before mobile is complete. Report completion separately for production code, automated verification, CI and physical acceptance.

The owner has approved starting the mobile implementation, not a change of production default, main merge, publication or automatic build dispatch. The committed Plan J requires the consolidated coding/audit checkpoint before a new CI build. Follow that gate: prepare the optimized build and report readiness; obtain explicit build authorization if not already given in the new chat. Do not dispatch a build after every small edit. Do not claim ongoing asynchronous work.

## 2. Owner context and original problems

Owner is a non-coding business analyst using ChatGPT on a phone. No PC. All source edits through the branch, builds through GitHub Actions, diagnostics and APK installation practical from phone (wireless ADB/aShell/Bugjaeger or app export). Explain decisions in plain English. The actual physical phone is Samsung Galaxy S22 Ultra; confirm OS, chipset, ABI, refresh and thermal conditions from capture, not old assumptions. TV is TCL 55C655, Android TV 12 low-RAM class, Software DRM ON.

Mobile: owner reports visually good playback even with eight feeds. This establishes a minimum non-regression baseline, not a reason to avoid improvements. Seek lower resource use, battery drain, heat and memory, better frame consistency, fewer stalls/GC, and headroom for new features. Do not blindly agree with the owner's subjective observation if measured evidence exposes an improvement.

TV: map and tower lag and can affect even a single video feed; without overlays multiple feeds can play. Single-feed HUD priority for later TV phase. Pitwall Cast phone-to-TV map motion lag is an independent receiver synchronization/rendering problem. Later profiles must be testable cross-device. Future one-second overtake notification using existing SignalR timing data should not cause unrelated HUD redraws; Plan J includes compatibility/extension contract, full event semantics and UI approval still required before separate feature implementation.

## 3. Mandatory documents, evidence and code discovery

Read all of the following in full where relevant; follow references recursively and identify actual present paths with repository tree/search:
- docs/PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md (current 203-line plan, especially sections 4–7, 10–12, 14–18).
- docs/handovers/PITWALL_POST_1031_COMPLETE_PLAN_I_EVIDENCE_ANALYSIS_AND_DECISION_2026-12-03.md.
- docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md.
- docs/PITWALL_BUILD_983_RESEARCH_AND_IMPLEMENTATION_PLAN_2026-11-30.md.
- docs/PITWALL_B972_R4_CONSOLIDATED_SURFACE_STORAGE_CI_PLAN_2026-12-01.md.
- docs/PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_12.md.
- app/src/androidTest/assets/plan_i_variants.json and rust_feed_matrix_variants.json; associated AndroidTest hosts, host tests and Plan I evidence/continuation scripts.
- Actual Settings.kt, Settings UI, AppState.kt, Viewer.kt, Laptop.kt, TrackMap.kt, TvTowerRow.kt, OverlaySpriteRenderer.kt, OverlayGlSprites.kt, HudPanelSurface.kt, HudCombinedRawSurface.kt, OverlayHudScheduler.kt, HudMediaClock.kt, PlanIHudResearch.kt and other real call sites.
- Media3MemoryOwners, SteadyArchiveFreeTrimPolicy, OverlayRasterOwnership, scene/graphics owner management, native Rust stitching/sampling/arena/lease code, existing capture scripts, diagnostic export and CI workflows. Verify names and paths from tree; do not create duplicate implementations based on assumed file names.
- Existing Cast publisher/receiver clock and renderer routing for shared compatibility only in this phase; preserve existing transport/security.

Research artifacts: canonical 1018 decision 15636027087, screen 15629189429, repeat 15633567844, endurance 15635930938, G0/HUD 15629618232; historical 15707823309; Build 1027 summary 15712125269; Build 1028 focus selection 15714565788; Build 1031 summary 15722037271 and repair 15722732224. Check exact source/APK/fixture/guest/harness identity. Prior forensic archives may exist in chat/downloads but are not assumed committed. Reconstruct missing evidence from original artifacts where available; disclose expired or inaccessible evidence. Do not run another massive campaign merely to recover an old report.

Previous analysis reported 3,589 accepted logical records, 3,330 distinct passing observation keys, 206 focused matched comparisons, 55 full-function qualifying comparisons after excluding permitted label intersection only. Not all records independent; includes passthrough, Rust multi and HUD-only. No direct physical battery winner. Starting-memory differences confound peak PSS. Do not change candidate choice simply because challenged; keep fixed criteria and distinguish measured evidence, assumptions and missing information.

## 4. Exact mobile settings contract

Settings > Advanced > Mobile Rendering. Eight menu entries in approved order:

| ID | Display name | Map | Tower | Evidence/implementation contract |
|---|---|---|---|---|
| J-MOB-00 | Current / Original / Standard | Exact original production | Exact original production | J-TV-00 alias; preserve saved original renderer preferences |
| J-MOB-01 | Granular Hybrid | Selective retained/static and dynamic rendering | Independent lightweight changed-region tower | New exact effective vector to define from actual source; share TV granular if equivalent |
| J-MOB-02 | Retained Compose | Compose RETAINED foreground | Compose default | plan_map_retained |
| J-MOB-03 | GLES + HWUI | Dedicated GLES worker | Independent Compose/HWUI | plan_pair_gles_hwui; panelStrategy=4 |
| J-MOB-04 | Game Engine + HWUI | GLES atlas/instancing/coordinated | Independent Compose/HWUI | plan_pair_engine_hwui; atlas=true, instancing=true, coordinated=true, fineTower=true requested, panelStrategy=4 |
| J-MOB-05 | Compose + HWUI | Compose FULL | Independent Compose/HWUI | plan_pair_compose_hwui; panelStrategy=4 |
| J-MOB-06 | GLES + Atlas + Plain Native | GLES atlas, no instancing | Plain Native tower | plan_pair_atlas_plain; atlas=true, plainTower=true, other experimental flags off |
| J-MOB-07 | Custom Configuration | Supported user-selected backend/flags | Supported user-selected backend/flags | Shared validated custom configuration |

TV menu agreed seven choices (Current/Original/Standard, Preferred Granular Hybrid, GLES+HWUI, GLES+Atlas+Instancing+Native, Optimized Game Engine+HWUI, Native+HWUI, Custom). Both menus eventually accessible on both devices, identical choices shared canonically. Shared foundation must accommodate all seven TV options; during mobile phase reuse already implemented canonical TV vectors where possible, do not falsely expose unimplemented ones as working. Complete mobile eight choices and their active production routing first, record remaining TV-specific work. Preserve actual cross-device intent, no permanent phone/TV lockout.

Important exact distinctions:
- Current/Original is not necessarily identical to benchmark Compose because Settings stores previous overlayRendererMode (COMPOSE default, NATIVE/GLES user selections) and production route resolves interaction/layout/opacity. Merge menu entries, preserve original behavior. Explicit Compose FULL/default-row reference via Custom if distinct. J-TV-06 retained historical identity/migration alias, not new menu entry.
- J-MOB-06 is NOT TV hybrid_gles_native (the TV one uses atlas + instancing, ordinary Native tower, coordinated=false/fineTower=false).
- HWUI means independently hosted Compose surface (SurfaceControlViewHost), not Native tower. panelStrategy=4 tower only; 1 separate each enabled panel; 2 combined; 3 map only. Preserve exact scopes.
- Game-engine means selected GLES techniques, not new full game engine. fineTower can be inactive with HWUI; report requested and effective, do not claim it active falsely.
- Granular Hybrid is proposed integrated design, no existing measured score. Audit actual static map layer, reusable driver assets, retained/dirty tower, shared clock, bounded frame scheduling. Define exact vector and actual distinct useful changes before implementation. Do not add redundant surface or pretend existing GLES/HWUI is new. If proven identical, document alias/consolidation and obtain owner approval rather than invent duplicate technology. Continue other mobile work while this checkpoint is resolved.
- Keep Current/Original default and Restore Original/Last Working. No automatic promotion or speculative feed-count switching.

## 5. Consolidated implementation tasks (mobile first)

### A. Shared canonical profile registry and settings
Create/reuse a single immutable resolved vector and stable versioned IDs per scene/receiver generation. Source-audit existing preference schema, migrate atomically without resetting saved layouts/accounts/DRM/quality/audio. One active profile per playback role; both menus reflect same canonical selection; device-local choices independent. Preserve legacy renderer preference in original path. Named presets immutable, Custom stored separately. Requested/effective backend, flags, route, capability, fallback cause visible and logged. Provide accessible touch/DPAD dropdown/radio menu, Apply/Cancel/reset/last working; no separate APK to change setting.

Custom controls per committed Plan J: map Compose/retained/Native/GLES/game engine, tower Compose/HWUI/Native/supported GLES, panel isolation strategy, atlas, instancing, coordinated scheduler, retained/dirty drawing, row offscreen, supported research controls. Reject incompatible flags, inactive diagnostics not normal playback choices. No duplicate code/workers just because two menus share a preset. Effective-vector equivalence must include scope, route, owners and supported flags; not just display label.

### B. Production routing and safe transitions
Use existing Kotlin UI, Rust processing and actual production viewer, not test-only host copied into app. Map and tower independently resolved. Correctly wire retained foreground, tower isolation, GLES workers and exact Native/atlas flags to real mobile layouts. Scope OFF/MAP/TOWER/BOTH; disabled panels release unneeded workers, textures, surfaces, timers and buffers, while shared consumers stay correct. Safe lifecycle transaction: validate -> retire old generation -> attach new -> first valid frame -> publish/rollback. Keep current media position, video quality, decoder/DRM/entitlement and layout. If hot switch unsafe, explicit viewer reopen with position restored; no silent fallback or doubled player. Bound retirement and stale callbacks. Test switches, panel visibility, seeking, paused/live, rotate, resize, controls and layout changes.

### C. Granular and memory efficiency
Reuse existing static geometry/cache, driver asset reuse, dirty regions, shared scheduling and stationary suppression. No redundant draw layer/engine, no raw tower default. Audit bounded native arenas, JNI buffers, compact HEVC, allocator active/free, native/relay/graphics ownership and retirement. Retain safe pressure-aware free-only trim; no active media removal, no new copy or decoder. Do not count old M66/M75 savings again. Fix demonstrated missing integration only. Preserve full functionality, not partial dots-only/sample-only/static-only rendering.

### D. Physical diagnostics and analysis harness (mandatory before mobile coding completion)
Build complete production-path instrumentation and phone-run export as below. Logging must show actual active renderer and enough comparable evidence to choose a physical winner. A settings UI without useful data is incomplete.

### E. Consolidated correctness and verification
Map all 28 HUD/B972/R4 obligations to retained or affected implementation and tests. Unit, host/JNI, critical instrumentation and minified runtime, settings/route/activation, lifecycle/rollback, cache/ownership, diagnostic parser/battery qualification, actual app integration and regression. Code complete before next build checkpoint; separate coding from test/build and physical evidence.

## 6. Immutable functional and security constraints

- Android 12+; preserve supported ABI/native packaging, Rust HEVC multiview, single player/single decoder where admitted, multiple-decoder option. Single-feed passthrough distinct from Rust multifeed. No new paid OpenF1 or proprietary SDK.
- Keep legitimate F1 TV login/entitlement, Widevine, Software DRM option, protected surface behavior, no secure capture/readback workaround. Preserve captions (font/background), commentary/audio, feed quality, live/replay/seeks, playback controls and media buttons, no unintended background local playback.
- Preserve free/snap/grid/saved layouts, orientation, auto-resize, map/tower opacity/font/dot controls, map single-finger resize, independent tower height/width and 100dp minimum where feasible, keep-clear, DPAD and existing cast options. No silent downgrade to make benchmark fast.
- Fixed upper-left angled map callout/driver label geometry: owner explicitly permits track intersection. Do not move, rotate, hide or reposition label relative to its callout. Preserve diagonal, presence, clipping and alignment. Intersection informational only; correct obsolete gate, not the visual design.
- Pit Circle lower priority; preserve. Future events modular compatibility, no new continuous worker/polling or extra decoder. Do not implement unapproved unrelated UI or feature scope.
- Main unchanged, no release/publication/deployment. Use consolidated commits to feature branch only.

## 7. Physical diagnostic contract: log everything needed to decide

Extend existing capture mechanism rather than creating competing scripts. Inspect prior start/stop scripts and fix stale active-capture/stop hang behavior if present. Owner can run from phone; provide simple start/stop or guided scenario workflow with no PC or root requirement. Opt-in only, bounded sampling, asynchronous buffered writes, no high-frequency unbounded log spam. Capture itself must not distort playback/power; measure or disclose overhead. No secrets, account identifiers, tokens, private stream URLs or protected screenshots. Use local sanitized test/session aliases. Unsupported measurements explicitly UNKNOWN/UNAVAILABLE with reason, not zero. Keep raw records and summary, not only averages.

### 7.1 Session identity and workload manifest
Schema version, run/scenario/block IDs, start/end monotonic time and duration, wall time only for human reference; source commit/build/APK hash, app version, device model/SDK/ABI/chipset, physical/emulator, selected/effective renderer IDs and complete flags, fallback reason/activation proof, route/decoder/player count, protected/clear and software DRM, feed count requested/active, each selected/actual rendition resolution/fps/bitrate when accessible, overlay scopes, panel geometry/opacity/layout/orientation, map mode, video speed, source media interval and seek epoch, local vs Cast role, warm/cold session, refresh mode/actual refresh, brightness, audio, network type and available throughput/latency, thermal and battery start state. Same identity fields on all samples via run ID. No logged signed CDN URLs or user credentials.

### 7.2 Video and actual smoothness
Startup/time-to-first-frame, seek latency, buffering duration/count and playback discontinuity; decoder callbacks/frames, texture latches, fresh unique video submissions, late/dropped/skipped/duplicate events, frame intervals P50/P95/P99/max, longest stall, counts with denominator and units. Actual physical frame timeline/presentation/display cadence if accessible (FrameMetrics/Perfetto/surface diagnostics where supported), distinguish decoder, latch, submit, draw, GL swap, compositor/scanout. A 50fps source is not proof of 50 displayed frames. No secure screenshot or illegal pixel capture. Log media clock, epoch, seek and route changes. Owner visual observation alongside telemetry.

### 7.3 Track Map and Timing Tower
Data arrival/source age, sample time vs media clock, distinct fresh states and cadence, P50/P95/P99/max fresh gaps, stale/duplicate/out-of-order counts, sample/processing/record/draw/submit/swap stages, actual movement lag and interpolation/prediction saturation where available. Driver markers count, presence, dot/label alignment/diagonal/clipping, permitted intersection diagnostic separate. Static layer rebuild count, dirty markers, retained reuse, atlas assets/cache hits/misses/uploads/evictions/bytes, instancing counts/draw calls, requested/effective flags, worker queue depth and skipped obsolete work. Tower row/field changes, dirty region counts, retained reuse, actual fresh update latency, visible row correctness. Sample only bounded data; do not record every driver position in logs. OFF must show no active unnecessary owners.

### 7.4 Memory and ownership
Process PSS/RSS and where exposed Java/native/graphics/private-other, native heap, JVM used/committed, allocations and GC counts/total pause/max, native engine reserved/live bytes, fragment payload/capacity, active/free Media3 allocator, sample queue metrics only when exposed, raster/texture/graphics owners/bytes/limits, codec/GPU external UNKNOWN where unavailable. Start, repeated samples, median/P95/peak/end, growth slope, stop/reopen residual, owner retirement durations, pinned/in-flight/quarantine/lease counts, worker/surface/decoder count. Overlapping owner categories not additive to OS PSS; no invented GPU total. Explain starting-state/cache confounds; one low endpoint not sustained memory proof. Keep same cadence and sampling overhead across profiles.

### 7.5 CPU, GPU, thermal and system behavior
Process CPU time deltas normalized to elapsed time (state single-core equivalent vs all-core denominator), thread CPU where accessible, wall vs CPU, main/render worker scheduling, queue/draw/compose/decode times, GC pauses, jank/ANR, CPU/GPU/codec frequency/utilization when genuinely accessible, OS thermal status and transitions, battery temperature, throttling indicators, refresh and display conditions. Separate unsupported rails/GPU from zero load. Record start/end and time series so sustained thermal degradation can be detected.

## 8. Actual mobile battery logging — mandatory J-MOB-C

Do not estimate battery drain from CPU, GC or PSS. Prior Plan I audit reported 3,493 energyDeltaNWh=UNAVAILABLE and 96 records without field out of 3,589 PASS references. No measured battery winner. Implement on physical phone, not a fake emulator substitute.

Use Android BatteryManager and available battery broadcast/system measurements through public supported APIs. Validate exact units/sign and support on device:
| Raw field | Unit | Purpose |
|---|---|---|
| monotonic sample time | ns or ms, declared | integration and actual interval |
| ENERGY_COUNTER | remaining nWh | preferred discharge energy difference where valid |
| CHARGE_COUNTER | remaining microAh | consumed charge and voltage-based energy estimate |
| CURRENT_NOW | microA, signed as reported | current integration when valid |
| CURRENT_AVERAGE | microA, signed | secondary context, not instantaneous replacement |
| battery voltage | mV | convert to V for power/charge estimate |
| battery level and scale | raw and percent | coarse secondary check |
| battery temperature | tenths C raw / C normalized | thermal comparability |
| plugged/status/charging | enum/boolean | qualify discharging windows |
| thermal status and transitions | platform enum | throttling context |
| source/method/availability/reason | enum/string | evidence quality |

Check unsupported sentinel MIN_VALUE, null, vendor anomalies, stale/quantized counters, zero-change vs no support, resets, missing gaps, charging transitions and sign convention. Use 64-bit or safe numeric math; monotonic timestamps, no wall-clock integration. Prefer remaining energy start minus end (nWh / 1,000,000 = mWh) when valid discharging counter. Charge difference microAh / 1000 = mAh. Voltage-based estimate mAh * representative voltage V = mWh, explicitly labeled estimate from charge. Instantaneous discharge current normalized positive only after validating sign; mW = microA * mV / 1,000,000; integrate power over actual elapsed hours with valid intervals (trapezoid or documented method). Average power mW = mWh / elapsed hours. Do not add energy from different methods; report each method separately and selected qualified source, discrepancies, sample coverage and uncertainty. No sign flipping to force positive result. Exclude or segment charging/reset/gap-invalid windows and report reason. Zero coarse delta not evidence of zero drain.

Sample at a modest configurable cadence (proposed 1–5 seconds for current/temp, slower expensive memory queries), bounded buffers and consistent overhead; avoid wake locks or new continuous UI work merely for diagnostics. Record raw samples, beginning/ending energy/charge, valid duration, actual mean/median/p95 discharge current/power if valid, mWh, mAh, average mW, percentage points as coarse check, temp start/max/end and thermal transitions. Entire-device discharge, not claimed app-only energy. No root, BMS override, forced charging, PC or external meter requirement. Physical power/rail metrics only if supported. Add tests with synthetic sequences including unsupported, unplug/plug, reset, missing, sign, unit conversion, interval/overflow, coarse counters, partial validity and deterministic summary. Report coverage/quality; no unsupported percentage savings.

## 9. Capture output, phone workflow and comparison deliverables

Prefer existing diagnostics folder/export conventions after inspecting actual scripts. Provide one phone-compatible start command and stop/export command or simple UI capture action; optional guided multi-profile sequence requiring user selection and stable media interval. Capture ID, active marker, bounded duration/timeouts, stale recovery and clean stop, archive checksums. Never force user to edit scripts or require desktop. Include README with exact commands tested, expected output, troubleshooting (permissions, thermal, unplugged, missing counters, stale capture, unsupported metrics). Use app-owned diagnostics storage and safe user export if scoped-storage permissions prevent direct public path.

Minimum archive schema (adapt existing names consistently): manifest.json, raw performance timeline JSONL/CSV, memory samples, battery samples, renderer activation/ownership, relevant sanitized logcat/trace where available, scenario summary JSON, human-readable report and SHA256 manifest. Explicit COMPLETE/INCOMPLETE/FAILED/UNSUPPORTED/INCONCLUSIVE status, sample counts, actual duration, truncation/dropped-log count, measurement availability. Complete raw files sealed at stop; interrupted capture not silently accepted. Avoid massive per-frame text files; bounded histograms/counters plus representative raw samples and exact totals. Provide offline analysis script runnable in CI or accessible from phone workflow, not dependent on proprietary service. Parser validates schema, identities, units, time ordering, scope, activation, completeness and comparable conditions.

Comparison output per device/profile/feed count/scope/route and block: raw and derived metric table with matched-control deltas, absolute PSS/CPU/power and variance, stage times distinguished, requested/effective flags, unsupported/inactive/fallback excluded as wins, owner observation, diagnostic quality and decision status. No score by invented weights. Keep original reference, cross-device profiles and distinct Custom settings. Battery comparison only same physical device/conditions. Report p50/p95/p99 only when sample count and source support it; no fake precision.

## 10. Physical test plan after one APK is built and installed

The owner will perform physical testing; do not claim it done in CI. Provide practical instructions for S22 without PC, one APK with all mobile choices and available shared TV presets. Preserve ability to compare TV choices on phone and eventually mobile choices on TV.

- Screen current/original and every unique named mobile contender at 4 and 8 admitted feeds BOTH, plus one-feed and isolated MAP/TOWER/OFF. Verify counts 2,3,5,6,7 and all scopes via functional/targeted comparable coverage. No need to repeat identical OFF vector if identity/owners equivalent; retain count/scope evidence. No unsupported mixed fixture claimed as decoder failure.
- Same exact APK, source/time/replay segment, selected and actual qualities, 1x, layout, visibility, audio, refresh, network and comparable start temp. Match brightness manually, unplug for battery, wireless ADB/on-device. Record battery state; avoid unrelated background loads without altering app behavior. Controlled 60Hz and 120Hz/adaptive separately where useful, not pooled. Alternate/reverse independent blocks to reduce order/warm-cache effects.
- Initial 120s performance screen. Narrow contenders to meaningful winners or unresolved tradeoffs; at least three independent matched blocks for decision. Targeted 10min stress (not blanket 30min). Energy initially 10min observations, extend only targeted measurement if quantization/variance needs it, cool to comparable start. Keep same actual video quality and elapsed interval, no saving power by stalled frames. Include live smoke/authorized protected playback and orientation, seek, pause, layout, switching.
- When future events available compare popup off/on; separate mobile controller-only Pitwall Cast screen-off battery and thermal from local playback. Preserve current cast functionality; full receiver remediation later.
- Accept only correct activation and feature/DRM/visual/video non-regression; then least repeatable battery drain with meaningful efficiency/performance improvement. If battery differences inside repeatability, inconclusive; use other frozen criteria. If memory, energy and smoothness trade off materially, present to owner. No automatic default promotion. Physical winner may be a TV profile on phone; evidence decides.

## 11. CI discipline and reuse

Owner maximum wait one hour, aim under 30 minutes where feasible. No 1.5x performance benchmark (preserve feature), 2min screens, targeted 10min stress. Reuse exact compatible green evidence from 1015 onward; changed app/diagnostic/instrumentation dependency invalidates affected reuse. Read existing continuation pipeline, do not rebuild unchanged native/host/APK jobs if exact identity permits; rebuild new app where necessary. Build once per exact source/signed bundle, optimize caches and group compatible windows, preserve independent blocks and necessary correctness gates. No cross-APK pooling or repeated 12k-case campaign. Verify activation/owners instead of counting requested flag as success. Explicit statuses for unsupported/inactive/inconclusive. Preflight job dependencies, runtime estimate/worker budget and required scope, identify failures and fix root causes in consolidated batch. Do not waive testing to meet runtime. Revalidate complete sealed units and run only failed/dependent missing work as appropriate. No new build before mobile consolidated source/harness audit and build gate in section 1.

## 12. Completion ledger and what the new chat must deliver

Track J-COM-A, J-MOB-A/B/C, mobile portions of shared J-TV-A/D/G/H/I and exact deferred TV/Cast/events obligations. Start with actual source inventory, not zeroing existing coding. Record each requirement existing-retained/new/partial/blocked/test-only/deferred, file/function/test/commit links and remaining gap. No fabricated completion percent. After substantial consolidated changes audit entire mobile route, settings, effective flags, memory/lifecycle and diagnostic/battery schema plus all affected dependencies.

Deliver:
1. Verified commits on feature branch with all implemented mobile work; no main changes.
2. Exact profile/effective vector and duplicate/alias ledger, original reference preserved.
3. Physical capture instrumentation, tested scripts/export documentation, battery/thermal schema and deterministic parser/qualification tests.
4. Coverage/test ledger, exact command results if actually executed, failures/limitations, optimized CI readiness and pending approval.
5. Simple physical test guide and decision table template for the owner; not a claim of physical improvements.
6. Clear mobile coding/harness completion status, deferred TV-specific work and next step. Continue with TV only after mobile completion checkpoint; do not create unrelated architecture plan or new default. No arbitrary recommendation changes.

End of handover.
