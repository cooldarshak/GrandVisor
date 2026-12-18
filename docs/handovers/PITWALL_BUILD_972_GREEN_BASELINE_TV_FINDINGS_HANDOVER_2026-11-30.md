# Pitwall — Build 972 green baseline and TV findings continuation
Date: 2026-11-30 (IST). Owner: Darshak. Repository: `cooldarshak/the predecessor project`. Branch: `feature/architecture-g-rust-stitching`.

## 1. Copy this prompt into the next chat

> Read the entire `docs/handovers/PITWALL_BUILD_972_GREEN_BASELINE_TV_FINDINGS_HANDOVER_2026-11-30.md` from repository `cooldarshak/the predecessor project`, branch `feature/architecture-g-rust-stitching`. Read the complete `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md`, referenced historical handovers as needed, actual implementation commits and relevant source code. Verify branch HEAD and the exact Build 972 APK workflow evidence first.
>
> Build 972 is the latest verified green **CI baseline**, not blanket physical-device sign-off. I am attaching my Android TV findings (videos, screenshots, logs and/or observations). Investigate those findings against the actual build and device evidence. First distinguish reproducible defects, expected behavior, device limitations, and missing evidence. Do not restart prior performance plans, rebrand, migrate, or introduce unrelated optimizations. Do not change code merely because a previous plan has open items. Give me the root cause and a consolidated correction scope grounded in the findings. If I explicitly ask you to fix those findings, implement the agreed scope, preserve all existing functionality, audit the cumulative diff, update the sole master plan and meaningful automated tests in the SAME production-changing commit, verify the exact new SHA, then dispatch one full Android APK workflow. Do not treat green CI as physical acceptance or promise improvements without measurements. Ask for approval before unrelated changes. Work through GitHub/CI; I use my phone and have no PC.
>
> Preserve the fixed diagonal driver callout, single-finger map resize, live timing loading fixes, independent tower height/width, existing mobile/TV controls, media keys, playback and Cast ownership. If my findings show a regression in any of these, investigate it directly rather than undoing working features wholesale.

## 2. Verified baseline and governance

- Build **972**, run **46337808172**, exact application source SHA `cde5249a1ec80a31c4a5ebd3f2ffe624ccb5ce57`.
- Actions: prior repository actions/runs/46337808172
- Verified 2026-11-30: workflow completed **success**; M75 isolated native proof, M66 allocator proof, Test and build debug APK, G.0 Android API 29/31/36 instrumentation and final APK publication gate all successful. Android JVM boundary verification (no APK) skipped as expected for this workflow mode. Do not confuse proof-only mode with full APK.
- This handover is a documentation-only descendant of the green source SHA. Verify the actual branch HEAD on arrival and ensure any subsequent changes are understood; do not assume the handover commit itself was built.
- Prior signed-off development baselines: Build 951 settings redesign; Build 956 UI refinement/brand-migration handover. Later builds are cumulative, not a fresh architecture.
- All ongoing engineering scope is maintained in `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md`. This handover is navigation and evidence, not a second implementation plan.
- Owner explicitly deferred mic-free transcription research/implementation. Do not begin it. No automatic rebranding or distribution changes. Current code remains `app.the predecessor project` and repository the predecessor project until separately authorized.
- CI success establishes build/test gate success only. The owner will supply TV findings. No claim that TV performance, visual reference match, earbud routing, tower dimensions, or Cast are physically accepted.

## 3. Device and architecture invariants

