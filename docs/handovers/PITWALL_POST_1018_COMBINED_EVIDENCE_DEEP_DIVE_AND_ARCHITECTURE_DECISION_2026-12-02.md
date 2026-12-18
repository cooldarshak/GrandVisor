# Pitwall post-Build 1018: exact-source combined research evidence, exhaustive deep-dive and architecture decision handover

**Date:** 2026-12-02 (India time)  
**Repository:** cooldarshak/the predecessor project  
**Branch:** feature/architecture-g-rust-stitching  
**Purpose:** Copy the instructions in this entire document into a new ChatGPT conversation, or ask that conversation to read this file in full directly from the branch. This is the governing handover for the next analytical phase.  
**Status:** Build 1018 is verified completed/success. The combined evidence gate has passed. This is a research baseline, not a release baseline or physical-device acceptance.  
**Authorization:** Read-only research, evidence retrieval, verification, calculations, source-code investigation, comparisons and recommendations are authorized. No application code changes, workflow modifications, rebranding, new CI dispatches, automatic retries, or promotion of a candidate are authorized. Do not start implementing a recommendation until the owner explicitly approves a consolidated plan.

---

## 1. Instruction to the new chat

Read this entire document, the relevant repository plans and prior handovers, the exact measured source tree, the current analysis/tooling source tree, the actual CI artifacts and the relevant job logs. Do not rely on an earlier assistant's statement that something is complete or faster. Use the raw evidence.

Your task is to conduct a **full, rigorous, decision-oriented engineering investigation** of the combined research campaign from Builds 1015, 1016, 1017 and 1018. We invested substantial time in the HUD-01 to HUD-07, B972-01 to B972-13, R4-01 to R4-08, native stitching, memory and Android TV/mobile improvements. The purpose of these CI runs was not merely to turn GitHub green. It was to find which actual implementation approaches are most likely to solve the original problems in Pitwall.

Leave no stone unturned. Work in substantial consolidated batches. Do not voluntarily stop after reading one summary, ranking one metric, examining one renderer, or presenting another investigation plan. Actually retrieve, inspect, calculate, compare, reconcile and explain the measurements. The owner wants a recommendation backed by evidence, a complete understanding of the trade-offs, and a practical path forward. If a tool or data limitation prevents an exhaustive part, explicitly identify that part, what has been verified, the resulting confidence limitation, and the best next analytical step. Do not claim work completed that was not performed.

**First action:** Verify the current branch HEAD, the immutable Build 1018 run and its exact tested SHA, and the final combined continuation decision artifact. The handover commit itself is documentation only and must not be mistaken for the measured APK. If later unrelated commits exist, use the exact source and tooling SHAs below for this analysis. Do not re-run the pipeline just to obtain another green result.

**Deliverable:** One integrated technical decision report and a concise plain-English decision summary suitable for a non-coding business analyst. Include evidence tables, exact units, source/build/artifact references, reproducible calculations, ranked but conditional options by device/workload, issue-to-remediation traceability, unresolved questions, risks, and a proposed consolidated implementation and validation plan for approval. Prefer machine-readable CSV/JSON tables and a downloadable detailed report if useful; keep the conversation summary readable on a phone. Do not commit any new report or alter the repository without owner approval beyond the handover already committed. If analysis is large, produce durable intermediate findings while continuing, not repeated status-only replies.

---

## 2. Verified campaign state and immutable evidence identities

### 2.1 Build lineage

| Build | GitHub Actions run ID | Workflow source SHA | Verified outcome | Significance |
|---|---:|---|---|---|
| 1015 | 46889432032 | a60078073ee42600a95c57f1025ed21a8e3f3fca | Failure: 111 successful, 3 failed, 7 skipped; 121 jobs | Original measured APK. Most research passed: 47 G.0 logical shards (27 worker jobs), 60 HUD deep jobs, host/native/M66/M75 proof; Rust screening 552 PASS, 3 FAIL, 7 MISSING. |
| 1016 | 46919496089 | b4ecce55a02e67075d0049370a4cb120f637015e | Failure: 2 failed, 23 skipped; 25 jobs | Initial continuation implementation stopped at 4 outdated workflow regression assertions within the full 314-test suite. No benchmark artifacts or new measurements. |
| 1017 | 46922251675 | d1159e0a03edab0ddb38d8f30ebb5ef65bd8e112 | Failure: 1 successful, 2 failed, 22 skipped; 25 jobs | Original evidence validation passed. Recovered seven successful logical shards from the eight pending groups. One three-case group still rejected by verifier; raw record retained. 314/314 full regression tests passed before dispatch. |
| 1018 | 46925122143 | d08ca00aab533766e6e96008819e459cee1957f4 | SUCCESS: 75 successful, 15 intentionally skipped, 0 failed; 90 jobs | Final exact-source continuation. Reused 209 complete screening shards; reran one three-case matched group; executed all selected adaptive and endurance work; combined evidence gate passed. 316/316 full regression tests passed before dispatch. |

Run links:
- prior repository actions/runs/46889432032
- prior repository actions/runs/46919496089
- prior repository actions/runs/46922251675
- prior repository actions/runs/46925122143

Build 1018 run attempt 1: created 2026-12-02 16:23:56 UTC (21:53:56 IST); updated/completed 17:30:15 UTC (23:00:15 IST), approximately 66 minutes 19 seconds. This is the continuation wall clock, not the total original research cost or an application performance measurement.

### 2.2 Authoritative measured source

**All accepted research measurements refer to the exact original Build 1015 APK bytes and original measured source SHA:**

- Measured source: `a60078073ee42600a95c57f1025ed21a8e3f3fca`
- Final research tooling/workflow source: `d08ca00aab533766e6e96008819e459cee1957f4`
- Original encrypted bundle: `g0-encrypted-stage-46889432032-1`
- SHA-256 of the encrypted bundle contents (not the GitHub outer ZIP): `ee0534b24165fb2aa525c19a2ce16c5513a6a7c59554670c8eb9cae832a85457`
- Debug APK SHA-256: `42c1aa825a57a600e4b26ea41276c9a272d110cd08e9f208535e4aafc560df9b`
- AndroidTest APK SHA-256: `fb988383b21aedc9221d00d19915834004a396fa23d2cf3c2ca98ec26b4e20e1`
- Benchmark APK SHA-256: `1a60a2f0b01aa8404721b8d1bd7564d750639de2b4f3252f2c90f8c5dcf6068d`
- Original-vs-current ordered benchmark workload contract SHA-256: `f64e4773d9b2848489ab3caac947a4b18725cdcc73feb4e99e4e29a972d38f8b` (verify from final provenance).

The CI/tooling fixes since 1015 did not rebuild or replace the app. The proof-only continuation decrypted and restored the original bundle under the existing secure CI process. Do not disclose signing secrets or attempt to decrypt the bundle outside the authorized workflow. There is no distributable APK from this campaign. Distinguish the GitHub outer ZIP SHA from its inner file SHA. Verify the branch diff and exact workload contract; never relabel measured source as the tooling source or the new documentation commit.

### 2.3 Final verified inventory

The final artifacts were downloaded in this handover turn and their GitHub archive SHA-256 digests checked. The final JSON records:

