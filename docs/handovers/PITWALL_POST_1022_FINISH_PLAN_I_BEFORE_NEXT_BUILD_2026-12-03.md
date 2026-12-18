# Pitwall: post-Build 1022 handover — complete Plan I implementation BEFORE the next build

**Date:** 3 December 2026 (IST)
**Repository:** `cooldarshak/the predecessor project`
**Branch:** `feature/architecture-g-rust-stitching`
**Latest measured green baseline:** Build 1022, run 47034059187, SHA `bde0548f2e4c7fcf2b25de7301df731d4d10cf63`.
**Latest engineering HEAD before this documentation-only handover:** `e1551da958de7c57daa88a53b90a3ab10486c8cc`.
**Status:** Plan I is approved and partially implemented; green pilot verified. Full implementation, evidence closure, physical acceptance and architecture decision are NOT complete. No build is dispatched by creating this handover.

## 1. Read this as my instruction to the new chat

Read this entire file, the attached original Plan I, every relevant referenced plan/handover, actual branch source, tests, CI workflow and exact artifacts. Continue the existing work; do not restart architecture research or write another plan instead of completing it.

I authorize you to **finish Plan I 100% from the implementation/coding and executable validation-harness perspective first, in consolidated substantial changes. Only after that is complete may you trigger the next build.** Do not dispatch an intermediate pilot, partial implementation, speculative repair or full repeat of previous green CI merely to check progress. Before that single consolidated dispatch, complete all feasible local/host checks, inspect the whole dependency graph, verify actual coverage and calculate the outstanding work after evidence reuse. If compilation or physical-device execution cannot be performed locally, be explicit: those are subsequent validation gates, not excuses to call missing implementation complete.

Do not confuse implementation completion with evidence completion or physical sign-off. The next build exists to collect outstanding evidence and validate the completed implementation. All three must eventually be tracked separately. Some real hardware and entitlement-dependent evidence necessarily requires owner assistance. Prepare working tests and diagnostics for those cases before dispatch; mark unavailable device execution explicitly rather than claiming it happened.

I have already approved Plan I. Do not repeatedly request permission for its outstanding coding work, ask me to repeat information I already gave, or stop after trivial isolated edits. No main merge, release, installable publication, production renderer/default switch, rebrand or unrelated refactor without separate approval. Rust is the intended production stitching default eventually; this instruction authorizes Rust-only performance research, not an automatic production default change.

**The maximum acceptable wait for a new CI run is approximately 60 minutes.** Finish the implementation and reuse strategy first. Before dispatch show the actual residual workload, measured scheduling and critical path, including queue, boot, artifact restore, compilation only if needed and reporting. Do not secretly run a four-hour campaign or claim a one-hour guarantee from runner estimates. If the complete residual evidence cannot mathematically fit, implement a bounded, resumable, explicitly inventoried tranche using safe evidence reuse and provide an exact outstanding ledger. Do not silently remove scenarios or change protocols again to force a green result. A tranche is not full evidence completion; if genuinely impossible within the approved budget, state the concrete blocker and the available choices. Do not spend money on extra runners or paid services without permission. Do not repeatedly launch new runs. Never start another build before the complete coding work is finished.

Owner workflow: phone only, no PC, non-coder/business analyst. Use GitHub/connected tools for commits and CI. Give concise phone-readable summaries and detailed traceable files; do substantial work, not frequent 2–3% progress stops. Preserve exact evidence and explain limitations. Do not promise asynchronous work you cannot perform.

## 2. Governing documents and authority

Read the actual files, not only historical summaries:
- `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` (sole consolidated governing plan; update alongside code and tests when needed).
- `docs/PITWALL_BUILD_983_RESEARCH_AND_IMPLEMENTATION_PLAN_2026-11-30.md`
- `docs/PITWALL_B972_R4_CONSOLIDATED_SURFACE_STORAGE_CI_PLAN_2026-12-01.md`
- `docs/handovers/PITWALL_POST_1018_COMBINED_EVIDENCE_DEEP_DIVE_AND_ARCHITECTURE_DECISION_2026-12-02.md` (detailed historical artifact provenance and full investigation).
- `docs/handovers/PITWALL_EXACT_SOURCE_CI_CONTINUATION_2026-12-02.md`
- `docs/handovers/PITWALL_PLAN_I_EXECUTION_STAGE_A_2026-12-03.md`
- `docs/handovers/PITWALL_PLAN_I_CAMPAIGN_EXECUTION_2026-12-03.md`
- `docs/handovers/PITWALL_PLAN_I_CONTINUOUS_RUST_CI_2026-12-03.md`
- Original owner-approved attachment `PITWALL_PLAN_I_2026-12-03.md`, 40,245 bytes, SHA-256 `5d7dfc4e19a363d79a7d106393e973d6ba59302f68ad696c64bb4bbd9fac0b09`. This original attachment was available in the preceding conversation/project and is NOT a tracked repository file at the pre-handover HEAD. Retrieve the original attachment if available; this handover reproduces its essential workstreams/acceptance obligations and the later approved changes so that work does not depend on recalling a chat.

The older post-1018 read-only authorization was superseded by the owner's explicit approval to execute and finish Plan I. This handover supersedes older *research workload duration, feed count, speed, and scheduling instructions only as explicitly listed below*. It does not waive functionality, correctness, provenance, physical acceptance or release governance.

## 3. User-approved decisions made in this conversation (do not reverse them)

