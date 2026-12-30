# Build 196 phone replay

## Evidence

The Quick check on the SM-S908E saved 163 planned cases with 166 attempt records. Playback restoration was reported successful. The ledger has 47 failures, 118 open outcomes and one interruption. An attempt can be recorded before admission. A submission is evidence at the application surface. The trace cannot certify physical display or audible continuity.

| Experiment | Started / recorded | Observation |
|---|---:|---|
| E1 resident | 0 / 8 | Six preparation failures left two replacements without an onboard. |
| E2 metadata | 1 / 3 | One deadline miss and two preparation failures. No valid matched E1 comparison. |
| E3 startup | 4 / 5 | Warm process startup took 3,111 ms. Three camera edits missed their limits. No natural Director event was captured. |
| E4 Director | 4 / 11 | Three deadline misses. The pit signal produced no edit. Six events were unavailable. One stale signal was suppressed. |
| E5 layouts | 56 / 90 | Thirty deadline misses, 20 preparation failures, five missing geometry setups and an interruption. Quality changes confirmed only the source. |
| E6 entry phase | 9 / 49 | Eight misses, one submission inside target, seven setup changes, one continuity alarm during setup and 32 unavailable phase windows. |

## Timing

The full log contains 141 selection results, including cleanup, replacements and superseded requests. The A12 report is a subset. Count each intent only once. Among all results with fresh network video and a cold camera, all 14 came from the automated picker. The range from choice to confirmed motion was 945–2,473 ms with median 1,440 ms. One was below one second. None was below 700 ms. The seven inside the A12 report ranged from 1,389 to 2,072 ms. All 14 lacked the master manifest at selection. Independent median delays were 273 ms before read, 383 ms from read to first byte, and 757 ms from first byte to motion. These medians are not additive.

The 623 ms and 637 ms fresh network results used previously encountered cameras. Actual pointer selections took 1,169–2,598 ms from choice. The Director predictor produced a 435 ms prepared result and an 832 ms fresh segment for a known camera. No genuinely cold Director or pointer selection was demonstrated.

All 14 cold records report one video decoder at both boundaries, the same player and programme, audio enabled, no decoder or audio track changes and no recorded underrun. The entire session cannot be certified. Two other edits logged audio track changes and E6 raised a continuity alarm. UI windows logged 4,047 deadline overruns in 7,304 sampled frames. Windows may overlap. This ratio describes selection windows only.

## Follow-up

- Move automatic publication into the outer sweep finalizer. Verify the ZIP before reporting success and keep manual export for retries.
- Let clear archive preparation wait for normal post-seek recovery and recheck all lanes at a common cut. Reject cached or in-flight media for the metadata-only trial.
- Isolate diagnostic Director signals from the real prerace gate. Exercise the regular pit admission callback as well as coverage.
- Use the active video scene for E6. Keep a bounded timing index independent of compressed data lifetime. Sample one clock while settled. Reprobe missing indexes without repeating a full timeout on every unavailable arm.

The fixes require a new device run. A full Qualification run on 196 would multiply the missing setups. It cannot recover this evidence. Protected, TV and receiver playback were absent from this phone trace.