| Stage | Logical shards / jobs | Accepted cases | Result |
|---|---:|---:|---|
| Rust focused screening | 210 | 562 | 562 PASS, zero errors, exact inventory |
| Selected adaptive repeats + quality/bridge probes | 46 | 352 | 352 PASS, zero errors, exact inventory |
| Selected sustained/endurance | 21 | 40 | 40 PASS, zero errors, exact inventory |
| Total accepted Rust trial cases | 277 | 954 | All accepted cases have LIVE_PUBLICATION_BOTH_PHASES |
| G.0 correctness, route ownership and performance | 47 logical shards, 27 worker jobs | 390 planned G.0 performance trials plus correctness/soak | Verified original raw G.0 inventory; independently reconcile exact trial counts by kind |
| Standalone HUD deep | 60 jobs | 52 repeat jobs, 4 thermal jobs, 4 endurance jobs | Original schema retained and verified; independently count blocks/trials, not just jobs |

Screen reuse: 202 successful logical shards / 552 cases from 1015; 7 additional complete shards / 7 cases from 1017; final remaining 1 logical shard / 3 cases from 1018. Total 209 reused + 1 rerun = 210; 559 reused + 3 executed = 562. Do not add the 1017 partially successful three-case group's two good cases to the final count. It was rerun as an entire matched group. Do not count earlier rejected, failed or duplicated archive copies as independent successful samples.

**Very important finding from the final decision artifact:** 88 renderer/profile coverage rows and 26 candidate evaluations. All 26 are currently labeled `INCONCLUSIVE_OR_ESCALATE`. The status is `PHYSICAL_ACCEPTANCE_REQUIRED`. This is not a finding that no renderer can ever improve performance, nor that every renderer is safe to deploy. It is a signal to inspect the individual issue flags, comparisons, uncertainty, and gate logic rather than automatically promoting a candidate. A green evidence gate proves the required research inventory and its validation succeeded, not that every performance hypothesis won or every physical issue is solved.

Final qualification: `COMPLETE_CONTINUED_EMULATOR_RESEARCH_NOT_PHYSICAL_ACCEPTANCE`; physical_acceptance = NOT_ESTABLISHED; apk_publication = false. The 1017 buffer-only rejection is retained as historical diagnostic evidence, but all 954 final accepted Rust cases have live publication at both 1x and 1.5x. Do not misreport the final data as containing accepted buffer-only cases.

---

## 3. Why the continuation architecture was necessary

1015 took about 2 h 13 min, consuming roughly 30.8 aggregate runner hours. Standalone HUD deep consumed roughly 17.2 runner hours; four thermal jobs each took about 42–43 minutes because of two matched 20-minute control/candidate blocks. Rust W09 lost its emulator transport and repeatedly hit ADB timeouts; report and final gate properly failed closed. Adaptive and endurance stages were consequently skipped. Most original work was green. Repeating all of it after every tooling fix wasted time and risked mixing incomparable APK builds.

The owner approved exact-source continuation rather than reducing benchmark coverage. Read `docs/handovers/PITWALL_EXACT_SOURCE_CI_CONTINUATION_2026-12-02.md`, the current workflow and the continuation source. The important CI-only changes include:
- 9c500e161791250b67a2e250dcff592c452ea555: bounded emulator restart/recovery only on confirmed transport loss; preserve original attempts, rerun whole matched logical shard, fail closed.
- c4e4e9f149ae2d95b4552d98af16e10f214770bf: measured worker scheduling, explicit non-decision repair mode, partial timing history for scheduling only, shared caches.
- 02379ea1734683d826756ee483edfb9304a999fe: split future thermal matched pairs into independent guests, schedule early, checksum-pinned FFmpeg instead of repeated slow apt install. 1015 thermal evidence used the original same-guest protocol; do not pretend it used the newer split protocol.
- b4ecce55a02e67075d0049370a4cb120f637015e: continuation architecture, immutable archive digests, source allowlist, exact artifact verification, legacy HUD parser, original APK identities, shared adaptive/endurance chain, corrected endurance matching/reporting, exclusive nonpublishing gate.
- d1159e0a03edab0ddb38d8f30ebb5ef65bd8e112: corrected obsolete CI regression contracts, full test suite passed.
- d08ca00aab533766e6e96008819e459cee1957f4: distinguish strict buffered playback evidence from live stitching, multi-run checkpoint reuse, preserve historical rejection, rerun the entire final matched group. Full 316-test suite passed.

1015 failed Rust worker W09 job 143499418823: four complete passing groups, then failure at tv31-lowram-sd576-50fps-7feed-map-screen; compose process return code 255 and device not found; native/engine logcat clear timed out; next seven shards wait-for-device timeouts. The emulator console refused connections; underlying process termination cause remains unconfirmed. Do not infer app OOM or decoder failure solely from transport loss. Report job 143531835692 and final gate 143579922631 failed appropriately.

1016 prepare job 143596707691 failed four stale CI assertions (cache key, job inventory, host proof condition, final dependency gate). No app benchmark failure. Final gate job 143597306532 failed due to skipped prerequisites. No artifacts.

1017 worker job 143607915340: one rejected native MAP case for the same seven-feed workload, instrumentation footer OK (1 test), 35 contiguous seconds of epoch-0 Rust native fragments published before 1x, 1x phase position 11,412 ms, remaining player buffer 23,588 ms, fresh correlated output, live 1.5x publication and clean terminal owners. The strict old verifier rejected zero new 1x segment publications. This is not proof of live 1x producer throughput; it is a separate playback qualification. Current verifier permits only narrowly verified buffered 1x playback for short emulator trials, with exact prefix, seek fence, positive buffer and advancement, all normal gates and live 1.5x; endurance and physical proof remain strict. It does not allow mixed publication modes to be ranked as matched screen comparisons. All accepted final measurements nevertheless have live publication at both rates, as confirmed by 1018. Preserve original raw failure for diagnostic discussion; do not use it as an additional accepted trial.

1018 dispatch used `resume_run_id=46889432032:46922251675`, emulator proof only=true, Rust matrix=true, adaptive=true, HUD deep=true, focused, parallel, host-only=false, unit-only=false. The new chat must not dispatch these inputs again: the completed campaign already exists.

---

## 4. Artifact acquisition map (do this immediately; retention is time-sensitive)

Use GitHub's exact run API, not only the first page or a current branch UI status. List all jobs and artifacts with pagination, including failed and skipped jobs, exact attempt and SHA. Record artifact ID, name, size, SHA-256 digest, expiry, archive member paths, source run and source commit. Check the original ZIP digest before extraction. Do not put short-lived signed download URLs into reports. Use GitHub artifact links by ID or immutable job/run URLs.

**Retention warning:** Most research artifacts expire around 2026-12-16; some original host artifacts last until 2027-03-02. The new chat should immediately retrieve the important analysis artifacts and produce durable evidence summaries. Do not silently assume all archives remain available, nor dispatch a new benchmark to replace an expired archive. If storage is limited, stream individual ZIPs, extract only needed members, retain archive hashes and normalized tables, process raw workers in bounded batches, then remove temporary duplicates. Prior remote analysis sandbox had only about 512 MB; the encrypted bundle is ~324 MB and expanded Rust raw evidence can occupy hundreds of MB. No need to download/decrypt the encrypted APK for performance calculations; use validated provenance and manifests. Artifact data may be accessible via Composio GITHUB_DOWNLOAD_AN_ARTIFACT (returns a downloadable ZIP via short-lived URL) plus remote workbench Python. Native GitHub job logs and file retrieval can be used directly. No PC required. Never claim a file is accessible until retrieval succeeds.

### 4.1 Build 1018: primary, final canonical datasets

All following IDs verified against the live GitHub inventory. Use the decision artifact and summaries first, then reconcile against raw workers. The first six named decision/summary/selection archives were SHA-256 verified in this handover. All 78 artifacts were unexpired when listed.

