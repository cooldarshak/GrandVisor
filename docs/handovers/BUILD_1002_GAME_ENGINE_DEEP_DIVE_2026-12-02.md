# Build 1002 follow-up: game-engine evidence and runtime corrections

Build 1001 run 46789929037, artifact 15563936750. 378 retained screening trial rows (both guests, 25/50 source, including incomplete raw runs). Build 1002 run 46797503784 failed three fake-adb host tests before Gradle, due to missing evidence markers introduced in Build 1002. No fresh runtime result.

## Actual 50 FPS TV map-only atlas trial data

| strategy | submissions/s 1x | PSS MiB | draw calls | uploads | swaps |
|---|---:|---:|---:|---:|---:|
| original GLES | 8.3 | 207.4 | 26302 | 180 | 592 |
| atlas | 9.7 | 193.8 | 688 | 225 | 688 |
| atlas + instancing | 10.4 | 200.2 | 639 | 268 | 639 |

Draw calls per swap fell from 44.43 to 1; no claim of physical 50 FPS. Atlas+instancing active 639/639. All 8 atlas damage trials (2 profiles x 2 frame rates x 2 scopes) had damagedFrames=0. On TV map-only atlas raw marker requested but rawViews=0; complete raw runs not validated. Swappy active on its tested swaps, but is a pacing feature, not evidence of faster GPU execution.

## Tower-only 50 FPS TV results

| strategy | 1x submissions/s | PSS MiB | uploads | swaps |
|---|---:|---:|---:|---:|
| individual textures | 10.5 | 211.6 | 88 | 286 |
| standard atlas | 11.9 | 270.3 | 5590 | 297 |
| fine-region atlas | 13.6 | 208.0 | 1245 | 311 |

Normal atlas uploads 18.82 per swap; fine 4.00 per swap. ~77.7% fewer uploads, 62.3 MiB lower terminal PSS, provisional 14% more submissions vs atlas. Fine pixel parity failed Android 16 and cannot be promoted. Fine tile correction renders original full base painter in disjoint tiles including background, avoiding non-associative alpha rounding. Fractional scale has conservative invalidation and expanded strict pixel tests.

## Base renderer matrix is NOT combined engine proof
Full50 TRACK BOTH TV: Compose 7.9/194.0 MiB, Compose-map/Native-tower 12.2/196.4, Native-map/Compose-tower 11.7/203.3, Native/Native 12.3/216.9, base GLES/GLES 9.9/231.5. These are single ordered trials. OFF 20.1/179.0 on separate shard, not matched control. Phone OFF 11.0/168.3, BOTH 7.0/200.9, 7.3/206.8, 7.9/218.4, 8.2/206.4, 7.8/221.0. Graphics PSS zero/unavailable is not actual zero graphics memory. SwiftShader software rendering and software video decoding compete for CPU. Window FrameMetrics do not measure independent HUD surface presentation. No engine winner, physical device result or B972 improvement established.

## Remaining verification and evidence
Build 1002 fixes API31 attachment, raw metrics, archive fixture, cast reconnect, minified runner and exact window synchronization are still uncompiled/unverified. Build 1003 adds fake-adb hardware/emulator markers and negative evidence tests; emulator capability acceptance stays explicit and physical default strict. Cast fresh-capture timeout receives per-producer readiness state without changing timeout, no confirmed root cause yet. No renderer promoted. Keep exact pixel tolerance, both 25/50 source rates, all scopes, both playback speeds, two complete cycles, 100 seeks and ten-minute stress. Compare active atlas+instancing+fine regions in matched combined workloads before considering additional GPU work. Need physical Qualcomm and TCL measurements with actual video/overlay presentation, PSS, memory and thermal state.

Sources: Android GPU optimization https://developer.android.com/games/optimize/optimization-tips ; Android rendering https://developer.android.com/topic/performance/issues/render ; texture optimization https://developer.android.com/games/optimize/textures ; emulator SwiftShader https://developer.android.com/studio/run/emulator-acceleration ; Android Swappy https://developer.android.com/games/sdk/frame-pacing/ ; Unity profiling https://unity.com/how-to/best-practices-for-profiling-game-performance .

## Matched combined test now implemented
Both existing coord25/coord50 families retain trials 1/2; trial 3 enables atlas+ES3 instancing+fine tower+coordinated sampling together, trial 4 is Native/Native reference, same guest, fixture, scope, source rate, speed phases. The candidate must actually activate atlas and instancing on all swaps and show fine-region and coordinator counters; fallback is not a win. Six counterbalanced direct comparisons are mandatory even if the initial screen shows no gain. Raw and damage remain separate capability tests; Swappy remains an isolated pacing ablation, not silently included or claimed active. Inventory 191→195 per profile, with unchanged existing gates and stress duration. Native reference is not relabelled as an engine candidate.
