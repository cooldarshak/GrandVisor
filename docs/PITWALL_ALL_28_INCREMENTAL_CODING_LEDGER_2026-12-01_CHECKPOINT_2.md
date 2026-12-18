# All 28 requirements: incremental coding checkpoint 2

Source HEAD: `91b733fc7731ecef5ac658e9092dc6715190f549`. Parent ledger: [previous incremental ledger](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01.md), branch checkpoint `79a0092e65623db6f33794f11e31323ee9fe25a1`.

The user has authorized all 28 requirements to 100% coding completion. This is **partial execution**, not 100%, not a signed-off build, and not a fresh exhaustive checklist audit. Preserve all approved work, existing defaults, Architecture G, Widevine, audio/captions, phone/TV parity, and the consolidated Android build hold.

## Implemented source changes

- `40ef3852ba47f20fadf3f997840857ef9799f3c5`: retired clear HLS URI expires on the serving clock even without another append; new acquisitions rejected at expiry, already admitted readers retain immutable bytes. Reclaim expired producer/relay ownership before new disk quota admission. HTTP and file-backed regression sources.
- `1e1343a92f1f0368ab3c5a3525aa697001b3fb4f` and `5016f2b668f966397a5d20da6b60660701dd88f7`: bounded private v2 disk namespace and OS ownership lock until final real lease, same-process ownership guard, next-producer scavenging of process-death orphans; refuse unexpected paths/symlinks; failed unlink never reclaims quota prematurely. No deletion of legacy unmarked directories.
- `193482c31d05df73ebba51245b529ac262b0ca99`: GPU atlas/legacy textures and native display-list cache retain only immutable asset IDs and metadata; pre-evict before allocation; failed GL allocation cleanup; native panel-space clipping; extend existing Android test with 22-label high-churn and native clip cases without changing the test inventory.
- `2297870d8ca3925bc2488aa1b3da6a2205d9d3d6`: actual worker logical texture and upload scratch high-water counters in existing renderer trial instrumentation and analysis, 4MiB per-worker limits. These are logical allocations, not measured driver physical bytes. Clean failed native recording.
- `91b733fc7731ecef5ac658e9092dc6715190f549`: zero stale GL texture-name slot before generation, publish single immutable raster per asset and recycle failed raster allocation, atomic fake clocks across HTTP test threads.

## Incremental provisional coding scores

Prior denominators and prior credited checks are carried forward, not independently re-certified. The earlier handover lacks a completely frozen named atomic checklist, so these are provisional incremental scores. No claim of overall unique-work percentage: shared workstreams overlap. Award only the following independent coding deliverables, with tests authored where specified. Keep unverified checks uncredited.

- HUD-01 +2: (1) GPU retained texture/atlas keys no longer retain CPU bitmaps/painter closures; one synchronized immutable raster and failure cleanup; (2) logical texture cap before allocation, bounded padded scratch and actual high-water counters plus 22-asset repeated replacement oracle. Source `OverlayGlSprites.kt`, `OverlaySpriteRenderer.kt`, `OverlayInstancedSprites.kt`, `OverlayAtlasLayout.kt` and existing `OverlaySpriteRendererAndroidTest.kt`, `OverlayProductionComparisonAndroidTest.kt`. Driver physical retirement and simultaneous process frame/raster bounds not credited.
- HUD-06 +1: native retained row rendering obeys panel-space clipping and avoids stale painter keys; existing clipped tower sprite oracle extended. Actual production transitive baked-revision provider remains unresolved.
- B972-05 +1: native retained/software placement clip parity with GLES, specifically no tower row bleeding into header. Same shared implementation/test as HUD-06.
- B972-07 +2: (1) expired retired URI independently rejected on acquisition and expired unpinned quota recovered before replacement, existing reader immutable; (2) bounded private directory crash orphan recovery protected by OS and process ownership through final lease. Source `cast/BakedCastHlsSession.kt`, `cast/RelayResourceStore.kt`, `cast/ComposedCmafRelay.kt`, `cast/BakedCastDiskStore.kt`, `cast/BakedCastDiskDirectory.kt` with HLS/disk/directory tests. No full real transport or READY acceptance credit.
- R4-06 +1: measured per-worker logical texture and upload scratch high-water evidence and gate, explicit unknown/actual driver PSS distinction; bounded clear disk orphan ownership. No claim whole-app ownership or physical peak complete.

