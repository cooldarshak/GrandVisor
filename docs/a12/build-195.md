# Build 195 phone replay

The two rotated files contain 41 selection results. Thirty-four recorded a submitted moving pair and seven were superseded. All frame scopes were TextureView swap submissions, which give a lower bound on display latency. The run covers local clear phone replay only.

## Runner

The E3 warm-process reopen reported ready at 4,207 ms and advancing video and audio at 4,225 ms. The first scripted picker addition was initiated about 91 ms later, at a programme position of 245 ms. The first sampled output break arrived during that edit, and a second followed. The runner recorded CONTINUITY_BREAK before the selection receipt arrived. The later receipt showed a 109.77 ms maximum observed EGL gap, one video decoder at both ends, unchanged player and programme, and zero audio underruns. Neither uninterrupted presentation nor an audible dropout can be established. No E1, E2, E4, E5 or E6 outcome was captured.

## Fresh network additions

Cumulative milliseconds from choice or detection through the second advancing submission, rounded to the nearest millisecond. Cold means the app recorded a cold master chain and unseen body in that epoch. This cannot rule out a previously used connection or prior request outside that epoch. The picker group includes the scripted trial. Most later selections occurred outside the A12 runner.

| Edit | Controller | Cold | Video read | Dispatch | First byte | Second submission |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| 2 | PICKER | Yes | 1921 | 1921 | 2375 | 3506 |
| 4 | PICKER | Yes | 543 | 543 | 1107 | 4419 |
| 5 | PICKER | No | 2306 | 2326 | 2838 | 4203 |
| 6 | PICKER | Yes | 1496 | 1496 | 1960 | 3280 |
| 7 | PICKER | Yes | 393 | 393 | 859 | 1709 |
| 14 | PICKER | Yes | 1009 | 1009 | 1723 | 3572 |
| 15 | PICKER | Yes | 1395 | 1395 | 1598 | 2233 |
| 18 | PICKER | Yes | 467 | 467 | 1143 | 2271 |
| 19 | PICKER | Yes | 887 | 887 | 1644 | 2132 |
| 23 | PICKER | Yes | 1756 | 1756 | 3061 | 3809 |
| 26 | DIRECTOR | Yes | 2529 | 2529 | 6363 | 12313 |
| 27 | DIRECTOR | Yes | 14639 | 14640 | 15469 | 16031 |
| 28 | DIRECTOR | No | 9995 | 9995 | 10436 | 11925 |
| 29 | DIRECTOR | Yes | 2597 | 2597 | 3103 | 4078 |
| 30 | DIRECTOR | Yes | 2382 | 2382 | 4101 | 5213 |
| 35 | PICKER | No | 946 | 946 | 1106 | 2890 |

Every fresh first byte already missed 700 ms. The 11 picker additions had median 3,280 ms. The five Director additions had median 11,925 ms. The prepared picker observation was 1,443 ms. Fifteen of the sixteen fresh edits met the local continuity observation criteria. All sixteen reported one decoder at both ends with no video decoder lifecycle change or audio underrun.

## Where time went

- In edit 2 the incoming master, playlist and initialization finished at roughly 840, 1,027 and 1,634 ms after trace start. The selected body began much later than the initial choice. After the first body byte, another 1,130 ms passed before the second submission.
- Edit 26 crossed a media boundary during slow reads. The exact join fell back after about 1,201 ms. Both the camera and the programme needed more work. The next two Director edits spent 13,350 and 9,871 ms from detection to trace creation. Starting the clock at Apply would hide these waits.
- The event ledger showed ten driver-event detections and ten distinct submissions, including five already assigned when detected. Three temporarily lost submission markers reappeared within 87 ms. This does not establish that the screen went black. The two predictor events left the ledger at about 60 seconds after detection. Event release and tile removal are different events.
- Thirteen early swaps advanced the media cut by 340–1,840 ms. Nine queue replacements were logged. No progressive probe was admitted in 31 checks. The most common reasons were renderer ownership (11) and preserving unread entry points (7). There were 38 prebuild staging records, one adoption and 15 misses. Staging and queue replacement cannot compensate for a missing first byte.

## Changes to remeasure

Wait for stable setup samples, preserve late receipts and continuity faults, and recover the runner only on the original healthy owner. Keep the same active Director read through assignment until submission under its original lifetime. Permit one small selected camera to overlap initialization under measured spare capacity on eligible archive playback. Count a late TextureView submission as a miss and keep a fast one open. Compare E4 acquisition and E5 admission and reuse with their baselines. Receiver-owned, live and secure cases retain their own capabilities and need separate receipts.

The production scheduler remains unchanged pending physical comparisons. Slow provider delivery, missed boundaries, programme cache pressure and serialized publication remain risks. Verify the next build on the same programme before attributing any gain to these changes.
