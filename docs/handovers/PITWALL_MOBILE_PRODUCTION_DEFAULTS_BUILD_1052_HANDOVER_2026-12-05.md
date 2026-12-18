# Pitwall / the predecessor project — mobile production defaults and Build 1052 handover

Date: 2026-12-05 (Asia/Kolkata)

## 1. Immediate instruction for the new chat — status check only

Read this entire Markdown file and use it as the handover for the current Pitwall project. The immediate user request is **only to check the actual status of Build 1052 and report whether it is green, failed, or still running**.

Do not implement code, change settings, edit documentation, fix failures, rerun jobs, cancel a run, dispatch a workflow, merge anything, or begin another investigation unless the user subsequently explicitly requests it. Do not confuse CI success with physical acceptance. Do not rely on the status snapshot below as a live status; query GitHub Actions again.

Respond concisely: build number, current status/conclusion, and a direct link to the run. If failed, say failed; at most give a short factual indication of failed job names if retrieved. If still running, say so. Do not claim a future completion time or promise to monitor it asynchronously. If the connector is unavailable, explain that live status could not be verified rather than guessing.

## 2. Exact repository and build identifiers

- Repository: `cooldarshak/the predecessor project`
- Working branch: `feature/architecture-g-rust-stitching`
- Workflow: `.github/workflows/android-debug-apk.yml` (Android debug APK)
- Latest **code** commit under test: `48686c740363847f6813a0e981091f91477a7389`
- Commit message: Default video decoder to Single while preserving explicit choices
- Build number: **1052**
- GitHub Actions run ID: `47465826591`
- Run URL: prior repository actions/runs/47465826591
- Code commit URL: prior repository commit/48686c740363847f6813a0e981091f91477a7389
- Last verified status at handover creation: `in_progress`, conclusion null. This is a historical snapshot, not a prediction.
- Previous confirmed green build: **1051**, run ID `47400974396`, code commit `b8c1f7b24fce7cd9cc69a5d65001a4aac99aaa0d`.
- Previous green run URL: prior repository actions/runs/47400974396

This new handover is a documentation-only commit made after the code build was dispatched. Branch HEAD may consequently be newer than the code commit tested by 1052. **Do not search only the new documentation commit for the running build, and do not trigger a new build merely because branch HEAD has advanced.** Use the run ID or the exact code commit above. No additional manual build dispatch is needed for this handover.

### How to check

Use the connected GitHub tools. Fetch workflow runs for repository `cooldarshak/the predecessor project`, commit SHA `48686c740363847f6813a0e981091f91477a7389`, event `workflow_dispatch`; match run ID `47465826591` and run number 1052. Alternatively fetch the exact workflow run directly if an available action supports that ID.

Interpret the workflow's actual status/conclusion:
- completed + success = green;
- completed + failure = failed;
- cancelled, timed_out, action_required and other non-success states must be stated accurately;
- queued / in_progress / waiting / pending = not yet green.

If a newer run genuinely exists, distinguish that run from 1052 and verify the code SHA and workflow instead of silently substituting it. A green individual job or generated intermediate APK is not equivalent to a green final workflow. For a later detailed failure audit, obtain all pages of jobs, not just the first 30, and examine the final APK publication gate. That audit is outside the present status-only instruction.

## 3. User-approved decisions now implemented

| Setting | Fresh installation / missing preference | Existing installation | User control |
|---|---|---|---|
| Mobile renderer | J-MOB-03 (GLES + HWUI) | Migrates to 03 on normal startup | Other profiles hidden behind session-only developer experiments |
| Android TV renderer | Existing original/legacy default | Existing saved choice preserved | Existing TV renderer menu and activation policy retained |
| Processing engine (phone and TV) | Rust requested | Rust requested, stale disabled preference removed | No JVM/Rust selection switch |
| Video decoder (phone and TV) | SINGLE | Explicit saved SINGLE or MULTIPLE preserved | Both modes remain available |
| Software DRM (phone and TV) | ON | Explicit saved ON/OFF preserved | Existing toggle retained |
| Temperature-based playback adaptation | ON | Explicit saved ON/OFF preserved | Existing toggle retained |

