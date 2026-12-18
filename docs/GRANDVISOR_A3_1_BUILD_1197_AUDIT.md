# Build 1197 device audit

14 December 2026 · native-rust · 5da0af1a

The Samsung Android 16 export identifies the same APK in the campaign and the player comparison. The Quick Share download hash matched. All 7 nested ZIPs passed CRC checks. The audit parsed 94 JSON files and scanned 31 text logs including embedded copies. The two exports of run 432864464 represent one attempt. Rotating logs overlap. Counts below use unique timestamped log lines or one summary per run.

## Benchmark

| Run | Elapsed through ZIP | Prior + new matched pairs | Stop |
|---|---:|---:|---|
| 431790845 | 246.87 s | 0 + 3 | First replacement |
| 432069111 | 238.68 s | 3 + 3 | First replacement |
| 432318625 | 255.01 s | 6 + 3 | First replacement |
| 432583014 | 270.15 s | 9 + 0 | First replacement |
| 432864464 | 18.00 s | 9 + 0 | Playback closed in metadata warm reuse control |

A second pass located KEYCODE_BACK at 09:09:35.340, seven milliseconds before the last playback closure. This is consistent with Back navigation. The logs cannot establish whether the input was intentional. No fatal exception or ANR marker appeared in the supplied logs. The deadline was 1,200 seconds per attempt. Each run restored transient flags and wrote a partial result. Map automation recorded 108 positions. Physical placement still needs confirmation. Zero of six continuity arms finished. Zero of six HUD windows finished. The exact rendition transition did not run.

All four longer attempts reached A22_REPLACE_0 after eleven ready actions each. The 44 actions had a median readiness time of 5.725 seconds and a maximum of 11.553 seconds. These include reset and selection actions. They do not measure first visible motion. All four failed replacements recorded audio sink disruption with zero explicit underruns. The audio evidence cannot measure an audible gap in milliseconds.

At 08:55:31.390, 09:00:01.112, 09:04:25.942 and 09:09:05.422 the claimed output failed 81, 91, 89 and 90 ms after hardware decoder initialization. Each failure ended with the same combined publication check. FeedPlayer clears first-frame readiness on codec initialization. The prior callback checked the original archive format even when another representation was staged. The code now recognizes the installed or staged identity and can restore readiness through the exact submitted frame on the active surface after reset. The log grouped multiple checks into one error so the failing predicate is inferred. Reproduce codec recreation on the phone before closing this defect.

At 09:11:01.335 an adaptive change was armed after a second preparation. At 09:11:03.495 a removal requested one feed. The player buffered for 1.816 s and recorded a direct frame. At 09:11:13.470 the next addition froze playback and released the decoder. The buffering interval was 948 ms. A direct removal could bypass the pending camera publication wait. The removal now uses the batch wait when pending and the separate add path checks the same fence before changing ownership. Ordinary direct starts, incompatible formats, route changes and codec recreation can still interrupt playback. An uninterrupted session across every transition remains open.

## Rust evidence and CPU

| Operation | Device evidence | Limit |
|---|---|---|
| Clear HEVC | 644 verified Rust stitching records | Records can refer to the same session |
| Map | Rust circuit, fused pose and map GLES records | Android rendering also present |
| Tower | Rust retained order with Kotlin rank state disabled | No tower GLES receipt in these logs |
| Selection and control | 61 authoritative session records, six authoritative controls, nine platform fallbacks | Kotlin still owns UI, player effects and route orchestration |
| Archive | 401 applied Rust lane operations | Lane activity missed the paired window |
| Cache | Native TTL/LRU index matches | No qualified warm payload reuse |
| Player | Media3 owns normal playback | NDK runs in the diagnostic |

The logs include benchmarks, fallback and ordinary viewing. They cannot prove universal ownership with diagnostics off or absence of duplicate work across all eligible routes. Kotlin still performs Android lifecycle, UI, text, authentication, DRM, casting and Media3 effects by design.

| Comparison | Control CPU % | Candidate CPU % | Difference in points |
|---|---:|---:|---:|
| Descriptor 8 | 187.2 | 185.2 | −2.0 |
| Atlas 4 | 189.3 | 186.5 | −2.8 |
| Instancing 4 | 175.7 | 163.3 | −12.4 |
| Offscreen rows 4 | 181.7 | 207.4 | +25.7 |
| Selection shadow 1 | 143.9 | 140.2 | −3.7 |
| Map pose 1 | 135.7 | 137.1 | +1.4 |
| Scheduler shadow 8 | 183.3 | 183.1 | −0.2 |
| Selection candidate 4 | 184.7 | 182.4 | −2.3 |

One CPU core equals 100%. The ninth matched pair measured source timeline transitions. Each row is a short screen. Whole-app CPU, power and thermal improvement remain unproven. Remaining comparisons include metadata payload, native lane, fused map pose, retained HUD, retained tower and descriptor 4. The first three lacked cacheable input, in-window activity and confirmed activation respectively. The last three were pending at termination.

## Media3 and Rust NDK

Run 433512198 retired its output and released the surface after 521.697 seconds. All 17 principal pairs were saved including the separate initial pair. Ten of sixteen scored pairs matched. The six unverified pairs involved normal seeks, rapid seeks and a moving HTTP interruption. Texture timestamps were unmatched or obsolete. The HTTP interruption reached Media3 at 100 ms of codec progress and Rust at 480 ms. Matching those results would violate the existing tolerance.

Across the four matched warm pairs, Media3 averaged 106.8 ms to the first texture update and 63.4% process CPU. Rust averaged 91.2 ms and 70.6%. Average post-arm PSS was 281.2 and 283.3 MiB respectively in a shared process. Audio-only and local programme A/V screens matched. HTTP A/V, synchronized seeking and clocked delivery remain unverified. The camera test lacked a common rendition and the adaptive test lacked aligned groups.

Clocked replay first updates took 377 ms twice with Media3 and 4,873 and 4,867 ms with Rust. Rust rounded trailing metadata reads back to a 1 MiB boundary. This can request unpublished video and block startup. The repair uses exact offsets for distant misses and the native range source for the clocked probe. The host regression checks a trailing metadata read and truncated response recovery. Device retesting is required to measure the effect.

## Acceptance still required

Exercise a real replay from one feed, repeated add/remove while a previous boundary is armed, same-size camera replacement with codec recreation and a return to one feed. Verify new and retained camera motion, measured audio progress, decoder lifecycle, payload dimensions and time to first visible change. Repeat the full and resumed campaign, retain failed checks, and verify all six continuity and HUD windows. Resolve seek timestamp provenance and matched HTTP injection before any player decision. Keep Media3 in production. Check phone and TV separately.

## Follow-up engineering review on native-rust

