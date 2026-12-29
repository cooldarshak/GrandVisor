# Measuring camera additions on rustnativev3

The target is **less than 700 ms from a manual choice or Smart Director detection to confirmed movement of the requested picture**. Measure it separately for each route. An Apply-only duration, an installed camera, a network response or a Cast acknowledgement cannot establish this result.

## One automatic run

1. Enable diagnostic logging. Play one main broadcast with sound at 1× in single decoder mode. A fresh 50 fps HEVC replay gives the most coverage. Pick a stretch with battles or stops in the next few minutes. Leave the map and tower on for the TV run.
2. Open **Layout → Diagnostics → Show advanced diagnostics → Camera timing** and press **Run all camera tests** once. No manual picks or Director changes are needed. Keep watching. Use **Stop camera tests** there to cancel.
3. When the banner ends, read the summary under Camera timing and export the complete log with any rotated files. A finished run means the sequence ended. Read the individual entries for measurements, unavailable checks, continuity warnings and missed evidence.

The sequence runs D first to protect the cold control, then F, B, A, forced previous-keyframe, ordinary comparison, E, automated picker and Smart Director. It samples up to four cold choices and two choices per other addition comparison, using distinct drivers where possible. It clears muted test cameras between arms. The picker calls the normal choice and Apply handlers with scripted input. This measures playback and excludes physical touch or D-pad latency.

Director observes real events for 90 seconds with its views enabled. No event means no Director timing sample. The test cannot force pit stops, incidents, qualifying or overtakes on the current timeline. Overrides for Director and preparation live only in memory. The ordinary programme, per-camera quality overrides and authorization rules stay in force. A seek, ownership change, interruption, or loss of the recording can stop the sequence. A changed session is never edited for cleanup.

## Measurements in the single run

| Test | Question | What counts |
| --- | --- | --- |
| A · Prepared video | Does reusing a compressed body help? | A matching completed incoming cache read. Record both preparation and visible delay. |
| B · Fresh video with metadata ready | How much does removing playlist and init work save? | The selected lane consumes its actual master, playlist and initialization from cache entries stored before the choice. Its video still needs a fresh network read. A join or a cache entry created after the choice is reported separately. |
| C · Observe | What happens in regular playback? | Report manual, Director, reveal, refetch, missing proof and batches separately. A batch receipt does not time every driver. |
| D · Cold camera | Can a surprise camera with no cached master beat the target? | New master, playlist, init and selected video receipts with no preparation, matching motion and continuous playback. |
| E · Check shared preview grid | Is an authorized grid advertised? | An authorized mapping triggers a crop check. A missing map ends this arm without guessing camera positions. |
| F · Test camera byte ranges | Is a partial fetch worth using? | Use two eligible 540p onboards and at least six seconds buffered. Two randomly ordered cameras share one requested replay position. One GET times first bytes, the indexed window and EOF. The other requests an 8 KiB prefix and an exact range with a strong validator. |
| Previous keyframe / Compare ordinary | Does reconstruction help on this device? | Compare distinct cameras and repeat on matched sessions. Inspect the preceding entry, reference proof, queue ownership, safe continuation and visible result. |

F never installs its bytes in playback. A 200 response to a range, changed entity, ambiguous timing, missing index or stale session cannot prove a range success. An interrupted arm logs the probe phase and the failing session guard when observed. A negative window time means that an indexed window was unavailable. Compare the sum of prefix and range times with the ordinary GET. Use multiple paired trials. Record position, object sizes and order. A shorter transport time alone cannot qualify a camera.

## Delivery changes and limits

* The replay cache now holds a short, bounded handoff for up to two selected sources within its existing capacity. It never extends the origin lifetime. An outgoing edit and a successor can independently consume the same validated transfer.
* The header sweep can cover the full 22-driver roster on low-memory devices with one worker, subject to memory, source expiry and programme reserve. It stores parsed information and initialization separately from video. Coverage must be measured on the actual offer.
* Choice and detection start scoped work. Apply can adopt it. Once an authorized playlist identifies the exact window and map, the clear VOD reader can overlap the initialization and media requests. Publication still requires a matching digest, time, network, freshness, and a valid clear HEVC fragment.
* Rust can prepare complete incumbent pictures even after incoming headers arrive and while two incoming lanes lag. Output still requires all supporting pictures, matching references and continuation. The queue adapter retains the existing ownership checks. No invisible decoder or replacement player is started.
* Rolling HLS and DASH prioritize the programme and both incoming sides of a battle. Secure or remote owners keep their approved paths. These changes do not give the sender control over another decoder.
* F reports the entry and moving-pair **byte** thresholds and EOF from one GET. The separate range arm includes header acquisition and requires the same strong entity identity. Its additional request and unproven continuation keep it diagnostic. No byte threshold is a decoded or displayed frame.

## Inspect the evidence

Run `python3 scripts/a7_camera_evidence.py path/to/export.zip` locally. The script accepts one or more text or ZIP files from the same test. Keep different sessions separate. It reports aggregates without URLs, credentials or raw log lines.

