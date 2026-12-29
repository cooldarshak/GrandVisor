# A7 previous keyframe experiment

## Changes after build 175

On the Samsung phone, D started 16 cold additions across two clear replays. Fifteen produced moving pictures and one failed. The median from choice was 3,492.8 ms and the slowest was 10,330.4 ms. The earliest incoming video byte on a successful addition arrived 1,393 ms after the request trace began. The sub-700 ms target remains open. Local execution cannot display a cold camera before the server supplies its first picture and references.

| Finding | Production behavior and regression check |
| --- | --- |
| Duplicate reads on edits 10, 43 and 47 | Allow a short bounded extension only for an exact transfer with recent progress and usable time. Keep the transfer open until its validated cache store completes. Ordinary downloads publish byte counts only. Recheck the network, window, expiry, size and epoch. Check CAMERA_EXACT_JOIN and per-lane video request IDs. |
| Edit 30 waited behind an installed edit | Detach the closed picker before inline offer dispatch. Start bounded authorized preparation for adds, exchanges and batches during the exact capture handoff. Look for A7_PUBLICATION_OVERLAP in ordinary use. The scripted cold run isolates successive edits. Only the existing publication and installed-picture gates can commit playback. |
| Group 255 missed its start on edit 44 | Preserve the indexed parent when the observed read is likely to miss its first timestamp. A second IDR must still be unread and match both sources. Replay the phone clock with the Gasly test. |
| Edits 42 and 55 had far-future period conflicts | Validate an adaptive runway covering 90 seconds beyond the current group. Check again at reads and seeks. Retire affected secondary cameras before a conflict. Autonomous relays and fixed handoffs need full forward validation. |
| Pinned native descriptors blocked early units | Account for the bounded progressive queue and final parents separately under the same aggregate memory and thermal limits. Run the Rust fixture with twelve existing pins. |
| Camera initialization delayed media | Overlap one selected video read when measured spare capacity permits. Keep the body private until exact initialization proof. An active HTTP/2 origin with saturated request slots may admit one extra required metadata open. |
| Missing ordinary metadata | Prefer current Director participants within the bounded header pass. Allow one idle phone header with two buffer floors. Preserve memory and owner gates regardless of network type. D continues to drain and exclude this work. |
| Long wait after arming | Recheck a completed local predecessor and allow a bounded hint through a complete reordered prefix. Check the actual decoded reserve, PTS, renderer fence and format again. Report the deepest rejection. |
| UI deadline misses and interrupted upgrades | Derive visible onboard fields on the shared clock. A yielded upgrade keeps its rung for the next stable window. Inspect A7_UPGRADE target and installed height, programme dimensions and frame deadlines. |
| No automatic edits in the observation | C warns if automation is off. Compare DIRECTOR_ELIGIBILITY and DIRECTOR_SIGNAL with detection, wait, per-driver requests, submitted frames and the event coverage receipt. Record zero eligible events separately from missed presentations. |

### What the timing proves

For the fastest moving camera in build 175, edit 12, the master, camera playlist and first video response took 287, 155 and 513 ms to return headers. Even with no additional initialization time those requests used 955 ms. The first video byte arrived at 1,393 ms and confirmed motion at 1,833 ms. This describes one connection and request sequence. It does not establish a fixed lower bound. Seven scripted edits displayed earlier than their normal cut, but none finished within one second. The manual queue replacement saved 120 ms on a separate edit without cold proof.

On the generated 50 fps queue fixtures for 2, 3 and 9 feeds, each configuration moved 830 of 1,476 offered replacements earlier by 20 to 120 ms. The median gain among those 830 was 80 ms. A software decode and picture comparison checks the output. This is a media time saving. Only a playback run can measure the time from an unexpected selection through transfer to visible motion.

### Recovery and rollback checks

