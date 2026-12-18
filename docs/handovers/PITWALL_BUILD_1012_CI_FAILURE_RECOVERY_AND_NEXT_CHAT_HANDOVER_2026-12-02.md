# Pitwall F1 TV — Build 1012 CI failure recovery and next-chat handover

**Date:** 2026-12-02 (IST)  
**Repository:** `cooldarshak/the predecessor project`  
**Branch:** `feature/architecture-g-rust-stitching`  
**Application code commit under test:** `d8345650c7e69e67505d2c062c2e41b1b102c130`  
**Build:** 1012  
**GitHub Actions run ID:** `46859826120`  
**Run:** prior repository actions/runs/46859826120  
**Workflow:** `.github/workflows/android-debug-apk.yml`

This file is a continuation prompt for a new ChatGPT conversation. Read it in full. The purpose of the next conversation is to establish the real status of Build 1012, identify every remaining failure, and continue the existing project without restarting the architecture or repeating speculative fixes. The handover itself is documentation only; its later commit is not the source SHA of Build 1012.

## 1. Mandatory first action in the new chat

1. Connect to the existing GitHub repository and verify the current branch HEAD, latest workflow runs and exact run 46859826120. Distinguish the tested application commit from this documentation-only handover commit and any subsequent commits.
2. Check the actual status of Build 1012 immediately. List **all** jobs, including skipped/cancelled/pending jobs and each failed step. Paginate the Actions jobs API rather than relying on a wrapper that returns only the first page. Obtain job IDs, timestamps, actual run duration, status and conclusion. If a newer run exists, explain its relationship to 1012; do not silently substitute it.
3. Inspect the actual logs and available artifacts for any failed job. Download raw instrumentation output, crash logs, exit-info, Gradle profiles and JVM XML reports as applicable. Report the first underlying exception, source file and line, affected phone/TV profile and whether failure is production, test synchronization, CI infrastructure or an unresolved cause. The final gate may be a consequence, not a separate defect.
4. Report the result to the user before expanding scope. If 1012 is still running, report the exact active step(s), completed gates and remaining checks. Do not pretend it has passed; do not cancel it or dispatch another run just to check status. If the user requests fixes, use the evidence-led process below; the initial status-check request alone is not authorization for unrelated application changes.
5. If green, clearly state that it is an intermediate emulator proof, not a distributable APK, exhaustive research completion or physical-device acceptance. Present the actual duration and cache behavior. If failed, account for every failure and state which earlier failure paths were actually exercised.

### Initial snapshot captured when preparing this document

Build 1012 was in progress. The following statuses were read directly from the Actions jobs API; recheck them because they can change:

| Job | Job ID | Snapshot |
|---|---:|---|
| Test and build debug APK | 143385899173 | In progress: Run unit tests, including Kotlin analysis of real synthetic feeds |
| Native kernel, host regression and browser validation | 143385899207 | Success |
| M66 exact Media3 allocator proof (no APK) | 143385898827 | Success |
| M75 isolated native stitching proof (no APK) | 143385899225 | In progress: Compare exact Kotlin clear reference against native outputs |
| Android JVM boundary verification (no APK) | 143385901416 | Skipped by selected workflow mode |

No Android correctness result or full JVM pass for 1012 had been established at this snapshot.

### Exact Build 1012 dispatch inputs

```json
{
  "android_emulator_proof_only": true,
  "rust_feed_matrix_proof": false,
  "rust_adaptive_proof": false,
  "hud_deep_proof": false,
  "android_test_layout": "parallel"
}
```

These inputs deliberately prioritize the existing G.0 Android correctness and performance gates before expensive additional Rust research. The exhaustive Rust matrix and deep HUD modes remain available; they are not being executed in this run. Do not claim the entire research inventory ran. Do not remove mandatory validation to get a green result.

## 2. Project constraints and user expectations

