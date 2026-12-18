# Pitwall Build 1142 — physical Samsung playback investigation and comparison

> Historical baseline: the renewed [Plan V audit](PITWALL_PLAN_V_INSTANT_PLAYBACK_AND_RESOURCE_OPTIMIZATION_2026-12-08.md) supersedes two interpretations below: 454 published EGL timestamp query failures (not 404) and latency quantiles from the first 4,096 eligible successful completed transfers (not the last 4,096). The original baseline is otherwise retained.

**8 December 2026 (IST). Read-only analysis. No application, configuration, branch or workflow changes.**

## Executive verdict

Build 1142 is a meaningful stability and coverage improvement over the previously interrupted 1133/1137/1138 testing. It completed the entire requested directed 1–8 count sweep plus same-count and quality actions, kept one observed video decoder, and delivered approximately 50 codec outputs/second in all three steady windows with zero reported added decoder drops or sampled buffering. The previous five-to-one geometry regression has a strong positive device-level layout signal: the actual new direct surface was created at the correct expanded size before its first buffer-available callback, with the timing tower still enabled.

**It has not achieved instant multiview or consistently seamless transitions.** The best new single restart is 0.817s to internal readiness, with a 0.603s new codec callback. Four- and eight-feed stationary cold composition are still 6.351s and 7.247s. Of 56 count transitions none is under 1s; all 49 transitions ending in multiview exceed 2s. Same-count replacement/restoration takes 4.455–8.618s. The 119 READY actions are internal readiness/geometry/programme-track passes, not 119 physically verified seamless actions. The report's physical verdict and startup percentile qualification explicitly remain unverified.

This is **better, but not the intended finished product**. The biggest remaining latency barriers are preparation/reuse and post-install/handoff time, not evidence of a defective Rust decoder architecture or a need to change HTTP implementation. The map/tower resource problem also remains; Plan U is not part of this APK. No basis to discard single-decoder Architecture G.

## 1. Evidence and comparability

Inputs:
- pitwall-plan-r-540534358.json, schema 5, REAL_PROGRESSIVE_PLAYBACK_SUITE; exact source SHA `428d1b1c9dec0e409ab141a5258205357347372b`.
- Four rotated text logs: 133825-023, 134432-668, 134730-193, 135041-169, all same capture ID/PID 16967 and version 1.0.2284, Samsung SM-S908E / Android 16.
- Logs cover device-local 19:08:24.571–19:32:08.983 IST, including app startup before the measured suite and post-suite ordinary playback/retirement. 95,113 timestamped records, 90,775 unique exact records after removing overlap; multi-line watchdog samples retained. Log event aggregate counts below concern the entire supplied capture unless stated; JSON counters concern its trial, so do not force them to match.
- Prior comparison files: 526543405 (1137, partial, map/tower off); 530534786 (1138 progressive, partial, both overlays); 530425765 (1138 Standard, mixed real-route observation). 1128 prior cold/layout reproduction and 1118 scenario matrices are taken from committed handovers (not reconstructed from unavailable raw captures).

The closest available comparison is **1138 → 1142** on the same physical handset, content ID 1000010464, same J-MOB-03 setting, FEATURED layout, TRACK map + tower, P1080 requested quality/AUTO associated rungs, clear finite replay with direct single SurfaceView/composed TextureView, validated Wi-Fi and the same source-rung combinations in the 1/4/8 steady cells. Display refresh is mixed 60/120 Hz for the direct case and 120 Hz for composed. The replay anchor changed from 3,104,467ms to 3,381,493ms. Device was cooler in the new steady windows (33.5–34.6°C, thermal status 0 vs 37.4–37.6°C, status 2). Actual network throughput, segment sizes and cache history vary. These are comparable observational measurements, not a controlled causal A/B experiment. 1137 had overlays OFF and poorer transfer timings; useful regression context, not an equal-condition CPU comparison. This is a progressive trial, not a new Standard profile comparison, and there is no TCL measurement.

The suite started at elapsed 540534358ms (about 19:09:15 IST), completed and saved at 19:22:53.205 IST, about 13m38s. Original selection and visual mode restored. Exactly 122 entries = 119 READY actions + three status records (prefix interruption not exercised, successful local segment reopen, sweep summary). No action after-state recorded a playback/composition error. All 119 completed actions passed internal readiness, geometry and programme selection; before/after maximum observed active video decoders is 1. None carries physical visual PASS. Sampled decoder count does not prove continuous count between samples.

## 2. Cold playback/startup comparison

All numbers in seconds, lower is better. These are suite action readiness, not photon-to-screen measurements. The cold single operation restarts an already authorized current owner and waits for a new frame serial and matching replay clock, not full application launch/login/offer retrieval. Cold composition deliberately pauses the anchor, installs the stationary composition and resumes; it is not a fully prepared warm switch. Script time includes dispatch/polling.

| Feed count | 1128 | 1133 | 1137 | 1138 | **1142** | Change vs 1138 | Change vs 1128 |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 2.151 | 1.396 | 1.484 | 1.270 | **0.817** | −35.7% | −62.0% |
| 4 | 7.342 | 8.413 | 25.101 | 6.684 | **6.351** | −5.0% | −13.5% |
| 8 | 10.044 | 11.206 | 22.918 | 8.780 | **7.247** | −17.5% | −27.8% |

1142 new codec callback latencies: 0.603/5.329/7.130s. The single restarted case is at the low edge of Plan S's aspirational 0.8–2s cold good-network readiness target. This is encouraging, but one cached-context restart is not a cold app launch distribution. Four/eight-feed cold readiness exceeds even the upper 2s target by 3.18×/3.62×. Cold anchors before composing 4/8 were 0.558/0.320s; don't combine these with cold composition or count them as separate multiview successes.

## 3. Feed switching and all directed transitions

### Selected prior/current comparisons

| Action | 1137 (no HUD) | 1138 (both HUD) | **1142 (both HUD)** | Comparison with 1138 |
|---|---:|---:|---:|---|
| 1→2 | 6.386 | 4.504 | **4.164** | 7.5% faster |
| 1→4 | 14.726 | 6.092 | **6.202** | 1.8% slower |
| 1→5 | 18.506 | 7.517 | **5.983** | 20.4% faster |
| 4→1 | 3.862 | 1.298 | **1.765** | 36.0% slower |
| 5→1 | 2.961 | 1.430 | **1.446** | 1.1% slower |
| 8→4 directed | — | 6.538 | **4.707** | 28.0% faster |
| Earlier REMOVE_TO_FOUR (8→4, separate context) | 9.247 | 3.243 | **3.229** | 0.4% faster |
| Earlier REMOVE_TO_ONE | 2.813 | 1.442 | **1.243** | 13.8% faster |
| 4→8 directed | — | — | **7.821** | not previously exercised |
| 4→4 replacement | — | — | **5.727** | first complete new suite evidence |
| 4→4 restore | — | — | **6.549** | first complete new suite evidence |

