# Camera switching architecture and verification

## Follow the request through its owners

| Area | What can run together | What must finish first |
| --- | --- | --- |
| Picker and Smart Director | Start the exact requested input at choice or detection. An earlier edit can continue presenting while the new request resolves its source. Prepared video can be handed across Apply. | The publication lock and renderer ownership must pass in order. Showing a late event or overwriting a newer layout breaks correctness. |
| Archive offers and playback | Existing audio, caption and video preparation already overlap. After the selected playlist specifies the exact window, the initialization and media reads can overlap. One foreground request can join an identical outstanding download. | The authorized master must identify the playlist. The playlist must identify a rendition, initialization and segment before the app can request that media. |
| Compressed assembly | Before selection, rewrite the complete existing feeds for one upcoming parent with one empty camera slot. After selection, bind the real camera in the Rust stream. Keep the verified preceding GOP through Apply. | The actual stream must agree on layout, initialization, cache entry identities, decode time and safe references. The staged object has no publication rights. |
| Media3 and the renderer | Keep the incumbent picture and main audio advancing while assembly and verification complete. Decode usable replacement pictures while there is a safe owned queue reserve. | Only submit the new layout on a verified moving frame. Queued replacements require matching timestamps and ownership of the old output buffers. |
| Live and protected playback | Prepare published HLS or DASH timing windows and prioritize the programme and incoming lanes. Existing playback can continue while the next selection is being resolved. | Live media has to be published. The secure player and receiver retain entitlement, output and license checks. The clear Rust stage can never consume protected media. |
| Cast | Prepare authorized media and calculate the next layout while the owning player keeps playing. Sender-side baked output uses the sender's existing scene. | For receiver-owned playback, a correlated receiver receipt must confirm its own moving picture, single decoder and audio. The sender's EGL time cannot prove that. |
| TV and overlays | Keep native preparation on one bounded worker so the UI can render independently. Preserve the existing tower and map pacing rules. | Pause optional work when programme refill, thermal, CPU or memory pressure would make the main feed miss its deadline. |

The archive sequence is in `F1HlsFeedCapture.loadFittingVod` and `loadVodPlaylistAndSharedInit`. `AppState.awaitCameraPublication` fences publication. `HevcArchiveVodSession.prepareMovingCamera` picks a qualified cut. `CatchUpCodecAdapter` owns the decoded replacement tail. Rolling routes use `F1HlsFeedCapture.captureAtPosition`, `F1DashFeedCapture.prepareSelected` and `AppState.preparePublishedWindows` rather than the finite clear archive path.

## Changes in this candidate

- The authenticated archive cache holds one short-lived spare-cut candidate. An authorized 50 fps initialization proposes geometry. The prebuild reads only verified camera fragments already in the cache. It never fetches an unknown camera, changes playback, or opens another decoder. One native stage can exist in addition to an active native job.
- At the actual edit, bind against the same network, playback window, ordered cache entries, geometry and incoming initialization. A miss opens the existing assembler. Generated fixture comparison validates exact bytes and rejects stale, incompatible and incomplete input.
- Keep one already indexed predecessor lease for the exact successor. The loader checks the epoch, time, network and backing storage before adopting it. Safe queue replacement still needs enough decoded reserve. Record the actual queue decision, including why the overlap was excluded.
- Estimate missing-lane completion from observed transfer rates and sizes when the current graph has enough samples. The existing cold forecast applies while that history is missing. All time estimates are advisory and remain subject to the observed safe cut.
- A–F records separate motion from preparation qualification. Test B uses metadata entries actually served from cache before choice. Test F records the interrupted probe phase and guard when available. The report separates staged cuts, successful adoption, fallbacks, cold and prepared edits, and receiver-only observations.

### Native timing with resident generated video

120 alternating timed repetitions per arm and fragment after warm-up. Ranges span two generated fragments. The third feed in the three-feed case reuses one synthetic media body as a separate lane. Benchmark values are medians in microseconds.

| Feeds | First independent unit, ordinary → staged | Entire verified parent, ordinary → staged | Work done ahead |
| --- | ---: | ---: | ---: |
| Two | 228.5–228.9 → 51.5–52.3 | 293.3–294.8 → 115.4–116.9 | 193.6–197.4 |
| Three | 243.4–251.0 → 64.0–66.2 | 331.2–344.5 → 130.3–133.5 | 235.7–247.3 |

Run the opt-in comparison with `GRANDVISOR_STAGED_CUT_BENCH=1` using the generated `GRANDVISOR_PROGRESSIVE_FIXTURE_DIR`. These figures measure native assembly and packaging with bytes in RAM. They exclude network requests, JNI, device decoding and presentation. The foreground gain is roughly 0.18–0.21 ms for these fixtures.

## Largest remaining opportunities

