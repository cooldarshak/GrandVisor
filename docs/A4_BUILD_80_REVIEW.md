# GrandVisor A4 device review · build 80

GrandVisor 1.0.2632 at `dd2c6691c7e389a44cac5670c3663d64203f3c85`. The APK SHA-256 in both exports matches the verified signed package. This phone capture contains 34,058 lines across two log rotations, one HEVC switching run (`1226758319`), one four-state HUD screen (`1226898999`), and all four independently exported HUD windows. The workloads used replay `1000010453` at 1×. Figures below describe app-side evidence unless explicitly identified otherwise.

## Camera switching and playback

| Measure | Build 79 | Build 80 |
|---|---:|---:|
| Scripted edits within revised submission limits | 20/20 | 19/20 |
| Scheduled returns to one video decoder within 2.5 s | 3/3 | 3/3 |
| Longest observed return to one video decoder | 1.830 s | 1.782 s |
| Installed hide / reveal moving-layout submission | 45.6 / 44.3 ms | 44.6 / 96.2 ms |
| Installed hide / reveal feedback submission | 144.8 / 82.7 ms | 139.8 / 159.8 ms |
| Picker Apply to moving-layout submission | 1.323 s | 1.311 s |
| Source cache hit count for the switching report | 245 | 293 |

The 4→8 addition took 5.700 s against a 4.500 s limit, compared with 1.866 s in build 79 on the same replay. It spent 4.629 s before arming and 1.071 s from arm to motion. Its measured budget records 1.806 s of prerequisite reads and 2.391 s of video reads with zero overlap. Build 79 measured 0.542 s of prerequisite reads, 0.445 s of video reads and 0.169 s of overlap. Five build 80 video lanes required origin reads. Four new lanes started in the first wave. One retained lane with a cache miss waited 892 ms for a worker, then needed another 1.498 s to read. The unchanged worker pool now orders multi-addition misses by expected transfer cost across both retained and incoming lanes. A single new camera retains its existing priority. The measured delay also includes prerequisite and origin time. The dispatch change has no device timing result yet.

The picker warm job for trace 41 promoted the exact resident parent after 2,515 ms of replay advance, and the foreground consumed one fragment. Build 79 refused comparable late promotions. Build 80 still declined pre-Apply composition with `ARCHIVE_GRAPH`. At that point, the original Media3 queue and the published source had separate owners after an adaptive splice. The follow-up checks cache residency and lane identity against the published source, and keeps renderer watermark, cut proof and decoder handoff on the original queue graph. It revalidates both identities at Apply. This gives the prepared route a chance to run after prior edits. No pre-Apply prepared cut was proved in build 80.

The first two rapid edits were superseded. The third submitted motion at 108.0 ms and the final one at 49.4 ms. The standard feedback check at step 19 also missed. The reports captured zero positive app audio underrun deltas and 47 passing programme verdicts. This provides internal audio-continuity evidence. It leaves audible continuity and physical timing open. The first pacing on/off pair read the same cache paths and submitted in 2.032/1.999 s. The repeat used different video read paths. Keep the pacing comparison open.

Android corrected two retrograde `AudioTrack` time readings of about 0.37 ms and 0.007 ms. These are audio timestamp observations separate from the codec video PTS audit. All 46 `CAMERA_TRANSFER` exceptions of type `HttpDataSourceException` report `aborted=true` and `candidate=false`. Their paired read table records about 43.5 MiB of partial transfer bytes, including 7.5 MiB on reads marked speculative. Cancellation is working, and the partial bytes still carry a cost. Separate seek and workload-transition cancellations from ordinary playback before changing read-ahead policy. A startup log also reports image disk-cache lock contention, which merits a cold-start trace with network and storage costs separated.

## HUD and base resource screen

| State, in run order | CPU as % of one core | CPU difference vs off | Peak sampled process PSS | Unique submitted frames per second |
|---|---:|---:|---:|---:|
| Both | 181.6% | +36.9 points | 786.1 MiB | 49.3 |
| Off | 144.6% | — | 760.1 MiB | 49.6 |
| Tower | 154.8% | +10.2 points | 759.1 MiB | 49.6 |
| Map | 162.1% | +17.5 points | 792.4 MiB | 46.1 |

