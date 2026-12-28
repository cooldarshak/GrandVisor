# A7 previous keyframe experiment

## Scope

The new test opts in for one run. Ordinary edits continue to use the existing queue. AVC is unchanged. Start diagnostics recording, turn Smart Director off, and play one audible clear HEVC race replay at 1× in Single Decoder mode. Under advanced diagnostics, choose **Test previous keyframe catch-up**. Leave the picker alone. The app requests up to four random onboards without the preview step. The onboards remain selected. Reopen the race before repeating. Keep the original **Check A7 with real onboards** for a separate comparison with prepared promotion.

A deadline is measured from Apply through the second verified moving picture, including camera preparation. Look for A7_PHONE_RESULT, A7_PHONE_SPAN, A7_CATCH_UP, A7_CATCH_RESULT and A7_CATCH_SUMMARY. The first two records provide independent category and continuity checks. Count FRESH_NETWORK only when the incoming video actually transferred after Apply. Report strictly under 1,000 ms and strictly under 700 ms with continuity against all attempts, all eligible fresh attempts, and successful early swaps separately. A7_CATCH_SUMMARY.recoveredUnder1000 also requires a confirmed swap before the normal boundary. Compare the cold master and metadata-only groups separately. Run `python3 scripts/a7_camera_evidence.py <log-or-zip>` locally. Keep declined, interrupted, unconfirmed and ordinary cuts in the report. A fast normal cut alone cannot establish recovery.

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

* An idle, healthy, unmetered clear replay can prepare authorized manifest and initialization information. It rotates through up to 22 phone cameras with two workers or five TV cameras with one. A pass has a 45 s cooldown. The roster is independent of test choices. No onboard video is downloaded by this pass. Network, entitlement, expiry, memory, thermal and programme checks still apply.
* For one new lane, preserve the complete index when the incumbent has internal entry points, 12 s of buffered programme and enough time for the measured transfer plus safety margins. Keep the progressive path available when time is short. Every actual cut still requires independent validation of the candidate and the active queue.
* The paired receiver checks more than one aligned video and programme-audio edge within the existing 1.92 s limit. Skip audio already submitted to the sink. Keep the 2 s programme reserve after the cut and decline timeline gaps.

## Why a previous keyframe can help

A 50 fps replay may have 96 pictures between closed entries. A prepared group often includes the entry that has already passed. The normal replacement still claims its unread entry. The experiment reads the preceding complete GOP from that exact lease or from an already retained previous parent. When the cut is at the start of a parent, the test may overlap one additional 270p read for the selected camera after Apply. The preceding programme and all other lanes must already be resident. It requires 12 s of reserve, a cool device, no active programme transfer and a relevant cut. Once the successor is pinned, the test permits at most one cache-only composition attempt with an 85 ms cancellation budget. It never waits for an outstanding prior read to finish before attempting that composition. Check A7_PRIOR for admission and result. The Rust checker validates timing, sample and tile layout, IDR policy, POC, short-term reference dependencies and each picture's discardability. It can clear the discard-prior-output flag only on a private copy of a verified IDR and validates the result. Ambiguous dependencies require decoding. The fallback bytes remain unchanged. RUST_REJECT reports structural information without exposing media. The test paces input toward 300 ms ahead of playback under recent healthy renderer callbacks. It can count newly decoded frames already available when Media3 requests input, even if Media3 still holds an output.

Only a single clear hardware video adapter may take the bridge. It observes the ordered codec inputs and a bounded FIFO of immediately available decoded outputs. There are no copied output pixels or extra players. The playback clock, audible programme and sink stay on their current path. The trial requires at least eight consecutive decoded outputs still in reserve, an intact decode prefix, enough lead and estimated burst headroom, configuration and surface ownership, and a normal replacement already claimed and opened. It does not wait for the reserve to fill. The reported device rate is an estimate, not a latency guarantee. If admission fails it keeps feeding the ordinary stream. Submission of a new IDR resets decoder references and cannot be undone. This is why this path is restricted to the opt-in test.

The decoder processes the necessary hidden reference chain and receives a one-for-one replacement until the scheduled IDR. Hidden outputs never enter the visible receipt path. Early metadata needs both a submitted input and an actual output at the exact timestamp. The scene fence still requires a matching EGL swap. A seek into that interval must restore from the normal queue boundary. The test logs the original cut, retained and skipped counts, decoded reserve, first output and early or normal swap.

## Playback owners and remaining proof

| Owner | Behavior and required validation |
| --- | --- |
| Local Android phone and TV, clear replay | Opt-in trial on eligible HEVC owners. Verify the main picture and sound, output continuity, 1 video decoder, no releases, no rebuffer and no output breaks. Repeat on TCL with the map and tower. Check seeking and background recovery separately. |
| Clear sender-composed Cast | When the app still owns the qualified decoder, the same trial can measure sender output. Compare TV motion against the receiver clock separately. |
| Paired GrandVisor Cast | The receiver owns its Media3 period cuts. Prepare authorized video and audio in parallel within memory limits. Retain the programme on an unsafe automatic edit. Verify CAST_CAMERA_PREPARE, CAST_REPLAY_QUEUED_CUT and CAST_CAMERA_RETAIN on the receiver. No previous-IDR reconstruction here. |
| Receiver-owned Google Cast | The platform does not expose its decoder queue to this app. Use existing supported cuts. No local preview or sender timing qualifies the receiver. |
| Protected playback, including protected Cast | Keep licensed playback and secure output. No encrypted samples enter the clear proof, replay cache or injection path. Use eligible preflight and existing secure transitions. Hidden reconstruction remains open. |
| Live | Only published windows can be prepared. The archived GOP experiment is ineligible. Repeat live, protected and Cast checks separately for each playback owner. |

## Fixture evidence and limitations

A generated 1920 × 2176 eight-tile stream passed the production split, Rust plan and Kotlin validation for three ordinary pieces and three with the prior-output flag changed. This reproduces a possible incompatibility. The original Russell bitstream was not in the log.

A separate generated two-tile test swept 5,472 combinations of synthetic output availability, assumed rate, API behavior and decode position. The adapter admitted 432, and all 41,472 visible frame hashes matched. The other 5,040 retained the original sample sequence. With an identical late-arriving request in 304 simulated queues, the build 167 adapter approved zero and the updated adapter approved 52. All 4,992 decoded pictures in those 52 cases matched. These are decoder logic checks. They provide no device latency or frequency estimate.

## Stop conditions

Any programme stall, incorrect camera, failed seek, audio break, new video decoder or thermal regression disqualifies the result. If no early swap is seen, inspect the rejection counters before changing policy. Do not weaken the reserve, reference or authorization checks to increase coverage. Target at least 100 fresh samples per device and route before making a percentile claim. Report network preparation separately from presentation time.
