# the predecessor project / Pitwall — Build 951 owner sign-off and controlled continuation
**Date:** 2026-11-29  
**Repository:** cooldarshak/the predecessor project  
**Branch:** feature/architecture-g-rust-stitching  
**Status:** OWNER-SELECTED SIGN-OFF BASELINE — FREEZE DEVELOPMENT UNLESS OWNER APPROVES A NEW SCOPE  
**Runtime source for Build 951:** 68fc49ae6ea7dedf113ac95485fe1b0c899480cf  
**CI run:** 46243425118 (workflow Android debug APK, run number 951)  
**Run:** prior repository actions/runs/46243425118  
**Settings implementation commit:** edafdf858687087f79004e5a9180f43cf9494b95  
**Additional preference/accessibility tests:** 68fc49ae6ea7dedf113ac95485fe1b0c899480cf  
**Pre-settings baseline:** 0cffac06eb372ef8038b8cb4bc289bcd467080d6  
**HEAD at handover creation:** verified identical to 68fc49a; this documentation-only commit advances HEAD without changing runtime source.

## 1. Mandatory instruction — owner sign-off overrides automatic continuation

The owner has explicitly requested that the new chat consider the latest build signed off. Build 951 is the selected continuation baseline, which includes the production settings changes and the prior removal of unwanted experimental controls. Do not interpret outstanding historical performance work, older handover prompts, CI plans, or unresolved investigations as authorization to keep changing code. The owner does not want another automatic development cycle.

**Read-only review is allowed when requested. Before making any new change, ask the owner whether changes are wanted and obtain explicit approval of the scope.** Do not automatically implement fixes, refactor, optimize, revert, create a new architecture, restore experimental settings, alter defaults, update the master plan, change source/tests/workflows, commit, dispatch CI, publish an APK or deploy. Do not initiate a build merely to see whether an issue still exists. Do not silently reopen M60–M75 or any earlier workstream. If a bug is reported, inspect relevant evidence read-only, explain the finding, risks and proposed minimal fix, then ask whether to proceed. If no change is requested, leave the branch exactly as it is. If a subsequent user message expressly authorizes a concrete change, follow that authorization without enlarging the scope; ask again before unrelated work or release/deployment. This instruction supersedes all older "continue immediately", "finish all workstreams" and "trigger build after coding" instructions for the new chat.

Sign-off is the owner's decision to stop development and retain this baseline; it does not establish that every prior numerical target or all physical scenarios passed. Do not pretend physical evidence exists. If Build 951 CI has not completed successfully, report the true status and do not call an incomplete or failed artifact ready for distribution. If it fails, give the failure evidence and seek the owner's permission to fix it. If it succeeds, report the actual downloadable APK artifact if requested. Owner sign-off is not itself authority to merge into main, create GitHub releases, publish publicly, upload to stores or deploy.

### Copy-ready prompt for the new chat
Read this complete handover in repository cooldarshak/the predecessor project, branch feature/architecture-g-rust-stitching. Verify the current HEAD and exact Build 951 workflow run 46243425118. Read the existing master plan and relevant historical handovers/source only as needed to understand the signed-off baseline and any new question. Treat the latest build, including its new production settings, as my signed-off development baseline. Do not automatically continue prior optimization work or change anything. Tell me the actual build status, summarize the baseline and any relevant limitations, then ask me whether I want any further changes. If I give new logs, screenshots or observations, investigate them read-only first and explain what is proven, what is uncertain, and the smallest safe proposed change. Ask for my explicit approval before editing files, committing, triggering a build, restoring experiments, or making a release. Preserve the current working functionality, existing preferences, login, DRM, Cast, video quality, single/multiple decoder and Rust engine. No further development unless I authorize it.

## 2. Evidence and CI checkpoint — distinguish sign-off from verification

