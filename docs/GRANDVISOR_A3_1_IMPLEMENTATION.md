# GrandVisor A3.1 implementation and verification

The [Build 1212 remediation record](GRANDVISOR_A3_1_BUILD_1212_REMEDIATION.md#candidate-implementation-and-verification) tracks implemented repairs and remaining evidence against the [consolidated scope from 6cdc301c](#consolidated-scope-from-6cdc301c). Earlier sections describe prior candidates.

**14 December 2026 update.** The [Build 1197 device audit](GRANDVISOR_A3_1_BUILD_1197_AUDIT.md) reopens ownership evidence, camera changes, continuity, player comparison, automation and measurement. Earlier completion figures describe historical local checks.

13 December 2026 • native-rust • [Plan](GRANDVISOR_PLAN_A3_1.md) • [Ledger](PLAN_A3_1_CODING_STATUS.json) • [Build 1191 baseline](GRANDVISOR_A3_1_BUILD_1191_AUDIT.md)

**All 13 expanded coding checkpoints passed local verification at `1193fedc`. Build 1196 failed its emulator gate.** [Current receipts and limits](#build-1196-and-test-repair). The failed phone run remains part of the history. Packaged and physical acceptance are open. Replacement requires a reproducible Rust A/B win and the existing approval gates. The earlier 13 local passes apply to the prior scope. See the [revised criteria and ownership audit](GRANDVISOR_PLAN_A3_1.md#build-1195-audit-and-revised-acceptance-criteria). Media3 remains the playback owner. The Rust NDK player runs in the isolated comparison. Phone and TV acceptance, independent review and any promotion have separate gates.

The [authority manifest](evidence/plan-a3-2026-12-10/authority-manifest.md) distinguishes production owners from optional candidates. The ledger maps all 156 earlier items to 13 checkpoints. Each checkpoint records the exact changes, remaining implementation and device acceptance separately. A targeted host check can pass while other work in the same checkpoint remains open.

## Build 1195 follow-up on 13 December

The current candidate through `46f71f0b` changes ordinary finite clear replay, the campaign and the isolated comparison. It has no signed device result yet. The eight locally verified checkpoints cover the ownership audit, camera switching, session controls, archive delivery, campaign automation, measurement controls, product policy checks and tracking infrastructure. The remaining five have open coding or regression work in the ledger.

| Observed problem | Change and verification boundary |
| --- | --- |
| Five taps reached STARTING without a terminal record and two resumes refused a legacy checkpoint | Split the runner, write the launch before playback changes, expire unclaimed starts, restore temporary logging and require compatible progress. A visible refusal must leave the replay available. A started run must publish its own completion. |
| Adding a feed took seconds and an earlier read sometimes survived cancellation | A later selection waits for any transferred graph to finish publication. A replacement format probe waits up to 250 ms for real network worker exit on IO and refuses overlap on timeout. A future cancellation alone cannot establish worker exit. The tap reader separates preparation, arm, claim, opening and submission delays. |
| Missing evidence for sound or motion | Observe programme writes, sink positions, lifecycle and restart counters. Delay compositor timestamp queries and bound retries. Require advancing per-source timestamps on the same atlas. Unknown timing stays unverified. |
| Ordinary native work depended on diagnostic switches | Eligible clear multiview binds selection and archive decisions, map pose and tower order. A compatible GLES renderer can use retained sprites. The benchmark takes an isolated snapshot. Direct, protected, live, PiP and remote routes have different eligibility. |
| Temperature setting ignored by tests | Preserve raw readings while applying the effective preference to playback, comparison and scoring. A disabled app policy cannot control Android or hardware throttling. |
| Player export confused saved and qualified tests | The original export had 17 saved principal pairs. One startup pair is separate and only two of the 16 scored pairs verified. Compare serialized rows with raw arms and independent verdicts. Test AAudio drain, seek timestamps, streaming and worker retirement separately. Media3 stays in production. |

### Campaign automation after Build 1195

A3.1-10 closes for coding and local checks at `c6be247a`. The signed campaign and phone and TV checks stay open. The prior audit found five starts without a terminal event and two refused resumes. The admission journal now identifies the process so a restart cannot display an earlier start as active. The results page separates the initial player pair and shows rapid seeks, missing arms and output retirement.

The device runner checks a fresh or resumed tap against the prior journal, process, package digest, public ZIP, private checkpoint, catalogue return timestamp and final notification receipt. It reports missing storage, replacement processes and partial measurements separately. The eight runner tests simulate Android commands. The 13 publication tests use the application writer under Robolectric. The full local run passed 2,236 Android JVM tests without skips and 791 Python tests. Debug instrumentation and benchmark variants compiled. Lint passed. An actual 1,200-second device run, 250 ms visual feedback, complete behavioral coverage, physical sound and display timing remain unverified.

### Local verification of this follow-up

The last Android source edit is `28d29a1b`. The last verification-tool edit is `3ed38625`. The ledger attributes all 153 non-documentation commits since the Build 1191 baseline. No branch workflow was dispatched.

| Check | Result |
| --- | --- |
| Rust and JNI | 211 Rust tests, strict Clippy and 35 host JNI checks passed. All 161 declared JNI methods were present in each of the four Android ABI libraries. |
| Native ownership samples | Host probes recorded 1,200 bound map frames with zero legacy Kotlin pose packets, exact circuit projection, exclusive tower dispatch, 4,200 session decisions and 4,200 metadata hits. Installed UI consumption and energy savings remain unverified. |
| Android | 2,234 JVM tests passed with media fixtures, zero skipped. The race test passed another 24 consecutive runs with a deliberately delayed reader. Debug lint finished with 0 errors, 234 warnings and 10 hints. Instrumentation compilation and the benchmark variants passed. |
| Media | Five independent HEVC validations passed. The adaptive matrix decoded 1,300 pictures across 13 changes at the expected 25 fps timestamps. Luma matched on 5,700 visible camera frames including 50 replacement pictures. Two alternating camera sources were used. This does not measure real-time Android playback. |
| Diagnostics | 784 Python tests, three receiver suites and 18 standalone Pilot JVM tests passed. The Pilot also passed lint and four ABI link checks. |

The first fixture run exposed a stale network worker during a moving camera change. The successor now checks callable exit even when cancellation interrupted the original coordinator. The rerun used the stronger delayed-close test and unchanged lint detectors. Run the HEVC matrix with `python3 -B scripts/plan_a26_adaptive_hevc_probe.py "$GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR" --sources "$GRANDVISOR_HEVC_TILE_FIXTURE_DIR" --matrix` after generating the JVM media fixtures.

### Reproduce the Diagnostics checks

On a debuggable single-APK installation, use an authorized finite replay with enough remaining time and eight available cameras. Open Layout → Diagnostics with the desired action visible and leave GrandVisor in front. The following engineering commands each tap **once**. Select the matching serial from `adb devices` and a new local directory for each run. Keep downloaded results private.

```sh
python3 -B scripts/plan_a31_device_run.py --serial "$SERIAL" --action COMPLETE --output ./private-complete
python3 -B scripts/plan_a31_device_run.py --serial "$SERIAL" --action REMAINING --output ./private-remaining --prior "$PRIOR_ZIP"
python3 -B scripts/plan_a31_device_run.py --serial "$SERIAL" --action PLAYER --output ./private-player
```

Use REMAINING with an interrupted campaign on the same device, replay and settings. The test checks the installed APK digest, current foreground, action, new request or player token, and newly published artifacts. A refusal, missing admission, stale result or timeout cannot count as completion. The campaign verifier also checks the original ZIP against its separate publication and notification receipts. Exit zero covers publication and retirement evidence only. Inspect `audit.json` for coverage, failed pairs, missing measurements and the physical evidence requirement. The host tests simulate the UI and journal and check a real temporary ZIP. No device was connected for the actual taps.

For a private exported log bundle, run `python3 -B scripts/plan_a31_taps.py Benchmark.zip`. The log reader counts every manual selection and groups admission records by request. It cannot infer visible feedback from an event timestamp or saved results from a FINISHED log line.

## What changed in the app

| Area | Observable behavior | Evidence still needed |
| --- | --- | --- |
| Camera changes | Eligible clear replay prepares a future independent group, preserves explicit quality pins and rechecks ownership. Re-arming an unread group shares the existing deadline and skips the discarded group. Logs distinguish cache hits, provider failure, compatibility and deadline. | One decoder must keep every retained feed, audio and captions advancing while the picture grows or shrinks. Group timing can still delay appearance. Cancellation of the exact speculative OkHttp request is covered separately from Cronet and native transport. |
| Overlay work | The retained map candidate submits leased positions to Rust without a second Kotlin placement buffer for pose-only frames. Stationary HUD geometry is retained. The tower consumes accepted native order. Android still prepares text and rows. | Instrument remaining references per frame and compare incremental CPU, frame timing and memory. The old offscreen regression remains open. |
| Session and media | Eligible scalar controls use the Rust session identity and sequence. Native archive admission can claim a waiting lane atomically. Parsed-only playlist cache hits avoid copying raw bytes. | Validate ordinary route activation and retirement, positive payload reuse and pressure. The platform continues to own effects, network paths and lifecycle. |
| Player comparison | A complete warm primary pair can survive interruption when identities and conditions match. A fresh initial pair still runs. Camera and resize fixtures include the last picture. Separate HTTP tests target exact byte offsets, startup and moving playback. | Two additional pairs jump across real group boundaries and immediately supersede a middle-group request. Check actual switch latency, exact buffered time, final texture, audible seek recovery and real clips on device. |
| Sound | Rust may prefill PCM during video initialization. Its sink waits for a picture. Separate AAC and video events identify extractor failures, timestamps, clock skew and underruns through drain. | Measure real audible output. A successful sink write or EGL submission cannot establish that the user heard sound or saw motion. |
| Automated campaign | The private journal checkpoints every arm. A changed APK cannot skip tests using historic results. Failed selections are recorded and independent cases continue when safe. Heat can pause the run. Successful readback produces a separate publication receipt. | Verify one complete current-APK run in 1,200 s, storage failures, process interruption and resumption. A successful resume cannot establish fresh elapsed time. |

### Programme audio after a seek

The replay comparison automatically adds two audio-only pairs in opposite engine order when the normalized clear AAC sample is 1–6 seconds long. Each arm dispatches an obsolete 85% target immediately followed by a seek to 55%, then a second burst ending at 20%. It records the first accepted PCM timestamp and elapsed time to sink progress for both directions. The private comparison has a separate budget from the 20-minute campaign. In `plan_a31_player.py` read `programmeSeek` separately from `rapidSeek`. Rejected arms and unavailable clips remain visible. This test cannot establish simultaneous picture and sound, live-provider behavior or a reason to change the production player.

The same comparison now exercises joint HEVC and AAC seeks on an authorized local A/V clip covering at least two seconds. The seek window is the first six seconds or the clip duration, whichever is shorter. At 20% and 70% of that window the player supersedes an 85% request with the 55% and 20% targets. Each engine runs first once. A Rust video request advances the audio generation, discards queued old PCM and invalidates old clock samples. Media3 must report a sink flush, fresh PCM and video metadata. The checker reads `combinedSeek` and rejects missing epochs, stale timestamps, extra decoder starts, incomplete native drain, excessive skew and unmatched clips. These are internal submission and sink measurements. They do not prove that the correct picture was visible or the corresponding sound audible.

The joint seek comparison now checks the first submitted picture against a texture update on each engine's clock. Media3 supplies the release timestamp through its metadata callback. Rust uses the buffer presentation timestamp on the NDK boolean release path. Both directions need the matching first picture and a second advancing update. The report separates the gap between texture updates from the time to submit the first picture and the time to fresh PCM sink progress. Missing, dropped or ambiguous updates keep the comparison unverified. External observation is still needed to establish what reached the display and speakers.

## Reading the results

Open **Settings → Diagnostics → View benchmark results** or **Layout → Diagnostics → View benchmark results**. The dialog shows the latest saved app campaign and player comparison. Open the standalone Player Pilot ZIP there to read its synthetic results separately. Importing it cannot modify the real replay journal or authorize resume. The result is read locally. Under **Media3 and Rust NDK**, use **Export saved comparison ZIP** for the latest terminal comparison. It will refuse a stale selection or an active worker. A recovered interrupted report keeps its original reason. A failed storage write does not require a new replay run when the private report is intact.

The fresh export uses Download/Pitwall/Benchmark/PlanR. Keep the original ZIP, its `-receipt.json` file and its `-completion.json` file. The first file records time through ZIP publication. The completion file records the catalogue callback and the toast request. It does not include the time to publish itself. A missing receipt leaves its stage unconfirmed. The internal screen can confirm a frame callback, while physical playback and the visible notification still need independent observation.

* A **saved pair** is a whole app-recorded comparison. Reviewers can still exclude a pair for incomplete evidence, heat or an observed fallback. A screen with 14 steady comparisons and one timeline transition has covered all 15 pairs. The transition has separate CPU milliseconds and latency.
* A **continuity round** checks the ordered changes, replacement and restoration. Missing motion, changes in owner, extra decoders, wait indicators, unverified audio callbacks or gaps above 100 ms leave the round partial. The EGL correlation records advancing timestamps on a submitted atlas. Identifying moving camera content in each tile needs an independent recording.
* On a full eight-feed run the offline checker verifies 77 ordered add, remove, replace and restore changes over six rounds, including the longer first round. A missing action, second decoder, stalled submission, audio event or wait indicator leaves continuity unverified. Additional seek and quality actions retain their own results.
* The in-app diagnostic still checks 108 positions on the active canvas with four angles. It also checks 108 positions across two simulated canvas orientations using the loaded circuit. These additional checks reopen the serialized panel in memory and measure the visible circuit against the target within one pixel. They leave the playback surface attached. The host test includes offset canvases and control placement. Real activity recreation, physical dragging and D-pad operation still need a device.
* **No final result recorded** identifies an interrupted or still-active journal. A confirmed Android worker exit can identify a crash, memory pressure or timeout. Missing exit evidence stays unclassified.
* Use **Run remaining benchmark tests** on a compatible installation to recover missed work. A fresh full campaign is necessary for the 20-minute claim. Existing Diagnostics entry points run the sequence automatically.

## Reproducing the local audit

Run these from the repository root with private exports outside the checkout. The new tools use Python 3.11 or later. They read the existing files without a network connection. Keep generated reports private.

```sh
python3 -B scripts/plan_a31_status.py
python3 -B scripts/plan_a31_evidence.py "$campaign" --receipt "$receipt" --completion "$completion"
python3 -B scripts/plan_a31_ownership.py "$campaign"
python3 -B scripts/plan_a31_player.py "$comparison"
python3 -B scripts/plan_a31_confirmation.py "$sealed_campaign" "$receipts" "$raw_root" --trace-processor "$trace_processor"
python3 -B scripts/plan_a31_parity.py
python3 -B scripts/plan_a31_parity.py --receipts "$parity" --source "$source_sha" --apk "$apk_sha256"
```

* Use a single campaign ZIP as `campaign`. For a new run keep the original ZIP, its `-receipt.json` and its `-completion.json` together. The first receipt binds the hash of the published archive. The second records notification dispatch after a resumed catalogue frame. Its attempt ID must match both earlier files. If the completion file is missing, use a later private re-export of that same attempt as `completion`. Omit unavailable options on older runs. A successful notification call cannot prove the user saw the toast. The report preserves missing observations, feed direction, separate transition costs and p95 sample counts. Tails with fewer than 20 samples are exploratory. `cameraPreparation` records an exact retained cache hit separately from picker metadata consumption. A cache miss can use in-flight work. The checker reports it as load required.
* Each arm reports the steady playback process separately from the sampled inventory. The visible Android UID group uses cumulative CPU ticks over its own interval, in which 100% represents one core. The verifier excludes changing process identities, clock changes and counter resets. Android may restrict or cache peer PSS. Do not add the two CPU readings or count external codec services as sampled. Short-lived workers can fall between samples.
* Record inventory endpoint offsets from the playback window and battery counter resolution. Zero observed discharge, charging, missing readings and increases anywhere in the sample series yield no energy estimate. A/A observer cost and external power measurements still matter.
* The ownership tool checks declared operation counts, thread samples, direct map leases, candidate activation and shadow events. Missing or dropped counters stay unresolved. A mixture of paths in one arm calls for frame-level investigation. It cannot by itself establish that both paths ran on the same frame.
* Use one in-app replay comparison ZIP as `comparison`. The `rapidSeek` section is separate from the within-group seek. The test takes the actual three-part high/low/high timeline, issues two commands without waiting for the first and then reverses direction. It records the first submitted picture after dispatch, rejects a wrong target or extra decoder initialization, and compares the same fixture identity and boundaries. This measures video submission only. The player checker rejects a synthetic Pilot file and separates the initial pair, warm pairs, seeks and each streaming phase. It preserves partial arms and missing sink measurements. A texture or submitted picture gives internal timing only.
* Use the existing `plan_a2_physical_campaign.py` seal and receipt workflow for physical comparisons. Include a hash-bound file ending in `-a31-metrics.json` in each steady arm's artifacts. Copy the arm's cell, pair, arm, scopeSha256, apkSha256, startMonotonicNs, endMonotonicNs, physicalDeviceTag and bootEpochTag. Include independently checked booleans `actualOwnerVerified` and `cadenceStable`, measured `observerNoisePoints` from A/A and the samples. Each sample carries elapsedMs, cumulative processCpuMs, pssKiB and thermalStatus. Start at zero elapsed time. Match sampling instants and include the end. If available, record batteryPlugged, energyNwh, renderedFrames and batteryTemperatureDeciC. Energy is device-wide. The reported PSS peak is a sampled peak. No energy inference is allowed from CPU alone.
* Use the same `overlayBaseSha256` in the metrics for matched overlay-off and overlay-on arms. Hash the same device, boot, replay, channels, anchor, cadence, resolution, network, display, brightness, power state and workload settings excluding the overlay factor and implementation. Mismatched data receives no incremental comparison. The script subtracts each implementation's own overlay-off CPU before comparing increments. A/A noise, balanced AB/BA and confidence intervals remain mandatory.
* Running the parity tool alone lists 92 cases additional to the inherited physical campaign. Each subsequent JSON receipt in the ordered list contains case, appSourceSha, apkSha256, physicalDeviceTag, outcome, artifact and sha256. Store each distinct raw capture relative to the receipt file. Use OBSERVED, FAILED, UNAVAILABLE or CANCELLED and give a reason for each non-observation. A later failure reopens a case. No tool can grant independent physical acceptance or promote a route.

### Running the Android fixtures together

The phone-candidate workflow publishes the application APK, the matching test APK and `candidate.json` together. Run this command after installing both APKs on a selected test device.

```sh
python3 scripts/plan_a31_parity.py --run-installed-fixtures candidate.json \
  --serial "$ANDROID_SERIAL" --source "$CANDIDATE_SOURCE_SHA" --output private-fixtures
```

The command runs the named tests automatically and preserves a log per case. Check `summary.json` for completed cases, device or package replacement, and tests still pending. Use the on-device GrandVisor campaign for real replay, provider and performance measurements. The fixture suite uses marked and synthetic inputs.

### Reading sampled playback routes

Use `plan_a31_ownership.py` on either the full campaign ZIP or a real-route observation JSON. For a manual observation use `sampledRoutes.windows`. The latter has no sealed campaign identity. In a campaign use `sampledRoutes.actions` for the before and after snapshots. Exact embedded copies count once. Conflicting IDs are listed separately. The report separates observed metadata balances from missing readings, Cast sender observations from receiver activity, and decoder counts from presentation evidence.

For Build 1191 the tool found 120 unique actions and 83 exact copies in 26 cells. All 120 endpoints recorded one local decoder and reconciled the reported metadata bytes. There were 110 ready results and 10 recoverable composition failures. Three failed actions had fewer coded slots than selected feeds and two remained on direct playback. The other five failures were four-feed replacements or restorations that retained the same format. Successful replacement 105 changed the installed format with the same host generation. All 77 clear endpoints lacked the presented format. None of these snapshots qualifies seamless playback.

### Matching the device measurements

* `observerCalibration` in a metrics file names `report`, `reportSha256` and six `witnesses`. Supply the A/A lean and detailed windows before the workload, matched by boot, phone or TV, thermal state, overlay choices and playback settings. Missing calibration prevents a calibrated result.
* For a Perfetto capture, put the file and its SHA-256 in the existing arm artifact list. In `schedulerTrace` include `file`, `clock` set to `BOOTTIME` and `mainPid`. Set `trace_processor` to the local Perfetto trace processor executable. The query counts short-lived app workers and keeps shared services separate. Omit the option when traces are unavailable. The all-process result then remains unverified.
* Use [the steady-arm Perfetto configuration](../scripts/fixtures/a31_steady_arm.pbtxt) with a private file destination for each 60–120 second arm. Start the recording before the measured interval. It stops after 150 seconds or 256 MiB. Keep the trace private because the system process tree contains unrelated names. The checker clips scheduling to the sealed BOOTTIME interval, reports audio, codec, extraction, compositor and other media services separately, and counts the app plus its own workers. Service CPU remains system-wide. An unsupported kernel event, a first limit reading after the arm starts, or different CPU coverage leaves the stable-limit comparison unverified. A CPU policy ceiling change alone cannot identify a thermal cause.
* For each endurance capture, retain a hash-bound `-a31-metrics.json` file with the matching receipt metadata including `appSourceSha`. Keep cumulative rendered frames and the same time, thermal, battery and power fields as the steady windows. Record interrupted trials. A severe reading is reported at its first sampled time. Missing or plugged-in energy readings cannot establish a discharge benefit. The slowest interval is a sampled average, so individual pauses still need frame traces.
* The two historic identifiers `TCL_55C655` and `TCL_G09` denote the model and device name of the same target TV. Check the physical device tag in both reports. Another TV, an emulator or a phone cannot qualify it.

### Measuring a TV or a powered device

Use a calibrated external power meter for the whole device when a battery counter is absent. Put the meter file in the arm's sealed artifact list. Add `externalPower` to the corresponding metrics with `file`, `calibration` and `calibrationSha256`. The calibration file must identify the meter and reference using `meterTag` and `referenceTag`. Record `meterMilliJoules` and `referenceMilliJoules` for the same calibration interval. The meter file must identify the same meter and match the source, APK, device, boot, workload, arm, cell and pair. Use `scope` of `WHOLE_DEVICE` and aligned `BOOTTIME` as the `clock`. Each element of `readings` contains `monotonicNs` and cumulative `milliJoules`. The first and last readings must span the exact capture. Keep clock alignment and reference calibration evidence available for independent review.

For meters with their own clock, use `METER_MONOTONIC`. Add `bootBeforeNs` and `bootAfterNs` to every reading, measured on the device immediately before and after taking it. Capture at least one reading wholly outside each endpoint and at least two inside. The device clock brackets must be ordered without overlap. The smallest possible discharge uses the two interior readings nearest the endpoints. The largest uses the surrounding readings. The checker reports these limits and the possible change in power. A window with different lower and upper bounds supplies no point estimate to the energy comparison.

The checker scales the measured energy difference by the reference-to-meter ratio. It rejects resets and mixed meter calibrations. A TV result measures total wall energy including the screen. It cannot isolate app power or establish phone battery life.

## Resume and publication

The scheduler rechecks actual actions, their order, advancing output windows, the 1080p and 540p transition, rapid seek and audio evidence for a continuity round. It verifies the six HUD windows and their playback and CPU intervals, all map positions, lock state and restoration before skipping those phases. It refreshes route and quality evidence when saving phase progress. Results from another APK remain separate. Completing remaining work cannot establish a fresh 1,200-second run.

The standalone Pilot retains an in-progress record through surface release. A stage timeout cannot be extended by entering another stage late. The private atomic file must survive a complete readback before the worker can report completion. After manual ZIP export, the launcher rereads the chosen file and checks SHA-256. An unavailable reader leaves export unverified. The private report remains available.

## Post-claim recovery

An unclaimed request can be cancelled without releasing the incumbent. A decoder that already took new bytes changes the safe recovery options. On failed publication, the current capture must still own the graph and the candidate must match the claimed source. Retire that mapping, reject late timestamps and seek reuse, invalidate its atlas, and retain the leases until graph close. Restore through the existing authorized recovery path and report an interruption. A stale callback cannot retire a successor. Deferred descriptor restoration, obsolete capture cancellation and actual decoder recovery need device fault injection.

The adaptive DASH source checks the representation before opening a resource, again after the open and on both sides of each read. A late reader cannot mark its resource complete after rejection. Cancellation invalidates the candidate latch and its format matches. A surface replacement requires another observed submission. Host tests exercise cancellation before claim, failure immediately after claim, interruption of a partially consumed resource and failure after a submitted frame. These checks use real Media3 sample queues and synthetic archives. Physical decoder input, programme continuity and displayed output still need matching device observations.

### Auditing an interrupted campaign

Run `python3 scripts/plan_a31_evidence.py latest.zip --prior earlier.zip` with another `--prior` for each earlier interruption. Check `resume.pendingPairs` for work that still lacks a matching original. `openPairs` lists pairs absent or unsuccessful in the latest session alone. A claimed previous pair must match the raw, sealed arms in the original file and each intermediate checkpoint. The comparison checks the actual video route, source heights, display, timeline and sampling. A device, build, boot-dependent network identity, channel order or workload change can prevent reuse. Scores, stop time and observed switch counts are never combined into a single 20-minute claim. Earlier round numbers are checked separately so omitting one does not shift every subsequent result.

### Checking an external recording

Run `python3 scripts/plan_a31_recording.py campaign.zip external.mkv sync.json` locally. Record the display and audible programme independently. In the synchronization file include `campaignSha256`, `recordingSha256`, `run`, `sourceSha`, `apkSha256`, an optional fixed picture rectangle `cropXYWH` and an `anchors` array. Each independent synchronization mark must supply `elapsedMs`, `recordingPtsUs` and `uncertaintyUs`. Supply at least two marks around the tested events with at least 125 ms on each side, at most 5 ms uncertainty and no more than 0.2% drift. Use original presentation timestamps and retain the recording locally.

Inspect flagged black frames, repeated images, missing pictures and silence against the source programme. A deliberate broadcast cut or silent moment can produce a flag. The checker cannot establish camera identity or perceptual acceptance. A synchronized synthetic host recording with inserted black frames, a freeze and silence produced all three flags in four consecutive checks.

### Recording a steady scheduling trace

With the selected APK already running, choose the zero-based steady arm ordinal in the sealed A2 schedule. Run `python3 scripts/plan_a31_capture.py schedule.json private-arm record --serial "$ANDROID_SERIAL" --ordinal 0`. Each invocation creates a new private directory. The helper reads the installed package digest, boot identity and main process lifetime before and after recording. It streams a 150-second trace to the host. Keep the trace private. A failed or interrupted attempt cannot supply a successful receipt.

For the measured 120-second BOOTTIME interval, run `python3 scripts/plan_a31_capture.py schedule.json private-arm inspect --arm arm.json --trace-processor "$trace_processor"`. Supply the measured interval and the matching arm identities, including the device and boot tags in `capture.json`. Inspection rejects mismatched metadata, short windows, missing process evidence or trace loss. A successful observation still needs performance and physical review. The tool does not start playback, install an APK or qualify a device.

## Local transport checks

Run `bash scripts/plan_a3_media_http_host_probe.sh` with Node.js, OpenSSL and the project Rust toolchain. A short-lived TLS server binds only to loopback and reports an opaque connection identity for HTTP/1.1 and HTTP/2. The test checks a second byte range on the same socket, an ignored range, interrupting a wait for headers and a stalled body, a selected read during that stall, a rejected destination and repeated close. At idle, accepted application chunks must equal bytes delivered plus unread bytes discarded. The counter excludes transport buffers and stays inconclusive while requests are active. Provider traffic, QUIC and Cronet on Android need separate evidence.

The isolated moving HTTP comparison indexes the normalized clip before timing either arm. The client accumulates actual Media3 transfer callbacks and completed reads through either the Rust seekable descriptor or the custom NDK data source. At injection, a one-byte hole stops credit at the previous complete sample. A retransmission cannot increase the score. Sample timestamps are in decode order. The difference between the highest received presentation timestamp and the decoder input high-water mark estimates upstream media availability. This is a delivery measurement, separate from memory residency. The checker requires one decoder per arm, an observation within 5 ms of the pause and a difference of at most 60 ms between upstream spans. A missing index, mixed readers, a stale queue lease or inconsistent timing leaves the upstream comparison unverified.

### Comparing an interrupted player run

Use `python3 scripts/plan_a31_player.py latest-player.zip --prior original-player.zip` with each original interrupted player ZIP. The player can reuse complete pairs measured after startup when the sample, codec, group, build and device match. The tool compares the original arms and reports them under `verifiedEarlierPairs`. The current CPU median uses fresh pairs alone. Check `currentOrders` before interpreting an apparent advantage. Startup, audio, moving-network and seek results each have separate evidence requirements.

The app comparison records the number of successful MediaCodec starts for each native video and AAC decoder. The native arrays append that count to the existing measurements, with separate video and audio fields on combined arms. Media3 supplies the matching initialization events. Missing counts and restarts invalidate the comparison. The synthetic Pilot keeps its existing four-value result. The counts establish starts inside the measured arm. They cannot exclude another player elsewhere in the process.

A timer independent of the journal protects each diagnostic process. Setup has a 20-second limit before the first timed stage. A stalled write has a three-second grace period for reporting an interruption. Final cleanup and export have a ten-second limit on the successful path. If a process exits between writes, the app reads the most recent complete stage event after the last committed checkpoint. It retains the previous observations, marks an interruption and makes no claim about an unknown OS exit. The host exercised 28 separate forced exits and the Pilot journal test held a real Android API write open in Robolectric.

### Retained cameras and wait indicators

The automatic continuity trials wait up to 125 ms for an existing frame before measuring the selection. Each trial records the last matched swap before dispatch, subsequent incumbent progress and the first two target submissions for each retained tile. A camera replacement must retain three of four feeds. A change of count must retain the smaller count. Missing identity, a frozen old picture, stale timestamps, missing wait-indicator channels and a gap over 100 ms prevent a clean result. This applies to new rows and to evidence reused during resume. It cannot prove actual display or sound.

### Overlay work

The map measures its fused, packet and reference routes separately. An accepted fused frame also handles an empty roster. It bypasses both the second sample and the reference projection. Labels use one shared raster per driver and opacity style within the scene. The tower reuses still-resident rows after another row evicts a cell and translates sprites and clips together during scrolling. If retained native sorting rejects a packet, the batch fallback can consume the same ranks. A rejected sort closes its own state and preserves the independent time index. Per-frame guards and aggregate counters cover these operations. Other routes still need direct attribution.

## Follow-up verification and playback reports

Camera changes now check queue lead and the exact fragment lease again just before arming. If an adaptive boundary passed, a single later group may be prepared within the original deadline. A Media3 host test drives one sample queue through 1 → 4 → 1 → 8 and verifies the format, unread sample count and rejection of the preceding source on every change. Separate decoder output and physical motion evidence are still required.

The 20-minute clock now starts with the button tap. Each action records a small atomic stage marker before its playback work starts. Recovered reports bind that marker to the same run and checkpoint. The action's start can be reported after interruption, while coverage still comes from the completed action rows. Terminal results report actual settings after stopping playback, with playback-scoped Rust authority detached.

Detailed route snapshots identify each local Media3 owner, including staged or retiring owners. The verifier reconciles decoder counts, actual output path and the observed owner set. A protected offer is recorded as a property of the offer. Secure decode and Cast receiver output require their own traces. The tower records visual-key construction and reuse separately so unchanged rows can reuse their retained keys without a new sector normalization pass.

The player audit checks the reported source transport, observed bytes, complete texture counts and the request that covered the interrupted file offset. First-process observations remain visible separately. A Rust transport change between pairs prevents a pooled streaming CPU median. The original baseline exports remain readable.

The resource comparison uses each arm's actual duration. Sample times can differ by one 250 ms polling interval, with the maximum skew recorded and missing samples still rejected. External energy bounds use each arm's own denominator. When the meter brackets the window, the no-regression check uses the upper bound of the compared power difference. Device measurements remain pending.

A selected camera's pin must now match its offered height and actual HEVC picture. More than four requested 1080p cameras may reduce inherited 1080p options within a local mixed layout. This leaves explicit pins intact. The verifier consumes the already selected HLS offer from each preparation lane and reuses the exact cached fragment when it can be pinned immediately before arming.

Terminal writes now have a bounded wait from the campaign tap. If the storage worker stalls, the viewer can return and the attempt stays partial. A later attempt cannot start a second campaign writer while the first is active. The offline reviewer cross-checks action timestamps, dispatch delay, journal coverage and cleanup timing against the same tap.

## Latest local verification on 13 December 2026

| Scope | Result | What remains |
| --- | --- | --- |
| App through `62188cf1` | 2,213 JVM tests passed with zero skips. Lint reported zero errors, 233 warnings and 10 hints. Android test sources and app and macrobenchmark variants compiled. The suite exposed a cancellation race when interruption beat IO dispatch. The picker now retires that call and releases the reservation even in that order. | Installed app, provider, live decoder and surface lifecycle. |
| Rust through `bdc96ff3` | 209 tests passed normally and with address and leak checks. Strict Clippy passed. 160 required app JNI names resolved before and after stripping on all four ABIs. Build IDs and LOAD alignment passed. Removing the programme seek export caused verification to fail as expected. | Packaged candidate, upgrades and rollback. |
| Tools through `b9cfb592` | 759 Python tests and three receiver suites passed. The standalone Pilot passed 18 JVM tests in verify-only mode. The HEVC matrix below produced 1,300 decoded pictures and 5,700 matching camera windows across 13 changes with exact 25 fps decode timestamps. | These host results cannot establish display continuity or a performance benefit on Android. |

One earlier local test run was stopped during slow Kotlin compilation. Both variants subsequently compiled under a timing probe. The reported tests and lint use the later standard run with the split profile loop and no probe. The Android 12 audit covered 1,193 files and matched all 20 reviewed production guards. No APK was dispatched or signed.

Run `bash scripts/plan_a2_native_http_delivery_probe.sh` with Hypercorn 0.17.3 and HTTP/3 support. The local TLS endpoint uses a temporary certificate. JNI delivered 4 MiB per protocol and passed six header and body interruption cases across HTTP/1.1, HTTP/2 and HTTP/3. Run `bash scripts/plan_a2_map_pose_host_probe.sh` and `bash scripts/plan_a2_session_shadow_host_probe.sh` for the native dispatch and session checks. The map completed 1,200 fused frames with zero Kotlin pose packets. Rejected tower sorting reused its packet. The session probe compares 4,000 demand and 4,000 foreground worker decisions and checks stale callbacks.

Run `python3 scripts/plan_a31_status.py --history` in the full checkout to compare the ledger with Git. At `8fd71111` all 102 commits affecting files outside `docs/` since the Build 1191 baseline had at least one checkpoint. All references resolved. The history check omits uncommitted edits. It counts changes for attribution only. For an earlier completed coding receipt, the local verification record on a later revision must name its `implementationSource`.

Run `python3 scripts/plan_a31_status.py` for counts across all 13 checkpoints. A partial checkpoint earns no closure credit. Test pass rates are independent of coding and device acceptance.

## Local verification before Build 1194

The ledger recorded local closure for the 13 checkpoints at that revision. The application source was `0d7d6a00`. The Rust library source was `d18414ad`, and `df796a19` added the HTTP retirement assertion. The Build 1194 follow-up reopens the affected checkpoints in the current ledger.

| Scope | Verified result |
| --- | --- |
| Android | 2,216 JVM tests passed with zero failures and zero skips. Lint reported zero errors, 233 warnings and 10 hints. Android instrumentation, app benchmark and macrobenchmark sources compiled. |
| Rust and ABI | 210 tests passed normally and with address and leak checks. Strict Clippy passed. All 161 app JNI exports resolved on four Android ABIs before and after stripping. Missing the new registry export caused the verifier to fail. |
| Playback | The host HEVC matrix decoded 1,300 pictures from 13 camera changes and matched 5,700 camera windows. All eight loopback retirement tests passed. JNI delivered exactly 4 MiB each over HTTP/1.1, HTTP/2 and HTTP/3 and passed all six preemption cases. |
| Map and tower | The fused host JNI probe processed 1,200 frames with zero legacy pose packets. Mesa verified 16,384 pixel bytes exactly. The tower expiry test passed in the JVM suite. The Perfetto fixtures verified per-frame attribution. |
| Diagnostics | 764 Python tests, three receiver suites and 18 standalone Pilot JVM tests passed. All 121 commits affecting code and tools through `aaee50ce` map to the ledger. |

A signed test candidate, physical display and audio, provider timing, CPU, RAM, battery and thermal measurements, and independent review have separate results. The Media3 replacement decision depends on the measured device comparison.

### Build 1192

The signed app and test harness assembled from `fdedca69`. Four of five jobs passed, including the standalone Player Pilot. The final job passed 32 of its 34 emulator tests. Two outdated assertions prevented candidate publication. Build 1192 (prior repository actions/runs/49099863314/job/151035840615)

| Failed check | Correction in `aaee50ce` |
| --- | --- |
| Native HTTP precheck in the Android TLS test | Validate the current eleven metrics and require no delivered or discarded bytes or retained slots after the failed opens. The previous assertion expected seven metrics. |
| Native archive FIFO instrumentation | Require both queued work items to receive one atomic Rust grant each. Reject the older poll and separate-claim sequence and continue checking cancellation and retirement. |

The corrected instrumentation compiled. The real host JNI archive-lane test and eight Rust HTTP loopback checks passed. Build 1193 then passed all 34 emulator tests, including the two corrected cases. Build 1193 (prior repository actions/runs/49102771277)

Build 1193 stopped before publication because the APK verifier still required the retired `nativeProgrammeAv` export. The verifier in `245eb2d5` now checks the current Java declarations against both symbol tables on all four ABIs. The old verifier rejected the signed local fixture at the same point. The corrected verifier accepted it and rejected a fixture missing `nativeProgrammeAvV2`. Physical acceptance remains pending.

### Build 1194

All five jobs passed from `0cb32215`. The phone job passed all 34 emulator tests and verified the signed package, alignment and native symbols for all four ABIs. The published archive contains the signed phone candidate and its test harness. Physical qualification remains separate. Build 1194 (prior repository actions/runs/49104485746) · Signed phone APK archive (prior repository actions/runs/49104485746/artifacts/16672174307)

### Changes after the Build 1194 device report

| Area | Change in the follow-up | What keeps the checkpoint open |
| --- | --- | --- |
| Complete and remaining benchmarks | The two actions report acceptance, a blocked reason or completion beside the buttons. A bounded private journal preserves attempted launches even when diagnostic logging starts off. Resume checks the checkpoint asynchronously before taking over playback. An incompatible checkpoint remains archived. Failure to reset a continuity case can leave that case failed while independent pairs continue from a verified settled baseline. | A fresh installed run must publish within 1,200 seconds. Interruption, compatible resume, terminal cleanup and historical-export rejection need installed observations. |
| Camera changes | Cancel an unread group if it has lost its usable boundary. Admit the next candidate only after the obsolete producer returns. Briefly defer new optional reads when the existing programme already has enough buffered video. Preserve the full selection receipt, including failed or unavailable presentation evidence. | Measure retained motion, audible continuity, new camera appearance and the coded size transition on the provider. Instant additions remain unverified. |
| Rust ownership and overlays | Record requested and bound selection decision authority separately, with decision counts. The opt-in retained map can use fused native pose on eligible ordinary clear replay. Fused eligibility shares the existing metadata floor interval. | The production route and absence of duplicate work need observations on the installed app. Tower text and row preparation, owner-scoped media recovery, Android lifecycle effects and other open operations are listed in the authority manifest and ledger. Device CPU, PSS, battery and thermal gains remain unmeasured for this source. |
| Player comparison | A separate bounded AAC clip exercises audio-only seeks. A same-format multigroup fixture can exercise rapid seeks independently of adaptive resize eligibility. The Rust streamed A/V arm requests a bounded audio reserve and logs slow extractor reads. Local arms keep their prior buffer conditions. | Measure sink behavior around the streamed pause, compare equal buffered fault phases, verify adaptive resize and real camera motion, and qualify audible output. Media3 remains the production playback owner. |

| Local verification at `7db0b087` | Result |
| --- | --- |
| Android | 2,219 JVM tests passed with zero skips. Lint reported zero errors, 234 warnings and 10 hints. App instrumentation and the app and macrobenchmark source variants compiled. |
| Rust and JNI | 211 tests, strict Clippy, and host JNI session and map probes passed. All 161 required JNI exports were present on each Android ABI before and after stripping. LOAD alignment met 16 KiB on both 64-bit ABIs and 4 KiB on both 32-bit ABIs. |
| Host playback and camera matrix | Independently decoded 1,300 pictures across 13 changes and matched 5,700 camera windows. The clear CMAF and grid validators passed. |
| Verification tools | 767 Python tests, three receiver suites and 18 standalone Player Pilot JVM tests passed. |

The follow-up source consists of `fb8d2fe6`, `cb5116b0` and `7db0b087`. No connected device or signed follow-up candidate was available for qualification.

At that follow-up, the ledger closed the map candidate and campaign controls at the coding and local verification levels. Package activation and physical qualification remained open. The next changes addressed the eight other checkpoints reopened by Build 1194.

### Replay ownership and camera completion work

| Checkpoints | Implementation |
| --- | --- |
| 01, 02 | Playback snapshots carry the accepted Cast load and a separately observed receiver sample. GrandVisor Cast also supplies the TV decoder generation, clock epoch and rendered buffers. Reports reject stale samples, wrong loads and evidence from a replaced decoder. The native lane now reports acceptance only after the platform lock agrees, and its reference decision executes only on fallback. |
| 03, 04 | The first adaptive format probe now watches the incumbent clock and cancels a producer that loses its usable boundary. The same playback speed applies to picker warming, foreground verification and arming. Initial preparation and the final lease have separate timing receipts. A cache hit created by a post-tap probe is classified separately from an exact handoff cache hit. The device report still has to verify picture cadence and audible continuity. |
| 06 | A retained tower can keep the same rows, order, tyres and sector strips while the telemetry cursor moves. Speed, gear and headers update independently. The retained renderer remains an explicit profile and its incremental CPU and memory require a matched device comparison. |
| 07, 08 | The existing opt-in replay session, native lane and metadata controls run independently of logging. The JNI host probe confirmed 4,200 session decisions, 4,201 FIFO events and 4,200 metadata hits in that mode. Private preflight retains its bounded group retry, and installed Media3 is the group retry authority for its own loads. |
| 09 | Streamed Rust A/V drains ready PCM before allowing the extractor to block on more input. The loopback test still uses the same injected pause and records underruns. Hardware output, buffer acceptance and the decision to replace Media3 depend on the matched device trials. |

Build 1194 recorded a 1,017 ms gap between submitted pictures and a 1,018 ms texture callback gap in the same add-feed window. The longest EGL swap in that window was 2 ms. Its startup window had a 1,300 ms picture gap and a 1,307 ms callback gap. Those observations locate the larger delays before or at texture ingress. They leave the exact provider, codec or scheduling cause unproven. The current implementation removes overtaken camera preparation and preserves the settled programme during an eligible handoff. Run the installed continuity campaign to measure the remaining delay.

### Exact-source coding verification

The candidate's code was verified at `1f24df1cb28efe1389e4b938a24b19d501fd1e8b`. The ledger records all 13 coding checkpoints against this test source and preserves the earlier implementation commits. The signed candidate includes the documentation closeout.

| Scope | Result |
| --- | --- |
| Android | 2,223 JVM tests passed with zero skips. Lint reported zero errors, 234 warnings and 10 hints. App instrumentation, the app benchmark variant and both macrobenchmark variants compiled. |
| Rust | 211 tests and strict Clippy passed. All 161 app JNI exports and ELF LOAD alignment passed on all four Android ABIs before and after stripping. |
| Replay media | The adaptive host matrix decoded 1,300 pictures across 13 camera changes and matched 5,700 camera windows. Independent HEVC initialization, clear CMAF and grid decodes passed. |
| Native ownership | Host JNI confirmed map, tower order, session, metadata and lane behavior. With diagnostic logging off, it observed 4,200 accepted session operations, 4,201 FIFO operations and 4,200 metadata hits. The Android JVM regression interrupted a deliberately blocked first camera probe and verified that only the later usable group was retained. |
| Verification tools | 771 Python tests and three receiver suites passed. The standalone Player Pilot passed verification, including 18 JVM tests. The updated player verifier read Build 1194 and rejected both streamed A/V pairs for the recorded Rust sink underruns. |

These local checks predate the Build 1195 device findings. Use the installed campaign to verify actual display, audio and device costs. A failed device result can reopen the corresponding checkpoint. No default renderer, transport or player promotion has been granted.

### Signed Build 1195

All five jobs passed on the first dispatch for `114c466b071701353cf96c974430a0f2bf76ebc4`. The signed phone candidate recorded 721 focused JVM tests and 34 marked API 31 emulator tests. The downloaded APKs matched the published SHA-256 values and passed signature checks. The app APK passed 16 KiB ZIP alignment and retained the native libraries for all four ABIs. Build 1195 run (prior repository actions/runs/49128748453) · Signed APK archive (prior repository actions/runs/49128748453/artifacts/16683195092)

Build 1195 failed phone acceptance. TV acceptance and independent review remain pending. Media3 remains the default player.

## Earlier local verification on 13 December 2026

| Check | Local observation | Limit |
| --- | --- | --- |
| Application at 0ea61ef3 (prior repository commit/0ea61ef3fcf18c3254ea377041adb058dec7351a) | 2,149 JVM tests passed, zero skipped. Lint completed with zero errors, 234 warnings and 10 hints. Android test sources and app and macrobenchmark variants compiled. | No installed build or connected instrumentation run. |
| Rust at bc930805 (prior repository commit/bc9308050e7508622b8090a6cca51907c3bc25d2) | 200 tests passed, zero ignored. Strict host Clippy passed. Fresh release libraries linked for ARMv7, ARM64, x86 and x86-64. All 157 required app Java bindings resolved before and after stripping. Build IDs survived and LOAD alignment met 16 KiB on 64-bit and 4 KiB on 32-bit. Removing the rapid seek export made verification fail. | The three additional probe and standalone Pilot exports have separate consumers. Packaged symbols, alignment inside the ZIP, signing and upgrade are pending. |
| Inspection tools at 4f26a435 (prior repository commit/4f26a435f0d176d29aa12567051cb7bd8b3c91b7) | 700 Python tests passed. All three Node receiver programs passed. The standalone Pilot passed verification with all four native targets. | The Pilot is a synthetic fixture. Its results cannot authorize playback replacement. |
| Host JNI and media | 4,000 archive demand cases and 4,000 foreground-worker cases accepted. Mesa checked 16,384 glyph pixels, held and retired allocations, and texture reuse. HTTP/1.1, HTTP/2 and HTTP/3 each returned 4,194,304 expected bytes on controlled origins. The HEVC fixture yielded 150 frames at widths 256 → 512 → 256 with exactly matching retained luma. | No provider hit-rate, display timing, audio output or device power conclusion. Host profile comparisons use synthetic input. |
| Failure injection | Three picker cancellation cases passed over 50 repetitions. The integrated suite includes five storage and receipt tests. The checker accepted the exact fixture archive with its matching public receipt and rejected mismatched identities. | Real Android low-storage behavior, thermal interruption, worker death and terminal cleanup latency remain open. |
| Cloud test isolation | One instrumentation runner test previously left 69 orphaned `tr` children. The shell now waits on the full pipeline. The same test left zero, and the full suite produced no further orphaned `tr` processes. | Already exited processes remain owned by the environment's PID 1. The shell fix prevents new leaks from this operation. |

The hashes above identify the last changes to the respective source sets. The status ledger distinguishes each scoped result from complete checkpoint verification. No percentage of CPU, RAM, energy or thermal improvement is claimed for the new code. The offline overlay review recomputes the Build 1191 deltas against the raw measured process times. That comparison is useful for prioritizing the map and cannot qualify a later revision.

### Reproduction

Use the project Android SDK, NDK, JDK and Rust toolchains, the same authorized local test fixtures and the four native ABI libraries. The application checks used Gradle 9.3.1 with two workers and the Kotlin compiler in process. The media test requires the files emitted into `GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR` during the unit tests. The native checks use the lockfile and already available dependencies.

```sh
(cd native/architecture-g && cargo test --offline --locked && cargo clippy --offline --locked --all-targets -- -D warnings)
gradle --offline --no-daemon --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process \
  testDebugUnitTest :app:lintDebug :app:compileDebugAndroidTestKotlin :app:compileBenchmarkKotlin \
  :macrobenchmark:compileDebugKotlin :macrobenchmark:compileBenchmarkKotlin --continue
python3 -B scripts/plan_a26_adaptive_hevc_probe.py "$GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR" --sources "$GRANDVISOR_HEVC_TILE_FIXTURE_DIR" --matrix
bash scripts/plan_a2_native_profile_probe.sh --media
python3 -B -m unittest discover -s scripts -p 'test_*.py'
for test in tools/test_*receiver.mjs; do node "$test" || exit 1; done
(cd experiments/plan-a21-native-player && bash verify-and-package.sh --verify-only)
```

The camera matrix needs `F1HlsFeedCaptureTest` with both tile fixtures and output directory configured. Each consecutive pair in 1 → 3 → 4 → 3 → 1 → 8 → 4 → 4 → 8 → 1 → 7 → 8 → 5 → 1 starts with a fresh queue. The 4 → 4 case replaces the fourth source without changing its slot. The host probe concatenates the output groups for one HEVC decode, checks the decode timestamps within each pair and compares each visible window with the independently decoded sources. Padded pixels exist only in the inspection buffer. The submitted bitstream must have the expected width on every picture.

For long finite commands on Linux, prefix the command with `python3 scripts/run_scoped_test.py`. It reaps orphaned descendants throughout execution. Avoid using it for processes intended to run as persistent servers. For a scheduler integration check with Perfetto installed, run `python3 scripts/plan_a31_perfetto_probe.py "$trace_processor"`. With Perfetto Python 0.59.1 and Trace Processor v59.1 the fixture includes a main process, an app worker, an unrelated package and a shared service. These synthetic timings must never be reported as phone or TV results.

### Reproducing stop and reentry

The host session test reopens the same picture with the same epoch and attempts to spend an earlier quality receipt on the new handle. It then stops with a pending change. All 64 closes were confirmed. No Kotlin reference decision was made inside the native trial. The phone and emulator inventories also require `PlanA2SelectionShadowObserverAndroidTest.stoppingAndReopeningSameReplayRejectsPriorReceiptsAndSeekTargets` to exercise commentary and seek retirement. The Android test has to run against the installed app. Compilation alone gives no device credit.

### Remaining physical acceptance

| Checkpoints | Device evidence still needed |
| --- | --- |
| 01, 02 | Correlate route, source, frame and thread identities on the installed control and candidate. Collect receiver traces, observer calibration and retained-render work separately. |
| 03, 04 | Replay the failed Build 1191 selections on the provider. Check that incumbent cameras, audio and captions continue while the added source appears. Measure appearance and interruption against the external recording. |
| 05, 06 | Match map, tower, combined and off windows through motion, scrolling, resizing and memory pressure. Complete the 108 map placements and the tower renderer comparisons. |
| 07, 08 | Exercise real authorization expiry, network changes, device QUIC, late callbacks, cancellation and teardown under load. |
| 09 | Compare identical authorized bytes using the same hardware decoder. Confirm feed switches, audio, seek and streaming failures. Assess whether changing the production player is justified. |
| 10 | Run a fresh campaign through publication within 1,200 seconds, then exercise interruption and resume. Compare the saved and exported terminal results. |
| 11, 12 | Compare sustained CPU, memory, energy and thermal behavior on the Samsung and TCL. Record product observations separately, including foldable coverage. Evaluate conditional alternatives only after identifying a measured bottleneck. |
| 13 | Verify the exact signed package, upgrades, retirement and renderer rollback. Review any proposed default change independently. |

## Measurement controls

Commit `e2aadd9e` reconciles campaign samples with the physical comparison and endurance readers. The tests in `scripts/test_plan_a31_cross_metrics.py` pass the same samples to each reader, then change one field at a time. A change of owner, clock, boot, workload, self process or counter continuity invalidates the comparison. A contradictory battery status removes energy estimates. Memory component peaks stay separate from total PSS. The ten-second return observation requires a consistent process inventory. No value here establishes GPU residency or a device saving.

The 795-test Python run passed with the trace processor enabled. The fixtures also cover missing sensors, severe and unknown temperatures under both switch states, missing scheduler intervals, PID reuse, shared service accounting, external meter calibration, independent recording faults and observer scope. Actual device traces and power measurements remain pending.

## Thermal policy restart and publication

Commit `82f01d41` adds a private settings request to the main process after registration for live changes. The isolated comparison waits on its worker thread with a bounded deadline before testing. A missed response cannot silently select the default. The worker records a single versioned snapshot at checkpoint time. A critical reading with adjustments enabled uses the same campaign pause and recovery path as a severe reading. With adjustments off the app preserves temperature observations without applying those restrictions.

`PlanA31PublicationTest` exercises phone and TV configurations, the shared local receiver preference loader, missed broadcasts, delayed messages, repeated switch changes, recreation, status values −1 through 6, journal readback and ZIP publication. All 2,238 JVM tests passed without skips, including the two new Robolectric cases. Robolectric dispatches the explicit manifest request in the test process. Actual Android process death, Binder delivery, Cast playback and independent phone and TV qualification remain device checks.

## Session command dispatch

`963d2541` makes the production dispatcher responsible for invoking each authorized platform consumer. It rejects a reply after session replacement. The fallback callback fence is single-use even while the Rust owner is unavailable. A command that fails inside a platform effect cannot re-enter the reference path. Quality and commentary callbacks remain independent.

The Kotlin host probe uses the production dispatcher, selection coordinator, seek batch and JNI library with diagnostics off. Sixteen cycles recorded 464 receipts, 176 platform-consumer invocations and 48 deliberately requested fallbacks across Cast transfer, eligibility loss and invalid input. Assertions check each command, including reentrant retirement, failure after dispatch, restoration, cancellation, retry and reopening. Existing probes exercise scheduler ordering, origin recovery, lane handoff and metadata. All 105 wiring tests and 2,239 app JVM tests passed. The host counts callback invocations. Real player effects, provider callbacks and starvation under device pressure require device traces.

## Media reader delivery

`7e24edbd` separates three events. A warmed input can be transferred to a compositor, published in a composed group, and fully read from the local Media3 source. Only a matching, current lease and generation can complete this last step. The report preserves the warmed input bytes separately from the composed output, reader ordinal and wait for the lease. Canceled or superseded actions receive no offline success credit. Partial reads, stale callbacks, relay ownership, eviction and duplicate completions cannot substitute for a full local read.

The cache test uses a real single-flight wait, partial delivery, replacement and simultaneous reader completion. A Kotlin trace passed to the offline reader recorded a 12-byte input and a 32-byte retry on reader two. The app suite passed 2,241 tests and the Python suite passed 797. This covers the app reader boundary. Neither the data source nor a host fixture proves hardware codec consumption or provider performance.

## Adaptive queue and motion

`46f71f0b` uses the Media3 cancellation hook only for an incomplete obsolete tail at the prepared boundary with its predecessor still in the queue. Media3 checks the actual read position first. The existing path retains the active decoder, preceding queue, audio and mapping until submission. The 350 ms wall-time guard now scales at slow replay speeds too. At 1.8 seconds on the two-second fixture, 0.5× playback admits the 2-second boundary with 400 ms remaining. The previous guard deferred it to 4 seconds, an additional four seconds of wall time. No equivalent numerical gain at normal speed is inferred.

The timing and Media3 fixture tests covered queued tail cancellation, rapid changes and interruption. FFmpeg decoded all 1,300 pictures from 13 changes with exact luma in all 5,700 visible camera frames. The moving-source test detected 5,678 advancing pairs, 38 retained windows across cuts, 21 added windows, 21 removals and two replacement edges. The fixture uses two alternating moving sources. Injected frozen slots failed the verifier. Real provider timing, scanout, audio and independent device results remain open.

### Per-camera output checks

At `8a14715f` the host suite passed 2,244 app tests and 803 Python tests, with Android lint and benchmark and instrumentation compilation. The current selection report exports both layouts in `motionEvidence` including prior tile identity, display, owner, layer generation and elapsed realtime. Supply explicit `cropXYWH` for the complete video canvas in the recording command above. Use the full rectangle for a full-frame capture. Keep the capture unrotated with a constant canvas. The second FFmpeg pass samples up to 576 points per region, skipping overlapping foreground tiles. It checks the inner 110 ms on either side, plus the interval between for unchanged retained regions. Two independent changes are required for a moving region. Inspect dark pixels and possible stills from 80 ms, including motion hidden by labels. Small or missing regions stay unverified. Programme audio is shared. Inspect its silence and timestamp gaps per action, including when cameras move.

To add a compositor trace, pass `--trace session.pftrace --processor /path/to/trace_processor_shell`. Put a `timeline` object in the synchronization file with the trace `sha256`, `clock` set to BOOTTIME, `mainPid` and `layers` keyed by action ID. Each value is a pair in before and after order. Bind each exact Perfetto `layer` name to its `display`, `owner`, `surfaceGeneration` and `path` from the matching endpoint. For TextureView supply the enclosing app layer and `sharedWindow` true. Observe those bindings independently. A shared window provides only app cadence. The query pairs actual app tokens with unique SurfaceFlinger display completions, marking drops and gaps above 100 ms for review. Check the separate compositor and window evidence even for a clean recording result. Synthetic tests use real FFmpeg and Perfetto. Device acceptance requires synchronized unprotected playback, independent camera and sound review and separate measurement of presentation on the device. No protected content capture is requested.

### Ordinary replay ownership

Changes `3264dc55` and `dcd94f77` passed 2,247 app tests, Android lint and compilation of instrumentation and benchmarks. All 803 Python tests passed with the updated mandatory count of 21 overlay tests. Rust passed 211 tests, strict Clippy and all 161 JNI symbols on four Android architectures. The physical suite remains outstanding.

* Each of two fresh JVMs ran the production session and control JNI dispatcher with logging off. Each observed 176 effects, 464 receipts and 48 explicit fallback decisions in 16 cycles. Late offer, consume and clear replies failed to displace the new target. Reinstalling the same callback is a new binding. Platform-only fallback remains available after retirement without replacement.
* The ordinary GLES profile now includes eligible sessions without a Plan J vector. Controls and incompatible graphics experiments retain their selected renderer. Rust projected 1,200 fused frames without a Kotlin pose packet. The adapter rejected repeated driver or source slots before presentation. Invalid requests took a single fallback.
* The Mesa pbuffer verified every pixel for a clipped map and a synthetic combined set. Changing glyph identity at fixed size required zero new geometry. Moving one row uploaded 192 bytes. Invalid clipping preserved the previous image. Recovery, trim, LRU replacement, stale texture rejection, repeated release and final zero owners were checked. The Android test adds direct bitmap upload, leased placement, one consumer and texture re-creation assertions to the mandatory device suite. The host measurements establish neither Android GPU speed nor battery savings.

### Player comparison and current verification

The tested source is `dfe1f88f3fd6f8cd5c48e2e952c4542f8ea76c43`. Later evidence-only commits may change documentation. Verify the diff against this source before dispatch. Each ledger entry retains the implementation commit for its checkpoint. These checks cover local coding. No phone or TV pass, speedup, power saving, production player replacement or independent approval is asserted.

| Check | Observed locally |
| --- | --- |
| Android | 2249 unit tests passed with no skips. Debug lint, Android test compilation, benchmark app and macrobenchmark compilation passed. |
| Rust | 212 tests passed normally and under address and leak checks. Strict Clippy passed. All 161 JNI exports resolved on arm64-v8a, armeabi-v7a, x86 and x86_64 before and after stripping. |
| Transport and playback | Eight Rust transport tests and the exact-byte interrupted range test passed. Clocked loopback returned the original video byte for byte. The 40-sample fixture uses reordered video timestamps. |
| External checks | 804 Python tests passed including real FFmpeg and Perfetto fixtures. The 146 workflow checks also passed with the native-rust branch settings. The three Node receiver scripts passed. |
| Host JNI | Fresh-process control restart, compact timing, map, tower, scheduling, recovery and Mesa EGL probes passed. The independent Pilot passed 18 JVM tests, lint, strict Android Clippy and native links on four ABIs. |
| HEVC | Five decoder checks and the 13-transition matrix passed, covering 1,300 pictures and 5,700 visible source windows. |

The comparison automatically runs the synchronized burst in both engine orders on the local programme and again over private HTTP with an injected startup delay. Each step supersedes the 85% request with the intended 55% or 20% position. Review `streamedCombinedSeek` for the first PCM, sink progress, texture timestamp, advancing picture, decoder lifetime and matching transport checks. The local and HTTP cases retain separate raw receipts. The original 17 principal video pairs remain unchanged.

The separate `publicationScreen` releases a bounded clear MP4 payload at 250 ms intervals with about one second of initial material. Both engines must show motion before the final release, block for additional samples during motion, receive the contiguous payload and show output after the last scheduled release. A cached or fully preloaded read is insufficient. This isolates data availability with a fixed clip. Actual provider live adaptation, long playback, platform routing, secure playback and Cast remain unqualified. Retain Media3. Do not infer a hardware win from host tests. Run the signed candidate on phone and TV, then review actual feed motion, sound, power and CPU evidence separately.

### Build 1196 and test repair

Run 49153749889 (prior repository actions/runs/49153749889) used `8b4b8eb3`, which changed only documentation after `dfe1f88f`. Four jobs passed including the independent diagnostic Pilot. The phone job assembled both APKs and failed one of 35 focused tests. The workflow withheld the signed candidate. The standalone Pilot cannot be used to test the production app.

The failure was a timeout waiting for the full-run control in `CampaignButtonsAndroidTest` at the text lookup and action stage. The log did not distinguish an absent virtual node from a rejected action. The check had no active replay. It gives no evidence about completing a 20-minute campaign. The revised instrumented test traverses visible nodes, requires an enabled clickable control, checks the actual in-panel response and saved event count and waits for activity teardown. All five starts and both resumes remain mandatory.

Test sources changed in `5f82513d`. Both SDK 33 and SDK 34 Robolectric cases passed the actual panel clicks, unique persisted requests and visible no-replay and no-checkpoint refusals. The host lacks the thermal binder, so the local test uses the existing optional-service fallback. The instrumented test keeps the Android service. The full regression run then exposed an off-main toast exception on checkpoint resume that the isolated test missed. At `1193fedc` the admission writer queues the receipt before displaying any toast. A worker continuation posts notification work to the main looper. The new thread-specific regression checks both the persisted reason and the delivered toast. All 2,252 app JVM tests passed with no skips. Lint and the test and benchmark compilation tasks passed. The unchanged native and media receipts are in the preceding section. The production change after the candidate is limited to admission feedback and journal ordering. The repaired instrumented test still requires execution on Android. No second build was dispatched. No packaged or physical pass is claimed.
## Consolidated scope from 6cdc301c

The active ledger tracks all 12 active checkpoints, carries all 156 inherited obligations and displays A3.1-09 on hold. The earlier completion percentages are historical. The production player is Media3.

| Area | Implementation and evidence limits |
| --- | --- |
| Ownership | `app/src/main/assets/plan-a31-ownership.json` is included in the app and the qualification archive. `scripts/plan_a31_authority.py` checks source anchors, the packaged asset and JNI exports by ABI, then reconciles bounded installed runtime receipts when logs are supplied. Missing receipts stay unexercised. |
| Recovery and camera changes | Programme refill gets priority over queued preparation during origin recovery. The gate keeps one elected probe and reserves capacity for refill. EOF before the declared body length is a retryable interrupted read. An unread camera boundary can rearm after an expired lease or a missed queue claim. Per-tile copies of the same composed-player error are consolidated. |
| Input measurements | The picker records Android touch down and up, handler acceptance or rejection and a viewer HWUI commit callback. Advancing per-camera EGL evidence is kept separately. Scripted actions, dispatch timestamps and viewer submission are identified independently of physical presentation. |
| Short qualification | Layout Diagnostics offers a 600-second campaign, compatible resume and a consolidated ZIP. It uses the existing scenario, evidence and cleanup machinery with a separate checkpoint and terminal receipt. The 1,200-second campaign retains its own 15 pairs, six continuity arms and 108 geometry checks. |
| Resources and parity | The short screen collects independent map, tower, combined and A/A windows. The candidate still needs matched sustained CPU, PSS, power and thermal trials and independent physical phone and TV acceptance on clear and authorized protected routes. |

Run the packaged audit with `python3 scripts/plan_a31_authority.py --apk app-debug.apk --logs GrandVisor-A31-RUN.zip`. To automate the visible short action on an attached debug device, use `scripts/plan_a31_device_run.py` with `--action QUALIFICATION` or `--action QUALIFICATION_REMAINING`. The tool verifies publication, cleanup and package identity separately from the scenario results.

The host ownership audit checks each campaign export's APK SHA-256 against the supplied APK before counting its receipts. An exported ownership manifest must match the audited inventory when present. Raw logs remain available for review with package binding unverified. A matching export still requires a device run, ordinary-route coverage and independent acceptance.

The ADB device runner includes both the operation receipts and the existing process-counter audit in `audit.json` for a short qualification or resume. It hashes the installed APK before the tap and checks the exported identity against that hash. The report separates ownership findings from publication, viewer cleanup and physical acceptance.

Build 1208 emits unified ownership records for selection begin, accept and cancel, map pose, tower rank and origin admission. Other manifest operations still need correlation through their existing diagnostics and actual platform effects. The unified receipt audit leaves those operations unexercised until it can reconcile their invocation, consumption and fallback evidence.

| Operation | Existing diagnostics and remaining correlation |
| --- | --- |
| Session control | JNI and callback counters separate candidate, shadow and reference work. Match each callback to the actual platform change and its generation. |
| Session seek | `A3_SEEK` records the native seek decision. Match the decision to the applied Media3 seek and advancing output at the requested target. |
| HUD draw | `HUD_GLES` and JNI counters show submissions and retirement. Match submitted work to the presented frame and check for duplicate drawing. |
| Archive scheduling | Archive lane, work and fetch admission records identify decisions. Match the chosen lane to the read and output actually consumed. |
| Metadata mutation | `A2_METADATA_INDEX` records validated index operations. Match an authorized cache hit to payload use and byte release. |
| Archive stitching | `GB_CLEAR_NATIVE_FRAGMENT` identifies generated output. Match the fragment and generation to decoder consumption and presented media. |
| Platform playback | Player and diagnostic records show route and internal progress. Verify the actual display and audio path, protected playback and lifecycle on each device. |

Local verification covered 2,322 Android unit tests, Android instrumentation compilation, app and macrobenchmark compilation, Android lint with zero errors, 220 Rust tests, strict Clippy, and 826 Python cases with five skips. The session probe exercised ranked recovery across JNI and verified retirement, stale effects and reference counters. Local inspection found the ten required JNI exports in all four Android libraries. The offline Cast receiver pixel proof passed. These results leave installed runtime activation and independent physical acceptance open.

### Build 1208 package verification

Build 1208 packaged `25336aeb77147eb5ed369fa8b1f6ac857504d6f6`. All four selected jobs succeeded. The candidate reports 792 focused JVM tests and the emulator log records 35 passing tests. The full release matrix was outside this candidate run. Workflow run (prior repository actions/runs/49527832909) · Signed candidate (prior repository actions/runs/49527832909/artifacts/16873261826)

Both APK hashes matched the workflow receipts. Android build tools verified v2 signatures with the same signer for both APKs and checked 16 KiB alignment. The app APK identifies `app.grandvisor`, version code `102416`. The authority verifier found the source anchors, compared the packaged manifest to source and found the required symbols on all four ABIs. Hashes and separate evidence states are in the [checkpoint ledger](PLAN_A3_1_CODING_STATUS.json).

The signed Build 1201 baseline and Build 1208 candidate share the same application ID, signing certificate, supported ABIs, SDK levels, permission declarations and launcher activity. The version code advances from `102402` to `102416`. These APK checks establish the package prerequisites for an in-place upgrade. Installing over Build 1201 and confirming retention of app state and settings remain pending on a device. Build 1201 baseline artifact (prior repository actions/runs/49299922838/artifacts/16759233584)

| Checkpoints | Evidence still required |
| --- | --- |
| 01–02, 07 | Installed ordinary-path receipts that pair each eligible Rust decision with the consumed effect and establish whether unintended Kotlin work ran. |
| 03–04, 08 | Clear and authorized protected playback through feed changes and origin recovery. Capture programme audio, retained and added camera motion, active canvas dimensions and the four input and presentation stages. |
| 05–06, 11 | Matched map-only, tower-only and combined measurements. Compare process CPU, PSS, energy and thermal results on matched workloads. |
| 10 | Physical qualification, compatible resume and exported evidence, plus a fresh advanced 20-minute run covering the original matrix. |
| 12–13 | Independent phone and TV results, including lifecycle and parity, and review of the exact candidate against the plan. |

Package verification is scoped to the checks above. The ownership audit reports runtime `UNVERIFIED` without installed receipts. Phone and TV acceptance remain pending separately, and Media3 stays in production with A3.1-09 on hold.

### Playback recovery follow-up after Build 1208

A camera preparation request could hold the sole origin recovery probe while waiting for headers. Programme refill then hit its shorter admission deadline before reaching the media server. The regression reproduces that admission timeout with the Build 1208 gate.

The programme can now start one recovery probe while an earlier camera probe is still on the wire. The elected probe controls cooldown despite late failures from earlier requests. Preparation retries one transient open after retiring the failed request. An early EOF from a declared-length segment is also classified as retryable when OkHttp throws it before Media3 can report end of input. Clear and protected playback promote a prepared source to programme priority when it takes over. Playback still uses a single player and video decoder in single-decoder mode.

The regression tests verify that segment 853 can be read from the programme while the camera request is still waiting for headers, and that a later camera response cannot release an active programme probe. Playback against the original provider on physical phone and TV still requires qualification.

Build 1209 packages the repair at `ac4a0c4ef419058571f0ad8173976d9c7cec6d0c`. Local verification passed 2,333 Android unit tests and 220 Rust tests. The Python suite ran 828 cases with five skips and zero failures. The Kotlin/JNI recovery probe passed with zero reference decisions on the native path. All four selected CI jobs passed, including 803 focused JVM tests and 35 emulator tests. The downloaded app and instrumentation APKs matched their receipts, shared the verified signer and passed 16 KiB alignment. The app version code advances from Build 1208's `102416` to `102418`. Workflow run (prior repository actions/runs/49538607149) · Signed candidate (prior repository actions/runs/49538607149/artifacts/16879777308)

### Build 1209 replay and short qualification audit

The device export contained seven Android logs and six campaigns, all bound to the signed Build 1209 APK on one Galaxy S22 Ultra with clear replay. Each campaign saved its checkpoint, published and read back its ZIP, and produced a matching completion receipt. The session cleanup stopped the owned replay in all six. Each result was partial.

| Run | Status | Evidence |
| --- | --- | --- |
| `552315494` | Short measurement deadline | Two matched pairs, 108 of 108 geometry probes and all six HUD windows. Both continuity rounds were skipped at the deadline. |
| `552875482` | Continuity incomplete | Resume reached six of seven matched pairs. Both rounds hit recoverable camera failures. |
| `553277717` | Terminal composition failure | One partial round, one terminal failure and an exact mixed-rendition transition without a rendered result. |
| `553616328` | Both rounds incomplete | Five-feed mixed rendition was rejected. The separate exact-rendition check reached readiness. |
| `553982617` | Both rounds incomplete | One recoverable failure and one unsupported count. |
| `554375873` | Terminal composition failure | A provider DNS failure coincided with an unstable network route. The second round did not run. |

The screenshot appears during `A22_ANCHOR_1`, which reached readiness in 1,893 ms. The preceding `A31_RECOVERY_0_5` selection failed after 4,885 ms by attempting to splice the same single source already installed. Three identical-selection refusals appear in the raw logs. The code now recognizes the exact bound one-feed graph and resumes the selection without rebuilding it when the installed video, programme, and requested explicit quality still match.

The raw logs recorded 14 failures to prepare an independent part in time and two late handoff groups. A retry could start the very next group with less time than the preceding read needed. The retry now targets one further independent group when it fits the output deadline. It retires the old candidate reader, verifies and retains the exact fragment lease, and checks the running decoder's clock again before arming. The counter across startup attempts was 110 ready groups, 71 moved boundaries, and one timeout. The change can trade a later boundary for a successful handoff under slow I/O.

Four rejected selections combined four 1920×1088 coded sources and one 960×544 source. The local quality policy now considers the fifth source even when only four are 1080p. It lowers inherited resolutions for the new atlas, keeps explicit per-camera qualities and recalculates on removal.

The provider also logged a socket timeout and DNS failures. After the socket timeout, a mandatory group request hit the two-second admission deadline behind its own active programme probe. The group then cancelled the probe while the playback clock and frame counter were stalled. Programme segment requests in a bounded archive group now have up to nine seconds for admission, which gives the elected probe a full transport timeout to make progress. Camera preparation keeps the shorter wait. The outer group still limits retries and retires cancelled requests. Provider outages can still exhaust playback buffers. The logs cannot identify which transient message was seen separately.

The fresh metadata pair exercised the misses but lacked provider freshness for a valid match. On all five resumes, the idle reset saw an active one-feed archive graph and rejected both arms. The benchmark now uses its cold single-feed restart before that reset if a retained graph is active. The existing authorization, freshness, activation and matched-window requirements still apply.

The packaged ownership audit reconciled selection, map pose, tower rank and origin admission receipts. It still lacks ordinary-path proof for every intended Rust operation. No advanced 20-minute export, physical audio/display measurement, sustained resource qualification, TV run or protected run was present in this export. Media3 remains the production player.

### Build 1210 verification

Build 1210 packages the camera and benchmark repair at `8e68032a65ba00f9fe4d59761c786f08a57cf549`. The full Android unit suite passed 2,338 tests, Android instrumentation and benchmark sources compiled, and lint found zero errors. Rust passed 220 tests and strict Clippy. Python ran 828 cases with five skips and zero failures. The four selected CI jobs passed, including 808 focused JVM tests and 35 Android emulator tests. Workflow run (prior repository actions/runs/49558431417)

The downloaded archive and both APKs matched their receipts. Both APKs passed v2 signature and 16 KiB alignment checks. The package ID, signer and permission declarations match Build 1209, and the version code advances from `102418` to `102420`. The native ownership manifest and required symbols were verified across all four shipped ABIs. The signed candidate still needs physical playback and campaign acceptance on both protection routes. Signed Build 1210 candidate (prior repository actions/runs/49558431417/artifacts/16888517357) · [Checkpoint ledger](PLAN_A3_1_CODING_STATUS.json)

### Focused repair after Build 1210

The Dec 16 Build 1210 capture verified five short campaign exports and cleanup. The same clear-phone scope retained six of seven matched pairs and qualified zero of two continuity rounds. Six rapid seek requests advanced neither the dispatch sequence nor the replay to the requested target. Separate catalogue attempts logged zero usable offers for 2021 Emilia Romagna, 2021 Bahrain, 2020 Bahrain and 2021 Portugal. Timing content `1000005104` reported two index HTTP 403 responses while video advanced. Content `1000007799` downloaded the index and failed before resolving the archive session.

The remaining-tests action schedules the metadata comparison and two continuity rounds and records older pair provenance without adding those pairs to the current score. Same-scope resume carries valid completed work. A controlled cacheable Media3 response tests native store and read separately from the provider pair. The seek repair keeps the installed programme intent, waits for compatible publication and validates feed identities independently of display order. The continuity test requires one exact dispatch and subsequent advancing frames.

The archive offer repair attempts the official standalone route for a missing shared offer on initial archived playback. Authentication, access refusal and temporary network failures keep distinct dispositions. Timing resolves stale catalogue keys against a unique circuit and scheduled start and labels timing HTTP failures by topic and status. Tower colours alternate dark grey and black by rank slot in Compose and sprite presentations. Logs now record unclaimed picker touches, handler-to-video submission timing, native seek decisions and accepted metadata mutations separately from physical observations.

Local verification passed 137 focused Android unit tests, including the programme recovery gate and the new focused-resume checks. Android instrumentation compiled. The A3.1 Python suite ran 157 cases with five skips and zero failures. The host JNI probe passed the seek ownership, metadata mutation and recovery authority checks.

Candidate and device qualification remain open. The focused next device run needs the provider metadata pair and both continuity rounds. Authorised protected replay, the reported catalogue titles, timing overlay recovery, TV focus, physical picture and sound and sustained resource measurements still require installed evidence.
