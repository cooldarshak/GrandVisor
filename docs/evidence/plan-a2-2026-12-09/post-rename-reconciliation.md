# A2 post-rename reconciliation — 2026-12-10

Audit source: `e8207c5a673bdccf8219de292fc0f505802e784f`, feature/architecture-g-rust-stitching. Historical comparison: `12f1647cf0584c3697e6ca98040c2fc26d431e16` (Build 1166). Current package/application ID `app.grandvisor`, no suffix. Current JNI symbols use `Java_app_grandvisor_`; stable library remains libpitwall_g0.so. Historical repository URLs, predecessor IDs, evidence and native library names are not assumed to be active old product branding.

The refreshed [tree inventory](post-rename-tree-inventory.tsv) covers 1,348 tracked files. Git blob comparison: 357 byte-identical, 860 identical after mechanical branding normalization, 115 residual changes, 16 new paths. In production scope (Android main/debug, native, web receiver, macrobenchmark main): 555 files; 61 identical, 427 normalized-identical, 67 residual. This is automated comparison, not manual line review. Residual text includes actual log-tag branding, layout/icon assets, package/URL/control identities; non-brand semantic diffs include Android/test cfg guards in Rust and a whitespace-only metadata lint correction. Do not mistake renamed references or historical paths for new runtime behavior. Remap old annex paths from app/the predecessor project to app/grandvisor; confirm current line positions before edits.

Current regression control: Build 1174 (prior repository actions/runs/48487756770) SUCCESS, new GrandVisor logo, application ID app.grandvisor. Production bytes from Build 1170 (source f8399bd0347de370d91f711028a837a3f558171b); instrumentation/tooling source e8207c5a673bdccf8219de292fc0f505802e784f. Downloaded published APK SHA256 e8f01931f37b8081f082ecb27a2ff97b80ec4b3c244d77a3ff88d4974aa8ef02, exact receipt match. 844 clear actual playback cases, 176 overlap cases, A1 5→1 picture proof on phone and TV. Some profiles have explicit capability fallback; this is not a claim of all experimental profiles activated or physical playback acceptance. A1/U/V physical dispositions remain unqualified; older 1166 metrics are historical, not directly comparable with the new app namespace. Independent APK reuse is verified for instrumentation-only changes; actual A2 production/native changes invalidate it. Do not relabel old device evidence.

## Scoped manual read receipt for first implementation tranche
- A2-01: current Plan A2 full document (172 lines), current publication validator scripts/plan_j_release_gate.py (entire earlier implementation including provenance addition), report from Build 1174 including both APK identities and all 11 fixture cells; actual downloaded APK digest checked. Prior physical control remains separate.
- A2-03/04: OriginRecoveryGate.kt (164 lines), OriginRecoveryDataSource.kt (141 lines), NetworkRetryBudget.kt (136 lines), OriginRecoveryGateTest.kt (159 lines) read in full; OriginRecoveryDataSourceTest.kt first 150 lines examined plus remainder before changes. The gate currently emits generic ConnectException for no-wire admission; NetworkRetryBudget treats these as transient transport errors. Origin admission uses 25ms polling; body progress and close have distinct semantics. Need preserve single probe, cancellation, HTTP response and close-failure ownership. No claim the original physical mobile failure is solely application-caused.
- A2-02 current PlanRBenchmarkQualification and prior A2 infra annex read for existing result qualifications; additional Plan R/V integration review still needed. No promotion of experimental optimization absent matched physical A/A and candidate evidence.

A2-00 remains OPEN globally: all unreviewed lines in the baseline annexes must receive scoped manual review before migration. This reconciled inventory establishes current work denominator; it does not assert full manual audit. Carry A2 checkpoint states separately and do not publish a partially implemented engine as complete.

## Later residual review

Rechecked all non-mechanical textual hunk categories of the historical
production-tree comparison. Visible product labels/log tags and assets are
branding-only. PitWindow lane-estimate type/function and all references were
renamed together; the body is unchanged. Updater asset matching agrees with
official-release workflow's new grandvisor-tv filename. Rust cfg guards in
clear_atlas/engine are Android-or-test only; fresh actual four-ABI links and
full host suite pass. Current producer/consumer log tag names agree. Found
one host evidence regression: historical exported header and atlas tags
were no longer accepted after rename, making prior benchmarks unparseable.
Restore exact historical aliases in host analysis only, preserve individual
version boundaries and all physical gates. No prior app/package branding
is restored in the Android or native production tree. This is residual
semantic reconciliation, not a fresh complete manual line read of all 555
production files; A2-00 remains open.

## Scoped manual receipt — later implementation work

At the later `70b11936` production tree, reviewed the following exact owner boundaries while implementing A2. These are scoped read receipts, not a claim that all remaining tree lines were reviewed.

