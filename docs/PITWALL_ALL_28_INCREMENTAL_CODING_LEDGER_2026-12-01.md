# Incremental coding execution ledger (all 28 requirements)

Application/source HEAD: `b0ee2c40937ff9995a3976203fade7e3ddb663b8`. Previous entry HEAD: `e8a718396bfb057ab11b7194de3ceee80649ce4f`. This ledger is documentation only; build hold remains. All 28 requirements remain open or not fully reverified.

## Method and limitations

The prior handover provides provisional equal-weight binary check counts but not a fully frozen named atomic checklist. This is an **incremental provisional re-score**, not a fresh exhaustive audit. Preserve the prior denominators and uncredited unknowns; only add a single point for each distinct newly inspected coding deliverable below. The prior numerator is carried forward, not independently certified. No code credit for test execution alone or physical acceptance. No 100% completion claim. Shared deliverables may appear in separate requirement workstreams; do not sum the overlapping workstreams as unique engineering effort. A full source/plan/atomic checklist reconciliation can correct these provisional counts and must explain changes. The complete referenced master plan and all raw artifacts have not been re-audited in this session.

## Source changes

- `6be3b01e6caefa4aa09d01a351796cb0157e1d5d`: actual LiveConnection generation-owned ordered IO worker, bounded admission and registration barriers, external callback isolation, queue tests.
- `52fa4afc1c4f5c85205def444145d365905d9fd6`: actual request-path origin gate in direct media/video/audio and default DASH/HLS factory; FIFO foreground single-probe, cancellation and stale-generation checks, speculative deferral, distinct license path. Tests for concurrent requests and DataSource contract.
- `817839707d9289a7ca3dc7f268b4b8e5386b83d5`: HUD sampled PSS/damage fraction/phase latch and paired regression analysis; unknown graphics/presentation retained; six matched paired blocks required for repeated no-regression gain signal, not a win or acceptance.
- `b0ee2c40937ff9995a3976203fade7e3ddb663b8`: live recording tail repair and atomic legacy migration; preserve complete old records and refuse over-budget repair.

## Explicit incremental coding credits

- HUD-05 +1: bounded zero logical damage for stationary/off-screen changes and immutable snapshots with edge-case tests (`HudDamageHistory.kt`, `HudDamageHistoryTest.kt` at `a57e367`/`51b7496`); actual damage-duty fraction analysis and negative cases in `scripts/analyze_hud_candidates.py` and its tests at `8178397`. Count this as one incremental damage-edge-case/evidence deliverable, not window visual acceptance.
- HUD-07 +1: 25 and 50 fps independently selected/repeated with six counterbalanced blocks and mandatory thermal/endurance controls, request identity and rate checks (`scripts/hud_deep_proof.py`, `scripts/test_hud_deep_proof.py`, prior `fd54ee9`; conservative paired regression reporting at `8178397`).
- B972-02 +4: (1) actual generation-scoped worker for append/flush/retire, (2) bounded queued plus in-flight item/character admission, (3) ordered prefix registration and live queue cutover, (4) external listener delivery outside disk worker/admission monitor. Evidence `LiveConnection.kt`, `OrderedLiveRecordingInbox.kt`, `OrderedLiveRecordingInboxTest.kt` at `6be3b01`, prefix and tail tests at `b0ee2c4`. Do not credit actual whole-owner integration, ANR attribution or all negative/race tests.
- B972-04 +1: nearest valid separately covered compatible map and tower candidates with same source/clock identity; `ReplayCoreCache.kt` readPreview lines 106–145 at `8178397`; prior `fd54ee9`/`27fbe2d` and ReplayCoreCacheTest. Do not credit entire readiness, global temporary budget or hit path.
- B972-06 +1: recheck coverage at actual Main-thread publication after IO against latest playhead, independently drop uncovered panels (`LiveTiming.kt` lines 1732–1746 at `8178397`, `ReplayCoreCache.kt` previewAt lines 27–38). Do not credit all load/seek generations or authoritative sequential oracle.
- B972-13 +3: (1) process-scoped actual request admission and one active recovery probe after confirmed outage in inspected direct/default archive paths; (2) stale network observation/permit exclusion; (3) bounded foreground FIFO and speculative deferral/cancellation. `OriginRecoveryGate.kt`, `OriginRecoveryDataSource.kt`, `FeedPlayer.kt`, `tiled/F1ArchiveFeedCapture.kt`, `tiled/F1DashFeedCapture.kt`, `tiled/CmafHttpReader.kt`, `tiled/HevcArchiveVodSession.kt`, `OriginRecoveryGateTest.kt`, `OriginRecoveryDataSourceTest.kt` at `52fa4af`. Other media factories/relay/redirects and Android runtime remain uncredited. No changed DRM or licensing path.
- R4-02 +1: both-rate repeated selection and exact complete independent/combined panel activation counts, tests `scripts/hud_deep_proof.py`, `scripts/analyze_hud_candidates.py`, corresponding test files (`fd54ee9`, `a57e367`, `8178397`). No visual/interaction or protected acceptance.
- R4-04 +1: report phase latch rates separately from submissions and physical presentation; compare actual reported display rate for matched pairs, unavailable explicit. `scripts/analyze_hud_candidates.py`, `scripts/hud_deep_proof.py` and tests at `8178397`. No HWC scanout or actual repeat attribution claim.
- R4-08 +1: fail-closed paired repeated regression/activation analysis, regression tests and unknown capability separation without reducing test duration. `scripts/analyze_hud_candidates.py`, `scripts/hud_deep_proof.py` and tests at `8178397`. No CI speed or serial/parallel equivalence claim.

