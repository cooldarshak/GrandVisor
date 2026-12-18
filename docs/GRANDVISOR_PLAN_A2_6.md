# GrandVisor A2.6 — seamless replay and A2 follow-up

Start at 9fa8aea9 on native-rust. Preserve existing controls, programme audio, captions, authorization and manual quality. Use one continuing player, decoder and Surface. The reference is uninterrupted visible playback when adding Hadjar to Main, Verstappen and Hamilton and shrinking a 1080p main plus 540p Verstappen to main alone, then expanding again.

## Playback
1. Use a persistent Media3 video period and sample stream with per-layout CMAF initialization. Admit only compatible hardware adaptive HEVC changes within the configured codec envelope.
2. Compose the active inputs through the existing Rust pipeline. Use direct single-feed passthrough. Check coded and cropped output dimensions, mapping and discarded input retirement separately from maximum codec buffer capacity.
3. Keep compressed media preparation ahead of the decoder-facing queue. Reserve an upcoming common random-access group, re-evaluate if late, and preserve playback while fetching. Fence cancellation, network changes, owner retirement, stale selections and seeks.
4. Switch the image mapping on the correct frame. Require uninterrupted retained pictures and audio, no spinner, black or stale frame, no decoder restart. Track acknowledgments and prepared appearance at p95 100 and 500 ms respectively. Cold targets on capable routes are 2 s for 1→4 and 2.5 s for 4→8. Record unavailable or failed transitions individually.

## Automatic tests
Keep 30 arms in 15 matched pairs, all 12-second windows, six balanced continuity rounds, six HUD baselines and 108 map geometry cases. Include 3→4→3 and 2→1→2, growth to eight, 5→1, replace, seek, cold and warm cases. Match actual resolution and activation. Reserve 60 of 1200 seconds for terminal processing. Save whole matched receipts and allow exact remaining-work resume. Keep previous APK results historical. Export, stop owned playback, return to catalogue and toast on every outcome.

Compare Media3 and Rust sequentially on identical local and HTTP media. Measure actual transfer bursts, high-low-high recovery, missing-byte restart, matching fault placement, forward/backward seek, audio sink progress, underruns, skew and camera cutover. Reopens cannot establish adaptive continuity. Cover watchdog termination and partial export for both comparison and standalone Pilot.

## Older obligations and qualification
Keep every older plan and evidence record. Recheck native selection, metadata freshness, lane ownership, scheduler, descriptors, source timeline, mapped pixels and tower upload demand. Compare matched process CPU, PSS, allocations, thermal and cadence. Target 25% lower incremental map CPU, 10% lower total CPU or measured latency benefit, at most 5% additional PSS. Preserve the A2 conditional decisions on provider authority, extra copies, alternate graphics, timing, profile-guided optimization and UI prototypes.

Run the available Rust, JNI, JVM, Python, receiver, ABI, lint, Android and packaging checks before one candidate dispatch. Physical gates include the A1 inventory and the A2 physical campaign on phone and TV, marked motion and acoustic capture, all feed directions and overlays, map save/rotate/reopen/remote input, Wi-Fi/mobile, 1× and 1.5×, endurance and recovery. Keep live, protected, PiP, Cast and independent promotion review open until proven. Media3 remains the production player.

## Implementation and limits

For eligible clear finite HEVC replays, the single-camera path uses its original video samples. The archive graph owns the continuing Media3 period, video queue, programme audio and caption sources. A new selection has an independent finite manifest and HEVC initialization. Only the unread part of the video queue can be replaced. The candidate must have the same programme time grid, compatible parameters and an admitted hardware envelope. The adaptive renderer's maximum allocation can exceed the current picture size.

The renderer uses the incoming picture's own coordinates on the first matching texture. Publication requires a successful swap for the new representation. The old picture can continue advancing if a boundary passes before Media3 claims it. One unclaimed change can move to the next usable group. A superseded graph cannot supply a new representation. Post-claim failures and device decoder errors still need physical fault testing. No second player, second decoder or parallel live preview is started by this path.

There is a real wait for an independently decodable picture. A long GOP, slow network, different audio or captions, protected content, or a codec that needs a restart can prevent a seamless switch. The application preserves the existing hardware safety checks, including the TCL recreation rule. Fixed-slot and nonadaptive controls are separate from the new evidence. A request, queued sample, buffer limit or hidden window alone cannot establish a successful resize.

## One-click device runs