- Owner tests on Samsung Galaxy S22 Ultra and TCL 55C655 Android TV (Android TV 12, roughly 2 GB RAM class; confirm current device OS/settings from logs rather than assuming historical values). TV previously required Software DRM ON.
- Architecture G: legitimate F1 TV login/entitlement, HTTP/CMAF HEVC on-device composition, bounded native arenas, Rust/JNI direct buffers, Media3/Widevine/MediaCodec, one decoder/output for supported single-decoder multi-feed playback. Multiple decoder mode must remain available. Preserve DRM lifecycle, quality selection, captions, commentary/audio and seek/sync.
- Preserve phone/TV parity, DPAD focus and edit handles, portrait/landscape, single/multi-feed, single/multiple decoder, Google Cast and Pitwall Cast. Phone control-only while remote ownership active. No background local playback when screen off; preserve Cast and visible PiP behavior.
- Avoid new large allocations or parallel queues without explicit bounds and measurements; low-RAM TV behavior matters. No paid OpenF1 dependency, no proprietary SDK introduction, no architectural restart, no speculative mass RAM optimization.
- Historical memory reference only (not comparable unless same feeds/settings/session): Build 913 PSS 564.6 MiB, graphics 226.9 MiB; 919 PSS 671.6 MiB, graphics 302.9 MiB; 921 PSS 731.1 MiB, graphics 355.7 MiB. Previous long optimization program did not establish desired physical gains; do not reopen M60–M75 just because TV is slow. Verify actual root cause and test matched conditions.
- Owner works from phone, prefers consolidated changes and one full APK workflow for a batch, not many proof-only builds or lengthy PC instructions.

## 4. Chronology and exact changes

| Build | Run | Evidence / change |
|---|---|---|
| 956 | historical baseline | UI refinement, accepted development baseline; consult prior handover |
| 957–960 | targeted proofs | cumulative UI tests; not all full APKs |
| 961 | 46274848669 | failed obsolete source-wiring assertion for old neighbour-pushing resize |
| 962 | 46275724013 | full APK green; updated regression to current Auto/Snap behavior |
| 963 | 46280140283 | compile failed misspelled Android KEYCODE_HEADSETOOK |
| 964 | 46281483107 | full green after KEYCODE_HEADSETHOOK correction |
| 965 | 46284158985 | green; intermediate track-label implementation |
| 966 | 46287169333 | green; rigid left-side callouts, still strict track clearance |
| 967 | 46288961570 | cancelled by newer build; single-finger map resize code retained cumulatively |
| 968 | 46289891685 | intermediate fallback placement; not final visual spec; verify status if needed |
| 969 | 46290660063 | green; live timing replay/parse improvements plus rotating fixed-length callout (later replaced) |
| 970 | 46293419845 | green; fixed-angle translating callout replaces rotating placement |
| 971 | 46296381187 | failed pre-Gradle coordinated-change contract; not a Kotlin compile failure |
| 972 | 46337808172 | full APK green after guarded tower height boundary tests and ledger correction |

Relevant commit anchors:
- `b41ec62b152f57fc7227aa2301e6f743ff0b05dc` Build 966 callouts.
- `8f203efc312789a886ed00ca27b955bc1c392d7e` map single-finger handle fix.
- `61c3561d6b31d566bdc0cfdf89b3353ca55e6cdc` fallback labels and timing lock evidence.
- `2baaafea3f400b36d57e7c485d81ed3afc8061c3` Build 969 replay/parse and transitional callout.
- `b86337b3530fb8c4dbbfd888b5ed4c1f50c661e2` Build 970 immutable callout.
- `323a30682a3156ca2cc2ba67fc602d2d544aac9a` tower independent dimensions.
- `dddc6350b18b25c54b9c472af46510e6229852b8` startup guard and separate floating geometry; Build 971 failed contract because this commit lacked own plan/test.
- `cde5249a1ec80a31c4a5ebd3f2ffe624ccb5ce57` Build 972 startup clamping, invalid/empty slot handling, source and behavior regression coverage plus master plan.

## 5. Final UI requirements: supersede intermediate algorithm descriptions

### Track map callout (UI-15)
Owner reference recording `1000281938.mp4`; Pitwall evidence `1000281926.mp4`, `1000281937.mp4`, `1000281941.mp4`, `1000281943.mp4`, `1000281982.mp4`. Original recordings may not be accessible in the new chat; do not claim to have rewatched them unless available. Owner wants the reference geometry, not its artwork.

