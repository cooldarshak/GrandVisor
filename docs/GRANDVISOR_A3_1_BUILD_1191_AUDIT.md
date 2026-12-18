# GrandVisor A3.1 – Build 1191 device audit

12 December 2026 • [Consolidated plan](GRANDVISOR_PLAN_A3_1.md) • native-rust • df426e5ac4008b4ee4f9bb2da14117e121da9eb3

**The resumed benchmark finished its queue with partial results. Two comparison runs finished with unverified tests. Keep Media3 as the default.** This is a baseline from before the A3.1 camera repair.

## How the evidence was checked

Benchmark.zip SHA-256 `dd5a4e6e6e1d04e664e25dfb91e31c99b81122a985ab57d2a5f94d307ca673e9`. The submitted data identifies the Samsung SM-S908E on Android 16, app 1.0.2382. The real replay and benchmark reports share the same source and APK hash. The separate synthetic Pilot has its own APK.

Read the outer archive and five nested ZIPs through their CRC checks, parsed all 48 JSON files and scanned nine logs and four text files. The 61 non-ZIP files contain 692,302 lines including repeated representations. The four outer app logs contain 87,320 lines. Their first three members duplicate the archived segments, and the fourth includes the archived prefix plus 69 more lines. Counted only the outer set for app events. The two campaign summaries agree after parsing and all 26 standalone arm records match their corresponding cells. No signed media URLs, media, device credentials or raw captures belong in this repository.

| Run | Result | What finished |
| --- | --- | --- |
| 315185996 | Incomplete | Two feeds, two observed runs. The report says USER_STOP during Rust decode 3 of 10. This identifies the app's exit classification. It does not establish who triggered it. |
| 315599516 | Complete with unverified pairs | Four feeds, ten primary video runs, seek and follow-up tests. No cached neighbour for the second sample. |
| 316096709 | Complete with unverified pairs | Four feeds, ten primary video runs plus four runs on a second sample. |
| 316109627 | Partial | Resumed from 306838831 on an older APK. 793.338 s of measurement, 797.202 s to last archive entry. No budget skips or budget interruptions. Playback stop, selection clear and transient flag restoration recorded. ZIP received. The archive cannot prove toast visibility or final publication time. |
| Standalone Pilot | Finished, unqualified | 12 observed synthetic runs, five of six matched pairs. Thermal status changed 1 → 2 in the first Rust run. The events end at CAMPAIGN_COMPLETE. The errors file has blank reason and last-stage fields. |

There is no fatal exception, native crash signature, out-of-memory exception or ANR marker in the supplied app-process lines. This evidence cannot rule out an external process kill.

## Camera changes

The screenshot uses older wording. This capture contains **zero** literal matches for “No compatible archive boundary”. It contains six “Camera change unavailable on the current decoder or replay timeline” failures and ten “Requested 1080p has no compatible common HEVC rendition” failures. These are 16 ARCHIVE_VOD_FAILED events across the full session. The ten failed actions in the campaign are a subset. Counting SELECTION_ERROR again would duplicate events.

| Action suffix within run 316109627 | Incident | Evidence |
| --- | --- | --- |
| 11, 14, 55, 58 | Eight-feed descriptor and scheduler pairs | Both arms rejected the common 1080p layout. The recorded quality signature contains a 1080p override for the main feed. Other sources inherited 1080p. Six more 1080p rejections preceded the campaign. |
| 23 | Three to four feeds | Segment 680 took 1,756 ms after validation. Segment 681 was cancelled with four reads outstanding. |
| 28, 69 | Four-feed replacement | Segment 680 and 675 fetches drained with work still outstanding. |
| 72 | Four-feed replacement | Segment 674 took 2,377 ms. About 123 ms remained for 675. |
| 106 | Restore after replacement | Segment 676 took 1,673 ms. The next group 677 drained. Replacement 105 had taken 11.51 s to reach readiness. |
| 109 | Four-feed replacement | Same elapsed-time signature. The trace lacks sufficient group evidence to identify the individual read. |

