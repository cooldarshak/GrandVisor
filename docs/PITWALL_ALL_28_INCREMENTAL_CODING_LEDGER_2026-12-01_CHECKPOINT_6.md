# All 28 requirements: HUD-focused coding checkpoint 6

Prior checkpoint: [checkpoint 5](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_5.md). Start commit f1cb19776b4516fc67239d27e520128698b4c514.

User requested focus on HUD coding before tests or builds. Provisional incremental estimates use the prior ledger denominators, not a newly certified checklist audit. Cross-workstream credits reflect shared code only. No runtime or performance claims.

## Source changes

- 0780198593e286ffa75fa7e0236603ffb5e2537f: rotated sprite panel-space clipping in GLES2/ES3 and combined HUD. HUD-02 +1; HUD-05 credit includes later reset and fixture changes.
- be94b73d8aa9df013a408a9052b4d8a585efbc57: authoritative HUD epoch, coherent media/metadata and stale sample guards; HUD-03 +1.
- f258049c8c227bc9414f220de0c30fbcdee64bd7 and 068250e4cda15b562042ca0f033ec8d9d8d249f2: bounded complete raw Edge/Pit paths using original static and dynamic painters and actual measured Pit center text; combined HUD role lifecycle and HWUI admission/retirement. HUD-03 +3, B972-01 +2 across this and clock batch, R4-02 +1, R4-05 +1.
- 0d987f895a0defd04fe4081a70555f5e965745ed and c8ca97292f45814a13f26d1bcee5b56d33ee321e: actual ViewerLayers opt-in capture-owned descendant revision registry, ordered direct sprite canvases, root seal and submitted revision recheck. Unknown visual subtrees prohibit reuse. HUD-06 +1, B972-12 +1, not complete ownership.
- 3aca32b8aecd87be2af8ad00816c91d18961f466: GLES3 nonblocking GPU fence evidence and proof counters (NOT physical display presentation); precision guard and rotated clip fixtures, damage failure resets, Swappy invalid surface guard, exact debug/minified package comparison and corrected ELF fixture. HUD-04 +1, HUD-05 +1, HUD-07 +1, R4-04 +1.

## Provisional coding ledger