1. Initial proposed 14,934-case exhaustive campaign was far too slow. Owner said: test **1, 4 and 8 feeds only, ditch the others**. New performance runs exclude 2/3/5/6/7. Keep zero-video HUD isolation, preserve existing application support for all 1–8 counts, and retain prior intermediate-feed evidence. Never remove app features to reduce test inventory.
2. Owner proposed four jobs: A Map+Tower, B Map-only, C Tower-only, D neither; each runs 1 then 4 then 8 feeds. Owner also proposed one continuous job switching scopes/feed counts. Adopt continuous benchmark sessions as the foundation. Combine compatible combinations, not measurements with different meanings. Use one emulator and one installation per worker; one player/single decoder for each fixed geometry/source rate/quality, toggling HUD scopes/renderers in process. Changing coded geometry/feed count may require full retirement/reconfiguration; prove no overlapping decoders. Reuse static timing data and bounded caches. Cold-start, independent matched blocks, resource-retirement and stress measurements must remain appropriately independent. Avoid false per-window attribution of shared session startup/terminal PSS.
3. Test **Rust only** for multifeed performance. 1 feed is a direct single-source passthrough, not artificial Rust stitching. 4/8 feeds must prove real Rust composition, native fragment delivery and single decoder/player. Reject JVM/Kotlin stitching fallback. Kotlin Android UI and existing alternative decoder feature remain. Existing correctness tests of alternative routes and historical JVM comparison are not a new competing performance matrix.
4. Owner explicitly shortened new stress tests from 10 minutes to **2 minutes**. Owner then explicitly removed **1.5x playback** from new research: **1x only**. Current short-v1 protocol: 10-second measured 1x screen/repeat window; 120-second measured 1x stress with 20 seeks and 20 memory samples, not two 60-second phases. Six independent counterbalanced repeat blocks retained. The 10-second screen/repeat choice was made in the implementation to reduce runtime; verify its statistical sufficiency and retain longer historical evidence. No false long-duration thermal or slow-leak claims from 2 minutes. Original 100-seek/10-minute/dual-speed and cross-route/thermal gates are historical or distinct inherited requirements; preserve their existing evidence and explicitly identify any still-unproven long-duration/cycle condition, rather than silently representing short stress as equivalent. Do not add new 1.5x performance tests. Do not remove speed functionality.
5. Owner asked why Test and build debug APK, Native kernel/host regression/browser and other green jobs run every time. Reuse individually green work **from Build 1015 onward**, not just whole green runs. Compare actual dependency bytes/commands, signed artifact, fixtures, test protocol and raw measurements; rerun only changed, failed, skipped, missing and dependent work. Use old evidence whenever genuinely compatible; never fake equivalence. A new AndroidTest APK does not automatically require rebuilding unchanged application/native/fixture components. Improve split artifact reuse where practical. Current cross-run reuse is implemented but not yet executed on Actions. Finish it before another dispatch.
6. Preserve 122 renderer configurations, all six required priority families, all 26 previously inconclusive candidates, seven historically missing endurance comparisons, and all 28 requirements. Pit Circle lowest priority. No new paid infrastructure. Owner's most recent request is finish Plan I before triggering another build.

## 4. Original problems and non-negotiable application requirements

Pitwall F1 TV (repo remains the predecessor project). Original primary bottleneck: one feed + map/tower on TCL Android TV is slow; motion/labels and tower updates not smooth. Also multi-feed video slowdown, RAM/graphics memory growth, startup, seeks, high refresh, Cast performance, resource ownership and all previously documented regressions. Do not assume compact multi-feed stitching fixes single-feed HUD lag. Analyze video-only and HUD contention separately before integration.

Devices: Samsung Galaxy S22 Ultra, 60 Hz/adaptive120 (verify actual current Android and modes); TCL 55C655 Android TV 12, low-RAM class approximately 2GB, software DRM ON. Android API31 minimum and API36 compatibility. Emulator SwiftShader/software guest is NOT the physical phone or TV; no protected hardware or physical display inference from it.

Architecture G: legitimate F1 TV login/entitlement and Widevine preserved. Primary pipeline F1 CDN/OkHttp → native bounded inputs → Rust HEVC/CMAF stitching → native bounded output/JNI DirectByteBuffer → Media3 → one Widevine session/MediaCodec decoder/output surface. One decoder/player for actual multifeed route; single-source passthrough when appropriate. No proprietary SDK or paid OpenF1. Preserve multiple-decoder alternative, software DRM toggle, manual per-feed available quality, audio/commentary, captions (including size/background), layouts/presets, free/snap/auto-resize, overlay geometry/opacity/sizes, scroll/DPAD, accessibility, Cast and Pitwall Cast. Preserve phone/TV parity, no background local playback, controller-only Cast behavior, screen-off/reconnect, no protected readback. No unapproved local extra encoder/decoder, mandatory heavy game engine, Vulkan rewrite, vendor hacks or quality downgrades. Clear authorized synthetic fixtures in CI; protected real playback only with legitimate entitlement.

Retain signed-off legacy functionality and test gates, including G0, M66/M75, HUD/B972/R4. Earlier Build 951/956 green baselines remain history; current measured research baseline is 1022, not a release baseline. Original physical memory figures: Build 913 PSS 564.6 MiB/graphics 226.9; 919 671.6/302.9; 921 731.1/355.7. That +166.5 MiB PSS/+128.8 MiB graphics regression needs explanation with owner-based measurement, not merely guessed source attribution. Historical symptoms include buffer queue backpressure, updateTexImage, frame deadlines, decoder drops, retained large arrays, memory/graphics churn, TV multifeed slowness, map movement/label desync, and Cast buffering. Preserve all other functional requirements from historical plans.

## 5. Build lineage and exact state

| Build | Run ID | Workflow commit | Outcome and disposition |
|---|---:|---|---|
| 1015 | 46889432032 | a60078073ee42600a95c57f1025ed21a8e3f3fca | 111 success, 3 fail, 7 skipped. Original measured APK; most G0/HUD/native/M66/M75/screen work green. |
| 1016 | 46919496089 | b4ecce55a02e67075d0049370a4cb120f637015e | Failed continuation contract assertions; no new accepted benchmark evidence. |
| 1017 | 46922251675 | d1159e0a03edab0ddb38d8f30ebb5ef65bd8e112 | 1 success/2 fail/22 skipped; recovered seven complete shards; reject incomplete matched group. |
| 1018 | 46925122143 | d08ca00aab533766e6e96008819e459cee1957f4 | GREEN: 75 success/15 skipped. Final combined 954-case original-source evidence. |
| 1019 | 47020821406 | 18e4e34ab9c648b5bdc32da8762429553884684c | CANCELLED, not green. Latest full inventory 53 success/25 skipped/1 cancelled/1 failure. Recover complete green Stage A groups, independently verify raw evidence and no double counting. |
| 1020 | 47026792152 | 41a1d66cd4742aec824ab1b9118c3f8e03c65077 | Failed coordinated-change/host regression preflight (Android compilation not reached); M66/M75 and admission green. No completed full campaign. |
| Scope commit (no build) | — | 566fa467eee6ac9bfb3257451f89ac1f752654b9 | Reduced fresh feed matrix to 1/4/8. |
| 1021 | 47032554218 | c8d286f03cd4bf6c188043b119542a2992857e07 | Native/host and admission green; AndroidTest Kotlin compile failed (missing opening quote in foreground/rowOffscreen logging). |
| 1022 | 47034059187 | bde0548f2e4c7fcf2b25de7301df731d4d10cf63 | GREEN pilot: 16 successful, 28 intentionally skipped, zero failed. Compile issue fixed, short-v1 1x-only and stress pilot executed. |
| Reuse commit (no build) | — | e1551da958de7c57daa88a53b90a3ab10486c8cc | 9 files, dependency-aware cross-run reuse, 336/336 host tests passed; actual Actions reuse execution still unverified. |
| This handover | — | documentation-only successor of e1551da | No workflow dispatch. Check actual HEAD on resumption. |