1128 recorded 8→4 6.407s, 4→1 2.034s; new directed observations are 26.5% and 13.2% faster respectively. 1118 independently recorded 1→4 5.079s and 4→8 13.909s with both overlays, four-feed silent replacement 6.013s and restore 4.705s across a different scenario; 1142 is not uniformly faster (1→4 and four-feed restore are slower than those observations). Distinguish directed sweep from preliminary actions because position, cache and previous owner differ.

### Full current count matrix (seconds)

| From ↓ / To → | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **1** | — | 4.164 | 5.086 | 6.202 | 5.983 | 7.519 | 8.004 | 6.111 |
| **2** | 1.190 | — | 4.645 | 8.698 | 8.329 | 7.455 | 7.050 | 8.078 |
| **3** | 1.366 | 4.491 | — | 5.064 | 5.775 | 7.306 | 6.178 | 5.738 |
| **4** | 1.765 | 4.650 | 6.738 | — | 4.419 | 8.395 | 8.277 | 7.821 |
| **5** | 1.446 | 4.814 | 6.769 | 7.179 | — | 5.502 | 6.505 | 7.373 |
| **6** | 1.258 | 5.891 | 5.952 | 4.300 | 5.839 | — | 6.147 | 7.924 |
| **7** | 1.169 | 3.628 | 4.251 | 5.587 | 6.542 | 5.765 | — | 6.265 |
| **8** | 1.731 | 5.223 | 5.016 | 4.707 | 5.273 | 5.310 | 6.635 | — |

All 56 requested count directions are present and internally PASS, compared to 18/56 in 1137 and 38/56 in 1138. Those prior tests stopped when the user or route changed; missing actions are not automatically failed actions. For the **same 38 directions** recorded in 1138 and 1142, the median drops from 6.222s to 5.481s (−11.9%); 23 improved, 15 worsened, median paired delta −0.345s. Observed worst of those directions drops from 12.617s to 8.698s. For the 18 directions recorded in 1137, median 8.881→4.648s; all 18 faster, but network plus HUD context differed.

| 1142 action group | Count | Min s | Median s | Descriptive nearest-rank p95 s | Worst s | ≤1s | ≤2s |
|---|---:|---:|---:|---:|---:|---:|---:|
| Directed count changes | 56 | 1.169 | 5.807 | 8.329 | 8.698 | 0 | 7 |
| One → multiple | 7 | 4.164 | 6.111 | 8.004 | 8.004 | 0 | 0 |
| Multiple → one | 7 | 1.169 | 1.366 | 1.765 | 1.765 | 0 | 7 |
| Multiple → different multiple | 42 | 3.628 | 5.922 | 8.329 | 8.698 | 0 | 0 |
| Same count replacement / restore | 14 | 4.455 | 6.514 | 8.618 | 8.618 | 0 | 0 |
| Quality change / restore (incl. 1) | 16 | 0.885 | 6.025 | 10.337 | 10.337 | 1 | 1 |

The p95 column describes these heterogeneous one-off observations, not a statistically qualified p95 for a specific transition. The export explicitly sets startupPercentileQualified=false. No multiview-ending action meets the 0.2–0.8s prepared target; none of these was independently qualified as warm/prepared either. User-visible startup delays are still several seconds.

### Same-count and quality action details (seconds)

| Feeds | Same-count base | Replace | Restore | Quality base | Quality change | Quality restore |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | — | — | — | — | 6.087 | 0.885 |
| 2 | 6.167 | 4.455 | 4.995 | 4.965 | 5.029 | 4.852 |
| 3 | 3.426 | 7.178 | 7.071 | 3.709 | 6.108 | 3.797 |
| 4 | 7.845 | 5.727 | 6.549 | 5.793 | 10.337 | 3.925 |
| 5 | 5.872 | 6.067 | 6.905 | 7.442 | 5.048 | 6.130 |
| 6 | 5.799 | 6.387 | 6.842 | 7.791 | 6.119 | 5.707 |
| 7 | 6.303 | 6.478 | 6.336 | 8.284 | 6.529 | 8.211 |
| 8 | 6.558 | 7.260 | 8.618 | 9.737 | 8.338 | 5.962 |

30/30 equal-count required evidence passes = 14 replacement/restore + 16 quality change/restore; base setup actions excluded from this denominator. Quality change even for one feed took 6.087s (new 720p codec callback 6.010s), restore 0.885s. Four-feed quality change 10.337s is the worst action; this needs separate analysis, not a claim that single direct start is universally instant. Quality-change paths require the new actual rendition; do not optimize by leaving old quality or camera displayed as success.

### Playback continuity: what can and cannot be inferred

At 1×, the difference between action duration and before→after media-clock advance is an approximate non-advancing clock interval, affected by clock handoff/position quantization. It is NOT a longest freeze, per-pixel gap, or proof of real moving picture. New results: median apparent deficit 0.836s (one→many), 1.710s (many→many), 1.316s (same-count replace/restore). 1→4 takes 6.202s but clock advances 4.778s; 8→4 directed duration 4.707s, advance 2.539s; 4→4 replace 5.727s, advance 3.541s. Thus old media clock often progresses during preflight, promising but incomplete evidence of T-03. All seven returns to one keep the same before/after media position while taking 1.169–1.765s; a stalled clock/handoff is not eliminated. Need physical camera continuity and audio/CC to confirm.

## 4. Original layout and black/blank camera regression

- New JSON: 56/56 internal directed geometry and evidence, 30/30 equal-count geometry, and all 119 action programme-track verdicts PASS. Geometry reason for composed is ATLAS_MAPPING_AND_SUBMISSION_ONLY; for single DIRECT_WINDOW_GEOMETRY_ONLY. Programme scope SELECTED_TRACKS_NOT_AUDIBLE_OR_VISIBLE.
- At 19:15:45.462 selection id=36 removed four driver feeds (5→1), map TRACK and tower true both before and after. SINGLE_FEED_FIT at 19:15:45.486 changes old width 1247.8672 to 1733.1489 on the 2316×1080 canvas. Tower starts x=1733.1489 and occupies width 582.851. Direct SurfaceView is created at **1733×975**, x=0,y=53, 19:15:45.652; first buffer available at 19:15:46.839, new codec first-frame at 19:15:46.844. This is the correct 16:9 fit from the start, rather than old undersized surface created then resized as in 1138. Readiness at 540926129ms, total 1.446s, callback 1.381s. The next 1→6 selection begins at 19:15:46.909; it later changes surface bounds as part of the next action, not evidence that 5→1 itself required a tower toggle.
- This is compelling evidence that the **layout ordering defect is corrected in this scenario**; visual comparison of the actual video edges and the individual one-by-one removal reproduction are still needed to declare T-01 physically closed. No screenshot/video was included with this new run. We cannot verify that every physical camera was not black, incorrect or duplicated. All 119 internal results and steady decoder outputs are encouraging, not physical pixel proof.