| Requirement | Prior | Added | Updated | Coding complete | Remaining / unverified |
|---|---:|---:|---:|---:|---|
| HUD-01 | 15/15 | +0 | 15/15 | 100.0% | Shared CPU raster leases, pending/in-flight discard, bounded GPU and worker admission, retained failed retirement; physical driver allocation and stress unverified. |
| HUD-02 | 10/11 | +1 | 11/11 | 100.0% | Rotated clips in GLES2 and ES3, precision capability guard and parity fixtures authored; runtime unverified. |
| HUD-03 | 9/14 | +4 | 13/14 | 92.9% | Shared authoritative clock/epoch, bounded full raw Edge/Pit with original painters, combined panel role/clip and HWUI retirement coded; full alpha/animated flags and interaction parity remain open. |
| HUD-04 | 8/11 | +1 | 9/11 | 81.8% | Proof JNI owner guards, invalid-surface rejection, ABI fixture and exact debug/minified library identity gate; license packaging and actual JNI/runtime negative proof still open. |
| HUD-05 | 9/10 | +1 | 10/10 | 100.0% | Rotated panel clip damage, swap failure resets and clear-window regression fixtures authored; execution deferred. |
| HUD-06 | 13/16 | +1 | 14/16 | 87.5% | Actual ViewerLayers opt-in revision registry and capture-owned ordered map/tower sprite commands wired; independently drawn captions, tower controls, Pit controls, tile chrome and animations deliberately prevent reuse. Complete transitive ownership and production positive/negative fixture remain open. |
| HUD-07 | 9/12 | +1 | 10/12 | 83.3% | Nonblocking bounded ES3 HUD GPU completion fence probe wired to proof records; physical presentation timestamps, supported display evidence and sustained measurement remain open. |
| B972-01 | 4/10 | +2 | 6/10 | 60.0% | Shared epoch sampling and bounded full raw Edge/Pit added; complete pure/mixed interaction, alpha/flags and protected coexistence remain. |
| B972-02 | 9/10 | +0 | 9/10 | 90.0% | Crash-safe opening snapshot transaction and overload/subscriber retirement integration; generation, reentrant listener, disk fault and bounded ANR proof remain. |
| B972-03 | 7/8 | +0 | 7/8 | 87.5% | Receiver coverage-based resync and epoch handling; transport, jitter/loss/reconnect and exact motion coverage remain. |
| B972-04 | 8/10 | +0 | 8/10 | 80.0% | Map checkpoint driver identity verified before adoption; full cache parity/corruption/memory proof remains. |
| B972-05 | 8/10 | +0 | 8/10 | 80.0% | ES3 clipped rows implemented; all fields, dirty regions, ownership, scroll and accessibility parity remain. |
| B972-06 | 7/8 | +0 | 7/8 | 87.5% | Verified empty source versus failure, streamed preview seek generation and stale publication guard; remaining full history/seek race coverage. |
| B972-07 | 9/11 | +0 | 9/11 | 81.8% | Proactive expiry while encoder idle coded; repeated READY, authorization-stop and whole-session proof remain. |
| B972-08 | 5/9 | +0 | 5/9 | 55.6% | Generation-qualified notification STOP coded; adopted receiver load, remote-only lifecycle/reconnect completeness remain. |
| B972-09 | 8/10 | +0 | 8/10 | 80.0% | All three map modes and bounded independent browser canvases; draw ACK panel checks; exact native rendering/interaction parity and transport remain; candidate default off, not deployed. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 6/9 | +0 | 6/9 | 66.7% | HUD EGL worker/target quarantine on failed retirement; actual video decoder and fence lifecycle remain. |
| B972-12 | 4/8 | +1 | 5/8 | 62.5% | Actual default-off ViewerLayers ownership registry; unknown visual branches prohibit reuse. Complete ownership and actual viewer fixture remain open. |
| B972-13 | 9/10 | +0 | 9/10 | 90.0% | Custom clear relay media readers now use shared origin recovery; socket lifetime deadline added; redirect/replacement and cancellation audits remain. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 6/9 | +1 | 7/9 | 77.8% | Rotated clip and bounded complete raw Edge/Pit implemented; full pure/mixed/combined interaction and alpha parity remains. |
| R4-03 | 6/7 | +0 | 6/7 | 85.7% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 4/9 | +1 | 5/9 | 55.6% | ES3 GPU completion probe with zero wait and explicit unsupported evidence; physical presentation and repeat/starvation attribution remain. |
| R4-05 | 6/8 | +1 | 7/8 | 87.5% | HWUI SurfacePackage admission/retirement quarantine and combined panel lifecycle coded; video ownership and display fences remain. |
| R4-06 | 6/8 | +0 | 6/8 | 75.0% | Process-wide raster leases, logical GPU/worker admission and memory diagnostics; full simultaneous native/Java/codec/driver/storage evidence remains. |
| R4-07 | 4/8 | +0 | 4/8 | 50.0% | Both native libraries check actual ELF class, machine, byte order/type; minified runtime, R8/reflection, upgrade and gate still open. |
| R4-08 | 6/9 | +0 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Prior | Updated | Pending |
|---|---:|---:|---:|
| HUD | 73/89 (82.0%) | 82/89 (92.1%) | 7/89 |
| B972 | 87/121 (71.9%) | 90/121 (74.4%) | 31/121 |
| R4 | 40/65 (61.5%) | 43/65 (66.2%) | 22/65 |

## Hold

HUD coding still incomplete. Complete alpha/animated flags and interaction coverage, Swappy license/runtime negative paths, full transitive revision ownership including captions/tower and controls, actual physical presentation timestamps and remaining proof coverage are not complete. New capture candidate defaults off; unknown independently drawn content uses existing submission rather than reuse. All changed code remains uncompiled/unexecuted. No testing, benchmarks, build dispatch or default promotion. No measured performance gain. Preserve entitlement, DRM, captions/audio and supported routes. No background work is running.
