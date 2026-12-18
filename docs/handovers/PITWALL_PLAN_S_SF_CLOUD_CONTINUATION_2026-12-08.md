# Plan S / SF cloud continuation — 2026-12-08 IST

Base: `2576deb9b4d08c0bccd134b68622e276e53897e3` on `feature/architecture-g-rust-stitching`, fast-forwarded from the cloud's older checkout. Canonical requirements and the eleven screenshot priorities remain in the [continuation handover](PITWALL_PLAN_S_SF_CONTINUATION_HANDOVER_2026-12-08.md) and its original appendices. There are **38 S requirements and 29 SF requirements**, not 38 SF requirements. Do not combine overlapping IDs or treat a test suite's COMPLETE field as a pass.

Prior CI: run #1130 failed its final repair-mode gate on `5ff45803`; #1131 on `629da5eb` failed `:app:lintDebug` due to `SuspiciousIndentation` in ProtectedDecoderSceneView, verified directly in job 147212126846. This batch corrects the indentation without a lint suppression. No production protocol promotion, DRM/auth relaxation, JVM stitching fallback or extra decoder is authorized.

## Source disposition by requirement

Statuses: **I** = source implementation recorded as completed in the inherited plan; **A** = additional implementation/evidence source in this batch but one or more source/runtime obligations still open; **P** = inherited partial work/preservation, no new completion claim; **O** = open. Automated checks and physical acceptance are separate. These dispositions conservatively do not advance an item solely because a related helper compiled.

| SF | Source disposition and outstanding acceptance |
|---|---|
| 01 | I — existing geometry fix and prior #1130 targeted tests; physical single-feed sizing remains. |
| 02 | I — installed observable atlas descriptor; exact same-player physical transition remains. |
| 03 | I/A — inherited generation contract plus unified reset, stale frame and submission fences; actual codec/surface qualification remains. |
| 04 | A — retire stale submissions on seek/decoder reset, require nonzero installed generation, reject late wrong-period/format callbacks before surface acknowledgement; rapid transitions require actual device proof. |
| 05 | A — complete directed 1–8 count sweep, equal-count substitutions/restores and quality changes/restores at every available count; synthesized reorder-pixel instrumentation; real pixels and audio/CC continuity remain. |
| 06 | P — existing layout and intentional overlap preserved; metadata checker permits overlap; named/Snap/DPAD/Cast physical parity remains. |
| 07 | A — per-group redacted typed decline attribution, bounded probes and exact counts; actual authorized prefix rejection still needs a trace. |
| 08 | A — ordered upstream receipt, separate early codec and exact EGL observations fenced by group/epoch/representation and final parent validation; real pre-parent callback and presentation unproven. |
| 09 | A — report ineligible route, moving-handoff or absent early unit before full-parent await; exact prepared lease and eligible independent part delivery preserved; measure any remaining avoidable wait. |
| 10 | A — distinguish first media read, video/audio/CC selection, video input format and release request stages; actual post-install gap and correction require stage measurements. |
| 11 | A — transfer privately owned progressive init arrays rather than copy them, wipe on close; count transferred bytes; actual matched Java/native/graphics allocation peaks remain. |
| 12 | A — bounded long-window frame detail and main-loop acknowledgement timestamps including 700ms stall threshold; BufferQueue/UI root attribution remains. |
| 13 | A — exact geometry, 56 directed count transitions, quality/identity actions and synthetic clear-pixel reordered source checks; physical visuals remain unverified. |
| 14 | A — explicit inapplicable/not-exercised actions, unique directed and equal-count coverage, network identity stability and separate early codec/EGL/physical verdicts; actual traces remain. |
| 15 | P — host/native/build and fixture validation can run in cloud; required phone, TV, casts, entitlement and actual protected/rolling routes remain. |
| 16 | A — trace replay merge/lookup/install/inventory and layout solver, avoid repeated unchanged work; real long stall attribution remains. |
| 17 | A — skip redundant complete-preview coverage traversal after playhead-clock observation, bound expensive backing inventory; cache restore/timing parity remains. |
| 18 | A — implemented explicit matched clear TextureView/SurfaceView windows and actual attached output/unchanged source quality comparison; physical device result remains. |
| 19 | A — existing bounded ingress/GL ownership plus primitive batch snapshots instead of per-drain Triple, exact reset and retirement guards; actual queue/latch evidence remains. |
| 20 | A — actual native/graphics/Java ownership endpoints plus post-return-to-one 10-second retirement observation; real reclamation and PSS slope remain. |
| 21 | A — transfer init ownership, remove ingress Triple, avoid 250ms inventory allocation; quantify on-device media copies and allocations. |
| 22 | A — off-main ART cumulative samples; pause distribution and GC improvement remain. |
| 23 | P — queue fairness improvement (S-36), real CPU scheduling traces remain. |
| 24 | A — metadata-only HUD sampling uses existing 100ms cadence, keeps epoch checks and immediate map rearm; visible motion/capture unchanged; physical map/tower parity remains. |
| 25 | A — implemented actual attached display identity, sampled refresh and strict 60-vs-120 comparison; phone/TV physical pacing remains. |
| 26 | A — sampled temperature, thermal/power/brightness, unchanged actual quality and critical-thermal stop; measured reduction remains. |
| 27 | A — bound diagnostics/cache sampling and scope exact EGL observation to eligible local progressive sessions; paired on/off cost remains. |
| 28 | A — separate exact observed EGL timestamps by group and epoch from codec callback; never present this as physical scanout; FrameTimeline/physical proof remains. |
| 29 | A — strict directed and equal-count action coverage, network continuity, zero native fallback and retry/early evidence; paired metrics and real physical acceptance remain. |

