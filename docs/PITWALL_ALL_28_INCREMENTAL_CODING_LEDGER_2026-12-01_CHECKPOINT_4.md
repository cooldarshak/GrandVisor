# All 28 requirements: consolidated coding checkpoint 4

Prior checkpoint: [checkpoint 3](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_3.md). Baseline branch commit c866dda150df472ed5809402376bf7be5653e323.

User directed coding first in bulk; defer tests/build until full coding completion. This is an incomplete coding batch, NOT 100% completion, not a tested release. Prior denominators are carried forward from the provisional workstream ledger, not a frozen independently certified atomic checklist. No credit for test execution, test authorship alone, or measured performance. Shared deliverables overlap between categories.

## Implemented source batches

- b2ac62fb8cc38b69eedbe57ade4ebc515142d13c: replay checkpoint staging writer admission, atomic pre-publication quotas, candidate limits, cancellation and driver identity; clipped ES3 instance geometry/UVs on actual overlay path. HUD-02 +1, B972-04 +2 (one staging/quota deliverable, one source identity/cancellation deliverable), B972-05 +1, R4-02 +1, R4-06 +1. Current ledger commit also acquires preview writer permit before constructing sliced histories.
- 2673d88de85b925ba9459014c3d1fdd95f3cc6cb: explicit preview seek/offset generation across enqueue, decoding, main publication and saved write result; retire stale preview backing after both authoritative topics indexed. B972-06 +2.
- 5ae236ee86f6eae77a81b7f74de250609b6ac022: negotiated clear archive-only CAF timing candidate. Android session nonce/version capability, bounded ordered sender batch, browser bounded geometry/table/frame validation and chunk assembly, receiver clock interpolation and actual Canvas draw ACK before handoff. B972-09 +4 for these distinct implemented protocol/transport/draw deliverables; B972-03 +1 for media-clock sampling. Candidate default OFF; no claim of complete native visual/interaction parity or deployed receiver availability.
- 52fd5d1e25adc72e986d7768a0f49f29f67a8f92: clip-aware HUD damage history and EGL retirement steps/graphics ownership; native Swappy thread/context/display/drawable binding and verified close/quarantine; Cast epoch envelope, resync limit and inactive canvas allocation avoidance; proactive expired HLS lease reclamation on IO; absolute archive relay socket lifetime and shared origin gate on custom media factories. HUD-04 +1, HUD-05 +1, R4-05 +1, B972-07 +1, B972-13 +1.
- c6ea4f29638d917047e22d9bd96aae39614b1adb: generation-qualified foreground notification STOP and stale-owner rejection; actual ELF ABI/class/type checks for both native libraries. B972-08 +1, R4-07 +1. Existing package fixture updated only to match new validation; no tests executed.

## Provisional coding ledger

