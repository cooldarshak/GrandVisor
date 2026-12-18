# All 28 requirements: incremental coding checkpoint 3

Source HEAD: `4bc12d89b2823ff3e0338dd1d5a579e661b95a28`. Parent ledger: [checkpoint 2](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_2.md), branch checkpoint `d180e47eb61e91931cee7c230373872401ffa2c6`.

All 28 requirements are authorized for 100% coding completion. This is partial implementation, not full completion or a signed-off build. Preserve legitimate F1 TV login/entitlement, DRM, audio, captions, all playback and Cast routes, default renderer and consolidated Android build hold. No changes to authorization, protected rendering, or license processing.

## Actual source changes and narrowly credited coding deliverables

- `e41f2bb10703c71e80653890449aeaeb6bc4dc1d`: `OverlayWorkHint.kt` now uses `HudHintSession.kt` on the actual dedicated overlay worker. Unsupported or failed platform session opens once at most, report failure retires it, closing prevents any reopen, wrong-thread report and close are rejected. `HudHintSessionTest.kt` authored. Credit HUD-07 +1 and R4-03 +1 for this shared owner lifecycle deliverable; no actual device ADPF effectiveness claimed.
- `4f28b59362f1e70a056aece725514d8d22341653`: `OverlaySpriteRenderer.kt` forces same-clock frame regeneration when returning from hidden/zero-size state, checks window visibility, guards actual TextureView surface callbacks by identity/epoch, handles rejected GL work submissions and records failed retirement rather than claiming release. `OverlayRawMarkerView.kt` guards stale admission callbacks and retains capacity on an unverified release queue. Existing raw lifecycle instrumentation extended; `b1813b2d` strengthens oracle to require a new surface generation or actual frame advance. Credit HUD-03 +1 for visibility restoration and R4-05 +1 for stale clear overlay surface-owner rejection. These do not close video decoder/protected surface lifecycle.
- `47e88bae335ae4579b9d5de1c044612eba215572`: `cast/local/CastTimingClockProbe.kt` rejects coerced epoch/sequence/position fields and nonfinite speed, invalidates malformed matching samples and local elapsed-clock rollback; old-peer fallback preserved. Existing clock tests extended for identity/coercion/rollback. Credit B972-03 +1 for malformed identity/discontinuity handling; no real jitter/loss/transport or full reconnect proof.
- `b1813b2dcc57b486072bf268f0bf9117ab0dfb36` and `4bc12d89b2823ff3e0338dd1d5a579e661b95a28`: `scene/BakedCastOverlay.kt` discards incomplete recordings; `scene/BakedCastGpuCapture.kt` terminalizes failed request pairs and rejects rearm before successful draw; revision is committed only after successful latch/draw. Existing `BakedCastCaptureAndroidTest.kt` asserts overlapping request and duplicate draw rejection in its authorized clear synthetic pixel fixture. Credit B972-11 +1 for single-ready-pair consumption and failed capture quarantine. Actual complete transitive revision provider in ViewerLayers remains absent; do not credit HUD-06 or B972-12 for full production reuse.

## Incremental provisional coding scores

Prior denominators and previously credited checks carried forward, not independently re-certified. The prior handover lacks a fully frozen named atomic checklist, so these are incremental provisional estimates, not a fresh complete audit. Shared workstreams overlap. No extra points for authored tests alone or physical acceptance. All incomplete requirements remain open.