Run URL format: prior repository actions/runs/<run-id>.
Latest green pilot: prior repository actions/runs/47034059187
Latest engineering commit: prior repository commit/e1551da958de7c57daa88a53b90a3ab10486c8cc

### 5.1 Original canonical 1015–1018 evidence

954 unique accepted measurements = 562 screen + 352 adaptive + 40 endurance. Screen 472 fully active and 90 partial/unsupported. 559/562 screen cases reused; final 3-case matched group re-executed. 88 renderer/profile coverage rows, 26 inconclusive decisions, 19 paired endurance and seven missing. 854 RUST and 100 single-source passthrough; all accepted one decoder/player and tracked terminal owners zero. Old data are dual-speed; preserve 1x metrics and label historical 1.5x evidence, do not count two speeds as two independent cases. Historical G0/HUD/host evidence separate. 47 G0 logical shards, 27 worker jobs; standalone HUD deep 60 jobs. Original measured SHA always a60078073ee42600a95c57f1025ed21a8e3f3fca; final tooling d08ca00aab533766e6e96008819e459cee1957f4.

Original encrypted inner bundle SHA256 ee0534b24165fb2aa525c19a2ce16c5513a6a7c59554670c8eb9cae832a85457; debug APK 42c1aa825a57a600e4b26ea41276c9a272d110cd08e9f208535e4aafc560df9b; tests fb988383b21aedc9221d00d19915834004a396fa23d2cf3c2ca98ec26b4e20e1; benchmark 1a60a2f0b01aa8404721b8d1bd7564d750639de2b4f3252f2c90f8c5dcf6068d. Original encrypted artifact 15609087289 (1015), continued copy 15629393528 (1018); exact historical digests and original job lineage in post-1018 handover.

| 1018 canonical artifact | ID | Outer ZIP SHA-256 |
|---|---:|---|
| Decision | 15636027087 | ddcaf5631971e99b00bcd42e5d3cefd26631cf76e3dc3300dd27fc94d0cf74fc |
| Screen | 15629189429 | f71f938ac600373bef98aa10c8d275a1890a38977419422313d770851f55ad69 |
| Adaptive | 15633567844 | 150959484d3985a561584d0ed272b30848ab6bed042fc79477769a0275e06194 |
| Endurance | 15635930938 | 975730fcb837c9c7bed019191da13cd53a6c13d06c1bcd72d97e3de2baa7c288 |

Additional archives: raw screen 15628599228; G0/HUD 15629618232; combined 15623447425; checkpoint 15628767817; original HUD/provenance 15629228771; original native ASAN/browser 15608179830; ABI 15606194296; M75 15609806956; M66 15608454368. Reuse M66/M75 newer green 1020 candidates 15681861235 and 15681824319 only after verifying correct artifact names, exact dependency closure and hashes. No reliance on expired URLs. Obtain immutable artifact IDs through Actions API and verify digests; preserve original provenance before expiry.

26 inconclusive flags (overlapping, not counts of distinct cases): smoothness variability 26, throughput variability 22, endurance review 19, PSS variability 18, cross workload 10, retired regression 10, gap regression 9, peak PSS regression 8, missing endurance 7, growth 7, throughput regression 3, buffering 1. All 20 earlier cross probes had >5% throughput regression. Seven missing endurance: phone1 native/engine; phone4 hybrid_compose_native/hybrid_native_compose; TV1 native; TV4 native/engine (SD50). Do not confuse original 7-feed emulator transport failure with proven OOM. Inspect all individual flags, block deltas, actual activation and raw logs; no aggregate-score winner.

### 5.2 Build 1019 Stage A

Exact original APK, no production change. Priority 1-feed TV SD25/SD50 with all compatible original scopes and variants: 226 cases/46 groups; seven missing endurance pairs: 14 cases/7 groups; total planned 240/53 groups. Old longer protocol. Retrieve all surviving complete green shards from run 47020821406; do NOT assert the planned 240 all passed. Reconcile both failed/cancelled and already accepted work, original source hashes, whole groups, raw files and phase contract. Do not re-run all merely because overall run cancelled.

### 5.3 Build 1022 exact pilot evidence (independently verified during this handover)

Downloaded report artifact 15687106932, archive SHA256 `592c7eb0819737585b30b454e61f80124b83708d4ff17e3e0e0c57d06b300822`. Verified actual downloaded ZIP digest. Contains summary.json, 3,348,093 bytes. Report: planned 108, PASS 108, errors [], active combination 34, active reference 74, unique continuous observations 84, unique passed observations 108. Source bde0548f..., mode campaign-pilot, short-v1, qualification RESEARCH_ONLY, architecture_decision NOT_READY, physical NOT_ESTABLISHED, apk_publication false. All 28 requirement values still REVALIDATION_AND_PHYSICAL_ACCEPTANCE_REQUIRED. No claim that the 108-case report proves any renderer superior or every test type is implemented.

Exact inner bundle SHA256: `cda7a9fb302f03f9518ee1983a683f38db9303775d99df95a21280c5c5727230`.
APK SHA256:
- debug `9455cd2b3611193ff130292e2d633b4c286d2da41e7062b22ca99cc62c231a41`
- tests `faed62d8b33b773d2d519fc4ea92116dc0b7d91da585633549d10c20777948e4`
- benchmark `6d7b668e11b38d67f19c7ab0c962edb0f1a6fe985e0fdf02c73f730ab01a0489`

| Artifact (1022) | ID |
|---|---:|
| g0-encrypted-stage-47034059187-1 | 15685598141 |
| plan-i-v2-selection | 15686207377 |
| plan-i-v2-report | 15687106932 |
| phone31 pilot25 worker | 15687360427 |
| phone31 pilot50 worker | 15686296466 |
| phone31 pilot stress worker | 15686516903 |
| tv31-lowram pilot25 worker | 15687445317 |
| tv31-lowram pilot50 worker | 15685569983 |
| tv31-lowram pilot stress worker | 15687855984 |
| g0-worker-phone31-g0critical-w01 | 15684893977 |
| g0-worker-phone31-g0critical-w02 | 15686124194 |
| g0-worker-phone36-g0critical-w01 | 15686470850 |
| g0-worker-tv31-lowram-g0critical-w01 | 15686365536 |
| g0-worker-tv31-lowram-g0critical-w02 | 15685838317 |
| pitwall-native-kernel-checks | 15684477790 |
| the predecessor project-custom-unit-test-reports | 15685648111 |
| pitwall-gradle-task-timings | 15686370530 |
| architecture-g0-apk-symbols | 15686037416 |
| architecture-g0-host-abi | 15685381485 |
| android12-source-audit-full | 15685513280 |
| the predecessor project-hevc-output-parameter-validation | 15685318606 |
| pitwall-apk-footprint-audit | 15686127035 |
| pitwall-full-scene-hevc | 15685791587 |
| pitwall-cast-layout-receiver | 15685538142 |

