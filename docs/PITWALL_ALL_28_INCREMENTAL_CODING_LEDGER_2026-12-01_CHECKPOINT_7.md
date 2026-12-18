# HUD-focused coding checkpoint 7

Parent ledger: [checkpoint 6](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_6.md).
Source HEAD at review: `5c081950856bb77ca146597cd15449bff2a60eb0`. Coding-only hold remains in force. All changes are uncompiled and unexecuted.

## Source evidence

| Source commit | Implementation |
|---|---|
| 8e0d98abe01060a2bba0188ec1131ad331e667de | Panel/source readiness, incomplete-frame rejection, stable sprite identity and captured text lifecycle. |
| cd4f8b8f19778990d01a9957826e773d4b26b109 | Native EGL clear-window presentation timestamps and bounded per-frame query ledger; unsupported, invalid, pending and expired statuses. |
| 06ed328e097e1de75a7cfb9f314e12d92a1cd741 | Tower and Pit actual sampled media stamp corrections. |
| 46d28a87a42c13c80e8b1eaecfec27d190ea5544 | Track/Edge ending flag full raw candidate, bounded animated layer budgets, GL state restoration, native pacing ownership and finite matched proof metadata. |
| f2a1a4e9d613221b4c78680caf9118d05d8bb4ff | Actual baked subtitle, badge, text, panel, target glow and row interaction ownership; supplemental revision registry and negative coverage. |
| be136bbf52e244176d748aae5d670a1512d453d3 | Pinned Swappy AAR Prefab/ABI verification and upstream license/third-party notice extraction and package digest gates. |
| 04a483a5bc07982b5fe9880e5295c1a467582a40 | Clear-window actual Swappy JNI lifecycle and negative/recreation instrumentation, minified proof integration. |
| 399983e109a0b922516dd2f6500cfa52bb9f4024 | Keep original raw HUD painter visible until first-frame handoff; combined readiness and text suppression. |
| 8387192277622ed19791d263aaeb1ff014c2a788 | Preserve fractional Track/Edge and grouped Pit alpha inside actual baked capture; attach-and-swap presentation fence; avoid double package release. |
| 5c081950856bb77ca146597cd15449bff2a60eb0 | Actual ViewerLayers offline synthetic timing fixture, GPU reuse vs fresh capture and same-clock opacity/seek checks; minified keep annotation correction. |

## Provisional coding estimate (not validation)

| Requirement | Prior | Current | Reason |
|---|---:|---:|---|
| HUD-01 | 15/15 | 15/15 | Existing checklist retained; geometry reservation reporting improved. |
| HUD-02 | 11/11 | 11/11 | Existing checklist retained; GL attribute restoration hardened. |
| HUD-03 | 13/14 | 13/14 | Animated ending flag and first-frame handoff implemented; complete raw/HWUI independent/combined alpha and interaction/fallback parity coverage not closed. |
| HUD-04 | 9/11 | 11/11 | Both pinned artifact/license gate and real JNI negative lifecycle test code authored. Actual artifact resolution, compilation, ABI/license verification and runtime acceptance deferred. |
| HUD-05 | 10/10 | 10/10 | Existing checklist retained. |
| HUD-06 | 14/16 | 14/16 | Actual map/row/caption/badge ownership and production GPU fixture substantially expanded. No full credit while interactive chrome, remaining map/Pit controls, independent animation branches and complete per-category positive/negative fixture coverage are open. |
| HUD-07 | 10/12 | 11/12 | Actual EGL presentation attribution path authored. Sustained proof parser improved; complete evidence semantics for repeat/starvation, physical display attribution and sustained proof gate audit remain open. |

| Workstream | Provisional coding | Remaining |
|---|---:|---:|
| HUD | 85/89 (95.5%) | 4/89 |
| B972 | 90/121 (74.4%) | 31/121 |
| R4 | 43/65 (66.2%) | 22/65 |

B972 and R4 carried forward without awarding new cross-workstream completion credits.

## Remaining coding

- HUD-03: exact candidate/fallback coverage for fractional opacity and ending flags across all independently hosted and combined raw/HWUI paths, with full scroll/touch/hold/DPAD and resize/recreation parity fixture. Unsupported fractional raw preserves the existing Compose painter, rather than claiming a flattened bitmap is equivalent.
- HUD-06: independently rendered map and Pit controls, remaining tile chrome/ripples/animated indications, full viewer variant ownership and recovery after interaction; expand actual ViewerLayers positive/negative GPU fixture beyond map opacity and seek to all required visual categories. Keep uncertified branches fail-closed to fresh submission.
- HUD-07: finish the complete supported/unsupported presentation, repeat/starvation classification and sustained proof acceptance audit; do not equate EGL timestamps, GPU completion, or emulator throughput with verified physical scanout.

No build, test execution, benchmark, APK, or workflow dispatch. No performance gain or runtime compatibility claim. New experiment defaults remain off. This is not HUD 100% coding sign-off.