The four failures share a coded size. They did not necessarily share a display crop or codec initialization. At 09:04:12 the four feeds used 1080p and displayed 3840×2168. At 09:04:18 one replacement requested 540p. The new mixed picture displayed 3840×2176. Both pictures were coded as 3840×2176. Parameter set fingerprints changed. The previous APK did not log the Media3 discard flags. Decoder recreation is established, its exact reason remains open.

| Finding | Change | How to falsify the repair |
| --- | --- | --- |
| Back navigation could terminate an active run | 5e5fe820 protects the first exit and records a confirmed stop | One Back stops the campaign, or a confirmed exit leaves the viewer playing |
| Mixed input excluded the comparison. HTTP injection used different points in the two decoders | d2fcbf68 retains slot heights and aligns injection to media progress | A replacement changes a retained height, either decoder misses the trigger, or seek timestamps cannot be attributed |
| Counters sampled outside their own intervals | dfe5cbbe encloses the start and end snapshots. It schedules all six HUD controls before replacement stress | Late activation counts as valid, or the original 11 lane operations and 693 map draws are retrospectively marked as matched |
| Rapid commands forced a different playback path | 39571f73 uses the playback path for both rapid intents, HUD setup, reset and recovery. Cold controls remain distinct | A stale seek receipt can qualify the next round or a new layout forces an ordinary source without cause |
| A later obsolete load could block a prepared change | faaef7d4 allows one cancellation when the entire tail is contiguous and the predecessor remains. Media3 enforces renderer read position | Any consumed sample is discarded, a queue hole qualifies or a cancellation repeats before rearming |
| A submitted frame could precede player callbacks | 1a40a123 waits up to 500 ms on the exact current graph, retaining all publication checks | A superseded owner can publish, or a valid submitted frame still causes a decoder fallback |
| Rolling preflight paused before checking coverage | ae5313ca checks coverage before pause and again at the frozen clock. It records geometry and uses the actual programme owner for audio | An already invalid window can pause the programme, or a silent video host is treated as the audio source |
| Rust timing and replay ownership depended on camera count or viewer mount | 1a40a123 admits the installed single-slot graph. ae5313ca binds native queues before eligible cold capture. 468ec21d decouples timing overlays from access to clear media | A one-slot session loses authority when removing a camera, or protected video access becomes a prerequisite for the map or tower |

### Clear and protected responsibilities

* Clear local replay uses Media3 and a single video graph when eligible. Native composition requires Rust output. The installed binding must match the player and all ordered labels. An installed one-slot graph is eligible for session control. A direct player with no installed graph cannot supply that proof.
* Protected rolling playback retains Android licence handling, secure output, authorized programme audio and Media3. Native protected composition works on permitted clear structures. It must reject unverified native output. The rolling handoff still has a planned freeze and release path. This is a real continuity limitation. It needs separate authorized device qualification.
* Map poses, tower order and eligible sprite rendering use timing and geometry independent of protected pixels. The Android platform retains fonts, accessibility, window management and input. Graphics experiment arms keep their isolated controls.
* The Rust NDK diagnostic accepts only verified clear samples. Check eligibility before attempting to add a second camera. A licensed playback session cannot be exported for this diagnostic. An unavailable comparison supplies no evidence of a Rust win.
* Kotlin fallback and reference paths remain, including session rejection, unsupported timing records, cache failures, renderer failures and explicit controls. Correctness checks on the platform owner still apply. No claim of zero remaining Kotlin paths or of app-wide performance improvement follows from the host results.

### Required device receipts

Run the complete and resumed campaign on the same authorized replay with an unchanged device, build, network and quality profile. Verify one-slot start, rapid 1→4→2→1, mixed height, same-size replacement, restoration, seek, 8→1 and stale-window recovery. Record target selection to first motion, per-retained-window media timestamps and submission gaps, audio sink progression, decoder lifecycle and displayed crop separately. Run a protected replay independently and confirm secure output, advancing programme audio, subtitles, active decoder count and recovery after a failed replacement. Use timing and platform receipts only for protected playback. Do not read back protected frames. Keep unknown measurements open.


### Clear and protected replay audit

| Operation | Clear video | Protected video |
|---|---|---|
| Selection and timing | Finite playback can prepare a future independent group and splice it into the existing video queue. | Rolling playback checks the real clock before pausing and before decoder release. A replacement can still interrupt playback. |
| Programme and picture measurements | Correlate submitted frames with the active source and sample the programme audio sink. | Use codec timestamps, scene metadata and the programme audio sink. No protected image, key or sample is exported. |
| Camera benchmark | Six rounds include 77 selection requests at full capacity. The first round additionally checks the adaptive canvas. | Request the same 77 changes where supported. Exercise the ordinary secure route. A protected round cannot certify the finite clear canvas. |
| Resume | Bind the exact video protection mode to the existing resume identity and recheck each measured transition. | Reject a different or unknown video mode. Separate new-host motion from retained-window continuity. |
| Player comparison | Use the isolated authorized clear input. 8e205b4c reuses identical groups from the same capture and records capture failures. | Media3 retains the authorized platform path. An encrypted input cannot be passed to the clear-only NDK comparison. No replacement decision follows from clear results alone. |

The selected Media3 video format identifies a DRM signal. This is insufficient to prove the security level, decoder identity, visible output or audible continuity. A licence URL alone does not establish encrypted video. Historical reports without video mode do not establish protected coverage. Current checkpoints have a new scope field so an older checkpoint without that field requires a fresh run.

The post-change review tracked the production owner through AppState, both scene renderers, the active codec correlation, the continuity runner, checkpoint recovery and the offline report. The independent observer records timing only. faceac14 adds secure submissions, checks surface identity and rejects mismatched format IDs. Startup of a second host remains an interruption even if it produces moving output. Deliberately pausing the programme in the rolling release path and whole-group alignment on finite replay remain engineering limitations.

### Local validation boundary

The Rust suite passed 213 tests and Clippy with warnings denied. Android NDK checks covered arm64-v8a, armeabi-v7a, x86 and x86_64. The host control probe reported 464 receipts, 176 applied effects, 48 explicit fallbacks and zero duplicate effects per JVM. The native archive probe reported 4,200 session decisions, 4,201 FIFO events and 4,200 metadata hits. The clear synthetic HEVC matrix decoded 1,300 pictures across 13 changes with 5,700 camera frames and zero frozen pairs. None of these host results proves phone or TV playback, app-wide CPU savings, secure output or licence renewal.

### Default phone map ownership finding

The ordinary phone profile selects Compose. An eligible viewer constructed the native pose owner but only the retained marker scene dispatched to it. The Canvas read positions and applied its own projection and smoothing. The Canvas now dispatches through the same native-first owner with a callback into the existing painter. A successful fused frame skips the Kotlin sample, projection and smoothing. Empty rosters are successful results. Packet and reference paths apply only on rejection or ineligible controls. Raw surface transitions must never advance one pose owner twice. Android still paints labels, handles input and owns the secure surface.