| S | Source disposition and outstanding acceptance |
|---|---|
| 01 | A — scope ordinary and experimental transport pools to authorization and actual default-network identity; measure reuse/handshakes. |
| 02 | A — exact actual default-network stability plus actual OkHttp DNS/TLS/acquisition observations; hold automatic production protocol promotion until comparable actual results. |
| 03 | A — explicit manual progressive or transport trial metadata warmup on existing authorized origin can establish pooled connection; no new PLAY, route/epoch cancellation and bounded admission; actual DNS/TLS/QUIC benefit remains. |
| 04 | A — explicitly picked finite clear metadata/init preparation, exact URI freshness fences; runtime eligible hit benefit remains. |
| 05 | A — one serial warm lane, two attempts per picker, cancellation and first-use/discard metrics; preset/position prediction and actual waste remain. |
| 06 | A — typed prefix decline inherited plus ordered receipt/render evidence; real overlap remains. |
| 07 | A — independent eligible parts and exact retry inherited; actual early callback proof remains. |
| 08 | A — existing native lease-to-Media3 plus privately owned initialization transfer and wipe-on-close; matched copy/ownership measurements remain. |
| 09 | A — eliminate redundant progressive initialization copy and count transferred bytes; quantify remaining full-parent/JNI copies. |
| 10 | P — bounded native arenas/reuse inherited; device capacity and lifecycle remains. |
| 11 | A — reset/stale-format fencing, one-decoder scope unchanged; moving frame transition/reuse physical proof remains. |
| 12 | A — implemented explicit bounded Media3 source-prepared direct picker owner; synthetic actual manager shared-player transfer test passed, real eligible hit and benefit remain. |
| 13 | A — existing independent required sidecar work plus actual selected programme/audio/CC ownership gate; actual audible/visible continuity remains. |
| 14 | P — existing slow-source order; deadline/delivery comparisons remain. |
| 15 | P — AUTO buffer policy retained, manual quality unchanged; runtime matched behavior remains. |
| 16 | A — stale callbacks cannot retire fresh handoff, generation reset; last old moving/new correct picture gap remains. |
| 17 | A — exact final-URI freshness and authorization-scoped metadata warmup; real certificate/config/epoch proof remains. |
| 18 | A — network/account retirement, exact scoped observations; actual recovery and cancellation measurements remain. |
| 19 | A — existing exact native/graphics/player retirement plus endpoints and post-return-to-one inventory; sustained real ownership remains. |
| 20 | A — actual seek dispatch timestamp, codec and EGL vs physical distinction; old moving frame/spinner/scanout correlation remains. |
| 21 | A — elapsed 1x clock consistency instead of fixed 10s seek tolerance; exact source/media/physical seek continuity remains. |
| 22 | A — independent mobile/TV budgets retained, actual display/rendition/thermal/device windows added; low-RAM physical TCL evidence remains. |
| 23 | P — retain authorized entitlement/Widevine/capture policy; physical lifecycle remains. |
| 24 | A — detect network identity changes within same transport; controlled and natural poor-network testing remains. |
| 25 | P — exact pinned two-phase finite lease inherited; no network while frozen and target latency need device evidence. |
| 26 | A — stage-resolved first fragment read, selected tracks, input format, release request; measure and remove demonstrated post-install bottleneck. |
| 27 | A — exact metadata/init/fragment scope and bounded preparatory cache; 4/8 feed reuse/quality measurements remain. |
| 28 | P — existing strict range validation/backoff; actual range benefit remains. |
| 29 | A — exact dispatch, per-action geometry/readiness verdicts, no physical claim from callback; physical timing remains. |
| 30 | P — adaptive finite foreground lanes retained; matched 8-feed queue time remains. |
| 31 | A — exact generation-aware callbacks and submissions, bounded ingress, remove batch allocation; actual 60/120Hz deadlines remain. |
| 32 | A — 700ms threshold, real main acknowledgement timestamp, bounded detail and traced replay/layout work; actual attribution remains. |
| 33 | A — bounded metadata-only HUD sampling, animation cadence and capture retained, immediate epoch/mount rearm; matched CPU/geometry remains. |
| 34 | A — lifetime warmup-use/discard and cache counters at bounded diagnostic intervals; measured cache benefits remain. |
| 35 | A — bounded native/graphics owners plus actual matched 1/4/8 and post-return resource samples; real ≥15% target and stable endurance remain. |
| 36 | A — explicit FIFO admission tickets prevent bypass of waiting groups; cancellation and deadline tests; real pressure/priority evidence remains. |
| 37 | P — passive HLS/parts/RAP capability counts inherited; actual authorized offer qualification remains. |
| 38 | O — physical-only gate for actual Samsung phone, low-RAM TCL TV, both cast paths, protected/live/replay and all feature acceptance; exact signed APK ready after full automated publication gate. |

