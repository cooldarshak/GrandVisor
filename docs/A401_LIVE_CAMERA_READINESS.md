# A4-01 • Live camera readiness

**Status — open.** The first implementation is a single hidden camera for eligible adaptive clear HEVC replays. This note distinguishes that implementation from the proposed live, fixed-format TV and receiver work. A fast switch is a change to the visible layout of a picture that is already moving in the decoder driving the screen.

## Evidence behind the design

In phone run 141, an already installed camera returned in 38 ms. Two additions with zero network video reads took 1.91 s and 2.54 s. The archived video had 288 samples per 5.76 s and refresh samples at 0, 96 and 192. In that example the opportunity to switch the compressed stream occurs every 1.92 s. An opportunity can still be missed if Media3 has read past it. Live streams must supply their own timing and independence evidence.

Of 33 compositions with matched source timing, tile geometry and payload records, 30 contained padding. There were 45 spare 960 × 544 coded cells. Seven records had an alternative composition for the same group with an additional source in the spare space and unchanged incumbent positions and payload sizes. These are observations of layouts. They do not establish identical incumbent bytes, decoder retention, authorization or seven successful changes.

For example, group 353 contained both of these 1920 × 1632 pictures. The viewer sees only the requested rectangles.

| Position | Existing stream | Proposed background use |
| --- | --- | --- |
| Top two rows | Four programme tiles | Same four tiles |
| Bottom left | First onboard | Same visible onboard |
| Bottom right | Duplicate tile | One authorized, muted onboard hidden until requested |

Reproduce the geometry report with `python3 scripts/a401_standby.py <text logs from one playback run>`. It uses local logs, skips inconsistent evidence and exports aggregate values. Reproduce the synthetic content comparison with `python3 scripts/check_picker_fragments.py` and FFmpeg.

The median observed secondary fragment rate was about 1.65 Mbit/s. At that rate, 22 feeds would consume another 36.4 Mbit/s or 16.4 GB/hour. Four 90-second laps would take 1.64 GB compressed. Even retaining one 5.76-second fragment per camera uses about 26 MB, before active playback, rewind, working copies or the next fragments. Hidden feeds also consume entitlement and processing resources. Lower 270p and 360p variants appeared in the manifests. Only actual initialization, tile, quality, synchronization and device checks can admit them.

## What already runs

- `AppState.prepareSelectedOnboard` admits one newly selected driver or one eligible Smart Director candidate during its existing decision window. It requires an authorized, playing local clear replay, sufficient programme reserve, a supported adaptive graph and a memory reservation. Other cases retain the established path.
- `PickerPredecode`, `ArchiveVideoSplice` and `SceneAtlasFrameFence` move preparation and the guarded decoder change before Apply. The incoming descriptor owns no new player. The layout masks the incoming camera. Later presentation timestamps distinguish an advancing camera from a single submitted picture.
- Apply joins outstanding work or reveals a verified installed camera. An abandoned camera stays masked, including after the loader has claimed a cut. Revalidate the offer and playback owner before display. Release unused work within the bounded retention policy.
- The timeline starts on selection. Report every eligible attempt, early Apply, missed preparations, selection-to-motion and Apply-to-motion separately. No artificial delay belongs in the picker or the benchmark denominator.

## Next implementation, in order

