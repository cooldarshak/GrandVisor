# A7 moving camera experiment

The user-facing clock starts when the lab requests a camera. A correct picture and a second advancing picture must both appear in the enlarged rectangle. The main picture must match both. Timestamps are taken after checking the painted pixels and swapping the EGL window buffers. Sound comes from the same Media3 player through one PCM track. The test records AudioTrack head progress, track creations, underruns, decoder initializations and releases, discontinuities, buffering, and observed video gaps. A virtual device with host audio disabled cannot establish physical display or speaker continuity.

## How to reproduce

1. Use the isolated [A7 workflow](../../../.github/workflows/grandvisor-a7.yml) within the original deadline or a local API 31 device with the Android SDK, Java 21 and FFmpeg with libx265. The emulator jobs have two cores and software graphics. They install only the disposable app. No account credentials, playback tokens or service media are required.
2. From the repository root run the commands below with one Android device attached. Set PROFILE to phone31, tv31-lowram or tv31-standard to match the device. The two TV configurations have 2 and 3 GiB respectively.
3. The script expects 81 admissions and eight quality upgrades per profile. A missing row is a collection failure. The deadline and continuity decisions are independent of the workflow exit code.
4. In this directory run `python3 score.py` to recalculate the CSVs from the nine retained sets of events. The script checks row order, cohort identity, motion, first frame timing, access point alignment, readiness and upgrade ordering. Each timing percentile uses nearest rank over observed rows. For a failed run use the planned count as the denominator and report missing observations separately.

```sh
(cd experiments/a7 && python3 previews.py && ../../gradlew -p . assembleDebug)
PROFILE=phone31 bash experiments/a7/run-previews.sh
```

## What is measured

- **Fresh** starts with programme only and local compressed alternatives. There is no camera in the output texture at the time of choice. An independently decodable HEVC picture arrives every 96 frames at 50 fps. The choice is made at a seeded phase within each of eight strata. Late observations and the Media3 read horizon can shift the actual phase. The source switches only at an unwritten group. An unprepared service request would incur additional download and authorization work.
- **Picker** starts with programme only. Opening the picker requests a four-preview layout. A separate timer runs until all four visible 480×270 previews move. Each selection enlarges a region of the same decoded texture. The test keeps rendering the preview while it waits for the requested higher-detail 960×540 source at a legal boundary. Confirmation of the higher resolution is measured from the original choice. The fixed test window scales the images for display.
- **Director** schedules five pairs of synthetic event hints with long and short lead times. It models limited spare throughput and uses the emulator profile, available RAM, recent gaps and audio risk to limit prepared candidates. This tests timing and admission. Real race detection accuracy and actual network availability are outside this fixture. Inspect resident status per decision, including missed predictions.
- **Pool8 and pool25** decode every camera from startup. Each slot has a distinct moving pattern. The renderer checks a strip of identity and time markers, erases that strip, and promotes each hidden slot once in shuffled order. The 25 slots model 22 drivers plus three other cameras and use a pre-encoded picture. This tests decoding and display, without the Rust source count constraint.
- **Pool22** takes independently encoded sources through the actual Rust Atlas writer on the host and decodes the resulting 3584×1920 HEVC picture on Android. The programme has 1920×1080 visible pixels. Each camera has a 480×270 visible region and a 512×320 padded footprint. Four spare cells duplicate the last camera. The shader excludes padding. Every driver is selected once. Host work is completed before the Android test starts.

The first five layouts use a 960×540 programme. All six repeat generated 1.92 s groups with continuous timestamps. There is no call to the production player. All work after an Android selection, including the two presentation observations, is timed. Optical sampling introduces overhead. A skipped observation can have several causes, including the emulator or sample readback. App CPU is process CPU time divided by wall time in units of one core. It excludes out-of-process codec and host GPU work. PSS is a snapshot at the end of each cell. The files use simple patterns and their sizes cannot predict service bandwidth.

## Rust composition check

Run `python3 -B experiments/a7/pool.py` from the repository root with Kvazaar 2.3.2 at c997f08, Rust 1.91.1 and FFmpeg 7.1.5 available on PATH. The script creates 26 independent inputs in temporary storage, invokes the unchanged clear Atlas writer, verifies every source region and frame phase after FFmpeg decode, and compares the regenerated fixture hash with the checked-in asset. An encoder or muxer version change can alter byte hashes. See [host observations](host.txt). The timings cover 11 local writes per accepted layout using resident compressed inputs and an allocated destination. They exclude the encoder, Android decoding and network. The 26-input case checks that the existing 24-input guard remains in effect.

## Interpreting the scores

`under700` counts the second confirmed frame at strictly less than 700,000 microseconds. `cleanRequestsUnder700` also checks decoder count, releases, AudioTrack count and progress, underruns, discontinuities, stalls, reported drops and a 100 ms observation-gap limit during the request. `wholeCellClean` applies the continuity checks across the full run, including startup and quality transitions. The head observation gap is sampled at picture presentation, so a long gap can be caused by slow video sampling. A zero underrun count alone cannot prove audible continuity. Keep predecoded promotions out of fresh results.

### Smaller two-preview follow-up

Repeat the same procedure using `python3 previews.py --compact` and `STAGE=short PROFILE=phone31 bash experiments/a7/run-previews.sh`. For the 300 ms control select `STAGE=compact` with those same input fixtures. The follow-up uses 118 requests per profile, including 100 promotions from two constantly advancing 270p cameras. Both are already present at startup. The other cases repeat the fresh selection and Director tests with up to two preview candidates. Video admission after initial filling is 120 ms ahead of the clock, with the original reserve during buffering. Audio stays independent. The steady-state layout has half as many coded pixels as the original 1920×810 picker. This combined change and the distinct sampled request phases prevent attributing differences to any one variable.

### Evidence boundaries

The first [development run](https://github.com/cooldarshak/GrandVisor/actions/runs/52125235212) stopped at position zero with 16 packets queued. It yielded no valid choices. Media3 had to start playback to advance the clock that permitted more audio input. The lab now fills a separate audio reserve, allows a bounded video startup reserve and records subsequent buffering.

The [larger layouts](https://github.com/cooldarshak/GrandVisor/actions/runs/52125828410) ran at revision 4b1cd14. The phone ended the Rust 22-driver case on the first trial with `backward or stalled picture`. The 96-frame counter jumped by at least half a group, making continuous forward motion ambiguous. The checks rejected the cell. Its entire 22-request denominator remains in the summary. Both TVs completed the case. Treat the completed, smaller [follow-up](https://github.com/cooldarshak/GrandVisor/actions/runs/52126878766) at revision a18f5a2 separately. Artifact hashes appear in the input files. Only generated test markers, timings and counters are included.

The [queue control](https://github.com/cooldarshak/GrandVisor/actions/runs/52127708833) at revision 227f8ea repeats the compact fixture with a 300 ms steady-state video lead. The CSVs identify the lead explicitly. Use the files prefixed with `compact-` for 120 ms and `control-` for 300 ms. The larger cases have no prefix. Each of the 100 pair choices per profile uses one of the same two moving cameras. These observations measure repeated promotion reliability, with no claim of 100 independent network starts. Host audio is disabled on the emulator. CPU, frame delivery, and scheduling can vary across separate hosted runners.
