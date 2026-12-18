# Checkpoint 9 — B972 coding consolidation (2026-12-01)

Branch: `feature/architecture-g-rust-stitching`. Source snapshot: `0b72df21fa75be4cfbbca36f68df5576a5c7cd05`. Previous checkpoint: [8](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_8.md).

## Scope and status

User authorized B972-01 through B972-13 coding, with testing and all other validation deferred. Source and regression/proof authoring only. No test execution, compilation, emulator/device run, benchmark, CI dispatch, APK publication, main merge, receiver deployment or renderer promotion. These are provisional coding-checklist credits, not demonstrated performance, reliability or build acceptance. HUD and R4 percentages are carried forward rather than re-audited.

| Workstream | Prior | Current provisional |
|---|---:|---:|
| HUD | 89/89 | 89/89 (100%) |
| B972 | 90/121 | 114/121 (94.2%) |
| R4 | 43/65 | 43/65 (66.2%) |

## Source evidence and residual coding

| Requirement | Prior | Current | Evidence and residual |
|---|---:|---:|---|
| B972-01 | 6/10 | 10/10 | Shared HUD checkpoint 8 implementation: Track/Edge/Pit independent and combined raw/HWUI, clock/metadata coordination, opacity and safe fallback; authored renderer parity/interaction and sustained seek proof. Protected route physical coexistence remains validation, not a claim of equivalence. |
| B972-02 | 9/10 | 10/10 | OrderedLiveRecordingInbox, LiveConnection: running-owner accounting, FIFO wake outside monitor, age/service counters, bounded drain then discard; real file barrier and retirement regressions. Uninterruptible filesystem operation retains writer mutex until actual exit; no unsafe second writer. |
| B972-03 | 7/8 | 7/8 | Strict timing chunk and epoch identities; actual CAF clock probe added as shared work. Outstanding: local sender-to-receiver end-to-end coverage/clock saturation oracle with stale/missing/repeated samples excluded. |
| B972-04 | 8/10 | 10/10 | ReplayCoreCache selected covered panels and compatibility checks, cancellation boundaries; actual 100 mixed checkpoint reads with map/tower independence; existing corruption/partial/cache budget fixtures retained. |
| B972-05 | 8/10 | 10/10 | Shared HUD checkpoint 8 implementation: dirty row/field ownership, complete tower raw/HWUI, scroll/focus/DPAD and safe opacity fallback; authored actual visual/interaction fixtures. |
| B972-06 | 7/8 | 8/8 | Replay preview publication authoritative-empty handling, cancellation after decode and before merge, 100 mixed seek tests for in-memory publication and disk checkpoint reads. |
| B972-07 | 9/11 | 11/11 | Immediate relay serving revocation independent of publisher/disk retirement, bounded READY episode recovery and loopback revocation tests; existing HLS leases, quota, expiry retained. |
| B972-08 | 5/9 | 8/9 | Controller-only direct route remains suspended across one trusted reconnect; frozen clock, matching route identity, FGS retained, verified baked audio/publisher retirement inventory and graphics owner checks. Outstanding: full cross-route retirement/failure accounting and screen-off/reconnect/stop integration proof authoring. |
| B972-09 | 8/10 | 9/10 | CAF capability negotiation, adopted media clock, exact offered sequence/geometry/table/panel ACK, malformed numeric and stale epoch rejection, Kotlin and browser fixtures. Outstanding: full browser-rendered pixel/parity and adverse transport oracle. Older receivers without new capabilities use existing fallback; no receiver deployment. |
| B972-10 | 3/8 | 7/8 | Single exact archive segment/epoch lease handoff instead of contains-only preparation, startup-stage logging and lease tests. Expiry is checked on buffer observations/consumption; cleared on seek, close and first frame. Outstanding: matched end-to-end cold/warm startup and cancellation/fallback proof. |
| B972-11 | 6/9 | 8/9 | Decoder callback/latch/swap epoch fences and bounded Long counters; optional EGL compositor timestamp query on clear diagnostic SurfaceView only. Outstanding: complete actual decoder/surface owner lifecycle fault and retirement proof. No protected pixel capture or physical scanout assertion. |
| B972-12 | 5/8 | 7/8 | Shared HUD checkpoint 8 actual ViewerLayers transitive draw ownership, baked capture revision/lifecycle and interaction fixtures. Outstanding: end-to-end encoder fresh-frame/AV proof. |
| B972-13 | 9/10 | 9/10 | Recovery election remains owned through actual transport closure, cancellation and failed-close retry tests, existing eight-feed fairness/network generation tests. Outstanding: audit and regression for upstream-internal redirect/replacement path; no assertion that opaque upstream redirect hops are independently gated. |
| **Total** | **90/121** | **114/121** | Seven coding checks remain; do not mark 100% or validation passed. |

## Consolidated source commits

- `d98adb1`: recording inbox accounting, covered replay selection, archive lease verification, origin probe lifecycle.
- `e28a70c`: CAF offered-frame acknowledgements and strict timing chunks.
- `06c8a91`: geometry/table ACK identity, negotiated receiver clock and browser transport.
- `6f9891f`: relay authorization withdrawal, READY recovery, FGS lifetime.
- `2ba7bb2`: exact prepared fragment lease transfer and startup stage correlation.
- `9fbfffb`: recording FIFO admission, decoder epoch fencing, failed transport retirement.
- `3a1c1f9`: trusted controller-only direct reconnect and replay seek regression.
- `289d17e`: verified asynchronous baked retirement inventory and optional clear compositor timestamps.
- `0b72df2`: bounded recording drain, disk seek oracle and failed-close regression.

All commits intentionally contain skip-CI markers. Tests and source integration are uncompiled and unexecuted. Existing renderer defaults remain unchanged. No measured improvement or compatibility result is available for this snapshot. Next coding work must close the seven residual items above before claiming B972 coding completion; validation remains a separate later authorization.