- Android phone and Android TV application for legitimately entitled F1 TV playback, with native Rust HEVC/CMAF stitching, one Media3 player, one Widevine session, one video decoder and one output surface for the single-decoder mode. Preserve the existing multiple-decoder option as well.
- Preserve account/login, DRM and TV software DRM, playback, captions, commentary/audio, feeds, layouts, map, timing tower, remote/D-pad interactions, Google Cast and Pitwall Cast. No DRM circumvention, no paid OpenF1 service, no proprietary replacement architecture.
- Physical reference devices: Samsung Galaxy S22 Ultra and TCL 55C655 Android TV (Android 12, low-RAM class). Android 12/API31 minimum remains mandatory. Emulator proofs are not physical playback FPS, memory or Widevine acceptance.
- User operates from a phone and uses GitHub Actions; do not require a PC. Keep existing signed upgrade path, signing secrets, APK provenance, native build IDs and exact-source bundle protections. Never put secrets, signing keys or distributable APKs into general-purpose caches.
- User is extremely frustrated by repeated failed builds since 979–1011. They want actual implementation, root-cause investigation across surrounding code, and consolidated fixes, not promises, fabricated completion percentages, isolated patches or repeated speculative runs.
- Existing approved workstreams HUD-01..07, B972-01..13 and R4-01..08 and their tests must be preserved. No unapproved renderer promotion or rollback of functioning features. Build 956 was an earlier signed-off baseline; this branch has explicit subsequent development. Do not reset to 956 or another old build without authorization.
- User's performance target is an efficient free CI pipeline, ideally a warm APK job below 10 minutes and substantially shorter end-to-end runs, without sacrificing meaningful coverage. This target is not yet proven. Ten-minute stress tests, 100 seeks where required, and full benchmark modes must remain intact.

## 3. Source material to inspect, not merely cite

Start with the exact tested SHA and then inspect current branch differences. Read relevant sections of:

- `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` (especially Build 999 onward, post-1005 through post-1011).
- `docs/handovers/BUILD_1001_RUNTIME_AUDIT_2026-12-02.md`
- `docs/handovers/BUILD_1002_GAME_ENGINE_DEEP_DIVE_2026-12-02.md`
- `docs/handovers/RUST_FEED_MATRIX_COVERAGE_2026-12-02.md`
- Earlier HUD/B972/R4 master plans and handovers referenced from the audit plan. Locate them in the repository; do not infer requirements from filenames.
- `.github/workflows/android-debug-apk.yml`, `app/build.gradle.kts`, `gradle.properties`, `scripts/ci_compile_cache.gradle`.
- `scripts/run_rendernode_instrumentation.sh`, `scripts/emulator_shards.py`, `scripts/ci_workers.py`, `scripts/rust_feed_benchmark.py`, `scripts/ci_adaptive.py`, `scripts/architecture_g0_stage.py`.
- All implicated production classes and corresponding unit/instrumentation tests listed below. Compare commits and logs, not just the previous assistant's claims.

## 4. Failure history and exact continuation points

| Build | Run ID | Source commit | Verified findings / correction history |
|---|---:|---|---|
| 1005 | 46808222200 | 83875fe7e33fd7ba059a9198029c1349f0e6b696 | APK job ~27m08s. Many emulator and Rust jobs; correctness and some Rust cases failed. |
| 1006 | 46822152860 | 0885b1595f719fc4bb56cc5e905f934fb3ffed3d | APK ~25m. Over-consolidated workers led to very long jobs; six logical correctness failures. |
| 1007 | 46835074393 | c46c08416cf5c22370cef9b33524f16c3adb61a0 | APK ~18m25s. Introduced duration-balanced quick/screen/exhaustive modes and early correctness gates. |
| 1008 | 46838136856 | 879c7bca944cbd05333590f1f176498736351337 | APK ~16m55s, native checks passed; six phone/TV integration, minified and route-soak workers failed. |
| 1009 | 46844505035 | 15f39a8de263dd400921dfa4830780913a748ad1 | Four of six previously failed workers passed. Both integrations still failed after TAB/focus, unresolved tile:991:header-title. |
| 1010 | 46850085884 | 6e13ad5f717ce42fb023887a951e2696fada8033 | APK ~20m51s. Phone Cast focus integration failed; both route ownership soaks failed. TV integration and both minified proofs passed. |
| 1011 | 46856629504 | 0891b69f936886da7e201e72354aa10d1a7ac446 | JVM suite: 1322 completed, 1 failed, 1 skipped. Native/host/browser, M66 and M75 passed. APK assembly and Android tests not reached. |
| 1012 | 46859826120 | d8345650c7e69e67505d2c062c2e41b1b102c130 | Current run; obtain live status. |

