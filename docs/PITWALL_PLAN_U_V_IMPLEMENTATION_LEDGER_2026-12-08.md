# Plan U + V implementation and qualification ledger — 8 December 2026

Scope: the approved Plan U (U-00–31) and Plan V (V-01–32), on the existing Rust single-decoder branch. This is the source-delivery register, not a physical-device performance report. The 1142 baseline remains the reference. No measured improvement, transport protocol winner, instant-playback guarantee, or fixed CPU ceiling follows from merging source.

## Implementation lineage

| Source checkpoint | Main changes |
|---|---|
| a2c57c97 | Aligned elapsed/CPU boundaries, CPU sample provenance, once-sorted distributions |
| 3e73a4a6 | Native completion ABI and waits, packed floor validity and bound position sampler, exact memory/pin and playlist index accounting |
| ed9ff1b6 | Static clear DASH reuse scoped to exact authorization/network/trial and freshness |
| 3ffb08b0 | Clear native geometry and history descriptor reuse, bounded scratch, prefix digest and progressive delivery accounting |
| 42b45ca6 | Transactional viewer selection, surviving-camera layout, owner-stamped output, picker/direct-route preparation |
| 4e867a2a | Render-owner qualification, clear SurfaceView batching, Cast/external/browser/relay owner work |
| f0a9380a | Diagnostic verifier isolation, replay publication, typed programme preparation and selection presentation proof |
| 78db3099 | Focused candidate workflow (with follow-up fixture and wiring corrections) |
| b93fa894 | Independently scoped transport trials, ordinary-picker tests, CPU factorial/endurance, immutable metadata improvements |
| 060b5cea | Coalesced persistence, diagnostic recording, shared replay clock, bounded ownership trace |
| 7b4822b2 | Observable HUD epoch, lazy persisted radio transcripts, completeness register |
| 65d4e592 | Motion-only leases, subscriber and clock demand, retained topology, tower and optional mode work |
| 3446aa60, 5af66d9a, 056fce7f | Exact sealed-baseline fixture proof, static contracts, workflow validation and instrumentation inventory |
| 23c0ccbb | Semantic race-control projection parity test, with positive coverage for all six projections |

All mandatory source changes and the specified guarded comparison mechanisms are in this combined source set; evidence-gated candidate changes remain off/not promoted for the stated reasons. The tests below relate to source checkpoint 23c0ccbb (the subsequent register update is documentation-only).

## V checkpoint mapping

"Source" describes the delivered change. "Trial" means a guarded experimental mechanism or measurement-only change; it is not promoted by default. "Conditional" means changes whose correctness/performance prerequisites in the approved plans are not yet measured; no unsupported feature or speculative architecture is enabled. All actual phone/TV, live, Cast, network and long-run acceptance remains independently pending.