## Provisional per-ID reconciliation

| ID | Previous | Added | Current provisional | Completed | Outstanding or unverified coding |
|---|---:|---:|---:|---:|---|
| HUD-01 | 11/15 | +0 | 11/15 | 73.3% | Whole-owner atlas/raster/staging bounds, churn and production/failure oracles. |
| HUD-02 | 9/11 | +0 | 9/11 | 81.8% | Capability/error fallback, ownership and complete actual instancing parity proof. |
| HUD-03 | 8/14 | +0 | 8/14 | 57.1% | Shared-clock and full panel lifecycle/geometry/interaction, raw alpha/flags and all map modes. |
| HUD-04 | 7/11 | +0 | 7/11 | 63.6% | Swappy linkage/ABI/license, native runtime and actual owner failure/swap tests. |
| HUD-05 | 7/10 | +1 | 8/10 | 80.0% | Actual EGL window partial update, clip/failure/recreation and visual-trail proof remain. |
| HUD-06 | 12/16 | +0 | 12/16 | 75.0% | Actual ViewerLayers complete transitive revisions and full tower/cache churn parity. |
| HUD-07 | 7/12 | +1 | 8/12 | 66.7% | Actual ADPF, cadence/presentation/fences, sustained owner measurement and full negative coverage. |
| B972-01 | 4/10 | +0 | 4/10 | 40.0% | All map modes, shared clock, complete pure/mixed renderer and protected coexistence parity. |
| B972-02 | 3/10 | +4 | 7/10 | 70.0% | Actual socket/disk/subscriber integration and delayed/reentrant listener, generation/replacement races, bounded ANR evidence; isolated queue tests are not the complete owner oracle. |
| B972-03 | 4/8 | +0 | 4/8 | 50.0% | Real Cast sender/receiver transport, coverage/reconnection, jitter/loss/clock tests. |
| B972-04 | 4/10 | +1 | 5/10 | 50.0% | Full cache source/clock/cancellation, staging/global budget, valid-hit/progressive integration and corrupt cache oracle. |
| B972-05 | 6/10 | +0 | 6/10 | 60.0% | Complete tower fields, dirty regions, glyph ownership, header/scroll/DPAD and renderer parity. |
| B972-06 | 2/8 | +1 | 3/8 | 37.5% | End-to-end load/seek generation at all phases, authoritative empty topics, cancellation and 100-seek sequential oracle. |
| B972-07 | 6/11 | +0 | 6/11 | 54.5% | End-to-end lease/orphan/expiry/authorization cleanup and READY recovery/relay tests. |
| B972-08 | 4/9 | +0 | 4/9 | 44.4% | Foreground service, receiver-load adoption, remote-only lifecycle and actual reconnect/stop tests. |
| B972-09 | 2/10 | +0 | 2/10 | 20.0% | Complete negotiated authorized-clear Android sender and packaged CAF receiver protocol/draw ACK and negative tests. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 4/9 | +0 | 4/9 | 44.4% | Surface owner/epoch, presentation/fence quarantine, recreate/seek/final-picture tests. |
| B972-12 | 4/8 | +0 | 4/8 | 50.0% | Actual complete ViewerLayers transitive revision and capture reuse with nested mutations, caption and layout tests. |
| B972-13 | 5/10 | +3 | 8/10 | 80.0% | Audit all remaining routes (including relay/custom factories and redirects); bounded retry/deadline/byte semantics and real transport/replacement/network flap integration. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 4/9 | +1 | 5/9 | 55.6% | Complete production pure/mixed map/tower parity, geometry, pixels and interactions. |
| R4-03 | 5/7 | +0 | 5/7 | 71.4% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 3/9 | +1 | 4/9 | 44.4% | Actual display present/fence and intentional repeats vs starvation; report cannot substitute for actual measurement. |
| R4-05 | 3/8 | +0 | 3/8 | 37.5% | Clear/protected surface generation, quarantine and rapid lifecycle tests. |
| R4-06 | 3/8 | +0 | 3/8 | 37.5% | Whole-app Java/Rust/native/Media3/graphics/disk ownership ledger, simultaneous arena/cache bounds, stress tests. |
| R4-07 | 3/8 | +0 | 3/8 | 37.5% | Actual minified JNI runtime, ABI/R8/manifest/upgrade compatibility, stalled gate root cause. |
| R4-08 | 5/9 | +1 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Previous | Updated provisional | Pending/uncredited |
|---|---:|---:|---:|
| HUD | 61/89 (68.5%) | 63/89 (70.8%) | 26/89 (29.2%) |
| B972 | 51/121 (42.1%) | 60/121 (49.6%) | 61/121 (50.4%) |
| R4 | 28/65 (43.1%) | 31/65 (47.7%) | 34/65 (52.3%) |