* Trace 31 had five input cache hits and three aligned GOPs in group 260. Preflight rejected the local write because the next group, 261, was not yet installed. A local predecessor can now be indexed before its successor only in an empty private candidate on the same network and epoch. Read back the exact lease and check the matching final GOP. A missing entry must not start a network read. Check A7_PRIOR for PROGRESSIVE_PREPARE and its result. For later lookbacks the prepared fallback must still be retained.
* Check videoRequestEvidence.byLane with the incoming lane's playlist and segment IDs. The overall first completion can be an incumbent read. In edit 14 the incumbent finished at 1,907.84 ms, before the new camera at 1,918.73 ms. Discard expired handoffs even if the bytes were fresh when the first headers arrived.
* Verify manual Auto quality on confirmed app-rendered external output, and the paired live TV controller with and without negotiated continuation. Withhold automatic cuts on a stalled, unconfirmed or unsupported receiver. Check programme sound, advancing pictures, decoder lifecycle, clock alignment and recovery independently at the receiver.
* A fully cold pair is a distinct test. One previous-parent network read is permitted when the other inputs are already present. Two missing prior cameras must not be credited as a recovered pair. A verified internal cut or ordinary successor may still display them. Record the time to both cameras.

### Acceptance by playback owner

* On Android phone and native TV, run **D** on the same clear HEVC replay with at least eight available cameras. Keep the programme quality and network comparable. Then enable Smart Director and its views, start **C**, add several untouched cameras manually, close the controls and let automatic pairs and simultaneous pit visits play through. Repeat with the map and tower on. Time each camera from choice or detection through the second advancing picture. Keep failed edits in the denominator.
* Repeat C on authorized clear and protected live and replay routes. Rolling HLS can resolve a unique variant as its master arrives. Protected and live paths still require the aligned published window, key availability and secure output. They cannot use the clear HEVC reference rewrite. Do not open an extra player or decoder to hide a late response.
* On GrandVisor Cast, check the receiver clock and the first complete edge after submitted audio and video. Test both controller and automatic changes, including an expired candidate. On Google Cast check the active receiver type. For baked output verify the Android composition and the TV separately. The custom CAF package prepares layout before presentation and requires separate receiver deployment. The default CAF player provides no compressed sample queue access. Standalone protected Chromecast stays deferred.
* Check real output on each destination for advancing programme video, audible programme sound, no underruns, no decoder replacement or count above one, and correct event retirement. The sender alone cannot certify a receiver. Count cold results only with verified new master, playlist, initialization and video receipts for that exact camera. Keep prepared, installed, video-only and unknown cases separate. Use the report's coldByController cohorts. Track p50, p95, failures and the fractions under 700 and 1,000 ms separately for each route.

## Changes after build 174

The three Test D recordings contained 24 additions. Only 12 required a complete network chain. One of those took 954 ms and none took less than 700 ms. The 561 ms Albon selection used cached headers. These figures describe build 174.

1. D now suspends idle header work, drains outstanding speculative readers and rechecks the shuffled roster after each phase delay. Check `A7_COLD_PICK` and the corresponding per-lane receipts. If no eligible driver remains, the run ends without evicting cached media or counting a warm driver as cold.
2. An adjacent reserved GOP may keep its immediate predecessor useful even after an earlier swap. Retry optional lookback after programme traffic clears if the remaining time and buffer permit. Preserve the normal cut if the lookback misses.
3. Native progressive completion has two bounded handoff descriptors under the same 64 MiB ceiling. A published unit, changed owner or incomplete extent blocks speculative reuse. A completed index with no transfer overlap gets separate attribution.
4. A compatible adaptive clear HEVC format event may be staged until the exact replacement boundary. Require the right coded dimensions, crop and colour information. Incompatible output retains the earlier renderer order. Confirm a replacement and an advancing frame independently.
5. An isolated surface latch retry with otherwise uninterrupted submissions no longer disables recovery for seven seconds. Real presentation stalls, repeated contention, temperature, buffer, pressure and decoder limits still gate a burst.
6. A cut can reuse the unchanged programme and surviving cameras when retiring a masked slot or an expired automatic camera. Protect explicit overrides. Keep a cold pair together and prepare a third camera separately. On C, compare manual choice and Director detection separately, including controller wait, and examine the cold rows independently of cache hits.
7. Wide automatic upgrades use a strictly higher advertised rung, capped at 540p above four total feeds. The second attempt can use a smaller increase. Keep the programme and all other cameras fixed. Verify the nine-feed replay with the map and tower, alongside app-window deadlines and video drops. Each onboard now draws three sector bars in a single layer.

### Receiver and device checks