1. **Measure time at the output.** Resolve the receiver's displayed presentation timestamp to the current media period and its timing-data clock. Use `LiveDashSegmentWindow` or the equivalent HLS index. Intersect the fully published and authorized windows for the programme, active tracks and candidate. Exclude expired segments, gaps, incomplete encryption metadata and unrelated discontinuities. Never assume a future segment or add a fixed live delay.
2. **Find the actual cut.** The player's read watermark can be ahead of the displayed frame. Select the earliest independent, aligned, complete sample beyond the last claimed input that is still reachable before its deadline. Recheck at arm. If a safe sample was missed, keep the incumbent reader and advance to the next proved boundary. Keep audio on its existing track and clock. Never drain, seek or pause the main player to make an edit look fast.
3. **Use timing data twice.** A read-only preparation pass may consume already received race timing ahead of the displayed frame. Rank explicit camera selection first, then a sustained focus or a high-confidence event such as pit entry or a closing battle. Coalesce duplicate driver requests. Exclude disabled views, pins, stale hints and unauthorized cameras. Keep badges, alerts, Director decisions and release timers on the viewer's clock. Reconfirm the event at that clock. Do not spoil a replay or start a minimum display timer before the first visible moving frame.
4. **Spend the existing budget.** Reuse session metadata, initialization and outstanding transfers. Keep a rolling window of the next usable samples for top candidates within the existing memory budget. Use spare cells first. Replace a duplicate only if the Rust composition checks confirm legal independent tiles, matching profile, bit depth, CTB grid, parameter sets, timestamps and stable incumbent mapping. Keep a filler fallback for every optional cell. A cold or failed candidate must never block production of the programme. Drop speculative work first on main-buffer, network, audio or memory pressure. Do not fetch all channels or enlarge the cache by default.
5. **Reveal at the screen.** Require the same session, feed, rendition, output generation, license period and advancing decoded timestamps. Send just the layout revision on a hit. Acknowledge the first matching visible frame and its advancing successor. Revoke on seek, restart, route change, authorization loss or cancellation. Keep the previous picture playing while a miss prepares. For multi-adds reveal each ready camera as it qualifies while preserving the requested order and the main audio.

## Route-specific work and limits

| Output | Owner and next implementation | Boundary |
| --- | --- | --- |
| Clear HEVC phone and capable TV | Use the current Media3 reader, Rust packing and scene fence. Extend the replay admission to live only after a published-window and fallback proof. | A programme-only picture may have no spare space. Adding a row to 1920 × 1088 raises coded area by 50%. Never pay this on every device by default. |
| Protected phone or TV | Use the authorized player, `ProtectedHevcLiveComposition.beginAlignedPreparation`, protected picture cache and the actual secure output. Keep provisional data private to that session. | Require permitted composition, a valid license, complete protected samples and secure visibility control. Without secure cropping, prepare approved inputs only. Never expose a protected tile via a clear texture or a frame readback. |
| Fixed-format Android TV | Qualify an unchanged-grid path through `FeedPlayer.canRetainArchiveDecoder` with identical initialization and an existing reserved slot. Measure with map, tower and D-pad input running. | Run 136 recorded a TCL capacity refusal at 1920 × 1632. An equal coded size alone does not prove codec reuse. Keep the current restriction. A single AVC programme cannot silently become HEVC in the same codec. |
| GrandVisor Cast | Use `NativeComposedCastSession`, the paired receiver's current position, negotiated limits, `queueReplayCut` and `reportRetainedLayout`. Match the receiver's playback ID, layout revision and advancing frame. | A sender acknowledgement alone cannot close the edit. Never create an extra sender-side player for a remote slot. |
| Google Cast | For an authorized custom receiver with a decoded combined picture, use `receiver.mjs` layout revisions, its video-frame callback and draw gate. Require a receiver receipt. | A baked HLS frame already queued on the receiver cannot be rearranged. That route keeps normal streaming latency. Standalone protected Chromecast remains deferred pending provider support. |

Start cold playback with programme video and selected audio first. Reuse valid, scoped prerequisites during explicit programme selection when permitted. Begin speculative video only after first motion, audio readiness and refill reserve. Measure startup separately from camera reveals. Avoid fixed buffer increases and new decoder starts. AVC single-decoder work remains on hold.

## Acceptance

Run the same F1 programme and selectable onboards with warming off and on. Randomize manual immediate taps and ordinary dwell. Include a surprise driver, repeated camera, simultaneous stops, stale predictions, last-second cancellation, seeks, live-edge catch-up, output transfer, license changes and connection loss. Use matched captures on a phone, constrained TV and each supported receiver. Cover protected and clear playback where permitted.

Record intent, Apply, source readiness, read watermark, cut, first visible frame and next advancing timestamp on each output. Include every miss and failure. Report hit rate, p50, p95 and share within 100 ms, both overall and split by prepared, early and cold edits. Log main-frame gaps, audio underruns, rebuffering, decoder count, useful bytes, memory, CPU and TV input delay. Preserve the existing A4 acceptance criteria. Reject an apparent improvement obtained by delaying Apply, falling behind live, starving audio, freezing the main picture or excluding misses. An emulator result establishes the mechanism only.
