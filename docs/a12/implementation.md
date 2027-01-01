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
- The Android playback owner uses the production Rust policy described below. A separate diagnostic queue compares observations. Neither that queue nor the experiment selector can publish a replacement.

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

## Follow-up to the build 199 clear phone sweep

The SM-S908E quick check contained 165 records at 163 distinct trial indices. The two final ZIPs were equivalent. Match the full incoming lane receipts to the scripted choices. Intents 49, 64 and 182 were strict cold additions at 2735, 1920 and 1105 ms. Intent 162 joined a transfer. Timings are lower bounds from two application submissions. No ordinary human cold pick or natural cold Director session qualified here.

* The diagnostic Director loop previously stopped driving paired-pass and pit scenarios when the first selection was dispatched. On 199 the only matching submissions were 3/5 and 2/3 feeds. Keep driving the same injected event after an owned partial submission within a bounded 15-second window. Preserve the first partial intent, its relative submission time and the original deadline. Do not replay unrelated edits or natural events. Verify the second edit adds the remaining participants without removing earlier ones. This does not change the natural event algorithm.
* Separate decoder and sink observations from app submissions, receiving-owner bounds and complete display receipts. An incomplete display group cannot earn a successful duration. Keep late partial receipts as deadline failures. Check all lane IDs, advancing pairs, codec epochs and atlas generations. The Android exporter stages a deterministic snapshot and reuses an identical published ZIP after content verification. A missing, changed or corrupt file requires a fresh verified publication. An unavailable MediaStore lookup does not prevent saving a new ZIP.
* The 566 ms ready group in intent 182 encountered a generic FORMAT_BARRIER. The old label cannot distinguish a changed format from another codec control notification. Capture the actual control code on new runs. An exact repeated clear raw format within configured bounds can now remain queued in order behind older outputs. Prevent replacement across that marker. Changed formats and unknown controls still drain in order. Compare RESERVE_FORMAT_STAGED, RESERVE_CONTROL, QUEUE_REPLACED and the terminal swap separately. Check renderer motion and sound before attributing a speedup.
* A preceding group just outside the admissible interval can be checked again by the running probe watcher. The existing transfer guards still apply. Two-feed replay can spend up to 140 ms on a locally resident predecessor proof with a retained successor, measured runway and spare capacity. Network wait limits are unchanged.

### Verification by owner

| Owner | Code path | Outstanding checks |
|---|---|---|
| Android phone and TV, clear replay | Shared Director runner and report. Previous group lookup only on eligible HEVC archives. Repeated format handling requires adaptive hardware and configured dimensions. | Check old and new format ordering, thermal load, one decoder and programme audio, including low-memory TV. |
| Android phone and TV, authorized protected replay | Shared runner and receipt checks. Secure decoder buffers remain with their owner. | Verify both requested groups and secure output independently. |
| Android live, either protection | Natural Director observation and evidence tracking. Synthetic replay signals and archive lookback are disabled. | Measure real publication boundaries, live additions and output clocks. |
| GrandVisor Cast and Google Cast | Shared Android sweep and export. Receiver observations stay separate from sender timing. No sender-side codec intervention on remote ownership. | Verify each receiver's supported replay and live paths, including secure output. Handoff and sender acknowledgements do not prove remote presentation. |

No result above enables global coordinator rollout. Physical motion, one decoder, programme continuity and the strict latency target remain release gates.

### Build 199 engineering checklist

The changes below are candidates for comparison. The last column describes the evidence needed on the new build.

| Item | Implemented change | Retest |
|---|---|---|
| Codec control | Retain an identical adaptive raw video notification in order. Record the control code if it blocks. | Intent 182 style cold selection, including true format changes, slow output and stale ownership. |
| Predecessor | Renew only a matching live proof once at claim. Permit one runway recheck and a bounded local proof. | Count unavailable predecessor reasons and lifetime through commit and cancellation. |
| Early request | On 3–6 feed edits with measured spare capacity overlap the selected small camera with metadata. Retain a programme lane. | Compare choice, master, map, first video byte and completion. Do not count joins as cold. |
| Director wait | Preserve an indexed parent when an ordinary edit may miss its first entry. | Check earlier inner entry use against the 7456 ms replay. A safe fallback may still wait. |
| Pair continuity | Keep complete indexed handoffs for multi-input replacements. Reduce hot map overhead during local scene preparation and continue observing partial group publication. | Confirm every participant, sink and video gaps independently, including the 268 ms gap from the prior run. |
| UI and heat | Reduce redundant scheduling in the shared HUD and retained sprite path. Accept the existing 64 ms critical marker interval. | Compare player window deadline misses, GC, actual thermal status and video cadence. |
| Missing group | Retain complete indexable input for multi-camera replacements before proof. Never manufacture an independent picture. | Repeat intent 58 and verify the programme remains available if no candidate is safe. |
| Channel 1012 | Restrict the adaptive period comparison to its guarded timeline and require a replacement to improve alignment. | Compare 540p with actual selected source at later discontinuities. Check fixed and relay modes separately. |
| Presentation | Record scoped TextureView updates and one window commit callback per edit. | Compare app submission, texture update and physical owner evidence separately. A callback is insufficient to certify scanout. |
| Exports | Verify unchanged published files before reuse. | Repeat export, delete or corrupt the file and retry, then resume the same run. |
| Startup | Begin eligible primary text proof during video initialization on high-capacity clear replay. Preserve exact master, playlist and network scope. | Separate PLAY response time from local startup. The prior offer alone took 1392 ms. |
| Natural Director | Separate injected, natural, unknown and picker receipts in the Android report. | Observe live and replay independently. Absence of a natural event stays open. |