* Run D on eligible phone and Android TV HEVC replays, then use C for actual manual and Director requests. Confirm programme audio, ongoing main motion and one decoder through each edit. A synthetic test or an app submission cannot confirm physical display and sound.
* For authorized secure playback, test a published live window and replay. Check native sample reuse, encrypted delivery and continuity on the secure output. Never submit protected samples to the clear recovery adapter.
* Repeat on paired GrandVisor Cast with a low-memory receiver. Stage exact audio, initialization and video resources within the receiver budget. Require an advancing receiver clock and continuous programme output.
* For Google Cast test the baked sender and the custom hosted receiver separately. The latter draws on each video callback with redundant animation work coalesced. It requires a separate web deployment. A standalone CAF player exposes no MediaCodec queue. Keep standalone protected Google Cast deferred.

## Production checks after build 173

The regular camera picker and Smart Director use the same playback owner. No diagnostic setting is needed to use recovery. For a controlled measurement, use the Camera timing checks below. The new fourth option **D · Cold camera** chooses up to eight missing masters in the current clear replay. It does no trial-specific preparation. It requires the selected lane's own new master, variant playlist, initialization and media requests, starting from a confirmed master miss. A metadata hit, shared download, wrong lane, missing receipt or intervening preparation disqualifies the cold result. This measures a camera absent from the app cache. The connection and CDN may already be warm.

### What to check in the recording

* Follow the same edit ID from the manual choice or Director detection to the second advancing composition. Check `A7_PRIOR`, `A7_PROGRESSIVE_PROBE` and `GB_CLEAR_NATIVE_FRAGMENT`. The indexed path can reconstruct during transfer and reuse validated output. It still requires exact completion before publication. A progressive successor can use a separately verified, contiguous previous group. It cannot supply missing reference pictures.
* For eligible 50 fps adaptive clear HEVC, check `A7_CATCH_UP`. `COMMITTED` permits a decode attempt. `QUEUE_REPLACED` records how many matching, unreleased frames the adapter actually exchanged and the media time gained before the regular reconstruction boundary. `QUEUE_RETAINED` preserves the incumbent on a late or invalid exchange. Neither event establishes on-screen motion. Check the actual swap and subsequent advancing frame. The regular cut stays available when admission fails.
* No application frame can recall an image released to a Surface or held by Media3. Check the original programme picture and sound during a pending edit, after removing a camera and after a seek. Stop if the decoder count increases, programme audio stalls, or old pictures reappear after a replacement. Run tests with the map and tower active on TV.
* Live and secure paths stage only authorized, published data. Protected HLS and DASH reuse validated native preparation and keep encrypted samples and secure output under the existing playback owner. GrandVisor Cast prepares the aligned receiver transition and rechecks its deadline. Google Cast can benefit from local reconstruction for sender-composed video. Receiver-owned output uses its supported transitions. Report receiver motion separately. Do not infer it from sender timings or treat a secure path as a clear codec queue.
* Run `bash tools/a7-queue/run.sh` for the controlled two- and nine-tile host check. The fixture compares decoded main pictures and tests queue ownership. It has no network, Android hardware or audio sink. Use device reports for the under-700-ms goal.

## Real-feed checks

On a phone or Android TV, enable diagnostic recording and open **Layout → Diagnostics → Show advanced diagnostics → Camera timing**. Use your own authorized F1 session. For A, B and D, select a clear 50 fps HEVC replay at 1×, one audible main feed and single decoder mode. Enable camera preparation through buffered video. Turn Smart Director off. Remove individual quality overrides on the test onboards. Start each run from the same replay position with similar device temperature and network conditions. The tests randomize the cameras. Record the identity and phase of each pick when comparing runs.

| Check | What happens | What counts |
| --- | --- | --- |
| A · Prepared video | Prepare the selected camera's compressed media before opening the ordinary picker. Try up to eight different onboards without a second decoder. | Require pre-existing readiness and a completed incoming cache read. A late preparation or a different media window does not qualify. Compare choice-to-motion and preparation-through-motion. |
| B · Fresh video with metadata ready | Prepare the authorized master, playlist and initialization. Request video on demand. | Require missing video at activation and a matching foreground transfer after Apply. A resident body, a missing master or a programme download cannot earn this result. |
| C · Observe manual and Director adds | Start observation, then add onboards normally or turn on Smart Director. Repeat across battles, predicted and confirmed passes, pits and close/re-add sequences. Stop and save or let observation finish after 30 additions. | Measure manual choice or uniquely matched Director detection through confirmed advancing composition. Single fresh additions, batches, prepared cameras, installed reveals and unknown origins stay separate in the export. C's on-screen overall timing includes all verified categories. Use the fresh category in the export to evaluate the production target. |