## Verification actually performed

- Standalone Kotlin/JVM harness compiled the exact blob `86d4131af4a5a9947e548e5427bd92e4effa4935` of OrderedLiveRecordingInbox using installed Kotlin/coroutines. Four checks passed: in-flight/queued cap and nonblocking admission, ordered real file append/barriers and failure handling, cancelled registration, reentrant FIFO. Actual LiveConnection Android owner not executed.
- Standalone Kotlin/JVM harness compiled exact `cbba28d1cd314e8614f2aeff4addc49b1c841fcc` OriginRecoveryGate. Four groups passed: eight concurrent requests with exactly one recovery probe, speculative deferral/cancelled probe release, stale network generation, cancelled waiter. This is not real network transport/Media3/Android proof. New DataSource regression sources authored, not run.
- Standalone Kotlin/JVM harness compiled exact `22960acae8b28a15e5baa8e41714a709b3c80f37` LiveRecordingTail. Three groups passed using real temporary files: complete prefix and partial UTF-8 tail, bounded failure with unchanged bytes/multi-block scan, partial header. Migration/actual owner Android tests not executed.
- Newly authored HUD Python regression tests are not yet executed as a full repository suite. Android app/Gradle/JNI proof not run. No measured performance improvement or CI runtime gain; historical 988 successful, 989 and 990 cancelled. No physical-device acceptance. No production renderer default, package, DRM or CI workflow change.
- Build dispatch explicitly held until all three workstreams are actually coding complete. No claim of future work running. Continue actual coding on these open items, not another build.

