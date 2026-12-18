# A3.1 · S22 Ultra · APK 1.0.2448

GitHub Actions #1224, signed run 49846462821, artifact 17024515062. The APK digest matched the clear Abu Dhabi export 653234675. Both ZIPs passed integrity checks. Publication, completion, notification (341.447 s of 600 s) and zero-observed teardown passed. The ledger stores the digests. Raw logs remain private.

## Where it failed

All 52 actions reached READY. The phone and independent verifier agreed on 16/17 and 11/12 verified camera changes. Neither round qualified. No thresholds, prior results or signed receipts have been changed.

* Action ID 653234675:29, after rewind. Audio recovered in 153 ms. Last recorded baseline was 85.831 ms before dispatch. Maximum advancing interval was 110.123 ms, over 100 ms. The actual layout boundary measured 24.489 ms. The observer detached during journal I/O and state capture. This gap in coverage can inflate the interval. Missing samples cannot be reconstructed, so an actual stall remains possible.
* Action ID 653234675:39, after the four-feed 1080 → 540 → original quality sequence. Three retained views lacked prior frame evidence. The programme position-start count rose 8 → 9 during replacement while pauses, flushes, underruns and sink errors stayed flat and bytes and position advanced. The same delayed callback occurred in run 647155113. In 642310369, 637654952 and 650869656 the counter was already 9 before replacement. This supports an attribution race. It cannot establish audible continuity.
* Both rewind baselines were present (153 and 263 ms). Neither reproduced the prior post-rewind audio failure. This is limited to the two observed cases.

## Repair and verification

Keep the frame observer attached through journal writes and snapshot collection. Allow up to 500 ms for advancing baseline submissions before dispatch and detach on cancellation. Preserve real gaps across dispatch. Require sink progress on each quality leg and a fresh start after each flush, bounded at two seconds per leg. Record separate change and restore receipts. Unverified setup leaves exact quality unqualified. Preserve rewind evidence in compact resume records. Regression cases include a genuine 110 ms gap, omitted journal frames, delayed audio starts, stalled sinks and provider retry advice.

## Other findings and stop conditions

* Six earlier pair receipts stay separate. Both current metadata arms saw 28 missing lifetimes each. Candidate index recorded 36 misses, zero hits and zero fallbacks. Controlled native storage and read passed. The provider comparison remains open. Exclude a confirmed provider block from immediate retry advice. Revisit with eligible responses. Do not invent freshness or promote the fixture.
* Rapid recovery was 1708 and 1625 ms against 800 ms. Median added-window first submission was 5657.026 ms across 35 observations. The benchmark repair does not speed playback.
* Across 60,479 log positions (29,547 distinct lines), 528 zero-wait queue refusals, 2,061 producer slot warnings, ten dead-thread posts and one retrograde timestamp line warrant investigation. No measured action reported a timed dequeue. The network snapshot showed 1,621 complete, one partial, 76 interrupted, 26 cancelled and one outstanding request. No terminal startup failure, fatal exception or ANR marker found. Zero terminal registries do not resolve callback ordering.
* Source and package authority checks passed. Native map and tower consumption were observed 22 and 19 times. Seek remained reference-only. Physical input, acoustic output, scanout, TV, protected playback, sustained Imola, matched HUD resource windows and migration completion are unproven. A3.1 remains open. Media3 stays active and A3.1-09 stays on hold.

Local verification passed 82 Android JVM tests, 841 host tests with five skips and ledger history validation after resolving temporary disk exhaustion. Offline verification of saved runs 637654952, 642310369, 647155113, 650869656 and 653234675 returned 21, 29, 26, 27 and 27 verified windows out of 29 respectively. Historical replay cannot qualify the patched APK.