TrackMap and Laptop obtain HUD eligibility from the local timing session. OverlayTowerSampler reuses native lap and tyre indices and consumes the retained order when accepted. Sorting in the reference branch after rejection, live/unsupported records and platform label shaping cannot be counted as successful native draws. The host parity runs do not establish an on-device CPU win. Compare default phone Compose, retained tower and combined overlays on both video routes, including driver selection, safety car, rotation, map resize and label clipping.

### Follow-up verification at 4f1b5cd1

| Check | Result | Limit |
|---|---|---|
| Android JVM | 2,267 passed with no skips. The protected replay resume regression passed on the full camera sequence. | Robolectric and local fixture execution |
| Python | 806 passed including evidence rejection and the ordinary phone painter | Contract and report checks |
| Controller and HUD | JNI owner checks, 1,200 fused pose frames and exact 16,384-pixel host GLES parity | No measured phone or TV benefit |
| Source inventory | Automated scan of 126,768 lines in 550 Android production files and 22,828 lines in 64 Rust files, followed by targeted caller review | Text matches are leads. This was not a manual review of every line. |
| History | 185 of 185 non-documentation commits attributed through 4f1b5cd1 | Attribution does not establish installed activation |

**Open engineering and evidence.** A3.1-01 needs diagnostics-off receipts across all intended owners, including the default Compose painter in 4f1b5cd1. A3.1-03 and 04 need a validated in-place handoff across compatible groups and a supported secure transition that keeps the programme moving. The protected observer in faceac14 and separate owner measurements in db985fd5 make interruptions observable. They do not remove the pause. A3.1-09 needs the complete matched comparison and operator-approved protected playback support before any replacement. A3.1-10 and 11 need successful complete and resumed runs with trustworthy publication, route identity and measured audio, picture and resource evidence. No build, native player promotion or physical qualification is implied by these checks.

Android debug lint finished with 0 errors, 234 warnings and 10 hints. Debug instrumentation Kotlin, app benchmark Kotlin and both macrobenchmark Kotlin compilation checks passed. No connected device was available.

### Follow-up at c80a9a14

**Observed on Build 1197.** Each of the four failed A22_REPLACE_0 records moves from CLEAR_FINITE to DIRECT_REPLAY. The action durations are 5,893, 11,625, 11,781 and 11,620 ms. All four report sink disruption. These durations include recovery and do not measure the length of silence. The records do not show protected video causing these failures.

**Clear surface reset.** The loader could remember a submitted PTS after the surface had invalidated it. The frame fence could also remember a timestamp rejected by the loader. c80a9a14 invalidates the matching pending swap on reset while keeping the already claimed source. It accepts the first fresh timestamp acknowledged by both owners. The regression covers pre-open callbacks, stale owners, detach, reattach and publication. This reproduces a source-level race. The historical logs cannot establish whether that race caused every interruption.

**Clear and protected rolling playback.** 08068b25 records validated coverage only upon successful publication. Release the producer hold before waiting for another network capture when the same host and programme own a covered position and no frozen finite position is pending. Keep audio and decoder readiness checks. This removes a network wait from the critical path. It does not eliminate the deliberate decoder release during rolling replacement.

**Protected campaign.** Do not require an unavailable clear-only canvas receipt to finish applicable protected work. Report REQUIRES_SEPARATE_CLEAR_REPLAY, never credit the clear check, and keep all shared continuity, quality, geometry, HUD, pair and rapid checks. Unknown video format blocks admission and reuse. Read the existing player only, never construct a player for diagnostics.

**Verification.** The complete Android JVM suite passed at both 08068b25 and c80a9a14 with 2,269 tests and zero skipped. The Python suite passed 806 tests for the rolling and campaign changes. All 105 production wiring checks passed again after the frame change. A new automated inventory covered 126,833 production Android lines and 22,828 Rust lines. Manual review concentrated on the changed owners. Earlier lint and Rust results above retain their original scope. No connected Android device was available for secure output, actual first-motion delays, uninterrupted programme audio, or full campaign acceptance.

### Timing and comparison follow-up at bc6bfa07

**Camera deadline (20c9ebcd).** A later independent group could fall beyond the original submission deadline. For example, with 5.76-second video groups and a first deadline at 8 seconds, a retry at 6 seconds can only show its first picture at 11.52 seconds. Recheck the moving position and speed after pinning and give the second group its own output deadline under the original 18-second overall cap. Reject an unreachable group before decoder transfer. This does not shorten the stream's random-access interval. The release path for rolling playback remains separate.

**Media3 and Rust NDK (bc6bfa07).** The isolated comparison can fall back to a plain programme sample after a camera remux failure. Retain useful seek and A/V results but require the actual switch video digest, matching cutover time, local and HTTP observations from both engines, zero recorded sink underruns and plausible per-arm release timestamps for combined coverage. The external checker recomputes these checks from the rows. Rechecking Build 1197 still yields 10 of 16 scored principal pairs and unverified camera-with-programme coverage. This records requests to release video frames and audio sink evidence. It cannot establish actual audible or visible continuity. Production remains Media3.

The full Android JVM suite passed 2,271 tests with zero skipped and the Python suite passed 807. These are host results. No connected device, new APK, secure playback acceptance or new measured latency result is claimed.

### Clear and protected follow-up through b99f5fe8

| Change | What the code does | What remains unverified |
| --- | --- | --- |
| 1db2669f | For clear and protected rolling archive startup, listen for both Media3 owners to become ready. Check the installed window, actual programme timeline, active job, selected feeds, quality and owner identities. Remove the listeners before resuming, on rollback and on retirement. This can avoid waiting for the next sync tick or network poll. | A secure decoder transfer can still pause the programme. Ready events do not measure audible output. |
| 268b168f | Rust rejects malformed IRAP temporal layers before changing picture order. The independent clear prefix probe requires exactly one first slice, one IDR type and the base layer. | An internal IDR in a downloaded parent is not independently queued. Shorter safe splice intervals need matching sample boundaries and player queue support. |
| b99f5fe8 | During local HLS discovery, pure additions and removals can retain a rolling atlas with both original player owners and 2–8 feeds. Recheck surviving camera identities after selection. A new camera cannot inherit another camera’s old picture. | This does not unify the secure direct single-feed player and rolling multi-feed graph. Removing the host, changing the audio owner or changing protection needs separate coverage. |

The ordinary protected route still uses the authorised Android licence, Media3 and secure rendering path. The local and Cast production callers select protected composition with a real context. Rust must complete the accepted protected plan and fragment header before publication. The isolated clear comparison refuses encrypted video before copying any sample. Protected NDK parity is open.