- Selection/rolling: SelectionTransitionCoordinator.kt (all 78 lines), InstalledClearTileBinding.kt (all 27), NativeSelectionShadowObserver.kt (all 114), ControlSeekBatch.kt (all 38), PlaybackControlEffectPolicy.kt (all 32); AppState.kt installed binding and publication around 120–260, deferred route restore around 2550–2750, batch/finite/rolling/live publication around 4770–5085, 5580–5665, 6260–6505, 6597–6875, add/switch/remove around 7110–7395, 8279–8410, 10805–10915; Viewer.kt retained chrome around 700–790 and scene adoption around 1480–1510. Identified exact rolling cross-swap gap and changed to shared immutable tile/camera ownership; no decoder authorization change.
- Memory: NativeFragmentLease.kt (all public build/adopt/read/retain/close paths, 232 lines), fragment_storage.rs allocation/adoption/publication/release/snapshot and test boundaries (1–145, 268–390, 405–440 and added regression). No speculative ownership change; fixed slot age and actual successful copy receipts only.
- Renderer: PlanJProfileRegistry.kt vectors and validation (1–140), PlanVOverlayComparison.kt schedule, raw summary, matching and renderer qualification (1–288), PlanJRenderScope.kt actual evidence publication around 130–209, OverlaySpriteRenderer.kt surface-generation and actual swap proof around 630–670, 845–916, 985–1087; found literal backend/detail colon mismatch in comparison parser. Added actual per-role proof and independent row/fine pairs.
- Native scheduler and shadow: demand_scheduler.rs scheduler admission/dispatch/epoch and JNI shadow registry; F1HlsFeedCapture.kt source manifest/init, validated cache and reset boundaries (35–125, 1040–1058, 1108–1158, 1294–1318 before insertions); CmafHttpReader.kt 1–120 bounded authorization/extent path. Read actual metadata scope key in PlanRMediaTransport.kt 85–110. Metadata shadow only has actual callable lane evidence; no exact provider deadline/close or native cache claim.
- Timing/Cast: TimingWorkCoordinator.kt ownership, retry and speed request boundaries (1–181), CatalogueGenerationOwner.kt (1–81), OvertakeLiveHistory.kt (1–94), OvertakeSampling.kt (1–202), NativeCircuitProjection.kt (all), TimingOverlayKey.kt (all), CastTimingPublisher.kt around 100–160, 215–290, CastOvertakeWire.kt sample/clear around 35–95, ComposedCaptionOverlay.kt (all), CaptionSupport.kt (all). Existing bounded incremental dirty rows, exact packed Rust histories, shared weak immutable geometry packets and event-driven caption owners already exist. No measured case justifies generic Rust rewrite of them. Found current Cast timing owner guard reused a stale captured snapshot during same-session live-to-replay handoff; compare current published key at worker completion instead. Further caption/overtake allocation optimization requires A2-22 actual stack attribution rather than guesswork.

The remaining module-by-module global manual review stays open; automated normalized-tree evidence and these scoped reads are not a full read receipt.

### Additional current-source ownership review
- Read FeedPlayer.kt 650–751, 1550–1650, 2250–2293, 2410–2593 and 2632–2705; Viewer.kt 1820–1850 and UiSessionModels.kt 1–60. Periodic tile diagnostics may retain a terminal descriptor or retired materialized player. Exact player presence/retirement guards now keep clock and diagnostic reads from dereferencing either; no materialization from observational reads. Added real Robolectric descriptor and terminal materialized-owner checks. The 76a1c246 production snapshot passed 1847 Android JVM tests (no failures/skips), lint and instrument compilation; the subsequent guards and branding require current-source re-verification.
- Read all MetadataIndexShadow.kt, native metadata_index.rs and FiniteArchiveMetadataReuse.kt, plus the complete corresponding Kotlin cache tests. Two delayed proof/receipt identity checks used access-order LinkedHashMap.get, silently refreshing eviction order even though no new lookup occurred. Changed both to a bounded non-touch identity check and added two actual 8-entry eviction regressions. Native shadow still does not own media or change entitlement.
- Branding: inspect BrowseScreens.kt TopBar, ArtPage, SignInScreen and home call, Settings version item, update/crash prompt, local TV receiver and Cast sheet. All app brand headings use a shared transparent banner-derived wordmark with the same custom visor glyph; plain-text status messages and protocol labels retain normal spelling. No new playback path or dependency. The font is used offline to generate raster assets, not loaded at runtime. Source PNGs were visible inline only, so artwork and typography are a close reconstruction rather than original bytes.
- The specialist-agent read-only review stopped at the usage limit before producing complete per-module receipts. This additional review is specifically scoped, not evidence of completion of A2-00.

