# GrandVisor Plan A2.1 — Playback continuity, residual work and evidence-led Rust optimization

**Status:** Owner approved A2.1 implementation, including an isolated native Rust player A/B pilot, on 2026-12-11. See [live coding ledger](PLAN_A2_1_CODING_STATUS.json) for actual progress. Production-default promotion and release remain separate. CI dispatch only after applicable coding and available tests complete.
**Branch:** native-rust. Baseline: Build 1178, b5a909b89a6f488adde2aafca587a51b9d2f9cbb, green CI, 31/31 packaged API31 instrumentation; not a release. Build 1175 control: e787233c7acfb10af6aaa1939a6d966f5d0117ff. Build 1174 and 1166 are historical controls, not interchangeable paired baselines.
**Predecessors:** [A2 original plan](GRANDVISOR_PLAN_A2_RUST_FIRST_ARCHITECTURE_2026-12-09.md), [A2 ledger](PLAN_A2_CODING_STATUS.json), [A3 revision 2](GRANDVISOR_PLAN_A3_NATIVE_RUST_REVISION_2_2026-12-10.md), [A3 ledger](PLAN_A3_CODING_STATUS.json). A2.1 supplements these after the physical phone screen; it does not silently close or renumber earlier work. Execute directly, no delegated specialist agents.

## 1. Evidence and decision

The owner supplied four archives: l1178pitwall-plan-r-181739113-a3-summary.zip, pitwall-plan-r-123739097-a2-1.zip, pitwall-20261210-131624-968.log.zip, l1178pitwall-20261211-055314-119.log.zip and a screenshot. Integrity checks passed. Automated exhaustive parsing/scanning covered 76 JSON files and 201,507 raw log lines across ten raw logs; relevant source and traces were examined. This is not a claim of manual review of every raw line. Same Samsung SM-S908E Android 16 and replay content, different replay anchors across builds/runs. Exact artifact identity and stable observed network route within the matched A3 campaigns; cross-build comparisons are descriptive rather than causal. Neither physical scanout nor independent final promotion is certified.

| Endpoint (milliseconds, min / median / max) | 1175 | 1178 |
|---|---|---|
| 1→4 internal readiness | 2423 / 4740 / 7119 (24) | 1837 / 2746 / 5299 (22) |
| 1→8 internal readiness | 3889 / 4626 / 6075 (14) | not measured by A3 campaign |
| Reset to single | 669 / 933 / 1430 (37) | 533 / 694 / 3902 (17) |
| Seek | 412 / 1090 / 1598 (44) | 230 / 954 / 1116 (22) |
| Anchor seek | 359 / 480 / 675 (44) | 157 / 368 / 1049 (24) |

Median four-feed readiness improved 42.1%, but not instant. A3 warm re-selection 2816 / 2955 / 3665 ms (4); warm release 975 / 1109 / 1379 (4). Startup stages across 26 activation/reuse observations: prepare→required media 471/772/1267; media ready→prepare dispatch 74/106/853; dispatch→first read 292/624/1029; first read→codec release request 119/170/323; dispatch→first frame callback 440/800/1181. Overlap: do not add these intervals. Source shows full-screen preparing cover keyed to composedGlReady (Viewer.kt); existing preview/fallback and conditional retention are not proof of uninterrupted physical output. Endpoints show one active decoder, not continuous scanout. ~50 rendered buffers/sec in typical short windows; no explicit fatal Java/OOM/standard ANR-in signature in scan. Codec/BufferQueue/queue/player exception diagnostics warrant transition-correlated classification, not a crash claim.

A2: 44/44 observed; 13/22 matched screens, 9 incomplete. A3: 22/24 observed; 7/12 matched screens, 5 incomplete. The two selection candidate arms were unavailable. All physical display verdicts unverified; startup percentile not qualified. No promotion.

| Pair (candidate-control CPU percentage points, 100%=one core) | A2 phone | A3 full / targeted | Decision |
|---|---|---|---|
| Selection shadow | 4:+8.15; 8:+0.30 | not repeated | Diagnostics only; do not add permanent shadow cost |
| Selection authority | 4:-1.20; 8:-0.73 | unavailable / unavailable | Fix benchmark eligibility/order; measure native actual decisions |
| Scheduler shadow | 4:-0.70; 8:fallback | — | Diagnose fallback, not provider rewrite |
| Metadata index/payload | 4:+5.80; 8:+4.01 | miss-only / miss-only | Fix warm ownership/fixture; no demonstrated gain |
| Native lane | 4:+2.89; 8:+4.62 | +42.36 / +4.23 | Investigate regression, first control anomalously low |
| Map pose/fused | 4:-13.17; 8:-0.10 | +5.11 / +1.67 | Investigate native boundary/duplicate work and renderer cost |
| Observer detail | 4:-4.88 | — | A/A calibration needed, not product speedup |
| Fine tower | 4:-2.80 | — | Retain for targeted confirmation |
| Retained Rust HUD | — | raw ~-9 unqualified / -3.99 matched | Promising, qualify existing candidate first |
| Retained Rust tower | — | +0.24 / +4.46 | Investigate, no default change |
| Descriptor (4,8), atlas, instancing, offscreen rows, single-feed selection/map | incomplete | — | Targeted activation/eligibility repair; record unsupported rather than fake completion |