| Artifact name | ID | Contents / purpose |
|---|---:|---|
| pitwall-combined-continuation-decision | 15636027087 | continuation-decision.json, decision-evidence.json, pitwall-hud-comparison.json, hud-deep-comparison.json; canonical consolidated decision and complete provenance |
| rust-feed-complete-comparison | 15629189429 | summary.json (562 cases), measurements.csv, continuation-provenance.json |
| rust-adaptive-comparison | 15633567844 | summary.json (352 cases), measurements.csv; selected repeats and quality/bridge probes |
| rust-adaptive-selection | 15631367639 | selection.json (46 jobs, 12 decision groups), exact case selection |
| rust-endurance-comparison | 15635930938 | summary.json (40 cases), measurements.csv, decision-evidence.json |
| rust-endurance-selection | 15633847803 | selection.json (21 jobs), exact selected sustained comparisons |
| resume-verified-screen | 15628599228 | 209 reused complete raw Rust screening shards, including seven recovered from 1017 |
| resume-verified-original-g0-hud | 15629618232 | original normalized G.0 raw shards, HUD deep raw evidence and selection, copies of 1015 |
| resume-original-provenance | 15629228771 | prepare-stage provenance.json, original HUD summaries |
| g0-encrypted-stage-46889432032-1 | 15629393528 | unchanged original encrypted APK contents, outer ZIP different due to re-upload |
| resume-rust-worker-* | 1 archive | final three-case matched group, actual raw evidence and worker ledger |
| rust-adaptive-worker-* | 46 archives | all selected adaptive raw worker evidence |
| rust-endurance-worker-* | 21 archives | all selected sustained raw worker evidence |

Archive SHA-256 anchors (compare with GitHub metadata and downloaded ZIP):
- pitwall-combined-continuation-decision: ddcaf5631971e99b00bcd42e5d3cefd26631cf76e3dc3300dd27fc94d0cf74fc
- rust-feed-complete-comparison: f71f938ac600373bef98aa10c8d275a1890a38977419422313d770851f55ad69
- rust-adaptive-comparison: 150959484d3985a561584d0ed272b30848ab6bed042fc79477769a0275e06194
- rust-adaptive-selection: 803af995dd15446148f9e75f601bab8cc2ee719847355f6f643c4968aee0eda7
- rust-endurance-comparison: 975730fcb837c9c7bed019191da13cd53a6c13d06c1bcd72d97e3de2baa7c288
- rust-endurance-selection: 34939305ddf09bf263de37299b5943b36090b5981830a91f47ae5162e04d3a66
- resume-verified-screen: c3f865df756ccf19e2a3f6bd7499e33984e3c4b6ddf856ef1141ee5d8060c1bc
- resume-verified-original-g0-hud: 38f626f30f713d5393479f07d086869de72b556991fcf8ea3a2982d2124f2a13
- resume-original-provenance: 581801c25884bb0530e96d25381db329c1f43f9f8059e121e5f626e0bceb18ce
- inner decision-evidence.json SHA-256 in consolidated artifact: 477317484910742dac7e9501d6afea4859b578ed63884989823f72eb90fffbfa (verify it agrees with continuation-decision.json and endurance artifact).

### 4.2 Build 1015: original host and supplemental evidence

Even though 1018 includes copied normalized G.0/HUD and Rust evidence, 1015 contains original host proof and build artifacts that must be analysed separately. List all 123 artifacts (pagination). 20 Rust worker ZIPs, 27 G.0 worker ZIPs, 60 HUD deep ZIPs plus HUD selection. All original successful raw shards were verified during continuation; do not count duplicate copies again.

| Artifact | ID | Required investigation |
|---|---:|---|
| pitwall-rendernode-instrumentation-report | 15623447425 | Original normalized G.0 raw 47-shard evidence |
| rust-feed-complete-comparison | 15617365228 | Original incomplete report, 552 PASS / 3 FAIL / 7 MISSING; historical diagnostic only |
| m75-native-host-proof | 15609806956 | Actual isolated native HEVC stitching fixture, native/JVM comparison, capacity, bytes, timings, repeat and memory evidence |
| m66-media3-host-proof | 15608454368 | Exact Media3 allocator proof; verify actual byte ownership and safety, not just reduction claims |
| pitwall-native-kernel-checks | 15608179830 | Native host/kernel regression, browser validation and diagnostics |
| architecture-g0-host-abi | 15606194296 | Architecture G host/ABI and native feasibility |
| architecture-g0-apk-symbols | 15606714982 | Packaged symbols and build IDs |
| pitwall-apk-footprint-audit | 15609735575 | APK footprint, architecture/ABI contents, dependencies, packaging overhead |
| pitwall-gradle-task-timings | 15609690542 | CI performance only, not device runtime |
| the predecessor project-custom-unit-test-reports | 15609012474 | Regression tests, actual coverage/failures |
| the predecessor project-hevc-output-parameter-validation | 15609232074 | Actual output HEVC parameter checks |
| pitwall-cast-layout-receiver | 15609092409 | Cast receiver/browser layout proof and boundary |
| pitwall-full-scene-hevc | 15606563721 | Composed HEVC/native feasibility and full scene evidence |
| android12-source-audit-full | 15608224837 | Android 12 source audit, relevant TV platform compatibility |
| g0-encrypted-stage-46889432032-1 | 15609087289 | Original encrypted bundle; do not access secrets |

Use artifact names and metadata to discover any additional relevant evidence not listed. Inspect raw contents, summary schemas, logs, JSON, CSV, test XML and scripts before interpreting. The original 1015 final gate was blocked before writing a consolidated success report; 1018 recreated verified summaries, so the canonical accepted screen is the 1018 report, not 1015's incomplete report.

### 4.3 Build 1017: diagnostic and recovery evidence

- `resume-rust-worker-tv31-lowram-resume-w01` ID 15628767817, ZIP SHA-256 8775a02611e8546dcc256042fbd1b58df4f4166b43d411aa75437cf934461b66. Eight shards attempted. Seven successful groups incorporated into 1018; original native-map rejection recorded in final provenance. Inspect b0-native.log, b0-native.txt, exit-info, worker-progress.json, shard.json for the seven-feed failure and its timings.
- `resume-original-provenance` ID 15629835125; `resume-verified-screen` ID 15630005205; `resume-verified-original-g0-hud` ID 15630150242; `g0-encrypted-stage-46889432032-1` ID 15629825196. These are validated copies/metadata, not new independent samples.
- 1016 has no artifacts; inspect failed logs only for CI defects, not app performance.

---

## 5. Required historical plans and exact source investigation

Read the relevant files in full, follow all referenced plans and implementation commits, and build a requirement-to-evidence map. Do not treat the existence of source code or a test name as successful physical behavior.

