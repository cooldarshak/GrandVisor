# A12.5 review crosswalk and remaining changes

Use [the main plan](../A12.5.md) as the release contract. R indicates a line in GrandVisor-204-manual-review.md, including headings and reconciliation notes. The register assigns review areas, not a new independent certification of 368,158 lines. File stems refer to app/src/main/java/app/grandvisor unless another root is named. Preserve findings phrased as questions as regression cases until reproduced. A source bound is not an observed delay.

## Where every review range goes

| R lines | Primary implementation work | Additional checks here |
|---|---|---|
| 1–26 | [Native and evidence](native-evidence.md) N1, N4 | Session generation, delayed seek and terminal identity in X2 |
| 27–57 | [Receivers](receivers.md) 1–10 | Home and channel lookup in X1 |
| 58–95 | [Camera](camera-pipeline.md) C01–09, [protected and quality](protected-quality.md) 1–5 | Picker, operator intent and startup in X2 |
| 96–133 | [Director and UI](director-ui.md) 1–7, receivers 2–5 | Playback lifecycle, map, PiP and radio in X2–3 |
| 134–162 | Camera C03–09, native N1–2 | Require actual receipts and no reinitialization |
| 163–193 | Protected and quality 6, native N4 | Auth, artwork, search, export and diagnostics in X1–4 |
| 194–245 | Director and UI 1–7, camera C01–03 | Transport and malformed timing in X1–3 |
| 246–282 | Native N4–5 | Keep legacy campaign semantics isolated in X5 |
| 283–325 | Director and UI 4–7, protected and quality 5–6 | Playback offers, settings and persistence in X1–4 |
| 326–345 | Receivers 1–10, Director and UI 5–6 | Surface ownership, capture and receiver-specific tests in X6 |
| 346–408 | Camera C02–09, native N2, protected and quality 2–5 | Corrections in X7 |
| 409–422 | Protected and quality 1–4, native N4 | Journal I/O in X4–5 |
| 423–456 | Native N1–3, camera C05–08 | Probe boundaries and corrections in X5–7 |
| 457–498 | Native N4–5 | Build variants, instrumentation and benchmark controls in X5–6 |
| 499–536 | Director and UI 1–7, native N4–5 | Baseline and rendered assertions in X6–7 |
| 537–577 | Camera C03–09, protected and quality 2–7, receivers 4–8 | Fixture validity in X5–6 |
| 578–606 | Native N4–5 | Script repairs, shard checks and historic reports in X5–6 |
| 607–623 | Native N4–5 | Qualification parser and fixture limitations in X6–7 |

## X1. Catalogue, account and request validity

1. AppState.kt reviewed lines 7494–7548 and 8018–8035, CatalogueGenerationOwner.kt and CatalogueSearchScreen.kt. Calendar and live lookup already overlap. Start each independent home or prior-season job once its own parameters exist. Keep season ordering stable by key. Replace waits for a whole batch of three with up to three workers feeding a bounded completion channel. Cache normalized matches per season and query generation. Emit only changed results. A slow season must not hide a ready result. Cancel on account or query change. Test 3, 1, 2 completion order and a late previous search.
2. Coalesce contentVideo misses only for the same account, entitlement generation, event and presentation context. A departing consumer releases its subscription. Never serve a prior account after logout. Handle a malformed optional camera independently, rejecting malformed mandatory programme data. Keep the verified programme list intact. Validate locale, season rollover and unlisted session probes under cancellation and HTTP 429.
3. BrowseScreens.ArtPage must key derived state to listState and hero dimensions. Use a stable shelf ID, not repeated display titles, for scroll restoration. Stop offscreen mobile hero prefetch. Preserve TV scroll yield. Recreate calendar formatters on timezone or locale change. Test rotating while scrolling, duplicate titles, cleared catalogue and a date crossing midnight.
4. F1TvApi, Auth, LoginRecovery and PlaybackOffers. Keep token renewal single-owner. Overlap read-only configuration with entitlement only if neither mutates the other's session. Keep dependent location after its inputs. Persist and verify migrated credentials privately before deleting legacy data. Test process death between writes. Keep same-URL offers distinct when licence, type, scope or representation differ. Use opaque diagnostic IDs and a safe MultiPlay summary. Test exception and redirect paths for URL, cookie and token leakage. Restrict credential forwarding to approved destinations.
5. DefaultNetworkEpoch should retry failed registration on lifecycle re-entry. Until reliable identity returns, reject cross-epoch reuse. No mobile, Wi-Fi, metered or data-saver feature gates. NetworkRetryBudget and OriginRecoveryGate retain service backoff, including shared outage protection. Distinguish first 1,000–1,750 ms Media3 retry, 250 ms origin cooldown and 2/9 s upper bounds from normal admission. Never reset total time when a candidate retries. Serialize permit acquisition with enqueue in MediaPrerequisiteDispatch. Verify premature EOF against known length in MediaTransport. Count application read, headers and socket events separately.

## X2. Startup, lifecycle and nonstandard entry points

**AppState.kt reviewed lines 248–388, 9212–9893, 12767–14015, 15960–16436, 18590–19910, 23569–23780 and 26380–29284. FeedPlayer.kt 1211–1625, 2257–2386 and 2970–4090.**

