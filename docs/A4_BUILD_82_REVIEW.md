# GrandVisor A4 device review · build 82

The phone export declares GrandVisor 1.0.2636 at `264c47a20df7681ebbef9965c3d24c407c28dc6b` and APK SHA-256 `4a8d747cbe1c3980be54ee0faa5583e347805299a75161ffacc4901afca8bea9`. Both match the [signed workflow](https://github.com/cooldarshak/GrandVisor/actions/runs/51296717380), which passed paired phone and TV emulator verification on attempt 2. The device evidence covers 32,853 raw log lines, the HEVC switching run `1232918339`, and the HUD screen `1233019102` with all four raw windows. Both ran replay `1000010453` at 1× on the phone. The export contains no TV, sustained resource, or external presentation recording.

## Changes from build 81

| Measured result | Build 81 | Build 82 |
|---|---:|---:|
| Scripted HEVC edits meeting revised submission limits | 20/20 | 19/20, one readiness result unverified |
| 4→8 moving layout submission | 3.743 s | 3.781 s |
| 4→8 prerequisite / video reads | 0.729 / 0.747 s | 1.252 / 0.830 s |
| Backward seek interruption | 863 ms | 527 ms, passes the app-side gate |
| Installed hide / reveal moving layout submission | 54.0 / 61.7 ms | 43.3 / 75.1 ms |
| Installed hide / reveal feedback submission | 143.4 / 121.5 ms | 106.1 / 153.7 ms |
| Dedicated picker Apply to moving layout submission | 1.322 s | 1.319 s, no proved prepared cut |
| Source cache hit observations | 260 total, 192 at 64 MiB | 354 total, 282 at 64 MiB |
| Rewind reads supplied by cache / origin | 3 / 3 | 5 / 2 |
| HUD off, CPU / peak sampled process PSS | 148.6% / 776.8 MiB | 140.5% / 768.5 MiB |
| Map only, CPU / peak sampled process PSS | 181.6% / 785.5 MiB | 174.9% / 769.0 MiB |
| Tower only, CPU / peak sampled process PSS | 163.9% / 806.2 MiB | 146.9% / 746.6 MiB |
| Both overlays, CPU / peak sampled process PSS | 189.7% / 816.2 MiB | 176.1% / 791.5 MiB |

The unverified ladder action is the initial 1→2 at 3.106 s. Its readiness class could not be established, so the sample cannot qualify at the cold-edit limit. The first two rapid changes were superseded; the third reached app motion in 133 ms and the final installed projection in 34 ms. The dedicated picker warm job finished with `NO_REUSABLE_ENTRY` before Apply. The later admission rejected its aged scope. Five other picker epochs did stage two-feed candidates, which proves staging occurs under some conditions. The matched pacing pair used the same cut and recorded zero delta in audio underruns; the first pair had mismatched buffers. The sample cannot establish an overall pacing benefit.

The manual map add recorded 306 ms from handler entry to the playback window's feedback commit and 4.56 s to advancing app submission. At intent, the nearest unread candidate still needed incoming media proof. Roughly 2.25 s later the renderer fence had advanced and the selected safe start lay another 2.27 s ahead. The outgoing feed kept submitting frames, and the longest observed app submission gap was 73 ms. A manual tile action submitted motion in 42 ms with an 80 ms feedback commit. The actions took different routes and the trace has no physical touch timestamp. The measured delay on the map route is inside the app's edit pipeline. Collect matched inputs at the same race position and cache state before treating the manual-to-script difference as a regression across the app.

CPU is normalized to one core. The HUD windows ran in a different order from build 81 and OS thermal status was stable within each four-window screen. Both overlays cost 35.6 CPU points over off, versus 41.1 in build 81. The map-only cost above off was 34.4 points, versus 33.1. The tower-only cost decreased from 15.3 to 6.4 points. App video cadence stayed near 50 unique submissions/s. With both overlays, four-feed CPU and PSS still exceeded the 130% and 475 MiB steady targets. Graphics alone reached 319.6 MiB sampled PSS with both overlays. The high off baseline and the map's incremental cost need separate process/thread measurements. The four 12-second windows establish a short screen only.

The paired resource audit classifies the build 81 and 82 screens as `UNMATCHED`. Measured starts differed by up to 33.199 seconds, Android thermal status was 2 on build 81 and 1 on build 82, and overlay order differed. The per-build values above remain valid individual observations.

## Closure by milestone

| Milestone | Established by build 82 | Still required |
|---|---|---|
| **A4-01 · Camera editing** | The backward seek met its app-side budget with zero reported underruns. The bulk 4→8 edit, ten removals and the installed re-add met their revised submission limits. | Physical feedback, motion and sound on touch and TV; a dedicated verified picker cut; an explanation for the slow manual map add across matched trials; verified rapid and UI feedback results. |
| **A4-02 · Lifecycle** | Six graphics owners created and six retired, peak one decoder texture, zero owners left, zero backwards codec PTS in 45 windows, zero invalid client returns and zero dead-handler posts. The final clear archive cleanup retired on the background worker in 9.1 ms after 0.6 ms queued. | 317 native slot warnings remain, 97 overlapping playback in process-log order. Two stale-generation buffers arrived during shutdown. The logs cannot bind those native slots to client indices. Exercise interruption, render-surface changes and exit during a pending cut on both devices. |
| **A4-03 · Network, cache and timing** | Actual cache and rewind reuse. Both timing views reached 22 rows or cars in about 1.01 s on an Abu Dhabi launch. | Real network interruption, recovery body progress and restored playback. Provider scope and expiry changes, plus timing and map checks across the other archive cases. |
| **A4-04 · AVC** | AVC single-decoder remains on hold. | Verify ordinary Media3 multiple-decoder replay separately as a compatibility check. |
| **A4-05 · Rust authority** | 2,853 receipts across 14 operation classes, 44 paired ordinary selection accepts and zero authority findings. | Ten active route receipts remain missing. They cover both archive try-claims, both origin recovery priorities, ordinary cancellation and restoration, and reserve/claim for both quality and commentary. Four additional routes belong to held AVC. |
| **A4-06 · Rendering and input parity** | All four phone HUD cells reconcile with their raw windows. Five app heartbeat stalls were sampled across the export, versus eleven in build 81, and startup logged two 33-frame skips. | Real TV focus and paint, matched map and tower interaction, the geometry suite, and supported renderer comparisons. Investigate the remaining map cost and long frame samples. |
| **A4-07 · CPU, memory and thermals** | Four comparable short-window overlay samples on the same replay. | Steady 1-, 4- and 8-feed windows with app-thread attribution, resource cycling, endurance, retirement baselines, and physically observed output on both devices. |
| **A4-08 · Release and parity** | Signed build identity and paired emulator acceptance. Local verification now covers all active A4 fixture classes and separates held AVC routes. | Full authorized hardware continuity and parity campaigns and independent review of their evidence. |

There is no full milestone closure from this export. The signed emulator gate, the observed backward seek, the observed cache consumption, and the observed clean app owner retirement can be recorded as passed subchecks. The [physical acceptance checklist](A4_PHYSICAL_ACCEPTANCE.md) specifies the missing observations. The next useful captures are the 60-second resource suite and a short real TV/recovery session covering remote Apply, a pending edit cancellation, and a network interruption followed by playback recovery.

## Follow-up for A4-02, A4-06 and A4-07

Source review identified two redundant checks in the map workload and one lifetime gap. Fallback timing cursors are created when their driver actually needs Kotlin sampling. A touch hit sampler that shares the exact draw timestamp can reuse that result without constructing another native sampling batch. The GLES submission path trusts finite translations from leased pose slots after their asset topology passes its existing admission limit. Other frames still receive coordinate and transform validation. GLES captures now carry their surface revision alongside their raster lease. Resize or reattachment retires queued frames for the previous revision, and old swaps and callbacks cannot qualify the new surface. The signed workflow requires the three corresponding JVM regression cases. The four-window screen did not measure the impact of these changes. Re-run matched steady windows and exercise surface resize and TV resume on the new candidate.