## Cloud verification

Local development only, using the existing SDK/JDK/Gradle setup. Native Rust pin 1.91.1, NDK 28.2.13676358, cargo-ndk 4.1.2, pinned Kvazaar commit `c997f08c805bd7ec82233654e417e06fe7c83cba`. No release signing credentials used. A locally signed debug APK does not update a persistent-CI-signed app. See central ledger for exact test outcomes after validation. No proprietary app code, keys, captured protected pixels, unauthorized endpoint probing or release package supplied.

**Executed cloud evidence:** 1,550 actual default SDK36 JVM tests passed (2 skipped initially), plus 13 Gradle runner class placeholders which were initially included in the raw XML total of 1,563. A further 66 actual focused tests passed with baked transport fixtures and explicit SDK33/34 tests enabled; 1,616 actual distinct JVM test cases passed across both runs. Android lint and instrumentation source compile succeeded. Full Python host suite 551/551, Rust host library 138/138, Cast JS tests and generated HEVC/baked transport fixture verification passed. All four Android Rust ABI libraries built; ELF build IDs and 16KiB alignment checked. Physical tests and actual emulator instrumentation remain unexecuted. See the central performance ledger for commands and scope.

## Sequential coding checkpoint (SF-01–29, then S-01–38)

All 67 IDs have an individual source-review disposition above, in the requested order; shared changes are recorded against each affected requirement only after review. Source review is **67/67 (100%)**, not complete implementation or release acceptance. The direct-path Media3 PreloadManager integration (S-12) remains open: the existing FeedPlayer directly owns its allocated MediaSource, playback allocator, track selector and DRM manager; a second manager/player or duplicate archive prefetch is not an acceptable substitute. SF-18/SF-25/SF-26, S-24/S-38 and trace-dependent portions of other items require the actual hardware and authorized playback before a measured correction/acceptance can be made. No global renderer/refresh/quality policy changes were made to guess at those results.