## 2. Approved implementation sequence

Items started PLANNED; actual progress is tracked in the live coding ledger. Each has isolated source review, regression tests, exact commit and separate measured/promotion status. Keep incumbent qualified route, official authorization/DRM, Media3/Android platform interfaces, supported quality/audio/captions and one active video decoder. No hidden quality/cadence/overlay degradation, insecure output or extra decoder. Do not repeat completed audits; close only unreviewed affected boundaries, then remaining original A2-00 inventory.

| ID / priority | Work and owners | Exit/acceptance evidence |
|---|---|---|
| A2.1-01 P0 | Freeze exact 1178 source/APK and original pair reports; reconcile A2/A3 status, scope receipts, classify startup log errors by generation; quantify A/A observer noise. | Provenance, raw action dedup, explicit missing/not-run, no sensitive log export. |
| A2.1-02 P0 | AppState/SelectionTransitionCoordinator/PlaybackWorkCoordinator: separate requested selection, incumbent installed/presented scene and prepared successor. Keep main feed or remaining installed composition moving during finite authorized background preparation; no premature tile hiding or relabeling. | Latest intent wins; 1→4, 4→8, 5→1, same-count replacement, rapid toggles and cancel; real incumbent ownership and clock trace; one decoder. |
| A2.1-03 P0 | Viewer/FeedPlayer/ArchiveCompositionStartup: retain valid incumbent picture/surface until commit; expose unobtrusive truthful pending-selection state; full-screen preparing only if no playable picture. Do not merely suppress text. | No dark cover during healthy incumbent prep; first correct new frame distinguished from old picture; failure leaves usable incumbent. |
| A2.1-04 P0 | Reuse existing layout-only/compatible decoder path first; measure unavoidable incompatible reinitialization separately. Audit installed-source transaction, exact position/programme, audio and rollback, surface generation/retirement. | One player/video owner where compatible; never two active video decoders; no stale/incorrect content, no leaked leases; compatible/incompatible and exception tests. Continuous physical picture vs freeze explicitly measured. |
| A2.1-05 P0 | Attribute startup stages and eliminate avoidable source install/prepare/read/queue/clock overhead; use existing validated media and exact source-window reuse, no speculative unbounded tasks. Preserve mandatory demand and admission/close semantics. | Stage brackets and exact first correct frame; compare same bytes/quality/device; test slow, cancelled, failed and superseded requests. |
| A2.1-06 P0 | Expand existing transition telemetry: intent acknowledgement, existing moving-picture gap, new-feed first correct frame, audio gap, decoder peak, actual route and output identity. | Marker-based supported clear test fixture and external physical witness; no frame-callback-as-scanout inference. Unknown stays unknown. |
| A2.1-07 P1 | Fix unlocked map in AppState.arrangeMap/keepMapOnScreen, Layouts.fitMapInside, TrackMap MapFit and handle positioning. Clamp actual projected geometry/recoverable controls rather than whole invisible panel; allow appropriate margin beyond canvas. | All four edges/corners and rotated/irregular circuits, sizes/font scale, touch/D-pad, lock/save/reopen/orientation, fold/laptop and reserved/docked mode, tower interaction. Keep control hit/draw positions aligned. |
| A2.1-08 P1 | Correct PlanA2AutomaticRunner selection candidate: establish eligible installed scene before enabling native authority, then measured eligible operations; preserve safety predicate. | Both arms same initial scene, accepted actual Rust decision, reference reducer zero on accepted route, explicit fallback/unsupported; do not treat first direct→multi as eligible if not. |
| A2.1-09 P1 | Trace FiniteArchiveMetadataReuse/native index/payload lifecycle: exact keys/expiry/ownership, reset-to-direct survival when valid, warm consume vs miss, pressure/retirement; fix actual root first. | Eligible local warm fixture and physical hit/consume with fewer mandatory requests, no invalid/stale/no-store reuse; native read/mutation/lookup receipts and bounded memory. |
| A2.1-10 P1 | Diagnose native lane and scheduler regression using per-thread CPU, boundary calls/copied bytes/allocations/lock contention, queue depth/deadline and actual fallback. Eliminate proven unnecessary work only. | Exact same demand and provider safety, zero duplicate decisions on accepted route, cancellation/pressure parity and matched improvement; retain fallback. |
| A2.1-11 P1 | Repair targeted benchmark activation for descriptor, atlas, instancing, row offscreen and eligible single/eight-feed paths; classify renderer/eligibility failures. | Actual role/window receipts or explicit unsupported; no forced flag or fake qualification. |
| A2.1-12 P1 | Attribute map/tower baseline OFF/MAP/TOWER/BOTH, A/A, per-thread/GPU/compositor, JNI/Rust/Kotlin reference counters, GC and memory. | Repeated balanced same-anchor observations, correct physical picture/rows, thermal and observer controls. |
| A2.1-13 P2 | Optimize fused pose, native retained HUD/tower and existing atlas/dirty rows: reuse structural data, skip proven duplicate interpolation/rank/packing/draw/upload, avoid redundant copies and inactive work. | Actual feature acceptance, zero old-path work where eligible (platform validation not duplication), correct pixels/text/cadence and matched benefit. No broad new toolkit. |
| A2.1-14 P2 | Conditional decision release: A2-18 provider, A2-28 HUD, A2-29 alternatives, A3-13/24–31; evaluate measured trigger table below. | Explicit PROCEED / KEEP_EXISTING / DEFER with evidence; separate scope approval for major challenger. |
| A2.1-15 P2 | Complete remaining A2-00 scoped inventory review, A2-35/36 evidence tooling gaps, ownership/lifecycle evidence, update handovers and frozen test inventories. | No unsupported full-tree manual claim; each remaining receipt disposition recorded; coding vs physical separately. |
| A2.1-16 gate | Full local Kotlin/JVM, Rust+Clippy, Python, lint, instrumentation compile, host JNI/pixel/transport, all four ABI and packaging/export checks; exact changed source regression paths. | All available tests pass; process count bounded, reap workers and avoid prior zombie exhaustion; no agent delegation. Only then one fresh exact-source CI candidate with mandatory packaged instrumentation and identity gates. No test weakening/repeated speculative builds. |
| A2.1-17 physical | Focused phone repeat and actual TCL/Android 12 low-memory TV, directed 1–8 transitions/endurance, Wi-Fi/mobile recovery, routes/quality/speed/overlays/audio/captions/cast/PiP; independent promotion review separate. | Full A2/A3/A1/U/V gates remain; no release/default promotion without qualifying receipts and owner approval. |