### 4.1 Build 1011: latest blocker — Cast disk quota test

APK job ID `143374816897`. Failing Gradle task `:app:testDebugUnitTest`. Failure:
`BakedCastHlsSessionTest.expiredUnpinnedDiskQuotaCanBeReusedBeforeNextPublication`.

Stack: `BakedDiskQuotaException: Baked Cast retired media exceeds bounded disk budget` at BakedCastDiskStore.put line 95, BakedCastHlsSession.publish line 126, append line 53, test line 130 (1011 source). The JVM invocation reported 4m54s. A completed HTTP Content-Length read does not prove server-side lease release. A test may race the server's finally block; that is the reasoned diagnosis, not yet proven by a passing 1012.

Commit d834565 changes four files:
- `app/src/main/java/app/the predecessor project/cast/ComposedCmafRelay.kt`: close the body lease after successful response flush and before first-response logging; retain idempotent finally close for exceptions.
- `app/src/test/java/app/the predecessor project/cast/BakedCastHlsSessionTest.kt`: use a real bounded socket and validate HTTP 200, Content-Length and actual EOF before advancing the fake serving clock; sixteen repeated expiry/reuse transitions at exactly one retired-file quota.
- `app/src/test/java/app/the predecessor project/cast/RelayResourceStoreTest.kt`: direct pinned/expired disk test, ensuring expired URI cannot be reacquired, admitted reader retains exact bytes, quota refuses another allocation until final release, then permits reuse.
- Audit plan documentation.

Do not increase the disk quota, drop expired URI promises, ignore active leases, suppress timeouts, or weaken rollback. Review `BakedCastDiskStore.kt`, `BakedCastHlsSession.kt`, `RelayResourceStore.kt`, `ComposedCmafRelay.kt`, `BakedCastDiskDirectory.kt`, `BakedCastLiveSession.kt`, disk tests, and all related retirement tests. The current failure was not caused by the TV crash. Build 1012 must prove the JVM tests actually pass.

### 4.2 Earlier Android blockers still awaiting proof

Build 1010 failed three critical workers. Check their corresponding logical gates in 1012; they were not reached in 1011.

**Phone Cast integration:** `BakedCastCaptureAndroidTest` initially could not seal a stable Cast revision after tile-header focus. 1009 logged unresolved tile:991:header-title. Commit 6e13ad5 added leaf-local draw invalidation and diagnostics to `BakedVisualOwner.kt` and `BakedViewerRevisions.kt`, real focus acquisition/release proof in `Viewer.kt` and instrumentation. In 1010 all owners resolved but phone focus clearing did not create the expected revision. 0891b69 changed the test to transfer focus to a separate actual focusable target outside the captured scene; keep real pixel parity, revision checks and actual focus assertions. Check the actual source and current test result; do not assume the earlier proposed focus fix works.

**Phone route soak:** archive Cast old reader did not close; socket read timed out. 0891b69 synchronized socket admission/retirement in both `SceneCastRelay.kt` and `ComposedCmafRelay.kt`, added exact remote-port admission evidence to `ArchiveStartupPlaybackAndroidTest.kt`, and added repeated partial-request retirement JVM test in `RelaySocketDeadlineTest.kt`. A timeout is not EOF/reset and must never count as success. Verify no accepted socket escapes revocation, no queued task can keep an admitted socket, and retirement remains fail-closed.

**TV route soak:** actual process crash around 100 seconds into Build 1010. Old diagnostic script did not capture a native stack; root cause remains UNKNOWN. 0891b69 added actual Activity-destruction acknowledgement in `SingleDecoderSceneTestActivity.kt`, waits in HUD/decoder/archive fixtures, stage markers in `R4RouteOwnershipSoakAndroidTest.kt`, and continuous crash/process/codec diagnostics in `scripts/run_rendernode_instrumentation.sh`. This is a lifecycle-race mitigation, not a confirmed crash fix.

Inspect `pitwall-route-soak-crashes.log`, `pitwall-route-soak*`, `pitwall-gate-failure-*.txt`, Android crash/system buffers, dumpsys activity exit-info, memory and codec evidence. If 1012 crashes, identify actual native signal/backtrace or LMK/Java failure and stage before changing production lifecycle code. Distinguish real application crash, instrumentation process death, emulator instability and test harness failure. Do not remove the soak or shorten its ten-minute duration.