Second checkpoint corrects callback ownership, diagnostics, staged startup, actual progressive evidence, transient copies, replay work, metadata-only clock demand, bounded manual transport warmup, and acceptance gate coverage. All consolidated tests for this second checkpoint are pending; the preceding executed evidence applies only to the first checkpoint. No physical acceptance was implied.

### Consolidated cloud verification — second source checkpoint

Application source SHA `9e2f616a1d4d9bbbb5f7af437a6a9356d96ecf97`; the subsequent `89892969` is a host regression-contract-only correction (no Android or native source changes).

- One consolidated Gradle invocation using the original pinned fixture/toolchain inputs, SDK 33/34/36 tests enabled via a local init script, took **7m01s**. `:app:testDebugUnitTest`: **1,627 actual JVM test cases, 0 failed, 0 skipped** across 312 XML class reports. `:app:lintDebug`, `:app:compileDebugAndroidTestKotlin`, `:app:assembleDebug`, and `:app:assembleDebugAndroidTest` all passed. Instrumentation compilation/packaging is not instrumentation execution.
- The host Python suite first detected one stale source-formatting assertion after replacing a hot-path Triple allocation with a primitive snapshot. The updated assertion checks snapshot fields, ordering, lock/dispatch release and no Triple; targeted check and consolidated rerun passed **558/558**. This did not change the APK source identity.
- Rust source unchanged since the earlier 138/138 host test pass and 4-ABI NDK build. APK's four `libpitwall_g0.so` files match AGP's stripped output and the native build IDs match the cross-build inputs. Both local APK signatures verified (debug v2, not the persistent release signer), 16 KiB zip alignment passed. Application APK SHA256: `b939a4fb9dfd95bfb6430cb7d840056b3cd78f44488d089bd3d4a4b2c2a926c7`; androidTest APK SHA256: `7eed80b89628f160394fc53823b6a28fe633c389462d7df2ce61b8cff10505e9`.
- Actual physical phone, constrained TV, both casting modes, real entitlement/authorized media, controlled radio trials, exact physical scanout, measured startup/thermal/memory and performance targets remain **UNVERIFIED**. No physical test or emulator instrumentation was executed. S-12 direct preload remains open, along with other source/trace gaps as individually recorded above. This is a tested engineering checkpoint, **not a release qualification**.

Previous checkpoint source dispositions by ID: I = 3/67 (4.5% inherited source completions), A = 42/67 (62.7% advanced with outstanding obligations), P = 17/67 (25.4% partial/preserved), O = 5/67 (7.5% open). These are mutually exclusive primary row dispositions; SF-03 is counted by its leading I (with further A work). All 67 reviewed; no percentage equates review or builds to physical acceptance.

### Exact-source GitHub automated device verification

Run #1132 (prior repository actions/runs/48005643310) completed **SUCCESS** on GitHub source `ee461713d9e6e85b6fb6259f700113414212bf1c` (same production application/native sources as `9e2f616a`). Started 12:21:07 IST, completed 12:51:59 IST (30m52s). The repair-mode dispatch used `android_emulator_proof_only=true`, `rust_feed_matrix_proof=true`, `rust_research_tier=repair`, `rust_adaptive_proof=false`, `hud_deep_proof=false`, `android_test_layout=parallel`. Native/host/browser, M75 stitching, M66 allocator and Android unit/lint/build succeeded. All five critical correctness workers and two phone/TV route-ownership soak workers succeeded. The final evidence verifier (prior repository actions/runs/48005643310/job/147285170555) explicitly reported **PASS: 7 complete exact-source emulator artifacts (parallel; repair)**. The earlier repair-mode and lint failures are not present in this run.