## 3. Disposition of original pending and conditional work

The phone benchmark was delivered; it is sufficient to prioritize and begin follow-up coding once approved, not sufficient to approve a migration. The original A2 ledger had 32 implemented, one OPEN (00), two BLOCKED_CONDITIONAL (28/29), two PARTIAL (35/36). Preserve historical ledger; this plan defines next dispositions.

| Original item | Decision now and condition |
|---|---|
| A2-00 | YES, finish outstanding read receipts without redoing completed audits. A2.1-01/15. |
| A2-01–17,19–27,30–34 | Do not reimplement wholesale; original coding recorded complete. Reopen only mapped defects and targeted qualification; A2-09–14 continuity and warm reuse, A2-16/17 selection and A2-22–27 HUD evidence are explicit A2.1 work. |
| A2-18 full demand-first provider replacement | NOT yet. Native lane/index candidates exist; repeated lane and index regressions and unqualified warm path are adverse evidence. Implement attribution and fixes now; only revisit provider replacement after parity and repeatable demand/tail/CPU benefit. |
| A2-21 further buffer ownership | Conditional: no broader change until actual copy/lease/PSS attribution identifies a benefit. |
| A2-23–27 atlas/instancing/motion/row/pose | Existing code remains, targeted activation/measurement and verified regressions reopened under 11–13. |
| A2-28 Rust-owned GLES HUD | Original conditional prototype requirement partly superseded by already implemented A3-05–12 retained HUD/GLES candidate. Do not build a second equivalent prototype. Continue existing candidate under 12–13; close as superseded only after mapping parity/scope and qualifying it or explicitly declining it. One qualified -3.99pp pair is encouraging but insufficient for default. |
| A2-29 wgpu/Vello/Rust-Skia | DEFER. No isolated residual GPU/vector/text attribution after optimized GLES; CPU regression does not establish backend bottleneck. Only separately evaluate one challenger if repeated attribution and material remaining cost justify it. |
| A2-30 additional caption/overtake optimization | Conditional on measured residual; correctness regression fixes unconditional. |
| A2-20 transport and A2-34 LTO/PGO | Keep existing experiments, no default change absent actual paired benefit, route/quality/reliability and resource parity. |
| A2-32 narrow UI model probe | Existing probe declined for lack of host benefit; do not repeat without new evidence. |
| A2-33 full Slint UI | Existing pinned prototype declined (accessibility/focus/scroll/Media3 integration gaps); no rewrite. Reconsider only materially changed eligible toolkit and benefit evidence. |
| A2-35 | YES, complete remaining qualification tooling/evidence and focused physical matrix; benchmark screen received but not all physical gates passed. |
| A2-36 | YES, consolidate actual results and rejected/deferred candidates, update original ledgers accurately; release remains conditional. |
| A3-13 | Same alternative renderer gate as A2-29; defer. |
| A3-24 | Native player challenger DEFER; 800ms dispatch→callback is a reason to profile current pipeline, not proof Media3 causes avoidable delay. Separate authorized clear-only official API pilot only if after A2.1-05 repeated identical-source attribution shows a material remaining avoidable bottleneck and safe one-decoder parity; separate approval. |
| A3-25 | Native audio challenger DEFER with player; existing audio continuity/clock/seek correctness IS in scope now. |
| A3-26 | Native caption/radio/lifecycle challenger DEFER with player; existing Android service/caption correctness in scope now. |
| A3-27 | Retain official DRM/CDM/secure output and platform-supported routes; no alternative protection/capture path. Official parity only if eligible player challenger separately approved. |
| A3-28 | Slint revisit DEFER (A2-33). |
| A3-29 | General native chrome/layout candidate DEFER; map placement fix now without migrating UI. |
| A3-30 | Taffy/SQLite/native preference migration DEFER absent measured need; preserve current schema and test map persistence now. |
| A3-31 | Native UI platform bridge DEFER; preserve Android accessibility, focus, IME, fold and lifecycle. |
| A3-36/47 | Physical endurance/benefit gates remain, new phone evidence counts only where it actually qualifies. |
| A3-46 | Independent promotion review still pending. Single-agent self-review is not independent sign-off; no delegated agents and no promotion. |