The two original buttons still test forced indexed and ordinary unprepared playback. Run them separately to include cold master requests. On the same phone, repeat at the build 172 replay position near lap 16. Include driver 43 with driver 23, a pit sequence, two additions into a grid of eight, and two rapid manual closes while an automatic quality increase is pending. Check that a surviving programme stays at its selected source size, remains audible and never blinks. A failed camera must leave the incumbent scene intact.

The threshold is strictly below 700 ms. Report attempts, missing confirmations, median, p95, successes below 700 ms and below one second. Include unsuccessful attempts in the denominator. Check unchanged player, one decoder, advancing programme audio, no new audio or decoder faults and no observed composition gap over 100 ms. EGL submission and sink counters cannot prove physical output. Watch the display and listen during each run. A timing result from an already prepared camera cannot close the fresh-add target.

Export diagnostics after each route. Run `python3 scripts/a7_camera_evidence.py capture.zip` with every segment of one recording. The `experiments` section deduplicates rotated checkpoints. Each includes attempted picks and measured preparation. A recording that ends mid-run can be incomplete. Check `directorEndedEvents` and `directorCoverage` for missed events that never triggered an edit.

### Playback ownership

| Output | Change and validation boundary |
| --- | --- |
| Clear replay on phone and native TV | Reuse exact authorized inputs for the incoming media window. Overlap eligible map and media reads. Verify the map before publishing bytes. Stage the previous-keyframe proof while arming the ordinary cut. A spare verified cut stays available in the same parent. Observe decoder reserve, main audio and thermal limits. Constrained devices can decline speculative work. |
| Live and authorized protected playback | Resolve independently selected HLS and DASH inputs concurrently within the worker budget. Confirm common timing and keep secure samples, licenses and output on their authorized paths. Test C where the owner exposes additions. No request for unpublished media or clear reconstruction of protected pictures. |
| GrandVisor Cast | Exercise a manual resize and Director pair on the paired receiver. Check the programme grant, common moving timeline, audio, decoder reuse without flush and receiver confirmation. Test the receiver separately for live, replay and protected content. |
| Google Cast | A confirmed sender-composed session can use bounded preparation. Validate programme continuity on the receiver. Sender timing cannot establish receiver latency. Receiver-owned playback retains its available controls and secure boundaries. Standalone protected Chromecast remains deferred. |

When the decoder cannot safely catch up, keep the normal cut. Never skip required reference pictures or claim a receiver latency based on a sender's EGL callbacks. For a mismatched future discontinuity, try one eligible alternate unpinned onboard rendition and revalidate. If still incompatible, leave the programme playing and temporarily suppress the failing offer for automatic requests. A different session, network, playback epoch or quality invalidates the suppression.

## How to compare the paths

Use **Advanced diagnostics** with recording on, Smart Director off and one audible clear 50 fps HEVC replay playing at 1× in Single Decoder mode. Choose a replay with at least eight distinct available onboards without individual quality overrides. Leave the controls alone during each run. Reopen the race at the same position before the second run. The comparison keeps the programme on screen and adds up to **eight** onboards, for nine feeds at full size. Each group of four choices samples all four parts of the measured interval in random order when queue timing is available.

1. **Test previous keyframe catch-up** selects indexed delivery and diagnostic renderer pacing. This tests whether the earlier entry can be recovered at all.
2. **Compare ordinary feed additions** uses ordinary delivery, pacing, camera quality, reserve and fallback policy. This tests what the player can deliver outside the forced indexed path.
3. Turn on Smart Director separately. Reproduce concurrent pit stops, a pair waiting behind other cuts, an immediate return after a close and a manual camera change. Compare event detection, request, first frame, first joint display and retirement separately. Check that the programme and any user-selected feeds stay visible and audible as chosen.