1. Capture startup time before user-visible preparation. Record entitlement ready, programme offer, manifest, audio/video init, first usable samples, surface ready, secure licence, audio write, first audible progress and two displayed pictures. Start independent audio and video resolution after their common authorization. Publish optional map, tower, captions, commentary and restored feeds as they become usable. Keep user-selected audio mandatory. A missing optional caption manifest must not hold playback. Measure descriptor-only allocations before lazily creating track selectors and allocators. Release exactly the resources actually created.
2. Before anticipation validate the selected content, duplicate labels, active generation and allowed count. Route Apply, switchFeed, laptop onboardOverCommentary and ordinary Director demand through C01–02. A consumed busy press must visibly queue or decline. Do not run anticipation twice. Verify current and next candidate for TV and Cast. Test Map + wrap and Map + columns where stagePickerArchive previously selected only Featured/Grid/TV. Treat TCL G09 and nonadaptive codecs as capability checks. Never assume same-format reuse proves compressed catch-up support.
3. Replace polling of ranks and car positions during replay startup with a versioned readiness snapshot. Track count deltas on ingestion. Keep a defensive timer on missed notification. Do not repeatedly rescan histories on the UI thread when diagnostics are off. Let timing preparation continue after main starts. A missing sidecar does not veto a valid programme.
4. In PreparedTimelineAwaiter reject an empty required set and complete playerAttached on every refusal, cancellation or retirement. For Media3TimelinePreflight check the actual player after attachment. A timeline-only result cannot certify output. Reject late firstFrameRendered when remotePlaybackSuspended or after source revision changes. Await all outstanding metadata retirements for the same resource only. On repeated release, invoke terminal cleanup exactly once even if a later ancillary release throws. Keep decoder release failure distinct from successful release.
5. Coalesced seeks must carry the intended owner, load and pending handoff generation. Reproduce Google session replacement during a queued seek. Preserve intentional Android handoff. Verify protected buffered seeks with both owners and a stale callback. Rebase the clock after distant rebuild. In PlaybackLifetime.Owner move optional Cast initialization off the first picture path, use its required thread, retry on available lifecycle and recheck retention immediately before a delayed hidden tick.
6. Verify audio focus on radio start, stop, failure, Cast and background return. Restore the real composition owner rather than a descriptor. Do not undo an intervening user mute. On grouped removal clear focus and big-tile references for all departed IDs. Test PiP, detached AVC, main-only return and reordered inputs while an old callback is delayed. Preserve each AVC player's intended lifetime.

## X3. Interaction, announcements and data correctness

Use [Director and UI](director-ui.md) for the primary implementation. Include these boundary fixtures in the same commits.

- Restore Settings.SUGGEST as suggestion only. Keep predictor and confirmed-pass toggles independent. Correct stale 270p sharpening copy against 540p default onboard policy. Do not infer preview availability from Sheets. Handle missing browser on TV in PlanPrompt without trapping focus. Verify these behaviours across process restart and handheld-to-TV handoff.
- Reproduce updateTowerWidth → updateTowerSize with zero width on column and TV layouts. Replace mutual delegation with a shared dimension calculation if reachable. Reject empty canvases and normalize impossible bounds before coerceIn in Arrange.contained and keepOnScreen. Preserve user map offsets per orientation. On 4→5→4 onboards check actual pixels at the common boundary and UI hit boxes, plus tall, very short and split-screen canvases.
- In LiveConnection recover optional subscriptions after failure or disable/enable. Separate disk recording from ordered delivery. Bound handshake time. Repair a journal whose underlying cache file vanished. Retain valid control records around malformed elements, sort by UTC with offsets before reducing flags and bound findGrid iteration to the received time span. Test sparse coordinates, nonfinite input, empty track, retired builders and late events. Do not reveal future race state on replay.
- In FeedPlayer report deltas divided by elapsed time, not a per-second label on arbitrary refreshes. Reject missing sink counters and reset baselines on owner changes. HudPresentationProbe must distinguish query backlog from GL permission or context errors. Test more than eight pending frames and delayed observations without inventing drops.

## X4. Logging, persistence and recovery

- A4SwitchTiming.snapshot, DiagnosticLogs and BenchmarkPublication. Freeze a minimal immutable event under lock. Serialize forecasts, JSON, hashes and export verification on a bounded background worker. Preserve terminal failures and lost-event counts. Do not fall back to synchronous disk writes on the display or codec thread. Exercise a 64 Ki-character trace against the reviewed 256 Ki queue, multibyte text and storage exhaustion.
- In ShizukuDiagnostics separate successful content verification from display-name lookup. Failure to query metadata after publishing must not delete the verified export or retry unredacted. Mark partial traces incomplete. Test failed query, failed close, conflicting content and duplicate completed share. Preserve the manual diagnostics action.
- ReplayCoreCache must publish primary data and invalidate dependent map generation atomically. Do not delete a newer secondary file from an older writer. Recheck playhead coverage before merging preview and full index. Test competing writers, interrupted rename and seek during read.
- In A7SessionEvidence change epoch before incrementing submitted count. In A7PhoneEvidence map incoming sources by actual identities. In AvcHandoffEvidence reset both late and moving counters together. In SelectionPresentationTrace clear advancement on disappearance and PTS regression. Verify reappearance in the same atlas and a late old callback. Do not credit a stale frame to the next attempt.