The six failures came 2,517–2,556 ms after the VALIDATED startup stage. The old AppState.prepareArchiveVideoSplice shared a single 2,500 ms deadline between two moving targets. The initial proof could fetch the incumbent's current group before asking for the next independent group. In three instances a completed request clearly lost its boundary. That is strong evidence of a preparation race. The old generic error collapsed other compatibility failures into the same message. It does not prove every device can reuse its decoder.

The A3.1 camera repair (prior repository commit/cbefe2e728b94fa68876916ae27dbbcad6f8aeb3) targets the future independent group during eligible background preparation, checks the exact cached lease again, gives a later unclaimed group a separate bounded budget, and reports the outcome per group. Local inherited 1080p requests that exceed the four-picture envelope can use a smaller rendition. Explicit choices, reserved controls and external routes retain their restrictions. Exact authorization, time grid, decoder, crop, audio, caption, selection and ownership checks remain mandatory. A failed handoff keeps the incumbent if still valid. No second decoder is introduced.

**What worked** — The first four camera actions retained the graph and outputs. The 1080p main plus 540p camera used a coded 1920×1632 picture, main alone used 1920×1088, then the two-feed picture grew again. Three 1080p feeds used 3840×2176. Coded dimensions include padding. The independent 1080→540 quality exercise also reported READY and restored the preference. All 13 armed splices have submission records across the session. 442 stitching events report actual Rust on the verified clear path. One user action can generate many stitching events.

**What remains unproved** — 110 of 120 actions were READY, yet zero of six continuity rounds finished. Successful continuity selections took 5.709–7.869 s to internal readiness. The 16 transition records have p95 next UI callback 50.8 ms, zero proven prepared-media appearances, and 16 missing per-feed motion and outgoing-picture proofs in the A2.6 report. Ten actions labelled CONTINUITY report zero preparation-cover and buffering-ring duration. This cannot prove the physical screen was free of freezes or that audio was uninterrupted. There are two interrupted shared-load exceptions in ArchiveSegmentSingleFlight.run, 89 MediaCodec dead-handler exception lines and repeated BufferQueue messages. Correlate them with owner retirement, queue deadlines and display output before attributing visible freezes.

## Benchmark coverage and resource use

Nine of 13 current pairs matched. All 26 arms started, 22 measured. Two historical pairs, Atlas and Instancing, were counted separately. The 108 geometry cases were historical too. None were newly observed. Source timeline had unequal thermal scope, metadata had no fresh cacheable provider offer, and eight-feed descriptor and scheduler had no measured arms. All six HUD windows ran. No complete 20-minute result follows from this resume.

CPU measures the app process. 100% means one busy core. PSS is sampled proportional memory in MiB. The 12-second windows below are directional observations on one phone. They do not isolate GPU, Android system media services or all external codec memory.

| Four-feed baseline | CPU | Median PSS |
| --- | ---: | ---: |
| First identical control | 164.23% | 801.7 |
| Second identical control | 167.57% | 798.8 |
| Both overlays off | 131.16% | 776.9 |
| Map alone | 165.00% | 783.5 |
| Tower alone | 135.90% | 765.3 |
| Both overlays on | 170.93% | 780.4 |

Map cost was +33.84 percentage points over off, tower +4.74 and both +39.77. Identical controls moved 3.33 points. The map is the first optimization target. None of the measured arms supplied an energy counter. Thermal status reached Android level 3 (severe) in the late comparisons. The A3 four-feed targets of 130% CPU and 475 MiB are still unmet in this screen. Different device conditions and feed offers prevent a reliable trend against earlier builds.

| Current matched pair | Control CPU | Candidate CPU | Relative CPU change | Relative PSS change |
| --- | ---: | ---: | ---: | ---: |
| Selection shadow, one | 138.81% | 133.70% | −3.68% | +1.32% |
| Map pose, one | 132.94% | 134.61% | +1.26% | +1.16% |
| Selection, four | 172.13% | 167.55% | −2.66% | −0.39% |
| Native lane, four | 171.91% | 169.50% | −1.40% | −0.51% |
| Fused map pose, four | 173.28% | 169.92% | −1.94% | +1.08% |
| Rust retained map layer, four | 165.29% | 167.95% | +1.61% | −1.14% |
| Rust retained tower, four | 179.34% | 177.71% | −0.91% | −0.08% |
| Offscreen rows, four | 173.02% | 180.80% | +4.50% | −1.90% |
| Descriptor only, four | 179.49% | 175.11% | −2.44% | −0.80% |