The check rejects hidden incumbents. A proven, harmless failed preflight stays in the attempt count and the next camera may proceed only on an unchanged healthy owner, membership and installed image. Changes of owner, decoder count, programme, audio, route, seek epoch or network invalidate the run. Reopen the race if the check stops. The previous hidden camera pool and its capacity test are retired. An explicit selection can start at a smaller visible rendition.

### How to read the evidence

Run `python3 scripts/a7_camera_evidence.py <log-or-zip>` locally. In `freshChoiceToMotionMs`, compare INDEXED and PRODUCTION separately for phone, TV and sender. `fromChoiceMs` includes the picker-to-Apply interval and the time from Apply through the second verified moving picture. The older `confirmedMs` for the picker remains Apply-based. `trialsByMode` counts attempts, early swaps and thresholds, with old exports under LEGACY. Preserve failed attempts and the denominator.

Count only verified FRESH_NETWORK downloads for the new lane and require continuous playback for the 700 ms and 1,000 ms targets. Prepared cameras, hidden reveals, unverified reads, closures and Director batches are separate populations. An early swap alone does not establish a subsecond result. A fast normal cut alone cannot establish reconstruction. Review A7_TRIAL, A7_PHONE_RESULT, A7_PHONE_SPAN, A7_CATCH_UP, A7_CATCH_RESULT and A7_CATCH_SUMMARY. Compare cold masters and metadata hits separately.

## Responses to build 171

| Check | Implementation and remaining test |
| --- | --- |
| 1. Replay boundary | Compare duration, initialization, gaps and period changes relative to the active position before admitting a camera. Segment 421 is a regression fixture. A mismatch far ahead can defer that camera during a handoff. A fixed start checks its opening period and checks every future segment on demand, so an unrelated gap cannot block a playable start. Test both sides of a seek and confirm the programme stays up. |
| 2. Close and immediate return | Prefer an authorized installed source. Cancel obsolete cleanup only before it owns the cut. Check a 160 ms return and a competing claim. |
| 3. Director scheduling | Age waiting pairs, prioritize immediate reveals and incidents, batch ready pit arrivals and avoid repeated dwell. Check 30/27, 5/51 and a cold pit entrant. Track detection-to-display time. |
| 4. Camera quality | Preserve installed sizes and programme quality. Use the small initial rendition for eligible incoming cameras, including metadata-only hits. Compact only unpinned inherited onboards when necessary. Exercise the recorded four-to-five and four-to-eight source shapes. Codec and parameter-set validation still decide. |
| 5. Pause and rewind | Retain the region around a paused cursor for a bounded interval without authorizing new reads from that paused position. Verify group 384 survives a distant reload and retention expires. |
| 6. Prior entry and late claims | Overlap a bounded read with the selected successor, recognize a contiguous unreleased renderer picture and disarm a consumed target only before claim. Check eligibility in both comparison modes and ordinary Director edits. |
| 7. Background cameras | Verify no hidden roster or automatic full-grid decode starts at idle. Check deliberate picker requests, visible low-resolution arrivals and immediate undo separately. |
| 8. Timing tower | Use bounded primitive storage for exact widths with collision handling. Compare missed frames with identical map and tower scenes on phone and TV. |
| 9. Route checks | Repeat the tests by playback owner in the table below. Record secure, live and receiver-only limitations without substituting sender performance for output performance. |

## Changes after build 168

On the SM-S908E, four diagnostic edits took 948, 785, 5,447 and 2,001 ms. The 785 ms Lawson result lacked a linked receipt. Leave that sample unverified. The log contained no ordinary Director execution.