At this handover's creation the GitHub job listing for run 46243425118 was checked directly:
- M66 exact Media3 allocator proof: completed SUCCESS.
- M75 isolated native stitching proof: completed SUCCESS, including fixture helper tests, Kotlin reference compilation, pinned Rust and tile encoder, native and independent JVM comparisons.
- Test and build debug APK: IN PROGRESS. Step 26 (unit tests including Kotlin analysis of real synthetic feeds) SUCCESS. Source coordination gate, Architecture G.0 host/ABI feasibility, fixture verification and exact Rust/JVM checks through step 33 SUCCESS. Step 34 (assemble debug APK) in progress. Later signed APK evidence, upgrade checks, device instrumentation, publication and additional jobs not yet verified.
- Android JVM boundary verification (isolated-only job): skipped as expected in full APK workflow. This is not a missing mandatory unit-test result; unit tests ran in the main job.
- API29/31/36 instrumentation and final publication gate were not yet confirmed at this snapshot. Re-query actual run/job results on next chat. Do not assume a green result or a failure.
- Branch compare confirmed HEAD equals runtime commit 68fc49a prior to this handover. The documentation commit does not alter the APK. Check exact run head SHA and compare to branch. Do not dispatch a duplicate run. Build 949 is a previously verified green runtime checkpoint (run 46224928061, source e019fc9949f7329220b8ad666ba6e085cd91d6f4, version 1.0.1898). Verify latest Build 951 installed version from actual APK/app metadata rather than assuming based on run number or a script filename.

No new source changes, build dispatch, release action, physical tests, or raw diagnostic upload were performed for this handover. Physical sign-off of every scenario is not asserted. The owner-selected baseline is frozen even though prior numerical performance goals remain open.

## 3. What Build 951 changes (approved settings design)

The owner approved the dark-theme settings concept and explicitly asked to implement it across phone and TV. Source implementation is in Sheets.kt, Settings.kt, DriverCard.kt, Viewer.kt and tiled/NativeStitchingSelection.kt. New/updated regression tests are in scripts/test_pitwall_production_wiring.py and app/src/test/java/app/the predecessor project/DecoderModeSettingsTest.kt. Reference short note: docs/handovers/PITWALL_SETTINGS_PRODUCTION_POLISH_2026-11-29.md.

The production settings screen uses expandable category cards, a title, explanatory subtitle, icon and expand/collapse affordance. One section open at a time; rememberSaveable stores the open category during recreation. Back closes the section first. Existing focusable pressable controls, TV focus rings and single accessible toggle targets retained. Dropdowns use Material menus with selected-option focus handling. The mockup was a concept; the implemented design is accordion-based rather than ten new navigation destinations. Existing application design system and preferences retained.

| Category | Actual intended controls / behavior |
|---|---|
| Account | F1 TV subscription tier, Manage F1 TV account (existing browser action), Sign out (existing action). |
| Video decoder | Single decoder / Multiple decoders, mutually exclusive; plain-language explanation of tradeoffs, compatibility and retry. Retain saved choice and existing decoder callbacks. Single decoder does not guarantee lower graphics memory in all workloads. |
| Playback | Commentary dropdown with English, Français, Deutsch, Español, Nederlands and Português. Real available audio depends on F1 source. Duplicate global Closed captions switch removed from Settings only; captions remain in player with existing caption appearance and language controls and persisted state. |
| Onboard | Speed unit dropdown mph/km/h; selectable Speed, Race position, Lap time, Gap, Sector colours. Driver name/number always visible. All five enabled by default to preserve old appearance. Preferences stored in onboardMetrics string set, including empty set; displayed badge and accessibility summary respect visibility. Existing badge geometry, size, opacity, positions and timing source remain unchanged. |
| Live races | Driver of the Day reminder; offers link with six laps remaining; no automatic vote. |
| Track map | Select driver dots, current timing offset, earlier/later by one second, reset to -7s; explanatory text. Per-layout style, placement, opacity, dot/label size still in player's timing overlay controls; do not duplicate them here or claim new global geometry settings. |
| Advanced | Temperature-based playback adjustments, Stream stats on tiles, Software DRM, Native stitching engine (Rust), Streaming type dropdown, Clear-video SurfaceView and Independent texture latch. Grouped into playback, streaming/DRM, rendering. No retired trial controls. |
| Diagnostics | Enable diagnostic logs; log status shown only when enabled; explanation of local files and full-system tracing. No rendering settings here. |
| Updates | Check for updates via existing updater; normal automatic update behavior unchanged. |
| Help | Report a problem via existing GitHub issue action; version/device information, no automatic submission. |
| Footer | Existing version/build timestamp. |