Bundle outer ZIP SHA256 825649f9fd91150a92c82c39956a2f616e080be3186a02ba200d9c712f537233; selection outer ZIP bd2543689335cf201e314403acd7ddeb1d4580d9b3c0fbf2f7ebab9d2558f3fd. Native outer ZIP 58882a9c0365f3867e8808e9437ed76ae4a1d0c19a3bc05efbd60428fd5410a5. All 24 artifacts unexpired at handover. Report ZIP independently verified; other raw pilot archives still need download/reparse. Use API to retrieve and verify full artifact digest inventory. Build job ID 144005741059, native 144005741405, admission 144005741507, campaign prepare 144014671129, final report 144021343840. APK job took approximately 17 min wall clock (created 04:16:57 UTC, completed 04:33:47 UTC). Verify all exact job/step durations and actual campaign wall time; don't infer from one job. All five critical jobs and all six pilot workers passed. Pilot only; never call it full Plan I.

## 6. Current source and implementation audit

Start with current actual branch, not the old checkout or earlier assistant claims. Verify tree/blob hashes. Relevant files:
- `.github/workflows/android-debug-apk.yml`
- `scripts/plan_i.py` (Stage A exact old source, pinned artifact IDs, historical variants and matrix)
- `scripts/plan_i_campaign.py` (schema4 short-v1 full/pilot inventory, scheduling, HUD trace and raw report)
- `scripts/plan_i_continuous.py` (warm session inventory, state windows, seal/parser/runner)
- `scripts/plan_i_reuse.py` (cross-run selection/recovery)
- `scripts/rust_feed_benchmark.py`, `ci_resume.py`, `ci_workers.py`, `ci_adaptive.py`, `emulator_shards.py`, `hud_deep_proof.py`, `architecture_g0_stage.py`, `pitwall_change_contract.py` and associated test scripts.
- `app/src/androidTest/java/app/the predecessor project/OverlayProductionComparisonAndroidTest.kt`, `RustFeedBenchmarkFixture.kt`, `app/src/androidTest/assets/plan_i_variants.json`.
- `app/src/main/java/app/the predecessor project/PlanIHudResearch.kt`, `OverlayPerformanceProbe.kt`, `OverlaySpriteRenderer.kt`, `TrackMap.kt`, `TvTowerRow.kt`, `OverlayRawMarkerView.kt`, `HudMediaClock.kt`, independent/combined panel and graphics owner classes; inspect actual production ViewerLayers and all downstream capture/receiver/storage/network/player paths.
- Actual native `native/architecture-g/`, Kotlin JNI/session/Media3 route, archive cache, memory and cast sources, synthetic fixture generators and tooling, prior acceptance tests. Enumerate by tree, follow references, not just these filenames.

Implemented 122 named variants (44 legacy +78 additional), 80 ordered compatible family pairs and 20 incompatible shared-GLES combinations documented. This is a scheduled inventory, not proof every variant activates. Warm runner supports up to 24 unique HUD states per source geometry, with explicit per-window begin/end/transition markers, previous HUD worker/raster/GPU retirement barrier, one live decoder, shared offline timing, bounded trace and raw seals. Distinguish warm cached playback route verified from live publication each phase; cold start/terminal belong to whole lifetime. New 1x short protocol and older dual-speed protocol have separate validation. Earlier build compile failures were fixed; 1022 is actual green proof for representative pilot paths. Current reuse changes passed 336 host tests, not Actions execution yet.

### Concrete implementation gaps seen in current source (must address, not just document)

- Full campaign report currently assigns every requirement the same pending status and architecture_decision NOT_READY, and matched qualification counts active cases rather than calculating comparative guardrails/deltas. Implement requirement-specific ledger, matched numerical analysis, uncertainty, regression checks and decision prerequisites. Do not replace placeholders with automatic PASS. Include original 26 and seven missing comparisons.
- Current cross-run reuse is conservative whole-APK/whole-worker restoration. It searches from 1015, verifies source allowlist, step contracts, original job and artifact identities, encrypted manifest, exact worker raw logs. But **matching worker artifact names and exact group/session inventories alone will not automatically reuse pilot measurements in the full campaign**, since pilot IDs/grouping differ. Nor does it directly consume all historical case-level metrics across old/new protocols. Implement canonical workload/observation keys, compatible-metric reuse and complete matched-group/session reuse across worker repacking, source/test/measurement versions, retaining original observation identity. Never relabel old evidence as fresh. Exact same worker retries should avoid emulator boot where possible. Ensure reuse can traverse provenance chains safely and not use a skipped/reused job as an unproven fresh pass. Recover 1019 valid partials. Audit current restore/report path and original vs tooling SHA propagation. Unknown changes, expired/corrupt/missing artifacts force fresh work or explicit blocker.
- Current APK reuse requires all build inputs (including test Kotlin) unchanged; it can skip full build when reusing 1022 if compatible. For new implementation requiring changed test APK, audit split application/test/benchmark APK build inputs; reuse unchanged components and green host/native/browser/M66/M75, signed upgrade and fixtures where dependency closure proves it. Don't edit production only to make reuse harder. Preserve exact signing, ABI, test install compatibility and secure encrypted stage; no secrets exposed. Fresh host regression for changed scripts/commands is legitimate; don't skip new tests merely because native code unchanged.
- Current full matrix is limited to supported uniform SD57625/50, HD70450, FHD1088 50 up to 4 feeds; higher-quality 25fps and mixed manual qualities, idle no-HUD no-video reference, independent per-panel feature-mask interactions, physical supported flags, real source/rate/refresh and comprehensive functional scenarios are incomplete. Add missing feasible fixture/test support with exact limits; no fabricated resolution or silent fallback. Keep no-video/map/tower/both, video off/map/tower/both, 1/4/8, 25/50. Explicitly inventory incompatibility and unsupported/blocked hardware; no pointless permutations that are truly identical (prove equivalence, do not infer).
- Ensure all six priorities and every compatible ordered family/host combination, actual feature activation, pure/optimized/direct/native/retained/combined/independent attribution, label and field parity, and matched cold/steady/stress protocols. New trace currently gives stage/draw/submit/media-time proxies, not complete actual motion/event-to-visible/physical scanout. Implement complete instrumentation feasible with public APIs, bounded data, calibrated overhead, explicit UNAVAILABLE for unavailable fields.
- Audit transitive nested ViewerLayers revision and completed baked capture, actual CAF receiver draw ACK/real network outage rather than synthetic fake acceptance; these were historical outstanding risks, do not assume fixed without checking actual current code.
- Ensure all viable candidates beyond predeclared 167 have predeclared repeat/stress qualification or explicit nonpromotion/unsupported evidence. Don't hide omitted repeat workloads behind selection. Treat short 2-minute evidence appropriately; do not claim ten-minute thermal/slow-leak proof. Preserve previous long runs and distinct inherited cross-route requirements. Use historical data to narrow only redundant execution, not required coverage.
- Verify real per-phase raw logs, phase durations, real changes, owner retirements, fallback and source route. Audit parser before build: rejects missing/extra phases, incomplete sessions, duplicate IDs, stale counters, unsupported features, transport errors, fake activation. Check raw producer segment qualification of cached warm sessions and one-source passthrough. Check report completeness and actual Android tests not just static string assertions.
- Source dependencies and CI tests must be robust: update sole consolidated plan and tests in same atomic code commit as required by change contract. Run entire host suite (336 last count, recompute after new tests), targeted tests, Python syntax, YAML/Actions syntax/dependency DAG/conditional output/artifact/permission/retry audit, available local compilation; do not weaken old tests merely to get green. Reconcile legacy workflow behavior, release guards, exact original continuation and stage A. No dispatch until all feasible coding is complete.