| V | U crosswalk | Source/conditional disposition and acceptance |
|---|---|---|
| 01 | 00,01 | CPU+wall same window, PSS/JSON outside denominator, counts/sample coverage. Physical A/A and baseline match pending. |
| 02 | 23 | Exact EGL correlation/error and scene stamp, evidence scope explicit (not display scanout); marked fixtures and moving-camera callbacks. Physical marked layout/motion still required. |
| 03 | 11,23,31 | Retained incumbent survivor crop + final bounds, presented set separate while direct route prepares, tower/map independent. Test continuously visible tower 5→1, batch and repeated remove; exact pixels, not bounds alone. |
| 04 | 11,17 | Staged direct/clear ownership, refreshed replay anchor, silent preparation and exact token; no additional hardware decoder. Rapid tap/cancel, pause/seek/audio and expiry test pending. |
| 05 | 07,23 | Presented camera mapping and chrome, exact scene submission callback, selection intent separate and bounded failure. Wrong-camera/blank and accessibility checks required. |
| 06 | 17 | Warm picker promotion by exact source/anchor, joins bounded job, cancellation/expiry and ordinary picker cold/dwell/invalidated diagnostics. Compare actual warmed use and moving presentation. |
| 07 | 11,17 | Indexed finite alignment, fresh DASH/offer/init metadata, programme sidecar classification and admission, source-phase observability. Actual provider body/first-frame delay and quality boundary to be measured. |
| 08 | 14,17,18 | Compatible input metadata retention, staged foreground generation and incumbent, bounded exact owner retirement. Trial compatible renderer physical host; no extra decoder. |
| 09 | 01,11 | Lightweight benchmark request gate, runner split and lazy activation; no idle heavy verifier. Reproduce original lifecycle stalls and trace header independently; no claim that all Compose jank is gone. |
| 10 | 12,21 | Worker replay core/preview publication with epoch, coalesced status; route and attach/prepare timestamps. Authenticated and cold process comparison required. |
| 11 | 01 | Bound probe entry instead of shared registry monitor; lean observer and detailed mode, exact cumulative work/gaps and histogram coverage. A/A observer-cost confirmation required. |
| 12 | 02,04 | Packed floor window + shared clock/source identity + metadata/motion demand. Owner/replay/live/seek/late corrections parity. |
| 13 | 03,22 | Retained immutable native position sampler owner and brackets, fallback parity. Exact timestamp and missing position tests; physical cadence. |
| 14 | 05,24 | Bounded leased pose slots and immutable topology, position-only geometry trial; no default split-VBO promotion absent pixel and CPU win. |
| 15 | 07,10 | Shared clock and demand, retained map transform/static circuit, unchanged publication suppression; moving cadence and geometry unchanged. |
| 16 | 06,07 | Worker canonical tower row revisions and stable per-field formatting, badge demand apart from map; verify late corrections, race/qualifying and TV scrolling/focus. |
| 17 | 23 | Clear SurfaceView batching, owner-scoped EGL/correlation, explicit compatible clear renderer reuse trial, protected path unchanged. Physical renderer qualification gates default promotion. |
| 18 | 08,09,10,24,29 | Exact optional history/sampling, lap summaries, Edge/Pit and fit, paused radio. Optional shader interpolation/streaming resampling/combined host only after evidence, no slowdown substituted. |
| 19 | 13 | Native clear configuration/geometry/cache header reuse exact ordered cells; malformed and replacement init remain checked. |
| 20 | 14 | Separate completion CV, timeout/close/retirement; no successful 2ms polling. Ensure deadline and cancel/seek stress. |
| 21 | 15 | Clear bounded prepared scratch and validated static input plan, one-pass moof parse; independent validation retained. |
| 22 | 16 | Exact incremental cache/owner/pin totals, trace native shared lock/fill/wipe. Conditional private reservation/wipe move not done without measured lock contention and memory/wipe proof. |
| 23 | 18 | Typed independent early-prefix admission/counts, raw SHA digest correctness, changed-feed-only drain, fallback remains fail-closed. No early delivery claim without real independent prefix use/fault proof. |
| 24 | 12,21,22 | Latest immutable preference snapshot ordering, preview worker/range ownership, exact compact history, live topic reuse/typed control. Long-live capture and selection/persistence restoration gates. |
| 25 | 19,20,29 | Exact reference rational/geometry and raw digest changes; protected processing and validation deliberately intact. Lazy optional work only where eligible; unmeasured optional runtime algorithms held. |
| 26 | 25–28 | Cast versioned geometry, packet/worker scope, receiver frame callback/dirty viewport, indexed sidecar/relay, baked wait/cancel and proof. Separate Cast/device qualification. |
| 27 | 30 | Explicit in-app transport comparison with independent provider/compositor configuration; scoped, cancelable and restored. Existing default remains. |
| 28 | 30 | OkHttp declared H1/H2, Cronet actual H2/H3 and Rust observed H1/H2/H3 eligibility; observed mixed/fallback recorded and excluded from qualifying exact arms. |
| 29 | 30 | Phase/sample provenance and native observed response, queue/cancel/body, exact cache scope. Conditional network callback snapshot/private read scratch or range policy not applied absent qualified same-protocol win. |
| 30 | 30 | Controlled crossover order, persisted evidence and paired comparison, explicit unsupported/missing results. No unconditional protocol change. |
| 31 | 00–29 | In-app matched OFF/MAP/TOWER/BOTH on 1/4/8 at 1×/1.5×, 120s steady, repeated counterbalanced blocks, endurance and lean/full evidence. No fixed CPU floor. Physical trace, repeated measurement and optimization loop remain. |
| 32 | 31 | Focused unit/native/marked fixture workflow, current native ABI provenance and signed APK candidate. Actual full 56 directed + quality + physical acceptance remains mandatory before release. |

U-00 through U-31 are accounted for by the crosswalk above (each U is explicitly listed individually or within a contiguous range). Neither plan permits treating an unmeasured conditional optimization as a demonstrated win. U-31/V-32 device qualification is separate from coding completion; the focused candidate is not a release certificate.

## Validation and next evidence

- Preserve the current ordinary playback default, strict hardware single-decoder limit, full visible HUD, entitlement and authorization, quality, audio and captions.
- Test local source/ABI and marked fixture correctness before triggering the focused phone workflow; its signing/ABI/fixture evidence is bound to the candidate hash, not to an earlier tested native binary.
- Physical Samsung: five→one with map and tower continually on, ordinary picker cold/warm/expired and same-count replacement, rapid cancel/seek, quality changes, first correct moving picture and longest incumbent freeze.
- CPU: compare 1/4/8 at matched speed/network/rung/thermal on phone and separately TV; no raw 1142 vs candidate comparison with unequal conditions. Use the overlay comparison and full diagnostic A/A; do not present an emulator-only result as TV CPU evidence.
- Network: screen actual protocol per request; compare matched same-protocol provider and within-provider H2/H3 separately, then progressive only in its separate trial. A configured protocol is not a negotiated protocol.

## Local gate results — before APK dispatch

