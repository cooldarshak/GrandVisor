# Build 988 evidence and 989 coding ledger — 2026-12-01

Baseline source: abcdad63c2eaebf7943c63a2ff026a60482a713c. Workflow 46565407214. All mandatory jobs green; JVM-only lane skipped. This is an internal emulator proof, not physical TV/mobile or receiver acceptance.

## Actual raw evidence

122 trials (61 per emulator), artifact IDs 15450606238 (phone), 15449857792 (TV), 15448831927 (APK footprint). Archives downloaded and checked against workflow SHA-256 digests. Run (prior repository actions/runs/46565407214). The figures below are fresh video submissions/s and PSS MiB, not measured physical display FPS.

| 50fps BOTH, 1.5× | 986 | 988 |
|---|---:|---:|
| TV submissions/s | 10.86 | 12.00 |
| TV PSS | 194.49 | 193.10 |
| Phone submissions/s | 7.96 | 7.97 |
| Phone PSS | 203.46 | 199.38 |

TV recovered 10.5%, but 984 was 12.63. Phone 984 was 8.17. 25fps smoke BOTH regressed TV 10.24→9.38 and phone 7.21→6.87. These are separate single-run comparisons, not controlled repeated device benchmarks.

50fps isolated tower 1× direct candidate: TV 17.67→18.56, PSS 149.78→140.09; phone 15.23→16.03, PSS 147.96→138.69. Combined history candidate TV 10.43→11.29, PSS 152.33→147.99; phone 7.70→7.93, PSS 150.35→157.88. No default change. Normal/30Hz/20Hz/sample-only/frozen map 1.5× TV 10.67/9.97/10.80/11.10/11.77; phone 7.83/7.70/7.80/7.56/8.56. Lower refresh does not show convincing benefit; preserve smooth motion. Frozen case retains flag activity.

All four minified Rust libraries matched debug SHA-256. This establishes package contents, not runtime JNI execution.

## Source delivery ledger

| ID | Current source and remaining gates |
|---|---|
| B972-01 | Retained map assets, metadata cursor and cadence variants implemented. No slower default; repeat mode/parity/performance checks remain. |
| B972-02 | Catch-up queue bounded, subscriber callback isolation and recording/lifecycle locks separated; generation-aware retirement. Stress slow IO/reconnect remains; not a dedicated ordered IO actor. |
| B972-03 | Receiver clock coverage tracker includes missing observations and sustained saturation with epoch settling; actual clock alignment and transport stress remain. |
| B972-04 | Retain bounded distant replay previews, select nearest covered and valid checkpoint, fall through corruption. Full cold-seek critical path measurement remains. |
| B972-05 | Direct-row renderer candidate and visible-key caching retained; repeated comparative tests and production choice remain. |
| B972-06 | Validate current media clock on preview read and immediately before publication; reject invalid coordinates and unordered timestamps. Full 100-seek/epoch integration proof remains. |
| B972-07 | Typed clear disk quota refusal; terminate last advertised playlist with ENDLIST, preserve retired URI promises and final playlist grace, cancel grace on explicit stop. Endurance/recovery and receiver tests remain. |
| B972-08 | Separate lock and asynchronous relay retirement; existing generation gates preserved. Physical reconnect/screen-off and controller-only ownership stress remain. |
| B972-09 | Existing protected and clear-baked routes unchanged. Browser timing capability negotiation/geometry/table/motion/actual draw ACK route not complete. No receiver registration/deployment. |
| B972-10 | Existing measured startup stages retained. Checkpoint reuse helps covered replay positions but not proven first-video improvement. No speculative warmup change. |
| B972-11 | Existing callback/latch/EGL-submit correlation retained; physical presentation timestamps and deeper buffer ownership evidence remain. |
| B972-12 | Exact unchanged overlay revision reuse candidate implemented for simple explicitly owned overlays; fresh video still latched, new overlay revisions redrawn. Disabled in production because independently mutable nested RenderNodes can invalidate the assumption. Pixel test added. |
| B972-13 | Bounded origin reservations reset for new observed default network identity. Offline/unknown handled separately. One-probe admission, cancellation/fair recovery and speculative-vs-foreground classification still open. |
| R4-01 | API31 baseline/explicit legacy guard cleanup retained. Wider annotation/reflection/native dispatch audit remains. |
| R4-02 | Both native/RenderNode and GLES alternatives, hybrids and cadence/sampling comparisons implemented. Repeat blocks and complete parity gates remain; no promotion. |
| R4-03 | Existing optional ADPF worker hints, default off. Device capability/thermal evidence needed; no speculative tuning. |
| R4-04 | 50fps source and independent phase/latch/submit metrics retained. Actual 50/60/120Hz display correlation remains. |
| R4-05 | Existing decoder surface ownership/retirement gates retained. Capture revision candidate and asynchronous close; physical protected lifecycle stress remains. |
| R4-06 | Existing bounded allocation ownership, cache budget, disk leases retained. More PSS category attribution and 30-minute lifecycle stress remain. |
| R4-07 | Four ABI package hashes green in 988. New mandatory runtime floor-index JNI call against the actual minified benchmark on API31 phone/TV emulator, last in runner. ARM physical execution still unverified. |
| R4-08 | Mandatory exact-source tests, evidence and device limitations remain separate. New runner negative test verifies minified runtime evidence failure cannot silently pass. |

This batch makes further coding progress, not blanket closure of all 21 items. The most material unfinished coding is browser timing overlays, full shared retry coordination, ordered recording IO actor/slow IO stress, complete presentation/seek/endurance parity testing. No change to F1 login, entitlement, DRM, default renderer, main, or release publication. Physical acceptance unavailable.