Streaming dropdown maps the existing F1TvApi.PLATFORMS values WEB_DASH (default), TABLET_DASH, MOBILE_DASH, WEB_HLS to readable labels. It changes the requested player profile via existing callback, not necessarily the actual manifest. Rust label shortened from "Native Zero-Copy On-Device Stitching using Rust" to **"Native stitching engine (Rust)"**; the request/actual route, native implementation and Android-specific behavior are not changed by renaming. Software DRM continues authorized Widevine negotiation; never alter its default or use it to bypass restrictions. Thermal setting controls Pitwall adaptation only, not Android thermal protection.

Settings explanations intentionally avoid claiming that every device supports the same path, every feed is eligible, or one decoder always consumes less memory. Any future copy/design changes require permission. No F1 branding or third-party assets newly added as part of implementation.

### Diagnostics visibility
Viewer.kt LayoutSheet wraps the technical info block in if (app.settings.diagnosticLogging && app.tiles.isNotEmpty()). When OFF, the entire current-feed/source/manifest/protection/engine/decoder/frame/buffer/status diagnostic block is omitted, not replaced with fabricated summary values. Normal layout selection, arrangement, named presets, backup/import/export, overlay controls, replay recording eligibility, real playback errors and single-decoder retry remain. When ON, existing technical evidence available for troubleshooting. Explicit Stream stats on tiles remains a separate Advanced option, and the diagnostic tile-test behavior is not changed. Do not say all possible app-level status text is hidden by logger switch; the user's specific Layout block is gated. Real errors should remain visible even with logging off.

### Persistence and accessibility
Existing account, playback, renderer, DRM, commentary, captions, quality, layout and diagnostic preferences use original callbacks/keys. New onboardMetrics only controls badge visibility. Existing tests added to verify all defaults, individual disable, all disabled, re-enable, settings recreation, hidden speed not announced as unavailable. Source wiring tests check category keys, dropdowns, caption switch absence, Advanced placement, Diagnostics-only toggle, Layout technical gate and layout controls, metric persistence and existing secure SurfaceView. Main CI unit-test step passed at snapshot; do not infer physical D-pad, touch, screen-reader or Cast acceptance from source assertions alone. If owner requests verification, inspect actual phone/TV settings behavior, dropdown dismissal/focus, Back, saved preferences, badge visibility, player CC and Layout logging on/off; do not ask for another test session unprompted.

## 4. Screenshot issue — intentionally not modified

Owner supplied screenshot 1000281507(1).jpg showing map and captions/UI over a mostly black video area with a visible message: "Single decoder could not start: Archive VOD requires complete HLS replay playlists. Showing one feed while you retry." This does not establish whether screenshot capture was blocked by the renderer, whether the displayed video was genuinely absent, or both. A previously fixed archive startup issue may recur for some selections; no new causal evidence in screenshot alone. The user authorized screenshot changes only if safe. Source review found:
- ProtectedDecoderSceneView.kt uses setSecure(true) only when protectedOutput is true. Protected EGL context/surface and protected texture checks retained. Do not weaken, disable or bypass them.
- Viewer.kt selects clear SurfaceView for eligible clear scenes when enabled, but existing TextureView path is retained for appropriate capture/Cast/replay/external routes by ClearSceneOutputPolicy.kt. MainActivity's secure window inspection and PixelCopy authorization checks remain intact.
- For a working, verified clear replay only, compare existing Advanced > Clear-video SurfaceView OFF (TextureView) on next playback if the user wants to test. It may help on some devices; not proven. Do not suggest changing DRM security, forcing L3, reading protected buffers, or adding screenshot capture/readback. Protected video may legitimately be black in screenshots.
- No source changes to screenshot/rendering/security or archive fallback were made in Build 951. No claim screenshot issue is fixed. Do not fix or investigate further unless user asks, and obtain approval before any code changes. If user reports it again, distinguish visible playback failure from screenshot behavior using actual playback observations and authorized clear route; preserve the existing player and Cast paths.

