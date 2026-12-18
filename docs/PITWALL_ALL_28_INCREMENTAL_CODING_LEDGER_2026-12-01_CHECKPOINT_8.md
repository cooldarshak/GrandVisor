# HUD implementation closure checkpoint 8 — coding only

Source snapshot: `453fa22d2f6d9f5027fc8b9b8be8ea19f1962600`. Branch: `feature/architecture-g-rust-stitching`.
This ledger records implementation and regression/proof authoring, not compilation, executed acceptance, or physical performance. The user explicitly holds builds, tests and benchmarks until coding closure. No experiment is promoted to the default.

## Aggregate coding checklist

| Workstream | Authored checklist | Coding completion |
|---|---:|---:|
| HUD-01–HUD-07 | 89/89 | 100% |
| B972-01–B972-13 | 90/121 | 74.4% |
| R4-01–R4-08 | 43/65 | 66.2% |

B972 and R4 are carried forward from the earlier ledger, not re-audited or increased based on shared HUD changes. HUD-01/02/04/05 retain their earlier completed implementation counts; the following closes the outstanding HUD-03/06/07 coding items. A check means source and test/proof implementation exists, not that an assertion passed. Compilation, runtime activation, correctness, pixel equivalence and improvement remain unverified.

## Consolidated implementation evidence

| Commit | Work |
|---|---|
| 714e844b77fc6873119b28d5d5eed8cad6ee3524 | Fractional Track/Edge primitive alpha; bounded grouped Pit raster; unsafe geometry fallback |
| 2d5af7b03f933a320eef771415330d1b2a7b8a60 | Real descendant draw ownership and re-sealing; capture feedback and interaction ownership |
| f5ca0426228e6934006250d39b44a7a8787bf2be | HWUI first committed frame, geometry epochs, whole-pair fallback, complete capture readiness |
| 53b3f65ea424c2bb47bda44ca00b154936a3d539 | Real ViewerLayers capture fixture with captions, map modes, panel changes, fresh video, counters |
| 9234dbf57b38cca69a2d14644d12207c55757dc8 | Actual clear panel parity fixtures, combined/independent hosts, alpha, interaction, lifecycle |
| b7b43560397639541c450dc47bd0157025868c65 | Stable tower interaction during handoff; test runner inventory and strict paired evidence |
| 03e45ba1175fec4157d437b7ee5676ce7ff39af1 | Onboard, diagnostics and tile-state ownership; actual same-clock field changes; live buffering fresh-only |
| 7cb1d78343fbce2fea17e913232af2a491d33315 | Tile ordering, focus, interrupted recording and detach/recreate fixtures |
| 453fa22d2f6d9f5027fc8b9b8be8ea19f1962600 | Sustained proof process-memory and owner samples, strict sample identity |

Previous source evidence: checkpoint 6/7 ledgers, HUD-first handover, and source commits through 5bf38303059f5574d3565034d92196707a9fed64. Retain these as the evidence for earlier completed items.

## HUD-01 — 15/15 authored

Sources: OverlayRasterOwnership, OverlayAtlasLayout, OverlayGlSprites, OverlaySpriteRenderer; prior checkpoint ledgers and 714e844.
Regression/proof: OverlayAtlasLayoutTest, OverlaySpriteRendererAndroidTest, HudMapBackgroundBudgetTest, OverlayProductionComparisonAndroidTest.

1. Process-wide bounded raster ownership.
2. Pin/lease in-flight rasters.
3. Release replaced pending work.
4. Bounded worker retirement and quarantine.
5. Reserve GPU page, staging and geometry allocation.
6. Bounded atlas dimensions.
7. Padded/extruded gutters.
8. Premultiplied blending.
9. Immutable asset revisions.
10. Ordered UV placement and draw commands.
11. Equal-size incremental reuse.
12. Individual texture fallback within budget.
13. Capability/failure cleanup.
14. Oversize rejection rather than unbounded allocation.
15. Upload, draw, fallback and ownership evidence with churn/parity fixtures.

## HUD-02 — 11/11 authored

Sources: OverlayInstancedSprites, OverlayGlSprites, OverlayVertexIndex; prior checkpoint ledgers.
Regression/proof: OverlaySpriteRendererAndroidTest, OverlayProductionComparisonAndroidTest.

1. Optional ES3 context.
2. ES2-compatible fallback.
3. Bounded vertex/instance buffers.
4. Unit quad.
5. Placement transforms and ordering.
6. UV mapping.
7. Premultiplied blending.
8. Clip bounds and shader precision.
9. GL state restoration.
10. Actual activation/fallback reporting.
11. Matched atlas control and clear pixel fixture.

## HUD-03 — 14/14 authored

Sources: HudMediaClock, OverlayHudScheduler, HudFrameReadiness, TrackMap, PitCircle, Laptop, HudTowerTextCapture, HudCombinedRawSurface, HudPanelSurface, OverlayRawMarkerView, HudPanelEligibility, TvTowerRow; 714e844, f5ca042, 9234dbf, b7b4356 and preceding checkpoint evidence.
Regression/proof: HudPanelParityAndroidTest, OverlaySpriteRendererAndroidTest, HudMapBackgroundBudgetTest and production comparison.

1. Authoritative media clock and source identity.
2. Epoch and stale-source rejection.
3. Actual sampled metadata stamps.
4. Bounded scheduler and visual revision wakeups.
5. Deduplication and stationary/visibility behavior.
6. Track static/event/moving layers and fractional primitive alpha.
7. Edge static/event/moving layers and fractional primitive alpha.
8. Pit group alpha and separate center labels.
9. Measured tower header/rows.
10. Independent raw first-frame readiness/fallback.
11. Combined bounded nonoverlap geometry, clip, epochs and whole-pair fallback.
12. HWUI actual frame-commit readiness, resize retirement, admission and quarantine.
13. Interaction handoff with stable semantic/focus/click nodes.
14. Clear independent/combined parity and touch/hold/DPAD/scroll/recreation test authoring.

