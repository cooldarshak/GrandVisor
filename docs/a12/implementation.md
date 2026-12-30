# Camera delivery after build 194

The comparison baseline is commit 0763566. The plan was added in 407f4cb.
This is the measurement and candidate phase of [A12](../A12.md).
No physical qualification is recorded by this change.

## Running a sweep

1. Sign in and play one entitled main programme at 1× with sound in single decoder mode. Connect the intended receiver before starting a Cast run.
2. Open Layout → Diagnostics → Show advanced diagnostics → Camera timing. Select **Run all A12 experiments**. The default schedule includes comparison arms. E3 closes and reopens an eligible local default programme. A receiver stays connected. Quick check is a diagnostic run. Qualification can take many hours and consume substantial data.
3. Stop from the player strip if needed. Resume on the original programme, build and output. The saved run retains earlier failures. Use **Run failed or missing cases** to revisit gaps.
4. When a sweep finishes or is stopped, the app automatically writes one verified ZIP to `Download/Pitwall/` alongside the playback logs. It includes the saved rounds for this sweep. Results → Export remains available for sharing or retrying a failed save. Keep the ZIP for each build. For independent analysis use `python3 scripts/a11_qualification.py --a12 PATH.zip`.

## Production paths

- Manual choices and Director detections share the authorised preparation broker. Director event membership is separate from display ownership. The chaser keeps its pairing through its actual one-minute viewing hold. A matching pass can open the new chaser. A temporary playback stall does not reset the detector. Epoch changes still reset it.
- On Android-owned clear replay, only an eligible archive can use the entry, queue, progressive, reuse and admission trial switches. Compatible compressed inputs and the previous group stay subject to the existing authorization, renderer frontier, memory and thermal checks. The staged layout remains private until bound. No test can withdraw codec-owned input.
- Live and protected owners use a bounded manifest handoff with exact request and authority checks. Static replay accepts a finite HLS playlist or a single-period static DASH index. Unsupported manifests use normal capture. A live window must still be published. Neither a playlist nor an initialization segment proves resident video. Secure samples and licence handling stay with the existing owner.
- The acquisition comparison uses measured transfer time and playback headroom. The TV limit remains one speculative worker. A diagnostic jitter arm delays only candidate work. No network type selects a policy.
- Android TV and mobile share the controller. A paired receiver retains authenticated owner and load checks. Google Cast requires the matching receiver package. Receipts include elapsed intervals on the receiver clock. Sender round trips include message scheduling and transport. A late reply alone cannot establish a late picture. Receiver submission, local texture submission, sink advance and physical display or audible output remain distinct.
- The Rust coordinator receives immutable numeric snapshots, forecasts and outcomes through a versioned JNI call on a bounded worker. It runs in shadow. One production publisher retains authority. The experiment selector captures the owner and generation, checks eligibility and rolls back on termination. A12 requires physical comparisons before transferring production scheduling authority.

## Review against A11

See [the thirteen build 193 actions](../a11/after-193.md). This revision extends actions 1 and 13 with per-owner clocks, per-lane receipts and an offline coverage ledger. Actions 2–5 now distinguish acquisition, event retention and publication. Actions 6–10 retain the prior archive machinery and expose independent comparison arms. Actions 11–12 add startup observations and allow a stable sender-owned clear output to use the existing quality recovery transaction. A remote decoder cannot be controlled through the sender's MediaCodec queue.

## Outstanding evidence and decisions

E1–E6 need authenticated programme runs. Open cells include unavailable offers, unknown media history, unsafe queue ownership, missing receiver clocks, missing display or audio evidence, unavailable controls and interruption. An in-app programme reopen leaves a warm app process. Cold launch, real network transitions, provider timing, physical TV performance, receiver firmware, protected display, prolonged playback and all mandatory strata require separate physical evidence. No signed build, fast sample, generated video or aggregate median proves the strict 700 ms limit. Treat experimental candidate choices as reversible until measurements support enabling them.

## Reading the build 195 exports offline

Run `python3 scripts/a11_qualification.py --a12 first.zip second.zip` to check multiple exports. Compare the same build, owner, controller, operation, protection, timeline and feed count. Injected events are separate from ordinary observations. The runner's picker operations are scripted.

