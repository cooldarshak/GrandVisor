# GrandVisor A4 device review · build 81

The phone export matches GrandVisor 1.0.2634, source `8979c4baf35de98d8d655eb3565a37ef14140002`, and signed APK SHA-256 `9c372a89637c342fd6a8afa895131752009754c82010a631d0aa24fde7d332d4`. It includes 36,761 log lines across three rotations, HEVC switching run `1229654525`, and HUD screen `1229868409` with all four raw windows. Both workloads used replay `1000010453` at 1×. There is no TV or sustained-resource report in this export.

## Measured changes

| Measure | Build 80 | Build 81 |
|---|---:|---:|
| Scripted HEVC edits within limits | 19/20 | 20/20 |
| 4→8 app motion submission | 5.700 s | 3.743 s |
| 4→8 prerequisite and video reads | 1.806 s + 2.391 s | 0.729 s + 0.747 s |
| Installed hide / reveal motion submission | 44.6 / 96.2 ms | 54.0 / 61.7 ms |
| Installed hide / reveal feedback submission | 139.8 / 159.8 ms | 143.4 / 121.5 ms |
| Dedicated picker Apply to motion submission | 1.311 s | 1.322 s |
| Overlays off, CPU / peak sampled PSS | 144.6% / 760.1 MiB | 148.6% / 776.8 MiB |
| Both overlays, CPU / peak sampled PSS | 181.6% / 786.1 MiB | 189.7% / 816.2 MiB |

CPU is normalized to one core. The 4→8 edit passed. The selected group and origin reads differed, so one run cannot attribute the improvement to dispatch order. The harness recorded three staged two-feed candidates in other cases. The dedicated 500 ms check had no reusable picker entry before Apply. Its warm job ended without stored video and the late promotion was refused. The first two rapid edits were superseded and the last two submitted at 52.8 and 36.0 ms. The backward seek's observed interruption was 863 ms, above the 800 ms criterion, with zero app-reported underruns in that observation.

The four HUD cells reconcile with their raw windows, and OS thermal status stayed stable within the screen. In build 81, the tower added 15.3 CPU points, the map added 33.1, and both added 41.1 against off. Unique app video submissions stayed around 49.6–49.9 per second across the cells. The overlay order changed between builds. Treat the increased CPU and PSS as signals for controlled comparison. The off baseline still exceeds the four-feed steady targets of 130% and 475 MiB. The 12-second screen cannot establish a sustained trend.

## Work across the remaining milestones

| Milestone | Device evidence and coding follow-up |
|---|---|
| **A4-01 · Input and switching** | The latest scripted ladder passes. Physical motion and feedback remain open. The remote OK/Enter path now records Android key dispatch separately from touch, script and accessibility activation. External observation still supplies physical press, visible feedback and moving picture. |
| **A4-02 · Lifecycle** | Eight graphics owners created and retired, with none left. The 66 timestamp windows contain zero backwards codec PTS. There were 862 zero-wait dequeue refusals and 506 slot warnings, including 170 that overlapped playback in process-log order. Zero invalid client returns and no dead-handler posts. After confirmed terminal release on the clear adaptive route, the follow-up fences the graph immediately and transfers cache teardown to the existing bounded worker when capacity is available. Native slot attribution and physical route changes remain open. |
| **A4-03 · Network, cache and timing** | 260 source hit observations across the capture, including 192 at the 64 MiB tier. The rewind reads used three cached and three origin sources. Both timing views reported 22 cars/rows in about 1.59 s on the observed HUD launch. All 32 camera `HttpDataSourceException` transfers were marked aborted. The raw read table also records 28.5 MiB of partial bodies. The follow-up gives the recovery gate the actual archive cancellation signal to avoid treating a locally canceled read as an origin outage. A real Wi-Fi interruption and account/network boundary still need validation. |
| **A4-04 · AVC** | Single-decoder remains on hold. |
| **A4-05 · Rust authority** | 2,572 receipts across 14 classes, zero authority findings, and 45 matching ordinary selection accepts in the capture. Native playlist and init known misses are newly observed and consumed. Phone/TV instrumentation now asserts ordinary cancel/restore, current versus stale quality and commentary claims, and Rust recovery admission followed by body progress for both programme and preparation. Actual authorized-device receipts and both archive try-claim routes remain open. |
| **A4-06 · Rendering and phone/TV parity** | The previous emulator pair passed panel input and rendering fixtures. Build 81 recorded a 739 ms main-thread stall sampled while inflating the unused Media3 transport controller, and a 1,002 ms HWUI frame. The follow-up removes the unused controller from direct tiles while retaining the video surface, captions, and overlays. It also moves the metadata index retirement wait off the UI thread. Physical D-pad and panel parity remain open. |
| **A4-07 · Sustained resources** | The resource sampler counted four materialized players even when only one was active and three were empty parked shells. The previous audit assumed that every non-AVC window had exactly one materialized player. The follow-up reconciles the extra shells only when each is idle, unattached, decoder-free and has no active buffers. Process PSS still includes their allocations. Sustained windows now also collect bounded endpoint thread CPU to identify the video GL, texture-latch, HUD, and playback work. The resource limits and physical gates remain open. |
| **A4-08 · End-to-end qualification** | The app identity is verified and build 81 passed the two signed emulator installs. Physical phone/TV parity, the complete production continuity and geometry suite, and independent device review remain open. The resource report and switching report cannot substitute for those receipts. |

Use the [physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) for matched device runs. The smallest cross-milestone pass is a 4→8 edit, a remote Apply on TV, exit during a prepared HEVC edit, a Wi-Fi interruption and recovery during playback, and the A4 sustained resource run. Each action has a distinct gate and can be repeated independently.