Supported candidate boundaries: unsafe interactive/overlapping/oversized layouts, unrepresentable tower group alpha or unsupported platform surfaces use established Compose rather than partial raw output. This is capability fallback, not evidence of raw acceleration on those layouts.

## HUD-04 — 11/11 authored

Sources: HudSwappy, JNI implementation, build configuration, packaging gate; prior commits be136bbf and 04a483a5 and checkpoint 7.
Regression/proof: test_hud_swappy_packaging.py, OverlaySpriteRendererAndroidTest and minified runtime fixture.

1. Pinned optional dependency.
2. Static Prefab target and headers.
3. ABI/package/native symbol verification.
4. Attribution and upstream license gate.
5. Single clear EGL owner.
6. Missing library/unsupported input fallback.
7. Init/window ownership.
8. Current EGL context, drawable and owner-thread checks.
9. Failed swap handling without duplicate submission.
10. Retirement/quarantine.
11. Actual clear window runtime/lifecycle fixture and control comparison.

No claim that the external artifact has linked or that the runtime path has executed.

## HUD-05 — 10/10 authored

Sources: HudDamageHistory, OverlayGlSprites and NativeHotPath; preceding checkpoint evidence.
Regression/proof: HudDamageHistoryTest, OverlaySpriteRendererAndroidTest, production comparison.

1. Current EGL extension/procedure capability check.
2. Bounded age history.
3. Old/new transformed clipped bounds.
4. Removal and reorder handling.
5. Overlap redraw in painter order.
6. Full transparent clear/fallback.
7. History advances only on successful swap.
8. Resize/context-loss invalidation.
9. Clear window pixel parity fixture.
10. Actual damage activation and matched control metrics.

## HUD-06 — 16/16 authored

Sources: BakedViewerRevisions, BakedFeedback, BakedOwnedSpriteCanvas, ViewerLayers, BakedCastOverlay, BakedCastGpuCapture, TvTowerRow and tower region cache, real caption and tile painters; 2d5af7b through 7cb1d78.
Regression/proof: BakedViewerRevisionsTest, BakedSupplementalRevisionsTest, BakedCastCaptureAndroidTest, TowerRegionVisualKeysTest.

1. Fine-grained tower visual field revisions.
2. Header/row layout and clip identity.
3. Bounded visible region cache.
4. Ordered root/descendant ownership vector.
5. Tile geometry, source, visibility and painter order.
6. Real Track/Edge/Pit layers, flag and controls.
7. Actual tower text and interaction.
8. Real caption painting and unsupported cue handling.
9. Actual onboard badge and text ownership.
10. Hold/problem/stats/inspector ownership.
11. Chrome, focus, target and animated branch handling.
12. Wake and reseal on actual descendant draw change.
13. Complete-frame admission and independent fresh video latch.
14. Actual ViewerLayers reuse versus forced-fresh oracle.
15. Actual same-clock change, unsupported-content recovery and tile-order fixtures.
16. Interrupted recording, detach/recreate, submit/latch/reuse/failure evidence.

Private baked experiment uses explicitly drawn Material-style feedback, not a claim of pixel-identical platform ripple. The ordinary UI retains its original feedback. Live buffering, transitions and unsupported/unknown content use fresh submission instead of certifying an unchanged picture. Runtime visual equivalence and reuse rates remain acceptance questions. Debug-only feed fixture has no media item, license, network request or decoder; synthetic clear capture only.

## HUD-07 — 12/12 authored

Sources: HudHintSession, HudPresentationProbe, scene/HudVideoFlow, OverlayProductionComparisonAndroidTest, analyze_hud_candidates.py, hud_deep_proof.py, ProcessMemoryDiagnostic; 5bf3830, b7b4356, 453fa22 and previous checkpoint evidence.
Regression/proof: HudHintSessionTest, HudPresentationProbeTest, HudVideoFlowTest, Python proof tests and production comparison.

1. Optional ADPF owner-thread session.
2. Work timing excluding swap wait.
3. Unsupported/retirement lifecycle.
4. Bounded GPU fence observation distinct from display presentation.
5. Optional actual clear EGL compositor timestamp attribution and explicit unknowns.
6. Actual source stamp correlation.
7. 25/50 source cadence and playback phase metadata.
8. Actual refresh and clear GL outcome classification.
9. Strict fixture/source/matched activation and flow gates.
10. Counterbalanced repeat and sustained thermal/energy proof authoring.
11. Endurance and mixed-seek proof authoring for phone/low-RAM TV profiles.
12. Whole-process PSS, Java/native/Rust, Media3, graphics/HUD owner evidence and sampled-peak identity validation.

PSS categories and logical owner bytes must not be summed as independent totals. Sampled peak is not an absolute continuous peak. External codec/driver memory or physical scanout unavailable from the measured interface remains NOT_MEASURED, never an invented zero.

## Validation hold

All nine consolidated source commits and this ledger use [skip ci]. No compilation, unit/instrumentation test execution, benchmark, emulator or Actions dispatch was performed. Authored checklist completion is not a build-green certification. No verified speedup, RAM reduction, visual parity or physical TV/phone result exists for this source snapshot. Candidate defaults remain unchanged; unsafe layouts retain original rendering. Next acceptance phase must use exact-source build, minified/native checks, clear pixel and actual interaction fixtures, sealed matched trials and real-device evidence. No work on unrelated B972/R4 requirements was authorized in this batch.