Small changes near the control drift need repeated matched tests. The offscreen row candidate warrants regression investigation. No default change is supported by this table.

## Media3 versus Rust NDK

The in-app comparison uses the same Qualcomm HEVC decoder sequentially. Local medians below pool eight matched primary video observations per engine, four from each four-feed run. The first pair of each run is excluded because the reports excluded it for process-start or thermal effects. Seek numbers use four observations per direction per engine. The second sample and the synthetic Pilot are separate.

| Metric | Media3 | Rust NDK |
| --- | ---: | ---: |
| Local video process CPU | 64.65% | 67.77% |
| First texture update | 123.5 ms | 125.5 ms |
| Median of maximum texture gaps | 41 ms | 41.5 ms |
| Post-run process PSS | 459.2 MiB | 456.8 MiB |
| Forward seek to first submitted target picture | 488.5 ms | 1,355 ms |
| Backward seek to first submitted target picture | 222 ms | 581 ms |
| Local combined A/V arms reporting underruns | 0 of 4 | 4 of 4 |
| HTTP combined A/V worst observed audio/video clock difference | 15.23 ms | 392.52 ms |

All four seek pairs matched and reached their targets. Submission does not establish display time. Audio-only matched both pairs in the later run, one in the earlier run. Every local Rust A/V arm reported one sink underrun. Three HTTP Rust A/V runs reported two underruns each and 365–393 ms worst skew. The fourth returned −33, the native unexpected-track-count path. Distinguish real starvation from startup and end-of-stream accounting with clock, requested, written and presented frame traces. No acoustic recording was attached.

* Both camera comparisons returned REPLACEMENT_CAPTURE_UNAVAILABLE. The catch in AppState loses the originating cause. Both primary samples exceed the separate 16,000,000-byte replacement limit, at 16,376,275 and 16,233,218 bytes. The replacement bytes were never reported, so that limit is a hypothesis. The two runs cannot compare switching delay.
* None of four HTTP pause or four recovery pairs qualified. The fixed byte offset hit Media3 before its first texture and Rust during output. Rust's 625–643 ms pause gaps are observations of the injected fault. The unequal phase invalidates a winner.
* Both continuous decoder comparisons failed at fixture creation with “Incomplete resize clip”. In PlanA23ReplayProbeActivity, normalizeTrack records the largest relative presentation timestamp as duration. writeCutoverSequence excludes samples at the end timestamp. Using the last timestamp as the exclusive end drops the final picture. For 288 pictures at 50 fps the last timestamp is 5.74 s while the full span is 5.76 s. Repair that contract before interpreting decoder behavior.
* The forced rendition reopen test matched three of four pairs. Both paced adaptive screens had zero matched pairs. Rust's first and last groups were unverified in each adaptive run. Reopening a decoder for each group cannot demonstrate adaptive reuse.
* Live provider adaptation, platform DRM and Cast remain outside this comparison. Preserve Media3. Do not transfer a production route based on a synthetic or incomplete comparison.

## Reproduction and evidence handling

Use the supplied archive privately. Compare its SHA-256 first. With the extracted files, run `python3 scripts/plan_a26_report.py GrandVisor-A22-316109627.zip`. Join action suffixes to the 120 actions in summary.json. Pair by the stored engine and pair order rather than alternating array positions. Verify the initial exclusions, thermal state and scope. Compare the 26 numbered JSON arm payloads to the cells and the nested segment logs to the outer log prefixes before counting. Each player ZIP has its own summary and event log. Inspect the Pilot's stage and arms in addition to its errors file.

This report distinguishes runtime observations, source findings and untested changes. A3.1 does not inherit a passing physical verdict for any of the above.