* When Lawson appears early at 2,181,200 ms, the normal 2,183,040 ms queue boundary remains reserved. Albon can still use 2,184,960 or 2,186,880 ms in group 379, subject to both indexes, the renderer watermark, the pinned bytes and a successful queue claim. A verified seek can rebase the floor. An early swap provides no permission to seek across unverified samples.
* A foreground receipt carries request identity through a flight or cache hit within the edit. It grants no cache priority or extra lifetime. Missed header work receives one bounded retry per camera, up to four extra attempts on phone or one on TV. Reopening a race starts a new sweep. The metadata pass transfers no camera media.
* Eligible manual and Smart Director changes add one visible onboard, or a Director pair through ten total feeds with sustained output and at least 12 seconds of reserve above eight, while keeping the same programme, retained source sizes and one owned, hardware-decoded clear replay at 50 fps and 1×. Ordinary recovery requires 8 seconds buffered, a healthy decoder, cool device, an indexed parent and no hidden expansion or renderer change. The optional prior transfer needs 12 seconds buffered. Keep the normal cut for ineligible edits. Recording is optional for ordinary use.
* Rust checks all tile headers and the entire closed sequence before overriding a conservative container dependency flag on a hidden TRAIL_N. A POC state change or a missing reference rejects recovery. The accepted plan reports aggregate counts by dependency flag. A PREPARED mask describes the longest hypothetical prefix. Only COMMITTED reports how many pictures were actually omitted.
* A synthetic eight-tile HEVC test marked all samples depended-on. Prefixes of 82 and 43 pictures retained 28 and 15. All 646 checked pictures matched the software reference. With 160 ms of reserve, 15 pictures fit the 195.5 fps budget. At 260.66 fps, 28 still require more than 160 ms. The original export lacks per-picture flags. Neither the exact cause of that recording's zero skips nor lower device latency has been demonstrated.
* Playback and catalogue no longer share an animated entry frame. Prepare the ordinary media client during authentication without opening a connection. In A2_PROVIDER_REQUEST, connectIncludingTlsUs includes TLS time. A negative duration means no measured interval. Measure login, first rendered video, first audible programme, UI deadlines and physical motion separately.

### Release checks

Run the same seek on phone and TV. For each output, alternate manual and automatic single additions with comparable keyframe phases, then repeat the Lawson → Albon pair without waiting for the original boundary. Keep map and tower on, open the picker, scroll, seek back across the early cut, and background and restore the player. Record both devices for Cast. Repeat on clear and licensed protected playback with live and replay sources wherever the route supports them. Record unsupported combinations separately.

Report fresh, resident and unverified cohorts with sample counts, median, p95, and counts strictly below 700 and 1,000 ms. Use second moving pictures for timing. Compare UI windows with the 1,369/3,435 missed deadlines and startup with 2,721/1,672 ms in build 168. Reject an edit for any additional video decoder, missing or late audio, unintended drop, stale mapping, stall or incorrect driver. Require programme audio and motion on the actual output. No fixture or sender result can close those checks.

## Build 167 and the next comparison

The SM-S908E recorded four fresh 50 fps clear HEVC additions with one player and one video decoder. The callback and continuity checks passed during the four interactions. An earlier session output break remains separate. Every camera still needed its master playlist on Apply. No early replacement committed.

| Incoming camera | First video request (ms) | Armed (ms) | Confirmed (ms) | Why the experiment did not advance the cut |
| --- | ---: | ---: | ---: | --- |
| Albon | 499 | 757 | 1,895 | Progressive delivery left no complete previous GOP for analysis. |
| Gasly | 877 | 1,060 | 5,259 | The preceding progressive resource offered no internal queue cuts. The replacement lacked the preceding parent. |
| Russell | 687 | 860 | 1,804 | Rust rejected the previous GOP. This log lacks the internal failure code. |
| Sainz | 900 | 1,480 | 2,603 | The preceding parent was unavailable. The nearer cut was only 681 ms away at intent. |

At Gasly's observed position of 2,114,409 ms the next parent was 5,271 ms away. Preserving its predecessor's index lets the selector consider a point 1,431 ms away. The 3,840 ms difference is an opportunity in the queue. It still requires the new media, decode proof and a timely queue claim.

### What runs during ordinary playback

* An idle, healthy clear replay can prepare authorized manifest and initialization information. It rotates through up to 22 phone cameras with two workers or five TV cameras with one. A pass has a 45 s cooldown. The roster is independent of test choices. No onboard video is downloaded by this pass. Network, entitlement, expiry, memory, thermal and programme checks still apply.
* For one new lane, preserve the complete index when the incumbent has internal entry points, 12 s of buffered programme and enough time for the measured transfer plus safety margins. Keep the progressive path available when time is short. Every actual cut still requires independent validation of the candidate and the active queue.
* The paired receiver checks more than one aligned video and programme-audio edge within the existing 1.92 s limit. Skip audio already submitted to the sink. Keep the 2 s programme reserve after the cut and decline timeline gaps.