### 4.3 Previously fixed but must not regress

Minified proof on phone and TV: real R4UpgradeProof/Trace class linkage, benchmark Kotlin source inclusion, DEX verification, custom runner lifecycle and replay-index boundary semantics. Raw HUD touch/D-pad and stationary raw renderer lifecycle: API31/32 same-process input forwarding, guarded API33+ touchable region, gesture completion, surface readiness, scroll idle and parity. Cast clipped PIT text ownership and root/descendant draw readiness. API36 mutual TLS. Verify existing strict gates; do not reintroduce the old failing behavior by broad changes.

## 5. CI duration and optimization status

Measured APK-job durations (not end-to-end durations): 1005 27m08s; 1006 ~25m; 1007 18m25s; 1008 16m55s; 1010 20m51s. Build 1010 end-to-end failure was around 30 minutes. Actual 1010 APK timing from logs: Gradle verify ~7m25s, APK assembly/R8 ~6m32s, Rust ABI ~1m33s, Kvazaar ~51s, Python tests ~48s, inventory ~41s, overlay fixture generation ~38s, remaining setup/verification/uploads ~2m22s, cache save/job completion ~1m21s. These are grouped estimates from step timestamps, not independent task CPU times. Do not reuse them as 1012 timing.

Implemented in successive commits, subject to measured CI verification:
- correctness-first G0 integration/minified/route-soak/TLS gate and separate native checks; expensive research blocked on correctness failures;
- duration-balanced workers and isolated emulator reuse, exact logical inventory, original evidence retained;
- quick/screen/exhaustive research protocols, selection and six-pair repeated comparisons, ten-minute sustained candidate stage;
- Java/Kotlin compiler cache, trusted-branch Gradle cache writes, exact-source native release compiler cache, bounded CPU/heap allocation, single canonical Swappy JNI stage;
- camera fixture cache with validation, same-build checkpoint recovery (strict source/bundle/APK/guest identity, incomplete paired groups repeat together), timing-history scheduling and raw evidence verification;
- 0891b69 moved duplicate host regressions and browser validation to parallel native/host gate; compatible compiler/linker/libc fingerprint instead of weekly image key; allows AGP-supported input-keyed D8/R8 caching only; Gradle profiles; fresh tests/lint/signing/packaging retained.

Pending or not proven:
- independent parallel APK variant assembly, safe clean emulator snapshot caching, additional sccache, dedicated regression-only dispatch, verified reusable 25/50fps overlay fixture cache;
- actual cache-hit savings (especially generated BuildConfig version/timestamp inputs, Kotlin compile and R8), historical scheduling and checkpoint recovery across real CI runs, full adaptive workflow success;
- correctness and physical performance acceptance. No 100% CI-plan completion claim.

Prior plan IDs CI-V2-01..15 cover correctness preflight, adaptive duration, progressive selection, worker duration, fixture reuse, compiler caching, emulator snapshots, parallel independent build tasks, incremental evidence, checkpoints, historical scheduling, automatic analysis, harness optimization, regression-targeted testing and exhaustive final validation. Audit actual source and report each ID as implemented/partial/pending and separately runtime verified/unverified before claiming completion.

For further optimization, use actual 1012 step times and Gradle profiles, cache hits/misses and critical-path dependencies. Do not turn the active build into another experiment. If split APK assembly is proposed, preserve shared canonical native inputs, signature, version, source and exact byte evidence; ensure it reduces wall time rather than duplicating large tasks. Cache snapshots only if pristine, keyed to emulator/system image/profile and compatible environment, with no application state or account secrets. Keep costs to free standard GitHub runners.

## 6. Research coverage that must remain available

Exhaustive Rust feed inventory: 3,716 trials, including 3,136 screening, 120 quality trials, 432 repeat trials, 28 endurance trials. Two playback-speed phases per trial: 1x and 1.5x; 25/50fps as configured; 1–8 real independent HEVC feeds, one player/decoder via actual Rust composition (one feed pass-through); phone and low-RAM TV; OFF, MAP, TOWER, BOTH HUD states. SD 1024x576 all counts; 1280x704 configured 1/4/8 counts; 1920x1088 configured 1/2/4 counts at 50fps. Preserve 44 renderer variants and 390 G0 benchmark trials where applicable. Full inventory is authoritative in scripts, not this summary.