Start with these verified repository paths:
- docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md
- docs/PITWALL_B972_R4_CONSOLIDATED_SURFACE_STORAGE_CI_PLAN_2026-12-01.md
- docs/PITWALL_BUILD_986_EVIDENCE_AND_988_CONTINUATION_2026-12-01.md
- docs/PITWALL_BUILD_989_CACHE_RETRY_CONTINUATION_2026-12-01.md
- docs/PITWALL_CI_CRITICAL_PATH_989_990_2026-12-01.md
- docs/handovers/PITWALL_POST_990_ALL_28_REQUIREMENTS_100_PERCENT_CODING_EXECUTION_2026-12-01.md
- docs/handovers/PITWALL_POST_990_FULL_HUD_B972_R4_PERCENTAGE_STATUS_AND_CONTINUATION_2026-12-01.md
- docs/handovers/PITWALL_POST_990_HUD_FIRST_100_PERCENT_CODING_COMPLETION_2026-12-01.md
- docs/handovers/PITWALL_BUILD_989_FULL_B972_R4_CODING_CONTINUATION_2026-12-01.md
- docs/handovers/PITWALL_BUILD_983_APPROVED_SCOPE_CONTINUATION_2026-11-30.md
- docs/handovers/PITWALL_BUILD_983_RESEARCH_AND_PERFORMANCE_CONTINUATION_2026-11-30.md
- docs/handovers/PITWALL_BUILD_975_B972_R4_FULL_SCOPE_CONTINUATION_2026-11-30.md
- docs/handovers/PITWALL_BUILD_972_GREEN_BASELINE_TV_FINDINGS_HANDOVER_2026-11-30.md
- docs/handovers/PITWALL_BUILD_956_GREEN_UI_REFINEMENT_AND_BRAND_MIGRATION_HANDOVER_2026-11-29.md
- docs/handovers/PITWALL_BUILD_951_SIGNED_OFF_BASELINE_AND_OWNER_APPROVAL_2026-11-29.md
- docs/handovers/PITWALL_BUILD_949_POST_DIAGNOSTICS_TEST_B_CONTINUATION_2026-11-29.md
- docs/handovers/PITWALL_BUILD_923_CONSOLIDATED_CONTINUATION_AND_MEMORY_EVIDENCE_2026-11-28.md
- docs/handovers/PITWALL_BUILD_923_M60_M75_POST_SYNTHETIC_IMPLEMENTATION_HANDOVER_2026-11-28.md
- docs/handovers/PITWALL_BUILD_921_MEMORY_ROOT_CAUSE_NO_REGRESSION_HANDOVER_2026-11-28.md
- docs/handovers/PITWALL_BUILD_921_M51_M60_MEMORY_IMPLEMENTATION_PLAN_2026-11-28.md
- docs/handovers/PITWALL_TV_BUILD_913_M24_M37_CONSOLIDATED_ENGINEERING_2026-11-27.md
- docs/handovers/PITWALL_TV_BUILD_896_MEMORY_ENGINEERING_HANDOVER_2026-11-26.md
- docs/handovers/PITWALL_TV_BUILD_896_POST_RESEARCH_CONSOLIDATED_CONTINUATION_2026-11-26.md
- docs/handovers/PITWALL_TV_BUILD_896_FINAL_SCOPE_CONTINUATION_2026-11-26.md
- docs/handovers/PITWALL_TV_BUILD_880_GC_MEMORY_OPTIMIZATION_HANDOVER_2026-11-25.md
- docs/handovers/PITWALL_TV_BUILD_867_ARCHITECTURE_G_CONTINUATION_2026-11-25.md
- docs/handovers/PITWALL_TV_BUILD_857_ARCHITECTURE_G_HANDOVER_2026-11-25.md
- docs/handovers/PITWALL_TV_ARCHITECTURE_G_RUST_HANDOVER.md
- docs/handovers/PITWALL_BUILD_1015_LATEST_CI_STATUS_ONLY_2026-12-02.md
- docs/handovers/PITWALL_EXACT_SOURCE_CI_CONTINUATION_2026-12-02.md

Read additional master plans for G.1–G.24, R1–R8, G-TV, G-C, P0/P1/P2, M1–M75, UI refinements and acceptance, wherever referenced in the actual repository. Some identifiers overlap between different plans; identify each by source document, not number alone. Read historical baseline results and physical diagnostic records where available, including build 913/919/921, 923, 949, 951, 956 and 972. Do not invent missing history, device readings or committed files. Recover prior project context through available file and conversation tools only when needed.

### 5.1 Source and measurement contracts (read at measured SHA and tooling SHA where appropriate)

Start with:
- .github/workflows/android-debug-apk.yml
- scripts/ci_resume.py, scripts/test_ci_resume.py
- scripts/rust_feed_benchmark.py, scripts/test_rust_feed_benchmark.py
- scripts/ci_adaptive.py, scripts/test_ci_adaptive.py
- scripts/ci_workers.py, scripts/test_ci_workers.py
- scripts/emulator_shards.py, scripts/test_emulator_shards.py
- scripts/analyze_hud_candidates.py, scripts/test_analyze_hud_candidates.py
- scripts/hud_deep_proof.py (original parser at measured SHA; current parser for new split thermal topology), scripts/test_hud_deep_proof.py, scripts/run_hud_deep_proof.sh
- scripts/run_rendernode_instrumentation.sh, scripts/architecture_g0_stage.py
- scripts/test_architecture_g0_packaging_contract.py, scripts/test_pitwall_production_wiring.py
- app/src/androidTest/assets/rust_feed_matrix_variants.json
- app/src/androidTest/java/app/the predecessor project/RustFeedBenchmarkFixture.kt
- app/src/androidTest/java/app/the predecessor project/OverlayProductionComparisonAndroidTest.kt
- app/src/main/java/app/the predecessor project/tiled/HevcArchiveVodSession.kt and related actual archive, native JNI, allocation, composition, caching, publication, DRM and Media3 ownership classes
- app/src/main/java/app/the predecessor project/scene/SingleDecoderSceneView.kt, ProtectedDecoderSceneView.kt and actual frame pacing, EGL/Surface lifecycle and buffer ownership classes
- native/architecture-g/ and its real Rust engine, FFI, arenas, parsing, slice/tile composition, timing/radio/track/tower and renderer integration
- tools/synthetic_memory/ and actual M75 fixture code, M66 Media3 allocator probe, host/ABI tools, Android instrumentation, benchmark/macrobenchmark and Cast receiver/browser sources.

Discover actual class/file names through the repository tree; do not assume that a proposed architecture label means the corresponding production code is active. Examine call sites, configuration flags, fallback routing, ownership lifetime, APIs, minimum device support, app version/package, compile/ABI constraints, actual runtime selection and experiment flags. Relate each metric to its real collector, sampling boundaries and code path. Distinguish host JVM, native host, clear synthetic Android archive fixture, protected playback, standalone HUD and full composite playback. A single renderer is not equivalent to a single decoder or a separate video player.

---

## 6. Original product goal and non-negotiable requirements

Pitwall is an Android phone + Android TV F1 TV multiview app with legitimate F1 TV account login/entitlement, no proprietary SDK requirement, and efficient single-decoder playback using the existing Rust stitching engine. Preserve single-player / single Widevine session / single MediaCodec / single output video surface route for multiview, while retaining legitimate multiple-decoder mode as a supported option. Native HEVC stitch-before-decode, not local re-encoding/transcoding or silently opening extra decoders. Architecture G: F1 CDN to bounded native arenas, NAL/parameter sets/slice/CMAF processing, DirectByteBuffer JNI, Media3/Widevine/MediaCodec, output surface. Kotlin UI; Rust where appropriate, not a language rewrite for its own sake.

The real target devices are Samsung Galaxy S22 Ultra (adaptive 120 Hz, compare 60 Hz; original Android 14 tests and newer installed OS may differ, verify actual device state before claiming), TCL 55C655 Android TV 12 low-RAM class (~2 GB, software DRM setting ON for this TV). User works entirely from a phone. Phone and TV parity, DPAD and touch support. No paid OpenF1. Use GitHub Actions and phone-compatible diagnostics, not a PC-only plan. Preserve F1 TV login/entitlement, DRM security, caption/audio/commentary, Google Cast + Pitwall Cast, feed quality selection, multiple feed layouts, lock/unlock, saved presets, portrait/landscape, timing tower, track map and radio transcription/docking, live/replay controls and media buttons.

