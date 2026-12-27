# A7 results · Keep Media3

[Follow-up on 270p previews, direct promotion and all-driver decoding](GRANDVISOR_A7_PREVIEW_RESULTS.md)

**Stop the replacement experiment.** At the 1,920 ms spacing observed in the supplied HEVC replays, all 72 surprise selections missed 100 ms. All 72 entered at the very next independent picture after the observed choice frame. Moving the selection logic into Rust or bypassing the Media3 renderer did not create an earlier picture. The fastest confirmed result at this spacing was 556.0 ms.

[Plan](GRANDVISOR_PLAN_A7.md) · [Completed run](https://github.com/cooldarshak/GrandVisor/actions/runs/52105334624) · [Lab revision](https://github.com/cooldarshak/GrandVisor/tree/6a24884f59bf78565655fdd3c661413a24377bb0/experiments/a7) · [360 request rows](a7/requests.csv) · [Cell and request logs](a7/observations.txt) · [Input hashes](a7/fixtures.csv)

The run finished on 27 December 2026, inside the 48-hour limit. The workflow succeeded in collecting the data. All nine device-by-arm cells at the observed spacing failed the product target. Each had eight misses, enough to make 95/100 impossible even if all 92 remaining attempts succeeded. This meets the prespecified A7 stopping rule. There is no production engine change.

## Decision evidence

- **Source timing dominates at 1,920 ms.** The requested phases left 26 to 96 frames until the next entry. Samples were paired by planned phase, with recorded differences where callbacks skipped frames. This small screen does not measure the probability of a lucky tap near a boundary. Under uniform arrivals even a zero-overhead wait for a single entry every 1.92 s puts at most about 5.2% of arrivals within 100 ms of the next entry. That last number is a timing bound for this model, separate from the measurements.
- **A late decision can still be cheap.** At 1,920 ms, the median time from packet choice to confirmed visible motion was 320.1 ms for A, 197.8 ms for B and 57.3 ms for C. C chose packets later, closer to display. Starting the timer at packet choice would hide the user's wait. The end-to-end medians differed by less than 14 ms. There is no demonstrated end-to-end advantage at this spacing.
- **Shorter access intervals change the outcome.** At the artificial 80 ms spacing, direct MediaCodec showed the first requested picture within 100 ms in 23/24 attempts. Only 13/24 produced confirmed motion that fast, with p95 of 127.9 ms. No tested profile qualified. This provides a reason to investigate independently packaged low-latency sources if available. It does not justify a rewrite for the measured archive.
- **Continuity is a separate gate.** Each of 45 cells recorded exactly one decoder start with no pre-teardown decoder release, wrong marker, reported position change or PCM underrun. The audio head advanced during all 360 additions. At 1,920 ms two selection windows had a programme observation gap over 100 ms, and eight of nine cells saw such a gap somewhere during the run. B recorded eight rebuffer transitions at 1,920 ms. Across all spacings the Media3 state callbacks counted four on A and 32 on B. C has no equivalent Media3 callback. Its continuity evidence comes from observed pixels and the audio head. No uninterrupted physical playback claim is warranted.
- **Startup is a different clock.** After loading the fixtures, the first sampled programme counter took 80–283 ms on A, 89–559 ms on B and 103–281 ms on C. This excludes setup, loading, real audio integration and network work. It does not qualify real programme startup.

## Observed response by spacing

All times are milliseconds. Descriptive totals combine the three emulator profiles for each arm, with eight attempts each. The decision uses individual profiles. Nearest-rank percentiles use unrounded times. The first-picture column is informational. “Packet to motion” starts when the source chooses the compressed packet, after the original request. “Later cut” counts selections that skipped the first entry following the observed main picture. “Gaps” counts selection windows with a main texture gap above 100 ms.

| Spacing | Path | Motion <100 | First <100 | Best | p50 | p95 | Worst | Packet to motion p50 | Later cut | Gaps |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1920 | Media3 | 0/24 | 0/24 | 556.0 | 1084.3 | 1954.0 | 1956.2 | 320.1 | 0 | 1 |
| 1920 | Hybrid Rust | 0/24 | 0/24 | 563.1 | 1097.8 | 1943.8 | 1958.1 | 197.8 | 0 | 0 |
| 1920 | Direct MediaCodec | 0/24 | 0/24 | 585.9 | 1096.1 | 1966.5 | 1981.5 | 57.3 | 0 | 1 |
| 960 | Media3 | 0/24 | 0/24 | 304.2 | 1062.9 | 1279.6 | 1286.2 | 313.0 | 13 | 0 |
| 960 | Hybrid Rust | 0/24 | 0/24 | 252.7 | 337.9 | 1099.5 | 1123.3 | 192.6 | 3 | 0 |
| 960 | Direct MediaCodec | 0/24 | 1/24 | 107.2 | 296.1 | 912.6 | 919.3 | 55.3 | 0 | 0 |
| 480 | Media3 | 0/24 | 0/24 | 340.1 | 586.6 | 709.7 | 714.5 | 324.6 | 15 | 1 |
| 480 | Hybrid Rust | 0/24 | 0/24 | 186.3 | 351.9 | 668.4 | 693.7 | 204.1 | 8 | 0 |
| 480 | Direct MediaCodec | 2/24 | 5/24 | 86.1 | 217.3 | 501.1 | 504.2 | 53.3 | 0 | 0 |
| 200 | Media3 | 0/24 | 0/24 | 331.3 | 434.0 | 498.5 | 577.7 | 328.2 | 24 | 0 |
| 200 | Hybrid Rust | 0/24 | 1/24 | 145.9 | 224.1 | 321.0 | 354.4 | 133.8 | 9 | 0 |
| 200 | Direct MediaCodec | 8/24 | 10/24 | 47.7 | 147.0 | 232.8 | 236.1 | 50.7 | 1 | 0 |
| 80 | Media3 | 0/24 | 0/24 | 289.0 | 360.2 | 395.1 | 469.0 | 319.7 | 24 | 0 |
| 80 | Hybrid Rust | 0/24 | 1/24 | 128.9 | 199.3 | 309.9 | 336.0 | 140.4 | 23 | 1 |
| 80 | Direct MediaCodec | 13/24 | 23/24 | 45.9 | 85.4 | 127.9 | 138.7 | 50.7 | 3 | 0 |

## How to read this result

An addition starts with only the moving programme in the decoded image. At a seeded position the test requests one of two absent driver panels. The extractor selects a pre-encoded layout on the first still-writable closed HEVC picture. A new request is armed only after a return to a moving programme with the driver panel absent. The test reads separate frame counters from both halves of the displayed texture. Success requires the correct driver, matching programme timestamp, a second advancing picture and an advancing audio head. The interval includes the wait for a legal entry, queuing, decode, output and texture sampling. Counts use strict elapsed time below 100,000 µs. The first visible driver picture by itself does not qualify.

The fixtures are 320 × 96 at 50 fps with no B frames. Each trace is a real Android run on an API 31 emulator with locally resident, compressed layouts. The test avoids any network request, license wait and live tile stitching. This is an optimistic test of a surprise selection from compressed local bytes. The selected onboard is absent from the decoder at choice time, even when its compressed bytes have been used earlier. The lab does not make a cold request to F1. The 80 ms spacing is an artificial stress input. No test in this report establishes that an F1 feed has such frequent compatible entries.

The programme sound is a separately generated 48 kHz PCM tone on one running AudioTrack throughout each cell. Check its head advance and underruns. The emulators have host audio disabled. Even a clean row cannot certify integrated programme sound, acoustic continuity, real display scanout, hardware HEVC, secure playback or casting. A texture gap can include readback or emulator scheduling overhead. A skipped counter is a picture the observer did not see, which can happen even if the decoder produced it. Use it to spot possible problems without equating it to codec drops.

### Controlled changes and limitations

- **A** uses Media3 1.11.1 with its video renderer and an indexed test extractor capped at 350 ms ahead. The cap models the normal #149 queue policy. This is a lab control, with no production network stack.
- **B** uses the same Media3 video renderer. Rust admits each compressed sample up to a nominal 40 ms ahead and selects each layout. A bounded reserve can replenish the queue in response to buffering or a nonadvancing clock. Each cell records the final reserve and refill count. Stalls still count.
- **C** uses Android MediaCodec directly with the same Rust layout rule and 40 ms horizon, and releases output against the PCM playback head. B and C can prime 12 packets at startup before choices begin. The nonzero Rust counters record native approvals that selected actual packets on both paths. No arm implements a whole replacement player.
- Arm order rotates across profiles. The same seeded phases and identities are requested per spacing. A delayed callback can move the actual choice to a later phase. The data includes the requested and observed phases. This is a comparison of complete tested policies. It cannot assign a speedup to the Rust language, to Media3 alone or to any particular vendor's engine.

### Why two development runs were excluded

[Run 52103071676](https://github.com/cooldarshak/GrandVisor/actions/runs/52103071676) exposed a circular wait. Hybrid admission used a 40 ms lead tied to the same clock that paused while buffering. All 15 hybrid cells stalled before the first choice. The phone also emitted two starts for the first Media3 cell and a codec error during activity recreation. [The second run](https://github.com/cooldarshak/GrandVisor/actions/runs/52104479885) removed the forced orientation change, checked start and end counts, and allowed a bounded refill during buffering. Both TV jobs completed. The phone again reported two starts and a codec error in its first cell. The final run waits for emulator and window stability before constructing the first player and counts brief buffering callbacks even between polls. The wait precedes playback initialization and is excluded from the lab startup figure. No earlier row enters the comparison. The 100 ms deadline and the one-decoder and continuity requirements are unchanged.

### Independent #149 evidence

The previously supplied phone trace contains 19 successful moving-layout additions with at least one incoming source. Their selection-to-moving-layout EGL measurements ranged from 1,705.7 to 4,778.3 ms with median 2,497.8 ms. These are interaction-level results. One interaction added two cameras. The earliest next boundary recorded at intent was 243 ms away. Four next boundaries were already behind the renderer's read position. Among the 17 interactions that issued video requests, the earliest completed read relative to intent was 214.1 ms. The other two interactions do not establish an all-bytes-ready state. This trace cannot prove the absence of other usable entries in the source. No private phone log is included.

The [#149 emulator run](https://github.com/cooldarshak/GrandVisor/actions/runs/52084551513) also recorded 0/12 immediate Apply timings within 100 ms. Its 14/60 fast prepared reveals were already advancing before Apply. That run used 25 fps, AAC, a different output observer and different trigger timing. Keep it outside the new 50 fps measurements.

### Which spacings did the service actually supply?

In the three #149 logs, **115 clear HEVC playlist records** reported 5.76 s segments, with no advertised parts. All 461 input and 208 output fragment records contained 288 samples in 288,000 ticks at 50,000 ticks per second. Each marked samples 0, 96 and 192 as sync samples. All 34 sampled clear-bitstream checks found three IDR candidates with absolute timestamp alignment and usable byte extents, including two inside the segment. The 31 camera index records also have three starts. For instance, 1,941,120,000 → 1,943,040,000 → 1,944,960,000 µs gives two gaps of exactly 1,920,000 µs. Fifteen of the 19 additions recorded an internal cut being armed. Waiting for the whole 5.76 s segment boundary is already avoidable.

Across the supplied diagnostic archives, 123 of 192 byte-distinct Pitwall text logs contained group timing records. The 1,208 groups with at least two recorded piece starts all showed two gaps of exactly 1,920 ms. One additional group lacked a measurable gap. The three latest builds contributed 30 groups (#147), 34 (#148) and 19 (#149). A second check of the camera index lines found the same pattern in all 1,999 populated rows and no starts in 88 rows. These sources overlap and include repeated playback of the same content. Repeated observations cannot be counted as independent races. They do not establish every available rendition, the live or protected cadence, or an official client's inputs.

[Opt-in diagnostics](https://github.com/cooldarshak/GrandVisor/commit/aa8002076670777be69bef4af5cffcacf4e145b6) now retain the exact native decode/presentation tick pairs in `syncDtsPtsTicks` and corresponding consecutive intervals in `syncDtsPtsGapsUs`. A question mark means unknown, a dash means no values, and `syncCapped` marks truncation after 32 flagged samples per fragment. `syncFlagsUnknown` counts missing flags. Only the separate sampled clear bitstream check emits `absoluteAlignedIdrIndexes`. It requires cross-source index, decode time, presentation time and valid byte extents. A listed index is a candidate. It does not establish that the bytes arrived before the request or that the renderer can still use them. No protected picture inspection or additional media request was added.

## Individual profiles

Phone used the Android 31 x86_64 emulator with 2 GiB and c2.android.hevc.decoder. Both API 31 x86 TV emulators used OMX.google.hevc.decoder. Low RAM had 2 GiB and standard had 3 GiB. These are software decoder results. Each fixture hash was identical across the three runners.

The lead is the median difference between the last source sample admitted and the observed picture at request, converted to ms. The next two columns give the maximum gap during an addition and over the whole cell. “Skipped” counts missing texture observations. “Phase Δ” counts trials where the observed request frame differed from its seeded target. Small samples make the individual p95 equal to the worst observation.

| Spacing | Profile | Path | Motion <100 | Best | p50 | p95 | Lead | Add gap | Run gap | Underruns | Buffer events¹ | Skipped | Phase Δ |
|---:|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1920 | phone31 | Media3 | 0/8 | 556.0 | 1067.7 | 1954.0 | 260.0 | 120.4 | 120.4 | 0 | 0 | 507 | 1 |
| 1920 | phone31 | Hybrid Rust | 0/8 | 604.4 | 1064.0 | 1943.8 | 120.0 | 67.7 | 114.9 | 0 | 3 | 492 | 3 |
| 1920 | phone31 | Direct MediaCodec | 0/8 | 591.5 | 1096.1 | 1966.5 | 0.0 | 57.6 | 120.9 | 0 | 0 | 577 | 2 |
| 1920 | tv31-lowram | Media3 | 0/8 | 602.3 | 1084.3 | 1936.8 | 280.0 | 62.2 | 70.8 | 0 | 0 | 362 | 1 |
| 1920 | tv31-lowram | Hybrid Rust | 0/8 | 563.1 | 1097.8 | 1958.1 | 260.0 | 75.7 | 165.9 | 0 | 5 | 596 | 3 |
| 1920 | tv31-lowram | Direct MediaCodec | 0/8 | 585.9 | 1063.6 | 1981.5 | 0.0 | 107.2 | 120.6 | 0 | 0 | 497 | 2 |
| 1920 | tv31-standard | Media3 | 0/8 | 579.2 | 1075.1 | 1956.2 | 260.0 | 65.5 | 135.4 | 0 | 0 | 472 | 3 |
| 1920 | tv31-standard | Hybrid Rust | 0/8 | 577.0 | 1093.5 | 1942.6 | 120.0 | 81.0 | 134.4 | 0 | 0 | 499 | 3 |
| 1920 | tv31-standard | Direct MediaCodec | 0/8 | 605.5 | 1070.5 | 1926.2 | 0.0 | 68.0 | 126.3 | 0 | 0 | 515 | 3 |
| 960 | phone31 | Media3 | 0/8 | 325.1 | 936.4 | 1247.3 | 260.0 | 80.6 | 119.0 | 0 | 0 | 321 | 3 |
| 960 | phone31 | Hybrid Rust | 0/8 | 262.7 | 337.9 | 1099.5 | 140.0 | 63.4 | 83.9 | 0 | 2 | 266 | 2 |
| 960 | phone31 | Direct MediaCodec | 0/8 | 161.1 | 267.0 | 904.7 | 0.0 | 61.1 | 75.5 | 0 | 0 | 291 | 4 |
| 960 | tv31-lowram | Media3 | 0/8 | 304.2 | 912.2 | 1286.2 | 260.0 | 57.0 | 132.3 | 0 | 0 | 245 | 2 |
| 960 | tv31-lowram | Hybrid Rust | 0/8 | 252.7 | 305.3 | 1087.5 | 140.0 | 53.8 | 117.3 | 0 | 1 | 213 | 2 |
| 960 | tv31-lowram | Direct MediaCodec | 0/8 | 147.6 | 296.1 | 919.3 | 0.0 | 59.6 | 74.2 | 0 | 0 | 209 | 1 |
| 960 | tv31-standard | Media3 | 0/8 | 475.5 | 1068.0 | 1279.6 | 260.0 | 78.2 | 78.2 | 0 | 0 | 316 | 4 |
| 960 | tv31-standard | Hybrid Rust | 0/8 | 265.8 | 308.6 | 1123.3 | 140.0 | 64.2 | 68.8 | 0 | 3 | 257 | 3 |
| 960 | tv31-standard | Direct MediaCodec | 0/8 | 107.2 | 295.0 | 912.6 | 0.0 | 51.3 | 130.9 | 0 | 0 | 292 | 2 |
| 480 | phone31 | Media3 | 0/8 | 349.7 | 586.6 | 704.0 | 260.0 | 100.6 | 105.2 | 0 | 0 | 178 | 1 |
| 480 | phone31 | Hybrid Rust | 0/8 | 214.9 | 462.9 | 693.7 | 180.0 | 64.0 | 123.2 | 0 | 3 | 172 | 2 |
| 480 | phone31 | Direct MediaCodec | 0/8 | 103.8 | 233.5 | 504.2 | 20.0 | 48.6 | 136.6 | 0 | 0 | 156 | 0 |
| 480 | tv31-lowram | Media3 | 0/8 | 361.5 | 559.8 | 714.5 | 260.0 | 58.8 | 91.4 | 0 | 0 | 140 | 3 |
| 480 | tv31-lowram | Hybrid Rust | 0/8 | 186.3 | 337.6 | 587.2 | 80.0 | 50.8 | 83.6 | 0 | 2 | 115 | 1 |
| 480 | tv31-lowram | Direct MediaCodec | 1/8 | 98.5 | 208.1 | 501.1 | 0.0 | 65.5 | 96.0 | 0 | 0 | 116 | 1 |
| 480 | tv31-standard | Media3 | 0/8 | 340.1 | 566.1 | 701.2 | 260.0 | 59.8 | 134.1 | 0 | 0 | 165 | 1 |
| 480 | tv31-standard | Hybrid Rust | 0/8 | 193.5 | 323.7 | 604.4 | 140.0 | 68.4 | 181.0 | 0 | 1 | 148 | 4 |
| 480 | tv31-standard | Direct MediaCodec | 1/8 | 86.1 | 209.4 | 484.9 | 0.0 | 50.2 | 102.0 | 0 | 0 | 145 | 2 |
| 200 | phone31 | Media3 | 0/8 | 355.5 | 426.4 | 577.7 | 280.0 | 94.2 | 102.6 | 0 | 0 | 144 | 2 |
| 200 | phone31 | Hybrid Rust | 0/8 | 145.9 | 224.1 | 354.4 | 100.0 | 72.5 | 169.9 | 0 | 3 | 99 | 2 |
| 200 | phone31 | Direct MediaCodec | 3/8 | 60.2 | 147.0 | 236.1 | 0.0 | 53.9 | 62.7 | 0 | 0 | 80 | 1 |
| 200 | tv31-lowram | Media3 | 0/8 | 331.3 | 419.8 | 484.5 | 260.0 | 54.1 | 91.5 | 0 | 1 | 102 | 2 |
| 200 | tv31-lowram | Hybrid Rust | 0/8 | 148.1 | 216.4 | 282.0 | 80.0 | 50.8 | 63.6 | 0 | 2 | 62 | 1 |
| 200 | tv31-lowram | Direct MediaCodec | 3/8 | 47.7 | 119.0 | 210.4 | 0.0 | 39.5 | 104.5 | 0 | 0 | 62 | 2 |
| 200 | tv31-standard | Media3 | 0/8 | 339.0 | 439.1 | 498.5 | 260.0 | 72.4 | 83.4 | 0 | 0 | 126 | 2 |
| 200 | tv31-standard | Hybrid Rust | 0/8 | 155.6 | 221.6 | 321.0 | 80.0 | 60.8 | 127.4 | 0 | 1 | 77 | 1 |
| 200 | tv31-standard | Direct MediaCodec | 2/8 | 52.8 | 139.8 | 224.4 | 0.0 | 46.9 | 53.4 | 0 | 0 | 79 | 2 |
| 80 | phone31 | Media3 | 0/8 | 289.0 | 374.8 | 469.0 | 260.0 | 88.6 | 143.6 | 0 | 0 | 116 | 3 |
| 80 | phone31 | Hybrid Rust | 0/8 | 235.6 | 302.4 | 336.0 | 180.0 | 100.3 | 227.8 | 0 | 4 | 108 | 5 |
| 80 | phone31 | Direct MediaCodec | 3/8 | 61.0 | 100.1 | 138.7 | 0.0 | 51.5 | 74.9 | 0 | 0 | 52 | 3 |
| 80 | tv31-lowram | Media3 | 0/8 | 307.5 | 349.8 | 383.0 | 260.0 | 53.8 | 146.2 | 0 | 2 | 77 | 3 |
| 80 | tv31-lowram | Hybrid Rust | 0/8 | 130.3 | 178.1 | 209.1 | 80.0 | 51.8 | 116.2 | 0 | 0 | 50 | 0 |
| 80 | tv31-lowram | Direct MediaCodec | 5/8 | 45.9 | 84.4 | 120.0 | 0.0 | 49.7 | 63.6 | 0 | 0 | 33 | 1 |
| 80 | tv31-standard | Media3 | 0/8 | 311.2 | 360.2 | 395.1 | 280.0 | 63.8 | 78.2 | 0 | 1 | 100 | 3 |
| 80 | tv31-standard | Hybrid Rust | 0/8 | 128.9 | 149.2 | 231.0 | 80.0 | 67.5 | 104.8 | 0 | 2 | 63 | 3 |
| 80 | tv31-standard | Direct MediaCodec | 5/8 | 57.1 | 80.6 | 112.6 | 0.0 | 52.2 | 88.3 | 0 | 0 | 39 | 1 |

¹ Media3 buffering callbacks apply to A and B. The zero field on C is uninstrumented for this counter.

## Scope of the stop

Only the compressed-local feasibility stage was run on the three new paths. The prepared reveal control comes from #149. A nominated warm feed, real cold request, live composition, protected playback, physical phone and TV, soak and Cast routes remain unqualified. There is no reason to expand this implementation to those stages when the local no-network case already fails at the measured spacing. Reopen only with evidence of a new independently usable source interval, a pre-decoded already moving camera budget, or a materially different mechanism. Classify a prepared reveal separately. Do not promise a universal fresh-add time from it.