Quick: 568 short screening/quality cases, seven selected named variants as configured, 10 seconds per speed phase. Screen: 3,256 short screening/quality cases. Exhaustive: full-duration original inventory, not a short substitute. Adaptive: active matched candidates, six counterbalanced pairs and qualified sustained comparisons. No automatic production promotion. Incomplete or unsupported activation is not a win. Raw evidence hashes, exact APK bundle/source, matching guest and test configuration, CPU/PSS/GC/throughput and other metrics must remain valid. Preserve 100 seeks and ten-minute stress requirements.

Full exhaustive research cannot reasonably fit a 30-minute wall-clock target on free standard runner concurrency; distinguish reduction in redundant setup from reduction in experimental measurement work. Do not misrepresent emulated fresh submissions as physical device FPS.

## 7. Evidence-led continuation checklist

When authorized to fix failures:

1. Verify all previous and current failing jobs, exact commit/source, failed step and raw logs; map dependencies and distinguish cascading skips.
2. Inspect production and corresponding tests, synchronization, cleanup, exception paths, related ownership classes, Android API guards and minified build behavior. Make a consolidated change set with focused regression tests; do not merely replace assertions or retry a failure until it disappears.
3. Validate actual Kotlin/JVM/Android code wherever available. A remote workbench may lack JDK, SDK, adb and Kotlin compiler; state that limitation explicitly. Python tests, YAML checks, bash syntax and git diff checks are valuable but are not evidence of Android success. Use GitHub Actions for actual verification; do not report green before it is green.
4. Preserve diagnostics on failures and strict final publication gate. Compare all job results, not just APK compilation. Keep prior evidence; do not dispatch/cancel repeatedly or supersede useful runs without a reason.
5. Commit to the existing branch only, using current HEAD and expected-SHA/fast-forward protection. Record exact files, commit and run ID. Verify the remote ref after committing. Dispatch only when appropriate and authorized. No force-push, branch reset, account secret disclosure, or unrelated application changes.
6. When 1012 is green, report the actual tested scope and remaining research. Before resuming long matrices, confirm the desired next mode. If the user authorizes completion of the full research plan, run required modes and analyze evidence, then seek real phone and TV acceptance. Do not publish a proof-only APK as a user-installable release.

## 8. Tooling and reproducibility notes

GitHub connector is available in prior chats. Typical operations: fetch_workflow_run_jobs, fetch_workflow_job_logs, fetch_workflow_run_artifacts, download_workflow_artifact, fetch_file, create_commit, update_ref, create_file. Discover exact current tool schemas before using. The jobs wrapper returns only first page; use paginated API through authorized connector (e.g. GITHUB_LIST_JOBS_FOR_A_WORKFLOW_RUN with per_page=100 and page). Retrieve timing timestamps from raw logs and API. For larger source audits, use a fresh clone of the exact branch or SHA in an available remote workbench, verify git status and HEAD, and keep local uncommitted user changes intact.

Prior workbench clones are historical and may not persist into the next chat. Do not assume access. In previous sessions GitHub Actions dispatch used GITHUB_CREATE_A_WORKFLOW_DISPATCH_EVENT for android-debug-apk.yml with JSON-encoded inputs and verification through GITHUB_LIST_WORKFLOW_RUNS_FOR_A_REPOSITORY. Connector access errors must be disclosed; do not invent logs or commits.

## 9. Copy-ready initial instruction for the new chat

Read this entire handover from GitHub and all directly relevant referenced source, plans, tests, commits and raw artifacts. First check the live status of Build 1012 (run 46859826120), current branch HEAD and any newer runs. Give me a complete job and failure status, including exact first underlying exceptions, whether the previous phone Cast focus and both route-soak issues were exercised and resolved, and the actual APK-job/end-to-end duration and cache behavior. If it is running, tell me precisely what is running and what passed; do not trigger a duplicate build. If it failed, identify every failure and the underlying evidence, including crash artifacts, before proposing corrective implementation. Do not claim that Python tests establish Android correctness or that an intermediate proof completes the full research plan. Preserve the existing architecture, every approved feature, test coverage and ten-minute stress duration. Do not make unrelated changes. I need verified results, not another speculative build or completion claim.
