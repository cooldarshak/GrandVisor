# Plan J — Modular HUD rendering, cross-device profiles and physical acceptance

**Date:** 3 December 2026 (IST)
**Repository:** cooldarshak/the predecessor project
**Branch:** feature/architecture-g-rust-stitching
**Revision:** Replacement Plan J, both device menus agreed; duplicate reference entries consolidated; physical decisions pending.
**Status:** Planning only. No application code, CI workflow, build dispatch, release or default changes authorized by this document.
**Supersession:** Earlier Plan J was removed by daabbd9cc5dff56ab672c6aaa06583f92a216945. Do not silently restore its previous mobile recommendations.

## 1. Scope and owner priorities

TCL 55C655 Android TV has visible Track Map/Timing Tower lag and video problems even with one feed. With overlays disabled, multiple feeds can play. Prioritize single-feed smooth video AND smooth accurate HUD, then preserve 1–8 supported feeds with OFF/MAP/TOWER/BOTH scopes. Pitwall Cast from S22 Ultra has laggy map motion on TV receiver; investigate timing and rendering separately. TV battery is irrelevant, but RAM, CPU/GPU, thermal throttling, frame consistency and long-race stability matter. Do not silently reduce video quality, motion rate or feature fidelity.

The owner agreed a common modular foundation and both device menus. After merging Current/Original/Standard, seven TV choices and eight mobile choices are planned, including Custom in each. Both menus are available on both devices. Mobile selection considers actual battery drain, memory, CPU/thermal, visual and video performance. No experimental preset is an approved default. Future one-second overtake popups and other race events must fit this architecture; this TV section defines compatibility and integration contracts, not unconditional authorization to implement future events.

## 2. Preserve existing functionality

- Android 12+, supported ABIs, single and multiple decoder options, Rust HEVC multiview, one player/decoder on the admitted Rust path, Media3, legitimate F1 TV login/entitlement, Widevine and TCL Software DRM ON; no forced decoder/protection route changes. Single-feed passthrough and multifeed Rust are distinct.
- Preserve captions, audio/commentary, qualities, live/replay, seek/pause, existing playback speed options, saved layouts, free/snap, auto-resize, opacity/font/dot size, map/tower move/resize, tower independent height/minimum width 100dp where feasible, phone single-finger map handle, TV DPAD, controls auto-hide and keep-clear behavior.
- Fixed upper-left angled map callout and label relative geometry must remain unchanged. Owner explicitly permits fixed labels/callouts intersecting track lines. No collision avoidance, shifting, rotation, hiding or design changes. Test clipping, presence, diagonal, alignment and motion. Track intersection is informational; correct obsolete research assertions without altering intended UI.
- Preserve protected content restrictions, Google Cast and Pitwall Cast, clear/protected route boundaries and explicit consent. No unauthorized secure capture/readback or DRM bypass. No paid OpenF1. Pit Circle lower priority; preserve, do not rewrite.
- Owner has phone only, no PC. CI builds, phone-run diagnostics; consolidated changes after approval; reuse compatible evidence from 1015 onward. No main merge or release.

## 3. Evidence basis and limitations

Required reading: docs/handovers/PITWALL_POST_1031_COMPLETE_PLAN_I_EVIDENCE_ANALYSIS_AND_DECISION_2026-12-03.md, docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md, docs/PITWALL_BUILD_983_RESEARCH_AND_IMPLEMENTATION_PLAN_2026-11-30.md, docs/PITWALL_B972_R4_CONSOLIDATED_SURFACE_STORAGE_CI_PLAN_2026-12-01.md, docs/PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_12.md, app/src/androidTest/assets/plan_i_variants.json and rust_feed_matrix_variants.json, actual source/test harness and raw archives. Research build 1031 run 47108293590; measured APK source e9067408c9ead367da1d2b1702cac7cfa77fa445, recovery tooling 82e9906d766af82839f0d86d2e1bbcbfd1684fa1. Evidence artifact IDs: 1018 decision 15636027087, screen 15629189429, repeat 15633567844, endurance 15635930938, G0/HUD 15629618232; historical 15707823309; broad 1027 summary 15712125269; focus selection 15714565788; 1031 summary 15722037271, repair 15722732224. Reconstruct comparisons from actual matching windows; local analysis ZIPs are not assumed committed.