## Why a previous keyframe can help

A 50 fps replay may have 96 pictures between closed entries. A prepared group often includes the entry that has already passed. The normal replacement still claims its unread entry. The loader reads the preceding complete GOP from that exact lease or from an already retained previous parent. When the cut is at the start of a parent, the loader may overlap one additional 270p read for the selected camera after Apply. The preceding programme and all other lanes must already be resident. It requires 12 s of reserve, a cool device, no active programme transfer and a relevant cut. After the successor is pinned, its preparation worker can spend up to 120 ms of verified slack finishing this exact overlap plus up to 85 ms for cache-only composition. It checks the clock, read position, programme and thermal reserve again. The Media3 loader never waits on the prior network request. For a pair at most one missing prior lane may be fetched. Two entirely cold prior lanes use the normal safe cut. Check A7_PRIOR for admission and result. The Rust checker validates timing, sample and tile layout, IDR policy, POC, short-term reference dependencies and each picture's discardability. It can clear the discard-prior-output flag only on a private copy of a verified IDR and validates the result. Ambiguous dependencies require decoding. The fallback bytes remain unchanged. RUST_REJECT reports structural information without exposing media. The test paces input toward 300 ms ahead of playback under recent healthy renderer callbacks. It can count newly decoded frames already available when Media3 requests input, even if Media3 still holds an output.

Only a single clear hardware video adapter may take the bridge. It observes the ordered codec inputs and a bounded FIFO of immediately available decoded outputs. There are no copied output pixels or extra players. The playback clock, audible programme and sink stay on their current path. Recovery requires at least eight consecutive decoded outputs still in reserve, an intact decode prefix, enough lead and estimated burst headroom, configuration and surface ownership, and a normal replacement already claimed and opened. It does not wait for the reserve to fill. A supported device rate is only an estimate. If admission fails it keeps feeding the ordinary stream. Submission of a new IDR resets decoder references and cannot be undone. Do not allow a speculative switch after output ownership, temperature or playback health changes.

The decoder processes the necessary hidden reference chain and receives a one-for-one replacement until the scheduled IDR. Hidden outputs never enter the visible receipt path. Early metadata needs both a submitted input and an actual output at the exact timestamp. The scene fence still requires a matching EGL swap. A seek into that interval must restore from the normal queue boundary. The test logs the original cut, retained and skipped counts, decoded reserve, first output and early or normal swap.

## Playback owners and remaining proof

| Owner | Behavior and required validation |
| --- | --- |
| Local Android phone and TV, clear replay | Eligible manual and Director additions plus the controlled comparison. Fixed-decoder TCL owners retain the normal cut. Verify the main picture and sound, output continuity, 1 video decoder, no releases, no rebuffer and no output breaks. Repeat on TCL with the map and tower. Check seeking and background recovery separately. |
| Clear sender-composed Cast | When the app still owns the qualified decoder, the app can measure sender output. Compare TV motion against the receiver clock separately. |
| Paired GrandVisor Cast | The receiver owns its Media3 period cuts. Prepare authorized video and audio in parallel within memory limits. Retain the programme on an unsafe automatic edit. Verify CAST_CAMERA_PREPARE, CAST_REPLAY_QUEUED_CUT and CAST_CAMERA_RETAIN on the receiver. No previous-IDR reconstruction here. |
| Receiver-owned Google Cast | The platform does not expose its decoder queue to this app. Use existing supported cuts. No local preview or sender timing qualifies the receiver. |
| Protected playback, including protected Cast | Keep licensed playback and secure output. No encrypted samples enter the clear proof, replay cache or injection path. Use eligible preflight and existing secure transitions. Hidden reconstruction remains open. |
| Live | Only published windows can be prepared. The archived GOP experiment is ineligible. Repeat live, protected and Cast checks separately for each playback owner. |

## Fixture evidence and limitations

Using identical simulated queues, the build 171 adapter admitted 432 of 5,472 cases. The updated adapter admitted 518, retaining every previous admission. All 49,728 visible frames in the updated admissions matched the uninterrupted software reference. The other 4,954 cases preserved the original packet bytes and timestamps. The additional 86 cases depend on the renderer still holding a contiguous decoded frame. After release it provides no reserve.