1. **Make the media evidence survive the edit.** The largest reusable unit is often the authorized playlist and exact previous segment. Keep the initiating identity across choice, download, layout and Apply. Instrument the selected video separately from mandatory programme reads to see where a validated join becomes a second fetch.
2. **Separate a ready single camera from a delayed partner.** Director can begin the necessary independent reads early. Its layout transaction still owns one set of synchronized inputs. A first ready lane can publish earlier only after choosing a valid intermediate layout, retaining the second request and proving that the later edit preserves continuity. Measure both individual camera times and the time the event is shown together.
3. **Split fitting from independent lane preparation.** The HLS/DASH fitting loop still needs all selected descriptors before final geometry. Reuse exact incumbent descriptors, and when an approved rendition is locked, resolve the selected lane and launch the exact media read as soon as its playlist arrives. Keep full mixed-quality compatibility and use the normal fallback when a source changes format.
4. **Avoid copying or inspecting a retained fragment twice.** The current archive cache and progressive native ownership may each receive a copy. Carry a verified private lease through the cache, assembler and parser where the owner supports it. Measure memory and CPU on low-RAM TV before expanding the number of retained pictures.
5. **Measure externally visible progress.** Use choice, authorized read, first usable coded picture, composition, decoder output and moving-frame evidence. On Cast, measure at the actual receiver. Compare identical replay positions and observed guard conditions. Every truly cold Test D request in #186 reached its first selected video byte after 700 ms, so assembly improvements alone could not make those samples pass.

## Route boundaries

Eligible clear 50 fps finite HLS replay on phone and native TV can consume an exact prebuilt cut. Sender-owned composed Cast output can use it when it uses that same clear archive graph and its existing Cast qualification permits the edit. Paired receiver-owned, direct Google Cast, live rolling, protected, and AVC playback keep their existing owners and scoped preparation. They do not share the finite clear stage. A supported origin-provided short-entry stream or an origin-composed multiview would need an authorized service and matching published metadata. This candidate adds no new origin or entitlement path.

Re-run **Layout → Diagnostics → Show advanced diagnostics → Camera timing → Run all camera tests**. Review `A7_PREBUILD`, `A7_PRIOR`, `QUEUE_PLAN` and `A7_SUITE` alongside the selection timeline. Keep a fresh run with no incoming camera preparation separate from each prepared test. For route parity and the 700 ms target, physical tests with authorized feeds and receiver-side video and audio evidence are still required.

## Follow-up to build #189

| Priority | Code path and verification boundary |
| --- | --- |
| Published live input | A rolling HLS or DASH capture can consume an exact, fresh, one-use manifest preparation under the same grant, network, rendition and published interval. A completed probe can survive Apply when the composition changes. A response that forbids reuse or an unfinished or mismatched preparation uses the normal foreground reader. DASH can open the exact aligned media request while its initialization is being validated. Publication still requires that initialization and the complete group proof. |
| Director scheduling | Request preparation before the publication guard. Skip exact active and resident inputs when allocating another optional read. A ready camera can take its event's cut while another camera prepares. An unrelated ready pair cannot displace it. A pair that already includes that ready camera can share the cut. Refresh the event and installed layout before publishing. |
| Transport and cache | The eligible clear HTTP reader hands committed ranges to a bounded worker and keeps reading. Completion and cancellation fence retained bytes before reusing or erasing them. Clear archive copies hold the exact cache entry privately while copying away from the registry lock. An entry retired in the meantime cannot deliver a hit. |
| Paired Cast | The supported native DASH receiver can stage the candidate relay's metadata while the sender finishes layout and clock checks. It uses the authenticated connection, same programme and matching decoder/audio owner. Final load can adopt ready preparation and performs ordinary validation. Sender-side relay audio verification also overlaps layout checks for clear Google Cast. |

### Follow-up route coverage

| Playback owner | Preparation adopted during an edit |
| --- | --- |
| Clear finite replay on Android and sender-composed routes | The existing native path can materialize the compressed picture prefix with one vacant slot and pin the verified preceding GOP. The actual source must match the reserved cut. |
| Local rolling HLS/DASH and paired native composition | The rolling owner can carry its current and preceding verified exact source groups across a same-programme edit. The relay and new composition keep the normal authorization, timeline, initialization and decoder checks. Compatible clear successors reuse precomputed geometry. Compatible protected successors reuse codec parameters. Rolling paths still assemble the actual source pictures through their normal proof. |
| Paired legacy clear HLS | The receiver can stage the issued relay playlists and same-directory initialization resources while the incumbent plays. The exact final LOAD can adopt ready bytes. This receiver still releases its previous player before starting the replacement. |
| Registered Google Cast layout receiver | The active sender can stage a candidate layout against the current playback ID. The Cast Application Framework owns media loading. The default receiver has no custom preparation handshake. Publishing the registered web receiver is a separate deployment. |
| Standalone protected Google Cast and provider-side media packaging | Remain open. Standalone protected playback depends on the supported receiver and authorization path. Short independently decodable entries or origin-side multiview require published media from an authorized provider. |

The host Rust replay fixture matched the independent output for every staged picture tested. Across the two- and three-feed cases, the median time from native request to the first assembled unit was 4.17–6.69 ms with ordinary assembly and 0.74–1.11 ms with a prepared slot. Each case used 120 samples per mode. These times exclude the cost of preparing the slot, reaching the origin and displaying a frame on the device.

Use the `retainedSources` count in the rolling capture log to measure exact source reuse and `A7_ROLLING_PREBUILD` to measure clear geometry or protected codec parameter adoption. On paired Cast, correlate `CAST_REPLAY_EARLY` from `STAGED` to `ATTACHED` with the actual receiver video and programme audio receipts. Google Cast geometry adoption alone does not measure first moving video. Run the complete A–F suite and the production manual and Smart Director paths with authorized feeds on actual devices before assessing the 700 ms target.