Prior audit reported 3589 accepted logical measurement references, 3330 distinct passing keys, 206 focused matched comparisons and 55 full-function qualifying comparisons after excluding permitted label intersection ONLY. These include passthrough, Rust multi and HUD-only; references not all independent. Missing/inactive/unsupported is not zero cost or measured failure. Warm-session peak PSS has starting-state confounds. No emulator proof of actual physical scanout or full GPU/codec attribution.

Prior discussion's TV single-feed BOTH median contrasts across SD576/HD704/FHD1088 50fps (verify original records before using as acceptance baseline):
| Candidate | Peak PSS | CPU | Video throughput | Max gap reduction |
|---|---:|---:|---:|---:|
| GLES + HWUI | +3.1% | -6.3% | +7.3% | +18.3% |
| GLES + Atlas + Instancing + Native | +6.1% | +0.3% | +13.5% | +31.9% |
| Engine + HWUI | +7.3% | -6.1% | +12.6% | +15.3% |
| Native + HWUI | +3.6% | -14.4% | +1.5% | -2.1% |

These are medians across three qualities, not independent repeats. Engine/HWUI regressed at FHD1088. Selective atlas/instancing/Native had high FHD CPU cost; historical 8-feed endurance of hybrid_gles_native reported +22.8% peak PSS, +16.3% ending PSS, -2.6% throughput. Plain GLES + Native (plan_pair_gles_native) is distinct and must not be confused with hybrid_gles_native. No proven universal winner or measured score for new granular hybrid.

## 4. J-TV-A — One modular architecture

Common foundation, NOT an additional settings option. Existing authorized playback/Rust engine -> shared media clock and normalized timing state -> independent map/tower/event consumers -> supported display composition. Reuse existing Kotlin/Android renderers and Rust processing, no new game engine, player, decoder or subscription per overlay. Legacy profile must preserve behavior, including bypassing new scheduling where necessary.

- Retain static circuit/background until actual visual geometry/style/layout changes.
- Moving markers use chosen backend, reusable labels/assets, bounded latest-frame mailbox, common media snapshot; no obsolete-frame backlog.
- Tower retains backgrounds/rows and updates changed regions where supported. Independent surface or Native path as specified.
- Inactive panels do not start or retain unnecessary workers, textures, surfaces, timers or buffers. Shared state stays only for active consumers.
- Shared scheduling and stationary suppression must still react to seeks, flags, layout and live data changes. Preserve visual cadence and fixed callout.
- Composition must preserve clipping, alpha, z-order, controls, captions and future popup visibility; avoid duplicated scene passes and unsafe secure readback.

Audit actual production call sites before coding: TrackMap.kt has static graphics layer/retained foreground; OverlaySpriteRenderer.kt native nodes and GL worker; TvTowerRow.kt dirty-region RenderNodes; HudPanelSurface.kt separate SurfaceControlViewHost. Follow OverlayGlSprites, HudCombinedRawSurface, OverlayHudScheduler, HudMediaClock, PlanIHudResearch, Viewer, Laptop, AppState and receiver routes. Some experimental wiring is test-only. Reuse existing implementation, trace activation, avoid copying instrumentation host into production.

## 5. J-TV-B — Seven TV settings choices after reference consolidation

| ID | Display name | Map | Tower | Exact preset or contract |
|---|---|---|---|---|
| J-TV-00 | Current / Original / Standard | Existing production | Existing production | Shared original selector; exact pre-Plan-J behavior and preferences |
| J-TV-01 | Preferred Granular Hybrid | Retained static circuit, dedicated GLES moving markers, reusable assets | Independent HWUI with retained/dirty updates | Proposed integrated combination; not exact measured preset |
| J-TV-02 | GLES + HWUI | Dedicated GLES | Independently hosted Compose/HWUI | plan_pair_gles_hwui; panelStrategy=4 |
| J-TV-03 | GLES + Atlas + Instancing + Native | GLES + atlas + instancing | Native View/RenderNode | hybrid_gles_native; atlas=true, instancing=true, coordinated=false, fineTower=false |
| J-TV-04 | Optimized Game Engine + HWUI | GLES + atlas + instancing + coordinated scheduling | Independently hosted Compose/HWUI | plan_pair_engine_hwui; panelStrategy=4, fineTower=true requested as tested |
| J-TV-05 | Native + HWUI | Native View/RenderNode | Independently hosted Compose/HWUI | plan_pair_native_hwui; panelStrategy=4 |
| J-TV-07 | Custom Configuration | User-selected supported techniques | User-selected supported techniques | Versioned configuration vector |