Each cell has a 12-second window and four process PSS samples. The four raw windows reconcile with the summary and OS thermal status stayed at level 3. All four used one active video decoder, a 2880×2176 encoded atlas and a 2316×1080 local video output. Three parked player shells held zero Media3 allocator bytes at the sampled boundaries. With both overlays off, the active Media3 owner had 63.3–85.1 MiB allocated in the two detailed ownership samples. Platform graphics was around 301 MiB across the four off samples. The off window also recorded 132.7 MiB of ART allocations and three collections between its first and last system samples. These counters describe different scopes and may overlap in memory. The capture supplies neither per-thread CPU nor physical GPU residency. The longest logged HWUI frame was 931 ms and there were 17 main-thread watchdog observations across the capture. One teardown stack is in a synchronous CMAF cache wipe after terminal player release. Other samples include initial archive object construction, map composition and tower text measurement. The stack snapshots identify paths to trace. They do not time the individual functions.

`python3 scripts/a4_resources.py <Benchmark.zip>` now reports the app frame submission rate, platform PSS category ranges and valid ART counter deltas from reconciled raw HUD windows. Older exports can omit these optional observations.

The map is the larger individual overlay CPU cost in this screen. Most app CPU and sampled PSS were already present with both overlays off. The four-feed steady targets are 130% and 475 MiB with both overlays enabled. Measure the active Media3 video allocator, graphics buffers and compressed source packing/copies across matched captures before attributing the excess to one owner. Keep the existing throughput and rendition policy while that attribution is open. The screen provides no long-run retention, energy or thermal trend.

## Milestone decisions

| Milestone | Evidence and remaining gate |
|---|---|
| **A4-01 · Switching** | The late cache handoff and installed motion path have positive device evidence. The 4→8 budget, feedback, rapid edits, prepared cut, matched pacing and physical phone/TV input-to-motion remain open. |
| **A4-02 · Lifecycle** | Eight graphics owners created and released. The 51 codec windows report no backwards timestamps. There were 585 zero-wait dequeue refusals and no configured waits, invalid app buffer returns or dead-handler posts. The 427 slot warnings form four tight bursts, each following a codec output-surface change and immediately involving a `MediaCodec.release` queue. Process-order overlap classifies 196 terminal, 108 during playback and 123 unclassified. These bursts support correlation with concurrent surface/codec retirement. Exact native-slot ownership and route continuity remain open. |
| **A4-03 · Cache, network and timing** | Warm fragment consumption is proved for trace 41. Timing published 22 cars and 22 tower rows at 1.847 s on this launch. Verify expiry, authorization changes, network recovery, cache reuse by rendition and remaining archive timing routes. |
| **A4-04 · AVC** | Single-decoder development remains on hold. |
| **A4-05 · Rust authority** | The switching export contains 2,641 receipts spanning 14 classes. The raw log audit has zero authority findings and 42 matched ordinary accepts. Production cancellation, restoration, paired reserve/claim, origin admission/body progress, try-claim variants and native known-miss metadata evidence remain open. The platform restore is a separate route. |
| **A4-06 · HUD and TV** | The short phone screen and all four raw correspondences qualify internally. Physical rendering, frame attribution, the 108 geometry probes and TV/D-pad parity remain open. |
| **A4-07 · Resources** | The short phone screen establishes the high overlay-off baseline. Controlled one-, four- and eight-feed windows, thread attribution, retirement trends, long-run thermal and energy, and TV evidence remain open. |
| **A4-08 · Release evidence** | The build 80 signed emulator install checks and the identity of this phone export are verified. Physical platform parity, sustained A3.1 qualification and independent device review remain open. |

For the next targeted replay run, check the same 4→8 edit and a picker addition after a prior adaptive edit. Compare staging, cache consumption, visible motion, arm time and any programme audio break. Run the focused sustained resource windows and phone/TV parity checks from the [physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) to close the other gates.
