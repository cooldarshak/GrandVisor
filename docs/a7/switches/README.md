# A7 · Which cameras can move in under 700 ms?

**Decision** · Keep the release player unchanged. In the [final Android test](#matched-android-transport-test), early delivery plus a later decision reached 23/36 under 700 ms. The 24 deliberately favourable choices account for all 23 successes. None of the other 12 met the target. A comparable production input still needs validated trailing metadata, and the phone failed full-run continuity.

**Scope** · These experiments separate the cost of waiting for source pictures from the cost of committing the selection too early. They use the isolated Android package `app.grandvisor.a7` on `rustnativev3`.

[Plan](../../GRANDVISOR_PLAN_A7.md) · [Earlier all-driver comparison](../../GRANDVISOR_A7_PREVIEW_RESULTS.md) · [Lab source](../../../experiments/a7) · [First workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/52131261262) · [Repeat workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/52132677589)

## What the stopwatch measures

The lab starts the clock when the scripted user or Director selects a camera. It stops after two advancing pictures with the correct identity and the same phase as the moving main video. It reads optical markers from the rendered destination rectangle, checks the PCM playback head and times completion after EGL swaps. It also records the first picture, the time from opening the picker or event cue, and the later 540p upgrade. This is a display proxy. The emulators run with audio output disabled. Neither the phone's screen nor audible continuity can be certified here.

Each cell starts a new Media3 player with one HEVC decoder, a 960×540 main picture and a generated PCM tone. During the cell the player must retain both tracks. The emulator profiles are API 31 with two virtual cores and software decoders, one phone and two 1080p Android TVs with 2 and 3 GiB RAM. Pre-encoded alternative layouts remove real network, authorization and per-frame composition work from the local cases. The delayed HTTP case adds a controlled transfer. The real Rust writer is tested independently below.

Each cell has twelve choices per profile. The fresh cases start with no onboard active. The phase targets within the 96-frame cycle are 47, 5, 66, 34, 84, 55, 17, 76, 85, 86, 83 and 82. The last four intentionally probe the queue boundary. Actual phases can differ when a frame is skipped. Counts describe these cases only. The 36 rows span three devices and cannot qualify a device or predict the proportion of real taps that will succeed.

## Findings

[Repeat request data](run2/requests.csv) · [Per-device scores](run2/summary.csv) · [Fixture hashes](run2/inputs.txt) · [Initial results](run1/summary.csv)

Each of the first two runs completed 216 selections. The repeat at `2f1d677` is the comparison below. Times are milliseconds from selection. Percentiles use nearest rank. The continuity column includes only timely choices with clean observations during that request.

| Scenario | Motion under 700 ms | Also passed request continuity | First picture P50 | Motion P50 | Motion P95 | Worst |
|---|---:|---:|---:|---:|---:|---:|
| Local, 1,920 ms entries, choose at extraction | 12/36 | 11/36 | 1,061.0 | 1,087.6 | 2,219.7 | 2,240.7 |
| Local, 1,920 ms entries, choose at codec input | 20/36 | 20/36 | 602.5 | 613.4 | 1,869.6 | 2,198.9 |
| Local, 480 ms entries, choose at extraction | 29/36 | 29/36 | 469.4 | 499.1 | 743.0 | 761.8 |
| Local, 480 ms entries, choose at codec input | 36/36 | 36/36 | 270.2 | 293.8 | 568.6 | 651.4 |
| Delayed full HTTP response, 1,920 ms entries | 0/36 | 0/36 | 2,175.4 | 2,199.5 | 2,942.0 | 2,987.7 |
| Adaptive previews, all choices | 23/36 | 23/36 | 25.6 | 57.6 | 1,519.6 | 1,520.4 |
| ↳ Already advancing at selection | 23/23 | 23/23 | 20.9 | 49.7 | 67.4 | 79.7 |
| ↳ Outside the moving set | 0/13 | 0/13 | 1,469.2 | 1,481.9 | 1,520.4 | 1,520.4 |

**What changed at the decoder.** For the 1,920 ms groups, the first screen at `4f051ff` improved from 11 to 21 fast choices. The repeat improved from 12 to 20. In the repeat the control missed nine first entries. The later choice missed one. Eight matched intentions changed from slow to fast and none regressed across the threshold. Actual picture phases matched exactly on 28/36 pairs. The remaining cases started on slightly different frames. The shorter 480 ms groups are a generated control and have no demonstrated equivalent in the supplied F1 captures.

**Why sixteen stayed slow.** On 15 choices the next legal entry itself was at least 700 ms away in media time. On [2 GiB TV trial 10](run2/tv31-lowram.txt) the app was displaying picture 1816 when asked. Picture 1824 was the next eligible entry but the codec had already accepted through 1827. It had to use 1920 and took 2,199 ms. Waiting for less data cannot reclaim a submitted packet. An earlier decision or an already advancing preview could avoid that miss.

**What the preview actually buys.** The smaller layout reduces coded pixels by one third, from 1920×810 to 960×1080, and rechecks capacity during the cue. Readiness went from 13/36 to 23/36. Media3 preview drops went from 672 to zero across the three profiles. The changes were combined, so their individual effects are unknown. The repeat had 12/18 fast picker choices and 11/18 fast Director decisions. With 2,600 ms of preparation, 23/24 choices were ready. With 450 ms, 0/12 were ready. The remaining long-lead miss was the 2 GiB TV's eighth choice which started with a one-slot budget and still had a different driver advancing at selection. The median cue-to-motion time was 2,661 ms for long leads and 1,942 ms for short leads. Every requested quality upgrade completed. Median selection-to-540p time was 1,265 ms and p95 was 3,415 ms. A 50 ms promotion assumes preparation has already happened.

**Continuity failed overall.** Every repeat cell reported one video decoder and one track, zero premature releases, flushes, timeline jumps, sink errors and playback-head underruns. Only 3 of 18 full cells also met the observed gap, stall and drop limits. These were the phone HTTP case and the 3 GiB TV's 480 ms extraction control and moving preview. In the late 1,920 ms test the 2 GiB TV recorded two stalls and 37 drops. The 480 ms late case there recorded one stall and 18 drops. In the moving case the phone audio-head observation gap reached 100.799 ms and the 2 GiB TV had a 187.158 ms main gap. Head samples are taken on picture callbacks, so a long interval is inconclusive about actual sound. A missed optical sample can also reflect callback coalescing. The raw END lines retain skipped markers separately from Media3 drops. The initial run omitted the end-of-cell flush count, so full continuity remains unverified for that run.

**Decision for GrandVisor.** A small moving set is the best-supported option for a focused driver or an early race hint. Keep the main feed playing when an unprepared choice misses. Continue to require verified access points and measured headroom before changing the release queue. There is no evidence here that replacing Media3 would remove the entry constraint.

### Separate repeat and Android profile

[Third workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/52133990689) · [Scores](run3/summary.csv) · [Individual rows](run3/requests.csv) · [Trace query](trace.sql) · [Trace intervals](trace.csv) · [Diagnostic rows](trace-standard.txt)

At `c95a8ae` the phone and standard TV used the launcher. The low-memory TV retained the explicit profile. With the same fixtures there were 11/36 fast extraction choices and 21/36 late choices at 1,920 ms (440 ms late median and 1,813 ms p95). The late 480 ms control scored 36/36 with 35 clean request windows. The delayed HTTP test scored 0/36 again. The moving set covered all 24 long-lead requests and none of the 12 short-lead requests. All 24 prepared choices confirmed motion within 72 ms, with a 49.7 ms median. Both TV preview cases passed observed full continuity, while the phone recorded 450 drops. Emulator scheduling varies enough to make a single clean run an unsafe basis for a release decision.

The Android CLI graphics helper could not install on x86 Android TV. A separate 40-second custom Perfetto recording on the 3 GiB TV captured nine completed late-selection requests with no reported trace loss or low-memory kills. Their combined duration was 8,218.5 ms. The marker immediately before choosing the compressed group at codec input was 6,980.0 ms into that cumulative time (84.9%). This includes intentional queuing until a safe entry. The remaining time includes decode, presentation scheduling and the confirmation frame. The median after the marker was 139.8 ms. The slowest request spent 1,697 ms before this marker and 122 ms after it. The trace contained no app-layer FrameTimeline records. This measurement cannot certify physical display timing, and the diagnostic rows stay separate from the scores.

## A and B · Enlarge a live preview and adapt the pool

The lab can keep up to four 480×270 cameras in the same decoded image. The picker displays the active previews. Scripted Director cues keep them off screen. The pool starts at two slots and prioritizes focus, visible drivers, battles, pits, recent choices and favourites. The fixture varies spare bandwidth and samples device memory when each cue opens. During the repeat, every 20 advancing pictures the policy rechecks presentation gaps, stalls and underruns. It reduces capacity immediately and permits gradual recovery. A driver counts as ready only after two consecutive matching observations before selection.

The chosen crop expands within the same video texture. At an independent entry the source can upgrade it to 960×540. The smaller layout reuses the area of four previews for that upgrade. It does not keep four other drivers moving behind the upgrade. Each trial returns to programme-only before the next cue. Field prediction accuracy, simultaneous race events, persistent reuse across choices and sustained thermal cost remain unmeasured.

## C · What is available for a surprise choice?

[Build 149 aggregate](149.json) was produced from the three diagnostic text exports in the supplied benchmark. Only aggregate counts are stored.

- Thirteen distinct feed identifiers advertised ordinary HEVC at each of 270p, 360p, 540p, 720p and 1080p. The opened clear video initializations show 83 tiled 1080p records and 29 non-tiled 540p records. There is no opened 270p or 360p example in that capture. A trick-play listing cannot establish a moving feed.
- All 461 clear fragments contained 288 samples over 5.76 seconds with flags at indexes 0, 96 and 192. At the average 50 fps that suggests 1,920 ms. All 245 comparisons of lane zero with another lane in the same export, atlas, epoch and group had matching start, duration, sample count and sync indexes. The export lacks exact per-entry tick pairs. These checks do not certify independent bitstream entry on every picture marked by the container.
- There were 34 uncapped reports with aligned IDR candidates. The opened playlists showed zero parts. The logged content schema had no recognized mosaic hints. None of that excludes an unobserved service option. All 10 scheduled picker warmups recorded `press=false`. Scheduling alone does not establish residency.
- Record a new authorized clear replay with diagnostics enabled. Keep the same main and driver pair, and request 270p, 360p and 540p separately where offered. Allow at least 35 seconds in each mode because the RAP sampler is rate limited. Verify which renditions actually opened. An automatic quality override leaves that target unverified. The isolated APK cannot access the service. Share only redacted diagnostics and never credentials, signed links or protected media.

### Why real clear media may still wait for the whole response

The production [capture](../../../app/src/main/java/app/grandvisor/tiled/ProgressiveNetworkCapture.kt) already submits incoming prefixes to Rust. An independent-unit diagnostic only proves it could package a picture. Actual delivery also requires the right reader, memory, output configuration and proof for every source. The [session](../../../app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt) separately rechecks which cut is still unread. The late Android test works with simple generated access units. It does not replace these checks.

- In #149, all 461 fragment reports listed `moof,mdat,styp,sidx` in that order. The media bytes end **before** the end of the object. All eight production prefix attempts reported exact response lengths. Five recorded `LOCAL_UNIT_WAITING_FOR_SOURCE_SUFFIX` with the first picture prepared and three recorded `MEMORY_ADMISSION` before preparing any picture. These are decline observations. They do not assign a final outcome to each camera request.
- [Host reproduction](suffix.txt) used the same independent camera pictures with and without generated trailing boxes. The unchanged [Rust gate](../../../native/architecture-g/src/clear_atlas.rs) accepted a prefix with 13 pictures when the media box was terminal. With a trailing type and index box it returned `SourceSuffixPending` at 13 pictures and again at 96 before the suffix arrived. The complete, valid parents produced byte-identical output. Adding a second fragment header failed the complete check. The synthetic index has no references and tests box order only.
- The logged budget field is a process ceiling. [Admission](../../../app/src/main/java/app/grandvisor/tiled/SpeculativeMemoryAdmission.kt) also charges current foreground and optional work. Each of the three declines involved four lanes. These records cannot establish that raising a byte limit is safe.
- A future authorized service probe should check whether the same object supports accurate byte ranges with a stable validator. A separately validated suffix would need to match the exact response, declared media end and object length with no gaps or extra boxes. An unsupported range, changed object, encryption or ambiguous response must retain complete validation. No range support was demonstrated and no such request was sent. Keep protected playback on its existing authorized route.

### Single-response check after build 150

Run `python3 docs/a7/switches/progressive.py --suffix` with Rust, Kvazaar
and FFmpeg available. The [recorded output](single-body.txt) uses generated
main and onboard video. It reproduces the 76-byte trailer length observed
on the phone with a synthetic type box and index. Ordinary unqualified
inputs still wait for their suffix. With the exact response boundary
supplied, Rust packaged the first independent unit with 13 pictures staged.
The test rejected a wrong boundary, a second source of index bytes and
a corrupted final index. The valid parent matched the control byte for byte.
All 96 frames decoded from the units matched the control pixels and the
expected camera markers. This test measures media correctness. Real CDN
transfer, Android decoder timing and programme sound require the phone run.

### Rust composition check

[Host output](atlas.txt) · [Independent input generation](atlas.py) · [Writer harness](atlas.rs) · [Unchanged writer](../../../native/architecture-g/src/clear_atlas.rs)

Four consecutive groups changed one of two onboards and added a higher-quality copy of the selected driver. The same padded grid and decoder configuration carried an independently encoded 1080p main, 270p previews and 540p upgrades. FFmpeg decoded all 384 pictures in one stream. The checker verified 1,344 identity, resolution and phase marks. Host writer time covers resident data only. This control does not measure a live Android cut.

| Main interval | Onboard interval | Current Rust writer |
|---:|---:|---|
| 1,920 ms | 1,920 ms | Accepted all four groups, verified motion |
| 480 ms | 480 ms | Accepted the compatibility control |
| 1,920 ms | 480 ms | Rejected with Timing |
| 480 ms | 1,920 ms | Rejected with Timing |

The compatibility control packs four 24-picture closed groups into one 96-picture fragment. The number of parent fragments alone does not establish the usable entry cadence. This writer checks matching sample timing and sync patterns across inputs. Reducing just the onboard interval fails that check. Removing it risks an invalid picture dependency chain. A usable short-cadence route needs compatible inputs across the composition or a separately supported synchronized moving mosaic.

## D · Decide as late as the decoder permits

The control picks a complete group in the Media3 extractor. The alternative retains the 300 ms video and one-second PCM reserves, keeps the group choice open after extraction and chooses the compressed samples just before queueing an independent picture. A nonblocking input gate applies only at the entry. It expires after 145 ms and yields to recovery pressure. It never rewrites submitted data. This adapter accepts the generated clear, constant-format closed groups only. Variable timestamps, B-picture reordering, secure codec buffers and encrypted samples require separate validation.

The HTTP test opens a new loopback connection per choice, evicts the requested clip, delays the response 480 ms and transmits it over another 500 ms. It waits for the full fixture and validates configuration and all sample times. This deliberately models a full-response dependency. A suitably structured incremental feed could have a different result. These numbers do not measure the F1 network.

### Can the Rust writer get ahead of the download?

[Timing observations](progressive.csv) · [Loopback driver](progressive.py) · [Rust harness](progressive.rs) · [Paced host decoder](playout.py)

In the Android full-response test the median first byte was 492 ms, the last byte 1,007 ms and the validated group 1,052 ms. That design rules out 700 ms by construction. A separate host experiment uses the existing Rust `first_delivery_unit_diagnostic`, `continuation_unit` and `finish` checks rather than waiting for a full segment. A temporary crate root enables its internal test interface. The production source remains intact.

The main and an incumbent onboard are already available. Initialization is known. After T0 a local HTTP server sends a third, generated 270p camera in eleven bursts with a 480 ms initial delay and ten 50 ms gaps. The 33,289 byte group has a complete header and terminal media box. There is no new manifest, licence or live publication wait. The test packages the IDR and subsequent batches of up to eight complete, aligned pictures. It checks final parent validity and confirms the independently packaged stream decodes pixel-for-pixel like the complete parent.

| Host observation, 12 transfers | Median ms | P95 ms |
|---|---:|---:|
| First body byte | 482.0 | 494.1 |
| First validated independent unit | 482.6 | 497.0 |
| First nine pictures ready | 532.9 | 542.4 |
| Last byte of full response | 986.7 | 1,017.6 |
| Full parent verified | 988.8 | 1,031.2 |

The first nine compressed pictures became available 451–485 ms before the last byte. This is a measured opportunity on generated clear media. These numbers exclude the wait for a legal cut, decoding, presentation and audio.

#### Feed the early units into a running decoder

[Serial timing](playout-serial.csv) · [Two-frame timing](playout-ahead.csv)

One host software HEVC decoder starts with the 1080p programme and an existing 270p camera repeated in a spare slot. An independent 270p camera is absent. At selection the loopback transfer begins. The synthetic inputs repeat every 96 pictures with a fresh independent entry. If a cut is missed, the incumbent continues for another group. The test maps those repeatable groups to a monotonic 90 kHz timeline. A real replay would need the correct media at the new position, and a live race could also require waiting for publication.

The host verifies the identity and phase of all three regions on every frame. A cut requires the first nine pictures 40 ms before the boundary. The full-response comparator additionally requires all 96 pictures. It uses the same Rust path and holds back the early bytes. The first series decodes at the presentation deadline. The second submits up to two pictures ahead to the same decoder, with a paced software sink checking the result. Each row below has three trials per series, with the 600 ms comparison repeated at the same nominal phase.

| Time to next cut | Admission | Serial motion, ms | Two-frame motion, ms | Two-frame under 700 ms with maximum video gap ≤100 ms |
|---|---|---|---|---:|
| 600 ms | First nine pictures | 757, 705, 2,541 | 620, 620, 620 | 2/3 |
| 600 ms | Full response | 2,549, 2,548, 2,550 | 2,540, 2,496, 2,540 | 0/3 |
| 300 ms | First nine pictures | 2,247, 2,247, 2,247 | 2,240, 2,240, 2,240 | 0/3 |
| 1,100 ms | First nine pictures | 1,126, 1,131, 1,130 | 1,120, 1,120, 1,120 | 0/3 |

The 600 ms phase was chosen deliberately as a favourable case after measuring byte availability. One fast two-frame case had a 120.363 ms maximum video gap. None of these host trials has audio, a physical screen, Media3 or a hardware codec. At 300 ms the bytes arrived too late. At 1,100 ms they were ready well before an entry, but the next entry was itself too late. The phase dependence survives this optimization. No extrapolation to arbitrary choices is justified.

### Matched Android transport test

[Two-way Android test](https://github.com/cooldarshak/GrandVisor/actions/runs/52135391389) · [Timing rows](run4/requests.csv) · [Results](run4/summary.csv)

The local server prepares the generated access units after T0 and sends a timed sequence of complete HEVC packets over HTTP. Both cases receive the same pictures in the same bursts. The first case waits for all 96. The second publishes a snapshot after the first nine and continues receiving the rest. The Android fixture uses one already encoded layout per choice. The real Rust delivery checks run separately in the host experiment. No licence, manifest, hardware TV or live origin latency is included.

In this first Android comparison the full gate became ready in a median 1,037 ms and the progressive gate in 563 ms. The motion medians were 2,555 and 2,540 ms. Neither produced a fast choice in 36 attempts. At 1,100 ms of nominal lead the early case caught the next entry on all six occasions and reduced median motion from 3,048 to 1,120 ms. Every other choice missed that entry. All cases used one video decoder and one audio track without reported underruns, but none met the full continuity gate.

[Three-way Android test](https://github.com/cooldarshak/GrandVisor/actions/runs/52136386675) · [Timing rows](run5/requests.csv) · [Results](run5/summary.csv)

The last test retains both controls and adds a pending-request rule. For the next eligible entry only, while the requested camera is still in flight, the gate can wait until 40 ms of programme time remain. The wall-clock escape changes from 145 to 280 ms for that one pending entry. Audio is independent and pressure disables the wait. The timing rows record the first entry decision, media lead and pressure as well as eventual body completion. Both controls retain the usual 145 ms reserve. The identical phase targets deliberately oversample the expected 600–640 ms crossover, so these rates describe a favourable screen.

The first three-way trial at `d367372` finished all 108 selections. The full-response, early and later-decision variants had 0, 1 and 18 fast choices out of 36 respectively. The later decision moved before the final byte in 19 cases. Both TVs had eight fast choices each and the phone had two. No late-decision profile passed full continuity. The workflow failed the phone export check. In the third late-decision trial the HTTP completion and rendered selection lines were reversed between logcat and the Downloads file. Both lines were present. These observations are retained separately. The rerun serializes publication to both destinations and retains the exact comparison.

[Final Android workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/52137413079) · [Timing rows](run6/requests.csv) · [Results](run6/summary.csv)

All three profiles at `73eed89` completed 36 requests each. The automated D-pad test opened the network screen and compared the saved report with logcat byte-for-byte on each emulator. The workflow passed.

| Android arm | Under 700 ms | Motion before last byte | Median motion | P95 | Worst | Profiles passing full continuity |
|---|---:|---:|---:|---:|---:|---:|
| Wait for all 96 pictures | 0/36 | 0/36 | 2,551 ms | 3,062 ms | 3,074 ms | 1/3 |
| Release after nine pictures | 0/36 | 0/36 | 2,545 ms | 2,594 ms | 2,599 ms | 1/3 |
| Release after nine and delay only the pending decision | 23/36 | 23/36 | 649 ms | 2,296 ms | 2,590 ms | 2/3 |

In the last arm, median first byte was 517 ms, availability 568 ms and last byte 1,031 ms. The recorder found 29 first entries with data ready by the decision. All 29 caught that entry. Of the 29, six had over a second to wait. The median observed media lead at the decision was 93 ms. The 40 ms reserve applies only while a camera is pending. The two early-release variants had identical actual selection phases in 35/36 comparisons.

| Nominal time to the next entry | Under 700 ms with later decision | What happened |
|---|---:|---|
| 300 ms | 0/6 | Input arrived after the entry. The incumbent continued another group. |
| 600 ms | 12/12 | Median motion 620 ms. |
| 620 ms | 6/6 | Median motion 637 ms. |
| 640 ms | 5/6 | On phone trial 4 the app committed at 643.168 ms and data became usable at 649.793 ms. Missing by 6.625 ms led to 2,590 ms total. |
| 1,100 ms | 0/6 | Even the first possible entry was too far away. |

There was one video decoder and one PCM track per case. The late-decision arm had no reported drops, stalls, flushes, releases, jumps or underruns. All 23 fast choices passed request-level continuity. The 2 GiB and 3 GiB TV profiles scored 8/12 each with maximum programme gaps of 86 and 65 ms. The phone scored 7/12 but exceeded the full-run limit with a 110 ms picture gap and a 114 ms interval between observations of audio progress. This does not prove an audible break. The tests do not support a guarantee for any real feed, especially arbitrary live choices.

## Reproduce or collect hardware evidence

1. Install the separate A7 Lab debug APK on Android 12 or newer. It needs no account. Set the volume low and select **Run network tests**. Allow about three minutes. Save the result. Then run **Run camera tests** and leave it in the foreground for about five minutes. The second test has six separate cases and 72 choices. Brief breaks between cases are intentional.
2. Select **Save results to Downloads**. Keep both `GrandVisor-A7-*.txt` exports, device model and any audible breaks within a case. Repeat on the TV. The lab only uses a local loopback socket. No report is uploaded.
3. From this folder, run the commands below. The Android CI workflow regenerates the fixtures and runs the emulator screen. For the host check install FFmpeg with trace_headers, Rust, Python and the Kvazaar encoder used by the earlier pool experiment.

```sh
python3 -B -m unittest -v
python3 -B compare.py run1 run2 run3
python3 -B delivery.py run4
python3 -B delivery.py run5
python3 -B delivery.py run6
python3 -B score.py /path/to/GrandVisor-A7-device.txt
python3 -B source_probe.py /path/to/Benchmark.zip
python3 -B atlas.py
python3 -B progressive.py
python3 -B progressive.py --suffix
# The paced controls also require PyAV (tested with 19.1.0).
python3 -B playout.py
python3 -B playout.py --ahead
```

The source probe accepts text exports, ZIPs of text logs, local playlists and self-contained clear HEVC MP4 controls. It never follows playlist links. It reports actual IDR timing for clear MP4 controls separately from container flags in logs. Presence of a URL, a partial segment or a nominal resolution is insufficient to pass. No protected, Cast, authenticated service, live race or physical display result is inferred here.

The device ZIP uses the launcher source at `73eed89` and a local encoder build. [Device fixture hashes](device-inputs.txt) differ from [CI fixture hashes](run2/inputs.txt). Keep exports separate. Both sets use the same geometry, barcode identities, temporal checks and entry intervals. The debug APK SHA-256 is `abf6640f39f890e1fdcc5983ebf4a241bb8e42c889b9ddf1edbe3f122fc21cc6`. The app is separate from the signed release product.