The media optimizations require exact local ownership. They do not modify F1 encoding, authorize extra PLAY sessions, expose secure buffers or change a remote receiver's output policy. Paired and standalone receivers need their own evidence. Test programme-first startup with primary audio, position-zero replay and seek, and correlate controller, selection, output owner and protection type across each test.

## Production coordinator after build 201

The Android playback owner holds the current intent in `CameraDecision`. Registration precedes the recording check. A Rust reducer accepts the request and returns its identity, epoch, original signal and fixed deadline. Replacement and timeline invalidation retire the prior generation. A late return is invalid even if the new request selects the same camera. A missing Director detection timestamp falls back to the selection handler for scheduling and does not establish detection latency.

| Operation | Production policy | Platform observations and effects |
| --- | --- | --- |
| Acquisition | Rust sets the slot limit and selects resident, join, read or defer. Rolling HLS and DASH use a shared first-wave mask. | Android validates the media key, offer, cache, resource pressure and grants. No speculative work owns the programme reader. |
| Planning | Rust estimates missing transfer waves and selects the previous or following parent. The deadline forecast can keep an earlier opportunity on an eligible advancing archive. | Android samples the actual player, verifies the queues and can still attempt progressive or previous-picture recovery when the normal forecast has no entry. |
| Replacement | Rust ranks independent entries and their successor. It gates arm, claim, earlier reveal, submission, publication, cancellation and retirement. | Media3 supplies its unread boundary. The reader lock protects object identity, exact leases and the irreversible claim. Only an actual matching callback can publish. |
| GrandVisor Cast | Rust decides replacement priority, remaining preparation time, audio runway and manual readiness. | The receiver uses its own clock and both manifests. A sender acknowledgement cannot prove receiver motion. |
| Google Cast | The sender applies the Android input policy where it owns the media. The web receiver fences stale requests and validates advancing draw receipts. | CAF retains its own buffer and decoder. Deploy the matching receiver separately. The APK cannot replace CAF internals. |

`CameraCoordinator` still collects shadow observations on a bounded worker. Its SHADOW messages describe comparisons only. `CAMERA_DECISION` records the production forecast. A forecast, cached object, publication or first submission alone cannot certify physical motion. The admission, ordering and splice adapters retain a reference path for absent native support or an out-of-contract snapshot. A valid native splice rejection never enters the reference path.

The local archive splice applies only to eligible media. Protected playback retains platform security and entitlement checks. Independent playback, secure owners and remote receivers cannot inherit an Android archive proof. No additional player, decoder or feed is created by these policy calls. Retain cold, resident, joined and injected classifications separately. Confirm delivery using the new APK and receiver against the same F1 programme before closing the physical matrix.

## Follow-up after #203

The A12 comparison now checks driver identity, requested and actual height, map and tower state, media origin, body history and readiness. An unverified row cannot establish the baseline. A missing clock, a wrong duration, a mismatched receiver bound, an incomplete feed pair or an unindexed phase leaves a gap. A later failure remains binding even when a callback repeats. Recovery and journal rotation retain failed outcomes.

The Android coordinator now shares a bounded candidate list between forecast and comparison. The first 28 *feasible* timestamps are kept after the strict media-time fence, including playback rate. Policy 17 implements measured acquisition with a thermal cap. Policy 18 bounds manifest work on the publishing device. These changes do not authorize additional traffic on behalf of a remote decoder.

### Historical coding scope before the checkpoint ledger

Count a work item once when its described mechanism is implemented for the owner that can execute it. Give no fractional credit. This is an engineering checklist, separate from physical qualification. Treat experimental code as implemented only where the item calls for an experiment. Do not extrapolate archive access to protected samples or CAF.

| Checklist | Implemented for the specified scope | Partial or awaiting further integration |
|---|---|---|
| A11 build 193 follow-up | 1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 13 | 3 needs subscriber retention across all compatible owner transitions. 12 needs quality recovery beyond eligible Android-owned outputs. |
| A12 section 07 | 07d bounded reuse, 07g safe queue control investigation | 07a single lifecycle, 07b universal subscription and cancellation, 07c incremental rebase, 07e shared versioned entry plan, 07f proof of prefix use on each capable owner, 07h full measured policy comparison, 07i remaining platform scheduling and receiver integration. |

This table measures two specific lists. It gives no credit for timing results, device acceptance or the remaining whole-branch manual review. The independent review of the 24 playback cells remains open.

### Review follow-up after #204

Policy 19 applies the foreground concurrency cap after the ordinary or measured budget. A busy programme no longer excludes compatible joins on the clear archive owner. New overlap requires one programme transfer, normal speed, an unconstrained device, low thermal pressure and 12 seconds of buffered media. Recheck before starting I/O. A refill racing dispatch waits on the existing release signal inside the worker timeout. This does not extend an intent deadline. The isolated policy tests cannot establish an end-to-end win.