### Test discovery coverage correction
The immutable local f51e5800 unit/fixture run completed in 7m42s with zero XML failures, and 637 host Python tests passed. The aggregate Gradle XML included twelve zero-duration class discovery records, not executed tests. Four earlier full receipts likewise include eleven such records; each now preserves the original XML totals and separately records actual executed testcase counts and the excluded classes. Root cause: Gradle's robolectric.enabledSdks=36 filtered explicitly annotated API 33/34 suites, despite the default SDK already being 36. Updated test-only allowlist to 33,34,36, preserving the existing default. Latest corrected-suite execution pending; no packaging/release evidence inferred from the old totals.

Corrected host suite at `fd3ae08d`: **1,927 actually executed testcases from 369 classes, zero failures/errors/skips, zero class-discovery placeholder records**, including eight DeferredFeedPlayer cases on API 34/36, nine RemoteFocus cases on API 34, eleven finite metadata cache cases and the actual narrow home-header wordmark test. Instrumentation Kotlin/Java compilation and lint succeeded. The full test-only SDK allowlist is now 33/34/36. This is host verification, not an APK playback or physical screen qualification.

### Resumed audit (after 11:08 UTC)
[Exact source-path receipts](resumed-manual-reviewed-paths.tsv) identify the additional small-file read coverage by Git blob and range. These are not an exhaustive current-tree review. Additional partial reads: PlaybackWorkCoordinator.kt capture retirement/offer/retry/seek/quality/cast paths; AppState.kt terminal close (2924), controller security (1619/3518), terminal feed registry (89/7484), stop presentation (7045 onward), stopAllInternal (10964 onward), radio retirement (10108); CastConnectionService.kt stop and onDestroy; HevcArchiveVodSession.kt programme offers/sidecar loader (55–135), compose admission (1324–1370) and close call sites; F1HlsFeedCapture.kt metadata read adapter and actual parse/init consumption (85–115, 1110–1155, 1295–1345); native demand_scheduler.rs initial scheduler admission plus 300–620 epoch/registry tests; native jni_bridge.rs 2160–2238 native scheduler and index boundary. Found the following concrete issues, implemented fixes instead of inventing migration gains:

- Group shadow queued-cancel incorrectly acknowledged a running producer; corrected state guard and regression. Group/index/metadata transcripts now carry bounded exact scalar commands, sequence, matches, and complete terminal receipt. Actual host Kotlin+JNI replay proves the well-formed transcript, and rejects missing/tampered records. Metadata caller deadline remains unknown; model-only parity is not wire/physical evidence.
- PlaybackLifetime failed-controller query/retirement could strand controller and registered owners. AppState terminal close now independently retires registered active and staged feeds, capture, observer, listeners, radio and updater, preserving first failure. Unavailable controller secure-window query is conservative, never treated as permission for clear output.
- M11 indexed and unordered archive alignment used signed subtraction/absolute value and unchecked offset arithmetic. Checked offset and upper lead, unsigned distance, one allocation-free validation scan; malformed overflow cannot become an unordered valid candidate. Sidecar actual ProgrammeOffer carries immutable URI/caption metadata rather than an owned media buffer; no invented disposer or change to retirement authority.
- A2-35 receipt intervals must meet the sealed minimum duration, and all same-device/same-boot capture windows must be nonoverlapping and monotonic. Phone/TV assignments cannot be substituted across cells. A2-33 startup/PSS screen now verifies exact process exit before cold start and after collection, and compares all three balanced pairs without cherry-picking. None of these tools can qualify actual video presentation without independent physical review.

### Specialist quota-reset review tranche
The reset restored six specialist reviewers. Their exact scope receipts are
now archived under [resumed-specialists](resumed-specialists/). They include
current source ranges, committed fixes, tests, limitations, and remaining
unread ranges. These are substantial additional manual reads, not a claim
of complete 1,460-path line-by-line coverage. The current runtime wiring
and explicit nonshipping Slint decision are documented in
[native-runtime-activation.md](native-runtime-activation.md).

### Final extended module reads (2026-12-10)
Playback reviewer completed the complete 12,385-line AppState snapshot plus
all current changed hunks, and complete FeedPlayer with current deltas.
Media and native reviewers together accounted for all 112 tiled Kotlin
files (97 + 15, with prior immutable full reads reconciled by exact diffs).
HUD reviewer completed the remaining scene/HUD/timing and transport diagnostic
ranges; UI reviewer completed the additional 19 root playback owner files.
See the exact ranges in the six updated specialist receipts. These close
the named A2 module review scopes, not every generated, third-party, test,
or unassigned general-tree line. The independent full-tree claim stays open.

Confirmed final corrections: independent archive capture retirement, exact
account/catalogue lifetime, staged descriptor diagnostic guard, display
capability revalidation and explicit ordinary-vs-transient shared PLAY
classification. Candidate selection failures must not automatically cause a
second playback offer. The exact tests are included in focused qualification.
Further conditional protected-resource retirement, warm-index compaction,
HUD and benchmark recovery findings remain recorded with their evidence limits;
these are not physical performance or production-promotion claims.