Confirmed directly in phone31 (prior repository actions/runs/48005643310/job/147278988455) and low-RAM TV31 (prior repository actions/runs/48005643310/job/147278988424) logs: `SingleDecoderSceneInstrumentationTest` (including the added source-index reorder checks) and `SingleFeedRelayoutAndroidTest` executed and passed on each. This advances automated regression evidence for SF-01, SF-03/04/05/13/15, S-11/16/19/31/38 and related invariants; it is not evidence of every actual F1 feed transition, exact physical scanout, actual authorized pre-parent render, thermal/memory goals, device parity, or production Cast acceptance. The repair-mode verdict deliberately excludes the full research/adaptive/endurance/HUD research gates and publishes no distributable APK. Physical and remaining source obligations in the 67-row ledger are unchanged.

## Further source follow-through (after verified run #1132)

SF-18/25/26/29 and S-22/30/31/35/38: implement a shorter, explicit **matched 1/4/8 device windows** diagnostic (three 60-second windows), without replaying the 56-edge correctness sweep or forcing OS refresh/quality/render policy. At each observation use the **actual attached video output owner** and its display rather than the requested renderer; collect output/display identity, sampled refresh and display mode, per-feed actual rendition dimensions, temperature, thermal status, power state, brightness, and existing memory/GC/app-frame metrics. Stop a matched window on network/renderer/quality setting changes or critical thermal state. The new host comparison axis (renderer, refresh, same) rejects absent output, mixed owner/display, changed actual renditions, unqualified brightness/power/temperature or variable refresh outside the requested axis. No physical scanout or app-attributed battery claim; a phone must execute the comparisons. Source review advanced SF-18, SF-25 and SF-26 from open tooling to implemented comparison tooling; real device qualification remains outstanding. Tests for this new source follow the consolidated coding batch.

S-12 source follow-through: an explicit manual **Direct source preload** profile now prepares the exact already-authorized clear direct replay replacement in Media3 DefaultPreloadManager at the source-prepared stage only. One candidate, at most two attempts/per picker, 2.5-second age ceiling; no additional PLAY, no samples/tracks/DRM session/decoder, no archive prefetch. The idle staged player is the eventual ordinary replacement, not a second player for the same source; the manager shares its exact MediaSource factory, per-feed allocator/load control, playback looper and renderer policy, and retains the source only until player retirement. Exact stream, current offer/account/network, old tile/owner, user settings, memory/thermal/buffer admission and seek/lifecycle checks fence consumption; a missing, pending, failed or expired stage uses ordinary direct replacement. Cancellation without coroutine entry closes the candidate. Default and scripted cold routes are unchanged. Offline synthetic Media3 regression tests are included; actual authorized benefit and no decoder overlap remain device acceptance.

SF-05/06/13/14 and S-13/16/23/29/38: add explicit actual audio and caption group selection, expected vs observed programme identity and exact selected archive child evidence at action/system sample boundaries, redacted language and no track IDs/URIs. Absent tracks are distinct from a definite wrong owner or disappearing previously selected programme/CC; the stricter schema 5 internal gate requires programme as well as geometry/readiness evidence. Actual audible sound/visible caption continuity is still physical.

S-01/02/03/18/24: opt-in OkHttp actual DNS/connect/TLS/acquisition event counts, including acquisitions without an observed connect; native and QUIC event evidence remains unmeasured rather than inferred. Automatic transport comparison stops on exact default-network change (including same-transport replacement). Existing real-route observer now records bounded redacted actual network-change episodes, validation and sampled playhead progression/owner/seek continuity; it does not simulate radio recovery or assert new-route bytes/physical presentation. SF-20/21/22/23/27/S-19/22/30/35: matched-device windows add full ownership samples immediately after returning to one feed and after ten seconds of observed stable single-decoder ownership, in addition to existing per-window native/Java/graphics/PSS/GC observations. Device traces must establish actual root causes, reclamation and improvements.