* `automaticSuites` shows phase status, the stop reason, interruptions and sample warnings for each owner. A phase may have moving pictures and no qualified sample. Pending Director edits are retained as interrupted with their selection ID. `A7_SUITE` and per-mode `A7_EXPERIMENT` snapshots survive rotation. Preserve every failed or unconfirmed choice in comparisons.
* `experiments[].prerequisiteEvidence` describes the receipts actually used by the selected lane. The Apply-time prediction in `missing` can disagree with these reads when it predicted a different parent or rendition. The row records both the choice-to-motion clock and the total from preparation for the controlled comparison. Ordinary observations can include earlier preparation whose start was not measured.
* `experiments[].firstUseByController` separates PICKER and DIRECTOR, prior-body history and missing inputs. Look at `UNSEEN_IN_EPOCH/COLD` and `UNSEEN_IN_EPOCH/VIDEO` separately. UNKNOWN includes old exports and exhausted history. REFETCH signals a previous visit to this body in the same scoped store. It cannot establish an unexpected cold selection. The bounded hash history can conservatively exclude a collision. No result establishes a CDN cache miss.
* Report the number of attempts, unconfirmed edits, median, p95, worst and `under700Continuous`. Track selection failures and unverified changes alongside qualified successes. Use at least 30 attempts per controller and route before interpreting p95. A single qualified miss disproves an every-time claim.
* `SELECTION_RESULT.a7` records choice/detection to read, network invocation, first byte and second matching EGL movement when the clocks exist. Check first-byte-to-motion and the longest observed EGL gap. Confirm one video decoder before and after, unchanged identities, advancing audio sink bytes and no decoder, audio-track, underrun, flush or playback break. App callbacks cannot prove every physical pixel or speaker sample.
* `prebuiltCuts` counts staged native layouts, incoming feeds that bound to them and bindings that missed. Its last 32 entries show the sequence, number of feeds, prepared picture rows and precompute or bind time where available. Adoption measures native reuse. Compare it with the same edit’s confirmed motion before drawing a playback conclusion.
* Compare `CAMERA_CACHE_RESIDENT` rolling stores and eviction reasons, `A7_HEADERS` driver coverage, `A7_DISPATCH` dispatch or decline, `A7_LAYOUT` preparation and reuse, `A7_ASSEMBLY` incumbent rows prepared before the new feed and `A7_CATCH_UP` reconstruction outcomes. Use `A7_TRANSPORT` to inspect each F arm. `deliveryLogCounts` counts log events and can be affected by rotation. An early rewrite is work saved only if it is used and motion improves.
* Compare identical time windows, feed counts, device, main quality and map/tower settings against #182. Stop expanding preparation if repeated network bytes, resident memory, drops, programme gaps or failed edits increase. The cold control verifies actual missing inputs and request history. A previously read or expired object cannot pass as a new camera.

### Partial edits and ongoing reads

* For a local multi-camera edit, `laneConfirmationMs` follows the order of the added sources. Each value includes the controller delay and two advancing picture observations. A missing observation stays null. `multiCameraObservations` shows incomplete groups separately. Even two individual confirmations cannot establish concurrent movement or main audio continuity.
* The exact initial download can provide a private media boundary to both phone and TV. The observer must validate the sample table. Only successful completion, initialization identity, network and freshness validation allow delivery. A tentative boundary alone never commits a camera.
* Live preparation follows the original picker across Apply only for the same selection, owner and valid published window. A different picker or a dismissed selection loses that ownership. Onboards request 540p by default and respect explicit per-feed overrides.

## Route matrix

| Playback owner | Clear | Authorized protected |
| --- | --- | --- |
| Android phone or native TV | All stages on eligible finite HLS replay. Grid inspection, scripted picker and Director on live. Test TV separately with D-pad, map and tower. | C on the secure playback path. Use published windows and actual decoder receipts. Clear HEVC rewriting and range probes are unavailable. |
| GrandVisor Cast | Record both ends. For receiver-owned playback test C at the receiver too. A composed sender and a remote receiving player have different clocks. | Keep secure playback on its authorized owner. Check C at the owner, an advancing main and permitted changes. |
| Google Cast | Record the actual receiver and sender. Check the correlated layout receipt, both drivers and continuity on the display. | Supported authorized routes retain provider and secure-output rules. Standalone protected Chromecast remains deferred. |

Run both replay and live on each available route. Live preparation is limited to published media. The common rolling HLS and DASH fetch order keeps the programme and latest two cameras in the first batch. A Cast sender cannot attest to the receiver's per-camera first byte, decoder count or audio sink. Report `receiverLayoutOnly` separately. Unsupported evidence stays open. Do not treat a device fixture or a successful build as a real F1 pass.


## Acceptance

One run is a screening check. For each controller and route, collect at least 30 comparable fresh attempts across entry phases and repeat with at least 100 for qualification. Require p95 below 700 ms, verified camera movement, one decoder and uninterrupted original programme audio and video. Report failures, missing samples and worst time separately. A p95 result cannot guarantee every add. The app cannot prove physical presentation on a different display from a local renderer callback.