Original observed problems, subject to verification from prior handovers and owner reports:
1. High process RAM/PSS, Java large objects, native/graphics retention, excessive buffer ownership and low-RAM TV instability. Historical recorded comparison: B913 PSS 564.6 MiB/graphics 226.9 MiB; B919 671.6/302.9; B921 731.1/355.7. These are historical physical-device samples, not directly comparable to new emulator measurements without confirming identical workload, device, feed count, overlay and measurement method.
2. TV single-feed/map/tower eventually works, multiple feeds with map/tower works but slow; earlier freezes, blank or blinking HUD, delayed load, output surface/ownership problems, seek trouble, low available RAM.
3. Mobile video not consistently smooth like YouTube/Netflix, adaptive 120 Hz vs fixed 60 Hz discrepancy, frame deadlines/dropped frames, GL/texture callbacks, buffering at 1x/1.5x and during seeks. Earlier reports of four and six real feeds running single decoder on S22 Ultra do not establish all eight feeds or TV capacity.
4. Map movement/labels: smooth dot and label synchronization, no text on track, accurate driver positions and offsets, no blinking/delay, track/timing updates, interpolation, mini-sector colors and cadence. Tower: readable, stable position/status, lap/sector/gear data, actual HUD backend activation, no render contention with video. Inspect original issues beyond speed and memory (wrong statuses, missing data, layout behavior) and classify whether addressed by current experiments, earlier code, or not tested.
5. Protected archive/live consistency, real source quality and atlas dimensions, fallback to JVM, native deadlines, lifecycle of decoder/DRM/player, seeks and audio/CC sync, no hidden second decoder.
6. Cast: Pitwall Cast previously stable in reported tests, Google Cast buffering/multi-feed issues; phone should act as controller without unnecessary local playback while casting, screen-off behavior per owner-approved semantics. Respect legitimate DRM/cast boundaries. Do not infer cast performance from clear emulator HUD test alone.
7. UI/UX requirements: do not remove functionality to save RAM. Respect manual/auto-resize, Free/Snap layouts, map and tower visibility/geometry and minimum widths, feed quality dropdowns, TV DPAD controls, timed overlay auto-hide, captions, media session control, help, Continue Watching, screen-off and screenshot behavior. Check earlier approved baseline. Classify features by performance relevance and evidence availability; do not restart UI or branding work during this analytical phase.
8. CI reliability and duration were a separate engineering concern. Preserve continued proof, artifact integrity, no unnecessary re-execution; not an app FPS or memory result.

Read requirements and owner decisions to recover any initial issue omitted in this summary. Create an exhaustive issue register, not just the examples above. Earlier memory efforts M1–M75, P0–P2, G refinements and TV/Cast work must be considered rather than restarting architecture. User has repeatedly rejected non-working experimental settings and unproven optimizations. Retain the signed-off baseline and explicit approval process. No uncontrolled new feature flags or regressions.

---

## 7. Mandatory data integrity and scientific analysis workflow

### 7.1 Reconstruct the accepted research ledger

Before any ranking, verify artifact ZIP SHA-256 against API, inner manifest/raw file digests, original source and APK bundle, emulator profile/guest fingerprint, fixture SHA, case identifiers, run kind, block number, requested variant, active variant, exact expected inventory, duration and speed. Verify final provenance includes 1015 and 1017 reused shard digests and 1018 final repair. Cross-check source and tooling diff allowlist. Reproduce final selection/decision using checked-in scripts in an isolated read-only analysis environment if practical. Use actual original verifier for original HUD schema, and current verifier for the canonical final Rust summary. Do not rerun instrumentation or compile APKs to do this.

Build a normalized accepted-case table with columns: original measured SHA, tooling SHA, origin run/attempt/job/artifact ID, source archive and manifest hash, stage, guest/profile, logical shard, case ID, fixture hash, quality, feed count, FPS, HUD scope, map style, backend/variant, control variant, block, phase, actual route/activation, status, publication qualification, measurements and units, exclusions/reasons. Include historical failure/rejected attempts in a separate audit ledger. Count independently unique cases and matched blocks; check duplicates, missing rows, malformed numbers, counter resets, suspicious zeros, impossible ratios, non-finite values, missing memory samples, phase mismatch, mismatched fixture or guest. Confirm 210/562, 46/352, 21/40, 47 and 60. Explain any discrepancies. Every accepted result must trace back to the raw evidence; a summary JSON duplicated across builds is not new data.

Use the JSON results as primary structured data; CSV is convenient but may omit phase and nested memory/provenance fields. Inspect the entire raw corpus as far as feasible, using scripts/bounded downloads; at minimum reconcile every expected manifest/digest and structured row, and inspect raw data for every anomalous, decision-relevant or failed case, selected pair, and suspicious counter. Record exact counts of archives/logs checked and exceptions. Do not pretend that a green final gate is independent manual verification of every log. Reuse verified reports where warranted, but audit the scripts and independently recompute decisive numbers.

### 7.2 Compare like with like

- Do not average phone and TV or 25 and 50 fps into a single number without showing strata.
- Compare the same measured source, APK, fixture, quality, feed count, FPS, scope, map style, guest, speed and block. Matched control/candidate within the same logical shard/block are causal comparison candidates; cross-shard or cross-worker screen differences are descriptive only. Never borrow a convenient Compose/native baseline from another map style or device.
- Use actual production/control variant for each experiment (focused screening uses Compose/off controls where appropriate; standalone HUD combined-engine control may be native). Audit exact variant definitions and renderer activation. A requested experimental renderer with PARTIAL_OR_UNSUPPORTED or fallback is not a tested implementation of the whole strategy.
- 10-second screen phases are noisy shortlists, not sustained performance; repeat phases are full-duration, six counterbalanced pairs where applicable; sustained 5 minutes at each speed (10 minutes total per trial), with seek chunks. Verify actual protocol from code and logs. Separate adaptive quality probes from six matched repeats and endurance; preserve original HUD protocol (same guest in 1015 thermal pairs) versus future split-pair topology.
- Device emulator FPS counters are submissions/callbacks/latches/correlation, not physical scanout or genuine display FPS. Emulator software codec/SwiftShader limitations, x86 guest vs ARM device, CPU contention, display rate, thermal/energy unsupported, background system activity, startup cache state, clock and graphics accounting can distort results. Do not equate TV emulator with TCL hardware, Android 16 TLS guest with phone performance, or software clear archive with protected real F1 streams. Flag hardware-specific API support (ADPF, Swappy, EGL extensions, HWUI, raw surfaces, RenderNode etc.).
- Do not mistake unavailable externalCodecGpu, platform graphics zero on emulator, unsupported energy delta, or missing measurements for no cost. Do not add overlapping PSS/heap/native arena/graphics/allocator counters as independent totals. Separate reserved capacity vs live payload vs allocated/resident, process PSS vs RSS vs system available RAM, logical bytes vs physical memory. Explain what each measurement can establish.
- For matched blocks, report per-block deltas, median, min/max, IQR or robust spread, number of positive/negative blocks, worst-case regression, optionally paired bootstrap interval with honest small-n caveats; no unjustified significance or confidence claims. Use paired ratios, consistent denominator/control, percent changes with absolute numbers. Inspect reversals, outliers, thermal/carryover, ordering and control drift. Treat rare crashes or fallback as material even if medians look better. Six blocks do not prove production safety. Never silently trim outliers or select only best blocks.
- Review selection bias and multiple comparisons. Report memory and smoothness contenders separately; evaluate Pareto fronts and guardrails instead of arbitrary composite score alone. The script's score/tolerances are exploratory. Explain all inconclusive labels, including unmatched endurance, failed six-pair eligibility, partial activation, display/flow uncertainty, memory/CPU/gap/quality regressions, and any condition not actually present; do not invent an issue flag. A metric winner in one workload may lose in another; expose such trade-offs. Never loosen the acceptance gate just to get a recommendation.
- Establish whether any missing coverage is meaningful versus expected focused selection. Full exhaustive matrix was not run (focused campaign selected intentionally). Do not call it exhaustive factorial research. Distinguish every planned workload executed from every possible feature combination tested. Identify precise evidence gaps and propose only targeted tests after approval, not another complete campaign.