- Three-letter abbreviation in white, left-aligned above a horizontal team-color underline; short white diagonal from underline right end down-right to dot.
- **Always same signed horizontal and vertical offset, angle, connector length and underline geometry** for a given text/dot size. No rotation, no variable leader length, no switching to vertical/horizontal leaders, no stationary label slots, no per-driver collision search.
- Whole callout translates with the same smoothed car dot. Driver names may temporarily cross the racing line as the dot moves into/out of the infield. This is explicitly authorized and supersedes earlier absolute never-cross constraints. Do not reintroduce collision-based label disappearance or relocation.
- Names may overlap other names or static annotations when clustered; tiny panels or off-map positions may clip. Do not falsely guarantee zero overlap or perfect visibility at arbitrary size.
- `CircuitLabels.kt`: fixed upper-left cell: x - diagonalX - labelWidth, y - diagonalY - labelHeight + underlineInset; finite geometry validity check; legacy beginFrame/block compatibility no-ops only. `TrackMap.kt` shared drawing uses signed offsets, draws line from dot edge, underline, text above; no production collision-search invocation. Dot motion remains in `MapDotMotion.kt` (bounded 1.5dp lag; seek reset; same media timestamp).
- Regression tests: `F1StyleLayoutTest.kt` checks signed offsets across full synthetic lap/22 cars, clusters, corner motion, annotations and boundaries; `scripts/test_overlay_runtime_wiring.py` checks fixed pose/no candidate rotation. Verify actual draw branch and shared receiver/baked rendering if TV findings indicate discrepancies.

### Single-finger map resize
- Owner reported corner handle would not resize with one finger; pinch worked.
- Root cause: parent `Viewer.kt` mapGestures Initial-pass circuit touch claim consumed before child control. Shared `mapControlCenter` and control hit-test establish resize ownership before track-line drag; accumulated touch slop; one-finger center-preserving scaling; preserve pinch, move, lock, rotation, DPAD and persistence.
- Verify on phone and TV, in arrangement mode, locked/unlocked, free/fixed presets, minimum/maximum sizes. Do not change map rendering to fix unrelated gesture issues.

### Timing tower width and height
- Missing height slider was not deleted: hidden by `towerColumnActive || tvLandscapeLayout` and AppState update rejected column size change; preset solver restored full height; FloatingPanel only offered width handle.
- Final implementation: independent width and height slider in `Viewer.kt` Live timing overlays > Timing tower; `AppState.kt` updateTowerHeight, towerHeightBounds, towerHeightRange, placeReservedTower; `Layouts.kt` reservedTowerHeightRange, reservedTowerHeightShare, reservedTowerPanel; `Laptop.kt` TowerPanel uses same bounds/range; `Radio.kt` FloatingPanel adds bottom-center TowerEditHandle for reserved column, existing width handle retained.
- Reserved height min 100dp (clamp to available slot), free panel min 260dp, existing free max 720dp or available space. User height preference normalized into slot and persisted independently from width, including named overlay snapshot `reservedTowerHeightShare`; old preferences default 1f. Startup/no-plan path must avoid recursion and reject invalid dimensions. Empty slots never inflated. Width geometry minimum remains 100dp subject to available space.
- Height shrinks/grows downward from top of docked slot. **Deliberate policy:** keep feed and map reservations unchanged; freed space remains empty instead of automatically resizing video or map. Verify with owner if a different policy is desired, not automatically.
- Tower edit/lock, DPAD and scrolling should remain. Check actual visible row count and scrollbar/scroll hint; do not change font scaling as workaround for resizing. Check persisted dimensions after reload, switching orientation/layout, save/restore named layouts; older layouts must still work. Verify width and map position unaffected by height-only edit. In combined/floating paths inspect workspace and clamp logic; physical behavior is unverified. Check potential interactions with map drag expansion/restoration (`towerHeightBeforeMapMove`, `towerExpandedForMapMove`), radio dock, Cast bounds, and special laptop/hinge presentation if relevant. Do not claim the full matrix passed on real hardware.

### Other cumulative UI behavior
- Auto resize independent of Free/Snap; ON resizing any feed can arrange remaining feeds in valid space with tower/map/radio obstacles. OFF retains independent resize behavior. Preserve up to 24-feed solver support, selected presets and existing named layout geometry/restoration. No forced video resize from reserved tower height-only change.
- Hidden tower/map reclaim feed area under existing rules. User expects polished settings submenus, dropdowns, opacity/text/dot sizes, lock, player bottom control strip, TV auto-hide, tooltip/DPAD.
- Foreground Activity-owned Android MediaSession in `ForegroundMediaControls.kt` / `MainActivity.kt` / `AppState.kt`; correct KEYCODE_HEADSETHOOK, play/pause explicit and idempotent, screen-off local pause and radio stop, no background service, remote Cast and visible PiP ownership preserved. Device/earbud route unverified.