The source inventory at b99f5fe8 scanned 126,983 production Android lines across 551 files and 22,861 Rust lines across 64 files. It also scanned 1,103 other text files and identified 24 binaries. This is automated coverage with targeted review, not manual line-by-line sign-off. The ledger accounts for 192 of 192 non-documentation changes since df426e5a. Attribution alone cannot prove installed native ownership.

Host checks passed 2,274 Android JVM tests with none skipped, 215 Rust tests, strict Clippy and release library checks on four Android ABIs. The Rust grid fixture and independent decode agreed on pixels, packet timing and random access. The synthetic transition matrix observed 13 changes, 1,300 pictures, 5,700 camera frames, 38 retained camera cuts and zero frozen pairs. The protected prefix planner matched the reference for 2, 4, 6 and 8 slots with no warm configuration reparsing. Those slots reuse encoded clear parameters. They do not test a CDM, licence renewal or a protected surface.

Required device checks remain separate for clear and Widevine replay. Start on one feed, add VER and HAM, add HAD without changing audio, remove HAD, return to one and grow to eight. Repeat near and away from random-access boundaries. Check the active decoder count, programme sink changes, advancing timestamps for each retained tile, first submission of the added feed, old and new coded dimensions and visible wait indicators. Repeat complete and interrupted/resumed campaigns on the same build with distinct protection identities. An unavailable case cannot count as passed. Keep Media3 in production.

The first Python run against b99f5fe8's changes exposed a test-only variable name error. After correction all 807 checks passed. Follow-up c680367d adds compact native timestamps and positions to the five-source offline viewer test and observes actual ordinary map frames and tower ranks while logging is off. It requires at least two nonempty Rust map submissions and a native tower permutation, with zero reference map frames, packet map frames, reference sorts or tower order fallbacks during the observation. Android instrumentation Kotlin compiled and 151 related source and reuse checks passed. No instrumentation execution is claimed. This fixture uses clear video only. Protected presentation still requires its own authorised run.

### Rapid selection and seek recovery at 94f9adeb

The earlier rapid-switch check treated dispatch of a seek as success. A queued command could therefore qualify a round before the target picture moved. The new check waits up to three seconds after selection for an advancing replay clock and renderer output on the requested feeds. It resets the sample on an owner, first-frame serial or seek change. A current clear or DRM round also needs preparation overlap, matching protection and positions within the replay clock tolerance. The reduced checkpoint carries these fields across successive resumes. The Python audit reports current-run dispatch-to-observed-motion intervals separately from inherited markers. This interval includes observation delay and cannot establish actual scanout or continuous sound.

All six Build 1197 campaign exports (five distinct attempts) lacked a rapid measurement. No new phone timing is available. The Android JVM run passed 2,275 tests with none skipped. The Python suite passed 807 tests. No APK was dispatched.

### Isolated comparison recovery through 90e97488

A new worker used to overwrite the old comparison journal during setup. A second interruption could therefore lose complete warm pairs before the newly captured sample was checked. 262f6149 carries a bounded flat set of pending pairs until the primary phase retires. Startup runs again. A half pair cannot contribute a single arm to another run. Reuse still depends on the exact recaptured clear sample, source and binary identity, hardware and thermal policy. Original run IDs remain necessary for independent verification. Completed comparisons, other groups and mismatched samples do not qualify. Seek, streaming and programme phases are measured again.

90e97488 normalizes only file creation and modification dates in the private single-track clear video remux before hashing and decoder use. Unexpected layouts retain the original file and a write error aborts preparation. The app never edits a provider source. This change does not give Rust NDK a protected playback path.

The Java-to-Rust host test used two remuxes with different dates. They initially had different digests and ended byte-identical. All 50 independently decoded frame checksums and timestamps matched. The test also checked invalid descriptors and continued ownership of the Java file descriptor. The full suites passed 2,276 Android JVM tests, 807 Python tests and 217 Rust tests. Clippy and Android release library checks for all four ABIs passed. The host experiment does not establish that muxer timestamps caused the earlier device failures. A repeated on-device interruption is still required.

### Rolling replay and campaign protection checks through fc497158

| Change | Clear and licensed replay coverage | Remaining limit |
|---|---|---|
| bde7c7ed | An already playing, separate programme can continue during video-only release on a rolling handoff. The release budget preserves startup lead and a 250 ms scheduling reserve at the current speed. The installation checks coverage again. The startup wait allows up to 60 ms of media time for readiness before requesting a hold. A pause from the viewer takes precedence. | Android scheduling can delay the hold. A finite host transfer, insufficient lead, delayed codec readiness or pressure can still interrupt sound. No second decoder is opened to mask a stall. |
| ba29b0bf | Both arms and all six HUD windows in a scoped campaign must retain the same decoder format protection at start, every sample and end. The resume journal carries those observations through repeated resumes. The offline scorer checks them independently. | Sampling cannot establish uninterrupted secure output. A DRM format alone cannot establish the active security level, licence health or presentation. |
| 5b22cab5 | A rolling replay seek waiting on a video handoff can follow a published atlas when the active producer, programme, local route, selected sources and installed binding still match. A replacement owner or Cast transfer cannot use this exception. | No evidence yet for seek response time on hardware. |
| fc497158 | Route analysis now distinguishes the sampled local decoder format from the historical PROTECTED_REPLAY graph name. Remote receivers stay unverified. | Build 1197 has 138 action endpoints across five distinct campaign attempts, excluding the duplicate export. All 138 lack this format measurement. |

The Android JVM suite passed 2,279 tests with zero skipped. The Python suite passed 809. A source join matched 165 Android native declarations to class-qualified source entries, 162 in Rust and three Android Swappy calls in C++. A matching declaration cannot establish runtime use or exclusive execution. Android continues to own licence sessions, secure output, player effects and UI. The diagnostic Rust NDK remux requires verified clear input. Secure media is never routed through that diagnostic for parity credit.

No device was connected for this check. Keep the full and resumed campaign results separate by replay, protection, network, configuration and APK. Compare audio sink progression, visible frame delivery, decoder lifetime and clock drift across 1→4→2→1, replacements and seeks. The latest changes have no on-device performance verdict. The six open coding checkpoints remain open.

### Engineering verification after Build 1197

The previous ledger treated some missing measurements as pending software. This review checked the implementation and regression tests for each reopened item. Local coding closure has no effect on package activation, phone, TV, promotion or independent review. Seven earlier checkpoints still have historical local evidence. The three below have new source-linked checks. This is not a declaration that all ten have been requalified together on one device.

