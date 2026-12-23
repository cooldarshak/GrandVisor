# GrandVisor A4 evidence review · build 79

`Benchmark.zip` contains 50,577 raw log lines and two HEVC switching reports from one Android 16 phone. The three log rotations and reports belong to capture `15972-1219031221`. The reports declare GrandVisor 1.0.2630, source `a8fde14881b6a72a757250106491d07b3db513fc` and APK SHA-256 `d0d3295c12abe1b3282d07319554c8bfd1a8c11eaa57b9f4891a0176bb3696a4`, which matches the independently verified signed package. The upload contains no HUD, resource, physical presentation, or TV report.

| Measure at app submission | Replay 1000010464 | Replay 1000010453 |
|---|---:|---:|
| Scripted edits within revised limits, build 77 → build 79 | 20/20 → 20/20 | 18/20 → 20/20 |
| Build 79 scheduled returns to one video decoder within 2.5 s | 3/3 | 3/3 |
| Longest observed one-decoder return, build 77 → build 79 | 1.822 → 1.794 s | 1.843 → 1.830 s |
| Installed hide / reveal motion submission | 47.2 / 38.9 ms | 45.6 / 44.3 ms |
| Installed hide / reveal feedback submission | 106.6 / 46.3 ms | 144.8 / 82.7 ms |
| Picker Apply to motion submission without a verified prepared cut | 1.302 s | 1.323 s |
| Source cache hits, build 77 → build 79 | 283 → 285 | 306 → 245 |

The prior 118 ms 8→1 outlier was 34.1 ms on replay 1000010453. The prior unverified 2→3 edit on that replay ran in 1.264 s with a classified cold or partially prepared activation. All populated app-side audio underrun deltas in both reports were zero. The first two rapid edits in each run were superseded before their own moving picture was verified. The later edits settled. On one replay, the recorded hide feedback commit followed the next reveal request, which limits attribution. This capture cannot establish a physical input, picture, or acoustic percentile.

## Prepared picker follow-up

Trace 41 moved from 1,735,665 to 1,738,198 ms during the picker, and trace 79 moved from 2,017,912 to 2,020,436 ms. Apply reached the existing promotion check after 2,533 and 2,524 ms of playback advance, exceeding its 2,500 ms position bound. Both logs say `PROMOTION_SCOPE_MISMATCH`. The warm worker had produced video, but only trace 41 explicitly reported storing the advanced parent. Neither trace has a staged composition or proved cut before Apply. At Apply, the first unread candidates were about 1.32 s away.

The follow-up permits promotion past the original position bound only if the same active clear replay owns an upcoming parent and this owner's receipt proves the exact rendition, playlist, initialization and video bytes are still resident for that parent on the current network. It anchors a verified handoff at Apply and keeps foreground revalidation. The capture's stage declines were silent, so the follow-up also records why staging rejects a candidate. On the next signed APK, look for `exactResidentParent=true`, actual consumption, and independent cut and motion receipts. The existing 500 ms prepared-cut limit still applies.

`python3 scripts/a401_switch_timing.py <Benchmark.zip>` now prints the matching raw picker events for each supplemental Apply. It reconciles the process, replay, trace, tap timestamp and warmup epoch. The build 79 ZIP reproduced the two position advances above. The audit reads the exact-resident promotion and staging-decline fields introduced by build 80, along with the foreground lookup receipt when present. The separate prepared-cut and motion receipts still determine qualification.

## Remaining milestone evidence

| Milestone | Build 79 result and next evidence |
|---|---|
| **A4-01 · Switching** | The two scripted ladders pass internally. Prepared cuts, installed hide feedback and superseded rapid attempts remain open. Pacing results stay separated by replay and read path. |
| **A4-02 · Lifecycle** | Four graphics owners created and four released. There were 571 zero-wait dequeue refusals and no backward codec PTS in 51 windows. Of 186 slot warnings, 185 overlapped teardown and one had no classified overlap. The capture recorded zero invalid client returns and no dead-thread posts. Verify physical continuity through route changes and surface retirement. |
| **A4-03 · Network, cache and timing** | Both caches supplied source reads and both replays displayed 22 map cars and tower rows. Initial HUD readiness was 1.283 s and 0.829 s respectively. The watchdog did not sample the previous `getActiveNetwork` startup block in this capture. Validate expiry, exact rendition and real network recovery separately. |
| **A4-04 · AVC** | Held. |
| **A4-05 · Rust ownership** | 2,742 and 2,306 per-run receipts with zero findings, 14 operation classes in each. The complete bound capture has 89 matched ordinary selection accepts. Cancellation, restoration, session reserve/claim, origin admission and recovery progress, and the two archive try-claim variants remain unobserved in the relevant production routes. |
| **A4-06 · HUD and TV** | The logs contain two early HWUI frames over 700 ms at 721 and 790 ms, compared with four in build 77. The six main-thread watchdog samples include insets, Compose work and tower native text drawing. Measure the four overlay states on the phone and TV under matched conditions before attributing CPU savings. |
| **A4-07 · Resources** | Peak sampled platform graphics metric was 480,332 KiB versus 432,712 KiB on build 77. This came from a mixed switching workload. It supplies neither comparable process PSS nor a retention trend. Run the short HUD screen and the separate controlled resource measurements. |
| **A4-08 · Release evidence** | Both signed emulator install checks passed and the raw device capture binds to the exact APK. Full physical route parity and independent review are pending. The resource auditor now accepts the embedded HUD and resource reports from a device ZIP and verifies each report separately. |

The unclassified A4-02 warning was a `cancelBuffer` on the same native release queue that emitted the teardown detaches. It appeared 5 ms after the app logged `SCENE_TERMINAL_RELEASE`. This supports a teardown tail in build 79. The native queue ID cannot identify an app client index, and the physical lifecycle gate remains open.

The [physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) identifies the targeted device work. A switching run and a HUD comparison answer different questions and have separate exports.
