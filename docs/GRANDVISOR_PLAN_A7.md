# A7 · Can a fresh onboard move in under 100 ms?

**Current playback on rustnativev3** · The app no longer runs a background
270p camera pool or offers a full-grid capacity test. A separate [shared grid check](#e--shared-grid-check) tests for one authorized source.
The generated-media experiments below describe the original lab. See [current camera preparation
and checks](#camera-preparation-and-checks-on-rustnativev3) for production playback.

**Original decision window** · 27 December 2026 11:33:23 UTC through **29 December 2026 11:33:23 UTC**. Two calendar days including setup, failed runs and waiting for devices. No extensions or resets.

**Baseline** · [Successful signed candidate #149](https://github.com/cooldarshak/GrandVisor/actions/runs/52084551513) on `rustnativev2`, commit `3ce1a7e0f1207246c7d0e7e12d6609bd3a11474a`. Start `rustnativev3` here. Keep the release player, app settings, Cast receivers, credentials, signing and release workflows untouched. Use a disposable lab package, generated content and read-only CI. No second player, spare video decoder or hidden decoded camera in the fresh cohort. No rollout from this plan.

## Decision to make

Is the delay dominated by source readiness, by waiting for an independent compressed picture, by player queues or by output presentation? A Rust rewrite is justified only if a measured improvement survives the same source, phase, device, continuity and resource checks. Do not infer another app's implementation from its UI.

Build #149's PickerPredecodeBenchmarkAndroidTest uses synthetic 1.92 s fragments. Its immediate arm recorded 0/4 under 100 ms on each of phone31, tv31-lowram and tv31-standard. The prepared control and the direct decode instrumentation test answer different questions. Neither supplies a three-way comparison. Retain #149 as historical context only.

## Three experiments

| Arm | Mechanism under test | What would justify going further |
| --- | --- | --- |
| A · Media3 | Use the repository's Media3 version, ExoPlayer and its standard video renderer. Choose the first still writable independent picture in the source. Instrument ahead-of-playback loading and renderer consumption. | If this passes, retain Media3. A custom engine adds unnecessary risk. |
| B · Hybrid Rust | Keep the same Media3 player and renderer. Have Rust own the deadline, admission and camera decision on the compressed sample path. Limit speculative queueing, preserve monotonic timestamps and feed the incumbent until the first writable eligible frame. Count decisions actually consumed. | Compare A to B at identical phases. Attribute any difference to the combined scheduling change. A language-only conclusion needs an identical Kotlin or Java scheduler. |
| C · Direct MediaCodec | Reuse B's Rust policy and source bytes. Own input and output buffer timing directly, reference the same audio clock, release by presentation time to the same display surface. Record output lateness and lifecycle. | Compare B to C. Only investigate a larger replacement if C alone qualifies with a repeatable advantage and no continuity or resource regression. |

All three use the same audio source and output policy. An independent PCM test track isolates video scheduling. Label it explicitly and subsequently require integrated programme audio before a production decision. One video decoder starts once and stays alive from programme start to end. Record codec name, creation, release, reconfiguration, flush, seek, pause, generation and errors. A skipped device is unverified.

## Inputs and controls

1. **Lower-bound screen.** Use small, clear, synthetic synchronized HEVC streams. Pre-encode alternative complete layouts with identical moving programme content, different driver colours and advancing marks. Select a previously absent onboard at a random time, then prove the requested identity and motion in presented pixels. No transcoding during playback. This favourable test removes download, authorization and live composition costs. It cannot certify production feed stitching. Verify dimensions, codec configuration, timestamps and closed access points before use.
2. **Entry spacing.** Start at 1,920 ms as in the historical fixture. Repeat at 960, 480, 200 and 80 ms for sensitivity, using 96, 48, 24, 10 and 4 frames at 50 fps. These are experimental inputs. Check actual lawful stream entry spacing separately. No assumption that the provider exposes a shorter interval. Measure phase at choice, next legal entry and the first entry still writable after read-ahead. If no path can reach the deadline, keep playback running and count the miss.
3. **Readiness classes.** Report independently (a) an already decoding hidden feed revealed as a positive control, (b) a nominated compressed feed warmed before Apply, (c) surprise choice with compressed bytes locally available and no prior decode, and (d) surprise choice requiring a new request. Count only c and d as fresh and publish them separately. Include a controlled HTTP response with a delayed first byte and an authorized real-network sample where available. A missing byte, key or legal entry at 100 ms fails that trial. Do not delay the starting clock, score a thumbnail, replay old pictures or mix warmed results into the fresh denominator.
4. **Escalation after the screen.** For surviving combinations test actual independent onboards through the existing Rust composer with 1080p50 programme and 270p, 540p and 1080p candidates. Check codec and tile compatibility, two and multiple simultaneous additions, separate readiness per camera, manual Apply and Smart Director. Test replay and live independently. Do not assume future live media. Include limited bandwidth, jitter, seek, cancellation, pause/resume and a ten-minute soak with map and tower running.
5. **Profiles.** Run paired API 31 phone and 2/3 GiB TV emulators. Repeat qualifying cells on physical Android phone and TCL TV. Record hardware decoder, display refresh, memory, CPU, dropped frames, thermal state and audio route. Test clear and authorized protected playback separately, including GrandVisor Cast and Google Cast where supported. Measure from sender action to receiver display. Preserve secure output and existing boundaries. Never export protected pixels, media, account details or keys. AVC single-decoder stays on hold. Miracast remains retired.

## Measurement contract

Use the same seeded request phases and media across arms. Rotate order across profiles. Log actual choice phase to detect missed targets or bias. Run one arm at a time. Reset between arms and establish moving main video plus advancing audio before each independent addition. Separate startup from additions. For overlapping events use one row per requested camera.

| Point | Evidence |
| --- | --- |
| T0 | Original tap, automatic decision or scripted surprise request on a monotonic clock |
| Ready | Request, first byte, last required byte, initialization, authorization and independent picture available |
| Cut | Current media time, submitted horizon, first legal and first writable PTS, chosen PTS, decision owner and cause of any skipped entry |
| Decode | Compressed submission, output ready and release, codec counts and clock drift |
| Present | First correct new driver frame followed by a second distinct advancing frame, main still moving. Score the second confirmation minus T0. Retain both times. Texture readback is a lab proxy. Physical proof requires observed display motion and audible continuity. |
| Continuity | Maximum programme presentation gap, audio head progress, underruns, discontinuities, dropped frames, buffer and memory peaks during each selection and the whole run |

End a trial at confirmed movement or timeout. Keep wrong, late, aborted, black, frozen or missing presentations in the denominator and list failures. Missing instrumentation cannot pass. Distinguish clock estimates, decoder callbacks, texture observations and actual display. Record raw rows, fixture hashes, revision, profile, sample size, under-target count and nearest-rank p50, p95 and worst. Treat timeouts as lower bounds. Never substitute predicted latency for an observation.

## Gates and stopping rules

- **Fresh motion.** For each arm, device, source spacing and readiness class separately, require at least 95 of 100 randomized attempts strictly below 100 ms, p95 below 100 ms and no correctness failure. Prespecify 100 trials per qualifying cell. Start with a short paired screen. Six deadline misses make a 95/100 pass impossible. Stop that cell for futility after the paired screen and report only observed samples. Still run all three arms and shorter-spacing diagnostics. Small samples never qualify.
- **Playback.** Require one continuously owned video decoder, zero resets, zero interrupted or replaced main feeds, zero black or wrong frames, no main presentation gap above 100 ms, no audio underrun, no audible gap above 20 ms, and no audio restart or seek. An advancing software clock alone cannot prove sound. Use independent synchronized capture for physical confirmation.
- **Startup and cost.** Report choice-to-first-moving-programme and audible start separately, with a one-second local target. Require no added stalls, no runaway queue, stable memory in soak, and no sustained CPU, bandwidth, quality or TV responsiveness regression against A. No extra hidden work without a measured device budget.
- **Hour 0–6** · Freeze baseline, fixtures, scoring and negative controls. Verify detection fails on wrong or static pixels and absent audio progress.
- **Hour 6–24** · Run A, B and C on identical local media. Account for time lost before versus after the next legal entry. Publish early failures.
- **Hour 24–42** · Repeat surviving cells, stress network and real composition, then authorized hardware and receiver checks. If all fail at source spacing, prioritize cause isolation and stop expensive qualification.
- **Hour 42–48** · Freeze evidence, report unsupported or missing cells and decide. End earlier on decisive failure. Cancel outstanding trials at the deadline. No automatic restart, signature, merge or new implementation phase.

If all arms miss with local bytes, a network speedup alone is insufficient for those inputs. If only short intervals pass, establish real source support before any further engine work. If only predecoded reveals pass, describe them as prepared switches. If C cannot beat B without harming the programme, keep Media3. If evidence is incomplete, retain #149 playback and report the unanswered question. A separate reviewed proposal is required for any production change.

## Follow-up inside the original window · moving previews

This reopens the prepared-camera question under a new 700 ms objective. Preserve the original three-arm decision, 100 ms results and hard stop. Run only the isolated Media3 package. No production, signing or receiver changes. Use one continuously advancing HEVC texture, a Media3 PCM track and a 96-frame closed group at 50 fps. Distinct 480×270 regions carry moving patterns, identity and an optical phase. A pre-encoded composite deliberately excludes network and live stitching. Programme resolution is 960×540. All trials use the same main picture and sound at a given timestamp.

| Case | Choices per emulator | Decision |
|---|---:|---|
| Fresh local | 8 stratified phases | No onboard in the decoder at intent. Choose an absent driver from local compressed bytes. |
| Visible picker | 8 | Open from programme only. Require all four visible and advancing. Enlarge the chosen crop directly, then verify its 960×540 replacement separately at an aligned entry. |
| Director | 10 | Schedule battle, pit entry, pit exit, restart and incident hints with 2.6 s and 450 ms leads. Bound synthetic predictions by TV class, headroom and observed playback health. Count predicted misses separately. |
| Background | 8 and 25 | Include every camera in the decoded picture from startup. Keep them hidden until selection. Prove every slot advances before selecting each once in shuffled order. The largest case models 22 drivers plus three additional feeds. |

Time through two distinct, synchronized destination barcodes after the request and audio-head progress. Report first picture, second picture, time from opening the picker, and upgrade separately. Use nearest-rank p50 and p95, strict under 700 ms and a 1,000 ms p95 ceiling. Prepared promotion also has a 200 ms objective. Count missing trials against the planned total. Apply the same one-decoder and continuity gates as above, including 100 ms maximum observed programme gaps, across each entire cell. Report local byte, CPU and memory observations. Results describe the small feasibility screen only. Real service traffic, licence times, real composition and physical screens and speakers require separate proof. The recorded official app timings end at first picture and begin at visible acknowledgement.

### Separate all-driver composition control

Test a sixth case, pool22, with the unmodified GrandVisor Rust Atlas writer. Independently encode the main 1920×1080 region and 22 distinct 480×270 regions using padded, motion-constrained, generated inputs. Verify their output markers with FFmpeg, then use the same remuxed 96-frame output on all three Android profiles and select all 22 slots once each. This exercises the real host composition algorithm ahead of playback. Its Android timing excludes fetch and composition. Keep the 25-preview pre-encoded stress test separate because the Rust writer currently accepts at most 24 input tracks including the main programme.

### Compact follow-up after the overload screen

The first all-driver phone trial lost unambiguous programme motion. Both TV profiles showed stalls with the large input. Preserve those failures. Run a separate 960×810 layout on each profile with a 960×540 programme above two 480×270 slots. Reduce steady video admission from 300 to 120 ms ahead. Keep a separate PCM reserve. This compares combined policies, so a change cannot be attributed to either pixel load or queueing alone. Repeat eight stratified fresh choices, 100 alternating prepared promotions from two moving previews and ten scripted event decisions. Use the same clocks, 1,920 ms groups and continuity limits. No pooling with the first run or relabelling prepared work as fresh.

### Paired queue control

The 120 ms run recorded repeated buffering transitions. Repeat its compact cases, phases and deadlines with the previous 300 ms video lead, changing no other timing policy. Keep the negative short-queue result as a separate series. Require the same full-run continuity checks, regardless of selection speed. Stop this feasibility comparison here. The existing production queue is unchanged.

## Additional 700 ms investigation within the same two-day limit

These A–D labels refer to the follow-up questions. The original three engine arms above retain their original results. [Evidence, scripts and device instructions](a7/switches/README.md).

| Question | Test | Decision rule |
|---|---|---|
| A · Show a moving preview first | Check two synchronized pictures of the selected 270p region, enlarge that region, then confirm the replacement at 540p. Record both selection time and time since opening the picker. | A quick selection from a moving preview counts only as a prepared switch. Keep the programme moving during the quality change. |
| B · Choose a small set before selection | Start with two slots. Rank focused, visible, battle, pit, recent and favourite drivers. Shrink immediately on pressure and recover gradually. Include short and long leads and decisions outside the pool. | Report ready coverage and every missed prediction. Reject admission policies that cause programme gaps or undermine the main audio. |
| C · Check the actual sources | Inventory authorized logs, inspect local clear HEVC and playlist controls, and ask the unmodified Rust writer to combine equal and unequal entry patterns. Include a fresh HTTP control. | Require compatible main and onboard access points with measured timing and available bytes. A resolution listing alone cannot qualify a route. |
| D · Keep the next entry writable | Compare selection at extraction and at the Media3 codec input, retaining independent audio reserve and the same fixture. Compare 96 and 24 frames at 50 fps. | Count lost entries and motion strictly below 700 ms, separately from continuity. No changes to buffers already owned by the decoder. |

Use twelve selections per cell on each of three emulators. This is a cause-isolation screen with deliberately sampled near-boundary requests. Preserve the earlier continuity gates and hardware requirements. A successful CI job only means the screen produced the expected records. The original hard stop, production freeze and authorized playback restrictions still apply.

### Follow the bytes through the first cut

Keep a full-response control. On the host, send a generated 270p fragment over a delayed local connection, use the native prefix validation and continuation checks, verify the full parent and compare all decoded pixels. Test a paced host decoder with 300, 600 and 1,100 ms until the next entry. The host has no audio or display.

For Android, repeat the same generated packet transport with early and full admission. Require data arrival logs for every request, one video decoder and an advancing main picture and audio head. Record first nine pictures available, last byte, entry frame, first and second presented pictures and continuity. Test nominal 300, 600, 620, 640 and 1,100 ms leads. This deliberately oversamples the expected crossover point. It cannot estimate real-world coverage. A recorded motion before the last byte proves only that this fixture can start without a full response. The live service, protected streams, receivers and physical hardware remain separate decisions.

## Camera preparation and checks on rustnativev3

Keep the existing Media3 player, audible programme and single video decoder
on composed playback. Use an authorized session. Check each playback owner
separately on clear and protected streams, for both live and replay. Keep
credentials and media URLs out of exported evidence.

1. On clear HEVC replay, the app can read authorized camera headers while
   idle. A picker viewport, focus change, favourite or forecast can prepare
   compressed media. In Moving cameras mode a settled open picker can
   reserve two masked camera regions on a healthy adaptive phone owner.
   A TV requires proven space. Only a successful moving submission on
   the current output permits growth. A per-feed quality override stays pinned.
2. Reveal only selected, authorized cameras on advancing frames of the current
   masked picture. A stale grant, seek, changed output or unready picture loses
   the instant path. Count the regular switch in its own readiness class.
3. Use a bounded private replay lookahead based on observed read time for
   Smart Director. Confirm the event at the displayed clock before cutting.
4. For an eligible clear fragment with a known extent, try a bounded suffix
   range against the same HTTPS resource with a strong entity validator.
   Compare arriving bytes and still verify the complete fragment. If the
   response lacks an ETag, permit a single exact-length, identity-encoded
   HTTPS 200 body. The native parser must prove an isolated clear moof
   and explicitly sized mdat with exact sample coverage before packaging
   independent units. Check the trailing index and complete parent at EOF.
   A failed final check rejects that parent. Never mix responses or cache
   a partial object.
5. Keep an imminent replaceable entry unread for up to 150 ms while an edit
   is pending. Retain 145 ms of queued media and require more than 225 ms to
   the entry, more than 60 ms beyond the renderer read position, an advancing
   programme and a fresh prepared resource. Recovery cancels the extra time.
6. After a stable reveal, request the preferred quality on a compatible one-decoder
   cut. Preserve other visible heights and keep the preview when unavailable.

### Run on the phone

Enable diagnostics and use a single audible broadcast at 1× in Single
decoder mode. For the scripted fresh-add check, follow the
[previous keyframe trial](A7_PREVIOUS_KEYFRAME_TRIAL.md). Use a separate
session for manual additions and Smart Director.

First allow playback to settle without an edit. Inspect the installed
source labels and decoder count. Camera headers may appear as
`A7_HEADERS` with `video=false`. The current picture must keep its original
visible selection. While scrolling, verify the old preview strip clears.
After settling, the decoder may contain masked cameras. Verify that no
camera enters the visible selection until Apply. Repeat with a cancelled press and confirm
that any already armed picker cut retires without revealing the camera.
A recent removal can keep a source temporarily available for undo.

For manual verification, open Feeds, wait about
two seconds and add one of the first two drivers. After the picture settles,
add a different driver farther down the list immediately. Repeat with distinct
drivers across different positions. Then enable Smart Director and play through
a battle and overlapping stops. Keep the programme audible. Export every rotated
file for the session from Download/Pitwall.

Inspect A7_PICKER, A7_SUFFIX, A7_PREFIX, A7_CUT and A7_UPGRADE alongside
SELECTION_RESULT_SUMMARY. Group moving, preparing, compressed-only and
unexpected additions separately by the recorded readiness. A tap does not
establish a cold selection. Include preparation from the first choice and
measure the Apply handler separately through the second
distinct matching EGL submission. Director measurements start at the selection
trace. Preserve failures and unconfirmed motion in the denominator. Report
strictly under 700 ms separately from continuity. Require one surviving video
decoder, steady programme ownership, audible output, zero underruns or sink
errors and no video gap above 100 ms. Missing evidence is inconclusive.
An EGL submission is not a physical display or speaker measurement.


### Measuring camera readiness and playback between edits

The phone and eligible TV picker use one additional display surface on the
existing clear HEVC renderer. The main swap goes first. At most ten times
per second the picker draws already decoded crops for the current source
revision. No additional video decoder, preview player, protected surface
read or CPU frame copy is required. A busy surface drops preview work.
Keep the original accessible grid and TV focus order. Under pressure or
on a constrained TV retain the ordinary grid. The local preview surface
is excluded from protected, live and Cast output.

Smart Director may prepare compressed inputs for overlapping events.
Publishing a visible camera still needs a current event, offer, playback
clock and output. A prediction alone cannot install a source. A picker
splice that the loader has already claimed must finish behind its mask.

On an eligible add keep the current renditions of visible cameras. Use the
advertised 540p rendition for new driver onboards unless the user has
selected a lower global setting or pinned a per-feed preference. Use the
same effective request for private preparation, selection and diagnostics. Prefer an already prepared source. Raise temporary
quality independently after the current selection and sibling holds settle.
The running picture stays visible. An upgrade gets at most two attempts per
camera and installed projection. Verify actual dimensions with A7_INITIAL,
A7_COMPRESSED and A7_UPGRADE. If the new feed has an incompatible frame
rate, decoder size or tile layout, retry that feed at a compatible equal or smaller rendition
and keep the programme at its installed quality. A7_PICKER_FRAME records a submitted strip.
Only the synthetic emulator test reads back Android test pixels. The signed
workflow independently decodes the capture fixture using FFmpeg and checks
all 50 pictures from each crop against the two original HEVC tracks.

For automatic Director edits, prefer a compatible small onboard during the event. Preserve the programme, manual feeds, audio owner and explicit pins. Check `DIRECTOR_RENDITIONS` for actual heights and `DIRECTOR_RELEASE` for the duration since camera and joint submission. A Director-triggered cut without verified network ownership stays outside the fresh manual cohort.

Run `python3 scripts/a7_camera_evidence.py path/to/full-session.zip` locally.
Give the analyzer each rotation once. Groups overlap. The installed and
absent groups measure membership before the edit. Only verifiedNetwork
identifies observed post-Apply transfers. Batch edits are counted separately.
Percentiles use nearest rank over confirmed motion. The median is shown
separately. Both deadline counts keep unconfirmed attempts in the denominator.
A7_TRIALS includes interrupted attempts. A7_SESSION uses cumulative callbacks
and samples across edits. An unknown counter interval, intentional seek or
change of owner splits or invalidates the observation. Inspect the whole
session alongside every switch. An empty flag list cannot prove physical
display or audio continuity.

Across the supplied #155–157 phone recordings there were 59 individual adds
and one batch. All seven already installed cameras moved in under 100 ms.
Of 52 absent cameras, 47 had confirmed motion, zero finished in under 700 ms
and two finished in under 1,000 ms. In 50 of the 52 the first observed
unread boundary was at least 700 ms away. These are historical observations
from different recordings. They provide no timing result for this candidate.

### Smart Director readiness by playback owner

Inspect `DIRECTOR_READINESS` before admission. Count each distinct driver
needed per event, excluding already visible drivers. Keep pending,
unavailable, unverified and compressed-only requests in the denominator.
Only an already moving camera counts toward the numerator. A pending
camera needs a presentation receipt before it can count toward coverage.
Report joint coverage of a pair separately.

| Playback owner | Clear | Authorized protected |
| --- | --- | --- |
| Android phone | On replay check a fresh addition, a press, a cancelled press and an undo. On live check published windows only. | Keep the authorized rolling composition and secure surface. Check retirement when the event ends. |
| Native Android TV | Repeat with D-pad focus and low-memory limits. Focus alone must leave the installed picture unchanged. | Verify the original secure host and audio owner remain active. |
| GrandVisor Cast | A new native Director load must show every source once. A later layout edit may temporarily hide an installed camera for undo. Check the paired receiver’s submission and programme counters. | Require the TV’s authorization, secure output and matching playback clock. Retain the current programme if the receiver declines a change. |
| Google Cast | For sender-composed playback check the sender’s source set and verify picture and sound separately on TV. | Standalone receivers provide no secure per-camera presentation receipts. Preserve playback and record the evidence gap. |

Run these checks separately for live and replay. Compare fresh additions,
compressed hits and moving promotions. Include the time from detection
or choice through preparation and confirmed movement. A receiver receipt
alone cannot prove physical display or audible sound.

## Follow-up to the 161 phone recording

### Visible onboards and layout

In **Race data → Overtakes → Smart Director**, **Visible onboards** controls
the number of driver windows Director may fill alongside the main feed.
The initial limit is four on a phone and six on TV. Choose one through nine.
Manual onboards use display space and stay under viewer control. Reducing the
limit can retire a whole automatic pair together. The playback owner still
enforces its decoder, authorization and headroom limits. A temporary picker
preview or undo still occupies decoder space.

Both **Map + wrap** and **Map + columns** use one side column for one through
four visible driver onboards. Adding the fifth opens the bottom row in
Map + wrap or a second side column in Map + columns. Removing the fifth
returns to one column. The main picture, auxiliary channels, temporary previews,
map and tower do not trigger expansion. For example, main plus four drivers
is still one column. The tower retains its own space. The track starts over
the broadcast logo on the main picture, just as in Main + strip. Move or
resize it freely. Its saved position is specific to the layout and orientation.
Showing or hiding the track leaves every video rectangle unchanged.
An automatic, crowded Main + strip or TV view can use columns without
rewriting a saved layout or changing a manually arranged scene.

### Camera changes and reproduction

The phone recording reached ten visible feeds with F1 Live at 1080p and
silent onboards at a mixture of 270p and 540p. The old removal check compared
those installed sources with inherited requests. It repeatedly rejected
compatible scenes. The fixture in `director-161-closures.csv` stores selection
number, relative time, event category and outgoing window mask for the
633 rejected removals. No account data, offers or media are needed.
`Director161RegressionTest` evaluates each row against the original installed
scene. The negative control uses inherited 1080p requests. The corrected
path uses the actual Director choices bound to that generation. It also
checks suppression across repeated incompatible requests and re-evaluation
when the scene changes. This replays decisions, not hardware playback.

* Check an expired battle followed by a pit entry. An authorized,
  moving source retained for undo can take the outgoing slot in one publication. Otherwise
  the expired windows close first. A retained programme can use the normal
  manual removal path if the resolution check declines. It must never take
  a stop-and-restart fallback.
* Check a predicted pass, confirmed pass and battle with only one free slot.
  If both sides are missing, wait for both. If one is already visible, add
  the other. Check two simultaneous pit entries during a cold battle. An
  authorized waiting entrant gets priority over an unrelated ordinary cut.
  Compare DIRECTOR_PIT_FIELD, DIRECTOR_VIEW_DETECTED, DIRECTOR_CAMERA_SUBMITTED
  and DIRECTOR_RELEASE. Check the programme and any pinned feeds throughout.
* For a cold clear HLS replay, check earlyAudio in ARCHIVE_VOD_STARTUP_PHASES.
  A single programme may start its audio playlist alongside video setup when
  the offers agree. The normal transport scope, DRM and timeline checks
  still apply. Measure time through moving video and advancing programme
  audio. Overlapping phase durations must not be added together.
* Check firstMovingFrameTiming with the total input-to-confirmed-motion
  interval. It separates queue arming, the Media3 metadata callback, texture
  latch, EGL submission and the next advancing frame. A missing or out-of-order
  interval stays unknown. The callback does not prove decoder completion.
  An earlier local cut requires exact group, queue and reserve checks. A
  cache miss must fall through to the prepared cut without another read
  for the earlier group. Separate fresh requests from moving promotions.

### Checks by playback owner

| Owner | Clear | Authorized protected |
| --- | --- | --- |
| Phone | Check replay hide, replacement, local cut and startup. Check live changes against published windows only. | Check rolling live and replay additions and removal with both the secure host and audio owner retained. |
| Android TV | Repeat the four-to-five crossing with the map and tower. Check remote focus, dropped frames and starvation under conservative decoder budgets. | Verify secure-window retirement on an eligible rolling composition. A fixed or unqualified owner must retain its current programme. |
| GrandVisor Cast | Check both sender composition and confirmed paired receiver windows. Include a fixed receiver map when crossing five. | Require receiver authorization, installed layout and presentation receipts. The receiver may decline a new source. |
| Google Cast | On a sender-composed route compare the sender log with actual TV output. | Standalone protected receivers still lack the required window controls and remain deferred. |

Run live and replay separately wherever available. Watch for continuous main
picture and sound, one video decoder on composed routes, no underruns and
no gaps above 100 ms. Physical output and fresh-add latency require
new device evidence.

## Follow-up to the 162 phone recording

The four phone recordings were clear HEVC replays. In Australia the timing
feed reported TSU, ALB, HAM, GAS and ANT in the pits together. The first
TSU request took 7.55 seconds to arm and another 3.51 seconds to reach the
codec. ALB and HAM shared a request that expired when ALB left. The phone
default allowed four visible onboards. A controlled trial sustained four
hidden 270p cameras and timed out attempting five. That timeout did not
establish a hardware ceiling.

### Changes and checks

1. **Automatic capacity.** Auto permits up to nine onboards, subject to the
   route, viewer-owned feeds, decoder, buffer and thermal limits. An explicit
   limit survives an update. Select Auto to remove a saved limit.
2. **Layout.** Check 0 → 1 → 4 → 5 → 9 → 4 → 0 in both map layouts. At
   zero the programme reclaims the side column. With the test tower width
   of 633.7 pixels on a 2316 × 1080 screen it measures 1682 × 946. At five,
   Map + wrap moves the main picture to the top and puts cameras below it.
   Map + columns divides the side column. The track floats on the
   receiver as well. Check dragging and restoring the map in both layouts.
   An explicitly reserved pit panel still has its own space.
3. **Visible cameras.** A pending automatic camera reserves capacity. Count
   it toward the fifth-camera transition after first picture submission.
   Keep hidden and manual camera accounting separate. A paired receiver
   must acknowledge the layout before receiving coverage credit.
4. **Pit visits.** Replay the eleven field reports in
   `app/src/test/resources/director-162-pits.csv`. Timestamps are relative
   to the first reported pit for each race. Check the five-driver overlap,
   expiry of ALB while HAM remains and immediate promotion of ready siblings.
5. **Preparation and switching.** Independent confirmed requests may prepare
   compressed inputs concurrently. Give programme reads priority. Commit
   ready windows together and keep the two sides of a battle together. Never
   require a different cold event to remain active for this edit to succeed.
   If the original replay probe ages out, a queued internal IDR may justify a
   bounded read in the current parent. Only the common index after that read,
   a matching lease and the current renderer watermark may authorize a cut.
6. **Forecasts.** Prepare compressed inputs for active pits and battles.
   On finite replays a healthy reserve allows up to ten seconds of lookahead.
   Live timing uses published windows only. A missing incoming window cannot
   veto another driver's overlap with the current programme and visible sources.
7. **Programme protection.** Keep the installed main rendition when it
   matches the preference. Preserve viewer overrides. Defer automatic cold
   reads during recovery or insufficient reserve. Reject an incompatible
   edit without replacing the playing scene or the audio owner.
8. **Useful coverage.** Inspect `DIRECTOR_EVENT_COVERAGE` per event and route.
   Compare first complete coverage, remaining event time and time with all
   participants submitted. Gaps over 1.5 seconds are unsampled. End the
   interval at a seek or output change. An EGL submission or receiver report
   cannot prove what the viewer saw or heard.

### Validation boundaries

| Owner | Clear replay and live | Authorized protected replay and live |
| --- | --- | --- |
| Android phone | Check both layouts, five pits and sudden additions. Compare a queued replay read with a published live window. | Keep the secure host and programme audio owner. Use compatible rolling windows only. |
| Android TV | Test the same transitions with map, tower and D-pad input. Check conservative optional read limits, frame gaps and low memory. | Require a qualified secure renderer. Keep the current programme where simultaneous changes are unavailable. |
| GrandVisor Cast | Check a retained scene, a new pit entrant, a shared battle, receiver receipts and live clock alignment. | Require matching authorized offers, secure session and actual receiver acknowledgments. |
| Google Cast | For sender composition check the baked programme, then compare actual receiver output with sender observations. | Use supported secure output only. Standalone protected Chromecast remains deferred. |

Run the real-device checks separately from the host fixtures and local
fragment emulator benchmark. The admission replay tests decisions independently of
network delivery. Measure from choice through moving presentation as well as
from Apply. Report moving promotions, compressed hits, fresh network additions
and unverified requests separately. Log failed and expired attempts too.
Confirm a single video decoder through edits, no programme rebuffer, no audio
restart or underrun, and no unexplained presentation gaps above 100 ms.


### Changes following the build 178 phone recording

The two-day experiment ended without qualifying a cold latency guarantee.
In the 16 measured cold trials the fastest confirmed motion took 1,181 ms
and the median was 1,774 ms. The new target is strictly below 1,000 ms.
Keep the 700 ms result as a separate count. No fixture closes either target.

| Priority | Implementation and evidence to inspect |
| --- | --- |
| 1 | Remove transport type, pricing and Data Saver decisions from playback. Check the current authorization and connection epoch before reuse. A cancelled or rejected launch cannot count as coverage. |
| 2 | Verify the exact master, media playlist and initialization together before reporting ready in A7_HEADERS. Reuse requires the same session, URL, scope and freshness. This pass reads no camera video. |
| 3 | Begin compressed media work on settled interest, a press or a timed forecast. Recheck the actual parent before opening video. Use request receipts to distinguish early transfer and genuinely cold I/O. |
| 4 | For a previous group with recent body progress recheck the owned cut and allow at most one additional 80 ms completion interval within the remaining proof window. Inspect A7_PRIOR and graceMs. |
| 5 | Allow up to three early ordinary packets toward a longer decode reserve. Inspect actual output depth, not merely input submissions. Keep the original cut on a short or uncertain reserve. |
| 6 | Fit the actual mixed camera sizes against the coded cell budget before requesting alternatives. Protect the programme, user pins and audio. Never retry a capacity failure with a larger camera. |
| 7 | Check independent indexed entry data and partial transfer eligibility separately. Inspect A7_RECONSTRUCTION, the actual proof, queue replacement and EGL motion for the same edit. A mode label alone proves no gain. |
| 8 | A settled picker may use the existing decoder for a masked pair. Reveal just the requested cameras on matching advancing output. Test selecting either member, both, scrolling away and cancelling. |
| 9 | Rank both members of predicted events together. Prepare headers for a distant event before it reaches the video window. Re-evaluate on the displayed clock. A different opponent or event survives an earlier dismissal. Alert preferences no longer reset Director tracking. |
| 10 | Reduce marker and tower updates and optional preparation under heat. Keep media timing and input independent. Measure frame deadlines with the map and tower enabled. |

### E · Shared grid check

Enable diagnostic logs and start a real race with an audible programme.
Open **Layout → Diagnostics → Show advanced diagnostics → Camera timing → E · Check shared preview grid**.
This inspects the shared PLAY response that belongs to the current session.
It records bounded field counts and signal categories without disclosing
media links. A still image, thumbnail list, separate drivers or ordinary
tile boundaries do not establish the proposed 5 × 5 moving grid. A missing
signal is evidence about this response only.

Only a single unambiguous, explicitly synchronized mapping with valid,
non-overlapping display-pixel rectangles can be sampled. The parser's
supported schema is a hypothesis covered by fixtures. It is not a documented
provider contract. If available, choose **Test mapped grid with main feed**
on a steady, single-decoder clear replay at 1× with Smart Director off.
Inspect the first four sampled regions, the ordinary programme and audio.
The check observes advancing submitted frames. It cannot attest that each
crop shows the right driver or that its pixels moved. Remove the grid feed
after the test. No standalone transcoder, independent preview player,
invented endpoint or guessed assignment of drivers to cells is used.

| Playback owner | Scope of this check and next evidence |
| --- | --- |
| Phone or TV, clear finite HEVC | Validate the grant, current roster and actual geometry. An eligible adaptive owner can test a mapped source in its existing decoder. Run C and D separately. |
| Clear live, phone or TV | Inspect the offer and use only published camera windows. Check C on the live clock. No historical replay samples are injected. |
| Protected live or replay, phone or TV | Inspect authorized response metadata only. The secure output retains ownership. Verify ordinary additions, per-feed quality and audible playback with C. |
| GrandVisor Cast | Check the sender grant and the paired receiver's grant separately. Verify the paired receiver's clock and decoder receipts. No sender crop proves receiver motion. |
| Google Cast | Inspect the sender grant. Check delivered layout and playback on the receiver. No standalone protected receiver path or receiver grid rendering is asserted. |

Optional camera work can use mobile data. The same preparation preference
applies on every connection. Use Programme only to turn off speculative
camera reads. Android may enforce its own network policies.
