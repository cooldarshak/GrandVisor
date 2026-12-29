# Measuring camera additions on rustnativev3

The target is **less than 700 ms from a manual choice or Smart Director detection to confirmed movement of the requested picture**. Measure it separately for each route. An Apply-only duration, an installed camera, a network response or a Cast acknowledgement cannot establish this result.

## First phone run

1. In Settings → Advanced → Camera preparation choose **Programme only** as the cold control. Turn Smart Director off. Enable diagnostic logging and start recording. Open a different clear HEVC 50 fps replay with one main feed at 1× and audible sound. Use single decoder mode and leave the onboard quality overrides unset.
2. Go to **Layout → Diagnostics → Show advanced diagnostics → Camera timing**. Start **D · Cold camera** before opening the feed picker. The controls close while the script runs. Leave playback alone until it finishes. It tries up to eight new drivers across different points within a segment. A missing cold candidate is an exclusion. Reopening a previously used position can already have metadata.
3. Stop recording and save the entire export. Use a new recording for each run, including any rotated files. Restore your normal Maximum preparation setting. Repeat on an equivalent replay section with **Camera information** to isolate the benefit of having the authorized playlist and initialization already available.
4. On a fresh replay, start **C · Observe manual and Director adds**. Add one previously unused driver at a time and Apply immediately. Keep the main feed audible. Close the added camera after about ten seconds. Repeat across eight drivers, then choose **C · Stop and save**. Repeat with Smart Director enabled in a pit window and a two-car battle. Include a change during an event and verify that driver windows retire while the main feed continues. Record missed drivers and very short appearances. C stops after 30 rows.
5. Repeat with map and tower on. Try signing out or seeking only in a separate interruption run. Old permissions, an old playback position, a changed output or a stopped programme must invalidate optional work.

## Controls

| Test | Question | What counts |
| --- | --- | --- |
| A · Prepared video | Does reusing a compressed body help? | A matching completed incoming cache read. Record both preparation and visible delay. |
| B · Fresh video with metadata ready | How much does removing playlist and init work save? | The selected video still needs a network read. Report pre-work separately. |
| C · Observe | What happens in regular playback? | Report manual, Director, reveal, refetch, missing proof and batches separately. A batch receipt does not time every driver. |
| D · Cold camera | Can a surprise camera with no cached master beat the target? | New master, playlist, init and selected video receipts with no preparation, matching motion and continuous playback. |
| E · Check shared preview grid | Is an authorized grid advertised? | Discovery only. An unavailable grid is valid information. |
| F · Test camera byte ranges | Is a partial fetch worth using? | Run last with two eligible 540p onboards and at least six seconds buffered. Two randomly ordered cameras share one requested replay position. One GET times first bytes, the indexed window and EOF. The other requests an 8 KiB prefix and an exact range with a strong validator. |
| Previous keyframe / Compare ordinary | Does reconstruction help on this device? | Compare separate fresh sessions. Inspect the preceding entry, reference proof, queue ownership, safe continuation and visible result. |

F never installs its bytes in playback. A 200 response to a range, changed entity, ambiguous timing, missing index or stale session cannot prove a range success. A negative window time means that an indexed window was unavailable. Compare the sum of prefix and range times with the ordinary GET. Use multiple paired trials. Record position, object sizes and order. A shorter transport time alone cannot qualify a camera.

## Inspect the evidence

Run `python3 scripts/a7_camera_evidence.py path/to/export.zip` locally. The script accepts one or more text or ZIP files from the same test. Keep different sessions separate. It reports aggregates without URLs, credentials or raw log lines.

* `experiments[].firstUseByController` separates PICKER and DIRECTOR, prior-body history and missing inputs. Look at `UNSEEN_IN_EPOCH/COLD` and `UNSEEN_IN_EPOCH/VIDEO` separately. UNKNOWN includes old exports and exhausted history. REFETCH signals a previous visit to this body in the same scoped store. It cannot establish an unexpected cold selection. The bounded hash history can conservatively exclude a collision. No result establishes a CDN cache miss.
* Report the number of attempts, unconfirmed edits, median, p95, worst and `under700Continuous`. Track selection failures and unverified changes alongside qualified successes. Use at least 30 attempts per controller and route before interpreting p95. A single qualified miss disproves an every-time claim.
* `SELECTION_RESULT.a7` records choice/detection to read, network invocation, first byte and second matching EGL movement when the clocks exist. Check first-byte-to-motion and the longest observed EGL gap. Confirm one video decoder before and after, unchanged identities, advancing audio sink bytes and no decoder, audio-track, underrun, flush or playback break. App callbacks cannot prove every physical pixel or speaker sample.
* Compare `CAMERA_CACHE_RESIDENT` rolling stores and eviction reasons, `A7_HEADERS` driver coverage, `A7_DISPATCH` dispatch or decline, `A7_LAYOUT` preparation and reuse, `A7_ASSEMBLY` incumbent rows prepared before the new feed and `A7_CATCH_UP` reconstruction outcomes. Use `A7_TRANSPORT` to inspect each F arm. `deliveryLogCounts` counts log events and can be affected by rotation. An early rewrite is work saved only if it is used and motion improves.
* Compare identical time windows, feed counts, device, main quality and map/tower settings against #182. Stop expanding preparation if repeated network bytes, resident memory, drops, programme gaps or failed edits increase. Programme only disables optional proactive preparation. It does not roll back foreground changes.

## Route matrix

| Playback owner | Clear | Authorized protected |
| --- | --- | --- |
| Android phone or native TV | A–F on eligible finite HLS replay. C on ordinary live or replay. Test TV separately with D-pad, map and tower. | C on the secure playback path. Use published windows and actual decoder receipts. Clear HEVC rewriting and range probes are unavailable. |
| GrandVisor Cast | Record both ends. For receiver-owned playback test C at the receiver too. A composed sender and a remote receiving player have different clocks. | Keep secure playback on its authorized owner. Check C at the owner, an advancing main and permitted changes. |
| Google Cast | Record the actual receiver and sender. Check the correlated layout receipt, both drivers and continuity on the display. | Supported authorized routes retain provider and secure-output rules. Standalone protected Chromecast remains deferred. |

Run both replay and live on each available route. Live preparation is limited to published media. The common rolling HLS and DASH fetch order keeps the programme and latest camera in the first batch. A Cast sender cannot attest to the receiver's per-camera first byte, decoder count or audio sink. Report `receiverLayoutOnly` separately. Unsupported evidence stays open. Do not treat a device fixture or a successful build as a real F1 pass.