## 5. Prior memory experiments retired — do not restore

Before the settings redesign, the user instructed removal of unsuccessful or confusing experimental options. Exact pre-settings HEAD 0cffac06. See final master plan entry 2026-11-29 "User-directed diagnostics settings simplification after Build 949 Test B". Settings.kt now fixes the retired fields to tested baseline values and removes old saved overrides during construction:
- decoderLowLatencyTrial = false
- compactClearAtlasTrial = false
- archiveInFlightGuardTrial = false
- steadyArchiveFreeTrimTrial = false
- archiveSoftBudgetMiB = 55
Healthy atlas A/B refresh was removed from both player chrome variants; real single-decoder failure retry remains. Underlying experimental code/tests retained, not available as user trials. Clear-video SurfaceView and Independent texture latch preserved with existing preferences/defaults and moved to Advanced, not disabled or promoted. User-facing settings for Test B are no longer applicable to 951; do not ask user to find retired options, re-enable them, or run old test instructions. The mockup included illustrative archive budget/playback mode in Advanced; actual implementation deliberately omitted retired controls and placed decoder mode only in its own section, in line with user request and prior cleanup.

## 6. Historical performance context (read-only unless owner requests changes)

Master plan: docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md. Relevant latest entries: authoritative 2026-11-28 M60–M75 post-synthetic revision; final M60–M75 pre-build review 2026-11-29; Build 949 Test B physical screening; diagnostics settings simplification. Prior detailed handover docs/handovers/PITWALL_BUILD_949_POST_DIAGNOSTICS_TEST_B_CONTINUATION_2026-11-29.md is historical evidence, **not the current instruction to continue work**. The current sign-off overrides its request to investigate/implement remaining work. Use the actual plan sections for exact provenance, numbers, method and caveats; the table here is a condensed summary of documented measurements, not new analysis.

Build 949 A (baseline) vs B (combined experimental settings), same output 2316x1080, one scene owner, MiB:
| Metric (median) | 4 feeds A n34 | 4 feeds B n18 | 8 feeds A n20 | 8 feeds B n13 |
|---|---:|---:|---:|---:|
| PSS | 653.58 | 672.34 | 732.22 | 779.63 |
| Graphics | 287.00 | 284.47 | 345.04 | 346.72 |
| JVM used | 107.27 | 137.71 | 137.61 | 116.85 |
| Native allocated | 92.19 | 87.59 | 100.59 | 94.06 |
| Media3 active | 35.88 | 74.84 | 50.22 | 38.81 |
| Media3 free | 10.81 | 2.03 | 15.91 | 2.00 |
| Native fragment capacity | 25.94 | 17.50 | 25.50 | 24.91 |
| Native engine reserved | 39.98 | 38.43 | 61.36 | 59.01 |

B all-capture peak PSS 855.34, active Media3 117.38; A 827.61 and 64.06. Peaks not necessarily simultaneous; PSS includes accounted graphics, and capacity/residency may overlap. B hotter, different lifecycle/rate/thermal/trace exposure; no controlled causal proof. Documented B strict guard ON 177/177 decisions, no qualified target, requested bytes unknown, scheduler observation absent/unbound; safe delegate fallback restored normal loading, explains observed increased video allocation pressure. M66 exact scheduler rejection remains unresolved (duplicate same-type groups plausible, not proven). Trim reduced unused blocks but not overall PSS. M75 mixed atlas ineligible, not failed: existing mixed 1920x2176 four, 2880x2176 eight, already minimum rectangular area; no smaller actual candidate; no automatic quality downgrade. Graphics ownership beyond visible partial DMA-BUF inventory not fully attributable. No proof of an additional full hardware decoder. Build 931 vs 949 A output geometry mismatch inflated raw comparisons. Build 913 historical PSS564.6/graphics226.9 is not a matched release comparison. A/B both show tracked resource retirement after stop; not proof of no leaks.

