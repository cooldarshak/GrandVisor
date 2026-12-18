# Pitwall execution checkpoint, 2026-12-01

Source parent: `2db66ed95dfd48a5545ed471e8f5993295343565`. This checkpoint contains code and tests, not a completed 28-requirement delivery. It does not authorize or trigger a build. The all-workstream build hold remains in force. The full approved requirements and prior provisional percentage table are in [the execution handover](handovers/PITWALL_POST_990_ALL_28_REQUIREMENTS_100_PERCENT_CODING_EXECUTION_2026-12-01.md); the audit there was explicitly partial. The atomic checklist was not fully reconstructed for this checkpoint, so the prior percentages below must not be treated as newly verified current percentages. Unknown checks remain uncredited. Do not infer that unchanged percentages mean the new code has been reviewed or fully integrated.

## Changes and limits

- `ReplayCoreCache.kt` now searches eligible replay windows in distance order for independently covered map and tower data. It combines them only for matching source, starting clock, and compatible shared driver identity. At the later Main-thread publication, `LiveTiming.kt` checks the latest media clock again and removes any panel no longer covered. A preview write skips checkpoints with conflicting driver metadata and can still find an older compatible panel. This is a partial B972-04/06 implementation; it does not establish whole-app memory, source-generation, cancellation, or performance completion.
- `LiveConnection.kt` retains an incoming frame's item and character budget until processing ends, including failures/cancellation, and closes on overflow. It is not the ordered asynchronous recording actor required for B972-02. File append, flush, prefix registration, and callbacks under the recording lock still require the approved work.
- `hud_deep_proof.py`, `emulator_shards.py`, and `OverlayProductionComparisonAndroidTest.kt` extend repeat, ADPF comparison, and endurance proof to separately identified 25 fps and 50 fps sources. Both atlas rates use the same atlas control; selected pairs run six counterbalanced blocks. Active but unpromising candidates still receive the previously required exploratory repeats and are explicitly labeled as having no screening gain. Deep records verify the requested candidate as well as source, order, fixture, durations, and activation. This is not complete HUD-07 or R4 acceptance, and no emulator or device result has been generated for the new code.
- `android12_audit.py` recognizes comparisons written with the version on the left. The current line-level scan reports nine supported-version-dependent production guards. Other reflection, dependencies, desugaring, native dispatch, and SurfacePackage compatibility still require review. A line scanner cannot prove runtime API safety.

## Validation actually performed

- Python script suite: 229 tests ran, 228 passed, one errored because the local sandbox could not create the GnuPG agent socket (`test_encrypted_handoff_and_wrong_key`). This is not a passing complete suite; do not skip or weaken the check in CI.
- Replay cache: 14 JUnit tests passed against the real `ReplayCoreCache.kt`, real extracted replay/timing model code, and lightweight JVM stand-ins for Android/native storage. This is an isolated regression check, not the repository's Android/Gradle test run.
- Live ingress: three JUnit tests passed against the extracted real `LiveFrameInbox` and coroutines; the actual Android connection owner was not run in that test.
- Dedicated Python tests for the changed HUD selector and Android 12 inventory passed. `git diff --check` and relevant script syntax checks passed before commit. The current changes have not been compiled by Android CI or exercised on a physical device.
- Branch Actions at the start: run 990 cancelled, run 989 cancelled, run 988 successful on older source `abcdad63c2eaebf7943c63a2ff026a60482a713c`. Those results are historical. The latest post-990 HUD source and this checkpoint have no new Android proof. No new performance or CI-duration improvement can be claimed.

## Remaining requirement inventory

All 28 rows remain incomplete or not fully reassessed. The percentages are the *previous handover's provisional verified-check ratios*, not a new estimate and not runtime acceptance. A fresh detailed check-by-check ledger must be reconciled against the master plan and actual current source; tests below include authoring as well as runtime proof wherever required.

