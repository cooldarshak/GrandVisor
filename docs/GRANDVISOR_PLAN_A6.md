# GrandVisor Plan A6 — Smooth TV playback and instant camera changes

**Status — implemented with device qualification pending.** Each optimization has a fallback. Automated fixtures check the code paths below. Only measurements from the target playback route can establish physical smoothness or an instant camera change.

**First deliverable.** Make one race feed with the map and timing tower smooth on a physical TCL G09. Then sustain two visible feeds. Keep hidden video decoding off on this TV until both workloads pass. A fast camera change has value only if the programme, commentary and remote controls remain usable throughout.

**Primary experiment.** Can the viewer select a fresh driver and see the correct moving onboard within 100 ms while the same programme and audio continue? Measure immediate taps and natural picker use separately. A second experiment measures whether low-resolution moving previews can cover unexpected choices. Record full-quality arrival separately.

## Delivery order

| Work | Outcome | Evidence before expanding |
| --- | --- | --- |
| A6-01 | Responsive TV with one feed, map and tower | Matched overlay and D-pad measurements on a real TV |
| A6-02 | Smooth video from decoder to display | Frame pacing, presentation gaps and audio continuity |
| A6-03 | Smooth two-feed MultiView | Sustained programme plus one visible onboard |
| A6-04 | 270p and 360p compatibility | Validated streams, decoded pixels and an in-place quality upgrade |
| A6-05 | Adaptive camera preparation | Separate results for spare tiles, live anticipation and unexpected selections |
| A6-06 | Phone-assisted casting | Receiver-confirmed playback on each supported Cast route |
| A6-07 | Automatic withdrawal and recovery | Fault, endurance and rollback tests on every enabled route |

Use the protection rules in A6-07 from the first experiment. Qualify them again at the end. Each milestone can ship independently on eligible devices once its evidence is complete. A TV that cannot sustain hidden video can still benefit from UI, cache and casting work.

## What the measurements tell us