| Requirement | Prior | Added | Updated | Coding complete | Remaining / unverified (carry forward prior scope unless explicitly closed above) |
|---|---:|---:|---:|---:|---|
| HUD-01 | 13/15 | +0 | 13/15 | 86.7% | Whole-process simultaneous CPU frame/pending/raster/staging/driver retirement bounds, real GLES window stress and fallback proof; current per-worker logical accounting is not physical GPU memory. |
| HUD-02 | 9/11 | +0 | 9/11 | 81.8% | Capability/error fallback, ownership and complete actual instancing parity proof. |
| HUD-03 | 8/14 | +1 | 9/14 | 64.3% | Shared-clock and full panel lifecycle/geometry/interaction, raw alpha/flags and all map modes. |
| HUD-04 | 7/11 | +0 | 7/11 | 63.6% | Swappy linkage/ABI/license, native runtime and actual owner failure/swap tests. |
| HUD-05 | 8/10 | +0 | 8/10 | 80.0% | Actual EGL window partial update, clip/failure/recreation and visual-trail proof remain. |
| HUD-06 | 13/16 | +0 | 13/16 | 81.3% | Actual ViewerLayers complete transitive revision ownership, all tower fields and region/interaction coverage; clip/cache improvement is not production baked reuse. |
| HUD-07 | 8/12 | +1 | 9/12 | 75.0% | Actual ADPF, cadence/presentation/fences, sustained owner measurement and full negative coverage. |
| B972-01 | 4/10 | +0 | 4/10 | 40.0% | All map modes, shared clock, complete pure/mixed renderer and protected coexistence parity. |
| B972-02 | 7/10 | +0 | 7/10 | 70.0% | Actual socket/disk/subscriber integration and delayed/reentrant listener, generation/replacement races, bounded ANR evidence; isolated queue tests are not the complete owner oracle. |
| B972-03 | 4/8 | +1 | 5/8 | 62.5% | Real Cast sender/receiver transport, coverage/reconnection, jitter/loss/clock tests. |
| B972-04 | 5/10 | +0 | 5/10 | 50.0% | Full cache source/clock/cancellation, staging/global budget, valid-hit/progressive integration and corrupt cache oracle. |
| B972-05 | 7/10 | +0 | 7/10 | 70.0% | Complete all tower fields, dirty regions, glyph ownership, header, scroll and DPAD/accessibility in real Native/GLES/raw/HWUI paths; native clipping fixed, Android parity not executed. |
| B972-06 | 3/8 | +0 | 3/8 | 37.5% | End-to-end load/seek generation at all phases, authoritative empty topics, cancellation and 100-seek sequential oracle. |
| B972-07 | 8/11 | +0 | 8/11 | 72.7% | Actual HTTP/HLS and repeated READY/authorization-stop recovery, pre-v2 orphan migration, bounded proactive idle cleanup and global multi-session peak proof; new v2 orphan recovery and serving-clock expiry implemented. |
| B972-08 | 4/9 | +0 | 4/9 | 44.4% | Foreground service, receiver-load adoption, remote-only lifecycle and actual reconnect/stop tests. |
| B972-09 | 2/10 | +0 | 2/10 | 20.0% | Complete negotiated authorized-clear Android sender and packaged CAF receiver protocol/draw ACK and negative tests. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 4/9 | +1 | 5/9 | 55.6% | Surface owner/epoch, presentation/fence quarantine, recreate/seek/final-picture tests. |
| B972-12 | 4/8 | +0 | 4/8 | 50.0% | Actual complete ViewerLayers transitive revision and capture reuse with nested mutations, caption and layout tests. |
| B972-13 | 8/10 | +0 | 8/10 | 80.0% | Audit all remaining routes (including relay/custom factories and redirects); bounded retry/deadline/byte semantics and real transport/replacement/network flap integration. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 5/9 | +0 | 5/9 | 55.6% | Complete production pure/mixed map/tower parity, geometry, pixels and interactions. |
| R4-03 | 5/7 | +1 | 6/7 | 85.7% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 4/9 | +0 | 4/9 | 44.4% | Actual display present/fence and intentional repeats vs starvation; report cannot substitute for actual measurement. |
| R4-05 | 3/8 | +1 | 4/8 | 50.0% | Clear/protected surface generation, quarantine and rapid lifecycle tests. |
| R4-06 | 4/8 | +0 | 4/8 | 50.0% | Whole-app simultaneous Java/Rust/native/Media3/graphics/disk ownership, driver-retirement and 30min peak/settled stress; per-worker logical texture and scratch bounds are now measured separately. |
| R4-07 | 3/8 | +0 | 3/8 | 37.5% | Actual minified JNI runtime, ABI/R8/manifest/upgrade compatibility, stalled gate root cause. |
| R4-08 | 6/9 | +0 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Previous checkpoint | Updated provisional | Pending |
|---|---:|---:|---:|
| HUD | 66/89 (74.2%) | 68/89 (76.4%) | 21/89 (23.6%) |
| B972 | 63/121 (52.1%) | 65/121 (53.7%) | 56/121 (46.3%) |
| R4 | 32/65 (49.2%) | 34/65 (52.3%) | 31/65 (47.7%) |

## Verification actually executed

- Local Kotlin/JVM compilation of exact committed `HudHintSession.kt` blob `fc46d58739dcaa5486ed34e4a87cef3f826d3bdb` and standalone assertion harness passed disabled, pre-retired, unsupported, open failure, owner enforcement, report failure and idempotent retirement. No platform ADPF call exercised.
- Newly authored clock JUnit and Android surface/capture regression tests not yet run. No full Gradle/JNI/Android compilation performed. No emulator or physical acceptance or measured performance/CI improvement claimed. Previous checkpoint contains earlier disk JVM verification and HUD/Cast code changes.
- Last verified Actions runs: 990 cancelled, 989 cancelled, 988 success on historical SHA. No build triggered; use existing configured Actions environment once coding complete.
- Main remaining gaps include full transitive ViewerLayers ownership, complete CAF timing negotiation/receiver integration, full renderer parity and memory/driver ownership, minified/API31/runtime proof and the remaining checklist. This checkpoint does not complete them.