## 7. Remaining Plan I workstreams — finish all, in order

| ID | Mandatory implementation and evidence output |
|---|---|
| I-01 | Exact source, APK, fixture, artifact and original/continued/reused run audit; canonical coverage ledger. |
| I-02 | Recover every missing/partial/unsupported evaluation; all 26 and seven missing endurance tracked; distinguish unavailable capability/fallback/test defect/application defect. |
| I-03 | Track map retained static/dynamic/event separation, smooth motion/labels, visual parity and actual stage metrics. |
| I-04 | Timing tower dirty visible rows/cells, cached assets, correct field updates, idle/scroll/reorder/focus, latency proof. |
| I-05 | All six priority and compatible ordered renderer/surface host configurations, activation and matched comparisons. |
| I-06 | GPU/ADPF/Swappy/damage/instancing/coordinator feature ON/OFF and interactions, actual activation, safe fallback. |
| I-07 | Complete approved 0/1/4/8 HUD/video coverage, quality/rate/refresh/routes and legacy functionality. |
| I-08 | Accurate bounded stage/owner/frame/motion/memory/CPU/GPU/thermal/latency metrics; actual vs proxy separation. |
| I-09 | Individual source/test/activation/result/physical/rollback status for all 28 requirement IDs. |
| I-10 | Matched six-block repeat and 2-minute 1x stress, seeks, ownership and memory; older long-run data separate. |
| I-11 | Dependency-aware reuse, exact source/metric provenance, optimized scheduling and combined evidence, fail-closed final report. |
| I-12 | Physical diagnostics/acceptance harness and conditional decision, no promotion without owner approval. |

Do I-01/I-08 audit first, I-02 through I-06 consolidated wiring and correctness, then I-07 priority TV/phone and matrix, I-09/I-10, I-11 throughout, I-12 prepare diagnostics before build and execute physical later. For every workstream distinguish IMPLEMENTED, HOST_VERIFIED, CI_VERIFIED, PHYSICAL_REQUIRED, BLOCKED, MISSING. Use a machine-readable requirement-to-test-to-result manifest, not invented percentages. Completion of code means executable paths/tests/reporting, not a list of TODOs or placeholder status.

### Renderer priority (not a proven ranking)

| Priority | Track Map | Timing Tower |
|---|---|---|
| 1 | GLES dedicated rendering thread | Native + RenderNode |
| 2 | GPU texture atlas | Independent HWUI rendering |
| 3 | Plain Native View | Plain Native View |
| 4 | Game-engine-style lightweight rendering | Game-engine-style lightweight rendering |
| 5 | Optimized Compose | Optimized Compose |
| 6 | Hybrid combinations | Hybrid combinations |

Unmodified Compose remains same-style control. Pure GLES2, atlas, GLES3 instanced, TextureView vs independent SurfaceView, retained HWUI, raw marker/row vs full raw, combined HWUI/raw vs independent, shared/independent clocks and all ordered pairs (both orientations). No importing a heavy engine. Separate true independent producer from embedded TextureView; surface creation not proof of HWC composition. Map/tower both isolated and combined. Full compatible feature masks, including isolated and combined atlas/instancing/damage/Swappy/ADPF/coordinator/fine/dirty; explicitly list invalid shared-GL combinations and reason. Swappy pin androidx.games:games-frame-pacing:2.1.3; no second Media3 pacing loop. EGL damage needs actual buffer-age/partial/swap damage, old/new bounds and age-zero/full fallback. ADPF actual hint owner thread/session and duration, safe close, actual activation; do not fake capabilities or counters. Compare only otherwise matched backends and workloads.

Map static geometry/circuit/unchanged flags cache keyed by circuit/size/density/style/revision; dynamic dots, colors, labels, callouts/flags update only required work. Latest-only bounded snapshot and common authoritative media clock, pause/seek/reconnect/out-of-order handling. No per-frame full bitmap/static upload, no unbounded arrays/cache. Test OFF/static only/dots only/dots+labels/dynamic flags/full/retained full. Correct diagonal callout never straight, constant arrow size, abbreviation below underline on left and never on track line, label follows dot smoothly, no flicker/jitter/overlap, inside/outside turns; crowded packs/overtakes/flags, resize/rotation, opacity/dot size and Edge Map preserved. Diagnostic stripped map not a production feature-removal solution.

Tower cache header, backgrounds, IDs/glyphs/icons/tyres/sector/status; field keys and dirty-visible-row/cell updates, zero unnecessary idle redraw; correct reorder/scroll/focus/resize/theme/opacity. Compare direct native/GLES/retained/Compose/full row redrawing, 0/1/several/all row changes and bursts, history load, seek and pause. Minimum width 100dp, all fields and interaction/DPAD, no stale values. Preserve final paused frame. Raw markers/complementary header distinguished from full raw, no duplicate draws. Both panels alpha/z-order/clipping/overlap/controls/captions and layout geometry parity. Map CPU P95 ≤4ms physical TCL; dirty row CPU P95 ≤2ms.