The `history` field separates a refetch, a prepared camera, a moving camera, preparation before intent and a network request with unknown history. `UNSEEN_IN_EPOCH` requires an A7 cold camera receipt, unseen body history and zero recorded preparation. It still leaves the offer, licence, connection and final adoption chain open. A network request alone cannot establish that a camera was genuinely cold.

For eligible single additions, `videoStages` reports intent to read, read to dispatch, dispatch to first body byte and first body byte to confirmed motion. All four intervals use one request, selected by earliest body arrival among completed incoming video reads with usable timestamps. The read index refers to the original zero-based attempt array of reads. Transport offsets have millisecond precision. The last interval can overlap other transfers, reconstruction and rendering. These are diagnostic intervals, not proof that the decoder consumed that request. Missing stages are excluded from the corresponding distribution. Receiver round trips remain separate.

## Automatic comparisons after build 195

E4 runs the matched picker and injected Director pair under both baseline and acquisition. Both use the same selected driver and, on a local replay, the same seek anchor. Natural Director observation remains separate. Check realised position, media history and quality before comparing times.

E5 now rotates baseline, admission and reuse over a four-step sequence. Each block starts on the main programme, adds three cameras, adds a fourth, replaces one and returns to main only. The driver ordering is seeded per round across paths. A missing setup leaves the dependent step open. The original 1–10 feed network and resident sweeps still run. A single explicitly selected path still runs by itself.

The acquisition path requires local or sender-owned delivery. Admission and reuse require a local clear archive with control over the video graph. A remote or protected owner that cannot support a comparison reports that limitation. No arm forces a second decoder or changes ordinary playback policy. Having a scheduled case proves neither that its optimisation was used nor that the result met the deadline.

## Programme refill and retention after build 196

A waiting Director request can resume when the final programme read closes. The notification grants no permission to read. The sender rechecks the epoch, programme, account, network, output, recent demand, current assignment and normal admission checks. The waiter expires after five seconds, can be replaced on a fresh observation and is cancelled on reset. This applies to shared Director preparation, including published windows where the app owns acquisition. A receiver that owns its own transport still controls that transport.

For finite clear HEVC replay, an installed advancing main-only graph can identify retired cache entries. Under pressure the cache can replace up to four unreserved camera copies with a requested programme parent. The owner hint expires after 750 ms. The cache retains its byte and slot limits. A visible multi-camera layout, optional read, stale clock, active copy, reservation or unverified owner cannot grant this exception. The diagnostic eviction reason is RETIRED_ONBOARD. Secure sessions, live streams and opaque receivers do not expose these replay bodies.

The motivating phone log had programme-read gaps of roughly 84 and 66 ms during a Director wait and a bypassed 3,977,107-byte programme body at group 425. These are historical observations. Compare detection-to-read delay and repeated programme requests on a fresh run before attributing a speedup to these changes.

## After build 199

The [reclassified phone evidence](build-196.md) separates a new upstream request from the way its result was consumed. A transfer started by the same edit can be joined internally. The app and offline report separate incoming lane joins, body reuse and fully cold chains. Legacy exports missing lane identities can remain unverified. Sender preparation cannot establish a receiver's residency. E3 suspends idle header work during scripted cold selection and samples available clear replay inputs without clearing caches. E4 saves the paired driver and playhead across resume and records unpaired arms when equivalence cannot be established.

| Playback owner | Applicable change | Evidence still required |
|---|---|---|
| Clear local HEVC replay | On eligible two-feed edits, begin the missing exact programme parent after the selected camera reserves its request. Existing init verification, resource ceilings and renderer ownership still apply. | Match both reads to one parent, measure ready time, verify the main programme and check fallback under pressure. |
| Phone and TV live, authorized protected rolling or manifest replay | Reuse fresh, single-use manifest probes across overlapping requests. A failed completed lookup no longer blocks the entire 2.5 second window. | Confirm same manifest, representation, window, network and credentials. Confirm secure output and timing on the owner. |
| GrandVisor Cast and Google Cast | Apply the same manifest rules where the sender or paired atlas owns preparation. Keep receiver timing separate from sender estimates on handoff. | Receiver-owned reads and presentation require receiver instrumentation. A sender cannot modify the receiver decoder queue. |

The overlap needs spare measured capacity, an advancing programme and an exact known quality. Constrained devices including Android TV keep the ordinary scheduling path. No route creates an extra decoder. No renderer or DRM enforcement check is relaxed. Validate all 24 owner, timeline and protection cells separately. Treat unsupported or absent evidence as open.