| Checkpoint | Engineering evidence | What remains unverified |
|---|---|---|
| 09 · Media3 and Rust comparison | 27 JVM tests across PlanA25PlayerComparisonTest, PlanA23ReplayProbeReturnTest and PlanA25LoopbackOriginTest. Inspected actual Media3 release mapping in DecoderQueueWindow, the timed NDK release in player_probe.rs, texture verification, the two-stage rapid sequence, aligned fixtures and paced HTTP queue matching. The offline audit independently reconstructs ordinary seek targets at 60% and 25% and identifies missing or duplicated engines. | The last phone export still has 17 intact receipts but only 10 of 16 scored pairs verified. Six pairs must be measured on the corrected build. Media3 stays in production. Rust NDK handles only the isolated authorized clear comparison. |
| 10 · Campaign and resume | 47 JVM tests across CampaignControlsTest, PlanA22ResumeTest, CampaignExitTest, PlanA2ForegroundStopTest, PlanA31PublicationTest and PlanA22CampaignTest. Traced both controls through admission, replacement, deadline, terminal cleanup and export. A confirmed Back or Close records the initiator at the campaign guard. Loss of foreground is a separate reason. A missing last event cannot prove an exit cause. | No fresh 1,200-second run, replacement recovery or interrupted resume was executed on a phone. Require both protection modes on supported routes and exact run identity across resumes. |
| 11 · Measurement | 28 JVM tests across PlanA31DeviceEvidenceTest, PlanA2ActivationEvidenceTest and PlanA2AutomaticScheduleTest. The runner measures the six HUD windows separately and checks LANE_APPLIED and MAP_FUSED_DRAW inside the measured interval. Window-scoped decoder protection survives two resumes. The offline audit independently checks identity, timing, CPU and resource evidence. | In-window activation, actual motion, power, heat and resource reductions require matching phone and TV observations. The old out-of-window samples receive no credit. |

**Timing fixes.** e4270e63 allows a camera change on intentionally muted finite replay when the track is disabled and volume is zero. A missing audio decoder in ordinary audible playback still fails that check. Rolling clear and protected video correct skew above 50 ms and stop correcting within 25 ms. A 500 ms tick at 1× would change drift by about 15 ms at the correction rate. This is a controller setting, not a hardware timing result.

Rust seek timing now ends before logging. The exported events.log includes time before the final flush, final flush time, extractor positioning, prior sync timestamp, preroll through release, discarded output pictures and the first target PTS. The measured interval ends at buffer release. It does not measure the display panel. The observer writes no stage logs between dispatch and successful target release.

**Local verification.** 2,281 JVM tests passed without skips, 809 Python tests passed in the full run and 93 focused Python tests passed after the two new comparison tests were added. Rust passed 218 tests, Clippy with warnings denied and Android release checks for arm64-v8a, armeabi-v7a, x86 and x86_64. No APK build was requested from CI.

**Remaining engineering.** 01 still needs the complete ordinary-route review including diagnostics-off paths. 03 still needs retained-owner coverage across rapid selection changes and decoder recreation. 04 still needs a solution for group-boundary waits and transfers that cannot keep audio moving. Keep all three open.

### Camera transfer and warm cache follow-up

* a3790689 extends the existing publication wait to a single-tile switch and a removal during transfer. A stale selection must not tear down the current video owner. The wait checks both finite and rolling publication. Physical continuity remains unverified.
* be6900d1 fixes the case where an authorized clear replay cache populated before the viewer attached could stay on Kotlin membership decisions until it emptied. Rust can now inherit the existing membership on the first ordinary prune. The payload and authorization scope stay in place. Protected playback is excluded from this clear metadata import.
* 104 focused JVM tests and 106 production wiring tests passed. The JVM tests exercise the index protocol with a test backend. The Android instrumentation check needs the real library. No APK or physical result follows from these checks.
* 0e0337c6 rechecks ordinary selection at each installed scene even when eligibility remains true across replacement. The new Android instrumentation test compiled, 107 production wiring tests and 10 ledger tests passed. All 206 non-documentation commits were assigned to checkpoints.

### Startup and selection accounting follow-up

The rolling route previously paused an advancing audio programme if the video renderer remained unready after 60 ms at 1×. That is an explicit source of interruption. It does not establish the cause of any individual phone incident. In a57b2ee2 the clear and protected rolling paths use up to 300 ms at 1×, bounded by speed and verified spare capacity after reserving the startup lead and scheduling margin. At readiness the video owner can correct a 61–300 ms lag once using an already buffered position on its own timeline. The audio owner never seeks for this correction. A second buffering event must return to READY before the one-shot start. An exhausted window can still pause, and a video-only seek can cost frames. Test both on an authorized device. The finite clear path uses a separate adaptive splice.

31014e06 captures preparation CPU and native activity even if the selection returns early or a coroutine is cancelled. The failed interval has a distinct scope and cannot qualify as time to readiness. Process death can still prevent a final in-memory record. Missing fallback counts can no longer count as observed zero in scheduling comparisons.

**Reanalysis of the older phone exports.** The ownership tool now separates selection, steady and whole-arm counters. It checks timestamps and tests whether disjoint intervals together exceed the arm totals. Across six exports, 26 recorded selection windows reduce to 25 unique windows by cell and monotonic endpoints. Six renderer-only windows have no selection CPU duration. CPU percentage is process CPU time divided by elapsed time, with 100% per core. Compare total work and time together.

| Selection pair | Control elapsed / CPU ms | Candidate elapsed / CPU ms | Control → candidate CPU | Interpretation |
|---|---:|---:|---:|---|
| Eight-feed descriptors | 8,356 / 18,521 | 6,538 / 12,816 | 221.6 → 196.0% | Lower total CPU and elapsed time in this sample |
| Four-feed native lane | 6,580 / 10,831 | 7,292 / 11,700 | 164.6 → 160.4% | Lower average rate but higher total CPU and longer wait |
| Four-feed metadata | 6,353 / 10,374 | 6,553 / 10,934 | 163.3 → 166.9% | 17 candidate misses and no observed payload reuse in selection |
| Four-feed fused map | 6,415 / 10,758 | 6,151 / 10,162 | 167.7 → 165.2% | 254 fused draws during selection. Whole-process time cannot isolate map cost |

These intervals end at internal readiness. They cannot measure display latency, prove a particular camera stayed visible, isolate per-feature CPU or qualify promotion. The historical data predates all changes above.

**Verification through ddbce893.** All 2,287 JVM tests passed with zero skips. All 818 Python tests passed. Android instrumentation compiled. The production Kotlin and Rust host JNI probe passed including a fresh process, with 4,200 session decisions, 4,201 FIFO events and 4,200 metadata hits per lean run. Its control test included 48 explicit fallbacks, rejected stale receipts and zero duplicate effects. The compiled verifyLateNativeMetadataOwner test also ran against the real host JNI library, checking access order, expiry, membership and unchanged payload ownership. This was a host invocation of the Android test method, with no device attached.