## 5. Seek, recovery and spinner/latency

| Seek action | 1137 ms | 1138 ms | 1142 readiness ms | 1142 codec callback ms |
|---|---:|---:|---:|---:|
| 1 forward | 374 | 474 | 745 | 718 |
| 1 backward | 839 | 873 | 343 | 217 |
| 4 forward | 5641 | 1955 | 2098 | 1968 |
| 4 backward | 3998 | 1657 | 1570 | 95 |
| 8 forward | 5675 | 1697 | 2226 | 2071 |
| 8 backward | 1579 | 1873 | 1172 | 141 |

Backward four/eight callback fast (95/141ms) but complete clock+readiness 1.570/1.172s. A fast decoder callback alone does not establish correct seek or visible motion. Forward four/eight regress slightly relative to 1138, and exceed 0.3–1s unbuffered good-network target. One forward is slower, one backward improves. Buffered seek 100–250ms target not established. No new matched buffered resume distribution; do not claim resume or layout/overlay 16–50ms goal.

Controlled early parent interruption remained NOT_EXERCISED_NO_ELIGIBLE_PREFIX. Its fault claimed=false, thrown=false, earlyRead=false, retryVerified=false. The ordinary local segment-open fault was exercised: SocketTimeoutException logged 19:13:01.106, controlled seek READY 3.157s, new callback 3.028s, seek dispatch→observation 3.071s; record SAME_SEGMENT_RANGE_READ_AFTER_REOPEN with playbackReady=true, clockMatchesTarget=true; scope LOCAL_MEDIA3_SEGMENT_OPEN_NOT_NETWORK_HANDOFF. This is a successful local recovery test, not a Wi-Fi→cellular or real upstream-loss validation. Earlier controlled interruption seek at 1.799s did not exercise a prefix fault. Network route stable, actualRadioSwitch USER_REQUIRED_FOR_SECOND_NETWORK, recoveryQualification NOT_EXERCISED (prefix path). No evidence about real poor-network recovery yet.

## 6. The remaining presentation measurement blocker

All action fields physicalVisualVerdict=UNVERIFIED, intentToObservedEglPresentationMs=null. Top-level internalEvidenceVerdict=UNVERIFIED, physicalAcceptance=UNVERIFIED, physicalPresentation=NOT_MEASURED.

The detailed scene presentation logger recorded 95 clear TextureView owners; summing maximum per-owner cumulative counters across the supplied logs gives **404 requested EGL timestamps, zero completed, 404 query failures**. In 1138 it was 174/0/174. The 1142 selection trace captured 92 IDs/results: 91 scripted selection starts, one picker apply; outcomes 86 superseded (normal given sequential scripted actions and 60s evidence window), four DIRECT_PLAYING_PIXEL_TIMING_UNVERIFIED, two NO_QUALIFIED_FRAME_WITHIN_WINDOW, **zero qualified EGL frames**. None supplies outgoing last moving frame or first requested moving picture latency. The two 60s no-qualified-frame outcomes are observer timeouts, not 60s actual video hangs; corresponding stationary cells were delivering 50 codec and ~50 composed submissions/s. Source AppState selection trace waits for actual frame timestamp/identity evidence; the timeout classification doesn't mean the player failed. The observed next UI callback median 26.5ms, descriptive p95 204.5ms, worst 302.8ms, not input-to-visible-pixel delay.

The exact reason for the Samsung EGL query failures is not established from the capture (device extension behavior, query errors and per-owner conditions need specific instrumentation). Do not manufacture acceptance from codec/GL callback, scheduled release or UI animation. Physical same-device/marked clear fixture and high-frame-rate camera or independently correlated FrameTimeline/appropriate display evidence is required. This is T-02's highest-priority evidence gap. The existing accepted architecture can render normally even if optional observer fails. Report unsupported/failed measurement clearly; do not change app configuration just to create a pass.

## 7. 60-second steady playback comparison

All 3 windows report OBSERVED with matching feed identities and initial actual renditions (1:1920×1080, 4:two 1080p + two 540p; 8:two 1080p + five 540p + one 360p). Output sizes 1920×1080, 2880×2176, 3840×2176. Requested P1080 does not mean each small tile is 1080p; actual source rungs match 1138. No evidence that a quality reduction explains the recorded change.

| Feeds | Duration s | Advanced s | Codec buffers | Codec outputs/s | Unique composed submissions | Submissions/s | New reported video drops | Buffered samples |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 60.222 | 60.228 | 3012 | 50.01 | N/A | N/A | 0 | 0/234 |
| 4 | 60.111 | 60.136 | 3007 | 50.02 | 3005 | 49.99 | 0 | 0/235 |
| 8 | 60.117 | 60.131 | 3006 | 50.00 | 2999 | 49.89 | 0 | 0/233 |

1138 corresponding 3001/3012/3009 codec outputs, 3011/3005 composed submissions for 4/8, zero reported added drops/observed buffering. 1137 eight-feed lost ~1.55s clock advance and sampled buffering 5 times, 2926 outputs/2922 submissions. 1142 is stable like 1138, 8-feed no 1137-type steady deficit. All measured window samples show one decoder, first-frame log names c2.qti.hevc.decoder (hardware vendor route); softwareDrm=true is app setting, not proof of software video decoding. Decoder counter/submission cadence ≠ per-display physical frame rate; 250ms samples can miss brief stalls.

### Whole-process CPU, memory and allocation

100% CPU = one fully utilized core, not 100% of all SoC cores. Report's CPU numerator is sampled before/after observation, denominator sealed separately; Plan U U-00 already identified this boundary mismatch. Endpoint-aligned process CPU/elapsed sample comparison is nearly the same here. No indication of a large calculation artifact, but the measurement includes diagnostics and app worker overhead.

| Feeds | 1118 both HUD CPU | 1138 report CPU | 1142 report CPU | 1142 endpoint CPU | Change pts vs 1138 | Goal <110: further points to remove (report) |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | 144.1% | 139.88% | **146.10%** | 145.72% | +6.22 | >36.10 |
| 4 | 163.7% | 163.68% | **160.74%** | 160.31% | −2.94 | >50.74 |
| 8 | 184.4% | 169.12% | **162.96%** | 162.55% | −6.16 | >52.96 |

The under-100 goal still requires >46.10/60.74/62.96 points respectively. Four and eight improve slightly against 1138, one worsens. 1118→1142 eight is −21.44 points, encouraging historical trend only. The new run **does not** contain overlay-disabled control; old 1137's no-overlay CPU 69.07/107.83/126.08 is a different build/network/thermal workload. Do not subtract it from new CPU and call that measured map overhead. Plan U is an audit only and has not been coded into 1142.

