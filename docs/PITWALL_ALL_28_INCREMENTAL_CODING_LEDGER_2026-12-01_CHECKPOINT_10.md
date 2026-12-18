# Checkpoint 10: B972 consolidated continuation (2026-12-01)

Branch: `feature/architecture-g-rust-stitching`. Source before this ledger/fixture adjustment: `00e77d0eb4b6ec68fd09b8b271d105e55d6df3e0`. Previous ledger: [Checkpoint 9](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_9.md).

Coding and proof authoring only. No compilation, test execution, emulator/device execution, benchmarking, CI dispatch, release or deployment. Provisional source checklist credits, not validation. HUD and R4 counts are carried forward.

| Workstream | Previous | Provisional current |
|---|---:|---:|
| HUD | 89/89 | 89/89 (100%) |
| B972 | 114/121 | 118/121 (97.5%) |
| R4 | 43/65 | 43/65 (66.2%) |

| Requirement | Current | Source evidence / remaining limitation |
|---|---:|---|
| B972-01 | 10/10 | Carried forward. |
| B972-02 | 10/10 | Carried forward. |
| B972-03 | 8/8 | CAF and local clock replay fencing, actual loopback FCast request/reply fixture, deterministic framed jitter and missing/duplicate-aware coverage and p95 oracle; real device transport still unmeasured. |
| B972-04 | 10/10 | Carried forward. |
| B972-05 | 10/10 | Carried forward. |
| B972-06 | 8/8 | Carried forward. |
| B972-07 | 11/11 | Carried forward. |
| B972-08 | 8/9 | Archive/native/baked retirement tracked until relay, reader, executor, capture and graphics release verification; explicit failure blocks replacement. Real socket revocation/retirement tests authored. Remaining: complete actual app-level screen-off, trusted reconnect, stop cross-route integration fixture and failure-injection coverage. |
| B972-09 | 10/10 | Real browser Canvas2D split-panel versus full raster parity, mode/opacity/movement and malformed/oversized/replayed/seek/load transport oracle; exact CAF adoption before first draw, stale HUD withdrawal. Browser/CAF physical receiver and cross-platform pixel parity are not demonstrated; real browser context loss execution remains validation work. |
| B972-10 | 7/8 | Real finite HLS fixture parsed into archive session, actual prepared lease and Media3 DASH first-frame matched measurements, supersession before host install. Remaining: full visible playing fallback handoff and cancellation/fallback integration proof with actual old decoder release; retained versus nonretained first-frame fixture is not full cold/warm fallback equivalence. |
| B972-11 | 8/9 | Repeated actual decoder SurfaceView replacement/seek/layout stress, stale callbacks, idempotent release, process graphics owner/failure evidence. Remaining: fault injection through actual decoder/EGL owner release path rather than helper-only failure tests. |
| B972-12 | 8/8 | Authored actual clear GPU capture -> AVC encoder -> production TS mux -> MediaExtractor timestamp fixture with platform AAC. Counts actual encoded frames, freshness, no overlap, monotonic PTS and A/V p95. 24 fresh fps target is later measured acceptance; no physical receiver presentation claim or real F1 audio equivalence. |
| B972-13 | 10/10 | Real Media3 DefaultHttpDataSource two-origin redirect/replacement fixture proves original logical origin admission remains owned through response and close. Opaque redirected hop is not independently gated. No network stack or DRM request replacement. |
| Total | 118/121 | Three coding/proof checkpoints remain. Do not claim completion or build acceptance. |

## Commits in this continuation

- `b04e48c`, `3be4146`, `702cc84`: CAF replay fence, adverse clock samples and chunk epoch isolation.
- `d36fc19`, `5cc82e7`: actual load adoption and stale HUD visibility.
- `e14d921`: local receiver clock fence and wire fixture; measured saturation accounting.
- `909af5b`, `2f982de`: actual cross-route retirement, loopback readers and Media3 redirect proof; framed clock coverage.
- `5a5e8ed`: graphics failure-aware retirement and actual surface replacement stress.
- `4e84dec`: Chromium browser raster/transport proof authoring.
- `1c9b02d`: actual finite archive first-frame and supersession proof.
- `00e77d0`: standalone real clear GPU/AVC/AAC transport proof (replaced failed attempt to enlarge existing capture test).

All commits use skip-CI markers. New proofs are uncompiled and unexecuted. No performance improvement, protected-route equivalence, receiver rollout or default renderer change is claimed. Failed retirement deliberately blocks replacement rather than admitting overlapping media owners. The final ledger adjustment enables immutable simple overlay reuse only in the offline encoder fixture.

Remaining coding scope: B972-08, B972-10 and B972-11 final end-to-end fault/fallback/lifecycle coverage. Do not start R4 or run validation without user approval.