Single decoder means the application requests its single-decoder mode where compatible. It is not a guarantee that every source/session can be composed into one stream. Existing runtime admission, safe fallback and retry behavior must remain. Missing or unrecognised decoder preferences now default to SINGLE. The change is a default, not a forced migration of users who deliberately chose MULTIPLE.

Rust is the only **user-selectable production engine preference**, not a claim that every unsupported protected/live/cast path is implemented entirely in Rust. Do not remove automatic compatibility fallbacks, Kotlin orchestration, Android MediaCodec, Media3, authorized Widevine or non-composed playback support merely to make the implementation sound Rust-only.

Software DRM remains ON particularly for the TCL Android TV compatibility requirement. Temperature adaptation remains ON for extended playback, and the application toggle is distinct from Android's mandatory system thermal protections.

## 4. Recent implementation and verification history

### Build 1051 — mobile renderer finalisation

Commit: `b8c1f7b24fce7cd9cc69a5d65001a4aac99aaa0d`

- User approved J-MOB-03 as the primary mobile production renderer after the seven-renderer physical comparison.
- Mobile startup defaults to exact 03 vector: GLES map, HWUI timing tower, TOWER_ONLY panel strategy, no atlas/instancing or coordinated-clock experimental additions, row offscreen enabled.
- Existing experimental profiles retained in the registry; no renderer code deleted.
- Settings > Diagnostics > Developer rendering experiments is OFF on normal restart. Enable for temporary local renderer comparisons and the all-seven-renderer benchmark. Turning off restores 03 and resets legacy overlay mode/performance hints to the normal fallback values.
- Normal mobile settings display the selected renderer read-only; developer-only rendering menus and comparison controls are hidden. Individual diagnostic captures and three-producer verification remain available; normal verification uses 03.
- Separate MobileV2 and TvV2 preference namespaces isolate saved selection, custom vector, last-working profile, legacy overlay mode, overlay performance hints, clear-video SurfaceView experiment and independent texture latch. V1 renderer preferences retained for migration/downgrade. Existing video-surface/texture-latch values retained on migration.
- The TV renderer registry, saved selection, settings and existing activation guard were preserved. TV physical selection is still outstanding. Cross-device research profiles act locally, not as remote changes to the other device.
- Rust preference made always true, legacy nativeRustStitching disabled setting removed, setter and UI switch retired. Actual route reporting and safety fallback code retained.
- 483/483 host regression tests passed before dispatch; 19/19 reviewed Android compatibility guards passed. Mandatory Android correctness gate expanded to seven tests, including actual preference migration checks.
- GitHub Actions build 1051 subsequently confirmed completed successfully. That is CI evidence, not a physical acceptance test.

### Build 1052 — Single decoder default

Commit: `48686c740363847f6813a0e981091f91477a7389`

Four changed files:
1. `app/src/main/java/app/the predecessor project/Settings.kt` — fallback for missing/unknown decoder preference changed from MULTIPLE to SINGLE.
2. `app/src/test/java/app/the predecessor project/DecoderModeSettingsTest.kt` — verifies fresh and unknown defaults plus explicit saved SINGLE/MULTIPLE selections.
3. `scripts/test_pitwall_production_wiring.py` — host checks for default SINGLE and existing software DRM/thermal ON defaults.
4. `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` — records the approved defaults and scope.

Targeted host regression: 58/58 passed. Android 12+ reviewed compatibility guards: 19/19 passed. Coordinated-change contract and staged diff whitespace checks passed. Full Android compilation, unit/instrumentation regression and APK publication for this exact code commit are what 1052 must verify. Do not describe the targeted host test run as a full 484-test run, or as a physical device test.

Workflow dispatched successfully with the established Plan J release inputs:
- plan_i_phase: plan-j-release
- android_emulator_proof_only: true
- rust_feed_matrix_proof: true
- rust_adaptive_proof: false
- hud_deep_proof: false
- host_proof_only: false
- android_unit_proof_only: false
- android_test_layout: parallel
- rust_research_tier: focused

No resume_run_id was used for the changed code commit. Keep exact-source verification and final publication gate intact.

## 5. Why J-MOB-03 was selected