Remaining inherited/partial implementation review: SF-01–04 retain generation/layout fixes; SF-06 intact named/default/Snap/free/TV/capture geometry and instrumented transitions; SF-07–10 strict progressive prefix/early proof/wait/startup instrumentation retained, actual observed packaging and delay required to choose any further optimization; SF-11/12/16/17/19–24 bounded ownership, trace and allocation improvements retained; SF-15/28/29 and S-38 require the real device and performance evidence. S-04–11 existing bounded prep/native/lease/arena/decoder paths unchanged; S-13–17, S-19–23 existing sidecar/priority/buffer/handoff/security policies retained; S-25–28 exact two-phase/quality/cache/range guards retained; S-30–37 existing adaptive lanes/pacing/UI/HUD/cache/owner/admission/capability routes retained. Do not invent measured root causes or turn unqualified protocol, buffer, refresh, quality, capture or DRM changes into production defaults. The new code is a source checkpoint pending consolidated verification, not a completed physical plan.

### Follow-through consolidated validation

Application source `4154b66a772a82d42fa39c9a87f0d1c6c266fc7d`; documentation-only phone checklist `ac7cca92`. Cloud Gradle consolidated invocation passed in **8m20s**: 1,633 actual JVM tests across SDK33/34/36, none skipped or failed, Android lint, instrumentation compile, app/test APK assembly. The new real Media3 source-management test prepared a synthetic silence timeline with one MediaSource creation, zero preloaded periods, zero allocator bytes, an idle zero-item player and exact one-time source transfer to that same player. New programme, connection and network episode tests passed. Full host Python 561/561 passed. Rust unchanged from the previously validated 138/138 and four ABI libraries. Local debug APK SHA256 `afe1f0ea5bcc2d5255dbe84db39e3e5a102c96aebe8d1e60cb7e95639849e05b`, test APK `9b54ee6f848dd3bee6387018d6fcb42164c071a63870805bca37557046ea231c`; APK signature verification and 16 KiB alignment succeeded. Local signer is not the persistent CI signer. User explicitly requested an installable phone testing APK, so use the existing `plan-j-release` tested signed debug artifact workflow, not bypassing the publication gate or altering signing. See [phone checklist](PITWALL_PLAN_S_SF_PHONE_TEST_CHECKLIST_2026-12-08.md).

Four previously open source-tooling/integration items (SF-18/25/26 and S-12) now have executable and automated-tested implementation, but measured targets and physical acceptance are still outstanding; S-38 is the actual device/feature gate. Other original source dispositions remain evidence-dependent, not automatically closed. Do not claim all 67 accepted on the basis of compilation.


### Signed phone APK — Build #1133 (2026-12-08)

Workflow #1133 (prior repository actions/runs/48014234848) completed SUCCESS on exact source `f6cbe8269af9fbbf194db11fbfbfd103f4a59423` from 13:21:19 to 13:47:52 IST (26m33s). Existing `plan-j-release` publication configuration; no release gate or signer changed. Admission, M75/M66, native/host/browser, Android unit/lint/build, 5 critical correctness, 2 route ownership soak, 8 G.0 performance and 11 Plan J playback workers passed (26/26), followed by final APK regression and publication gate (prior repository actions/runs/48014234848/job/147312260534). Exact artifact proof: 844 actual synthetic clear-decoder regression cases, including 176 overlap cases; actual authorized physical acceptance remains PENDING.

Download `the predecessor project-custom-debug-apk` (prior repository actions/runs/48014234848/artifacts/16149655199), package `app.the predecessor project_custom`, version **1.0.2266** (versionCode 102266). APK extracted locally: SHA256 `b34ff52b087e1f4a2b827760f67558f1868787b93ba6185322dce8324e44847b` exactly matched the verified publication provenance; APK signature verified against its persistent the predecessor project Release certificate, 16 KiB alignment passed, all four ABI libraries present. No official release or production-default promotion. See [exact phone checklist](PITWALL_PLAN_S_SF_PHONE_TEST_CHECKLIST_2026-12-08.md); first run the progressive real replay suite on Wi-Fi and share generated report/logs.

Updated primary row status counts: I=3/67 (4.5%), A=52/67 (77.6%), P=11/67 (16.4%), O=1/67 (1.5%). These are implementation dispositions, not acceptance or an estimate of latency improvements. All source changes independently supportable before actual device measurements are included in the test checkpoint; remaining corrections require on-device evidence, notably source packaging and actual presentation, post-install bottleneck, sustained allocation/temperature, protocol choice, feature parity. No claim of 100% final source closure or physical acceptance.