J-TV-00 stays default until physical signoff and owner approval. Remove standalone J-TV-06 Standard Compose menu entry; preserve evidence identity and migration alias. Source check: OverlaySpriteRenderer.kt OverlayRendererMode.fromPreference defaults to COMPOSE when absent/invalid; Settings.kt lines 50–54 persists selected overlayRendererMode; TrackMap.kt lines 786–795 and Laptop.kt line 271 route production through hudPanelMode with interaction/layout/opacity conditions. Default backend is Compose, but exact legacy preferences and harness equivalence are not proved identical for every workload. Audit/freeze actual legacy resolution and saved preferences, including preexisting non-Compose choices. Explicit Compose FULL/default-row benchmark vector remains available through Custom if different from legacy. If exact legacy cannot be preserved, retain old APK as external reference and disclose differences. Never falsely label changed behavior original.

J-TV-01 is a proposed distinct granular integration, initially atlas/instancing off unless exact manifest approved otherwise. Use existing static layer/cache and independently paced moving foreground with shared clock and dirty tower. Do not force Android RenderNode into GL or double-compose static layers. Define exact effective flags and distinguish it from J-TV-02 before implementation. If existing GLES/HWUI already implements all proposed techniques, acknowledge equivalence or identify meaningful distinct optimization; do not claim an unmeasured improvement or invent a duplicate engine. Native tower alternative available in Custom. This design detail remains a checkpoint, not an agreed measured winner.

J-TV-02 primary validation candidate for consistent single-feed results, not default. J-TV-03 serious performance challenger with sustained memory concern, preserve exact measured flags. J-TV-04 selective game-engine techniques, not raw game-engine tower; fineTower may be inactive/not applicable with HWUI, report actual activation. J-TV-05 lower CPU fallback, not guaranteed best. Standard Compose retained in evidence and available through Custom, not separate menu.

panelStrategy=4 tower only; 1 each enabled panel independently; 2 combined; 3 map only. HWUI here is SurfaceControlViewHost-backed Compose, not a Native tower or proof of GPU-only work. Map-only/tower-only/off profiles must resolve active components independently; do not allocate a disabled panel merely to match preset name.

## 6. J-TV-C — Settings and cross-device policy

Settings > Advanced > Android TV Rendering, seven named choices in order above, exclusive radio/dropdown. Show requested and actual effective configuration/flags, description, unavailable capability, fallback reason. Apply, Cancel, Restore Original and Restore Last Working Configuration. Optional Reset to Recommended explicitly selects J-TV-02; never automatically promote. Store stable IDs, versioned preferences, atomic migration, unknown-ID recovery. Preserve prior user settings, independent of decoder/quality/layout. No reinstall/rebuild to compare.

All seven TV choices also selectable on phone; all eight mobile choices in section 14 accessible on TV. Identical vectors share canonical implementation; menu names are aliases, not separate engines. Receiver selection independent of sender. Clear device recommendation without forcing device-based exclusions. Actual API/graphics/DRM/layout capability restrictions visible. Touch/DPAD, accessible text, focus, back and remote behavior. Same APK.

Custom controls: map Compose/retained Compose/Native/GLES/game-engine; tower Compose/independent HWUI/Native/supported GLES; map/tower/both-independent/combined surface strategies; individual retained circuit/marker/tower regions; texture atlas; instancing; coordinated scheduler; dirty rows/offscreen row; supported research extras (raw markers/full raw/combined raw, Swappy, ADPF, EGL damage, fine tower). Validate applicability/dependencies. Experimental extras off unless explicitly selected/exact preset; static-only/dots-only/sample-only diagnostics not production. Shared essential media clock cannot be disabled. Save Custom separately, don't mutate named presets. Support previously measured plain GLES+Native, retained Compose+Native, retained Compose+HWUI, native/native, combined HWUI and mobile alternatives without creating unapproved defaults. No unsupported state masquerading as active.