The completed physical comparison used the user's Samsung Galaxy S22 Ultra, four feeds (1080p + three 540p), Rust stitching, one decoder, 1x recorded replay playback and map + timing tower. All seven renderer archives and 49 stage records were collected; not all were originally qualified. The user explained that changing from adaptive to fixed brightness was intentional when turning off the lights. Later fixed-brightness measurements were included with their recorded conditions. RAM capacity on the phone is ample, so absolute RAM is secondary to visual consistency and efficient rendering.

Previously reported comparison highlights (observational data from the physical investigation, not new measurements made for this handover):

| Metric | 03 GLES + HWUI | 04 Game Engine + HWUI |
|---|---:|---:|
| Slow UI frames, endurance | 27.33% | 32.13% |
| Android app deadline misses | 29.76% | 38.61% |
| Fresh map positions/sec | 55.95 | 53.37 |
| Longest map position gap | 65 ms | 144 ms |
| P95 GPU fence completion | 1.883 ms | 2.360 ms |
| Endurance process CPU | 155.64% | 148.71% |
| Combined app + SurfaceFlinger CPU in system trace | 243.1% | 246.4% |
| Median endurance PSS | 702.57 MiB | 636.43 MiB |
| Seek recovery (one trial) | 1.518 s | 1.011 s |

03 was selected for stronger overall frame timing, map consistency and GPU completion latency. 04 remains an internal alternative for map rendering/CPU efficiency. Do not reopen this decision without new evidence or user request. Future subtitles, brief overtake/pit/flag popups and radio events should update independently, avoiding full map/tower redraws. Those planned features were not benchmarked and are not implemented by the default-setting commits.

Battery measurements were affected by a probable 1000x vendor current-unit discrepancy. The hypothesis was supported directionally by charge-counter comparisons but is not physically calibrated. GPU fence timing is not hardware busy-time; hardware utilisation/frequency counters were absent. Some native symbols were unavailable. The four-feed sequential benchmark does not replace 1/8-feed, longer endurance, controlled thermal/battery, physical TV or casting acceptance.

## 6. Project constraints to retain for any future authorised work

- Phone-first mobile implementation is now selected; TV renderer comparison is independent and not yet physically signed off.
- Target Android 12+; retain authorized F1 TV login/entitlement, DRM, captions and commentary/audio, normal layout controls and saved layouts, map/tower customisation, single/multiple decoder modes, Google Cast and Pitwall Cast.
- Architecture G Rust-based low-copy stitching for supported composed playback remains the production request.
- Do not alter main. Do not force-push. Use consolidated coding batches rather than tiny speculative patches.
- User tests on a phone and a TCL 55C655 Android TV; no PC dependency for physical workflows.
- CI target previously requested under 15 minutes; do not weaken regression or evidence requirements just to meet that target. Reuse prior green outputs only where exact compatibility permits. Do not rerun unchanged work unnecessarily.
- Do not say 100% bug-free or physically verified merely because code is committed or CI passes. State measured limitations clearly.
- User prefers direct, natural communication. For a status-only request, do not provide a long architecture recap.
- Never clear existing diagnostic files, benchmark manifests, traces or saved layouts without explicit permission.

## 7. Authoritative documentation for later authorised work

- `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` — consolidated plan including production selection and playback defaults.
- `docs/PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md` — cross-device renderer and event plan, including approved mobile policy.
- `docs/PITWALL_PLAN_J_MOBILE_PHYSICAL_GUIDE_2026-12-03.md` — physical diagnostics and developer experiment workflow.
- `docs/handovers/PITWALL_PLAN_J_AUTOMATED_MOBILE_DIAGNOSTICS_HANDOVER_2026-12-04.md` — earlier automated diagnostics context; superseded where newer production-default decisions differ.

These are reference materials, not permission to start new work in the next chat.

## 8. Outstanding work — do not execute now

First report actual 1052 build status only. Future tasks require explicit direction: physical acceptance of production 03 on phone across 1/4/8 feeds and map+tower/map-only/tower-only/no overlays; full-race endurance and captions/event stress; battery-unit validation; shared BufferQueue/frame pacing investigation; Android TV physical renderer testing; cast overlay smoothness and event UI implementation. No new testing or coding is requested by this handover.

## 9. First response format

Example (replace placeholders using live GitHub evidence):

**Build 1052: [Green / Failed / Running / other verified status].** View build (prior repository actions/runs/47465826591).

Keep it that short unless the user explicitly asks for more.