1. Install the signed update over the same app and retain its data. Open a long recorded race, choose Single decoder, leave the compact clear atlas trial off, use 1× and start with the main broadcast. Enable diagnostic logs. Use a replay with at least eight authorized channels.
2. Open Layout → Diagnostics. **Run remaining benchmark tests** continues compatible work. **Run complete Plan A2.6 benchmark (20 min)** measures the whole campaign on this APK. Leave the player in the foreground. A follow-up duration cannot qualify the complete campaign.
3. The campaign attempts the 1080p main plus 540p camera, removal and restoration with temporary quality choices. It records the actual resolutions, cropped output, representation, decoder reuse, frame count and audio lifecycle. It also includes three to four to three cameras, replacement, rapid changes, return to one and all scheduled comparison arms. A missing exact offer is reported. The campaign ends with a toast and returns to the catalogue.
4. Reopen the recorded race and select **Compare Media3 and Rust NDK playback** in Diagnostics. Let the isolated comparison finish. The paced network test measures high-low-high decisions with separate opens. A separate local test passes three adjacent groups through each engine on one decoder, verifies output widths at rendered buffers and rejects a restart. Both are required for an internally complete screen. A local size change does not prove provider-controlled live streaming.
5. Keep both ZIPs from Downloads/Pitwall/Benchmark/PlanR and the diagnostic log. A partial or unverified result identifies missing evidence. A missing export confirmation means the public ZIP could not be confirmed. If the OS stopped a run, resume the campaign on the same replay and settings.

## How to evaluate a run

Run `python3 scripts/plan_a26_report.py CAMPAIGN.zip` on the exported ZIP. The report separates the next UI callback, first moving requested picture, per-feed timing, visibility and observed gaps. An exact warmed fragment receipt is required for the prepared group. Absence of a receipt alone does not prove a cold cache. CPU uses 100% per occupied core. Memory uses median sampled PSS. Relative deltas are shown only for matched steady windows on a stable network and verified APK. Prior APK pairs, missing media, unmatched thermal windows, and tests that exercised only the transition cannot establish a steady improvement. A single trial cannot establish a performance trend.

For the synthetic archive test, supply the HEVC tile fixtures and an empty output directory through `GRANDVISOR_HEVC_TILE_FIXTURE_DIR` and `GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR`. Run `F1HlsFeedCaptureTest.fixedArchiveFirstCameraAndLargerSelectionsShareOneStream`, followed by `python3 scripts/plan_a26_adaptive_hevc_probe.py OUTPUT_DIRECTORY`. The JVM test fills a real Media3 sample queue, discards only the unread tail and consumes a new initialization and picture. FFmpeg independently checks frame sizes, random access and retained-camera luma across the three groups. These checks leave physical display and audio qualification open.

## Disposition of previous work

| Area | Current scope | Evidence still needed |
| --- | --- | --- |
| A2 and A2.1 | Rust selection, lane, scheduling, descriptors, map, tower, metadata and timeline paths retain their original candidate or production status. Session, transport and pixel probes exercise the native code. | Device CPU, memory, thermal, cadence and exact activation. A2-29 stays conditional on isolating a graphics bottleneck. |
| A2.2 and A2.3 | Automated campaign, standalone Pilot, and in-app comparison remain separate. An interrupted comparison retains its last checkpoint and reports export state. | Representative phone and TV sessions, acoustic output, visual continuity and sustained streaming. A2.2-28 remains conditional on independent review. |
| A2.4 and A2.5 | Whole-pair resume and current-run evidence remain separate from earlier builds. Changed comparisons and continuity rounds are rechecked. A cache miss cannot count as fresh native payload reuse. | Verify 20-minute completion including publication, stable paired data, and all 108 geometry cases alongside physical touch, remote and reopen tests. |
| A2.6 | Adaptive clear replay, real queue replacement, frame mapping, balanced A/B and measured HTTP fault placement. | Hardware-specific timing, one-decoder admission, picture, audio and resource targets, including poor-network recovery. Media3 remains the default. |

## Local evidence for 813daf33

| Check | Result | What it establishes |
| --- | --- | --- |
| App and Android tools | 2,113 app JVM tests passed, zero skipped. Android lint had zero errors, 234 warnings and 10 hints. Android test and benchmark variants compiled. | The host suite exercised the Media3 queue, including the two transport fixtures. Device instrumentation still needs to run. |
| Native and scripts | 195 Rust tests, strict host Clippy, 660 script tests, nine synthetic memory tests, receiver checks and standalone Pilot verification passed. | Host behavior and cross-compilation. |
| Android packages | Local debug and instrumentation APKs assembled. The local app passed signature and 16 KiB alignment checks. All four packaged Rust libraries exposed the adaptive and existing comparison functions. | The update key and installation still require the signed CI artifact. |
| Independent decode | 150 frames at widths 256 → 512 → 256 with identical retained luma. Grid, tiled and mixed Rust output matched reference pixels and timing. A separate synthetic four-camera scene decoded with a tower and moving track marker. | Encoded output and geometry under controlled conditions. Android decoder reuse and screen timing remain open. |
| Native graphics and transport | The host EGL test reused texture storage, matched the expected pixels and released all textures on trim. The local HTTP/1.1, HTTP/2 and HTTP/3 checks each delivered 4,194,304 exact bytes. | Synthetic graphics parity and local transport. |
| CPU interpretation | The scalar UI model probe took a median 7.85 ns in Kotlin and 15.22 ns through Rust JNI on this host. | Keep small scalar UI work local. Use matched Android samples to decide whether batch map and tower work improves total CPU. |

No device was connected during this verification. No previous build's physical result has been carried forward as a pass on A2.6.