| Requirement | Previous | Added | Updated | Coding complete | Remaining / unverified |
|---|---:|---:|---:|---:|---|
| HUD-01 | 11/15 | +2 | 13/15 | 86.7% | Whole-process simultaneous CPU frame/pending/raster/staging/driver retirement bounds, real GLES window stress and fallback proof; current per-worker logical accounting is not physical GPU memory. |
| HUD-02 | 9/11 | +0 | 9/11 | 81.8% | Capability/error fallback, ownership and complete actual instancing parity proof. |
| HUD-03 | 8/14 | +0 | 8/14 | 57.1% | Shared-clock and full panel lifecycle/geometry/interaction, raw alpha/flags and all map modes. |
| HUD-04 | 7/11 | +0 | 7/11 | 63.6% | Swappy linkage/ABI/license, native runtime and actual owner failure/swap tests. |
| HUD-05 | 8/10 | +0 | 8/10 | 80.0% | Actual EGL window partial update, clip/failure/recreation and visual-trail proof remain. |
| HUD-06 | 12/16 | +1 | 13/16 | 81.3% | Actual ViewerLayers complete transitive revision ownership, all tower fields and region/interaction coverage; clip/cache improvement is not production baked reuse. |
| HUD-07 | 8/12 | +0 | 8/12 | 66.7% | Actual ADPF, cadence/presentation/fences, sustained owner measurement and full negative coverage. |
| B972-01 | 4/10 | +0 | 4/10 | 40.0% | All map modes, shared clock, complete pure/mixed renderer and protected coexistence parity. |
| B972-02 | 7/10 | +0 | 7/10 | 70.0% | Actual socket/disk/subscriber integration and delayed/reentrant listener, generation/replacement races, bounded ANR evidence; isolated queue tests are not the complete owner oracle. |
| B972-03 | 4/8 | +0 | 4/8 | 50.0% | Real Cast sender/receiver transport, coverage/reconnection, jitter/loss/clock tests. |
| B972-04 | 5/10 | +0 | 5/10 | 50.0% | Full cache source/clock/cancellation, staging/global budget, valid-hit/progressive integration and corrupt cache oracle. |
| B972-05 | 6/10 | +1 | 7/10 | 70.0% | Complete all tower fields, dirty regions, glyph ownership, header, scroll and DPAD/accessibility in real Native/GLES/raw/HWUI paths; native clipping fixed, Android parity not executed. |
| B972-06 | 3/8 | +0 | 3/8 | 37.5% | End-to-end load/seek generation at all phases, authoritative empty topics, cancellation and 100-seek sequential oracle. |
| B972-07 | 6/11 | +2 | 8/11 | 72.7% | Actual HTTP/HLS and repeated READY/authorization-stop recovery, pre-v2 orphan migration, bounded proactive idle cleanup and global multi-session peak proof; new v2 orphan recovery and serving-clock expiry implemented. |
| B972-08 | 4/9 | +0 | 4/9 | 44.4% | Foreground service, receiver-load adoption, remote-only lifecycle and actual reconnect/stop tests. |
| B972-09 | 2/10 | +0 | 2/10 | 20.0% | Complete negotiated authorized-clear Android sender and packaged CAF receiver protocol/draw ACK and negative tests. |
| B972-10 | 3/8 | +0 | 3/8 | 37.5% | Archive startup stage owner/correlation, bounded lease reuse and warm/cold/cancel/fallback proof. |
| B972-11 | 4/9 | +0 | 4/9 | 44.4% | Surface owner/epoch, presentation/fence quarantine, recreate/seek/final-picture tests. |
| B972-12 | 4/8 | +0 | 4/8 | 50.0% | Actual complete ViewerLayers transitive revision and capture reuse with nested mutations, caption and layout tests. |
| B972-13 | 8/10 | +0 | 8/10 | 80.0% | Audit all remaining routes (including relay/custom factories and redirects); bounded retry/deadline/byte semantics and real transport/replacement/network flap integration. |
| R4-01 | 2/7 | +0 | 2/7 | 28.6% | Full API31 guards/reflection/library/desugaring/native and SurfacePackage audit. |
| R4-02 | 5/9 | +0 | 5/9 | 55.6% | Complete production pure/mixed map/tower parity, geometry, pixels and interactions. |
| R4-03 | 5/7 | +0 | 5/7 | 71.4% | ADPF actual owner lifecycle/unsupported and matched metrics closure. |
| R4-04 | 4/9 | +0 | 4/9 | 44.4% | Actual display present/fence and intentional repeats vs starvation; report cannot substitute for actual measurement. |
| R4-05 | 3/8 | +0 | 3/8 | 37.5% | Clear/protected surface generation, quarantine and rapid lifecycle tests. |
| R4-06 | 3/8 | +1 | 4/8 | 50.0% | Whole-app simultaneous Java/Rust/native/Media3/graphics/disk ownership, driver-retirement and 30min peak/settled stress; per-worker logical texture and scratch bounds are now measured separately. |
| R4-07 | 3/8 | +0 | 3/8 | 37.5% | Actual minified JNI runtime, ABI/R8/manifest/upgrade compatibility, stalled gate root cause. |
| R4-08 | 6/9 | +0 | 6/9 | 66.7% | Exact-source host/Android inventory, actual serial/parallel equivalence and CI wall-time evidence. |

| Workstream | Previous | Updated provisional | Pending |
|---|---:|---:|---:|
| HUD | 63/89 (70.8%) | 66/89 (74.2%) | 23/89 (25.8%) |
| B972 | 60/121 (49.6%) | 63/121 (52.1%) | 58/121 (47.9%) |
| R4 | 31/65 (47.7%) | 32/65 (49.2%) | 33/65 (50.8%) |

## Verification actually executed in this turn

- Exact committed `BakedCastDiskDirectory.kt` blob `670970877429f120cb3e93648b6d60003e6c5bb4`, compiled in local Kotlin/JVM harness (test exception stub only). Passed three groups: same-process active/orphan inventory; independent live child-process OS lock and forcibly killed child orphan removal; foreign-file/symlink refusal. No Android filesystem runtime claim.
- Exact committed `BakedCastDiskStore.kt` blob `7cb70512a51769107db7c08daca345d7d403983c` and exact directory helper, compiled in local Kotlin/JVM harness with source-lease fixture implementing the existing FragmentReadLease interface. Passed immutable expiry, existing range reader after producer close, pinned quota, idempotent last owner cleanup, failed write restores quota. No real relay/Media3 or Android runtime claim.
- New/extended Android GLES/RenderNode, HLS real HTTP, JUnit and Python analyzer regression sources authored but not executed in full Gradle/CI. No performance, PSS or CI-time gain claimed. No intermediate Android build triggered. Historical 988 green, 989 and 990 cancelled; not evidence for current source.
- No legacy directory deletion, no new renderer default or CI workflow reduction. Remaining major blockers: actual ViewerLayers transitive revision, complete negotiated CAF protocol, all map/tower fields/modes/panel interactions, minified runtime/CI, whole-app memory, and remaining rows above. Continue coding them, not just reporting or dispatching another build.

