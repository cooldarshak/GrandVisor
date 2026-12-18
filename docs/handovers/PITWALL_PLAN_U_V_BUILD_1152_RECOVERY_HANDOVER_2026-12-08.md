# Continuation prompt: Plan U/V implementation complete — restore playback and deliver a green phone APK

**Copy this entire document into the new chat, or instruct the new agent to read it from the repository.**

## User request and working instructions

Continue work on cooldarshak/the predecessor project, branch **feature/architecture-g-rust-stitching**. The approved Plan U (U-00–31) and Plan V (V-01–32) mandatory source implementation and guarded experimental/diagnostic mechanisms are already coded. Do not restart the plans, rewrite the architecture or repeat the source audit. The urgent task is to **finish fixing the latest build and publish a verified signed APK for physical Samsung testing**. Conditional optimizations remain evidence-gated as specified by the plans; physical performance qualification is not complete.

- Keep committing and pushing to the same feature branch, not main.
- Provide progress at approximately 10-minute intervals, using actual evidence instead of invented percentages.
- Fix the root cause, run appropriate local checks, then trigger a replacement build when needed. Reuse proven unchanged native/fixture prerequisites to minimize build duration. Do not publish a failed candidate or weaken a test to pass.
- Target under 20 minutes for a successful focused build where practical; infrastructure delays can occur.
- The user is understandably frustrated by repeated regressions. Prioritize basic Play/startup and correct moving video, then multiview, then performance measurement. Do not claim Netflix-like instant playback, CPU reductions, or physical validation based on CI alone.

## Repository and authoritative context

- Local checkout: /workspace/the predecessor project, local branch work; remote feature/architecture-g-rust-stitching.
- Latest runtime/source checkpoint at handover: **0e7200087ffe65d3f27e1db775972698d5671467**. A subsequent handover-only commit does not change code.
- Read these committed files first:
  - docs/PITWALL_PLAN_U_FULL_SOURCE_AUDIT_AND_RESOURCE_OPTIMIZATION_2026-12-08.md
  - docs/PITWALL_PLAN_V_INSTANT_PLAYBACK_AND_RESOURCE_OPTIMIZATION_2026-12-08.md
  - docs/PITWALL_PLAN_U_V_IMPLEMENTATION_LEDGER_2026-12-08.md
- Ledger includes all 64 source checkpoint dispositions, commit lineage, conditional deferrals and Build 1151 passing evidence. It is NOT a physical release certificate.
- Plan S/SF handover reference: prior repository blob/465d31995ca63529d64693c004a00cccdf11c8dd/docs/handovers/PITWALL_PLAN_S_SF_CONTINUATION_HANDOVER_2026-12-08.md

## Latest physical regression: ordinary Play does nothing (Build 1151)

User supplied:
`/workspace/.codex-attachments/b8ab1408-7b58-440d-9131-39ace5f419b0/7d827714-2f33-4144-bf92-f5f807ca0836/pitwall-20261208-173756-419.log.txt`

**Confirmed root cause, not a network or decoder guess:** 15 startup exceptions with the same stack, before a video player successfully starts. The offer succeeded; the exception is java.lang.NullPointerException in Media3 MaskingMediaSource.PlaceholderTimeline.getWindow, called by FeedPlayer.windowStartMs, called synchronously from FeedPlayer.onTimelineChanged during constructor setMediaItem. The Plan U/V cached Timeline.Window field was declared after the init block; diagnostic logging enabled made the callback access it before initialization. Repeated taps created failed feed owners. Do not tell user to disable logs as the solution.

**Already fixed in 0e720008**:
- Revert unsafe instance timeline-window cache to constructor-safe method-local Timeline.Window in FeedPlayer.windowStartMs; preserve existing archive origin, empty/index/placeholder/TIME_UNSET guards.
- Regression test: app/src/test/java/app/the predecessor project/CastHandoffTest.kt, diagnosticEnabledStartupHandlesSynchronousPlaceholderTimeline, SDK 36, diagnostics recording true, actual FeedPlayer construction for HLS and DASH. Test fails on pre-fix source with EXACT matching stack (local /tmp/1151-startup-repro3.log), passes on fixed source (/tmp/1151-startup-fixed.log). Reflection is test-only to set private recording flag, restored in finally. Added exact method to mandatory focused APK workflow and required report class to verifier.
- Full local JVM suite after fix: 1,627 tests, zero failures/errors/skips including the new test. Log /tmp/1152-full-local.log. (The count can vary with configured SDKs; verify XML rather than assuming.)
- Production wiring 96/96, candidate script tests 4/4, actionlint clean. Native code and fixture inputs unchanged.
- The corrected code is already pushed. Do not repeat or undo it.

## Current CI state — IMPORTANT FIRST ACTION