An Android receiver bound requires matching report, intent, timing and A7 identities. Both Android and offline coverage keep owner-specific restoration state, consider the highest checkpoint part and reject contradictory restoration claims on that part. Old exports without a proven new body, missing master and explicit zero preparation cannot contribute to A7 cold controller counts. These changes do not supply physical evidence for any cell.

### Integration checkpoint following #204

This updates the checklist above. Each count covers code and excludes device qualification.

| Item | Implemented mechanism | Remaining limit |
|---|---|---|
| A11 #193 item 3 | CameraInputBroker keeps controller interests separately. ArchiveFragmentFlights lets the initial waiter retire while an authorized subscriber remains. PublishedReadPool moves a compatible flight to the new label and resizes permits without aborting current owners. CameraRecovery distinguishes late input from actual resource pressure. | A change in authority, media epoch, network or window still revokes reuse. Confirm delivery in owner-change traces on device. |
| A11 #193 item 12 | Explicit caps survive external routing. Live DASH re-evaluates advertised independent representations at capture. Confirmed installed offers guard Cast retries. | A proactive protected or remote promotion still needs an in-place handoff where changing geometry would reset the player. Keep those background restarts disabled. |
| A12 07h | ArchiveFetchOrder and the origin estimator model bytes and recent transfers. CameraAdmissionComparison records the five reserve floors, legacy per-lane and fallback cost, queue margin, worker and refill pressure, timeline consumption, thermal and cache inputs. Missing evidence is unknown. Record negative decisions even when the origin estimate fails the production rescue filter. | Shadow only. Do not promote these predictions to a rollout decision without E2 and E5 on phone and low-memory TV. A receiver without equivalent measurements cannot inherit the Android result. |

At that milestone the counts were **12/13** A11 follow-ups and **3/9** A12 section 07 mechanisms (d, g, h). These counts do not certify the entire A11 plan. A12.5 stage 01 still needs matched controls and the subsequent stages have dependencies on that evidence. Mechanisms already integrated include transactional decision replacement, validated metadata and prefix reuse, non-tail vacancy preparation, versioned protected publication, receiver receipt fences and coalesced HUD work. None of these establish the latency of a genuinely cold add.

Regression entry points include A11DeliveryTest, ArchiveFragmentFlightsTest, RollingFeedPreparationTest, CameraRecoveryTest, CameraDecisionTest, ArchiveFetchOrderTest and PrebuiltCameraCutTest. Keep the original body timestamp and two advancing presentation observations for every requested lane. Report unknown audio or display continuity separately from proved successes.

### Coding and qualification are separate measures

Checkpoint ledger starting at 091d074 on rustnativev3. The earlier all-or-nothing counts obscure partial integration. The following is a new, fixed breakdown for progress updates. Count each named coding checkpoint once. No fractional credit. Do not compare the new percentages with the old counts as a speedup. These are counts of engineering deliverables, not estimates of hours remaining or physical acceptance. A checkpoint covering a particular owner does not certify any other owner.

**A11 build 193 follow-ups** remain 12/13. Item 12 now includes retained clear Director promotions, compatible rolling ladder selection, idle HLS discovery under the same authority, and repeated direct quality selection. A lower-than-requested representation must remain visible in evidence. Background quality recovery that would replace a healthy protected or composed Cast source remains open. The application must not force a reload to meet this item.

**A12 section 07** has four whole mechanisms complete for their scoped investigations. For finer reporting, count two coding checkpoints per mechanism. The first column identifies an implemented component. The second names its remaining integration or completed companion. This gives 13/18 checkpoints, with 5 larger mechanisms still partial.

| Mechanism | Implemented component | Companion |
|---|---|---|
| a | CameraDecision priority before invalidation, deadline and plan-version checks | Open. Bind all layout and remote publication callbacks to the same decision lifecycle. |
| b | Input broker retains interests and dispatches authorized work independently of publication | Implemented. Retire the last interest on owner change and cancellation. An explicit retained handoff is itself a subscriber. Overlapping Director events share one driver interest. |
| c | Reuse retained programme and unchanged input on compatible projection and receiver redraw | Open. Incrementally rebase all mixed changes, including protected and receiver edits. |
| d | Bound master, initialization and index reuse by bytes and authority | Implemented. Adopt compatible in-flight transfers without extending freshness. |
| e | Evaluate eligible cuts using the measured archive read and renderer frontier | Open. Keep one entry version from dispatch through claim on every capable owner. |
| f | Parse verified progressive units on the clear finite path with whole-parent fallback | Open. Record delivery before EOF at each capable receiver, and explicit unavailability elsewhere. |
| g | Bound replacement to unread or unclaimed output | Implemented. Check renderer and codec ownership again at handoff. No mutation of hardware-owned pictures. |
| h | Compare reserve thresholds, read predictions, workers and fallback in shadow | Implemented. Log refusal, unknown inputs and admission without promoting shadow output. |
| i | Bound picker joins and receiver readiness, coalesce UI work | Open. Remove remaining duplicated scheduling and readiness polling where supported. |