The owner chose simplification/stability over further speculative tuning. Do not treat prior P0/P1 recommendations as outstanding implementation authorization. Prior M60 accelerated cadence P2, M64 vendor graphics boundary, M66 qualification, M67 reuse, M68 startup/seek attribution and M72/M74 physical/release gates remain historical open evidence, not a new task. No proof that all memory/graphics targets were achieved; no relaxed threshold or deceptive "all passed". Do not promise reductions, rollback to 913, new plans or new architectures unasked. If future owner asks about memory or production readiness, explain actual limits and options read-only; seek explicit approval before changes.

## 7. Non-negotiable preservation boundaries if a future change is approved

- Existing repo/branch, Architecture G Rust low-copy on-device compressed HEVC stitching, one composed stream / one hardware decoder / one output surface on eligible path, legitimate F1 TV login/entitlement and protected route. Kotlin handles Android/Media3/UI. Preserve existing authorization, Widevine session/key metadata/license lifecycle, protected surfaces and hardware/software DRM behavior. No DRM bypass, insecure fallback, or new local decode/reencode pipeline.
- Preserve clear/protected, phone and TV, single/multiple decoder, Google Cast and Pitwall Cast, screen-off control-only behavior, captions/appearance/language, per-feed quality selection, map/tower and overlays, named saved layouts/backups, orientation, DPAD, timing and archive/live playback. No unsupported claims all are physically verified. Keep working state; don't restart or recreate project.
- User works exclusively from mobile, no PC: Samsung Galaxy S22 Ultra (recent logs SM-S908E Android16/API36; older reports Android14), TCL 55C655 Android TV 12, user reports Software DRM ON needed for stable TV playback. Give precise phone-executable steps only if asked. Do not change device settings unasked.
- Prior combined aShell scripts repeatedly hung on Perfetto shutdown, including stop-v2, manifest invalid and multiline syntax failure. Recovery produced partial evidence only. Separate Android System Tracing and actual in-app logs provided useful data; no native/Java heap-site profile. Do not ask user to rerun broken scripts. Verify any new upload's actual version, PID, device, timestamps, actual routes and enabled flags; deduplicate rotated files, separate trace coverage and missing evidence. No guessing sandbox paths or raw source availability. Prior raw logs/traces were conversation uploads, not committed to repository.
- No paid OpenF1 or proprietary SDKs. Existing tested dependencies and CI gates preserved. If owner authorizes implementation, agree on exact scope, use consolidated engineering batch, directly commit to existing branch with expected HEAD check. Intermediate commits only if needed, never trigger many small APK builds. Run existing tests/mandatory CI with authorized dispatch only after approved unconditional scope complete. No deploy or merge without explicit separate approval.
- Document known blockers, limitations and decisions made. Never claim background work, physical testing or successful code/build action without evidence.

## 8. Expected first response in next chat

1. Read this complete handover and verify latest HEAD and run 951 current status. If branch has only documentation after runtime, say so. If other commits exist, review differences read-only before assuming baseline.
2. Acknowledge Build 951 as owner-signed-off development baseline. Confirm approved production settings redesign and retired trial cleanup. State actual CI outcome and limitations, including unchanged screenshot behavior if relevant. Do not invent new tasks.
3. Ask a simple question: "Build 951 is our signed-off baseline. Are you happy to keep it as it is, or is there a specific change you want me to make?" If owner already provides a specific new request, respond to it and obtain explicit approval for proposed changes as necessary. Do not start a coding batch just from this handover.
4. If no changes wanted, stop. No build dispatch, no commit, no optimization plan, no reminder or scheduled work. Preserve signed-off baseline.

**Final disposition:** owner-directed sign-off/freeze of Build 951, not a claim of full measured physical acceptance or public-release readiness. New handover itself is documentation only. All future work is opt-in by explicit owner instruction.