### 7.3 Required metric catalogue

Inspect all measured fields, not just those below. Include definitions, units, collection source and applicability; mark unsupported/unavailable. At minimum:
- Memory: peak/after/before/retired PSS, RSS, sampled growth, JVM committed/used/Java heap, native heap size/allocated, platform graphics/native/Java/private-other, OS available/threshold, native engine reserved and peak/live payload, native fragment live/reserved/peak capacity, compact timing/coordinate/telemetry, Media3 active/in-use/free pool/retirements, scene graphics owners/contexts/windows/decoder and capture textures/queues, HUD raster/pinned/GPU/geometry/worker allocations, replay disk files/bytes, external codec/GPU unknown. Compare peak, steady, growth and terminal separately; analyze retention, fragmentation, graphics allocation and ownership after seek/layout/route transitions. Use exact byte↔KiB↔MiB conversion (1024). Attribute non-additive counters correctly.
- Video and playback: submitted fps/proxy separately 1x/1.5x, decoder codec callbacks, latched timestamps, fresh decoded flow, layout/pending repeats, deferred/no-image/unavailable, long gaps and maximum gap/tail, p50/p95/p99/max frame/window durations, deadline misses, compositor count/delay/evidence, correlated presentation support, measured display min/max Hz, rendered/dropped cumulative, startup and decoder startup, archive prepare, buffering count/time, seek codec p95 and min chunk submissions, EOS/route/retirement. Do not confuse requested 50 fps with observed throughput. Show 20 ms budget at 50 fps, 40 ms at 25 fps, and faster 1.5x target implications while respecting physical refresh/decoder behavior.
- Producer/native: segment fetch/compose/verify/total p50/p95, parse/rewrite/package/CPU, source and output bytes, cache logical/unique/pinned/retired bytes, Java-copy avoidance/native storage, source NAL/AnnexB/tail copies avoided, bounded arenas and native worker deadlines/retries/cancellation, rejected submits, fallback or passthrough, producer slack at 1x and 1.5x, archive request wait, ownership and exact native retirement. Establish bottleneck from data instead of assuming stitching dominates.
- HUD: map/tower scope, requested/actual backend and all activation counters, atlas frames/fallback, draw calls/uploads/swaps, damage, instancing, shared/coordinated ticks, hints, raw views/full raw, swappy, GPU fence and present status, panel strategies, fine tower frames, worker texture/upload scratch peak, map style, live timing sampling. Analyze whether lower HUD work actually improves video pacing or moves the bottleneck elsewhere. Distinguish map/tower update smoothness from scene video frame pacing.
- CPU/GC/thermal/energy: process CPU core percentage, UI/render/GPU timing, GC counts/time and allocations, heap growth, thermal and energy support, endurance drift, worst samples, cross-guest variability, OS load. Do not claim battery/thermal wins from emulator unavailable counters.
- Correctness/regression: every relevant host/native/unit/G.0/route/upgrade/TLS/scene/HEVC/Cast test outcome, actual tested behavior versus a structural source assertion. Inventory failures even if a later retry succeeded, and distinguish CI setup failures from app failures and unsupported experimental features.

---

## 8. Required deep-dive workstreams

Perform all workstreams, then integrate them into one decision. Do not stop after any single section.

### A. Baseline and current problem localization

Create a device/workload baseline table using production Compose/off/reference controls at matched conditions. Map each original user issue to actual evidence, exact requirement IDs, suspected root cause(s), severity, confidence, and unmeasured factors. Reconcile earlier physical diagnostics (913/919/921/923/949/972 etc.) against new emulator/host evidence without inventing a direct delta. Determine whether high memory is caused by coded atlas size, buffer count/surfaces, native fragment/cache ownership, Media3 pool, Java large objects, graphics residency, or combinations. Distinguish peak pressure during startup/seek from steady growth and teardown retention. Examine whether multi-feed slowness is software codec/GL/CPU/producer bound, memory pressure, HUD rendering, or multiple independent bottlenecks. Explicitly identify if the evidence cannot separate them.

### B. All feed-count, quality and speed combinations

For **both phone31 and tv31-lowram**, independently analyse 1, 2, 3, 4, 5, 6, 7 and 8 feeds, 25/50 fps and all four HUD scopes (OFF, MAP, TOWER, BOTH). Produce coverage matrix and per-device tables; include requested vs actual source quality and atlas coded area. Analyse SD576, HD704, FHD1088 and mixed quality where actually tested; do not fill untested combinations. For matched data, compute marginal cost per feed, per HUD scope, rate change, quality change and interaction, e.g. BOTH relative to OFF and isolated costs (only if conditions permit). Distinguish one-feed passthrough from real multi-feed Rust. Identify thresholds and nonlinear breakpoints rather than asserting linear scaling. Compare memory, CPU, GC, buffering, gap/deadline, seek, throughput and native publication. Investigate whether TV 4/6/8-feed workloads with tower/map are fundamentally constrained by atlas/decoder or whether an alternative HUD frees capacity. Show which workloads have real matched repeat/endurance, which are screen-only, and where quality/adjacent-count bridge probes do or do not generalize.

### C. Full renderer/HUD strategy analysis

Read exact variant matrix and list every renderer/strategy tested, including existing Compose/reference, native, combined engine, GLES, atlas/instancing, coordination, ADPF hints, damage, Swappy, raw markers/full/combined raw, HWUI/RenderNode/independent/combined and hybrids where present. Include actual map style EDGE/PIT/TRACK distinctions and compatible combinations; use exact IDs from asset, not names guessed here. For every profile/scope/variant, present screen counts, activation/support, matched controls, memory/CPU/pacing, stability and exceptions. Account for all 88 final coverage rows. Compare map-only, tower-only and combined costs and whether the backend actually owns both overlays. Identify unsupported extension/partial activation, runtime fallback and actual renderer choice. Analyse impact on video, not only HUD frames. Keep map-label accuracy and track/timing update requirements; renderer benchmark does not prove visual correctness or event data parity.

### D. Adaptive selection, matched repeats, quality and bridge probes

Reconstruct all 12 selection groups, every shortlisted contender, matched/unmatched row, score and alternative memory/smoothness picks. Explain the focused selection criteria, why variants were selected or rejected, and whether meaningful candidates were not escalated. Recompute six counterbalanced block comparisons for every actual repeat shard, distinguish 26 candidate evaluations from 46 total adaptive jobs including probes/control-only as applicable, reconcile exact counts with selection.json. Examine per-block consistency, memory vs CPU vs pacing tradeoff, fixture/guest identity, worst regressions and route/retirement. Analyse higher-quality and intermediate-count probes separately. Do not select a 10-second screen winner that fails sustained matched evidence. Determine which candidate remains worth targeted follow-up by device/workload, even if none qualifies for automatic promotion.