The new diagnostic counters report the selected decision path for selection, seek, lane admission and metadata lookup. The offline report preserves absent reference counters as unmeasured. It distinguishes mixed windows from proof of duplicate work. Old exports cannot retrospectively demonstrate runtime exclusivity. Keep 01, 03 and 04 open. In particular, a cold addition can still wait for the next independently decodable group. A rolling replacement can still exhaust verified lead. These results do not justify replacing Media3, relaxing protection or claiming a fully qualified release.

### Camera ownership and decoder recreation

**Which incidents can we explain?** Across the six historical exports there were 138 unique actions. Only five had comparable final before/after decoder records. Four changed video owner and one had no observed decoder recreation. The other 133 include actions without a camera selection. Neither a missing callback nor an unfinished measurement proves smooth playback. In the first four reports 83 changing selections were sampled in progress, including all four A22_REPLACE_0 failures. Earlier versions lacked a usable after count in those samples. The data cannot tell us how many of these changes reset a codec.

**Changes since the last device run**

| Revision | Finding and change | Verification boundary |
| --- | --- | --- |
| 53f8061c and ab99749f | A second edit could arrive after handoff gates cleared but before a replacement picture. Local single-decoder edits now wait for the exact installed player, scene and capture with one decoder across the session. A removal during decoder release also follows the queued path. | A submitted picture is required even if the clock is paused. Supersession or a second decoder invalidates the wait. |
| bd9ee07d | A rolling decoder could inherit the first-frame flag from its predecessor. Reset it and match the current DASH representation and period before confirming output. | Shared clear and authorized protected rolling path. Secure surface behavior still needs Android testing. |
| 590ca465 | Waiting for speculative picker work could consume the remaining lead before an independent frame. Bound that wait by the 200 ms cap and preserve the queue lead plus foreground work allowance. | Skipping a wait does not make an independent frame arrive sooner. Re-measure both cold and warm changes. |
| 590ca465 | The diagnostic report can now compare decoder counters while a selection is underway. It retains separate final and interim classifications. | Even balanced init/release counts with one decoder at each endpoint are consistent with recreation. They cannot establish uninterrupted sound, motion or zero overlap. |
| e6ae5790 | A callback could replace a bound control owner before a delayed permission was taken. Check the owner and epoch again. Separate permission receipts from commands and skip success string formatting with logging off. | Host JNI exercised 4,200 ordinary decisions, 4,201 lane events and 4,200 index hits. The control probe reported 464 receipts, 176 effects, 48 explicit unsupported fallbacks and zero duplicates. Rebound seeks were rejected. This covers only the exercised operations. |

**Rapid sequence.** The host regression exercised 1 → 4 → 2 → 4 → 8 → 1 → 8 → 5 → 1 → 3 → 4 → 3 → 1 on a simulated surface. All twelve changes passed. Six simulated codec resets required a fresh submission. Duplicate claims were rejected. The test does not run a physical decoder. Retaining a rolling host still requires both the video and audible owners. A two-to-one change that retires either owner cannot be credited as seamless based on this test.

### Rolling audio deadline and ordinary controls

27d2abdd corrects an early pause condition shared by clear and protected rolling video. With 120 ms spent installing the video and 80 ms of remaining safe buffered playback measured afterwards, the previous calculation produced a negative wait. At 1× the new calculation allows those 80 ms. At 2× only 30 ms remain within the independent 150 ms deadline. At expiry, check both renderers directly before stopping the clock in case the READY event is still queued. Revalidate the selection, handoff and exact players after that callback. Exhaustion remains possible and requires a separate continuity measurement.

49023294 extends the ordinary five-feed Android test to issue unchanged speed, layout and quality commands. Require three accepted native decisions, zero reference decisions and the original playing host with a single decoder. The offline fixture has no audio. Compiling this test cannot establish that the packaged application passed it.

### Rolling measurement coverage

b6822185 carries the tap through direct removal, backend discovery and automatic retry. A rolling capture retains the action ID and resolves it against the current content and trace. When the installed host changes, the current trace observes that host and checks its selected tile identities. The same advancing-picture requirements apply in both scene views. A protected device may withhold frame timestamps. Missing evidence remains unqualified.

The first explicit rolling pause command and time after the tap are separate fields. FREEZE_BEFORE_RELEASE, RELEASE_TIMEOUT, INSTALL_HOLD and STARTUP_TIMEOUT identify specific application decisions. This instrumentation cannot detect every audio interruption. A missing pause command is not proof that the sink played continuously.

The initial local regression run through ab99749f passed 2,290 JVM cases without skips. The first Python batch straddled the timer change. Its old source assertion failed, and the updated 108 wiring tests passed in isolation.

### Source and bytecode ownership audit at b6822185

The automated line scan covered 551 main JVM source files (127,526 lines) and 66 Rust files (23,086 lines) plus the rest of the tracked text. Its 642 main-source review signals include 431 fallback mentions. These include JSON default values, decoder preferences, failure messages and diagnostic counters. A keyword match does not establish a duplicate calculation.

A separate inspection of 3,304 compiled debug classes resolved method calls by full owner, name and JVM descriptor. This avoids false matches between unrelated methods called open, close or nativeSeek. It found 203 distinct direct caller locations for 165 of 167 native methods, including two debug-only G0 probe methods. All 165 main declarations match native exports (162 Rust, three Swappy C++). Of those main declarations, 163 have direct compiled callers. NativePlanRHttp.open is used in Android regression tests. The app uses openWithRole. NativeProgressiveDownload.finish has no direct application invocation. The app uses finishOwned. Do not count the two unused entry points or the two debug probes as ordinary production work. A compiled caller can itself be an experiment or an unreachable branch.

| Source path inspected | Ownership boundary and open evidence |
| --- | --- |
| ProtectedHevcLiveComposition and ProtectedHevcCmafFragmentWriter | All three AppState entry points and NativeComposedCastSession use selectProductionFeeds. The application context requires direct native output. The context-free differential fixture cannot qualify a production frame. Android retains authorized decryption, platform playback and secure display. |
| FiniteArchiveMetadataReuse and ArchiveLaneCandidate | Rust decides admitted index hits, misses and lane grants. Lookup still retrieves the stored payload on a hit. A missing payload retires the index. Disabled or rejected candidates retain paths to reference code. Verify admission and per-request chronology on the installed application. |
| OverlayTowerSampler and NativeMapPoseCandidate | Accepted retained order skips the Kotlin sort. Native failure or ineligibility can still reach reference ordering or pose. Ordinary local timing HUD eligibility is separate from the finite clear control gate. |
| PlaybackControlRouter, ControlSeekBatch and AppState | The eligible finite clear session has a Rust command path. Android still checks the validity of effects, with some checks overlapping the Rust decision predicates. Direct, protected, live and remote playback cannot be claimed as users of that same clear control session. Preserve route and safety checks during further separation. |