## X5. Keep historical probes useful without changing their meaning

1. Separate off-path tools from production commits. In PlanA22Campaign, PlanA22Resume and PlanA22Zip store requested capacity separately from maximum, make terminal write single-owner and test partial resumes. In PlanA23ReplayProbeReturn match the journal token before collecting or deleting files. Move AtomicFile load, hashing, persistence and readback away from the activity thread. Test concurrent worker acquisition and process death.
2. Mark PlanA31 pending origins and unfinished selections explicitly. Keep PlanA401's 1,500/3,500/4,500 ms historical policy in its own report. Exclude ProductionBenchmark.coldSelect that pauses the main feed, preloaded A7 clips, PlanV fresh trace IDs, Plan I paused windows and synthetic loopback from cold continuous claims. Require both applicable programme tracks in PlanS and matching endpoint sets in OverlayComparison. Do not rewrite old results.
3. Separate AutoBenchmark binder queries, trace allocation and deep dumps from measured windows. In probe-only native replay reset high-water PTS on seek and reconcile the 32/64 MiB bounds. Label unsupported fixtures explicitly. A7 atlas tools with a missing pool dependency must fail with a useful message or be archived outside mandatory CI. Never restore the removed background pool to make a historical tool pass.
4. Require the exact release ABI and packaged JNI library in the installed candidate. Compare the installed APK digest to the recorded artifact. The app/build.gradle.kts debug/proof library override is insufficient for release. Preserve receiver bundle version, signing verification, device, display mode and full source SHA.

## X6. Verification repairs before accepting results

| Entry point | Exact change to require | Rejection test |
|---|---|---|
| scripts/a11_qualification.py evaluate and scripts/a12_qualification.py assess | Use exact typed booleans and integers. Validate complete exports before yielding any row. Add independent receiver evidence, lane-by-lane cold owner chain, residency at adoption and metadata reuse with a fresh body. Resolve COLD_OWNER_CHAIN, RESIDENCY_AT_ADOPTION and METADATA_REUSE_AND_FRESH_BODY only from positive evidence. | True as a decoder count, missing timestamps, inconsistent remote flag, invalid last part, reversed input order and same run ID on different owners must never qualify. |
| scripts/test_a11_qualification.py and test_a12_qualification.py | Generate matching and conflicting cases across rotated parts. Cross-check Android and Python outcomes. Preserve missing physical evidence even when counts are sufficient. | 100 attempts in three sessions with incomplete continuity stays open. |
| PitwallFrameTimingBenchmark and QueueCheck | Verify the active race, layout and advancing programme before starting. Use real replacement entry points and include later retries. Keep reflection-only paths as synthetic controls. | Login page, first refusal followed by success, wrong tile or unchanged bright area cannot pass. |
| ArchitectureG0/GA/GB, scene and picker instrumentation | Barrier after acquisition before invalidation. Require changed marker at new coordinates and absence at stale location. Add actual main audio and track decoder instance throughout. Use an unexpected untouched lane separately from preloaded picker. | Simulated ACK, silent generated AAC, repeated copies of four cameras and positive mean cadence are insufficient. |
| run_rendernode_instrumentation.sh and run_hud_deep_proof.sh | Fail or mark unsupported when minified proof is required and absent. Reconcile accepted modes, explicit failure matches and expected test inventory. Compare runner footer independently of planned inventory. | Missing mode, skipped shard, matched failure under shell negation and zero executed tests fail. |
| ci_adaptive, ci_resume, ci_workers, emulator_shards | Align case-sensitive schedule keys, including full50-BOTH. Require terminal status per expected shard and branch/ABI-matched reuse. | Earlier worker failure cannot make unrelated missing shards green. |
| Python and shell validators | Replace release-critical bare asserts with explicit exceptions. Verify all video tracks before choosing stream zero. Separate syntax parity, decoded pixels and timeline parity. Match full SurfaceView identity and preserve duplicate timestamp evidence. | Optimized Python, second video track, nested surface name, repeated timestamp and incomplete capture fail deterministically. |

## X7. Corrections to carry into implementation

- R141 corrects the assumption that the foreground pool always has a fixed core size. Measure queue delay at admission before changing pool size.
- R266 rules out the raw plus retained Plan J combination. Do not implement an unreachable compatibility branch.
- R388, R394–395 narrow earlier HEVC concerns. Uniform and independent mixed replay have different limits. Existing rewriting rejects PCM and custom scaling. Confirm transform compatibility and actual selected-slice validation without duplicating checks.
- R430 already verifies native placements and lengths. Caller-owned resource identity is the remaining responsibility. R461 corrects the decision-array alias concern.
- R519 identifies existing Map + wrap edge tests. Keep those tests and add rendered-output coverage. R623 reconciles the two-line running discrepancy using file groups. Resources and workflow YAML were outside that count.