| Requirement | Prior | Added | Updated | Coding complete | Remaining / unverified |
|---|---:|---:|---:|---:|---|
| HUD-01 | 13/15 | +0 | 13/15 | 86.7% | Whole-process simultaneous CPU frame/pending/raster/staging/driver retirement bounds, real GLES window stress and fallback proof; current per-worker logical accounting is not physical GPU memory. |
| HUD-02 | 9/11 | +1 | 10/11 | 90.9% | ES3 clipped tower rows implemented; full capability/failure and actual instancing parity still open. |
| HUD-03 | 9/14 | +0 | 9/14 | 64.3% | Shared-clock and full panel lifecycle/geometry/interaction, raw alpha/flags and all map modes. |
| HUD-04 | 7/11 | +1 | 8/11 | 72.7% | Thread/context/display/drawable identity, native close acknowledgement and quarantine implemented; linkage/license/runtime proof and remaining failure paths open. |
| HUD-05 | 8/10 | +1 | 9/10 | 90.0% | Panel clip changes now contribute to damage bounds; actual buffer age/partial update failure/recreation and visual trails remain open. |
| HUD-06 | 13/16 | +0 | 13/16 | 81.3% | Actual ViewerLayers complete transitive revision ownership, all tower fields and region/interaction coverage; clip/cache improvement is not production baked reuse. |
| HUD-07 | 9/12 | +0 | 9/12 | 75.0% | Actual ADPF, cadence/presentation/fences, sustained owner measurement and full negative coverage. |
| B972-01 | 4/10 | +0 | 4/10 | 40.0% | All map modes, shared clock, complete pure/mixed renderer and protected coexistence parity. |
| B972-02 | 7/10 | +0 | 7/10 | 70.0% | Actual socket/disk/subscriber integration and delayed/reentrant listener, generation/replacement races, bounded ANR evidence; isolated queue tests are not the complete owner oracle. |
| B972-03 | 5/8 | +1 | 6/8 | 75.0% | CAF candidate receiver media clock interpolation, epoch envelope, bounded sends and seek resync coded; real transport, loss, reconnect and motion coverage remain. |
| B972-04 | 5/10 | +2 | 7/10 | 70.0% | Serialized family staging before slicing, pre-publication quotas, atomic replacement, source/driver identity and cancellation checks coded; all global memory/driver and corrupt cache integration not complete. |
| B972-05 | 7/10 | +1 | 8/10 | 80.0% | ES3 clipped rows implemented; all fields, dirty regions, ownership, scroll and accessibility parity remain. |
| B972-06 | 3/8 | +2 | 5/8 | 62.5% | Explicit seek/offset preview generation at enqueue/decode/publication and saved backing retirement coded; authoritative empty source and all history phases remain open. |
| B972-07 | 8/11 | +1 | 9/11 | 81.8% | Proactive expiry while encoder idle coded; repeated READY, authorization-stop and whole-session proof remain. |
| B972-08 | 4/9 | +1 | 5/9 | 55.6% | Generation-qualified notification STOP coded; adopted receiver load, remote-only lifecycle/reconnect completeness remain. |
| B972-09 | 2/10 | +4 | 6/10 | 60.0% | Default-off negotiated clear archive sender and CAF receiver candidate with bounded messages, Track/tower drawing and draw ACK; Edge/Pit, exact native fields/flags/geometry/interaction, negative paths and deployment remain. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 5/9 | +0 | 5/9 | 55.6% | Surface owner/epoch, presentation/fence quarantine, recreate/seek/final-picture tests. |
| B972-12 | 4/8 | +0 | 4/8 | 50.0% | Actual complete ViewerLayers transitive revision and capture reuse with nested mutations, caption and layout tests. |
| B972-13 | 8/10 | +1 | 9/10 | 90.0% | Custom clear relay media readers now use shared origin recovery; socket lifetime deadline added; redirect/replacement and cancellation audits remain. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 5/9 | +1 | 6/9 | 66.7% | Clipped ES3 row path coded; all production pure/mixed/combined panel modes and interactions remain. |
| R4-03 | 6/7 | +0 | 6/7 | 85.7% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 4/9 | +0 | 4/9 | 44.4% | Actual display present/fence and intentional repeats vs starvation; report cannot substitute for actual measurement. |
| R4-05 | 4/8 | +1 | 5/8 | 62.5% | HUD EGL owners registered and independent checked cleanup coded; full clear/protected decoder surface generation and quarantine remain. |
| R4-06 | 4/8 | +1 | 5/8 | 62.5% | Replay family staging serialized before slicing; full simultaneous Java/Rust/Media3/graphics/disk memory ownership still open. |
| R4-07 | 3/8 | +1 | 4/8 | 50.0% | Both native libraries check actual ELF class, machine, byte order/type; minified runtime, R8/reflection, upgrade and gate still open. |
| R4-08 | 6/9 | +0 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Prior | Updated | Pending |
|---|---:|---:|---:|
| HUD | 68/89 (76.4%) | 71/89 (79.8%) | 18/89 |
| B972 | 65/121 (53.7%) | 78/121 (64.5%) | 43/121 |
| R4 | 34/65 (52.3%) | 38/65 (58.5%) | 27/65 |

## Hold and limitations

No compilation, host tests, instrumentation, emulator/device testing, benchmarks or build dispatch in this coding batch, per explicit user direction. Existing CI configurations and build workload are unchanged; no verified performance gains. All new code is unverified until consolidated validation. Main gaps include complete ViewerLayers transitive revisions and production reuse, all map/tower modes and parity, authoritative empty history handling, actual archive startup/decoder ownership, complete API31/minified/runtime and simultaneous memory/presentation proof. Existing approved scope stays open. Do not promote the candidate renderer or CAF timing route by default. Preserve legitimate entitlement, Widevine, captions/audio and existing supported routes. No background implementation is running.