### Measurement validity

Use per-observation keys: measured SHA and APK/fixture hashes, guest/device/build/ABI/RAM, route/decoder/protected flag, source cadence/quality/geometry, feed count, 1x, actual refresh, scope, ordered backends, host surface, requested and active optimization masks, style/size, warm/cold protocol, block/order, measurement schema, independent observation identity, raw digest and original run/job/attempt. Units, exact phase durations, warmup, sampling frequency and unavailable reasons.

Measure actual fresh driver position/label updates per second, jitter/gaps/freeze and motion error against clock oracle, event-to-correct-visible latency, static cache work, recomposition, draw/raster/upload counts; tower changed vs visible rows/cells, dirty CPU P50/P95/P99, event latency, idle churn/stale fields. Video source expected cadence, IDs/callback→latch→draw→swap→actual present when available, fresh/repeat/drop/late and max gaps, buffering count/time, startup, seek/pause/resize, AV sync. CPU total/per-thread/runnable delay, GC/pause/allocations, JNI/native/Media3 stages, GPU fences/time/bind/upload/queue and composition if exposed. PSS/RSS/Java LOS/native/graphics/dmabuf/codec/Media3 active/free/Rust arena/cache/surface bytes and owners, before/during/after/cooldown; do not sum overlapping counters. Thermal/energy/headroom/frequency/throttling where supported, conditions. Actual display presentation via permitted physical FrameTimeline/SurfaceFlinger or appropriate clear oracle; emulator submissions are not displayed FPS. Never read protected pixels. Bounded logging overhead calibrated with equivalent disabled/minimal instrumentation; same instrumentation in matched controls. Explicit UNAVAILABLE/N/A not zero. Shared warm session raw logs and terminal ownership cannot be inflated into independent cold measurements.

Matched comparisons: six independent AB/BA blocks, seeded deterministic identical fixture, geometry, cache regime, source rate, backend flags and actual activation. Retain short-v1 and original long duration separate. Use 5% throughput/PSS, 10% max gap, 10 MiB growth/retirement and 250ms buffering delta historical guardrails as escalation signals, not universal physical claims. Calculate median, per-block deltas, spread/worst, counts favorable, uncertainty and regressions by workload, include cross-workload risk. No candidate promotion if missing active/physical/functional/ownership evidence. Investigate all inconclusive and capability-negative cases. Report prior 1-feed TV Native vs Compose ~-0.7% fresh throughput, +0.8% PSS, +11.7% max gap as historical and verify raw basis; do not declare a winner. M66 allocator free-only pressure trim and M75 compact coded geometry are separate host-proven opportunities, not automatic production rollout. Prior M75 ~25% coded pixel reduction and ~25.85% output bytes reduction; M66 steady free trim 4-feed 64→35.29 MiB, 8-feed 128→69.24 MiB, peak unchanged and allocation churn increased; verify precise source/units before conclusions.

## 8. All 28 requirements: independently implement/test/compare and track

The table is the minimum inherited obligation; read original exact plans for details. Each row must list source paths, actual implementation, test method, artifact/raw ID, applicable comparator, activation, measured result, functional correctness, remaining gap, physical status and rollback. Do not mark PASS without corresponding evidence. Short stress and 1x scope supersede new research workload timings, not the need to disclose unmet historical long-run requirements.

| ID | Required proof |
|---|---|
| HUD-01 | Atlas vs plain GLES, packing/padding/reuse/fallback/pixels and bounded texture/upload memory. |
| HUD-02 | GLES3 instancing vs already-batched atlas, actual instance draw counts, CPU/GPU and GLES2 fallback. |
| HUD-03 | Shared media clock vs independent, static retention, separate/combined producers, stationary suppression and deadline isolation. |
| HUD-04 | Eligible active Swappy vs ordinary swap, pinned ABI/runtime, 25/50/display cadence, latency, fallback. |
| HUD-05 | Real damage vs full redraw, buffer age/partial update/old-new bounds/swap damage, clear trail/alpha/resize/seek pixel parity. |
| HUD-06 | Direct dirty visible tower cells/rows, glyph/texture reuse, complete nested baked revision and one outstanding capture. |
| HUD-07 | ADPF owner hint ON/OFF, actual sessions/durations/cadence, thermal/energy availability, safe retire. |
| B972-01 | Map/Edge clock, retained static/event, independent/combined raw surfaces, label motion/geometry, TCL map CPU P95≤4ms; seek correctness (prior 100-seek threshold distinct from 20-seek short stress). |
| B972-02 | Bounded ordered recording IO, prefix/generation, slow disk/overflow/reentrant/reconnect, no UI disk blocking, queue latency/PSS/map-video load. |
| B972-03 | Receiver-authoritative timing/coverage, reconnect snapshot and stale epoch; real transport P95≤300ms, zero >2s saturation after settling, no stale visual. |
| B972-04 | Nearest valid per-panel covered checkpoint, atomic eviction/cache bounds, cold/warm/corruption, ≥20% identified readiness gain with warm P95/peak no worse. |
| B972-05 | Dirty row/cell keys, direct/native/GLES/full surface, fields/scroll/focus/pixels, TCL dirty row P95≤2ms. |
| B972-06 | Seek generation enqueue/decode/publish, authoritative empty wins, cancel/partial/cache race; zero stale panels, preserve original 100 mixed seek correctness evidence. |
| B972-07 | Relay serving-clock URI expiry/quota/reader lease/ENDLIST/stop/READY; slow Range/stalls/repeated READY; one before READY, max 3/min, ≥5s spacing, revoke on cancellation. |
| B972-08 | Eligible foreground service/controller-only Cast, one receiver load and local decoder retirement; Wi-Fi flap/screen-off/replace/stop, no restart loop/background playback. |
| B972-09 | Authorized clear CAF negotiated timing and actual receiver draw ACK; stale/malformed/oversize/loss/legacy/protected fallback, no new deployment without approval. |
| B972-10 | Cold/warm archive startup attribution; ≥20% median critical readiness gain, P95 not worse, correct leases/cancel/no extra decoder/request burst; revert ineffective warmup. |
| B972-11 | Actual callback/latch/swap/present owner/fence/epoch, independent/combined retire, no stale/double release/lost last picture. |
| B972-12 | Complete transitive nested immutable capture revision, completed unchanged-frame reuse only when proven, one outstanding capture, authorized clear encoder ≥24 fresh/s at 25fps 1x when capable, AV P95≤80ms, no protected readback. |
| B972-13 | Actual shared-origin outage (not only scheduled spacing), bounded retries/cancel/fairness across eight feeds, auth/fatal excluded, network-flap recovery. |
| R4-01 | API31 guards/classification, API36 compatibility, reflection/native/library audit, alpha/z-order safe fallback. |
| R4-02 | Pure and mixed all supported renderer/surface pairs, six counterbalanced independent blocks, parity/CPU/PSS/video/HWC evidence. |
| R4-03 | ADPF actual lifecycle, supported-device ON/OFF thermal/power/video, historical ≥10min requirement must not be claimed from short stress. |
| R4-04 | Actual 25/50 source, 50/60/120 display if supported, 1x new tests, distinguish intentional repeats/no starvation; retain historical 1.5x evidence. |
| R4-05 | Direct/TextureView/EGL/independent/combined owners, clear/protected recreate/seek/fallback, stalled fence quarantine, last picture/no extra decoder. |
| R4-06 | Bounded Java/native/graphics/Media3/Rust/storage owners, settled memory, terminal owners, M66/M75; old ≥600s cross-route ≥2 complete cycles and in-flight completion are distinct from short stress; retain evidence or explicit unresolved obligation. |
| R4-07 | Minified API31 JNI, four ABI package/ELF vs physical ARM execution, signed upgrade/presets/login/DRM/captions preserved. |
| R4-08 | Exact source/APK/fixture/metric hashes, planned/executed coverage, failure gates, raw logs and all applicable phases, no partial green inflation. |