## 7. J-TV-D — Routing, switching and ownership

Use immutable resolved config per scene/receiver generation; no uncontrolled process-wide experiment globals. Thread choices through real production map/tower and receiver. Switching: validate, retain current video clock/player/feeds/quality/layout/DRM, retire old owners, create new generation and wait for valid first draw within bounded timeout; stale callbacks ignored, rollback on failure. If hot switch unsafe, explicit viewer reopen with restored position and notice. No silent decoder/protection change, extra player, leaked worker, duplicate surface, stuck retirement or invisible fallback. Verify playing/paused/seek, overlay toggles, resize, layout, restart, orientation, DPAD, reconnect. Fallback is not candidate PASS.

Retain and audit existing compact HEVC, native arenas, JNI buffers, async storage leases, active-buffer protection, free-only allocator trim, shared scheduling, stationary suppression and dirty rows. Do not count existing M66/M75 savings again. Audit Media3MemoryOwners, SteadyArchiveFreeTrimPolicy, OverlayRasterOwnership, native/relay and graphics owners. Distinguish PSS/RSS, Java/native/graphics, allocator active/free, reserves, external codec/GPU UNKNOWN; no double counting. Preserve startup, seek and buffering targets. Avoid unbounded assets/workers/timers. Fix demonstrated integration gaps rather than duplicate implementation.

## 8. J-TV-E — Pitwall Cast

Native receiver owns profile and effective settings; all unique supported choices from both menus, optional receiver override independent of TV local and phone sender. Control-only phone should retire unnecessary local playback/rendering without disturbing required transport; preserve screen-off control and no unintended background local play. Version/capability negotiate any receiver control changes; older receiver graceful fallback. Preserve authorized protected and clear routes, existing baked capture safety and Google Cast video-only consent. No unauthorized secure capture or receiver deployment.

Separate video timing and rendering. Existing publisher position interval 200ms, tower normally 500ms, full refresh 5s; receiver prediction horizon 600/1200ms, freshness checks. Prior clock displacement ~10.56s exceeds horizon. Recheck sender/receiver media-clock mapping, clock probes, epoch/seek/playback identity, packet age/jitter/order, stale intervals, prediction saturation, actual local draw/presentation. Do not simply increase extrapolation or refresh frequency. Bounded prediction and recovery/full refresh, no fabricated future movement. Keep transport and storage leases bounded. Test S22->TCL, one feed BOTH first, all profiles where supported, MAP/TOWER/OFF, seek/pause/reconnect/controller screen off and targeted 4/8 multifeed route regression. Receiver profile can differ from local TV winner. A smoother renderer cannot fix stale coordinates alone.

## 9. J-TV-F — Future feature compatibility

Reserve independent event overlay layer using normalized existing SignalR timing and shared media clock. No duplicate subscription, new decoder or permanent polling/drawing thread. First proposed overtake popup visible one second, auto-dismiss; explicit event if available, otherwise conservative inference with pit/retirement/lap/penalty/timing correction false-positive guards; do not label rank change as confirmed pass without proof. Bounded queue/dedup by session/epoch, stale expiration, deterministic replay/seek/pause, popup above HUD without covering CC/controls, lightweight Compose or compatible isolated layer, no whole-map/tower invalidation. Event toggle and receiver timestamped optional delivery with backward compatibility. Future fastest laps, pit stops, race control etc can reuse contract. UX/event semantics and full feature implementation approval pending; TV renderer design must accommodate these. Test disabled overhead and enabled burst workload where feature implemented.

## 10. J-TV-G — Validation coverage and CI

All selectable profiles usable with 1–8 feeds where actual route/source admitted, all scopes OFF/MAP/TOWER/BOTH; not claim the full matrix has measured winners. Resolve and deduplicate equivalent vectors before scheduling. Coverage grid explicitly record PASS/FAIL/UNSUPPORTED/INACTIVE/INCONCLUSIVE, reason and provenance. Custom is a vector, test valid representative combos and dependency boundaries rather than infinite Cartesian matrix. OFF shared equivalent paths may reuse evidence only after proving identical activation/owners/route, not blindly duplicate long playback. Single-feed passthrough vs multifeed Rust separate. Preserve multiple-decoder correctness without conflating performance measurements.

