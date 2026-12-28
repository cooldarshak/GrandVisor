# A7 previous keyframe experiment

## Scope

The new test opts in for one run. Ordinary edits continue to use the existing queue. AVC is unchanged. Start diagnostics recording, turn Smart Director off, and play one audible clear HEVC race replay at 1× in Single Decoder mode. Under advanced diagnostics, choose **Test previous keyframe catch-up**. Leave the picker alone. The app requests up to four random onboards without the preview step. The onboards remain selected. Reopen the race before repeating. Keep the original **Check A7 with real onboards** for a separate comparison with prepared promotion.

A deadline is measured from Apply through the second verified moving picture, including camera preparation. Look for A7_PHONE_RESULT, A7_PHONE_SPAN, A7_CATCH_UP, A7_CATCH_RESULT and A7_CATCH_SUMMARY. The first two records provide independent category and continuity checks. Count FRESH_NETWORK only when a new input actually transferred after Apply. Report the count under 700 ms with continuity against all attempts, all eligible fresh attempts, and successful early swaps separately. Keep declined, interrupted, unconfirmed and ordinary cuts in the report. A fast normal cut alone cannot establish recovery.

## Why a previous keyframe can help

A 50 fps replay may have 96 pictures between closed entries. A prepared group often includes the entry that has already passed. The normal replacement still claims its unread entry. The experiment reads the preceding complete GOP from that exact lease or from an already retained previous parent. No stale group is downloaded just for the experiment. The Rust checker validates timing, sample and tile layout, IDR policy, POC, short-term reference dependencies and each picture's discardability. A histogram or B-picture flag cannot establish eligibility.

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

## Stop conditions

Any programme stall, incorrect camera, failed seek, audio break, new video decoder or thermal regression disqualifies the result. If no early swap is seen, inspect the rejection counters before changing policy. Do not weaken the reserve, reference or authorization checks to increase coverage. Target at least 100 fresh samples per device and route before making a percentile claim. Report network preparation separately from presentation time.