A second sweep added the eighth onboard to seven and a programme, using nine distinct generated 256 × 128 clips in a 3 × 3 picture. The same 518 queue configurations qualified and all 49,728 frames matched. This exercises the reference chain and actual encoded picture switch with synthetic inputs at assumed throughput. Its timing does not measure the network, the hardware decoder or a television. The checked-in layout regression separately uses the 960 × 544 cells from build 171 and a 1920 × 1080 programme.


A generated 1920 × 2176 eight-tile stream passed the production split, Rust plan and Kotlin validation for three ordinary pieces and three with the prior-output flag changed. This reproduces a possible incompatibility. The original Russell bitstream was not in the log.

A separate generated two-tile test swept 5,472 combinations of synthetic output availability, assumed rate, API behavior and decode position. The adapter admitted 432, and all 41,472 visible frame hashes matched. The other 5,040 retained the original sample sequence. With an identical late-arriving request in 304 simulated queues, the build 167 adapter approved zero and the updated adapter approved 52. All 4,992 decoded pictures in those 52 cases matched. These are decoder logic checks. They provide no device latency or frequency estimate.

## Stop conditions

Any programme stall, incorrect camera, failed seek, audio break, new video decoder or thermal regression disqualifies the result. If no early swap is seen, inspect the rejection counters before changing policy. Do not weaken the reserve, reference or authorization checks to increase coverage. Target at least 100 fresh samples per device and route before making a percentile claim. Report network preparation separately from presentation time.

## Longer build 168 session and regression checks

The second Samsung session spans eleven rotated files. Exclude the earlier diagnostic capture and the repeated context headers. Of 150 completed events, 107 showed all requested cameras together at least once. Three further pit observations ended in a discontinuity. Complete sets were observed for 48/80 battle pairs, 30/38 confirmed passes, 7/8 close battles, 16/18 pit stops, 4/4 pit exits and 2/2 incidents. These are app window observations. They do not establish panel scanout or full-event coverage.

Of the detailed Director records, one absent camera reached confirmed motion in 40 of 58 attempts with a median of 1,870.8 ms among successes. Only one of those 40 took under 700 ms. The 61 completed edits with no incoming camera took a median 38.1 ms. Keep these populations separate. Absence from the installed atlas cannot establish a network download. The export had 175 result summaries and 174 detailed records.

| Failure pattern | Change and check |
| --- | --- |
| 35 deferred retirements and nine failed preflights on smaller selections | Keep exact installed sizes for surviving cameras on the same owner. Preserve the programme and manual overrides. After a cold restart, try the requested size first. If the coded picture fails to fit, try lower advertised sizes only for eligible inherited onboards. An unsuccessful preflight with an intact owner must allow later pit exits. |
| 15 rejected five- or six-camera drafts | A 3 × 3 programme with three 2 × 2 onboards and one or two single cells can need a 5 × 5 output. Use the 32-cell limit on the actual grid. Try larger blocks first for equal cell sizes. Keep source identity, tile order within each source, device admission and secure playback checks. |
| Seven native rejections on nine-camera edits | Account for retained output slices and reusable input descriptors separately in the bounded mixed case. Keep the aggregate output size, segment duration and input limits. Synthetic 5, 6 and 9 camera direct and progressive fixtures matched for 8,928 individual visible source frames including timestamps. |
| Paused Director edit immediately before the target picture | Release any rejected composition. Defer local fallback loads while paused. Wake only the selected, unchanged ordinary source after play. Test offline, reconnect and resume plus replacing the item before resume. |
| Competing events | Complete a partially visible pair before opening another contest at equal priority. A maximum of two related recent passes at equal readiness can share a cut. Check that one cold sibling does not delay a ready event. |
| 14,424 of 40,634 app frames over deadline | Split the speed and gear redraw from stable row text, pool per-tower measurements and reduce badge allocations. Repeat identical map, tower and Director windows on physical phone and TV. |

Run scripts/a7_camera_evidence.py on a single capture. Compare directorEndedEvents with directorCoverage. The first counts complete event windows, including cameras already shown. The second counts discrete camera requests and submissions. Interrupted events have their own count. The automation cannot certify sound, display continuity or end-to-end latency on a physical receiver.