| Feeds | 1138 mean/peak PSS MiB | 1142 mean/peak PSS MiB | 1138 graphics mean/peak MiB | 1142 graphics mean/peak MiB | 1138 allocated MB / GC count | 1142 allocated MB / GC count |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | 356.4 / 377.7 | 348.7 / 411.2 | 91.6 / 98.9 | 86.0 / 92.2 | 279.7 / 6 | 310.6 / 9 |
| 4 | 779.2 / 836.4 | 778.7 / 826.7 | 318.7 / 333.8 | 316.9 / 330.1 | 627.6 / 18 | 524.3 / 15 |
| 8 | 847.2 / 900.2 | 871.7 / 933.2 | 378.5 / 397.8 | 378.7 / 394.4 | 826.3 / 23 | 928.7 / 29 |

PSS/arithmetic mean across 13 sampled observations (per cell), not continuous peak. Memory MiB, cumulative allocation decimal MB (not resident memory). 4-feed allocation falls 16.5%, GC count 18→15, cumulative GC time 1044→725ms. Eight allocation rises 12.4%, GC count 23→29, GC time 1424→1478ms; one allocation and GC also increase. No blocking GC counted in these 60s ART samples; GC time is cumulative, not pause distribution. Whole capture PSS max 937.4MiB, ends 227.7MiB with reported native fragment capacity, native engine, media3 allocator owners/in-use, scene graphics owners/EGL contexts/textures and platform graphics all zero. At start ~141.7MiB. This argues against persistent retained video owners in this specific exit, but does not establish a leak-free app or steady heap cap. Whole capture 816 ART GCs, ~30.93GB cumulative allocation, ~64.6s GC time; long high-churn exercise, not memory still allocated. 1128 historical peak 413/808/943MiB: 1142 similar total peaks, not a uniform memory reduction. No matched TV resource measurement.

Steady windows began cooler; thermal status remains 0 in cells, later rises to light 1 (19:12:45), moderate 2 (19:14:55) and severe 3 (19:21:15) during exhaustive switch/quality suite; recovered after completion. Thermal policy log says adaptationEnabled=false; single decoder atlas quality unchanged. This is a thermal risk, not proof of specific causation for each delay. Energy counter unavailable; app power/GPU utilization not established. PSS graphics and app-window GPU duration not total GPU utilization.

### Overlay performance (elapsed operations, not CPU)

| Metric | 1138 1 / 4 / 8 | 1142 1 / 4 / 8 |
|---|---|---|
| Fresh map swaps/update Hz | 53.55 / 56.85 / 51.13 | 52.32 / 56.76 / 50.00 |
| Longest fresh map swap gap ms | 91 / 57 / 61 | 86 / 53 / 63 |
| Map shared clock mean ms | 0.637 / 0.498 / 0.475 | 0.748 / 0.539 / 0.514 |
| Position sample/submit mean ms | 0.781 / 0.685 / 0.639 | 0.986 / 0.641 / 0.595 |
| Render submit mean ms | 2.124 / 1.593 / 1.482 | 1.974 / 1.406 / 1.362 |
| Swap mean ms | 1.214 / 0.908 / 0.852 | 1.177 / 0.832 / 0.822 |
| Render+swap mean ms | 3.438 / 2.579 / 2.401 | 3.258 / 2.313 / 2.249 |
| Tower sample mean ms | 2.165 / 1.718 / 1.546 | 2.737 / 1.784 / 1.485 |
| Tower sample rate Hz | 1.97 / 1.99 / 1.98 | 1.98 / 1.98 / 1.98 |
| Mean app-window frame ms | 12.39 / 8.91 / 10.84 | 12.87 / 8.54 / 10.84 |
| App-window duration p95 upper histogram ms | 45 / 13 / 30 | 45 / 13 / 30 |
| Slow app-window reports / total | 286/2717 / 1196/4871 / 1403/4484 | 206/2572 / 1084/4884 / 1271/4429 |

The latest map rate is still about 50–57 fresh samples/second, close to the earlier rate. Four is slightly improved in stage durations; one sample/tower/clock worsens. Map and tower timing intervals are not all CPU and overlap (render+swap includes sub-stages), never add to a CPU percentage. Tower row drawing and 2Hz business sample are different from screen refresh. No ≥700ms app-window reports inside the 3 steady cells, but separate initial transition stall below. Mean app-window duration/p95 similar, not Netflix-class proof. No direct proof of S-33/SF-24 incremental map reduction or 110/100% CPU. See Plan U for concrete fixes for compact timing validity, bound histories, reuse sprites, clock, diagnostic work, worker completion, video and renderer.

## 8. Pipeline and where the seconds go

Across entire deduplicated captures, ARCHIVE_VOD_SEGMENT reports provide actual Rust worker group timings. These include foreground and prefetch work, varied counts, partial/full/reference comparisons, and different lap segments. They are not all cold startup groups and not all elapsed CPU. Each successfully reported processing group has actualStitcher=RUST, 1142 436/436, 404 native-fragment storage and 32 heap-storage. Heap storage is not a JVM stitching fallback. 1142 trial nativeFallbacks=0. The raw ARCHIVE_VOD_NATIVE_FALLBACK reason COMPOSITION_NOT_READY means temporarily single direct programme while scene isn't ready (11 events), not Rust-to-JVM composition failure.

| Group stage (ms) | 1137 (101) median/p95/max | 1138 (220) median/p95/max | 1142 (436) median/p95/max |
|---|---:|---:|---:|
| Fetch | 2237 / 5200 / 8981 | 903 / 1971 / 2798 | 1068 / 2090 / 2737 |
| Compose (elapsed) | 89 / 2715 / 3816 | 88 / 2636 / 3989 | 97 / 2185 / 3289 |
| Verify (elapsed) | 0 / 6 / 24 | 0 / 4 / 21 | 0 / 4 / 20 |
| Total | 2743 / 6019 / 11842 | 1196.5 / 3884 / 5566 | 1332.5 / 3420 / 4412 |
| Producer CPU field | 45 / 2522 / 3669 | 44 / 2529 / 3677 | 47 / 2127 / 3200 |

Median total group slightly worse, tail better; 0 rounded verification time does not imply skipped proof. Group input median ~11.34MB vs 10.05MB; varied count/context. No negative logged producer slack at 1× in new 436 groups, versus six in 1137; calculated 1.5× slack negative in 11/436, not a measured 1.5× trial. Maintaining 1× steady is much easier than instant arbitrary change. Fetch is typically the majority of group elapsed time; long composition tail also material. Do not sum independent percentiles, infer exact CPU from fetch duration, or infer from this that all waits are network.

### Startup preparation and handoff stages (logs)