| Requirement | Earlier provisional code checks | Outstanding or not yet verified |
|---|---:|---|
| HUD-01 | 11/15 | Atlas whole-owner memory, high-churn assets, cleanup/failure, production integration and parity tests. |
| HUD-02 | 9/11 | Instancing activation, capability/error fallback, lifecycle and matched atlas-control tests. |
| HUD-03 | 8/14 | Full panel parity, shared-clock/seek consistency, bounded surfaces, accessibility and lifecycle/fallback. |
| HUD-04 | 7/11 | Swappy native linkage/ABI/license, real owner-thread swap and failure tests. |
| HUD-05 | 7/10 | Damage and clip correctness, reset/failure coverage and real active-window proof. |
| HUD-06 | 12/16 | Production ViewerLayers transitive revision ownership and real nested capture oracle; tower cache parity/churn. |
| HUD-07 | 7/12 | ADPF owner lifecycle, trustworthy cadence/present/fence metrics, sustained proof and all negative paths; new rate wiring needs Android verification. |
| B972-01 | 4/10 | All map modes, full surface parity/interaction, seek/event wake and protected coexistence. |
| B972-02 | 3/10 | Generation-owned ordered asynchronous recording actor, prefix boundaries, bounded in-flight work, reentrant listener/slow-disk tests. |
| B972-03 | 4/8 | End-to-end Cast clock, coverage, reconnection and jitter/loss transport tests. |
| B972-04 | 4/10 | Remaining source/generation/cancellation checks, cache lifetime/global budgets and complete progressive-path tests; checkpoint changes require Android verification. |
| B972-05 | 6/10 | Full direct tower regions, all fields/interaction, bounded glyph/cache ownership and parity tests. |
| B972-06 | 2/8 | Enqueue/post-decode/commit generation checks, authoritative empty topic, 100 mixed seeks and sequential oracle. |
| B972-07 | 6/11 | HLS removed-segment leases, quota/lifetime/termination/recovery and real relay tests. |
| B972-08 | 4/9 | Receiver load adoption, foreground service, remote-only playback lifecycle and reconnect/stop tests. |
| B972-09 | 2/10 | Actual Android sender and packaged CAF timing protocol, negotiation, bounded data, draw ACK and negative transport tests. |
| B972-10 | 3/8 | Full archive startup owner/timing instrumentation, reuse/cancel/fallback and startup tests. |
| B972-11 | 4/9 | Surface/fence/present ownership, quarantine, recreation, stale callback and final-picture tests. |
| B972-12 | 4/8 | Actual transitive ViewerLayers revision and capture reuse, same-clock child mutations and Cast parity tests. |
| B972-13 | 5/10 | Actual cancellable one-probe outage admission on relevant request paths, fairness/network-generation and concurrent recovery tests. |
| R4-01 | 2/7 | Full API, annotation, reflection, dependency, desugaring and native audit; API31 SurfacePackage behavior and tests. |
| R4-02 | 4/9 | All pure/mixed/retained/isolated controls, map modes, pixels, interactions and device attribution. |
| R4-03 | 5/7 | Complete actual ADPF ownership, unsupported handling and sustained metrics implementation. |
| R4-04 | 3/9 | Actual display cadence/present/fence correlation and intentional-repeat attribution, including source-rate proof. |
| R4-05 | 3/8 | Clear/protected surface ownership and retirement, quarantine and lifecycle tests. |
| R4-06 | 3/8 | Whole-app peak/settled ownership accounting, graphics limitations and long stress coverage. |
| R4-07 | 3/8 | Minified JNI runtime, four ABI inventory, R8/manifest/upgrade compatibility and cause of the stalled gate. |
| R4-08 | 5/9 | Exact-source CI inventories, actual serial/parallel equivalence, failure artifacts, Android test coverage and safe CI timing analysis. |

Historical aggregates were HUD 61/89, B972 51/121 and R4 28/65. These are overlapping prior provisional checks, not a combined effort estimate, not independently reverified here, and not percentages for this checkpoint.

The next work must continue actual implementation and test authoring for the remaining rows in the approved handover, especially HUD-06/B972-12, B972-02, B972-09, and B972-13. Preserve all production defaults and existing features. Re-read and reconcile the complete master ledger and actual callers, finish the stable per-check evidence ledger, and retain the Android build hold until all three workstreams are genuinely coding-complete. Then run the configured consolidated internal GitHub Actions proof on the exact committed source, inspect raw results, and separately report physical acceptance. Never dispatch early solely because a host subset passed.