The scan and compiled references support targeted review. They are neither an exhaustive manual semantic review nor evidence that every eligible route executes Rust on device.

**Verification at b6822185.** Repeated both suites with stable production and test sources. The full debug JVM fixture suite passed 2,292 tests with no errors, failures or skips. All 821 Python checks passed. Android instrumentation Kotlin compiled. No connected device or KVM is available. The 20-minute benchmark, interrupted-run recovery, protected transitions, real power measurements and NDK comparison still require device evidence. Keep Media3 in production.

### Surviving programme after rolling video host removal

5cb5af31 addresses a preflight pause outside the decoder timeout. The rolling video and audible programme can belong to different tiles. With the video-host tile removed, the programme may still be playing normally with zero video decoders. Requiring a previously rendered picture on that audio player would stop every source during the next preparation. Batch removal now preserves the same moving programme through retirement. The new camera preparation can assign the direct video role to that programme only if no other decoder owns it. It follows the same release deadline and validated coverage checks as the rendered path. Explicit pause, remote output, replaced owners, pressure and competing decoders are excluded.

This is a continuity improvement for the application command path. Changing the physical video host can still require another codec initialization. Keep 03 and 04 open pending retained video ownership and actual motion and sound evidence. The new branch does not convert protected content into clear media or add another video decoder.

**Verification at 5cb5af31.** Full fixture rerun passed all 2,293 JVM and 821 Python tests. No JVM tests skipped. Android test Kotlin compiled. The repeated source scan covered 127,562 main JVM lines and 23,086 Rust lines. Rechecking the compiled invocation sites gave the same 203 locations and the same two methods without direct production callers. No packaged or physical result was inferred.

### Settings dispatch and position decoding

**0bd718d6.** The previous Kotlin receipt checks independently evaluated equality and retry flags after Rust decided quality, speed and layout. These checks could duplicate the decision without incrementing the reference counter. For a bound replay command, Rust now decides whether to apply or ignore the setting. The Android adapter checks the permitted reply kind, field domain, usable speed and session lifetime. Audio ownership and destructive decoder changes retain independent platform guards. Unsupported routes still have a separate Android policy.

The production router and real host JNI ran 16 control cycles in each of two JVMs. Each reported 800 receipts, 464 effects, 48 deliberately unsupported or rejected cases, zero duplicates and rejection of rebound owners. The expanded test covers every layout flag combination, remote and held speed changes, invalid speeds and an injected platform failure. This does not measure CPU savings.

**010ad12d.** The native position decoder previously declined an entire position record when one coordinate contained a fraction. It now accepts bounded, finite decimal and exponent coordinates on both live and replay routes. It preserves the integer parser for unrelated fields. The implementation converts through double precision before storing the float, matching the application's JSON path even at a rounding boundary. Oversized, nonfinite and malformed values decline without publishing partial JNI rows. Unrecognized schemas remain outside the canonical decoder.

The first expanded host comparison tried to call an instance method on the class. The corrected probe invokes LiveTimingArchive.addPositions on an instance. The compiled app and host JNI agreed on the fractional examples, rejected overflow, accepted all 2,080 live timing records and preserved immutable publications. The Android test now compares actual coordinate bits and checks that malformed input leaves the previous output untouched.

**Local results.** The setting change passed 2,294 JVM tests with zero skips. The Python suite passed 821 checks. The updated Rust source passed 219 tests. The Android instrumentation sources compiled after the fractional test revision. Repeating the scan covered 127,553 main JVM lines and 23,130 Rust lines. The final bytecode review after compilation again found 3,304 classes and 203 direct JNI call locations. This verifies the inspected paths and does not certify every diagnostics-off branch, device decoder or media provider.

### Finite camera preparation cost

* 1e524446 returns the selected HLS probe indexes with the admitted rendition, playlists and initializations. This avoids a second timeline search for each camera. A rejected rendition cannot contribute the final indexes. Logging off skips two whole-race diagnostic counts per feed. A selection of eight feeds avoids sixteen complete playlist passes for those counts. The current segment's gap check, map check and encryption rules still run. The full JVM fixture suite passed 2,294 tests after this change.
* 25aa11be reuses the validated static DASH manifest only for a new probe of the same finite session. This is useful when an independent group was composed and validated but the clock crossed the acceptance boundary before handoff. A cancelled or failed parse is never cached. A new session still parses its own manifest. No HLS or DASH protection decision is bypassed.

Neither change alters the mandatory minimum queue lead or the availability of independent media. The number of omitted operations is known. No wall-clock benefit on an actual provider is claimed.

**Verification at 25aa11be.** The full suite passed 2,295 JVM tests with zero skips and 821 Python checks. The new two-camera test observed the same validated manifest instance while reading both newly required independent fragments. The Android test sources compiled. Source inventory covered 127,573 main JVM lines and 23,130 Rust lines. Compiled review covered 3,305 classes, with the same 203 JNI call locations. The release build and physical acceptance are outstanding.

### Rolling camera transfer and reentrant selection at d26da73c

| Change | Local result | Limit |
| --- | --- | --- |
| ed8f3329 | Clear and Widevine rolling publications now identify the selected atlas, actual source, video format, geometry and attached surface epoch for the codec receipt. The interaction owns the pending callback. Supersession, stale IDs, wrong dimensions and missing surfaces are covered. | A codec metadata callback is a release request. Output period validation and advancing EGL observations remain separate. |
| 648560f9 | A verified same-host rolling pair with exactly one hardware-eligible video owner keeps that track enabled. Other video roles stay off. Both clear and protected route tests reject a different protection mode, stale MPD or retired source. | Media3 still installs a prepared DASH source. A format or DRM change can still reset a codec. The new VIDEO_ROLE_RETAINED stage describes an app decision only. |
| cd2bd335 | A single buffered video correction may finish while the independent programme continues. The remaining wait is capped by both measured drift and verified spare coverage. Moving programme time now updates the HUD during handoff. | A late or uncovered replacement can still hold audio. A decoder change on a different video host is outside this optimization. |
| d2c57763 and d26da73c | The native selection observer copies the reply before calling its reporter. The production coordinator and Rust library passed reentrant begin, accept and cancel tests. Android instrumentation requires exactly one native selection and zero reference decisions at the five-camera removal request. | Android test compiled only. Direct playback and protected session transitions remain owned by Android. |

The first Gradle invocation straddled two edits and could not compile a test against the earlier production classes. The consolidated run compiled main and Android test code from the same revision and passed 2,298 JVM tests with zero skips. Rust passed 219 tests. Of 821 Python tests, 820 passed together and the simulated instrumentation gate hit its 60-second timeout. It passed in 29.237 seconds when rerun unchanged in isolation. Host JNI passed the session probe and the compiled timing probe with 2,080 native timing records and 2,080 telemetry samples.