Build **1152**: prior repository actions/runs/48121892676
- Source 0e720008.
- Attempt 1 completed failure, all three prerequisite jobs green, focused JVM passed; Android instrumentation 15/16. Failed job 147675235057.
- Attempt 2 was explicitly initiated with `gh run rerun 48121892676 --failed`. At 17:58 UTC it is **in progress**. Check current status FIRST. Do not launch a duplicate build while the retry is running.
- New failure is NOT the startup NPE. Test `SingleDecoderSceneInstrumentationTest.movesAndOverlapsCameraPixelsWithoutStartingAnotherVideoDecoder` at line 136: "Submitted layout must match the marked source pixels, not request timing". Expected sourceReordered scene; submitted AtomicReference still held prior moved scene. Full log at /tmp/1152-phone.log, or retrieve anew:
  `gh api repos/cooldarshak/the predecessor project/actions/jobs/147675235057/logs > /tmp/1152-phone.log`

### Why that assertion can race; precise correction if needed

In app/src/androidTest/java/app/the predecessor project/scene/SingleDecoderSceneInstrumentationTest.kt around lines 120–136:
1. Test moves scene A from top-left to bottom-right and B vice versa.
2. It then binds sourceReordered (= original destination positions with source indices exchanged). **The actual visual pixel patches in the preceding moved scene and sourceReordered scene are identical** even though window IDs/source mappings differ.
3. captureUntil currently waits only on the pixel predicate. It can immediately accept the preceding moved frame. waitForIdleSync doesn't guarantee the asynchronous GL swap and subsequent main-thread post have completed. The next assertion reads old submitted mapping.
4. SingleDecoderSceneView.kt around 1180 posts onSceneSubmitted(model) after a successful submittedVideo swap, fenced by live surface epoch, current atlas, and current scene equality. Do not publish at bind/request time or bypass those guards.
5. To remove the race **without weakening proof**, extend the bounded captureUntil condition to require both exact marked pixels AND submitted.get() == sourceReordered. Keep final assert, strict one-decoder check and overlap assertions. Optionally additionally require submitted mapping for the preceding move. If retry still fails after bounded wait, investigate actual renderer submission/owner fencing rather than simply increasing timeouts.

If attempt 2 succeeds, verify its signed artifact and supply it to the user promptly; the user can test Play without waiting for speculative work. Still correct the race in test-only code if necessary for future CI, but do not mislabel a build with different source. If attempt 2 fails, diagnose actual latest failing step, implement minimal correction, validate and launch a new focused build. User explicitly wants the new chat to fix any remaining build failure and trigger the new build, not simply deliver a plan.

## Earlier build history and what must be preserved

- 1142 physical baseline: user observed delayed multiview, spinners, high HUD CPU, five-to-one geometry bug. Plan U/V address these; no matched physical improvement evidence yet.
- 1148 failed infrastructure: Ubuntu apt mirror timeout installing FFmpeg; fixed by reusing pinned static FFmpeg cache, commit 4e404bcf. Native/host passed.
- 1149 attempt 1 corrupt Android NDK download; rerun attempt 2 passed native, fixture, host, 15/16 Android but Cast painter-order failed.
- 1150 identical Cast failure. Local actual API31 TCG diagnostics showed even retained, forced fresh and forced root redraw had identical pixels. Root cause: local awaitingLocalMultiview gate hid independent Cast capture's tile/header painters with no preview. Fixed commit 08c8db85: route-specific viewerTileControlVisible; exact tracked atlas always wins, independent capture not subject to local preview gate. Real solid marker forward/reverse/fresh pixel proof, no broad rekey. Local actual Android test passed 195.603s with explicit offline-only slowEmulator arg; normal CI deadlines unchanged. Do not revert this fix.
- **1151 green** (source 628cf160, 9m14s, 291 focused JVM, 16/16 actual Android, signer/ABI/fixture verified); artifact 16194067242. Nevertheless physical Samsung Play was broken via the above diagnostic constructor path. Automated acceptance is not sufficient to claim user playback success. Do NOT ask user to reinstall 1151.
- 1152 is the startup hotfix candidate, pending successful hosted verification/retry.

## Build instructions (cloud and GitHub)

Read cloud-environment runtime skill if available. Cloud has JDK, Android SDK, Gradle caches, Rust/NDK, fixtures and an API31 software emulator. Source env:
```bash
cd /workspace/the predecessor project
source /workspace/the predecessor project-setup/env.sh
export PITWALL_BUILT_AT='Dec 8, 17:00'
export the predecessor project_HEVC_FIXTURE_DIR=/workspace/the predecessor project-fixtures/hevc
export the predecessor project_HEVC_TILE_FIXTURE_DIR=/workspace/the predecessor project-fixtures/tiles
export the predecessor project_HEVC_OUTPUT_PARAMETER_DIR=/workspace/the predecessor project-fixtures/output
export PITWALL_BAKED_TS_FIXTURE_DIR=/workspace/the predecessor project-fixtures/g0/baked-ts
export PITWALL_G0_CMAF_DIR=/workspace/the predecessor project-fixtures/g0/cmaf
export PITWALL_G0_FIXTURE_DIR=/workspace/the predecessor project-fixtures/g0/fixtures
export PITWALL_G0_KERNEL_VECTORS=/workspace/the predecessor project-fixtures/g0/fixtures/kernel-vectors.txt
export PITWALL_G0_SLICE_DIR=/workspace/the predecessor project-fixtures/g0/slices
export PITWALL_GB_CMAF_INPUT_DIR=/workspace/the predecessor project-fixtures/g0/gb-input
bash gradlew --offline --daemon --max-workers=4 -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8" :app:testDebugUnitTest
bash gradlew --offline --daemon --max-workers=4 -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8" :app:compileDebugAndroidTestKotlin
```

