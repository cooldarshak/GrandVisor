# All 28 requirements: consolidated coding checkpoint 5

Prior checkpoint: [checkpoint 4](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_4.md). Start commit 55de848cf1af55230e79f811a3681173833e344b.

This batch follows the coding-first direction; no compilation, tests, benchmark or build dispatch. These are provisional coding estimates carried forward from the prior ledger, not a newly certified requirement audit or acceptance percentages. Workstream counts share some implementation deliverables.

## Source changes

- 26ca0ca2854c4a6f8e74343cf5737d3d550fc0f2: shared raster admission and eviction, explicit pending/in-flight leases, GPU reservation including retiring owners. HUD-01 +2, R4-06 +1.
- 13079889320567db60fd04290c14ce3c9d313640: atomic live subscription snapshot, rollback journal, subscriber invalidation/retirement, recording peak diagnostics. B972-02 +2.
- 113d53a64357a59be07cbdb5988848f75a36adb1: streamed preview generation, verified empty topics, map-cache identity check. B972-04 +1, B972-06 +2.
- db292130375c48d2d8fa8bdb88b5a7dfdf0ebcca: negotiated CAF candidate Track/Edge/Pit, bounded independent canvases, content geometry identity, coverage resync and draw acknowledgements. B972-03 +1, B972-09 +2. No claim of exact visual or interaction parity, candidate disabled by default.
- 5e2f75e93fbdad793f9df4d23a505cd8bd4d0231: bounded HUD worker admission, checked EGL retirement and target quarantine, hosted SurfacePackage retention on retirement failure. B972-11 +1, R4-05 +1. This ledger commit also handles raw worker admission failure with the existing fallback.

## Provisional coding ledger

| Requirement | Prior | Added | Updated | Coding complete | Remaining / unverified |
|---|---:|---:|---:|---:|---|
| HUD-01 | 13/15 | +2 | 15/15 | 100.0% | Shared CPU raster leases, pending/in-flight discard, bounded GPU and worker admission, retained failed retirement; physical driver allocation and stress unverified. |
| HUD-02 | 10/11 | +0 | 10/11 | 90.9% | ES3 clipped tower rows implemented; full capability/failure and actual instancing parity still open. |
| HUD-03 | 9/14 | +0 | 9/14 | 64.3% | Shared-clock and full panel lifecycle/geometry/interaction, raw alpha/flags and all map modes. |
| HUD-04 | 8/11 | +0 | 8/11 | 72.7% | Thread/context/display/drawable identity, native close acknowledgement and quarantine implemented; linkage/license/runtime proof and remaining failure paths open. |
| HUD-05 | 9/10 | +0 | 9/10 | 90.0% | Panel clip changes now contribute to damage bounds; actual buffer age/partial update failure/recreation and visual trails remain open. |
| HUD-06 | 13/16 | +0 | 13/16 | 81.3% | Actual ViewerLayers complete transitive revision ownership, all tower fields and region/interaction coverage; clip/cache improvement is not production baked reuse. |
| HUD-07 | 9/12 | +0 | 9/12 | 75.0% | Actual ADPF, cadence/presentation/fences, sustained owner measurement and full negative coverage. |
| B972-01 | 4/10 | +0 | 4/10 | 40.0% | All map modes, shared clock, complete pure/mixed renderer and protected coexistence parity. |
| B972-02 | 7/10 | +2 | 9/10 | 90.0% | Crash-safe opening snapshot transaction and overload/subscriber retirement integration; generation, reentrant listener, disk fault and bounded ANR proof remain. |
| B972-03 | 6/8 | +1 | 7/8 | 87.5% | Receiver coverage-based resync and epoch handling; transport, jitter/loss/reconnect and exact motion coverage remain. |
| B972-04 | 7/10 | +1 | 8/10 | 80.0% | Map checkpoint driver identity verified before adoption; full cache parity/corruption/memory proof remains. |
| B972-05 | 8/10 | +0 | 8/10 | 80.0% | ES3 clipped rows implemented; all fields, dirty regions, ownership, scroll and accessibility parity remain. |
| B972-06 | 5/8 | +2 | 7/8 | 87.5% | Verified empty source versus failure, streamed preview seek generation and stale publication guard; remaining full history/seek race coverage. |
| B972-07 | 9/11 | +0 | 9/11 | 81.8% | Proactive expiry while encoder idle coded; repeated READY, authorization-stop and whole-session proof remain. |
| B972-08 | 5/9 | +0 | 5/9 | 55.6% | Generation-qualified notification STOP coded; adopted receiver load, remote-only lifecycle/reconnect completeness remain. |
| B972-09 | 6/10 | +2 | 8/10 | 80.0% | All three map modes and bounded independent browser canvases; draw ACK panel checks; exact native rendering/interaction parity and transport remain; candidate default off, not deployed. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 5/9 | +1 | 6/9 | 66.7% | HUD EGL worker/target quarantine on failed retirement; actual video decoder and fence lifecycle remain. |
| B972-12 | 4/8 | +0 | 4/8 | 50.0% | Actual complete ViewerLayers transitive revision and capture reuse with nested mutations, caption and layout tests. |
| B972-13 | 9/10 | +0 | 9/10 | 90.0% | Custom clear relay media readers now use shared origin recovery; socket lifetime deadline added; redirect/replacement and cancellation audits remain. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 6/9 | +0 | 6/9 | 66.7% | Clipped ES3 row path coded; all production pure/mixed/combined panel modes and interactions remain. |
| R4-03 | 6/7 | +0 | 6/7 | 85.7% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 4/9 | +0 | 4/9 | 44.4% | Actual display present/fence and intentional repeats vs starvation; report cannot substitute for actual measurement. |
| R4-05 | 5/8 | +1 | 6/8 | 75.0% | HUD SurfacePackage/TextureView worker failure quarantine retains admission; video clear/protected ownership and display fence remain. |
| R4-06 | 5/8 | +1 | 6/8 | 75.0% | Process-wide raster leases, logical GPU/worker admission and memory diagnostics; full simultaneous native/Java/codec/driver/storage evidence remains. |
| R4-07 | 4/8 | +0 | 4/8 | 50.0% | Both native libraries check actual ELF class, machine, byte order/type; minified runtime, R8/reflection, upgrade and gate still open. |
| R4-08 | 6/9 | +0 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Prior | Updated | Pending |
|---|---:|---:|---:|
| HUD | 71/89 (79.8%) | 73/89 (82.0%) | 16/89 |
| B972 | 78/121 (64.5%) | 87/121 (71.9%) | 34/121 |
| R4 | 38/65 (58.5%) | 40/65 (61.5%) | 25/65 |

## Hold

Still incomplete from coding perspective. ViewerLayers full transitive revision ownership, native/raw map/tower parity and interaction, archive startup ownership, real video lifecycle and API31/minified compatibility remain open. No new default, deployment, release, or CI change. All source changes remain uncompiled and untested. No verified performance gain. Preserve existing legitimate entitlement, Widevine, captions/audio and supported routes. No background work is running.