## 6. Live timing loading and responsiveness: evidence and current implementation

Original log `pitwall-20261129-172400-960.log.txt`; log filename is not reliable build number (header version 1.0.1932, Nov 29 17:03). Historic measured evidence:
- First video frame 1665ms, initial buffer episode 1706ms.
- Live connection selection around 22:54:06.208; LiveConnection.listen held shared monitor while replaying recording. deliver waited 7.981s and run waited 7.562s around 22:54:14.250.
- LiveTimingFeed.snapshot repeatedly blocked receive: 2.705s, 2.315s, 2.169s, 1.953s, 2.100s, 2.055s; additional 523ms.
- LiveConnection.unlisten blocked main thread 1.119s at exit; 167 skipped frames, HWUI 1574ms. BufferQueue timeout repeats ~1400, separately investigate video/surface pacing rather than assuming all originate in timing.
- Prior implementation held connection lock across recording replay, parsing and listener callbacks. Snapshot held feed monitor across full accumulated parser work, track builder/geometry and metadata.

Build 969 changes retained through 972:
- `LiveConnection.kt`: flush recorder under connection lock, capture exact file byte boundary using ReplayPrefixInputStream, register proxy before unlock; replay prefix outside monitor; ordered bounded Channel<Message>(8192) queues live changes while replay is consumed, then drains serially, including non-recorded CarData.z. Explicit overflow/session invalidation fails listener rather than silently losing messages; cancellation checks, queue cleanup, listener removal. Recorder continues without blocking on the expensive replay listener. Inspect current source for actual order/cancellation; do not claim all races ruled out.
- `LiveFeed.kt`: first snapshot checks every 250ms until timing exists, then existing 2s refresh; history parse inputs captured under monitor and expensive archive/driver/tyre/weather/parts/flag/clock and geometry processing outside it; build tracks/speeds and occasional trace still synchronized; backfill and circuit metadata publication guarded; listener/handle cleanup off main with NonCancellable + IO; parse reset on replay completion. No decoder/DRM changes. 
- New diagnostics: `listener given ... kept messages replayMs=...`, `LIVE_HISTORY_PARSE elapsedMs=...`, `LIVE_SNAPSHOT elapsedMs=... cars=... outline=...`. Use these alongside previous lock warnings, frame/cadence logs and first timing/map/tower readiness. No physical measured gain established yet.
- Caveats worth checking only if supported by TV logs: queue occupancy/overflow, long replay while new messages arrive, snapshot from partial replay, reconnect/session change/cancellation, track-build/trace lock cost, CPU and retained history pressure, backfill/parser revisions, inconsistent timing status, first valid map/tower vs first video. Do not hide incomplete timing data with fake readiness or discard replay history to make load appear fast.
- No current request to rewrite timing in Rust or change existing memory plan. Evaluate actual evidence first.

## 7. Radio transcription (explicitly deferred)
- Existing Android recognizer path in Transcriber.kt (API 33+ supplied file PCM) requires RECORD_AUDIO and explicit owner opt-in; unsupported recognizers may fall back to mic or use online processing. Do not promise mic-free operation on all devices. Original radio playback, latest-first listing, cached session-specific successful transcript and retry behavior must remain.
- User requested research of offline/mic-free approaches earlier; whisper.cpp tiny.en/base.en quantized and sherpa discussed; no model dependency, offline TV engine or TR implementation approved. Do not resume unless explicitly authorized. No paid API.

## 8. Procedure when TV findings are attached