### E. Endurance and long-run stability

Reconstruct all 21 endurance jobs and 40 cases. Compare matched sustained controls/candidates (8-feed and scope/rate variants according to actual plan); separate video-only controls. Verify both speeds and required seek chunks, full duration, live Rust publication, fresh flow, memory samples and clean owners. Investigate trends across chunks and phases: PSS/native/allocator/graphics growth, GC, frame gap, buffering, seek recovery, thermal/energy support, CPU saturation, native worker deadlines and retirement. Use time/chunk plots or tables where raw values permit. Identify memory leaks vs plateau vs transient high-water marks. Analyze every failed qualification and why a repeat result lacks matching endurance (or why endurance comparison contradicts repeat). Do not treat missing endurance as passing. Ten-minute proof is required but does not establish full race duration stability; recommend a narrowly scoped physical race-length acceptance only after owner approval if justified.

### F. Independent G.0, HUD deep and ownership evidence

Analyse all 47 G.0 logical shards and raw performance trial inventory, including critical correctness and route ownership 10-minute soaks. Independently reconstruct standalone HUD screening and 60 deep jobs: 52 repeated, 4 thermal, 4 sustained. Audit original selection and same-guest block pairing; recompute repeated metrics, regressions, activation and display match, thermal/energy evidence. Check actual HUD parser and metric semantics (window timing vs correlated video flow; no physical FPS substitution). Compare standalone HUD findings with real 1–8-feed Rust playback findings. Determine convergence or disagreement; do not double count evidence from different protocols. Examine route transitions, protected/clear boundaries, native decoder and surface retirement, buffer ownership, raw/combined surface behavior and any Android TV EGL/GL limitations. Inspect native host/ABI, HEVC scene/parameter checks and correctness logs relevant to root causes. Establish what this actually proves versus a structural/host test.

### G. Native memory and Media3 engineering evidence (M66/M75 and earlier plans)

Inspect actual 1015 M66 and M75 host evidence, all raw reports, fixture manifests, source hashes, reference JVM comparisons, native memory/capacity, copy accounting, segment metrics and correctness verification. Compare native preallocation vs live payload and retained arenas, JNI copy boundaries, native fragment/cache ownership, Media3 allocator active/free pools and retirement. Distinguish independent synthetic host proof from actual full app runtime. Identify what improved, by what absolute/relative amount, what merely moved allocations, and potential regressions or interactions. Reconcile with Android route ownership and per-case memory counters. Revisit M1–M75 hypotheses, minimum-area HEVC composition and safe Media3 reduction, historical rejection of local 1080p transcoding/aggressive trimming; do not revive abandoned approaches without evidence. Evaluate whether atlas pixel reduction, bounded buffers or hardware limits may matter more than HUD backend. Preserve existing Rust single-decoder and DRM architecture.

### H. Full requirement traceability and functional parity

Build a table for **each of HUD-01 through HUD-07, B972-01 through B972-13, R4-01 through R4-08** (all 28 requirements; read exact definitions). Columns: requirement, approved intent, implementation at measured SHA, actual call sites/flags, tests and artifacts, quantitative findings, correctness findings, phone/TV support, limitations, remaining gap, recommendation. Also map related original P0/P1/P2, G/G-TV/G-C, R, M and UI requirements where relevant; distinguish coding complete, host test, emulator proof, physical acceptance and owner signoff. Include the original issues not enumerated here, especially memory/performance, surface ownership, video/seek, map/tower data and rendering, protected playback, audio/captions, Cast, saved layouts/quality and UI regression. Flag anything not measured rather than promising it is solved. Do not let a benchmark improvement break any of these functions. Verify legitimate Widevine and DRM session lifecycle, no fallback that changes requirements; no unauthorized access or circumvention.

### I. CI operational efficiency (separate from application recommendation)

Review build jobs and durations across 1015–1018, cache improvements, repeated work avoided, original vs resumed wall time and aggregate runner hours. Show actual reuse 559/562 vs rerun 3 plus 352 adaptive/40 sustained. Distinguish new research from avoided duplicates, and queue/runner limit from measurement time. Audit potential remaining repeated workload/caches and continuation robustness (current support restricted to screening checkpoints, not arbitrary partial downstream stages). Verify no cancellation or hidden reduction of evidence, no APK publication, and no ignored genuine failures. Recommend targeted future improvements only if useful and without changing measurement integrity. Do not optimize pipeline now or rerun it. The owner asked this phase to decide how to fix the app, not spend another cycle on CI.

### J. External technical research only where it adds value

After inspecting actual repository evidence, use current official Android/Media3/NDK/Perfetto docs, device capabilities where verified, technical literature and relevant open-source implementations to validate candidate explanations and realistic fixes. Look at Android BufferQueue, Surface/SurfaceTexture, EGL, FrameTimeline, MediaCodec/HEVC limits, refresh-rate/presentation, Media3 allocator and load control, native arenas and Rust JNI lifetimes, graphics memory accounting, ADPF/HWUI/raw surface APIs, low-RAM TV behavior, and legitimate cast considerations. Cite sources for external claims. Do not substitute generic web advice for local raw data; do not propose proprietary SDKs, paid data services, DRM bypass, or unrelated rewrites. Separate new research from measured facts, and note Android API, device-specific support, potential overhead and implementation risk.

---

## 9. Decision framework and expected report structure

The owner wants to take a concrete decision, not see a long list of unexplained metrics. Organize the deliverable as follows.

