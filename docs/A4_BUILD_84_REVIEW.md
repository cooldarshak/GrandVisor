# GrandVisor A4 device review · build 84

The phone export matches GrandVisor 1.0.2640, source `258c09832233cd97110535177e048e17475bfd38`, and the APK hash recorded by the [signed workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/51313648874). It contains five log rotations with 64,476 lines and steady resource run `1238086748` on Abu Dhabi replay `1000010453` at 1×. Both the track map and timing tower were enabled. The resource suite completed and restored the original selection and visual mode. It recorded 18.07 minutes across 18 windows in a 21.14-minute run.

## Resource observations

| Feeds | CPU median and range | CPU ceiling | Peak sampled PSS median and range | PSS ceiling |
|---|---:|---:|---:|---:|
| 1 | 131.7% (125.3–133.0%) | 110% | 609.2 MiB (579.7–624.0) | 400 MiB |
| 4 | 144.0% (141.5–145.5%) | 130% | 877.5 MiB (828.7–910.3) | 475 MiB |
| 8 | 147.7% (145.2–155.6%) | 130% | 877.7 MiB (849.1–916.1) | 575 MiB |

Every window exceeded both ceilings. The audit verified sampled replay clocks, overlay configuration, network epoch, decoder ownership, process counter arithmetic and thread CPU endpoints for all 18 windows. Codec output was around 50 frames per second with one video decoder, zero recorded drops and zero reported audio underruns. The largest absolute cumulative sample clock drift was 68 ms. The battery temperature ranged from 34.8 to 36.7 °C. Android reported moderate and light thermal status during the run. Energy was unavailable.

The full matched comparison is unverified. Adaptive brightness changed from 128 through several lower readings in the first block and stabilized at 85. The first four windows started at moderate thermal status, while subsequent windows started at light. Windows 7–18 provide two full forward/reverse blocks with stable brightness and thermal status. All 12 still exceeded both ceilings. Use these observations for attribution and preserve the original requirement for three matched repeats.

In those 12 windows, the HWUI render thread and main thread together used roughly 50.6, 51.4 and 54.4 percentage points of one CPU core at 1, 4 and 8 feeds, respectively, using medians of the matched thread roles. Video GL used roughly 12 points. Graphics PSS was about 197 MiB at one feed and 338 MiB with four and eight feeds. These samples point toward shared Android rendering and the graphics baseline. Separate the one-feed overlays-off workload from the map and tower contribution before attributing it to a specific renderer. App-thread attribution does not measure GPU execution or SurfaceFlinger CPU.

The `SINGLE_DECODER_SCENE` logs identify a 1920×1080 single-source atlas through clear TextureView and a 2880×2176 atlas at both four and eight sources. All used a 2316×1080 output. Across 92 single-source scene summaries, the median was 250 new video submissions per five-second interval and zero draws without new video. Repeated delivery of unchanged pictures is a poor explanation for this run. The one-feed figures measure the composed one-slot route. Direct Media3 playback has no atlas and needs its own baseline. Equal atlas dimensions at four and eight feeds are consistent with the similar graphics PSS, with vendor allocation size still unmeasured.

## Other A4 evidence

| Area | What the export establishes |
|---|---|
| **A4-01 · Switching** | The resource workload advanced through all scheduled feed counts. The export contains no dedicated manual, scripted switching or physical picture and audio timing result. |
| **A4-02 · Lifecycle** | Two graphics owners were created and retired, with zero remaining. All 92 native slot messages overlap terminal activity in process-log order. There were zero client-invalid returns and zero backwards codec PTS across 269 windows. One Android `Choreographer.FrameHandler` post to a dead looper occurred during final Media3 release, logged as a warning and its exception line. The stack is an Android VSync dispatch. It cannot by itself identify which application owner retired that looper. |
| **A4-03 · Cache and network** | The capture logged 32 source cache hits. Every resource sample reported Wi-Fi on the same validated network epoch. The ZIP contains no elected origin recovery probe or matching body-progress receipt. A Wi-Fi change without a media request on the wire cannot establish the recovery case. |
| **A4-05 · Rust authority** | 6,402 operation receipts, 20 matched ordinary selection accepts, and no conflicting authority findings. Ten active route receipts remain unobserved. The resource workload does not qualify cancellation, restoration, reserve/claim, archive try-claim or origin recovery. |
| **A4-06 through A4-08 · Performance and parity** | Sustained phone observations are available. A matched comparison, long-run memory/energy and real TV or physical input/picture evidence remain open. AVC single-decoder stays on hold. |

### Terminal VSync warning

The video and audio owners retired on thread 20876 at 17:11:19.865 and 17:11:19.873 respectively. The app recorded `SCENE_TERMINAL_RELEASE` at 17:11:19.898, the same millisecond that thread 20876 emitted the warning. The stack ends at Android `FrameDisplayEventReceiver.onVsync`. The packaged Media3 1.11.1 code unregisters its VSync callback in `VideoFrameReleaseHelper.onStopped` and quits its owned playback thread in `PlaybackLooperProvider.releaseLooper` after renderer teardown. A late Android display event reaching the shutting-down Media3 thread fits this trace. The evidence covers one release. It credits the observed app codec ownership and leaves phone and TV lifecycle acceptance open.

Record the unmatched observations with `python3 scripts/a4_resources.py --describe-confounds <Benchmark.zip>`. It returns verified per-window counters and exits nonzero for this run. The next independent capture can focus on Wi-Fi recovery. For a matched resource repeat, set a fixed brightness and start each block at the same OS thermal level. Use the [physical checklist](A4_PHYSICAL_ACCEPTANCE.md) for the remaining criteria.