1. Confirm actual APK/build, TV model/OS, active settings (software DRM, decoder mode, feed count and per-feed quality, replay/live, playback speed, map/tower/radio state, orientation/layout, Cast/local ownership, timestamp); use what owner supplies, don't ask them to repeat known details. Compare exact build/commit, not log filename.
2. Read all attached logs (including failures and preceding context), inspect relevant video frames and timestamps. If logs/traces absent or incomplete, state precisely what is missing and still analyze visible behavior. No fabrication of metrics.
3. Establish symptom-by-symptom expected vs actual with severity, reproducibility, timestamp/log evidence and code owner. Separate UI regression from stream startup/decoder/DRM/surface problems, timing replay/snapshot work, network and TV capacity. Compare like-for-like with phone or earlier baseline only when useful.
4. Audit relevant actual source and commits, and check all changes against the existing master plan. Identify root cause where supported; label hypotheses honestly. Review whether correction can affect both devices, named layouts, Cast, captions, radio or DRM. Present concrete consolidated fixes when requested. If no code change is requested, stop at investigation/plan, not speculative implementation.
5. For measured performance, capture first rendered frame, first valid timing, first map outline/dots, first populated tower, replayMs, history parse and snapshot durations, GC/ANR/skipped frames, PSS and graphics/Java/native memory where available, BufferQueue timeout and frame pacing. Record session duration, feed count, resolution, decoder and software DRM. Compare matched conditions; avoid false confidence from isolated CI tests.
6. Keep phone-only workflow. Existing diagnostic scripts have had stop/hang/permission issues historically; if additional capture is necessary, give tested phone-compatible instructions using existing scripts, not arbitrary new PC/adb assumptions. Ask for the smallest necessary follow-up evidence. Do not demand redundant data if supplied logs already prove the issue.
7. If owner authorizes fixes, commit a single coordinated production batch; run available focused tests, audit diff, verify latest SHA and dispatch **full Android APK**. No rerun of an older SHA after correction. Preserve every unrelated stable feature. If CI fails, read exact failing job logs and distinguish preflight, compile, test, instrumentation, artifact or publication failures; fix cause without weakening checks.

### Physical acceptance matrix for affected changes
- TV one feed + map/tower; multi-feed with map/tower; single and multiple decoder where supported; Software DRM ON if required; replay and live; seek, pause/resume, quality change. Assess visual responsiveness and no regressions.
- TV remote: arrange mode, focus width/height handle, OK/arrows/OK, no loss of focus, lock, scroll rows, reopen settings, preserve saved width and height. Verify all relevant presets, map placement, no video layout shift from height-only adjustment.
- Phone: one-finger resize and pinch, fixed diagonal callout during corners, portrait/landscape, presets, saved layouts, headphones play/pause and screen-off local pause; no unintended remote stop.
- Cast: preserve prior Google/Pitwall Cast capability; test only where relevant and available; no assumption that an APK success means Cast success.
- Timing: first load mid-session and near beginning, exit/reopen, seek backwards, ensure no stale session data, no loss of driver/sector/gear/radio fields, no blinking/blank map or tower. Log and distinguish any queue overflow.
- Check minimum height and max range when panel is short; verify tiny maps only clip because of actual geometry, not collision-based hiding.

## 9. CI and commit safeguards

- Mandatory `scripts/pitwall_change_contract.py` evaluates **HEAD^..HEAD** (not cumulative range). Every production-affecting commit must also change `docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md` AND an actual automated regression test in the same commit. Build 971 failed with both missing conditions after an otherwise sensible guard commit. Never bypass/disable the contract or use superficial churn to satisfy it. Verify changed file list before dispatch.
- Full APK workflow ID previously verified 416367016; branch `feature/architecture-g-rust-stitching`; dispatch with inputs `{"host_proof_only":false,"android_unit_proof_only":false}`. Verify newly listed run's head_sha matches the intended commit. Use GitHub connector/Composio if available, never pretend a dispatch or push succeeded. CI run links are actual GitHub links.
- Verify required native/allocator proof, full APK, Android instrumentation matrix and publication gate, and report real status. JVM boundary proof-only job can be skipped in full mode.
- Do not claim an APK exists if publication gate failed. Do not wait asynchronously or promise later work; report current verified status.
- Use actual GitHub source, not old summaries in place of source review. Read relevant prior handovers under docs/handovers and the full master plan before changing production. Be clear on changes, test evidence, decisions and blockers.
- This file was committed as documentation only. No production changes or new APK workflow are requested by the handover itself.

## 10. Pending at handover

**Await owner's TV findings.** Build 972 green CI. The physical TV result is not yet known. No further work is pre-authorized outside the scope of the owner's next request. Preserve the baseline; investigate first.