## 9. CI optimization and evidence reuse — mandatory before dispatch

Current evolution (estimated aggregate runner hours, not actual wall time):
- Initial 14,934 cases / ~485.6 runner hours, 20 concurrency → impractical.
- Reduced feed count: 7,794 logical cases in 1,032 groups / ~277.4 hours.
- Continuous: 4,620 independent video-screen calls consolidated into 242 warm sessions with 4,378 distinct windows; 242 redundant control observations removed, total 7,552 planned distinct observations; ~231.8 hours before short protocol.
- 1x short-v1 plus 2-minute stress: 7,794 logical references retained; 7,552 distinct planned observations, ~87.05 runner hours before boot/build/report, 178 planned workers (18+18+48+62+32) in five stages. 82% reduction vs original runner estimate, NOT a 60-minute campaign. Approximate pure measurement lower bound 31.18 runner hours (= 7,218 nonstress ×10s +334 stress ×120s), ~94 minutes even at 20 slots, BEFORE all setup. Recompute from actual inventory and exact reuse coverage rather than copying estimates. 167 selected repeat/stress pairs; 2,004 repeat cases, 334 stress cases.
- Logical stage counts: priority TV 838, priority phone 838, breadth 3,780, repeat 2,004, endurance 334. Current full plan fixture combinations incomplete beyond the supported inventory. Do not confuse worker packing with reducing duration of actual independent measurements.
- Build 1022 pilot: 108 cases, 6 workers; 84 continuous video windows (2 profiles ×2fps ×3 feed counts ×7 states), 12 HUD-only observations and 12 2-minute stress observations. Reuse the exact valid pilot coverage where compatible. No new pilot just to repeat all.
- Existing 20-worker assumption: 87.05/20 = 4.35 idealized hours. User max 60min; no guarantee. At least 31.18 runner-hours of un-reused observation time in current plan. Reuse/canonicalization and reducing actual unnecessary workload must address this; not just smaller number of jobs. No arbitrary time/coverage changes after latest explicit approval. Do not use concurrent profilers/emulators on underpowered shared runners in ways that distort performance. Check actual runner quota and scheduling. Optimize stage dependencies and resource provisioning, record bottleneck.
- Actual measured 1022 compile job ~17 min; native job green, five critical gates green; next compatible build can potentially skip these via reuse. Do not claim predicted savings until measured. A short cheap provenance gate is fine. Reuse unchanged signed APKs/fixtures/native outputs; avoid re-encryption changing original inner bundle identity. Preserve approved artifact encryption and signing process; no secret extraction.
- Reuse **all available 1015 onward** compatible green job artifacts, including partial green work in failed/cancelled runs. Use exact input dependency closure per job; compare environment, source, test commands/protocol, flags, guest, APK and fixture. Stable complete matched sessions/groups only; compatible metric-level reuse across changed schemas allowed only if fields/time/conditions equivalent. Older source/longer duration evidence may support historical or separately qualified metrics, not replace incompatible fresh controls or new HUD motion metrics. Never subtract all 954 historical + planned 240 +108 blindly from full inventory. Compute intersections by canonical keys and actual valid evidence. Do not count copied artifact/reused control as new independent sample. Preserve failed/skipped diagnostics. Use original run/job/attempt/artifact hash chain; download and reparse raw logs with exact footer/phase/checkpoint verification. Unsupported feature evidence != active performance evidence.
- Current `plan_i_reuse.py` records original measured source/tooling, uses exact allowlists and command contracts; preserve fail-closed behavior. Audit actual build/critical/m66/m75/native/browser conditions, skip/fallback paths, matrix outputs, current retry checkpoint, artifact transfer/expiry, provenance chains and downstream jobs. Avoid booting an emulator just to discover its workload is completely reused. Verify selection/worker subset, archive/inner hashes, source and actual APK. On any invalid identity rerun relevant complete matched unit, not entire pipeline. Provide exact count and causes of rejected reuse. Validate new host scripts without unnecessary native proof. Split app/test artifact compilation where safely possible, not by bypassing necessary new tests.
- Use measured actual per-step times and work estimates to pack compatible jobs; install once per guest, shared fixture generation/cache, deterministic session batches, shared video-only/control only when same matched conditions, retirement and warmup per transition, isolate true cold/repeat/stress. Run independent TV/phone groups in parallel within actual slot budget; do not serially block independent proof or repeat large full legacy gates if verified. Avoid repeated expensive Gradle/Kvazaar/FFmpeg fixture generation when exact input/ABI/tool versions match. Cache content-addressed results, not unverified green flags.
- Implement pre-dispatch residual coverage and duration ledger, actual selected manifest, reused/missing/blocked/failed/active case totals and budget accounting. Reuse existing artifacts before fresh execution. If full workload exceeds one hour, exact bounded tranche plan with persistent outstanding ledger and honest completion status; do not dispatch a giant full run contrary to instruction. Prioritize original single-feed TV and phone, 26 inconclusive candidates, missing evidence and actual novel/critical coverage. No automatic unapproved candidate elimination. Show full remaining workload, dependencies, per-run and total estimate; never call a partial tranche complete.
- If same SHA run failed, prefer verified rerun of failed/dependent workloads with intact successful outputs. If source fix required, commit consolidated fix and new exact-source continuation; APK changes only invalidate impacted measurements, not unrelated host evidence. No automatic repeated dispatch loop. Preserve no publication, no production changes, no automatic merge. Inspect actual run conclusions/logs not just status badges. Test all changed code and avoid another missing quote or stale workflow assertion.