If testing only the exact startup regression, add:
`--tests 'app.the predecessor project.CastHandoffTest.diagnosticEnabledStartupHandlesSynchronousPlaceholderTimeline'`.

Static checks:
```bash
python3 -m unittest discover -s scripts -p 'test_pitwall_production_wiring.py'
python3 -m unittest discover -s scripts -p 'test_plan_v_phone_apk.py'
/tmp/plan-v-validator/actionlint -color=false -shellcheck= .github/workflows/android-debug-apk.yml
git diff --check
```
If /tmp files or caches do not survive a new environment, reacquire normally. Do not assume local emulator is hardware accelerated; it is TCG/API31, and proof-only slowEmulator is ONLY for offline Cast fixture diagnostics. CI uses regular deadlines. A signed APK must come from the authorized CI signer; local debug APK is not equivalent.

For CI after necessary code/test changes, commit and push, then:
```bash
git push origin HEAD:refs/heads/feature/architecture-g-rust-stitching
gh workflow run android-debug-apk.yml --ref feature/architecture-g-rust-stitching \
  -f plan_i_phase=plan-v-phone-apk \
  -f resume_run_id=48053665440:48106086138
```
The full baseline is 1140 (run 48053665440), and 1149 attempt 2 (run 48106086138) has the original successful **exact** native and fixture prerequisite artifacts. The retry verifier checks identical native Git tree/compiler/recipe, immutable artifact digest, original source/ABI build IDs, sealed fixture and Swappy proof; it never reuses the old app APK as the new candidate. This works only if those inputs remain unchanged. Host/JVM/Android and signed app/harness are rebuilt. If Rust/build inputs change, use fresh native build with numeric resume_run_id=48053665440 instead. Do not weaken validation or rewrite provenance.

Monitor:
```bash
gh run list --branch feature/architecture-g-rust-stitching --event workflow_dispatch --limit 3 --json number,databaseId,headSha,status,conclusion,url
gh run view 48121892676 --json status,conclusion,jobs
gh api repos/cooldarshak/the predecessor project/actions/runs/48121892676/artifacts --jq '.artifacts[]|[.name,.id,.size_in_bytes,.expired]|@tsv'
```
Use latest run ID for new builds. For a verified transient job failure, rerun failed job only and reuse successful outputs. Wait for actual green conclusion. The artifact is named pitwall-plan-u-v-phone-candidate-NOT-RELEASE. Verify candidate.json (source, original native lineage, APK/test hash, focusedJvmTestsPassed, markedEmulatorTests=16, physicalAcceptance=PENDING) and signed APK hash. Provide the GitHub artifact download link and record success in ledger; no need to trigger new build for docs-only commit.

## User physical acceptance after green hotfix

First: install as an update over existing app, enable diagnostic logs, Standard diagnostic playback profile; open the same race replay and press Play. Confirm actual moving picture before asking for benchmark sessions. If any failure, immediately collect logs and reproduce exact callback/owner path. No disable-diagnostics workaround.

Then:
1. Single-feed cold/warm start; add 1→2→4→8 and replace onboard while incumbent picture stays moving.
2. Main + four onboards, map+tower always ON, remove all onboards one by one and batch. Main expands without tower toggle. Check exact camera, layout, black frames and captions/audio.
3. Seek forward/back, pause/resume and 1.5×; log tap-to-first correct moving picture and longest visible incumbent freeze.
4. Under Plan R real playback benchmarks: Compare ordinary picker preparation, Run real 1/4/8-feed transition matrix, Run automatic progressive Rust playback test (separate, not only Progressive).
5. After basic playback evidence, Compare map and tower CPU, 10-min endurance, Compare media transports. Keep Standard compositor fixed for independent OkHttp/Cronet/Rust HTTP1.1/2/3 comparisons; observed protocol, not configured protocol, and only promote on repeatable paired evidence. Preserve quality/cadence and single-decoder, no arbitrary CPU target floor. Samsung and Android TV each require physical measurement.

**Do not restart Plan U/V implementation. Fix remaining CI and actual playback, deliver a properly verified replacement APK, keep committing, and keep the user informed.**