Automated inventory covered 551 main JVM source files (127,696 lines) and 66 Rust files (23,130 lines). Targeted review covered staged handoffs, callback lifetimes, protection mode, activation and reentrancy. Compiled debug inspection found 3,306 classes and 167 native declarations with 203 call sites. The two older unused declarations remain as documented above. Static inspection does not prove every branch executes or substitute for a semantic review of every line.

**Still open.** The branch has no new provider run proving a lower camera latency distribution or continuous audio. Same-host role retention does not cover removal of the only video host, a changed programme, or incompatible archive formats. The ordinary Android route assertions need execution and the remaining ownership exceptions need reconciliation. Keep the production Media3 decision and device gates unchanged. No physical acceptance or build dispatch is recorded here.

### Rolling host removal and retained motion at 34d2970d

**00bb58dd.** Previously a pure removal could retire the rolling video owner while all replacement cameras still needed validation. The new path keeps the installed picture and independent programme during preparation on eligible local archive removals from three to eight feeds that leave at least two. This uses the existing authorized feeds. A new selection epoch, changed feed identity or changed playback destination invalidates the staged change. The release group includes the departing decoder. Zero active video decoders must be confirmed before installation on a different host. A failed preparation can replenish the original rolling source if the same request still owns it.

**ae592cfe and 34d2970d.** Retained motion starts with the requested tile IDs and source labels at the tap. A second advancing timestamp in the same decoder epoch is required before counting a segment. New atlas or epoch arrivals cannot borrow the first advancing timestamp of a previous partial scene. The tap and campaign reports separate incomplete observations from observed intervals over 100 ms. These are internal EGL observations of windows on a shared output. They cannot prove independent image content, uninterrupted sound or physical display.

**Local verification.** All 2,301 JVM tests and all 822 Python tests passed in the same revision with no JVM skips. Main and instrumentation Kotlin compiled. There were no Rust changes since the 219-test Rust pass. Automated coverage of 127,856 main JVM lines and 23,130 Rust lines was followed by inspection of 3,307 compiled classes. There were 203 direct call sites and the same two unused declarations. Manual review focused on the changed playback and evidence paths.

**Remaining limits.** The installed DASH window is finite during replacement preparation. Its producer is retired before the new capture starts. The window can run out before a slow fetch finishes. Changing the actual host still requires a decoder transfer. Removing the audible programme or changing its authorization needs a separate programme handoff. The new branch does not establish a latency or energy improvement on the user's device. Those outcomes require new measurements.

### Candidate 2471815c

Coding coverage refers to the implemented candidate. Verification and device outcomes are separate. The prior Build 1197 phone result remains failed.

| Checkpoint | Implementation and regression coverage | Still to establish |
|---|---|---|
| 01 | 118c911a links the observer of each control callback to the dispatch session. Six operations record requested, returned, failed and skipped callbacks. The host probe injects reentry and platform exceptions. The ordinary Android fixture checks idempotent controls with logging off. Missing historical metrics remain unverified. | Reconcile actual APK decisions, effects and surface output. Callback return alone cannot establish presentation. |
| 03 | fe0734d3, 76c74ce0 and 0d7be235 stage outgoing video and audio owners against real player identity and the original selection epoch. The programme successor must share a known clock, support audio and cover the position. Producer drain precedes decoder transfer. Tests cover invalid survivors, cancellation and cleanup. | Check rapid edits and codec callbacks on authorized clear and Widevine sources. Two-to-one uses ordinary restoration or eligible finite projection. A host change can require decoder release. |
| 04 | c5553679 removes a mute/unmute cycle on the physical commentary owner. 2471815c preserves the running capture during pure rolling batch additions. The previous MPD can replenish when memory, group and identity checks allow. No second video player is started for this overlap. | Measure retained motion, added camera readiness and audio gaps. Low memory, incompatible timelines, missing source coverage and startup timeouts can still force a hold. Media3 source installation can rebuffer even with the same video role. |

Neither Rust NDK replacement nor measured latency, CPU, battery or thermal improvements are inferred from coding coverage. Platform DRM stays on Android. No new authorization or protection-mode fallback is introduced.

### Consolidated verification at 2a991643

The frozen tree differs from implementation 2471815c only in documentation. On 14 December all 13 coding checkpoints had local regression evidence on this tree. Earlier test receipts remain in the ledger at 2a991643.

| Check | Result | Scope |
|---|---|---|
| Android debug JVM and instrumentation compilation | 2,306 JVM tests passed, zero skipped | Includes 19 coordinator, 18 archive camera, 11 presentation trace and 7 rolling startup wake tests. Instrumentation compiled but did not execute locally. |
| Python discovery | 822 passed | Includes stale, missing and failed command evidence and production route wiring. |
| Rust host | 219 passed, zero ignored | Offline locked test suite with the HEVC fixtures. |
| Session and control JNI | Passed | 800 receipts, 464 effects, 48 deliberately exercised fallback cases, stale commands rejected and zero duplicate effects. Also 4,200 session decisions and 4,200 metadata hits. |
| HUD and timing JNI | Passed | 1,200 fused map frames, zero Kotlin pose packet calls in that probe, tower tie and generation checks, 2,080 native timing records and 2,080 telemetry samples. |
| Lint and macrobenchmark compilation | Passed | Zero errors, 234 warnings and 10 hints. No on-device benchmark result. |
| Automated source inventory and compiled audit | 552 main JVM files, 66 Rust files, 3,310 compiled classes | 203 call sites for 165 of 167 native declarations. Legacy NativePlanRHttp.open and NativeProgressiveDownload.finish have no direct callers. Active alternatives are openWithRole and finishOwned. |

The source scan and targeted review cannot prove runtime coverage of every operation. No phone or TV was attached. Run the installed clear and protected camera matrix, complete and resume the 20-minute campaign, and capture the eligible clear-player comparison before judging continuity, resource gains or replacement. Media3 remains the default.

### Build 1200 follow-up

The standalone Pilot built and passed after the shared decoder module fix in 7223de95. The signed phone job ran 35 emulator tests and failed one, productionViewerLayersReuseMatchesFreshClearCapture. At the first onboard tile, the capture diagnostic reported a recorded root and ready descendants without a reusable revision. The job withheld the signed phone APK.

Candidate a5583dcb addresses a missing wake when the last descendant obtains its own revision after the root draw. Capture requests a fresh root draw only when the current child revision vector is complete and differs from the recorded vector. It still refuses reuse during the transition. The regression covers a late child, a successful reseal and duplicate ownership. Android instrumentation must still confirm the actual ViewerLayers failure is cleared.

On the fixed source, 2,307 JVM tests passed with zero failures or skips and Android instrumentation compiled. The failed emulator case remains the next signed-candidate gate.
