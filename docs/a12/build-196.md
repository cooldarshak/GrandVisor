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

The full log contains 141 selection results, including cleanup, replacements and superseded requests. The A12 report is a subset. Count each intent only once. The legacy A7 classifier marked 14 fresh network results cold. All came from the automated picker. The range from choice to confirmed motion was 945–2,473 ms with median 1,440 ms. One was below one second. None was below 700 ms. The seven inside the A12 report ranged from 1,389 to 2,072 ms. All 14 lacked the master manifest at selection. Independent median delays were 273 ms before read, 383 ms from read to first byte, and 757 ms from first byte to motion. These medians are not additive.

The 623 ms and 637 ms fresh network results used previously encountered cameras. Actual pointer selections took 1,169–2,598 ms from choice. The Director predictor produced a 435 ms prepared result and an 832 ms fresh segment for a known camera. No genuinely cold Director or pointer selection was demonstrated.

All 14 A7-labelled records report one video decoder at both boundaries, the same player and programme, audio enabled, no decoder or audio track changes and no recorded underrun. The entire session cannot be certified. Two other edits logged audio track changes and E6 raised a continuity alarm. UI windows logged 4,047 deadline overruns in 7,304 sampled frames. Windows may overlap. This ratio describes selection windows only.

## Follow-up

- Move automatic publication into the outer sweep finalizer. Verify the ZIP before reporting success and keep manual export for retries.
- Let clear archive preparation wait for normal post-seek recovery and recheck all lanes at a common cut. Reject cached or in-flight media for the metadata-only trial.
- Isolate diagnostic Director signals from the real prerace gate. Exercise the regular pit admission callback as well as coverage.
- Use the active video scene for E6. Keep a bounded timing index independent of compressed data lifetime. Sample one clock while settled. Reprobe missing indexes without repeating a full timeout on every unavailable arm.

The fixes require a new device run. A full Qualification run on 196 would multiply the missing setups. It cannot recover this evidence. Protected, TV and receiver playback were absent from this phone trace.

## Corrected acquisition classification

The original A7 label allowed the app to consume its own earlier request through a join. A12 excludes joins. Cross-check the incoming lane in the full selection receipts, including references to an early request. The compact 196 ZIP lacks the full lane map.

| Incoming lane | Selection IDs | Best / median / maximum ms |
|---|---|---|
| Full fresh chain without a join or cached input | 30, 36, 37, 47 | 1,423 / 1,642 / 2,072 |
| Joined a transfer, including early requests from the same edit | 29, 33, 35, 77, 78, 79, 87, 88, 89, 90 | 945 / 1,377 / 2,473 |

For the four stricter records the median first video byte was at 823 ms. None finished inside one second. The 945 ms result is a joined request. The 435 ms Director result is prepared. No finding here proves physical display, a new connection or an empty provider cache.

## Matching the decoder trace to the 14 A7-labelled edits

Match selection intent to the armed cut timestamp and that cut's terminal swap. Ten of the fourteen edits showed an earlier picture, seven replaced queued pictures and four used the ordinary boundary. Thirteen had no composed camera group ready within 700 ms. No amount of downstream queue tuning alone would have brought those thirteen groups under target.

| Intent | Choice to requested video byte | Group ready | Queue armed | Codec submission | Motion | Outcome |
|---|---:|---:|---:|---:|---:|---|
| 77 | 511 ms | 660 ms | 684 ms | 889 ms | 945 ms | Six replaced pictures and a 1,360 ms advance in presentation timestamp |
| 88 | 597 ms | 818 ms | 834 ms | 2,421 ms | 2,473 ms | Group 397 was absent at the probe. Group 398 used the ordinary boundary. |

Intent 88 logged a miss without waiting while a transfer for group 397 on the incoming lane finished at 1,104 ms. A matching lane number alone cannot establish eligibility. Observe only a matching, advancing publisher while the fallback is pinned and sufficient renderer, programme buffer and thermal headroom remain. A producer that disappears or changes owner cannot be replaced for this wait. The regular cache-only proof and the renderer's unread boundary remain mandatory. Compare the observedPublisher field on the next clear archive replay. This has no authority over protected or receiver-owned buffers.

The first E5 free overlap attempt followed a successful reorder. The probe changed Snap while the runner compared controls with the user's original Snap preference. Scope the expected value to the owned drag, restore the saved value and reject external changes. E3 now distinguishes owner availability, first video and audio readiness in its export. Source selection reuses URL protocol hints on an individual immutable offer and discards the hint with that offer. These changes do not establish startup or UI performance.