## 4. Acceptance and physical test plan

Original A2 section 6 guardrails remain binding unless revised explicitly before data collection. Proposed stronger stretch goals: no full-screen preparing overlay over playable incumbent; zero visible interruption when compatible, <=100ms compatible handoff stretch, warm activation <500ms and cold <1s stretch. Original gates: UI acknowledgement p95 <=100ms, no >=250ms main stall; warm 1→4/replace p50 <=750ms/p95 <=1500ms; cold capable-route 1→4 p95 <=2s and >=25% paired gain; 4→8 p95 <=2.5s and >=25% gain; removal geometry <=100ms and correct moving survivor; longest healthy outgoing gap <=100ms and handoff <=250ms; composed seek <=1.5s on capable route. No promise of instant new feeds on absent data or incompatible codec; report actual availability and recovery. No false claim of continuous moving picture for held frames.
Performance: fixed same anchor/content/rendition/quality/speed/route/device/refresh/brightness/thermal, balanced AB/BA with A/A noise, at least three independent balanced pairs for screening and fixed expanded N before percentile/CI claims. Original >=10% paired total CPU gain or demonstrable tail improvement without resource regression; HUD incremental map reduction >=25%, PSS <=control+5% subject to noise, no material drop/cadence/A/V or owner leak. TV separate. No combined candidate promotion without individual proof. All failures included.

**Owner test after next approved candidate build (not now):**
1. Use same replay and quality; record device, network, APK/build and anchor. Main feed 15s, add three, wait until correct four feeds moving; remove two; add back. Repeat three balanced cold/warm sequences. Repeat 4→8, 5→1, same-count replace, rapid toggles, pause/resume/seek during prep. Note freeze/black/spinner, new camera appearance and audio.
2. Map unlock: drag by track and move grip to every edge and corner; resize and rotate; lock/reopen; landscape/portrait/fold mode and TV D-pad. Note labels, clipping and reachable controls.
3. Run corrected targeted benchmark for selection, metadata, lane, fused map, retained HUD and tower; collect JSON/log ZIPs and supported clear-fixture physical witness (external observation if capture unavailable; respect secure output). Don't repeat failed old benchmark unchanged.
4. Phone mobile/Wi-Fi recovery including controlled disruption, 1x/1.5x, manual quality; repeat on TCL using supported routes. Longer endurance 20–60 min, cast/PiP/live/captions/audio + lifecycle. Full original A1 inventory remains (56 directed 1–8 transitions, 48 resource cells, 128 physical items overall); collect only missing qualifying receipts, rather than repeating accepted identical receipts.
5. Compare logs against actual moving pictures/clock; no screenshot alone suffices for cadence. Return logs and concise observations; analysis assigns each candidate qualify/rework/decline.

## 5. Tracking and authorization

Coding progress = completed approved A2.1 implementation/checkpoint dispositions / applicable planned dispositions, with exact evidence, not estimated Rust fraction. Physical, independent review and blocked conditional alternatives tracked separately. Implementation progress updates approximately every ten minutes while working, no fictitious background execution. No build until approved coding and available testing finish; no production promotion without qualifying physical and independent review. Owner approval authorizes implementation and commits; candidate dispatch follows completed applicable coding and tests. No production release is authorized.