| Phase | Required coverage |
|---|---|
| Functional / activation | All named profiles and representative Custom; 1–8 counts and four scopes, short route/lifecycle checks, both phone and TV test guests |
| Single-feed decision priority | Original and explicit Compose through Custom if distinct, all unique fixed contenders, BOTH then MAP/TOWER/OFF; SD576/HD704/FHD1088 as supported, 50fps, 1x |
| Multifeed | 4 and 8 feeds BOTH, MAP/TOWER/OFF where supported; cover 2,3,5,6,7 via functional screen and targeted comparable perf windows, identify missing exact evidence rather than infer winner |
| Switching and retirement | Every preset, switch and back, toggles, layout, seek/pause, failure/rollback, no stale owners |
| Repeats and stress | Narrow strongest qualified contrasts, independent alternating/reversed blocks, 120s screen; targeted 10min stress and memory stability |
| Cast | Receiver profile activation, clock/freshness, one-feed BOTH priority, map/tower/off and targeted multifeed; protocol/security regressions |
| Features | Existing functionality, popup compatibility when implemented, no silent DRM/quality/layout regressions |

Use exact source/APK/fixture/guest/harness dependency IDs. Reuse compatible green 1015+ evidence, no pooling cross-epoch observations, no skipping changed dependent tests; build once per exact required signed bundle. Keep native/JNI/host, unit, minified runtime, critical instrumentation, receiver/security/ownership gates. Benchmark 1x only; preserve other playback speeds. Two-minute screening; no blanket 30-min stress or 1.5x benchmark, 10min targeted stress. Group compatible cases into continuous sessions, independent blocks for decision; avoid repeating previous thousands of trials. CI target under 30min where feasible, owner waiting limit one hour: preflight estimate, worker budget and staged continuation if required, disclose remaining scope; do not waive critical gates or fake runtime. Reuse sealed completed units, repair failed/dependent only. Do not trigger until consolidated coding/audit and approval.

## 11. J-TV-H — Physical testing and diagnostics

Same installable APK on TCL and S22. On TV first test original/standard and all fixed candidates at one feed BOTH. Matched same source, position, quality/fps, layout, software DRM, display/refresh, network, temperature and duration. Test same profile OFF/MAP/TOWER/BOTH. Then 4/8 and intermediate 2,3,5,6,7 as supported; screen first, narrow contenders to avoid huge manual workload. Compare top contenders and original in independent alternating/reversed blocks (propose three, 120s each), targeted 10min stress. Add specific longer evidence only if necessary. For local and Cast independent choices. On phone cross-device compare TV profiles alongside mobile options in section 14; follow mobile battery protocol below. Live smoke and reproducible archive testing, actual authorized protected playback, no forced unsupported route. DPAD, layouts, seek, pause, playback controls and quality check. Keep current/original for recovery.

Capture via phone-run start/stop or guided sequence, wireless ADB/aShell/Bugjaeger; no PC. Bounded duration, stale capture cleanup, no hanging stop. Export manifest/raw hashes, profile requested/effective, APK/source/device/ABI, codec/DRM, route and feed count/qualities/fps, scope, refresh/temp, timings, PSS/RSS, Java/native/graphics/allocator, owner lifetimes, CPU/GC, thermal, video callbacks/latches/unique submits/drops, frame timeline/presentation where accessible, startup/seek/buffer, map freshness/motion/draw/swap, tower update/draw, Cast age/clock/prediction and popup counters. Physical scanout/codec/GPU metrics UNKNOWN where unavailable, not zero. No protected capture bypass. Owner's observed map/tower and video smoothness required in report. Compare baseline, median/P95/end/peak and growth, separate starting memory and cache conditions. Do not call all stage timings physical FPS.

## 12. J-TV-I — Frozen acceptance and promotion