| Stage, ms | 1138 median | 1142 median (samples) | Interpretation |
|---|---:|---:|---|
| Four-feed preflight preparation total | 4443 | 3848 (15) | Improved ~13%; still high |
| Four-feed media probe | 3338 | 2177 (15) | Improved ~35%; dominant stage remains |
| Eight-feed preflight total | 6116.5 | 4563.5 (14) | Improved ~25% |
| Eight-feed probe | 4004 | 2450 (14) | Improved ~39% |
| Final frozen prepare | 1 (max 4) | 1 (max 7, 95) | Exact prepared handoff material normally verified before frozen section |
| Extra moving handoff prep | 1488 (15 misses) | 1605 (39 misses) | Every logged extra handoff segment cached=false; max 2516ms |
| Host media-source install → first fragment read | 691 (39) | 853 (95) | Remaining post-install gap |
| First fragment read → decoder init, when recreated | 56 (29) | 50 (50) | Codec initialization itself small |
| Decoder init → first callback, recreated subset | 346 (29) | 385 (50) | Variable |
| Host install → first codec frame | 1023.5 (38) | 1266 (95) | Worse median, p95 2460ms and max 4850ms |

Methods: per atlas session first reported elapsed value for each distinct startup stage; only pairs with both stages present. 95 prepares/95 first GL outputs; 50 source decoder release/initialization events, 45 exact-init same-host retention candidates (actualReuse=UNVERIFIED in log). Candidate is not evidence that physical output stays continuous; clear TextureView owner routinely re-created. Four-feed cold startup preflight example 19:10:18.148 tap→offers ready 0ms for three additions, preparation offers stage 493ms/video init 714ms/probe 2889ms, total 4128ms (overlapping stage accounting); UI activated at 19:10:22.409, host install at +4250ms internal preflight elapsed, first GL output 19:10:23.495. Eight-feed cold total preflight 5730ms (probe 4032ms), frozen prep 0ms, host install +5853ms, first GL output 19:11:36.948. Cold action readiness 6.351/7.247s includes pause/resume/observation. These data show why a spinner is visible: much work before commit, then an additional measured Media3/first-picture interval even after bytes are prepared. Old pipeline's "network after freeze" regression is largely mitigated at exact frozen prepare boundary; this does not mean total visible gap is 1ms.

A staged single decoder can preserve old picture and prepare missing data, but a fast presentation requires both ready new media AND a fast generation/decoder/surface handoff. Specific Plan U opportunities: cache invariant native geometry/header layouts, remove 2ms native polling via tested owner-safe event completion, optimize repeated input preparation/playlist alignment/diagnostic creation, and trace the actual render-target lifecycle; do not remove validation, loosen owner fences, or assume switching HTTP clients fixes this.

## 9. Source reuse, partial playback and transport

### Warm path is still not demonstrated
Final lifetime counters: 1629 playlist misses, 477 init misses, 2573 fragment misses, **zero** playlist/init/fragment hits, sourceCacheHits=0, warmed playlist/init stored=0 and used=0, discarded=0. These are the missing cross-session reusable input path, NOT "the app never caches anything." Current installed archive cache does show within-session composed hits: at four end 6 foreground and 1 warmup hit, eight end 9 foreground and 6 warmup hits. Exact proof lifetime hits/misses zero in these snapshots. At four end 21 handoff-empty/21 ahead-no-exact-target; eight end 21 handoff-empty/22 ahead-no-exact-target. These are counters for specific owner cache routes; exact retained lease logged at frozen boundary is a separate mechanism. 39 extra uncached moving prep records.

Critically, `AppState.kt:3881–3888` expressly declines metadata picker warmup during **SCRIPTED_COLD_BASELINE**. This run was almost entirely scripted, so zero warmed entries do not establish that manual preloader fails after enabling it. Despite logging support, no PICKER_WARM schedule/result line was found; lone manual picker action was a removal. Need one deliberate manual add/replace with adequate dwell, record schedule→eligible store/decline→exact consumption, then repeat same request cold vs prepared under the same position/quality/session. Existing cache respects HTTP freshness/no-store/no-cache etc. This capture does not prove the precise header reason for every miss; no basis to extend origin cache policy. User's experience will not be instant until eligible prepared bytes are consumed or a smaller valid independently playable unit exists.

### Progressive overlap ≠ early real playback

| Trial counter | 1138 | 1142 |
|---|---:|---:|
| Native independent progressive proofs | 182 | 428 |
| Native prefix compared proofs | 31 | 62 |
| Pictures processed during network transfer | 8,858 | 17,722 |
| Aggregate overlap | 7.014s | 14.877s |
| Standalone first unit attempts / proofs | 3 / 0 | 3 / 0 |
| Early local Media3 reads | 0 | 0 |
| Render callbacks before parent validation | 0 | 0 |
| Qualified EGL observations before parent | 0 | 0 |
| Native fallbacks | 0 | 0 |

Longer run with more groups explains aggregate increase; overlap per group across fetchGroups 189→435 is not better (roughly 37→34ms/group, context mixed). 1142 memory-admission declines 76 (1138 17), native timing 39 (18), no eligible local reader 32 (22), plus 3 standalone proof declines, one noncontiguous prefix and one input extent limit. Counts may overlap pipeline stages. Neither source report is qualified for early delivery. 95 sampled actual per-session HLS part timeline inventories, each 1302 units, advertised parts=0; 477 per-feed capability log entries, no parts indicated, roughly six-second full segments (group duration logged 5.76s). 97 RAP candidate logs reported two aligned internal IDRs; earliest arrival extent estimate about 16–17% in examples. These are structural candidates, not proven independently decodable deliverable units, early local reads or first presentation. Maintain mandatory authorized full proof/fallback; do not invent partial media or relax validation.

### Actual protocol/network evidence

| Metric (whole trial) | 1137 | 1138 | 1142 |
|---|---:|---:|---:|
| Opened / closed | 1656/1656 | 3019/3015 | 7229/7226 |
| Complete / partial / failed | 1482/3/171 | 2776/9/230 | 6612/19/595 |
| Bytes transferred | 1.555GB | 2.749GB | 6.034GB |
| First byte p50 ms | 894 | 327 | 349 |
| Transfer p50/p95/p99 ms | 1125/3432/4960 | 394/1242/1597 | 438/1324/1678 |
| Actual h2 / unknown | 1508/148 | 2818/197 | 6712/514 |
| OkHttp acquired without connect | 1632 | 2993 | 7189 |
| New observed TLS handshakes | 1 | 3 | 0 |

Full run 8.23% classified failed among closed calls vs 7.63% in 1138, but 127 CANCELLED_CALL + 468 INTERRUPTED_IO, no terminal startup failure; many superseded/preemption/seek flows. Do not label all 595 as real network outages or dismiss all as harmless. No steady-cell failed/partial requests in 1142, and raw Media3 five load errors (four interrupted I/O near seek, one deliberate segment-open timeout). No observed logged fatal exception/player-error. Connection-event scope OkHttp only; 7189 acquires without connect (~99.5% of closed count) shows very good reuse on observed route, callbacks may share existing session even before report starts. 514 unknown outcomes cannot be assigned h2. Transfer percentiles are cumulative bounded last 4096 samples (p99Qualified=true transfer sample), not qualified startup distribution. 6GB is a larger 13.6-minute exhaustive workload, not direct evidence of bandwidth regression. Steady bytes 79.49/126.24/193.65MB vs 1138 74.78/147.25/204.57MB, content segment bitrate/producer lead different.