**A12.5 retrospective inventory** tracks 30/40 selected components at a98bb20. This is not a plan completion estimate. Each row has four independent checks. The six linked chapters remain the detailed acceptance specification. A broad checkpoint stays open if implementation is missing on an applicable owner. Record device qualification separately even if all four checks pass.

| Stage | Implemented code | Open code | Count |
|---|---|---|---|
| 01 Baseline | A12Coverage identity checks, A12Report lane history, journal recovery preserving failed outcomes | Complete matched main-only and HUD control automation across owners | 3/4 |
| 02 Main safety | Catalogue generation ownership, protected transactional publication, candidate retirement with incumbent retained | Generalize uninterrupted recovery when changing an installed protected source | 3/4 |
| 03 Decision owner | Comparator before supersession in CameraDecision, exact transfer version at submission, CameraReplay first divergence and final verdict for eight reducer events | One binding across every route | 3/4 |
| 04 Race and interface | Director participant coverage, forecast isolation, retained map and tower visual updates | Complete cross-receiver event accounting through dwell and retirement | 3/4 |
| 05 Acquisition | Transfer subscriber retention, immutable original initialization on alternate failure, bounded independent metadata reads | Remove remaining serial waits behind account and media ownership where safely separable | 3/4 |
| 06 Receiver control | Prioritized commands, revision-specific layout receipts, bounded paired startup adoption, matched source crops and post-acceptance frame evidence on both retained receivers | None for retained layouts. Baked outputs have composite evidence only | 4/4 |
| 07 Entry | Earlier predecessor checks, incremental finite vacancy, progressive verification off reader lock | Carry identical entry version through protected and receiver publication | 3/4 |
| 08 Resources | Explicit quality caps and intentional AVC policy, native capacity notifications, measured admission comparison, automatic HEVC return on compatible local and direct receiver tracks after temporary exclusion | Incompatible atlas geometry and remote streams without track control remain outside this mechanism | 4/4 |
| 09 Measured hotspots | Native/JNI transport comparison and cancellation harness | Isolated matched target-device workload runner. Resource and frame-tail comparison. Per-candidate rollback selection from measured wins | 1/4 |
| 10 Evidence | Single A12 and A–F entry, owner-specific restoration checks, automatic export with strict cold classification | Complete historical probe isolation and integrated per-owner evidence manifest | 3/4 |

For a combined run use Layout → Diagnostics → Camera timing → **Run all camera tests**. The separate **Run all A12 experiments** remains available for a focused run. The combined task must record missing or unsupported phases explicitly. An emulator pass does not count as authorized F1 playback. No physical cell is closed by this snapshot. In particular, client logic cannot create an unavailable rendition, change upstream GOP spacing, or infer receiver audio continuity from a sender acknowledgement.

### HUD control measurements

Full qualification runs capture main-only HUD samples after the timed cases and before restoration. The four configurations are off, track map, timing tower and both. Each has a separate warmup and stable playback observation. Sender window timings stay separate from receiver timings. A missing window, no frames, a dropped report or an interruption cannot qualify a configuration. The short controls do not establish the ten-minute thermal soak criterion.

The event files include process CPU and wall time around the complete attempt, including setup. Neither duration replaces input-to-motion timing. The UI frame histogram records rounded-up millisecond durations with 501 denoting any duration above 500 ms. Report that overflow count separately. The export records only validated numeric source rectangles. An older receiver without matching evidence cannot certify retained motion.


### Correction to the A12.5 progress reports