Mandatory: correct requested/effective activation, full features and accurate labels, secure route/quality, no extra decoder on single-decoder path, no crashes/ANRs/blank HUD, no unresolved ownership, no stale/corrupt timing, no regression. Evaluate TV single-feed map/tower motion AND video continuity first; then multifeed scaling, sustained memory, CPU/GC/GPU/thermal and long-race stability. Battery excluded for TV. Cast clock freshness and movement separately. Proposed original Plan I diagnostic guardrails peak PSS <=+5%, video throughput >=-5%, max gap <=+10%, growth <=+10MiB, buffering <=+250ms against matched control; not universal physical release limits, preserve applicable master physical targets. Freeze exact practical thresholds before collecting new evidence, report variance and starting PSS; do not silently waive or change criteria. If candidate does not qualify, retain original. Meaningful repeated gains, no mandatory failure, owner approval before per-device/per-route default change. No fixed untested feed-count auto switching, manual choices always available. All measured and proposed configurations remain distinguished.

## 13. Consolidated work packages and signoff

| Work | Description | Status |
|---|---|---|
| J-TV-A | Source/requirements traceability and modular architecture | Planned |
| J-TV-B | Seven choices, deduplicated presets and legacy reference | Planned |
| J-TV-C | Settings, custom toggles, cross-device/receiver persistence | Planned |
| J-TV-D | Production routing, safe switching, memory and HUD ownership | Planned |
| J-TV-E | Cast receiver profiles and timing investigation | Planned |
| J-TV-F | Future popup compatibility contract | Planned |
| J-TV-G | CI optimization, activation and regression coverage | Planned |
| J-TV-H | Physical cross-device matrix and diagnostics | Planned |
| J-TV-I | Decision and signoff rules | Defined; evidence pending |

Audit all 28 HUD/B972/R4 obligations with actual sources/tests, preserve all previous functions. Work in substantial consolidated batches after approval, no isolated repeated builds. Coding completion separate from CI and physical signoff. Exact granular profile vector needs design/source audit, not presumed independent measured candidate.

## 14. J-MOB-A — Agreed mobile menu and objectives

Settings > Advanced > Mobile Rendering. Eight choices in order, no standalone Standard Compose duplicate. Current/Original/Standard default until physical signoff and owner approval. Both menus accessible on both devices in the same APK.

| ID | Display name | Map | Tower | Exact tested vector or proposed contract |
|---|---|---|---|---|
| J-MOB-00 | Current / Original / Standard | Existing production | Existing production | Alias J-TV-00; preserve device's own original preferences |
| J-MOB-01 | Granular Hybrid | Selective retained circuit/marker work | Lightweight independent changed-region tower | Proposed integration; alias J-TV-01 if effective vector identical |
| J-MOB-02 | Retained Compose | Compose RETAINED foreground | Standard Compose | plan_map_retained; COMPOSE/COMPOSE, foreground=RETAINED |
| J-MOB-03 | GLES + HWUI | Dedicated GLES | Independently hosted Compose/HWUI | Alias J-TV-02; plan_pair_gles_hwui; panelStrategy=4 |
| J-MOB-04 | Game Engine + HWUI | GLES + atlas + instancing + coordinated scheduling | Independently hosted Compose/HWUI | Alias J-TV-04; plan_pair_engine_hwui; panelStrategy=4, fineTower=true requested |
| J-MOB-05 | Compose + HWUI | Compose FULL | Independently hosted Compose/HWUI | plan_pair_compose_hwui; panelStrategy=4 |
| J-MOB-06 | GLES + Atlas + Plain Native | GLES + texture atlas, no instancing | Plain Native tower | plan_pair_atlas_plain; GLES/NATIVE, atlas=true, plainTower=true; other experimental flags off |
| J-MOB-07 | Custom Configuration | User-selected supported renderer and flags | User-selected supported renderer and flags | Shared Custom editor and validated vector J-TV-07 |

Phone visually works well even with eight feeds according to owner; this is minimum non-regression, not a reason to avoid efficiency gains. Improve memory, frame consistency, CPU/GC, heat, battery and future event headroom. No unconditional device-only backend or rebuild to switch. TV J-TV-03 atlas+instancing+Native and J-TV-05 Native+HWUI remain available on phone via TV menu. Mobile J-MOB-06 differs from TV J-TV-03: no instancing and plainTower=true. Retained Compose differs from standard; HWUI is not Native tower.