1. **Executive decision (one page).** What we can safely conclude, what appears to be the dominant bottleneck on TV vs phone, strongest opportunities, which paths to keep/avoid/investigate, what remains unproven. State explicitly whether any candidate can be recommended for physical comparison, whether any can be promoted, and why. If no clear winner, propose the most informative next targeted experiment, not a guess.
2. **Evidence and integrity certificate.** Immutable source/bundle, run provenance, hashes, exact counts, deduplication, all checked archives, artifact expiry and inaccessible data. Separate accepted results, historical rejections and skipped-by-design jobs. Report final gate status and all 26 inconclusive qualifications, with reasons. Show actual verification performed, not only intended verification.
3. **Issue/root-cause register.** Original issue, device/workload, symptom, suspected subsystem, measured evidence (raw IDs, values), strongest competing explanation, severity, confidence, functional constraint, proposed action. Cover every original issue including those not directly addressed by benchmark.
4. **Device comparison.** Side-by-side phone vs low-RAM TV using correct strata and a clear baseline. Feed-count × scope × fps coverage; quality/atlas cost; memory and smoothness trade-offs. Show representative absolute values and detailed appendix for all 1–8 combinations. Mark untested cells, do not replace with interpolation unless explicitly labeled.
5. **Strategy scorecards.** For each backend/strategy and relevant combination, compare control and candidate, measured activation, PSS/heap/native/graphics, CPU, 1x/1.5x submissions/gaps, buffering/seek, GC, startup, endurance/retirement, correctness, device applicability and risks. Separate screen, repeat, endurance and standalone HUD evidence. Include matched samples/block consistency, raw evidence refs, worst regression, uncertainty. Display Pareto tradeoffs, not a single opaque score. Address all 88 coverage rows and 26 evaluated candidates.
6. **Memory/ownership budget.** Explain composition of memory without double-counting overlapping counters; identify biggest controllable and uncontrollable owners, peak and steady state, teardown, marginal feed/HUD/quality cost, TV constraints. Quantify possible savings only when evidenced, with ranges and absolute MiB; no guarantee that emulator delta transfers to physical hardware. Define realistic targets and guardrails for owner approval (PSS, available RAM, peak, retirement, stability), not arbitrary limits presented as facts.
7. **Smoothness/latency analysis.** Producer vs decoder vs GL/surface/HUD vs memory pressure, 25/50fps, 1x/1.5x, seek and refresh-rate considerations. Explain frame gaps and dropped output, not merely average fps. Distinguish actual measured correlated submits and latches from physical 50fps. Identify interventions with best expected payoff and evidence confidence.
8. **Functional and 28-requirement traceability.** All HUD/B972/R4 plus relevant prior plans. Explicit no-regression checklist for phone/TV, DRM, login, native single player/decoder, multiple decoder option, audio/CC, cast, timing/map, UI/presets and quality. Address all known bugs/constraints and note which require physical or live data validation.
9. **Recommended architecture/options.** At minimum compare preserving current architecture and optimizing high-cost owners; device-aware selection of only evidence-supported renderer/quality/resource policy while preserving all features; targeted backend changes/other candidate experiments. Consider per-device/per-load rather than one universal winner. For each option: expected improvements, absolute/relative evidence, impacted components, risk, dependencies, compatibility, fallback behavior, confidence, reversibility, functional acceptance and reasons to choose/reject. No broad rewrite unless strongly supported. Separate immediate low-risk actions, candidates worth physical A/B, and unsupported approaches to defer. Do not recommend removing feeds, overlays, captions or other features as a hidden workaround. If a workload cannot reliably meet target on low-RAM TV, explain tradeoffs transparently and propose a user-visible adaptive policy only for approval.
10. **Consolidated implementation plan for approval.** A single coherent plan with requirement IDs, ordered workstreams, precise code areas and tests, measurable gates, no-regression and rollback strategy. For each proposed change identify supporting evidence and how to prove it. Prioritize high impact and low risk; distinguish implementation completion from device validation. Do not implement now. Do not resume old plans automatically.
11. **Physical acceptance plan.** Smallest high-information matrix for S22 Ultra and TCL TV, actual legitimate F1 TV playback + archive, 1–8 feed cases selectively, OFF/MAP/TOWER/BOTH, quality, 25/50fps, 1x/1.5x, seek, 60/120 Hz where supported, protected and clear, software DRM TV setting, stable route/decoder ownership, map/tower correctness, audio/CC and cast. Include representative worst-case and user layouts, repeated matched comparisons, low-RAM availability, cold vs steady state and retire. Use phone-only workflow: ADB/aShell/Bugjaeger/Perfetto only where permission supports; respect two-script start/stop diagnostic requirement and previous hangs/permission issues. No root-only or PC-only dependency. Establish acceptance gates and quantitative delta method before tests. A physical 50fps or smoothness claim must be measured using suitable device evidence, not emulator counters. No automatic new build.
12. **Evidence gaps and next decision.** Explicit unresolved measurements, precise narrow experiments if truly required, why they are decision-changing, what would confirm or falsify the hypothesis, risk of proceeding without them. Distinguish decisions already supported from decisions needing owner approval/device tests. End with a clear recommendation and owner decision points, not a vague request for another full analysis.

Optional durable attachments: normalized measurement CSVs, a data dictionary, a detailed MD report, compact chart/table appendix and decision matrix. Maintain provenance per row and include all numeric units, calculation formulas and limitations. Don't dump giant logs in chat; summarize with exact artifact/member/run references and relevant line/timestamp identifiers. Ensure the owner can review on a mobile device.

### 9.1 Acceptance logic for recommendations

A candidate is not a production winner merely because green CI ran, a short screen scored highly, mean PSS decreased, a renderer had lower CPU, or a software-emulator figure increased. Require a consistent matched result in relevant workloads, active implementation, no material regression in video pacing/gaps/buffering/seek/GC/memory growth or lifecycle, sustained proof where available, supported target APIs, preservation of all functional requirements, and separate physical acceptance. If a candidate is inconclusive, determine whether the blocker is a real regression, lack of matched evidence, unsupported measurement, inconsistent repeats, or gate logic. Do not override the result to please the owner. Propose a prioritized, evidence-backed path, with a retained stable fallback and explicit rollback. Cross-device divergence is valid; an approach that helps TV but hurts phone needs a conscious policy decision, not a universal default.

---

## 10. Practical execution notes for the new chat

- The owner has no PC and relies on ChatGPT, GitHub, Composio, and on-device tools. Use connected GitHub tools, repository archive download and Python remote workbench, with pagination and bounded temporary storage. Access private repository data through authorized connectors. If a session changes, re-discover schemas; do not assume previous Python globals survive. Check exact imported module paths and source SHA; old Python module caches previously caused confusion in a validation sandbox.
- Start with summary JSON/CSV and final decision to create a complete ledger, then drill into raw artifacts systematically. Never count copied archives twice. Track coverage in a machine-readable index. Download each archive once, verify digest, extract needed data, record inventory and provenance. Prefer batched parallel downloads within storage limits. If files expire, report precisely which data is missing, use verified existing summaries with stated limits, and seek approval only if a targeted repeat is indispensable.
- Reproduce calculations in Python with deterministic grouping, pair identity and explicit units. Use standard library/pandas/numpy where available. Provide source refs and reproducible derivations. Cross-check report's stated numbers against raw logs and manifests. If a metric is absent, leave missing rather than substituting zero.
- Do not repeat the full CI pipeline to get data. Do not cancel runs, rerun failed jobs, dispatch a new build, modify branch, publish APK, alter settings, remove experiments, or implement any optimization. Current task is analysis and decision support. Owner explicitly requested this handover commit only. Get explicit approval for any subsequent mutation, and make consolidated changes rather than small disconnected fixes.
- Be transparent about blockers, confidence, decisions made without guidance, incomplete retrieval, and the distinction between app test and emulator infrastructure. No unsupported claim of 100% production completion. No promise of future work without tools; perform available work in the current conversation and disclose if limited.
- Write in clear natural English without corporate jargon. The owner is a lead business analyst, not a coder; include a decision-oriented explanation, simple definitions for technical terms, and deep technical appendices. Avoid superficial reassurance or generic performance advice.

## 11. Final instruction to paste in the new chat

Read the entire file `docs/handovers/PITWALL_POST_1018_COMBINED_EVIDENCE_DEEP_DIVE_AND_ARCHITECTURE_DECISION_2026-12-02.md` on branch `feature/architecture-g-rust-stitching` in `cooldarshak/the predecessor project` and follow its full instructions. Build 1018 is green; the strategy was to continue only failed/skipped/dependent stages from the same measured APK, not repeat 1015. Combine all accepted evidence from 1015 through 1018, including host/native, G.0, HUD, Rust screening, adaptive, sustained and historical failures, with exact provenance and no duplicates. Read all relevant plans and source, audit and investigate every result, perform a rigorous deep dive of all memory, Android TV, phone, frame pacing, native ownership, map/tower, and other original issues. Present a complete evidence-backed comparison and recommendation that helps us decide the best approach for Pitwall while preserving all functionality. Leave no stone unturned. Do not just produce a plan for analysis; do the analysis. Do not start coding or trigger another build. Return a detailed consolidated decision report and an implementation/acceptance plan for my approval.