## 10. Execution checklist for the next chat (strict sequence)

A. Reopen entire handover, exact branch HEAD, original Plan I attachment and governing files. Confirm no later build/source changes; if so reconcile them. Verify 1022 final success and report provenance. Recover original 1015–1018 canonical archives, 1019 complete green groups and 1022 pilot raw; preserve all usable evidence since 1015. Inspect actual code/test/workflow rather than relying on a summary. Use connector tools, paginate job/artifact lists, verify Git blob SHA and SHA256. No build yet.

B. Construct I-01..12 and all 28 source/test coverage ledger; identify actual outstanding code, schema/report, measurement, hardware/fallback, fixture, resource, storage/network/receiver and CI gaps. Audit every requirement and compatible variant. Implement all feasible missing code in a consolidated batch, with bounded resource safety and regression tests. Do not stop after finding one bug or making one tiny change. Record concrete source paths and actual implementation, not an aspirational plan. Prepare actual device diagnostics and supported-feature/fallback probes without claiming inaccessible hardware evidence.

C. Finish dependency-aware CI reuse beyond same named workers; derive exact reusable/new/missing list and duration. Preserve original measured source and avoid counting same evidence twice. Finish numerical comparison/reporting and 28 independent gates. Implement feasible missing fixture/coverage/test pathways. Validate tests in complete byte-verified source snapshot; full Python host suite, Kotlin/Gradle/Android compile if tools available, YAML/actionlint/dependency DAG and CLI/schema regression, coordinated change plan/test contract. If Android tooling not present, state that compile/device verification requires next build; don't invent pass. Check all errors together, not one at a time. Use one atomic consolidated commit for source/tests/plan, exact branch head guard, verify committed blobs. No trigger yet until all implementation obligations reviewed.

D. Explicit pre-dispatch status: complete coding checklist vs actual remaining evidence. Show exact counts of accepted/reused/required-fresh/blocked and duration lower bound plus overhead. Confirm 1x, 1/4/8, Rust, two-minute stress, six blocks, 122 configurations and all 28 requirements; preserve functionality. Only after full feasible implementation and validated continuation logic, trigger the next appropriate proof-only run using reuse. If workload cannot fit approved hour, use documented bounded eligible tranche and disclose remaining total; no unapproved longer run. Do not claim coding complete if important source changes are outstanding. Do not perform production promotion or publication. A subsequent build is required, but this handover turn has not dispatched it.

E. After CI, collect actual raw results and compare; check required stages, missing and activation/qualification, combined evidence provenance and source/apks. If genuine failure, inspect full logs, preserve green evidence and fix complete surrounding code before targeted continuation, not blind whole-pipeline restart. Report all remaining evidence and distinguish coding, CI, physical. Deliver detailed decision report plus phone-readable tables. Do not take an architecture decision only because CI green; physical acceptance needed. No release/promotion without separate owner approval.

Current proof-only dispatch parameters used for 1022: plan_i_phase=campaign-pilot, android_emulator_proof_only=true, rust_feed_matrix_proof=true, rust_adaptive_proof=false, hud_deep_proof=false, host_proof_only=false, android_unit_proof_only=false, android_test_layout=parallel, rust_research_tier=focused, resume_run_id empty. These are historical, not instructions to repeat the pilot. Inspect updated workflow and choose exact bounded continuation only after completing implementation. Ensure legacy none/old resume and release conditions unaffected. Verify no duplicate workflow dispatch. Never cancel useful current/old evidence without reason.

## 11. Physical acceptance and final deliverables

Physical first: S22 and TCL single feed OFF/MAP/TOWER/BOTH plus HUD-only, then 4 and 8 feeds with actual supported qualities, 25/50 and 1x, refresh modes where available, active hardware optimizations and matched controls. No assumption of 120Hz TV. Map/tower timing, motion/labels, TV DPAD/resize, captions/audio, protected software DRM ON TV, cast controller-only/reconnect, actual graphics/codec memory and owner recovery. Prepare simple phone-compatible aShell/Bugjaeger start/stop scripts with bounded timeouts and self-contained exports; no PC/root/secret requirement. Use clear fixtures for allowed pixel oracle; never protected pixel readback. Real GPU/power/thermal/scanout and licensed playback evidence not available from hosted CI. Inherited long-duration gates remain explicit if short stress cannot establish them. Do not request user to perform a massive matrix before ranking viable candidates; use reliable CI breadth and targeted physical acceptance.

Final output after evidence exists: complete combined source-verified ledger (CSV/JSON plus readable report), all 26 inconclusive reasons and re-evaluations, all 122 configurations including active/fallback/unsupported, all 28 per-requirement source/test/result/physical/rollback rows, per-device and per-workload map/tower/both comparative metrics, startup/memory/CPU/GPU/video throughput/frame gap/actual movement and uncertainty, ownership and thermal/support caveats, exact prior vs new evidence and reused counts. Explain what improves, what doesn't, why one-feed TV slows, and distinct fixes for video/HUD/memory/native stitching/Cast; prioritize actual evidence and preserve all functionality. No single aggregate score hides one-feed TV regression. Recommend a device/workload-specific renderer/fallback only with justified evidence; if not proven, no promotion and concrete missing diagnostics. Keep the existing default/rollback until owner approves.

## 12. Handover verification limits

This handover is based on the conversation, original attached Plan I, actual repository documents/source inspected, latest GitHub job/artifact inventories and independently downloaded/hash-verified 1022 summary report. It does not claim all raw 1022/1019 archives were revalidated or that reuse implementation ran on Actions. Older 1015–1018 provenance is recorded in the exact prior handover and must be rechecked. The latest 336 host tests were run before this documentation-only commit; no new build was dispatched and no code changes were made by this handover. Do not conflate green pilot with Plan I completion. Preserve the user's latest instruction: **finish Plan I coding and validation-harness implementation first, then and only then trigger the next optimized build.**