Define exact granular profile before implementation; reuse existing static caches, shared timing, selective dynamic rendering, dirty tower rows and bounded reusable assets. Aim for demonstrably distinct low-overhead integration, not more layers for their own sake. If J-MOB-01 or J-TV-01 resolves to existing profile for all supported workloads, alias/consolidate rather than invent duplicate. Preserve distinct functionality, disclose further deduplication and seek owner approval of actual final vectors. No claim of improvement until exact combination tested.

## 15. J-COM-A — Canonical registry and duplicate elimination

Seven TV and eight mobile menu choices including merged baseline and Custom per menu. One registry, one implementation, both devices. Preserve explicit Compose reference through Custom when distinct from original. J-TV-06 historical ID remains readable and maps to explicit Compose vector, not blindly to user's saved legacy choice. Preserve all research evidence. Alias GLES/HWUI and Engine/HWUI across menus; common baseline and Custom; granular shared only if identical. Persist one active selection per playback role (local, optional receiver override); two menus cannot have conflicting active configurations. Selecting same canonical preset in either updates active display. Independent device preferences. Restore Original affects rendering only, never account/DRM/quality/layout.

Normalize full effective vector: map/tower backend, foreground, rowOffscreen, panelStrategy, plainMap/plainTower/fullTowerRedraw, atlas, instancing, coordinated, fineTower, raw/full/combined, damage, Swappy, ADPF, clock/lifecycle/surface policy; include route, visibility and device capability. Inactive requested flags not distinct active performance cases. Profiles may differ in BOTH and coincide in MAP/TOWER/OFF. Deduplicate only with proved equivalence and exact evidence identity. Report alias table, actual active flags and cases eliminated. No duplicate engines, workers, decoders or tests because names differ. TV source definitions J-TV-02/03/04/05 have distinct flags. Original Compose equivalence is conditional on real preferences and production path. Granular vs GLES/HWUI remains source/design checkpoint; audit actual hosting, static reuse, scheduling and lifetime before coding. Never create artificial differences solely to keep option count; report verified duplicates before final UI signoff.

## 16. J-MOB-B — Mobile evidence and performance validation

Prior investigation covered 1–8 feed counts, OFF/MAP/TOWER/BOTH, focused four-feed and independent repeat/endurance. Not every exact candidate vector measured at every count. Prior audit reported 940 accepted logical mobile video references excluding HUD-only; not independent runs; rederive counts if used as acceptance evidence. Four-feed 120s SD576 50fps BOTH contrasts against own warm matched controls (prior audit; verify raw report):

| Candidate | Peak PSS | End PSS difference MiB | CPU | Video throughput | Max gap reduction |
|---|---:|---:|---:|---:|---:|
| Retained Compose | -18.4% | -10.9 | +1.7% | +0.8% | +6.6% |
| GLES + HWUI | -23.5% | -9.2 | +9.0% | +0.6% | +18.2% |
| Game Engine + HWUI | -25.5% | -8.4 | +11.2% | +3.0% | +24.5% |
| Compose + HWUI | +0.7% | -15.0 | -3.0% | -3.3% | +4.8% |
| GLES + Atlas + Plain Native | +3.8% | -12.3 | -0.8% | -1.4% | +11.1% |
| Granular Hybrid | Not measured | Not measured | Not measured | Not measured | Not measured |

Five measured candidates passed corrected screening, not physical acceptance. Peak PSS confounded by start. Prior sampled median PSS recheck retained +6.0%, GLES/HWUI +5.2%, Engine/HWUI +1.4%, Compose/HWUI +2.5%; no sustained memory improvement inferred from endpoint alone. Eight-feed repeats atlas map throughput +7.2%, CPU +8.3%, end PSS +1.1%; instanced atlas throughput +4.6%, CPU +11.4%, end -3.8%. Full raw HUD higher RAM and raw tower throughput regression. Raw variants only experimental Custom where supported. Benefits not additive by assumption. Exact winner undecided.