For additional context, 1138 Standard real-route observation 530425765 was a separate ~60s mixed-session run (231 samples, matchedReplay=false; mostly five feeds with both overlays, also direct single, four feeds and changes in overlay state). It recorded 218 closed calls, 209 complete, 9 failed, 176.47MB, 209 h2/9 unknown, first-byte p50 234ms, transfer p50/p95/p99 337/651/1272ms, 216 acquisitions without connect and no source-cache hits. It cannot establish Standard versus Progressive superiority in the latest 56-direction workload.

Network latency much better than 1137 but slightly slower than 1138. No measured HTTP/1.1, H3, Rust HTTP1/2/3 compared in this trial. PROGRESSIVE_NATIVE means progressive stitching, not Rust HTTP transport. Keep pooled Standard OkHttp negotiated HTTP/2 with HTTP/1.1 compatibility and Rust stitcher; no basis to force H3. New measurements reinforce that reducing unnecessary useful-but-repeat bytes, missing prepared camera media, exact alignment and Media3 handoff matter more than TLS overhead. Public F1 TV aligned tile/alternative prep and upstream YouTube mosaic/Netflix CDN have different backend advantages; subsecond client change needs actual eligible prepared data, not copied proprietary implementation.

## 10. Main-thread responsiveness and graphics warnings

Prior 1138 observed 2.045s and 1.953s main acknowledgement stalls. 1142 full capture one watchdog incident before the scripted steady cells at 19:08:44.552: observed 748ms, recovered 994ms. Crucially scheduler sample now reports **974ms main thread CPU and 8ms runnable queue delay** across ~999ms observed. Thus this incident was overwhelmingly active main-thread computation, not simply waiting on network, lock or scheduler. Stack sample at Compose AnimatedVisibility / TileHeader (Viewer.kt:2108) → ViewerLayers (744/662) → ViewerScreen (468). The app-window report at 19:08:44.726 total 1421ms, animation phase ~1013ms, draw ~209ms; second long window frame 743ms at 19:08:50.457. The sampled stack identifies where to investigate, not proof one header function consumed entire 974ms. Existing intentional animated header/capture parity should not be removed blindly. Trace main-thread recomposition/layout/animation/diagnostics and startup resource inventory using matched conditions. T-05 threshold of no ≥700ms attributable freeze remains unmet, although duration and incident count are lower than previous observed capture.

BufferQueueProducer exact timestamped log warnings: 733 waitForFreeSlotThenRelock timeout records and 12,217 detachBuffer/detach-slot records vs 473 and 5,525 in the shorter 1138 capture. These are not counts of visibly frozen frames, duplicate camera or player failure. The captured steady codec outputs and zero drops argue against continuously bad decode pacing; transitions and graphics queues still require actual presentation trace. Frequency across entire unequal-duration captures should not be naively compared. This is why the physical presentation evidence gap matters. No unhandled fatal exception or player-error event found in supplied logcat; this is not an OS-wide crash/ANR or protected/Cast validation.

## 11. Plan S/SF/T/U disposition and recommendations (no changes)

| Acceptance | Current evidence | Verdict |
|---|---|---|
| T-01 / SF-01 five-to-one fit | exact expanded surface before first buffer, tower continuously true, internal geometry passes | Device geometry strong positive; physical visible-edge screenshot and individual removal still pending |
| T-02 / S-20/26/29 presentation | 119 readiness passes, every physical verdict unverified, 404/404 EGL query failures | Open |
| T-03 / S-11/16/25 incumbent continuity | advances old clock in multi-count/swap; frozen prepare 1ms; 1.17–1.77s stationary single return, no visible gap proof | Partial |
| T-04 / S-04/05/07/12/27/34/37 | no stored/used warmed entries or early read, scripted cold warmup intentionally disabled, full parts not advertised | Open; actual manual eligible warmup experiment needed |
| T-05 / SF-12/16/24/27, S-32/33/35 | improved some CPU/alloc and fewer/shorter observed stalls, 994ms active main stall, high CPU | Not passed |
| T-06 / S-18/24/SF recovery | all swaps internally ready, explicit local segment reopen proven | Partial; prefix fault/network handoff not exercised |
| T-07 / S-38 / SF-15/29 | full clear replay internal coverage, no physical camera, low-RAM TV/live/protected/cast/endurance acceptance | Open |
| Plan U | no optimization coding included in 1142 | 0 implementation/qualification; audit completed only |

### Recommended next investigation/implementation sequence, subject to approval
1. **Protect the improvement:** retain 1142 as current control. Confirm the five-to-one picture from the same actual layout with map and tower held on, capture batch and individual removal. Verify camera identity/labels, programme and audio/captions for 1→4, 4→4, 8→4, 5→1. Trace actual outgoing and correct new moving picture (independent physical evidence); record why presentation queries fail without falsely marking them as visible frame. Test ordinary UI outside recording as well.
2. **Focus on real warm transition rather than rerunning more scripted cold sweeps.** Use eligible picker/add/remove with deliberate dwell and matched position/rung, inspect warm schedule/decline/store/consume counters. Preserve authorization/freshness/pressure. Identify unchanged inputs refetched every transition, and bound reuse to exact validated current-owner identity. No promise of warm improvement until hit plus lower time are shown.
3. **Remove post-install delay and preserve continuity.** Investigate 0.853s median host-to-first-byte consumption (not remote read timing alone) + later codec/release/UI interval and 95 scene output-owner registrations; preserve incumbent during safe prep and exact handoff. The 1–1.8s many→one clock hold needs specific investigation; prioritize direct survivor path, do not count a hidden spinner as success. Measure actual visible freeze, not just total selection time. Never change quality/decoder policy without proof.
4. **Plan U still necessary:** begin baseline attribution and confirmed lightweight HUD/clock/JNI/placement/diag improvements, then static native preparation and worker completion. Separate actual video-only and incremental HUD cost. Same actual quality/renderer, repeated counterbalanced both/off/map/tower at 1/4/8 on Samsung and TCL, physical repeated 10-min endurance. Map cadence must not fall and no movement or quality sacrificed.
5. **No transport switch as a workaround.** Only after matched real cold/warm profile comparisons, actual protocol and useful-byte accounting, including Wi-Fi/mobile, consider changing default. Preserve independent fragment proof, exact metadata and safe fallback. Current progressive trial is informative but still fails the promised early playback qualification.
6. **Qualification:** shorter targeted 3–5 exploratory repeats per critical case, larger prespecified sample for reliable tail; explicit real physical marker/camera acceptance; normal/diagnostic A/A, control for temperature/network/scene, real high-Loss/network handoff, authorized live/protected, TV and both casts separately. Do not trigger another APK or edit code without user's approval.