| Gate | Result |
|---|---|
| Native Rust host tests | 142 passed, zero failures |
| arm64 Android JNI cross-target compile | Passed |
| Production Kotlin and Java compilation | Passed |
| JVM and Android instrumentation source compilation | Passed |
| Focused JVM suite | 290 passed, 40 classes, zero failures/errors/skips |
| Production source wiring | 96 passed |
| Strict native route wiring | 4 passed |
| Native packaging contract | 11 passed |
| Focused candidate script unit tests | 3 passed |
| Full mocked instrumentation inventory/collection | 16 passed |
| Cast browser receiver regression suites | Passed |
| GitHub Actions static validator (actionlint 1.7.7) | Passed |

The first JVM run identified an identity-equality assertion in the new flag projection test. It was corrected to compare all semantic fields and exercise nonempty red/green, resumption, safety car, restriction and chequered projections; the entire focused suite then passed. No runtime behavior was changed to bypass an assertion.

The candidate workflow uses the successful full reference run 48053665440 (build **1140**, distinct from the physical comparison baseline 1142) for independently verified, unchanged fixture/Swappy inputs only. All four application Rust libraries and the APK/test harness are built from current source. The focused candidate is **not** full release qualification; no physical test or measured CPU/latency claim is made.

### Additional validation and first candidate attempt

After dispatching build 1148 from 13fb3be3, the full local JVM suite at that exact source also passed: **1,626 tests / 314 classes, zero failures/errors/skips**. Actions completed current-source Rust builds for all four Android ABIs and host regression jobs. The fixture job was cancelled at its 12-minute limit while Ubuntu's apt mirror was still timing out fetching FFmpeg dependencies, before fixture verification or APK assembly. The corrective workflow change uses the repository's already-tested checksum-pinned FFmpeg cache, preserves all fixture/native/APK verification, and changes no runtime source.

### Android test follow-up

Build 1149 used the pinned FFmpeg setup successfully. Its first attempt hit a transient corrupt NDK archive from the Android SDK service; retrying the failed job retained the successful fixture/host results. The second attempt assembled the APK and ran all 16 required Android instrumentation tests. Fifteen passed, including the five-to-one tower-continuous layout, real Media3 handoff and both marked single-decoder surface paths, JNI validity/prefix, pose slots and split HUD parity. The baked Cast overlapping tile painter-order pixel oracle failed; publication was correctly blocked.

Commit 8c74c890 coordinates control stacking/clipping with the actually submitted scene (rather than requested geometry), explicitly orders baked retained children and includes header z/geometry in retained proof. The oracle now uses coincident distinguishable actual headers and requires both directions of pixel change, forced-fresh parity and restoration of the original capture. It is not removed or relaxed. Full Kotlin/Java and Android test source compilation plus all 1,626 JVM tests passed again after that fix. Actual Android rerun remains required.

The retry lane admits the successful prior native and fixture prerequisite artifacts from run 48106086138 only after exact immutable archive/hash, source-tree, recipe, ABI/compiler and baseline checks. The original Rust source SHA/run and fixture provenance remain recorded; the app and test APK are newly built and subjected to all 16 Android tests and signing/identity gates. It never carries a prior failed APK forward. Real read-only artifact admission was locally verified for both prerequisites.

Build 1150 reproduced the same Cast assertion. A targeted API 31 software-emulator diagnostic established zero pixel delta even after forced fresh texture capture and forced root recording, while root revision and intended order changed. A solid actual-header marker then proved the second header was absent. The root cause was the shared local awaitingLocalMultiview guard: a two-tile independent capture without a local composed host entered local activation suppression with no preview tile. This hid both capture painters. The route-specific fix preserves exact submitted-window gating when an atlas is tracked, local-only preview suppression otherwise, and independent capture visibility and actual geometry. It removes the unnecessary broad painter rekey. The regression includes a JVM route truth table and a real marked, forward/reverse/fresh capture pixel oracle. Slow software-emulator deadline override is offline DEBUG instrumentation-only; hosted CI and real playback retain original deadlines.

### Successful phone candidate — build 1151

- Application source 628cf16025ec979b35180b938c89b9b7ebc87984; Android versionCode 102302.
- Full local JVM suite after route fix: 1,627 tests, 314 classes, zero failures/errors/skips. The previously failing full BakedCastCapture test passed on local API 31 software emulator (195.603 s with explicit offline test deadline).
- Hosted workflow 48117276963: **success**, 9m14s elapsed. Focused JVM 291/291; all 16 actual Android gates, including both marked single-decoder renderers, continuous-tower five-to-one, and Cast painter order, passed at the normal deadlines; package, signer, ABI, build IDs, symbolication, alignment and fixture checks passed.
- Signed APK candidate artifact (prior repository actions/runs/48117276963/artifacts/16194067242) (SHA-256 c5fc81d4f758e1f5192db4b8c9132b24bff7017f3149297cf12fd3c67ff239bc). Artifact and APK hashes independently checked after download.
- Native source 4e404bcf39e9de7ac0e7c5b7c1805fb459677e6d / job from 48106086138; exact Rust tree and compiler recipe unchanged and original proof retained. The APK/test harness were rebuilt and tested at 628cf160.
- Qualification: physical phone **test candidate**, not a full release certificate. Actual Samsung/TCL latency, sustainable CPU, thermal, energy, live/Cast and transport promotion decisions remain subject to controlled physical measurements.