Phone 1–8 feed counts, all four scopes, admitted source only. Primary four/eight-feed BOTH performance screens, one feed and MAP/TOWER/OFF isolation; intermediate counts functional and targeted performance gaps. All unique named TV and mobile presets on both devices. Preserve portrait/landscape, controls/layouts, 60/120Hz adaptive and existing features. Same 1x, 120s screens, independent alternating/reversed matched blocks, targeted 10min stress; reuse compatible green evidence, not another full campaign. Narrow contenders after screen. Measure actual presentation when available, stage times separately, median/P95/peak/end/growth PSS, CPU/GC, thermal and owner observations. Require visual/video non-regression plus repeatable useful efficiency/performance gain. No silent quality reduction; no default promotion from emulator.

## 17. J-MOB-C — Actual battery and thermal testing

Battery drain explicit mobile selection factor; TV battery excluded. CPU/GC/PSS/GPU proxies do not prove battery drain. Prior audit 3493 of 3589 logical PASS references energyDeltaNWh=UNAVAILABLE, 96 absent; no usable direct energy result. Reproduce raw counts as necessary. No verified battery winner or invented saving.

- Bounded opt-in capture on physical S22 via phone-run scripts/app diagnostics. Android BatteryManager remaining energy nWh if supported; otherwise validated charge counter microAh, voltage and signed current integration over monotonic time. Handle unavailable sentinels, missing readings, sign, units, resets, quantization and charging. Report whole-device discharge energy mWh, average power mW, charge mAh and coarse battery percentage separately when supported. No unsupported app-only attribution, no override of battery management, PC or meter requirement.
- Unplug, wireless ADB/on-device capture, comparable battery state/start temperature, same manual brightness/refresh mode (60/120Hz separately when relevant), source/time, quality/fps, audio, network, feeds/scope/layout. Record thermal status, temperature and CPU/GPU/codec frequencies if exposed. Minimize unrelated background workload without changing app semantics. Never pool charging/mismatched display conditions; unchanged coarse counter not zero drain.
- Screen unique candidates first for correctness/smoothness/memory/CPU; qualified candidates vs original at representative 4/8 BOTH, one feed/isolation if useful. Three independent alternating/reversed matched blocks initially 10min each for energy, longer targeted only if noise/quantization requires. Match temperature and actual playback quality; no stalling to save power. Measure popup off/on and controller-only Pitwall Cast screen-off separately when applicable.
- Report individual block and median energy/power, variability, thermal and smoothness. Among candidates passing mandatory functional/video/visual non-regression, prefer least reproducible battery drain with meaningful efficiency or performance improvement. If indistinguishable within repeatability, classify inconclusive and use other frozen criteria. Meaningful tradeoff requires owner approval, no shifting criteria after results. CI checks parsing/capture, physical phone proves energy.

## 18. Consolidated implementation and acceptance ledger

| Work package | Scope | Status |
|---|---|---|
| J-COM-A | Shared canonical registry, aliases, no duplicate options/workloads | Planned |
| J-MOB-A | Eight mobile choices, cross-device settings and exact baseline | Planned |
| J-MOB-B | Mobile routing, memory, multifeed performance | Planned |
| J-MOB-C | Battery/thermal capture, physical comparison and decision | Planned |
| J-TV-A through J-TV-I | TV, Cast, modular architecture, future overlay compatibility and validation | Planned / rules defined |

Both menus available on both devices. One shared implementation and one APK. Physical tests decide separately for mobile, TV local and Cast receiver. Keep original/manual selection. Future event compatibility per section 9; overtake UX and separate feature scope approval remain required. Documentation only; no coding/test execution/new build/default change authorized by this commit. Approval before implementation; no main merge.

End of updated Plan J.

## Approved mobile production policy after physical comparison

Mobile production default: J-MOB-03 (GLES map, HWUI tower, existing fixed vector). The user approved this selection. All other profiles remain available through Diagnostics > Developer rendering experiments (off at restart), including local cross-device research vectors. Turning developer mode off restores 03. Normal settings show a read-only production renderer; the full seven-renderer benchmark is a developer-only action. Individual diagnostics remain available. Phone and TV renderer preferences use independent device namespaces, including saved custom and last-working vectors. TV keeps its existing profile menu, saved choice and activation policy until physical testing determines its preferred renderer. Do not infer a TV winner from phone measurements. Rust is always requested on both device classes; no alternate processing-engine setting is offered, while runtime admission and automatic safety/compatibility fallbacks remain intact. No changes to the decoder-mode options, DRM, captions, audio, layout customisation or casting behaviour are intended.