| Evidence | What it establishes | Decision |
| --- | --- | --- |
| Build 136, physical TCL G09, one feed with map and tower | About 49.9 decoder releases/s over 40 s. Across 16 complete UI sampling windows, 173 of 196 measured window frames missed budget, including 17 lasting at least 700 ms. | Measure UI and video separately. Isolate the cost of each overlay before attributing the delay. |
| Build 136, two visible sources | The compositor submitted about 30–39 pictures/s in full windows. A later three-source handoff was refused for capacity at 1920 × 1632. | Check output pacing and codec compatibility before spending capacity on another camera. |
| Build 141, phone | Revealing an installed camera took 38 ms. Two additions with no network video reads took 1.91 s and 2.54 s. | Measure both compressed inputs and actual advancing pictures. |
| [Build 146](https://github.com/cooldarshak/GrandVisor/actions/runs/52052300885), local HEVC/AAC emulator fixture | Prepared Apply medians were 116 ms on phone and 119 ms on TV. Only 4/20 and 5/20 respectively met 100 ms. Immediate Apply medians were 2.03 s and 1.95 s. All eight immediate attempts missed 100 ms. | Begin preparation earlier and include the entire selection interval. Repeat on real devices with authorized media. |

The emulator fixture deliberately waited for motion in its prepared cases. It used one decoder with zero reported audio underruns or rebuffers. It cannot predict readiness in actual races, prove sound at the speakers or establish TCL performance. See [camera readiness evidence](A401_LIVE_CAMERA_READINESS.md) for the data and reproduction commands.

## A6-01 · Make the single-feed TV experience smooth

1. Pin a signed control build, replay position, programme quality, speed, display refresh, device state and network. Repeat the unchanged run to establish measurement noise. Measure cold start, saved-layout restore and sustained viewing separately.
2. Compare overlays off, map only, tower only and both. Trace input queueing, Compose work, layout, drawing, GPU time, allocations and main-thread stalls. Use the same remote sequence through Feeds, Layout, Race Data, scrolling, selection and Back.
3. Keep the map and tower on the shared media clock. Cache static circuit geometry, labels and tower rows. Update moving markers and changed timing fields independently. Coalesce redundant draws and stop work for hidden overlays. Compare the existing TCL cadence limits before changing them.
4. Keep camera controls independent of timing updates. Preserve D-pad focus, TalkBack, touch, map gestures, customization, themes and the 16:9 safe area for alerts. Validate key presses and held repeats separately.

**Pass condition.** Meet the A5 visible-response gate of 100 ms p95, aiming for 50 ms. Demonstrate repeatable reductions in missed UI deadlines beyond control noise with both overlays active. Require correct timing, no lost focus, no unexplained frozen UI frames of 700 ms or longer in steady viewing and no programme regression.

## A6-02 · Protect video and audio from rendering work

- Start the main video and selected audio first. Allow authorized metadata reuse. Wait for first programme motion, advancing audio and refill reserve before optional camera video, saved-camera expansion or heavy overlay preparation. Measure first frame, first motion, audio start and complete layout separately.
- Trace decoder release, texture acquisition, draw, swap and presentation on the same clock. Count repeated frames and late swaps. Keep application submissions and physical display evidence separate.
- Compare the current independent clear surface and texture paths on matched hardware. Remove redundant copies, texture uploads, duplicate frame scheduling and full-screen redraws. Preserve the secure output path, captions, colour and aspect ratio.
- Keep Media3, the same programme audio owner and one video decoder on eligible HEVC paths. Require compatible initialization, clock, frame rate and decoder capacity before reusing a format. Preserve the TCL restriction on adaptive size changes. Keep the incumbent running if an optional edit cannot qualify.

**Pass condition.** Sustain the source cadence appropriate for the display, check physical motion and sound, and meet the continuity limits below. A high decoder release rate alone cannot pass this step.

## A6-03 · Establish two visible feeds before hidden feeds

Start with F1 Live or the authorized main programme and one muted driver onboard. Repeat with map and tower active, the picker open, D-pad scrolling and Smart Director on and off. Include add, replace, remove, undo, pause, seek, quality changes and commentary changes. Preserve user-selected quality, audio, pinning and layout.

Compare a stable two-feed run with the same single-feed scene. Log decoder creation and release, programme timestamps, per-camera motion, audio gaps, composition time, dropped frames, processor use, memory and D-pad latency. Separate a standalone AVC start from an HEVC-to-HEVC edit. Keep legacy AVC on its existing playback path.

**Pass condition.** Both visible feeds advance in sync for the sustained test with one eligible HEVC decoder, an uninterrupted programme and responsive controls. Require repeated physical success before trying a hidden source on that configuration. Expand to four, eight and ten visible feeds only where supported.

## A6-04 · Prove small onboards can share the decoder

The viewer can select 270p. In build 141, 17 feed identifiers advertised both 270p and 360p. The logs contained clear HEVC initialization evidence at 540p and 1080p only. Test actual media for each candidate rendition.

1. Inspect authorized 480 × 270, 640 × 360 and 960 × 540 variants alongside the programme. Record coded and cropped dimensions, codec, profile, bit depth, colour, frame rate, HEVC parameter sets, tile boundaries, independent entry points, presentation timestamps and protection period. Keep tokens and media URLs out of exported logs.
2. Check real coded edges, padding, references, time alignment and tile independence in the Rust composition path. Verify the resulting format against the actual Media3 codec and output. A 960 × 544 cell does not automatically accept four 480 × 270 pictures.
3. Decode moving test patterns and compare the programme, driver identity and timestamps through a preview-to-requested-quality change. Check the protected route using permitted secure presentation evidence. Never copy protected pictures to an ordinary texture for testing.
4. If small variants fail, retain the last qualified rendition or prepare compressed inputs only. Keep the viewer's quality setting unchanged. Record a specific incompatibility reason.

**Pass condition.** Qualify each rendition, device and protection mode separately. Require correct synchronized motion, no other driver's pixels, no new decoder and an uninterrupted upgrade to the requested quality.

For sizing experiments, a 480 × 270 image has one sixteenth as many visible pixels as 1920 × 1080. At equal frame rates and the advertised bitrate seen in build 141, the following estimates explain why preparation needs a device budget.

| Hidden 270p cameras | Extra visible source pixels relative to one 1080p feed | Estimated additional network rate |
| --- | ---: | ---: |
| 1 | 6.25% | 0.66 Mbit/s |
| 2 | 12.5% | 1.32 Mbit/s |
| 4 | 25% | 2.65 Mbit/s |
| 8 | 50% | 5.29 Mbit/s |
| 22 | 137.5% | 14.56 Mbit/s |

Measure actual decoder and GPU costs separately. Replacing a compatible duplicate tile may leave the coded picture size unchanged. Growing the grid can cost more pixels than the new source alone.

## A6-05 · Prepare likely cameras within a measured budget

Build 146 introduced one masked, advancing onboard for eligible adaptive clear HEVC replays. Extend that path only after measuring the active device, output, entitlement, network and programme reserve. Use the same preparation and reveal logic for manual picks and Smart Director.

| Preparation level | Work allowed | When to try it |
| --- | --- | --- |
| Programme only | Stop optional reads. Keep the main video, audio and requested cameras. | Startup, recovery, low reserve or pressure |
| Metadata | Reuse authorized offers, playlists, initialization data and timing indexes. | A stable programme on any eligible route |
| Compressed video | Prepare the next usable units for likely drivers. Verify timing and prepare compatible Rust composition work off the UI thread. | Sufficient spare bandwidth, processor time and memory |
| Moving cameras | Keep muted candidates advancing inside the existing decoder. Reveal by changing the layout. | A qualified device, compatible cells and an output that can securely mask them |

Start constrained TVs at zero hidden cameras. On a capable TV, try one and then two. On a capable phone, try two and then four after proving the one-camera case. These are experiments. Increase by one candidate at a time under load and allow zero on any device. Count visible and hidden sources together against actual device, service and route limits. Visible feeds and explicit choices always take priority.

Use the existing **64 MiB cache ceiling**. Protect programme refill, current visible sources and useful rewind entries. Deduplicate requests by session, content, camera, rendition, period and exact range. Retain only a short moving window around the next safe cut. Expire old inputs as playback advances. Revalidate after seek, quality, authorization, network or output changes. Measure useful bytes consumed per stored byte, waste and displaced rewind hits.

At the observed 1.65 Mbit/s per secondary stream, 22 onboards would add roughly 36.4 Mbit/s or 16.4 GB/hour. Even 22 advertised 270p streams at about 0.662 Mbit/s each would add about 14.6 Mbit/s before the programme. Avoid continuous all-driver downloads and lap-sized buffers. Reassess the budget from current measurements.

### A6-05a · Reuse unused decoder space

In build 141, 30 of 33 compositions with complete evidence included duplicate padding. There were 45 spare 960 × 544 coded cells. Seven records had another composition for the same segment with extra sources, matching incumbent locations and matching byte counts. This shows that the geometry can work. It does not prove that any particular driver can be inserted safely.

| Position in a 1920 × 1632 example | Current picture | Candidate picture |
| --- | --- | --- |
| Top two rows | Four programme tiles | Same programme tiles in place |
| Bottom left | Visible onboard | Same visible onboard |
| Bottom right | Duplicate tile | Muted candidate, masked until requested |

1. Inspect actual filler positions and source compatibility. Use existing spare cells first. A programme-only picture can have no spare cell. Adding a row to 1920 × 1088 increases coded area by 50%. Never resize the TCL programme for speculation.
2. Prepare a validated fallback tile for each optional position. If the candidate misses its deadline, emit the normal programme picture on time. Do not make the programme wait for a background fetch.
3. Arm the earliest common independent cut beyond the last input already claimed by Media3. Recheck timing, ownership and decoder compatibility at arm. Preserve the programme audio and layout. A cancelled change already claimed by the reader must finish masked and retire safely.
4. Verify the correct driver and advancing timestamps on the current output. On Apply or a valid automatic decision, reveal the installed rectangle. If Apply comes early, join the existing work. Retire stale candidates and recently removed sources within bounded limits.

### A6-05b · Prepare live races without future laps

Use two clock readings. One is the latest complete media available across the required authorized tracks. The other is the race position actually displayed by the playback owner. Their difference is the available preparation time after aligning periods and timestamps. Reserve time for the reader queue and cut. Never move the viewer farther behind live to manufacture a better result.

For example, if every required track is published through race time 32:08 and the TV displays 32:00, up to eight seconds of already-published video may be usable. If a pit entry is signalled at 32:06, prepare its onboard privately and confirm it when the TV reaches 32:06. If that driver's feed is only available through 32:01, the common window falls to one second. The live window must follow the slowest required track.

- Use published HLS or DASH availability, independent samples, gaps and expiry. Recompute on live-edge catch-up, discontinuity, buffering, seek and receiver transfer. If there is insufficient time, continue the programme while the ordinary edit prepares.
- Run a private prediction pass over timing data already received. Keep alerts, the map, tower, public race state and Director decisions on the viewer's clock. Reconfirm each event before revealing a camera. Discard stale, corrected or duplicate predictions.
- Prioritize explicit selection, then sustained D-pad focus, current high-confidence events, recently removed cameras and favourites. Deduplicate drivers and respect manual ownership, pins, master and individual switches. Keep Overtake Predictor controls independent. A prediction alone must never trigger a visible switch.

| Signal | Cameras to prepare | Reveal and release rule |
| --- | --- | --- |
| Shrinking interval, pace and track position | Attacker and defender | Confirm a sustained battle for position or a pass. Exclude lapping traffic. Release when settled. |
| One or more pit entries | Each pitting driver | Show overlapping stops up to available capacity. Track each visit separately. |
| Pit exit | Exiting driver and approaching rival | Hold through the merge. Label an undercut as developing until the result is known. Release after the exit or matchup ends. |
| Safety car in this lap | Leader and closest challenger | Follow the restart and release temporary slots once racing settles. |
| Named incident or stopped car with corroborating sector yellow | Affected driver | A yellow alone gets a notice. Never cut solely on a generic flag. |
| Fastest lap or qualifying closer | Eligible driver on a meaningful lap | Recheck session phase, sector progress and timing at the displayed race position. |

Keep automatic cameras muted and temporary. Show the reason for each addition. Start the minimum viewing time on the first visible moving frame. Avoid one-second flashes and protect manual removal, Undo and pinning. Reveal ready members of a multi-add in order without blocking them on slower drivers. Count the full request complete only when every requested camera advances.

### A6-05c · Handle completely unexpected selections

**First choice.** Check for a provider-authorized synchronized moving preview grid. Build 141 supplied no evidence of one. If offered, prove it can share the programme decoder, crop the selected driver immediately, then replace the preview at the matching race time with the requested quality.

**Client-built alternative.** If A6-04 passes, pack a small rotating selection of compatible 270p or 360p onboards into available cells. Prefer cameras the viewer is likely to choose. Keep the layout stable when replacing the hidden candidates. The mixed archive planner currently allows ten total sources including the programme. Do not promise coverage of all drivers.

**Miss.** Give immediate visible feedback and keep the race playing. Fetch the chosen driver with priority over optional work and use the earliest safe cut. Record a cold miss. A static thumbnail, stale preview, loading indicator or repeated frame cannot count as motion. Track time to requested quality and never silently lower a manual quality choice.

**Pass condition for A6-05.** Compare preparation off, metadata only, compressed video and moving cameras with randomized surprise picks and matched Director events. Require a measured gain beyond control noise with no continuity, rewind, quality, responsiveness or resource regression. Publish how often a candidate was actually ready.

## A6-06 · Move eligible casting work to the phone

The phone can handle race prediction, candidate ranking, permitted downloads, Rust preparation and layout planning. Keep the TV responsible for its authorized playback, presentation, remote controls and lightweight overlays. Measure sender CPU, battery, bandwidth and heat alongside receiver performance.

| Playback path | Implementation and evidence |
| --- | --- |
| Clear local phone or Android TV | Reuse the Media3 owner and Rust HEVC composition. Qualify both replay and live. Keep the TCL and low-memory exclusions until physical evidence supports a change. |
| Protected local phone or Android TV | Keep the authorized session, license period, encrypted samples and secure output. Require permitted secure masking and presentation before hiding or revealing a camera. Otherwise limit preparation to supported inputs. |
| GrandVisor Cast | Negotiate the receiver's reported six- or eight-source limit. Prepare against its actual clock. Send a layout revision for an installed camera. Match the receiver's playback ID, revision and advancing presentation. Keep protected playback with the authorized owner. |
| Google Cast, custom receiver | When the receiver owns a compatible decoded grid, apply a layout-only update at the receiver. Correlate the draw and subsequent advancing media time with the requested revision. Qualify clear playback independently. |
| Google Cast, pre-composed HLS | Frames already queued at the receiver cannot be rearranged. Preserve playback and measure delivery to the first changed receiver picture. Report this latency separately. |

Never count a sender acknowledgement as a TV result. Keep protected standalone Chromecast deferred pending provider support. Preserve both existing Cast routes, leave Miracast retired and leave AVC single-decoder development on hold.

**Pass condition.** Verify first motion and sound, remote input, manual and automatic edits, 16:9 alert placement, disconnect, reconnect and return to local playback. Confirm no duplicated audio, orphaned sessions, accidental second decoder or leaked protected data. Report clear and protected evidence separately for each supported route.

## A6-07 · Withdraw optional work and recover automatically

| Signal | Immediate action | Recovery |
| --- | --- | --- |
| Audio underrun, programme starvation, rebuffer or video gap | Stop optional transfers and new speculative cuts. Prioritize main audio, video and visible cameras. | Re-establish advancing output, audio and the normal buffer reserve. |
| Slow input, missed UI deadlines, late swaps or sustained CPU pressure | Stop adding hidden feeds. Coalesce optional UI work and retire the least useful candidate safely. | Recheck the same workload with controls and overlays active. |
| Memory pressure, trim, excessive waste or rising decoder cost | Release speculative reservations, evict unused media and return to the qualified lower level. | Recheck measured capacity and cache ownership before admitting new work. |
| Seek, cancellation, stream expiry, loss of rights, route or network change | Invalidate the old prediction, reader and output identities. Stop using expired media. Preserve authorized playback where possible. | Revalidate the session, source timeline and output before changing visibility. |

Require a stable recovery window and a cooldown before restoring one level at a time. Derive limits from paired measurements per configuration. Log each transition and the reason. Avoid repeated enable/disable cycles. Respect the temperature adjustment preference and Android's own safety controls. Provide independent rollback for each optimization.

**Pass condition.** Inject slow downloads, missing chunks, competing requests, low memory, callback stalls, rapid edits, background/resume, output loss and reconnection. Verify prompt withdrawal, controlled recovery, clean retirement and no leaked decoder, job or cache reservation. Run 100 add/remove cycles, matched 30-minute phone and TV endurance runs and a race-length final session.

## Verification and decision record

### What counts as instant

Maintain the [A4 release criteria](GRANDVISOR_PLAN_A4.md), [physical checklist](A4_PHYSICAL_ACCEPTANCE.md), [A5 TV and Director requirements](GRANDVISOR_PLAN_A5.md) and [instant playback experiments](GRANDVISOR_INSTANT_PLAYBACK_PLAN.md). A6 adds a separate 100 ms fresh-camera experiment. Passing an existing cold-edit limit cannot earn an instant result.

| Measure | Decision |
| --- | --- |
| Visible feedback, retained reveal or removal | ≤100 ms p95 each. TV focus stretch goal ≤50 ms. |
| Fresh moving onboard | Report percentage within 100 ms and p95 separately from original selection and final activation. Claim instant only for a named device, route and class meeting 100 ms p95 with continuity. Include immediate selections. |
| Prepared cut, cached edit awaiting a cut, cold single edit | Preserve A4 p95 limits of 500 ms, 2.5 s and 3.5 s respectively. Keep its separate bulk, retirement and seek limits. |
| Cold startup and warm resume | Report time to programme motion, sound and restored layout separately. Test the 1 s p95 parity goal under matched conditions. |
| Continuity | Fail unexplained video gaps over 100 ms or audio gaps over 20 ms, visible freezes, wrong or black pictures, lost focus, extra HEVC decoder starts during retained edits or hidden quality reductions. |

### Test sequence

1. Reproduce the build 141 geometry analysis with `scripts/a401_standby.py` and verify the alternating HEVC and AAC fixture with `scripts/check_picker_fragments.py`. Add deterministic tests for incompatible cells, live-window boundaries, unavailable previews, stale clocks, duplicate events, authorization changes and cancellation after the reader claims a cut.
2. Exercise the production picker, Smart Director and receiver code with deterministic media. Run Android phone and TV fixtures, Rust and Kotlin checks and the signed install smoke tests. A fixture directly invoking the renderer cannot qualify the full production route.
3. Compare the same physical device and replay with preparation disabled and enabled in alternating order. Include immediate and ordinary picks, retained re-adds, replacement, mixed batches, overlapping events, wrong predictions and the 1→2, 1→4, 4→8 and 8→10 transitions where admitted. Repeat live and replay separately and cover 1× and 1.5× where supported.
4. Collect at least 20 independent attempts per claimed device, route, direction, speed and readiness class. Preserve all outcomes, including cancellations, refusals, timeouts and unverified results. Record first selection, Apply, event decision, first byte, usable sample, cut, visible motion, requested quality and retirement. Report p50, p95, worst, readiness rate and success rate. Publish completed-only latency alongside the all-attempt results.
5. Compare overlays off, map only, tower only and both on. Follow A4-07 for matched 60–120 s stable windows, repetitions, CPU, process memory, energy and heat. Verify physical sound and motion separately from callbacks. Keep unknown results open. Exclude credentials, private URLs and protected payloads from reports.

### Implementation and outstanding measurements

| Milestone | Code paths | Related work | Evidence still needed |
| --- | --- | --- | --- |
| A6-01 | `HudMediaClock`, `OverlayHudScheduler`, `TrackMap`, `OverlayTowerSampler`, `TvTowerRow`, `WindowFrameDiagnostics` | A4-06, A5-02, A5-04 | TCL overlay and remote comparison |
| A6-02 | `FeedPlayer`, `SingleDecoderSceneView`, `ProtectedDecoderSceneView`, `ScenePipelineHealth` | A4-02, A4-06, A5-03 | Matched output paths, motion and sound |
| A6-03 | `AppState`, `ArchiveVideoSplice`, `SceneAtlasFrameFence`, `A4SwitchTiming` | A4-01, A4-07, A5-02 | Two visible cameras under sustained load |
| A6-04 | `F1HlsFeedCapture`, `F1DashFeedCapture`, `HevcMixedArchiveAtlasPlan`, Rust tile validation | A4-03, A4-05, A5-03 | Authorized variants and real secure output |
| A6-05 | `PickerPredecode`, `LiveDashSegmentWindow`, `ProtectedHevcLiveComposition`, `SmartDirector`, `DirectorCoverage` | A4-01, A4-03, A5-06 | Fresh versus installed latency, live and replay |
| A6-06 | `NativeComposedCastSession`, `PitwallReceiverActivity`, `BakedCastHlsSession`, `web/cast/receiver.mjs` | A4-08, A5-07 | TV receipts, sound and reconnection on each receiver |
| A6-07 | `PlaybackWorkCoordinator`, `SpeculativeMemoryAdmission`, `ScenePipelineHealth`, `PlanA401` | A4-02, A4-07, A4-08, A5-07 | Physical churn, pressure, endurance and race-length sessions |

For each row track implementation, fixture verification, signed build, physical phone, physical TV and each receiver independently. Attach build and route evidence to a pass. Record a blocked or unsupported combination and its fallback explicitly. A6 leaves existing A4 and A5 results intact.


### Running the comparison

Use the camera preparation setting to limit background work to programme only, camera information, buffered video or moving cameras. The selected value is a ceiling. Each trial starts with the programme. The controller restores one level at a time after stable samples and withdraws optional work after pressure, interruptions and ownership changes. Re-test each setting with identical playback and remote input.

- TCL G09 and low-memory TVs stay at zero hidden cameras. Other TVs also need a sustained workload and real filler space. A phone can attempt an initial adaptive camera. Extra cameras require successful motion evidence on the same output, a compatible grid, available memory, permission and programme reserve.
- Masked moving preparation is limited to eligible clear HEVC replays. The native composer and decoder still decide compatibility. An early Apply joins pending work. A camera needs a newer submitted timestamp before layout-only reveal. A manual quality setting overrides temporary previews. No synchronized provider preview grid has been established.
- Live prediction uses available timing and the shortest common published window. It supplies private preparation and priority hints. The live producer owns media reads, admission and the final cut. A missing or stale clock leaves ordinary playback in control. Protected playback retains its existing authorized producer and secure surfaces. Neither a manifest probe nor a single submitted frame qualifies as moving video.
- GrandVisor Cast needs an updated receiver for the additional motion receipt. The Google custom web receiver requires its separate hosted bundle update. Each signed candidate carries the matching web files in the separate `grandvisor-cast-receiver` workflow artifact. Older receivers continue with their existing protocol. Baked frames already queued must drain. Track the receiver receipt separately from the physical picture and sound.

Run `python3 scripts/a6_report.py recording.zip` on one exported recording at a time. It reads full selection reports, not duplicate log summaries. Groups separate controller, device, local output path, speed, preparation ceiling, live or replay and whether the requested onboard was installed at choice. The report retains missing measurements. An all-attempt p95 is unknown when fewer than 95% have eligible evidence. Receipt timings cover only responses that arrived. Check missing receipts, continuity, correct identity and physical playback separately.

The candidate workflow checks the Kotlin admission, cancellation, clock and recovery policies, the Cast protocol and packaging, and the synthetic HEVC pixel and AAC fixtures. `scripts/check_picker_fragments.py` verifies programme continuity across the alternating fragments. `scripts/check_a6_preview.py` verifies known moving crops on one fixed clear canvas. These tests cannot certify provider rendition compatibility, live availability, secure output or device scanout.