Bottom line: Stability and coverage are substantially better, and the single-feed restart is approaching a good modern-player cold restart in this one observed case. 4–8-feed cold and same-count replacement, quality transition, direct return and seek are not instant. We are not yet at Netflix/YouTube/F1 TV-class multiview experience, regardless of full internal PASS. The right next move is targeted reuse/transition and presentation qualification alongside Plan U resource savings, not another broad unmeasured architecture rewrite.

## Sources / reproducibility

- Plan S baseline/CPU and target definitions (prior repository blob/428d1b1c/docs/PITWALL_PLAN_S_NEAR_INSTANT_PLAYBACK_2026-12-07.md), Plan S consolidated acceptance (prior repository blob/428d1b1c/docs/PITWALL_PLAN_S_BUILD_1118_CONSOLIDATED_REVIEW_AND_IMPLEMENTATION_2026-12-07.md), original S/SF handover (prior repository blob/465d31995ca63529d64693c004a00cccdf11c8dd/docs/handovers/PITWALL_PLAN_S_SF_CONTINUATION_HANDOVER_2026-12-08.md), Plan T (prior repository blob/428d1b1c/docs/PITWALL_PLAN_T_INSTANT_MULTIVIEW_2026-12-08.md), Plan U (documentation only after 1142) (prior repository blob/e5ae20ee0e89a172d3227f157f4f969f38c50116/docs/PITWALL_PLAN_U_FULL_SOURCE_AUDIT_AND_RESOURCE_OPTIMIZATION_2026-12-08.md).
- Source for readiness/geometry and CPU boundary: PlanRProductionBenchmark.kt:679–733,1076–1140,1170–1177,1297–1318 at audited SHA; warmup guard AppState.kt:3881–3888; presentation timeout AppState.kt:4020; source freshness FiniteArchiveMetadataReuse.kt:233–241; owner scene timestamp logger SingleDecoderSceneView.kt:1128.
- Complete prior/current per-action table follows, including all 122 entries. A dash means not recorded in that report/action (not failure). Readiness times in milliseconds.
| Action | 1137 ms | 1138 ms | 1142 ms | 1142 new codec ms | 1142 recorded result |
|---|---:|---:|---:|---:|---|
| COLD_SINGLE_RESTART | 1484 | 1270 | 817 | 603 | READY |
| SEEK_FORWARD_1 | 374 | 474 | 745 | 718 | READY |
| SEEK_BACKWARD_1 | 839 | 873 | 343 | 217 | READY |
| COLD_ANCHOR_4 | 3358 | 844 | 558 | 234 | READY |
| COLD_COMPOSITION_4 | 25101 | 6684 | 6351 | 5329 | READY |
| SEEK_FORWARD_4 | 5641 | 1955 | 2098 | 1968 | READY |
| SEEK_BACKWARD_4 | 3998 | 1657 | 1570 | 95 | READY |
| REMOVE_TO_ONE_BEFORE_COLD_8 | 3184 | 914 | 863 | 820 | READY |
| COLD_ANCHOR_8 | 4426 | 1093 | 320 | 246 | READY |
| COLD_COMPOSITION_8 | 22918 | 8780 | 7247 | 7130 | READY |
| SEEK_FORWARD_8 | 5675 | 1697 | 2226 | 2071 | READY |
| SEEK_BACKWARD_8 | 1579 | 1873 | 1172 | 141 | READY |
| REMOVE_TO_FOUR | 9247 | 3243 | 3229 | 3184 | READY |
| CONTROLLED_MEDIA_INTERRUPTION_SEEK | 4012 | 4334 | 1799 | 1658 | READY |
| CONTROLLED_MEDIA_INTERRUPTION | — | — | — | — | NOT_EXERCISED_NO_ELIGIBLE_PREFIX |
| CONTROLLED_SEGMENT_OPEN_SEEK | — | — | 3157 | 3028 | READY |
| CONTROLLED_SEGMENT_OPEN | — | — | — | — | SAME_SEGMENT_RANGE_READ_AFTER_REOPEN |
| REMOVE_TO_ONE | 2813 | 1442 | 1243 | 1187 | READY |
| EQUAL_COUNT_BASE_4 | — | — | 7845 | 7780 | READY |
| EQUAL_COUNT_REPLACE_4 | — | — | 5727 | 5675 | READY |
| EQUAL_COUNT_RESTORE_4 | — | — | 6549 | 6479 | READY |
| EQUAL_COUNT_BASE_2 | — | — | 6167 | 4473 | READY |
| EQUAL_COUNT_REPLACE_2 | — | — | 4455 | 4426 | READY |
| EQUAL_COUNT_RESTORE_2 | — | — | 4995 | 4229 | READY |
| EQUAL_COUNT_BASE_3 | — | — | 3426 | 3393 | READY |
| EQUAL_COUNT_REPLACE_3 | — | — | 7178 | 7129 | READY |
| EQUAL_COUNT_RESTORE_3 | — | — | 7071 | 4336 | READY |
| EQUAL_COUNT_BASE_5 | — | — | 5872 | 5771 | READY |
| EQUAL_COUNT_REPLACE_5 | — | — | 6067 | 6007 | READY |
| EQUAL_COUNT_RESTORE_5 | — | — | 6905 | 4300 | READY |
| EQUAL_COUNT_BASE_6 | — | — | 5799 | 5700 | READY |
| EQUAL_COUNT_REPLACE_6 | — | — | 6387 | 6322 | READY |
| EQUAL_COUNT_RESTORE_6 | — | — | 6842 | 4135 | READY |
| EQUAL_COUNT_BASE_7 | — | — | 6303 | 6268 | READY |
| EQUAL_COUNT_REPLACE_7 | — | — | 6478 | 6415 | READY |
| EQUAL_COUNT_RESTORE_7 | — | — | 6336 | 6301 | READY |
| EQUAL_COUNT_BASE_8 | — | — | 6558 | 6482 | READY |
| EQUAL_COUNT_REPLACE_8 | — | — | 7260 | 7182 | READY |
| EQUAL_COUNT_RESTORE_8 | — | — | 8618 | 8551 | READY |
| DIRECTED_SWEEP_BASE | — | — | 1501 | 1483 | READY |
| TRANSITION_1_TO_2 | 6386 | 4504 | 4164 | 4130 | READY |
| TRANSITION_2_TO_1 | 2361 | 1328 | 1190 | 1013 | READY |
| TRANSITION_1_TO_3 | 13267 | 11070 | 5086 | 5052 | READY |
| TRANSITION_3_TO_1 | 2496 | 1201 | 1366 | 1052 | READY |
| TRANSITION_1_TO_4 | 14726 | 6092 | 6202 | 5873 | READY |
| TRANSITION_4_TO_1 | 3862 | 1298 | 1765 | 1726 | READY |
| TRANSITION_1_TO_5 | 18506 | 7517 | 5983 | 5946 | READY |
| TRANSITION_5_TO_1 | 2961 | 1430 | 1446 | 1381 | READY |
| TRANSITION_1_TO_6 | 17778 | 7868 | 7519 | 7434 | READY |
| TRANSITION_6_TO_1 | 4039 | 1645 | 1258 | 949 | READY |
| TRANSITION_1_TO_7 | 14685 | 12617 | 8004 | 7947 | READY |
| TRANSITION_7_TO_1 | 3639 | 799 | 1169 | 987 | READY |
| TRANSITION_1_TO_8 | 17604 | 12335 | 6111 | 6083 | READY |
| TRANSITION_8_TO_2 | 11373 | 4083 | 5223 | 5197 | READY |
| TRANSITION_2_TO_3 | 10458 | 6332 | 4645 | 4240 | READY |
| TRANSITION_3_TO_2 | 8803 | 6656 | 4491 | 4449 | READY |
| TRANSITION_2_TO_4 | 8959 | 9028 | 8698 | 8554 | READY |
| TRANSITION_4_TO_2 | 6308 | 5088 | 4650 | 4601 | READY |
| TRANSITION_2_TO_5 | 9275 | 9364 | 8329 | 8268 | READY |
| TRANSITION_5_TO_2 | — | 4473 | 4814 | 4772 | READY |
| TRANSITION_2_TO_6 | — | 6469 | 7455 | 6679 | READY |
| TRANSITION_6_TO_2 | — | 4979 | 5891 | 3981 | READY |
| TRANSITION_2_TO_7 | — | 6054 | 7050 | 6957 | READY |
| TRANSITION_7_TO_2 | — | 2989 | 3628 | 3588 | READY |
| TRANSITION_2_TO_8 | — | 8854 | 8078 | 8013 | READY |
| TRANSITION_8_TO_3 | — | 9411 | 5016 | 4868 | READY |
| TRANSITION_3_TO_4 | — | 6801 | 5064 | 5014 | READY |
| TRANSITION_4_TO_3 | — | 6111 | 6738 | 6681 | READY |
| TRANSITION_3_TO_5 | — | 5949 | 5775 | 5722 | READY |
| TRANSITION_5_TO_3 | — | 5553 | 6769 | 6735 | READY |
| TRANSITION_3_TO_6 | — | 8277 | 7306 | 4370 | READY |
| TRANSITION_6_TO_3 | — | 8001 | 5952 | 5902 | READY |
| TRANSITION_3_TO_7 | — | 7729 | 6178 | 6112 | READY |
| TRANSITION_7_TO_3 | — | 3014 | 4251 | 4211 | READY |
| TRANSITION_3_TO_8 | — | 8836 | 5738 | 5663 | READY |
| TRANSITION_8_TO_4 | — | 6538 | 4707 | 4647 | READY |
| TRANSITION_4_TO_5 | — | 6474 | 4419 | 4360 | READY |
| TRANSITION_5_TO_4 | — | 5415 | 7179 | 7113 | READY |
| TRANSITION_4_TO_6 | — | 5500 | 8395 | 4915 | READY |
| TRANSITION_6_TO_4 | — | — | 4300 | 4282 | READY |
| TRANSITION_4_TO_7 | — | — | 8277 | 8206 | READY |
| TRANSITION_7_TO_4 | — | — | 5587 | 5521 | READY |
| TRANSITION_4_TO_8 | — | — | 7821 | 6689 | READY |
| TRANSITION_8_TO_5 | — | — | 5273 | 5197 | READY |
| TRANSITION_5_TO_6 | — | — | 5502 | 5442 | READY |
| TRANSITION_6_TO_5 | — | — | 5839 | 5779 | READY |
| TRANSITION_5_TO_7 | — | — | 6505 | 6441 | READY |
| TRANSITION_7_TO_5 | — | — | 6542 | 6483 | READY |
| TRANSITION_5_TO_8 | — | — | 7373 | 6781 | READY |
| TRANSITION_8_TO_6 | — | — | 5310 | 5244 | READY |
| TRANSITION_6_TO_7 | — | — | 6147 | 6071 | READY |
| TRANSITION_7_TO_6 | — | — | 5765 | 5729 | READY |
| TRANSITION_6_TO_8 | — | — | 7924 | 7886 | READY |
| TRANSITION_8_TO_7 | — | — | 6635 | 6558 | READY |
| TRANSITION_7_TO_8 | — | — | 6265 | 6197 | READY |
| TRANSITION_8_TO_1 | — | — | 1731 | 1693 | READY |
| QUALITY_CHANGE_1 | — | — | 6087 | 6010 | READY |
| QUALITY_RESTORE_1 | — | — | 885 | 842 | READY |
| QUALITY_BASE_2 | — | — | 4965 | 4897 | READY |
| QUALITY_CHANGE_2 | — | — | 5029 | 4705 | READY |
| QUALITY_RESTORE_2 | — | — | 4852 | 4730 | READY |
| QUALITY_BASE_3 | — | — | 3709 | 3669 | READY |
| QUALITY_CHANGE_3 | — | — | 6108 | 6044 | READY |
| QUALITY_RESTORE_3 | — | — | 3797 | 3773 | READY |
| QUALITY_BASE_4 | — | — | 5793 | 5760 | READY |
| QUALITY_CHANGE_4 | — | — | 10337 | 10252 | READY |
| QUALITY_RESTORE_4 | — | — | 3925 | 3870 | READY |
| QUALITY_BASE_5 | — | — | 7442 | 7390 | READY |
| QUALITY_CHANGE_5 | — | — | 5048 | 5014 | READY |
| QUALITY_RESTORE_5 | — | — | 6130 | 6094 | READY |
| QUALITY_BASE_6 | — | — | 7791 | 7767 | READY |
| QUALITY_CHANGE_6 | — | — | 6119 | 6047 | READY |
| QUALITY_RESTORE_6 | — | — | 5707 | 5645 | READY |
| QUALITY_BASE_7 | — | — | 8284 | 8215 | READY |
| QUALITY_CHANGE_7 | — | — | 6529 | 6472 | READY |
| QUALITY_RESTORE_7 | — | — | 8211 | 8179 | READY |
| QUALITY_BASE_8 | — | — | 9737 | 9665 | READY |
| QUALITY_CHANGE_8 | — | — | 8338 | 8301 | READY |
| QUALITY_RESTORE_8 | — | — | 5962 | 5891 | READY |
| TRANSITION_SWEEP_RESTORE_ONE | — | — | 1281 | 1236 | READY |
| COUNT_SWEEP_COVERAGE | — | — | — | — | ACTIONS_COMPLETED_NOT_PHYSICAL_ACCEPTANCE |
| RESTORE_ORIGINAL_POSITION | — | — | 480 | 433 | READY |