The original [section 11](../A12.5.md#11-implementation-order-and-integration-boundaries) at 911cfd5 defines ten changes and blocking conditions. **0/10 stages fully closed** at 325ed9c. No earlier percentage of coding effort can be derived from that observation. Report full stage closure first. Separately report commits, tests and remaining code, with physical evidence in its own column.

3291220 changed only this document. It introduced the four-per-stage inventory after work had started. It credited 27 selected components at once. The next credit in cf19d18 concerned the event replay check, producing 28/40. The 30/40 figure also included receiver and quality changes in a98bb20. The components have unequal scope and omit parts of the original chapters. In particular, four selected components for a stage do not close its prerequisites or blocking conditions. Do not present any of these ratios as percent of A12.5 delivered.

| Original stage | Earlier credits and examples of actual changes | Work or evidence preventing closure |
|---|---|---|
| 01 | 3, 376b43e journal, lane attribution and coverage | 325ed9c adds HUD windows. Receiver-owned controls and loss/reorder checks across devices remain. |
| 02 | 3, a0f325a catalogue ownership, 6b7ecec protected generations, 4775865 transfer retirement | Exercise failed installs and rollback with picture and audio observed on each owner. |
| 03 | 2, d248657 priority before invalidation, 091d074 exact armed transfer | cf19d18 compares shadow events. Publication still has owner-specific paths. |
| 04 | 3, 0c6ba40 Director demand, 70cb9aa HUD and pit updates, a0f325a timing integration | Establish lossless coverage through remote exposure, dwell and retirement. |
| 05 | 3, 4775865 subscriptions, 6b7ecec initialization ownership, accbe4e picker overlap | Verify cancellation, resource bounds and all independent reads on actual routes. |
| 06 | 3, 4078b73 command priority, 1bdef4b layout receipt, 3e6414d paired startup | a98bb20 adds retained geometry. Baked video has no per-lane proof. |
| 07 | 3, 0c6ba40 previous parent, 3e6414d incremental vacancy, d248657 progressive verification | Carry one entry version through protected and remote publication, including declines. |
| 08 | 3, 9293bd6 quality recovery, 0819490 capacity notification, 722ae64 admission comparison | Direct seamless tracks differ from incompatible rolling geometry. Resource and startup acceptance remain. |
| 09 | 1, 2132a56 transport test harness | A transport fixture does not establish a target-device hotspot win. Matched measurements and rollback decisions remain. |
| 10 | 3, e01f6ad combined runner and restoration, 091d074 cold classification | Integrated per-owner results, isolation, raw evidence and physical acceptance remain. |

No component or test count establishes a sub-700 ms cold selection, physical programme continuity, or a deployment result. Preserve the intentional multi-decoder AVC policy.

### Follow-up evidence on rustnativev3

- 49d3462 revokes programme credit on late continuity failures even after an earlier deadline failure. It excludes incomplete controls from resource comparisons.
- 29599ef separates successful CAF rendering from delivery of a rendering acknowledgement. A failed motion receipt has one retry within its original revision. A silent transport loss still leaves an evidence gap.
- 986623b requires both a valid Google timing draw and a successful final packet callback. Reset and cancellation retire prior probes. The retry interval is only a ceiling when valid proof arrives. Rolling reads include dispatch and permit time in their original budget. An old capture cannot publish into a different installed DASH representation. Repeating an identical fallback with an Auto programme retains the existing source if every installed policy and dimension matches.
- Run `python3 scripts/a12_qualification.py export1.zip export2.zip` to compare exported checkpoints. A legacy interrupted export without a part number can be superseded only by a restored final export with matching metadata and an exact longer event prefix. Keep the original files. Conflicting attempts retain all failure reasons and lose timing credit.
- The pairedResources section groups observed runs by owner, build, experiment, operation, origin and workload. It pairs exact positions and conditions only within a session and run. Ambiguous or missing controls, incomplete resource samples, failures or missing restoration prevent comparison. Percentiles are across session medians. The paired median interval uses a two-sided sign test when enough sessions exist. The result cannot authorize adoption. No matched physical workload, JNI allocation profile or rollback result follows from a host fixture.
- Physical items remain open for phone, Android TV, GrandVisor Cast and Google Cast, separately for live and replay, clear and authorized protected media. The comparisons cannot supply missing receiver audio clocks, per-lane baked presentation or an in-place secure source transition with incompatible geometry. Never replace a healthy protected player merely to force a quality upgrade. Keep the deliberate AVC multi-decoder configuration.

### Integration checkpoint after build 204

The 12/13 and 4/9 entries above describe earlier revisions. All thirteen A11 follow-ups and nine A12 §07 mechanisms now have implementation work. Coverage of a mechanism counts neither as universal support nor as a passed gate. In particular the following constraints apply.

* A11 item 12 uses the continuity rules recorded at the end of A11.md. A receiver needing an incompatible initialization, decoder dimension or crop keeps the current picture. No forced reload.
* A12 07a, 07c and 07i use af6b2c7, 7bf2c82 and 68d9577. A picker edit rebases against exact retained offers. Rolling and remote publications use their own revision identity. A layout may share an incumbent edit, but never displaces an active manual transfer. A receiver callback cannot be counted as a local frame.
* A12 07e–f use af6b2c7 and 841dc15. Record the exact dispatch, accepted prefix lengths, parent and final cut for indexed clear playback. No prefix credit for an unsupported live, protected or receiver reader. A failed early offer must keep the full read available. Keep the original 07b, d, g and h safeguards on authorization, subscriber ownership, renderer fences and shadow comparisons.

### Section 4 coverage evidence

New A12 checkpoints and exports record the app's source commit along with the version code. Resume, checkpoint history and the in-app coverage grid require the same source and build number. Numbered parts also preserve their exact route, protection, playback mode, device and owner identity. The offline cross-check exports one route matrix per source and build alongside the historical combined view. The Cast route identifies the receiving display and the ownership flag identifies whether playback has been handed off. Sender relays remain valid Cast samples without receiving-display credit from their own decoder. Relay and receiver results retain distinct attempt and restoration identities, even if their session and intent identifiers match. Legacy reports without a source remain readable under the unknown identity and do not supply evidence for a known revision. Physical review and actual receiving-display evidence remain separate from host tests and sender observations.

In-app coverage compares repeated receipts for an intent on its original route and owner. A conflicting receipt withdraws its timing, programme, entry-phase and resource credit once while keeping the attempt and any observed failure. Identical repeats remain one observation, regardless of JSON key order. Current-checkpoint summaries use the same decision, and raw exports preserve the receipts for the offline cross-check.

### Section 6 transport timing

Each recorded origin request stamps the wrapper open, upstream invocation and first positive body read on the same monotonic clock as the camera intent. The marks reset when the wrapper retries. The report accepts them only inside their originating reader and uses the current incoming-lane mask. The offline report splits reader setup from admission and separates invocation-to-body from post-body time. A read can finish after motion or GL submission when a progressive prefix is accepted early. The sampled read is the earliest body on a completed incoming request. Its timestamps alone cannot establish which bytes the decoder adopted. Only the matched provider header callback reports request-to-response-header time. Older relative-only reads stay available as raw evidence and yield no anchored split.

The older comparison still gives a direction for investigation. The five strict scripted #215 additions had a median choice-to-read of 925 ms, versus 341 ms for the nine #182 additions. Their median read-to-first-byte intervals were 405 and 422 ms, respectively. These archived fields predate the monotonic split. They support investigating the delay before the reader, without identifying it as an F1 request delay.

Three #215 selections had verified codec-init request-to-header intervals of 546–572 ms. Their video reads started after the init readers finished. Intent 174 overlapped those reads and began video 393 ms after trace start. Intent 80 also took 787 ms to start the incoming master reader, while Apply-to-trace took 2.75 ms. These observations identify two separate opportunities. Start selected-camera acquisition earlier and overlap video with the selected init when the authorized offer already identifies the exact video segment. Preserve a separate check for transport admission and decoder adoption.

### Local replay acquisition after #215

A12 Section 5 records the programme rendition, process state, network epoch, HUD, thermal status, speed and decoder count at camera intent. The actual indexed parent and frame phase are resampled immediately before Apply. If the requested E6 phase passed during setup, the attempt records a phase gap before it can trigger a camera edit. E1/E2 and matched replay comparisons require the same verified parent and phase, programme, camera, requested and actual rendition, playback owner and recorded conditions. The offline comparator uses the observed frame bin for indexed trials and retains unmatched cases. Live rows and legacy rows missing the necessary context remain diagnostic.

A committed single-camera clear replay edit gives the incoming camera the first prerequisite slot when matching incumbent masters are resident, even when no early video window is available. It still uses the same worker limit and validates the selected manifest and rendition. Both ordinary and selected-only body admission can recheck a waiting camera when the programme releases its last upstream read. One watcher belongs to the exact waiting camera and metadata batch. A new refill can re-arm it while the same input is waiting. The event triggers the existing reserve, worker, thermal, session and timeline checks. Active sink recovery still suppresses the optional read. Metadata completion and the normal foreground probe remain available if this wake cannot admit the body. These changes cover the local finite clear replay acquisition path on phone and TV. Protected, live and receiver-owned paths need separate evidence.

For a clear splice that masks outgoing cameras, the exact installed renderer submission wakes the handoff. The handoff rechecks the scene, retained slots and selection authority before attempting to change the queue. A new atlas or a stale draw cannot satisfy it. Pre-arm Director admission also listens for Media3 clock and playback events. Its bounded recheck remains for buffer levels and controls that can change between player callbacks. These changes advance A12 07i. A renderer submission is evidence at the app boundary. Physical display timing needs separate measurement.

For A12 07e, a verified clear replay parent can still arm an earlier unread cut after the same camera intent prepared a later plan. The selected parent must own the exact pinned media and immutable lane receipts. The coordinator issues a fresh plan version under the original intent and deadline. A superseded prefix without an indexed parent still requires its original current transfer. A stale cut callback or a transfer from another intent cannot claim the reader. The session checks the current arm before installing its proof under the cache lock, and the reader still checks ownership at the actual claim.

An optional local lookback keeps an already prepared progressive successor and its reader. If the earlier parent is already composed, the handoff can retain its exact lease alongside the prefix. If it still needs composition while the progressive owner is present, the earlier attempt declines before waiting for another producer or acquiring more media. Forward preparation still retires a superseded reader. This covers the clear replay fallback within A12 07e and 07f.

Cold clear replay publishes the verified programme audio offer to its private archive session as soon as the offer is ready. Under the existing reader, memory and playback checks, the single eligible successor group can open while caption validation continues. The candidate still waits for the full primary track offers before handoff. This changes startup scheduling within A12 07c and 07i. It does not change the required evidence for cold camera adds or qualify an additional route.

The adaptive clear camera probe can recheck the renderer window on the last confirmed programme transport release. That wakes the existing watcher. A deferred predecessor read still has to fit its original deadline, current queue and reserve. Completion, cancellation and the time-based clock recheck remain in the same producer scope. A local clear or rolling selection waiting for an installed frame now also listens to Media3 player events. It still checks the current player, composition, decoder count and filling state before continuing. The watchdog covers codec and buffer changes without player events. These are local A12 07i changes. They add no physical timing or receiver coverage.

### Local protected acquisition

When a local protected edit retains the installed programme and video owner, preflight prioritizes the actual programme lane and up to two incoming lanes. The priority applies to the existing DASH and HLS prerequisite workers for replay, positioned live, and live-edge capture. It ends at installation. The existing authorization, alignment, memory and decoder checks still control publication. The host fixture holds the first wave of requests and requires the selected lanes to start even when the programme and both incoming cameras are in the middle of the layout. This verifies prerequisite order. Cold-add timing, physical continuity and the one-decoder result require device evidence.

During local protected Director preflight, retirement of the original camera request cancels its private acquisition on replay, positioned live and the live edge. The listener stops when each read returns. The installed producer never depends on that listener. The existing ownership, admission, frame and publication checks still apply. This advances A12 07a for protected automatic selection. Protected entry planning still needs the shared A12 07e contract.

Local rolling playback now acquires a detached window only when its captured publication version matches the version selected against the programme clock. This check also covers compatible quality continuations. Copies of the window carry that same version, and replay startup records the installed version directly from the prepared window. Replay validates scene geometry before source release and builds the actual Media3 DASH package once during preflight. The package builder still validates all CMAF and CBCS metadata before the source can be installed. This advances the protected publication part of A12 07e. Rust entry planning and physical timing are still open for this route.

Eligible retained local protected manual and Director edits now use their original Rust request to resolve the current programme position inside the verified Media3 candidate window. For live replacement this requires an actual prepared timeline. The coordinator rejects positions outside the window and stamps an exclusive reservation for that exact output version. The installed scene can stage its revision only with the matching reservation. A retry with the same version receives a different reservation, so an earlier callback cannot claim it. Existing media ownership, programme reserve and decoder checks still apply. This covers the verified local cut and revision binding part of A12 07e. Protected acquisition planning, remote entry and physical timing remain open.

The same request now supplies the first-wave acquisition mask when the proposed lanes exactly match the installed programme and the requested camera identities. Rust chooses the programme lane and up to two incoming lanes before the existing media workers take any new permits. Local HLS keeps this order through the selected media reads and when stale prepared metadata causes a retry. DASH passes it to manifest and initialization workers and keeps the existing concurrent aligned media reads. The priority ends at installation. Manual and Director preflight both withdraw the private read on request retirement. Authorization, worker counts and programme admission reserve still apply. Remote acquisition and actual latency remain open.

Eligible local protected replay and live preflight can also claim an exact manifest request whose producer has obtained a permit and started loading. Each HLS or DASH lane checks independently so a neighbouring lane can keep resolving. The consumer uses the remaining original camera deadline, validates the handoff again after the producer completes and takes the offer once. Queued forecasts do not delay the edit. A timed-out or retired consumer leaves the forecast's separate ownership and expiry intact. Incompatible offers, insufficient time and failed or expired reads still use the ordinary acquisition path. The existing quality, timeline, composition and publication checks remain responsible for the cut. Receiver-owned acquisition is a separate pending path.

Retained local protected replay edits now require the moving programme reserve before detaching the candidate video window. Cold startup can still use the shorter end-of-archive lead. Candidate packaging can consume part of the available reserve, so replay checks it again after Media3 preparation and just before installation. A stale edit is rejected before it can fall through to the cold handoff that pauses programme audio. When no replacement has been attempted and the exact old audio and sole decoder still belong to the incumbent scene, preparation and rejection leave their playback controls alone. If an otherwise usable capture temporarily loses its Media3 timeline, preflight waits for the same player within the original preflight bound and rechecks the seek fence before considering its result. It need not recapture a segment just because the timeline callback arrived late.

Local replay and live rolling publication inspect the acquired version's atlas on the acquisition worker. Each producer can reuse one geometry proof when the initialization bytes, protection mode, source mapping, picture dimensions and cadence inputs are identical. Any change goes through the complete initializer and geometry checks. Main-looper ownership, decoder capability, alignment and publication checks still govern the handoff. An invalid update releases its candidate window. The live loop keeps its existing failure handling for an installed scene.

For local protected replay and live camera edits, a matching manual request can use the same rolling entry reservation as a Director request when the incumbent capture can overlap. Replay keeps the incumbent through installation for an eligible additive edit. The original request fences preflight acquisition, and the accepted window version and reservation are carried into revision staging. Startup, non-overlapping replacements and quality-only refreshes retain their separate paths. Device coverage and the separate receiver entry check remain open.

The retained protected replay handoff checks programme reserve and decoder ownership before it can freeze the programme or release a video role. Manual and Director edits use the same release guard. For a non-overlapping live replacement, the current implementation disables the active video roles and waits for zero active decoders before installing the new source. That path cannot qualify for uninterrupted main video. It requires a compatible same-decoder handoff or a safe refusal before the selection is committed.

Local protected camera selection refuses an unsupported addition before creating a draft and refuses an unsupported mixed edit before committing the batch. Individual tile replacements use the same staged batch path. A compatible replacement still stages its candidate on the existing decoder path. The refusal covers the local protected selector for replay and live on phone and TV. It does not establish an uninterrupted transition for incompatible decoders or sub-700 ms device timing.

The local single-decoder selector also refuses a first camera addition from an already rendered standalone protected programme. That transition currently requires retiring the programme decoder. The guard checks the current audible owner, protected source and sole decoder before any handoff or selection commit. Initial startup, an explicit restart and multiple-decoder playback keep their existing paths. Director already requires an installed, retained protected atlas on the single-decoder route. The safe refusal does not provide a successful compatible standalone-to-atlas transition or its latency qualification.

### Cast preparation and publication after #215

Clear archive startup and replacement on both Cast routes validate commentary, the archive timeline and the layout concurrently. A failed check discards the candidate before any playback LOAD. The sender confirms the incumbent receiver, load and clock again before publication. `CAST_ARCHIVE_VALIDATION` reports the three readiness times and the total interval using the same sender clock.

The clear relay uses one Rust camera request for acquisition and publication. Paired native preparation also listens for request retirement, including automatic Director requests. Superseding the request cancels only pending preparation. A paired clear archive LOAD can register its exact scene with the original request and ask for two advancing draws without waiting for the periodic receiver status. The receipt matches the new load, decoder counters, frame generation and lane mapping. It supplies picture submission evidence. Programme audio continuity still requires separate sink evidence.

This advances A12 07a and 07i. The fixed Google Cast relay geometry transition, receiver-owned cold automatic publication, and shared entry and progressive delivery on the remaining protected, live and receiver paths still need work or route qualification.

Paired clear archive preflight can read the one relay video parent covering the receiver's current playhead alongside the initialization maps. The verified finite clear playlists and existing paired receiver identity scope that read. At LOAD, a bounded exact-length response with available bytes can be handed to the ordinary Media3 loader while its tail is still arriving. A response with no available bytes is cancelled at handoff. Range requests, expired offers and mismatches use the ordinary route. The loader owns the response after claiming it. `VIDEO_STAGED`, `VIDEO_USED` and `CAST_REPLAY_PROGRESSIVE_READ` distinguish a complete warmup, an adopted response and a read before EOF. This supplies receiver data-path evidence for clear replay. Physical pictures and programme continuity still require device evidence.

Paired native Cast preparation can stage the four media resources of an unread joint audio and video cut. Clear and authorized protected loads use the same microsecond boundary when planning the read and checking the queued cut. PREPARE preserves the manifest for LOAD and uses the existing programme reserve. LOAD re-evaluates the candidate's Media3 window and can adopt the running read only when the joint boundary and resource URIs still match. An eligible manual continuation can use an in-flight video response with the same programme, current authorization and retained receiver decoder. A queued cut seals the cache only when all four exact resources have completed, before scheduling a clip on the incumbent. When retargeting, abandoned read ownership retires before the next allocation. `CUT_STAGED` and `CUT_ATTACHED` record separate events. This extends receiver data-path coverage to eligible clear and protected native replay and live continuations on the paired receiver. Physical playback timing and programme picture and audio continuity still require device evidence.

The clear archive relay checks programme audio and captions concurrently for both Cast routes, including receiver handoff. It uses one caption worker and publishes the playlists together after validation. The sender still checks receiver ownership before LOAD. The host fixture holds the programme playlist request until caption media opens and checks that the relay serves no playlist during that interval. This removes a serial relay preparation dependency. Google Cast video delivery remains on the canonical HLS segment path. Receiver motion, programme continuity and the change in user-visible latency still require device evidence.

For those clear archive loads, the relay can reuse the exact commentary and caption playlists already staged by archive preparation. The session store checks explicit freshness and the current network and authorization scope. A miss uses the ordinary origin reader. The relay still rewrites and validates the playlist, checks the audio initialization when present and inspects the WebVTT sample before publishing it. `CAST_ARCHIVE_PLAYLIST_REUSE` records cache consumption without recording the origin URL. This extends A12.4 metadata reuse to both clear archive Cast routes. It does not qualify a cold camera body or a protected or live route.

Both clear archive Cast routes can also serve one standalone audio initialization from the bytes read during validation. Reuse requires one AAC track, an initialization-only response, an explicit remaining origin lifetime and the same network and authorization scope. A retained initialization is limited to 256 KiB. A lookup after expiry or a scope change releases it, as does relay retirement. Range requests and other ineligible initializations use the ordinary reader. `CAST_RELAY_FIRST_RESPONSE` with `kind=AUDIO_INIT_REUSED` records a served GET. This measures a skipped origin request for startup audio. First audio at the sink and physical continuity require device evidence.

| A12.5 stage | Code to exercise | Required evidence |
|---|---|---|
| 01 | 32e2341, 841dc15 and fc31bbc | Reordered exports, loss counters and independent HUD controls per owner |
| 02 | 9f955ac and ceaa027 | Invalidate an offer during prefix inspection and preserve incumbent video and audio |
| 03 | 7bf2c82 and 68d9577 | Late revisions, disjoint layout changes and manual supersession with diagnostics off |
| 04 | 1b53c87 | Partial shots, pit visits crossing a busy interval, forecast stalls and HUD frame deadlines |
| 05 | 2545346 | Expire authorization and worker capacity between playlist and media, check one authorized body |
| 06 | af6b2c7 and 160bc46 | Stalled socket, continuous priority traffic and receiver motion independent of ACK |
| 07 | 841dc15 and 9f955ac | Missing or reordered prefix, stale ownership at claim, seek and PTS change |
| 08 | b17348c, dbfde2f, 7e71faa and 03850c6 | Compatible promotion, incompatible refusal and clock readiness while the main programme continues |
| 09 | 1cf7791, 2485ec2 and 5e3b556 | Locked workload and rollback, native allocation and contention, p95 and user-visible change |
| 10 | 32e2341 and fc31bbc | Trace every attempt, exact removal identity, account for missing physical clocks and restored state |

Keep reuse experimental until measured. A texture submission cannot certify display. Remote audio counters, baked per-window visibility and unsupported protected paths stay unknown without independent evidence. Each of the 24 route cells has its own acceptance record. This checkpoint records code only.
