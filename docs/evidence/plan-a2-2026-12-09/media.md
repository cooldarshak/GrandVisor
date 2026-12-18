# A2 media and transport review — 12f1647c (read-only)

## Scope and evidence constraints

Baseline verified HEAD 12f1647c. Inventory: 110 tiled source files and 48 tracked architecture-g files (158 total); combined tiled + Rust top-level src files 44,749 lines. Root media families inventoried separately below; 85 test filenames matching archive/network/origin/native/CMAF/PlanR/S/V/memory. Counts are inventory, **not claims of full line-by-line inspection**; this is a focused cross-layer ownership/recovery audit supplemented by the exhaustive A1 source review documented in PITWALL_PLAN_A1_REVISION_3_2026-12-09.md. No execution or build claims. Do not interpret host tests as physical display evidence.

The newer reported 8 admission timeouts, 28 load failures, zero warmed entries require raw-lines reconciliation with application version and cancellation categories. Do not substitute the 1162 log: its documented 12 genuine Media3 callbacks, two explicit admission timeouts, 28 buffer episodes, and 56 interrupted sampled requests are different counts. The 1162 groups took 4.446–7.786s for 5.760s media, of which 4.390–7.740s was fetching and 37–55ms composition; 1.5x needs 3.840s/group or faster. CPU parser optimization alone cannot resolve this throughput deficit.

## Recommended changes in dependency order (no source edits)

**M01 — recovery classification and admission ownership, before transport experiments.** OriginRecoveryGate.kt:58–111,130–153; OriginRecoveryDataSource.kt:62–95,96–142; NetworkRetryBudget.kt:18–54,115–end. A1 already releases exact elected probe on first body byte; never reimplement as if absent. Remaining concerns: admission timeout is thrown as ConnectException by gate.acquire before calling upstream and therefore classified as transient by retry policy, manufacturing retry callbacks despite zero wire attempts. Distinguish admission-wait expiration, actual socket/DNS failure, overload, intentional cancellation and native-session cap, and trace request role, generation, queue duration and whether upstream started without token/URL. Zero-byte successful HEAD/known-zero-length body should establish reachability only after correct close or proven empty response; failed close deliberately retains permit. Add bounded explicit retirement diagnostics for failed close, and eventual recovery only on verified ownership termination or real epoch change. Do NOT evict still-live probe or simply raise wait timeout. Replace polling wait with generation-aware wakeups/condition only if controlled contention proves value; safe cancellation must be checked outside locks and bounded deadlines retained. Preserve cooldown, origin count/waiter limits, unknown-network conservatism and speculative exclusion. Tests OriginRecoveryGateTest, OriginRecoveryDataSourceTest, NetworkRetryStaggerTest, DefaultNetworkEpochTest: controlled slow headers then first byte then long tail; empty HEAD; later transport error; concurrent pre-outage failure; cancellation before/after admission; close failure followed by successful retry; epoch flips/reused handle; 429/503 Retry-After; 401/403 and parser exceptions remain original; mandatory retry callback versus no-wire count. Gate: zero manufactured admission failures after positive elected body progress, no stale-generation recovery, no retry storm, no regression in true outage or auth treatment.

**M02 — warm metadata outcome, not a looser cache.** AppState.kt:4145–4237 (attempts budget 2, 4s foreground lead, exact authorized offer, 2.5s warm deadline, memory/network/thermal admission), :4244–4284 (exact promotion, 200ms join), :5086 actual consumption. F1HlsFeedCapture.kt:128–153 requires finite, explicit clear HEVC and exact init; :168–200 actual preparation. FiniteArchiveMetadataReuse.kt:32–59,73–110,134–184,309–324 preserves authorization, bounded TTL, Age, receipts and strict playlist network scope. Zero warm entries may be expected for SCRIPTED_COLD_BASELINE, foreground buffer <4s, noneligible media, missing freshness, changing selection, failed timeout or no offer; log the outcome denominator separately. Add one shared, redacted lifecycle receipt from scheduler through playlist/init store (including reason unsupported, expired, no-store, scope changed, denied, cancelled), exact preparation consumption and request count saved; avoid marking merely cached entry as actual warm win. Test cold vs deliberately warm manual action and exact authorized synthetic fixture using real prepareVod; stale/changed quality/session/position/cache headers must miss; do not use direct scope access as proof of actual consumption. Compare same source and replay position; require at least one qualified exact consumption in designed warm fixture, zero reuse of expired/no-store/wrong epoch. Preserve existing 2.5s/200ms admission until matched evidence justifies change, no speculative unauthorized request or protected-media optimization.

**M03 — mandatory first, remove duplicate work and critical path wait.** HevcArchiveVodSession.kt:269–350 startup ahead; :602–612 separates bounded foreground/prefetch executors; :1015–1043 already schedules following group after transferred prepared lease; :1195–1268 group warming memory and foreground checks. ArchiveBufferPolicy.kt:12–87 exact group single flight promotes optional receipt only when group demand joins; close wakes all; :134–219 bounded ref-counted cache. Existing A1 path defers redundant silent ordinary sources only for verified retained host. Preserve and test actual 1→4→5→6 rapid selection, 5→1 fallback, mandatory active source starts before unrelated warm, no stale publish, old-generation retirement, and restore independent ordinary sources on fallback. Record queue-to-open, headers, body-first/last, group lane readiness, cache transfer, decoder and actual visible frame, not just compose. Isolate late source stragglers; use controlled eight-source cap to compare effective measured concurrency without increasing optional concurrency globally. ArchiveNetworkParallelismTest, ArchiveFetchBatchTest, ArchiveFetchOrderTest, ArchiveAheadFetchTest, ArchivePreparedHandoffTest, ArchiveBufferPolicyTest, ArchiveStartupPlaybackAndroidTest plus real HTTP delayed bodies. Direct replay existing forward-buffer policy remains independent; no arbitrary shorter buffers, lower manual quality, faster consumption changes or extra startup group waits. Producer sustained group wall time must be <= media duration/playback speed; at 1.5x 5.760s group <=3.840s, target p95 <3.264s for 15% reserve only on fixture/network capable of supplying required bandwidth. Report incapable networks explicitly rather than fabricate zero buffering.

**M04 — JNI input/output ownership and memory measurement.** engine.rs:226–304 reserves actual/allocation/future commitments; :345–370 bounded submit; :466–567 acquire/read/adopt/release/seek/close. jni_bridge.rs:301–332 copies each Java ByteArray directly into exclusive native destination using GetByteArrayRegion (no extra concatenated Kotlin packet), deletes local refs; :335–350 adopts output Vec into arena given future commitment, :353–381 synchronous region copy / bounded unpublished allocation. NativeFragmentLease.kt:13–41 private direct buffer with shared monitor, :52–66 bounded 32KiB write scratch, :115–175 final lease release or transfer with failure cleanup. fragment_storage.rs:11–25 bounded 64MiB fragments /64MiB arena, max 12 live, 2 idle/8MiB, reuse slack 1MiB; :389–456 arena API. These are already not full JNI round-trips for every output. Do not pass raw pointers or introduce long-lived GetPrimitiveArrayCritical around IO/worker calls; Media3 byte[] contract still needs final copy. Add diagnostic-only counters for actual copied source/output bytes, peak in-use/future-committed/pinned/free native memory and age-at-final-release. Measure direct ByteBuffer absolute bulk read (API compatibility guarded) against existing shared synchronized cursor; only adopt if meaningful latency/allocation gain with concurrent reader tests. NativeClearArchiveBridge/Job, NativeStitchingDeviceBudget, HeapFragmentLease, ArchiveInitializationBacking, MediaMemoryAccounting, Media3MemoryOwners/SourceAllocationLedger, ProcessMemoryDiagnostic: keep explicit budget ownership and no double count. Native arena lease retains until final reader closes even after eviction. Test NativeStitchingFoundationTest, NativeFragmentHeadroomTest, BoundedArchiveFragmentCacheTest, ArchiveInitializationBackingTest, MinifiedNativeRuntimeAndroidTest plus cancellation/generation churn and adoption-refusal parity. No format/validation or protection change. Targets: zero stale handles, exact authorized synthetic clear output and marked-picture motion; no increase in peak PSS vs matched reference; allocation reduction only counted independently of output ownership moved to native; released owners zero / no retained leases after normal or failure shutdown.

**M05 — HTTP provider trial-specific copy hotspot.** media_http.rs:91–103 runs Tokio network future with 20ms Java interruption polling; :121–160 builds scoped client with Android roots, HTTPS only, same-origin redirect, fixed mode, bounded timeout/pool; :264–301 bounded 12 live/reserved, 1.5s admission; :311–341 copies reqwest chunk into pending Vec then copies to scratch; jni_bridge.rs:2042–2061 allocates/fills/zeroes a new Vec per <=64KiB read before final SetByteArrayRegion. For explicitly clear synthetic fixture only first trial replacing per-call heap scratch with bounded per-session reusable scratch (<=64KiB, charged in body owner; zero on retirement and failed calls), or bounded synchronous callback over existing pending slice directly into Java array on initiating JNI thread. Never keep a JNI ref on Tokio worker, never hold global registry lock over network/JNI, do not pin Java GC across network wait. Keep range/remaining/EOF checks, strict max pending 1MiB, cancellation and body owner retirement. Do not replace zeroization/ownership discipline with shared chunk references without qualification; preserve all authorized security and license exclusions. Distinguish Rust cap admission from origin recovery in telemetry. Existing DataSource adapter :149–161 has final array contract and retirement verification; PlanRMediaTransport.kt:364–368 fallback only eligible pre-request admission rejection, never duplicate after wire start. Tests NativePlanRTransportRegression plus actual Android JNI tests for body edge 1/32KiB/64KiB, offset/length, partial reads, cancellation, close race, error and fallback. Compare delivered bytes exactly, bounded session counts and teardown, copied bytes/read, p95 read latency, allocated bytes per MiB; target >= one eliminated intermediate copy or scratch allocation on candidate route with unchanged security/semantics; no default promotion from component gain.

**M06 — HTTP alternatives as experiments not migration.** Cargo.toml Android pinned reqwest 0.13.2 (rustls/http2/http3), Tokio 1.48.0; PlanRMediaTransport.kt:117–149 Standard persistent OkHttp, :163–208 guarded Cronet provider, :215–221 scoped native variant, :309–368 negotiated protocol, source-session and fallback. Upstream reference entry points for verification (no live lookup performed): https://developer.android.com/media/media3/exoplayer/network-stacks ; https://docs.rs/reqwest/0.13.2/reqwest/struct.ClientBuilder.html ; https://square.github.io/okhttp/ ; https://developer.android.com/develop/connectivity/cronet ; https://docs.rs/quinn/latest/quinn/ . Media3 integration supported for OkHttp/Cronet; Reqwest lower-level Rust candidate retains JVM adapter. QUIC migration/0-RTT and actual H3 availability cannot be assumed from requested profile; native stack must not bypass Android CA, VPN/proxy/private DNS, authorization, redirect, range, cache or network epoch safeguards. Compare Standard H2 control, Cronet eligible variant, Reqwest H2, H3 only when actually negotiated; include fallback/unavailable as separate classifications. Use locked Android builds; compare same source segments, quality, device/network profile, speed, feed/HUD state, thermal, cold/warm pools and randomized order; equal denominators, actual protocol, socket/connection counts where known, wire bytes, TTFB, body duration, recovery wait, visible frame, buffer episodes, PSS/CPU/GC. Synthetic impairment suite then controlled physical 1/4/8 feeds, 1x/1.5x, >10min matched active direct, 1→4/4→8/5→1. No winner unless lower end-to-end time or stall tail, same quality, actual presentation/audio continuity, no reliability regression, bounded memory and no security differences. Existing Standard default stays in place.

## Regression gates and sequencing

M01/M02 diagnostics and tests first; M03 real producer and warm integration; M04 clear-only ownership accounting; M05 isolated candidate; M06 physical qualification only after preceding controls. Baseline & candidate report p50/p95/worst with actual independent runs and counts, no pooling different workloads. Cold startup and transition correct first moving picture design target <1s where causally possible; record failures rather than claiming instant. True network outage includes recovery tails: p95/worst no worse than matched baseline, no manufactured no-wire failure after reachability. No loss of manual quality or cadence; exact audio/caption entitlement; no protected-route alteration. Required fixtures cannot be skipped and called passed; native host tests + Android minified ABI + actual Media3 integration + physical renderer proof are separate gates. No APK dispatch/build performed here.

## Full tracked inventory (baseline scope record)
   93 app/src/main/java/app/the predecessor project/tiled/ArchiveAheadFetch.kt
   22 app/src/main/java/app/the predecessor project/tiled/ArchiveAudioSelectionPlan.kt
  612 app/src/main/java/app/the predecessor project/tiled/ArchiveBufferPolicy.kt
   28 app/src/main/java/app/the predecessor project/tiled/ArchiveCaptionSource.kt
  169 app/src/main/java/app/the predecessor project/tiled/ArchiveCompositionStartup.kt
  120 app/src/main/java/app/the predecessor project/tiled/ArchiveDashSegmentSelector.kt
   43 app/src/main/java/app/the predecessor project/tiled/ArchiveFetchBatch.kt
   25 app/src/main/java/app/the predecessor project/tiled/ArchiveFetchOrder.kt
   64 app/src/main/java/app/the predecessor project/tiled/ArchiveInitializationBacking.kt
   25 app/src/main/java/app/the predecessor project/tiled/ArchiveNetworkParallelism.kt
   59 app/src/main/java/app/the predecessor project/tiled/ArchivePreparedHandoff.kt
  168 app/src/main/java/app/the predecessor project/tiled/ArchiveSegmentDelivery.kt
   91 app/src/main/java/app/the predecessor project/tiled/ArchiveSidecarDiscovery.kt
   17 app/src/main/java/app/the predecessor project/tiled/ArchiveTimelineSearch.kt
   23 app/src/main/java/app/the predecessor project/tiled/BoundedChangeLog.kt
   31 app/src/main/java/app/the predecessor project/tiled/CaptureFailure.kt
   38 app/src/main/java/app/the predecessor project/tiled/ClearAtlasCodecIdentity.kt
   56 app/src/main/java/app/the predecessor project/tiled/ClearAtlasFillerAccounting.kt
  254 app/src/main/java/app/the predecessor project/tiled/ClearCmafArchiveComposition.kt
   41 app/src/main/java/app/the predecessor project/tiled/ClearCompactAtlasTrial.kt
  112 app/src/main/java/app/the predecessor project/tiled/ClearCompositionCertificates.kt
   10 app/src/main/java/app/the predecessor project/tiled/ClearMediaDigest.kt
 1576 app/src/main/java/app/the predecessor project/tiled/CmafBoxInspector.kt
  315 app/src/main/java/app/the predecessor project/tiled/CmafHttpReader.kt
  188 app/src/main/java/app/the predecessor project/tiled/CmafMetadataInspectingDataSource.kt
   73 app/src/main/java/app/the predecessor project/tiled/CmafStreamingFraming.kt
  234 app/src/main/java/app/the predecessor project/tiled/DirectFiniteArchiveTap.kt
   18 app/src/main/java/app/the predecessor project/tiled/ExactNumberCompat.kt
  123 app/src/main/java/app/the predecessor project/tiled/F1ArchiveFeedCapture.kt
  831 app/src/main/java/app/the predecessor project/tiled/F1DashFeedCapture.kt
 1327 app/src/main/java/app/the predecessor project/tiled/F1HlsFeedCapture.kt
  327 app/src/main/java/app/the predecessor project/tiled/FiniteArchiveMetadataReuse.kt
   61 app/src/main/java/app/the predecessor project/tiled/GrowingHlsClock.kt
   99 app/src/main/java/app/the predecessor project/tiled/HeapFragmentLease.kt
  196 app/src/main/java/app/the predecessor project/tiled/Hev1InbandParameterSetRecovery.kt
  267 app/src/main/java/app/the predecessor project/tiled/HevcAccessUnitInspector.kt
   51 app/src/main/java/app/the predecessor project/tiled/HevcArchiveAtlasPlan.kt
  119 app/src/main/java/app/the predecessor project/tiled/HevcArchiveDecoderCapability.kt
   56 app/src/main/java/app/the predecessor project/tiled/HevcArchiveRenditionPlan.kt
 2368 app/src/main/java/app/the predecessor project/tiled/HevcArchiveVodSession.kt
   18 app/src/main/java/app/the predecessor project/tiled/HevcAtlasAreaEvidence.kt
  195 app/src/main/java/app/the predecessor project/tiled/HevcBitstream.kt
  255 app/src/main/java/app/the predecessor project/tiled/HevcClearCmafFragmentWriter.kt
  791 app/src/main/java/app/the predecessor project/tiled/HevcClearCmafGridComposer.kt
  334 app/src/main/java/app/the predecessor project/tiled/HevcClearCmafInitSegmentWriter.kt
  187 app/src/main/java/app/the predecessor project/tiled/HevcComposedDashPackageBuilder.kt
  173 app/src/main/java/app/the predecessor project/tiled/HevcComposedPlayback.kt
   75 app/src/main/java/app/the predecessor project/tiled/HevcFeedCompatibility.kt
  432 app/src/main/java/app/the predecessor project/tiled/HevcFragmentCompatibility.kt
  220 app/src/main/java/app/the predecessor project/tiled/HevcFragmentSequenceCompatibility.kt
  294 app/src/main/java/app/the predecessor project/tiled/HevcFragmentTimelineAlignment.kt
   35 app/src/main/java/app/the predecessor project/tiled/HevcFrameRate.kt
  277 app/src/main/java/app/the predecessor project/tiled/HevcMixedArchiveAtlasPlan.kt
  506 app/src/main/java/app/the predecessor project/tiled/HevcOutputParameterSetWriter.kt
  135 app/src/main/java/app/the predecessor project/tiled/HevcParameterSetCompatibility.kt
  868 app/src/main/java/app/the predecessor project/tiled/HevcParameterSets.kt
  140 app/src/main/java/app/the predecessor project/tiled/HevcPictureIdentityCompatibility.kt
  546 app/src/main/java/app/the predecessor project/tiled/HevcPictureSequenceAligner.kt
   43 app/src/main/java/app/the predecessor project/tiled/HevcRectangleAreaBound.kt
  647 app/src/main/java/app/the predecessor project/tiled/HevcSliceHeaderParser.kt
  661 app/src/main/java/app/the predecessor project/tiled/HevcSliceHeaderRewriter.kt
  427 app/src/main/java/app/the predecessor project/tiled/HevcSourceCellComposerModel.kt
  271 app/src/main/java/app/the predecessor project/tiled/HevcStreamAlignmentAnalyzer.kt
  213 app/src/main/java/app/the predecessor project/tiled/HevcTileStreamAssembler.kt
  678 app/src/main/java/app/the predecessor project/tiled/HevcTizenGridComposer.kt
   78 app/src/main/java/app/the predecessor project/tiled/HevcUniformArchiveLayout.kt
   41 app/src/main/java/app/the predecessor project/tiled/HlsDiscontinuityBoundaryGate.kt
   17 app/src/main/java/app/the predecessor project/tiled/HlsProgrammeContext.kt
   21 app/src/main/java/app/the predecessor project/tiled/LiveDashSegmentWindow.kt
   29 app/src/main/java/app/the predecessor project/tiled/MediaPressurePolicy.kt
 1197 app/src/main/java/app/the predecessor project/tiled/NativeClearArchiveBridge.kt
  311 app/src/main/java/app/the predecessor project/tiled/NativeClearArchiveJob.kt
   63 app/src/main/java/app/the predecessor project/tiled/NativeClearGeometryCache.kt
   29 app/src/main/java/app/the predecessor project/tiled/NativeClearRecoveryPolicy.kt
  232 app/src/main/java/app/the predecessor project/tiled/NativeFragmentLease.kt
  584 app/src/main/java/app/the predecessor project/tiled/NativeHotPath.java
   17 app/src/main/java/app/the predecessor project/tiled/NativeProgressiveDownload.java
  139 app/src/main/java/app/the predecessor project/tiled/NativeProtectedHeader.kt
  529 app/src/main/java/app/the predecessor project/tiled/NativeProtectedPlan.kt
   93 app/src/main/java/app/the predecessor project/tiled/NativeStitchingDeviceBudget.kt
  421 app/src/main/java/app/the predecessor project/tiled/NativeStitchingEngine.java
   23 app/src/main/java/app/the predecessor project/tiled/NativeStitchingSelection.kt
  248 app/src/main/java/app/the predecessor project/tiled/PlanRRangeReader.kt
   33 app/src/main/java/app/the predecessor project/tiled/PlanSIndependentParts.kt
   35 app/src/main/java/app/the predecessor project/tiled/PlanSPartCapabilityAccumulator.kt
   70 app/src/main/java/app/the predecessor project/tiled/PlanSRapEvidence.kt
  167 app/src/main/java/app/the predecessor project/tiled/PreparedArchivePlaylistStore.kt
  281 app/src/main/java/app/the predecessor project/tiled/ProgressiveCmafLocalRead.kt
   44 app/src/main/java/app/the predecessor project/tiled/ProgressiveFirstFrameEvidence.kt
  466 app/src/main/java/app/the predecessor project/tiled/ProgressiveNetworkCapture.kt
   31 app/src/main/java/app/the predecessor project/tiled/ProgressiveReuseGate.kt
   92 app/src/main/java/app/the predecessor project/tiled/ProtectedCmafSampleGroupCompatibility.kt
  384 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcAccessUnitInspector.kt
  472 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcCmafFragmentWriter.kt
  294 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcCmafInitSegmentWriter.kt
  699 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcCmafSampleExtractor.kt
 2071 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcLiveComposition.kt
  759 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcLiveDashSource.kt
  762 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcPictureComposer.kt
  280 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcSampleComposer.kt
  208 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcSampleLayout.kt
   97 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcSceneGeometry.kt
  231 app/src/main/java/app/the predecessor project/tiled/ProtectedHevcSliceHeaderRewriter.kt
   36 app/src/main/java/app/the predecessor project/tiled/ProtectedOutputHistoryPolicy.kt
   55 app/src/main/java/app/the predecessor project/tiled/ProtectedProgressivePictureCache.kt
   39 app/src/main/java/app/the predecessor project/tiled/ProtectedValueFingerprint.kt
   30 app/src/main/java/app/the predecessor project/tiled/RollingAtlasClock.kt
   21 app/src/main/java/app/the predecessor project/tiled/RollingPublicationVersion.kt
   35 app/src/main/java/app/the predecessor project/tiled/RollingStartupLead.kt
   53 app/src/main/java/app/the predecessor project/tiled/SpeculativeMemoryAdmission.kt
    2 native/architecture-g/.cargo/config.toml
    1 native/architecture-g/.gitignore
 1773 native/architecture-g/Cargo.lock
   19 native/architecture-g/Cargo.toml
    9 native/architecture-g/build.rs
   69 native/architecture-g/cmaf_control.cpp
   47 native/architecture-g/control.cpp
  256 native/architecture-g/examples/m75_atlas_probe.rs
    5 native/architecture-g/rust-toolchain.toml
  137 native/architecture-g/src/annex_b.rs
  403 native/architecture-g/src/atlas_job.rs
   87 native/architecture-g/src/audio_metadata.rs
   45 native/architecture-g/src/bin/baked_ts_fixture.rs
   22 native/architecture-g/src/bin/bench.rs
   35 native/architecture-g/src/bin/cmaf_bench.rs
   52 native/architecture-g/src/bin/feasibility_bench.rs
  951 native/architecture-g/src/bin/gb_clear_grid.rs
   50 native/architecture-g/src/bin/slice_bench.rs
   29 native/architecture-g/src/bin/support/mod.rs
  184 native/architecture-g/src/bmff.rs
  412 native/architecture-g/src/cbcs_metadata.rs
 1073 native/architecture-g/src/clear_atlas.rs
  517 native/architecture-g/src/clear_cmaf.rs
  347 native/architecture-g/src/clear_slice.rs
  192 native/architecture-g/src/cmaf_init.rs
  992 native/architecture-g/src/cmaf_input.rs
  443 native/architecture-g/src/compact_timing.rs
 1125 native/architecture-g/src/engine.rs
  107 native/architecture-g/src/feasibility.rs
 1057 native/architecture-g/src/fragment_storage.rs
  111 native/architecture-g/src/hevc_nal.rs
  507 native/architecture-g/src/hevc_output.rs
  395 native/architecture-g/src/hevc_parameters.rs
  157 native/architecture-g/src/hevc_poc.rs
  403 native/architecture-g/src/hevc_prefix.rs
  232 native/architecture-g/src/hevc_references.rs
  245 native/architecture-g/src/hevc_slice.rs
  579 native/architecture-g/src/hot_path.rs
 2067 native/architecture-g/src/jni_bridge.rs
  215 native/architecture-g/src/lib.rs
  385 native/architecture-g/src/media_http.rs
  164 native/architecture-g/src/overlay_geometry.rs
  138 native/architecture-g/src/progressive_network.rs
  215 native/architecture-g/src/protected_header.rs
  107 native/architecture-g/src/protected_init.rs
  399 native/architecture-g/src/protected_plan.rs
  565 native/architecture-g/src/replay_positions.rs
  221 native/architecture-g/src/ts_mux.rs

Root scope and related tests (inventory; not exhaustive line coverage):
app/src/main/java/app/the predecessor project/ArchiveBufferHold.kt
app/src/main/java/app/the predecessor project/ArchiveCompositionSourcePolicy.kt
app/src/main/java/app/the predecessor project/ArchiveForwardBufferPolicy.kt
app/src/main/java/app/the predecessor project/ArchiveLoadEvidenceThrottle.kt
app/src/main/java/app/the predecessor project/ArchiveMeasuredLoadControl.kt
app/src/main/java/app/the predecessor project/ArchiveSchedulerFactory.kt
app/src/main/java/app/the predecessor project/ComposedCodecBufferFactory.kt
app/src/main/java/app/the predecessor project/ComposedCodecBufferPolicy.kt
app/src/main/java/app/the predecessor project/DefaultNetworkEpoch.kt
app/src/main/java/app/the predecessor project/DirectSourcePreload.kt
app/src/main/java/app/the predecessor project/Media3MemoryOwners.kt
app/src/main/java/app/the predecessor project/Media3SourceAllocationLedger.kt
app/src/main/java/app/the predecessor project/MediaMemoryAccounting.kt
app/src/main/java/app/the predecessor project/MediaRequestRole.kt
app/src/main/java/app/the predecessor project/NativePlanRHttp.java
app/src/main/java/app/the predecessor project/NativePlanRMediaSource.kt
app/src/main/java/app/the predecessor project/NetworkBandwidthEvidence.kt
app/src/main/java/app/the predecessor project/NetworkRetryBudget.kt
app/src/main/java/app/the predecessor project/OptionalGroupReceipt.kt
app/src/main/java/app/the predecessor project/OriginRecoveryDataSource.kt
app/src/main/java/app/the predecessor project/OriginRecoveryGate.kt
app/src/main/java/app/the predecessor project/PitwallPlayerMemoryPolicy.kt
app/src/main/java/app/the predecessor project/PlanRBenchmarkQualification.kt
app/src/main/java/app/the predecessor project/PlanRBenchmarkRequest.kt
app/src/main/java/app/the predecessor project/PlanRCronetGuard.java
app/src/main/java/app/the predecessor project/PlanRMediaTransport.kt
app/src/main/java/app/the predecessor project/PlanRNativeFallbackPolicy.kt
app/src/main/java/app/the predecessor project/PlanROverlayEvidence.kt
app/src/main/java/app/the predecessor project/PlanRProductionBenchmark.kt
app/src/main/java/app/the predecessor project/PlanRProductionProfile.kt
app/src/main/java/app/the predecessor project/PlanRQualityScenario.kt
app/src/main/java/app/the predecessor project/PlanRScenarioSchedule.kt
app/src/main/java/app/the predecessor project/PlanRWindowFrameAccumulator.kt
app/src/main/java/app/the predecessor project/PlanSConnectionEvents.kt
app/src/main/java/app/the predecessor project/PlanSNetworkRecoveryTracker.kt
app/src/main/java/app/the predecessor project/PlanSProgrammeEvidence.kt
app/src/main/java/app/the predecessor project/PlanSProgressiveFault.kt
app/src/main/java/app/the predecessor project/PlanSProgressiveNetwork.kt
app/src/main/java/app/the predecessor project/PlanSTransitionEvidence.kt
app/src/main/java/app/the predecessor project/PlanSVisualEvidence.kt
app/src/main/java/app/the predecessor project/PlanVTransport.kt
app/src/main/java/app/the predecessor project/PlanVTransportAttemptExport.kt
app/src/main/java/app/the predecessor project/PlanVTransportComparison.kt
app/src/main/java/app/the predecessor project/PlanVTransportComparisonResults.kt
app/src/main/java/app/the predecessor project/PlanVTransportPendingExports.kt
app/src/main/java/app/the predecessor project/PlanVTransportSealedAttempt.kt
app/src/main/java/app/the predecessor project/PlaybackBufferEpisodes.kt
app/src/main/java/app/the predecessor project/ProcessMemoryDiagnostic.kt
app/src/main/java/app/the predecessor project/SteadyArchiveFreeTrimPolicy.kt
app/src/androidTest/java/app/the predecessor project/NativePlanRTransportRegression.kt
app/src/androidTest/java/app/the predecessor project/tiled/ArchiveSegmentDeliveryAndroidTest.kt
app/src/androidTest/java/app/the predecessor project/tiled/ArchiveStartupPlaybackAndroidTest.kt
app/src/androidTest/java/app/the predecessor project/tiled/MinifiedNativeProofRunner.kt
app/src/androidTest/java/app/the predecessor project/tiled/MinifiedNativeRuntimeAndroidTest.kt
app/src/androidTest/java/app/the predecessor project/tiled/NativePlanVPrefixDigestAndroidTest.kt
app/src/androidTest/java/app/the predecessor project/tiled/NativePlanVTimingAndroidTest.kt
app/src/test/java/app/the predecessor project/ArchiveCompositionSourcePolicyTest.kt
app/src/test/java/app/the predecessor project/ArchiveForwardBufferPolicyTest.kt
app/src/test/java/app/the predecessor project/ArchiveMeasuredLoadControlMedia3Test.kt
app/src/test/java/app/the predecessor project/ComposedCmafRelayTest.kt
app/src/test/java/app/the predecessor project/DefaultNetworkEpochTest.kt
app/src/test/java/app/the predecessor project/Media3MemoryOwnersTest.kt
app/src/test/java/app/the predecessor project/MediaMemoryAccountingTest.kt
app/src/test/java/app/the predecessor project/NativeStitchingFoundationTest.kt
app/src/test/java/app/the predecessor project/NetworkBandwidthEvidenceTest.kt
app/src/test/java/app/the predecessor project/NetworkRetryStaggerTest.kt
app/src/test/java/app/the predecessor project/OriginRecoveryDataSourceTest.kt
app/src/test/java/app/the predecessor project/OriginRecoveryGateTest.kt
app/src/test/java/app/the predecessor project/PlanRBenchmarkQualificationTest.kt
app/src/test/java/app/the predecessor project/PlanRNativeFallbackPolicyTest.kt
app/src/test/java/app/the predecessor project/PlanROverlayEvidenceTest.kt
app/src/test/java/app/the predecessor project/PlanRProductionProfileTest.kt
app/src/test/java/app/the predecessor project/PlanRQualityScenarioTest.kt
app/src/test/java/app/the predecessor project/PlanRScenarioScheduleTest.kt
app/src/test/java/app/the predecessor project/PlanRWindowFrameAccumulatorTest.kt
app/src/test/java/app/the predecessor project/PlanSConnectionEventsTest.kt
app/src/test/java/app/the predecessor project/PlanSNetworkRecoveryTrackerTest.kt
app/src/test/java/app/the predecessor project/PlanSProgrammeEvidenceTest.kt
app/src/test/java/app/the predecessor project/PlanSProgressiveFaultTest.kt
app/src/test/java/app/the predecessor project/PlanSTransitionEvidenceTest.kt
app/src/test/java/app/the predecessor project/PlanSVisualEvidenceTest.kt
app/src/test/java/app/the predecessor project/PlanVExportWorkerTest.kt
app/src/test/java/app/the predecessor project/PlanVMobileObservationTest.kt
app/src/test/java/app/the predecessor project/PlanVMobileResilienceTest.kt
app/src/test/java/app/the predecessor project/PlanVOverlayComparisonTest.kt
app/src/test/java/app/the predecessor project/PlanVTransportAttemptExportTest.kt
app/src/test/java/app/the predecessor project/PlanVTransportComparisonTest.kt
app/src/test/java/app/the predecessor project/PlanVTransportPendingExportsTest.kt
app/src/test/java/app/the predecessor project/PlanVTransportSealedAttemptTest.kt
app/src/test/java/app/the predecessor project/ProcessMemoryDiagnosticTest.kt
app/src/test/java/app/the predecessor project/SteadyArchiveFreeTrimPolicyTest.kt
app/src/test/java/app/the predecessor project/cast/WebVttCmafReceiverTest.kt
app/src/test/java/app/the predecessor project/cast/local/NativeAudioControlTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchitectureG0ClearCmafTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveAheadFetchTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveAudioSelectionPlanTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveBufferPolicyTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveCompositionStartupTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveDashSegmentSelectorTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveFetchBatchTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveFetchOrderTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveInitializationBackingTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveNetworkParallelismTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchivePreparedHandoffTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveSegmentDeliveryTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveSidecarDiscoveryTest.kt
app/src/test/java/app/the predecessor project/tiled/ArchiveTimelineSearchTest.kt
app/src/test/java/app/the predecessor project/tiled/BoundedArchiveFragmentCacheTest.kt
app/src/test/java/app/the predecessor project/tiled/CmafBoxInspectorTest.kt
app/src/test/java/app/the predecessor project/tiled/CmafHttpReaderTest.kt
app/src/test/java/app/the predecessor project/tiled/CmafMetadataInspectingDataSourceTest.kt
app/src/test/java/app/the predecessor project/tiled/CmafStreamingFramingTest.kt
app/src/test/java/app/the predecessor project/tiled/DirectFiniteArchiveTapTest.kt
app/src/test/java/app/the predecessor project/tiled/FiniteArchiveMetadataReuseTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcArchiveAtlasPlanTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcArchiveRenditionPlanTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcClearCmafFragmentWriterTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcClearCmafGridComposerTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcClearCmafInitSegmentWriterTest.kt
app/src/test/java/app/the predecessor project/tiled/HevcMixedArchiveAtlasPlanTest.kt
app/src/test/java/app/the predecessor project/tiled/NativeClearRecoveryPolicyTest.kt
app/src/test/java/app/the predecessor project/tiled/NativeDiagnosticReadinessTest.kt
app/src/test/java/app/the predecessor project/tiled/NativeFragmentHeadroomTest.kt
app/src/test/java/app/the predecessor project/tiled/NativePlanVGeometryTest.kt
app/src/test/java/app/the predecessor project/tiled/OwnedArchiveInitializationsTest.kt
app/src/test/java/app/the predecessor project/tiled/PlanRRangeReaderTest.kt
app/src/test/java/app/the predecessor project/tiled/PlanSIndependentPartsTest.kt
app/src/test/java/app/the predecessor project/tiled/PlanSPartCapabilityAccumulatorTest.kt
app/src/test/java/app/the predecessor project/tiled/PlanSRapEvidenceTest.kt
app/src/test/java/app/the predecessor project/tiled/PreparedArchivePlaylistStoreTest.kt
app/src/test/java/app/the predecessor project/tiled/ProgressiveCmafLocalReadTest.kt
app/src/test/java/app/the predecessor project/tiled/ProtectedCmafSampleGroupCompatibilityTest.kt
app/src/test/java/app/the predecessor project/tiled/ProtectedHevcCmafInitSegmentWriterTest.kt
app/src/test/java/app/the predecessor project/tiled/SpeculativeMemoryAdmissionTest.kt

## Second-pass concrete implementation amendments — read from baseline, not in-flight namespace rename

**M07 — startup ahead promotion and ownership.** HevcArchiveVodSession.kt:284–305 transfers ownership by two separate accounting mutations; MediaMemoryAccounting.kt:74–86 already provides atomic transfer. Use existing transfer primitive for exact sourceOwner byte amount, then mark moved and close reservation. :337–351 launches ahead fetch without OptionalGroupReceipt, while :1290–1314 only promotes warmTask; :1868–1876 determines speculative by warmPromoted, so after foreground joins ahead work, queued source opens still appear optional. :1365 waits the entire remaining deadline for ahead work, leaving no time for independent mandatory fallback if the speculative producer stalls. Give ArchiveAheadFetch.kt:15–19 an exact owned receipt, promote only when its exact number+epoch joins, expose this receipt to not-yet-open calls without altering already-started requests, seal after actual worker retirement. Preserve single-flight no duplicate loads, full shared deadline, fallback only if predecessor cancelled/retired; use measured progress to bound time spent joining optional work, not arbitrary short timeout. Add tests for 8-feed queued delayed bodies with exact join, wrong epoch/candidate, optional denial followed by mandatory progress, stalled producer and cancellation. Gate: no newly opened exact-demand source classified speculative, no duplicate wire request after cancellation, source ownership/accounting stable through transfer.

**M08 — real retirement, not Future completion.** HevcArchiveVodSession.kt:2036–2051 handles normal Exceptions with aborted flag, batch.cancel(), capture close and then retained cleanup; if capture.close() throws cleanup is skipped, and Error can bypass this whole catch. Use ArchiveRetirementSteps (:159–169 ArchiveCompositionStartup.kt) preserving primary Throwable while independently canceling, closing capture and releasing previously published bytes/proofs; never wipe active worker's array. :2114–2167 shutdownNow is not a termination barrier; existing closed/epoch checks suppress stale publications but cannot prove active transport/worker gone. Distinguish pending and verified retirement with bounded async terminal accounting (not main-thread join); if worker unresponsive, gate reports incomplete and pending owner stays charged. :2115–2118 preparedHandoff.clear() should be independent of releaseOwner even if cleanup throws. ArchiveAheadFetch.kt:56–68 likewise detaches/cancels before producer actually retires: count actual retired vs requested; no new same-lane speculative publication while old worker hasn't retired. ArchiveFetchBatch.kt:17–42 caller currently retains successful outputs under separate lock; don't change to Future.cancel owning/zeroing returned arrays. Add injected failing close and cancellation-after-start with latches; exact 0 remaining owners, retired bytes, producer tasks after bounded test deadline and no stale callback. Preserve all actual media checks.

**M09 — distinguish Standard cancellation / provider retirement.** PlanRMediaTransport.kt:121–126 builds EventListener.NONE when marker.connections null; :298 sets connections only on a trial. So Standard callFailed cancellation attribution never sets callCancelled even though diagnostics report INTERRUPTED_IO; add minimal sanitized call lifecycle observer for Standard (connection timing optional, no raw URL/token), actual callCanceled flag and task cancellation separate from socket failure. :431–451 drops nonnative source/provider after a failed close; outer OriginRecoveryDataSource closes again, may observe null upstream and incorrectly mark unreachable owner retired. Ensure real retirement verification or explicitly unverified terminal state for every adapter; retain owner for permitted close retry, no new probe overlap with known-live unknown owner, no global deadlock when retirement unconfirmed. :208–239 creates a separate Cronet shutdown thread per retiring engine, does not track completed shutdown or failure, new provider can publish before old shutdown. Introduce bounded lifecycle recorder / serialized retirement runner for diagnostic replacements, await verified terminal shutdown off UI before next comparison; provider unavailable/incomplete if cannot verify. Preserve process callback executor and reader count; no forced shutdown of active requests. :398–408 captures HTTP response class unchanged. TransportProtocolDiagnostics.kt:21–27 names all H2 “H2_FALLBACK” even without requested H3; preserve actual ALPN, split native H2 and actual fallback explicitly. PlanRNativeFallbackPolicy.kt:1–16 refuses ambiguous simultaneous decoder owners; keep this fallback behavior. Tests NativePlanRTransportRegression, PlanRBenchmarkQualificationTest, PlanVTransportComparisonTest, OriginRecoveryDataSourceTest: Standard real cancellation/normal read timeout, failed close/retry, multiple rapid provider trial replacement, no mislabeled fallback or lost retirement. Gate: cancellation not counted as genuine network outage, no failed close reported as verified, no transport comparison begun with pending old provider; no increased default-route latency.

**M10 — accounting and evidence accuracy.** Engine.rs:149–163,286–301 already has copied_input/output and native payload allocation/capacity counters; use these existing counters (my M04 suggested adding counters; amend to sample existing base and only add per-owner terminal ages / missing staging copies). Media3MemoryOwners.kt:61–99 preserves pending allocator strong ownership until actual block return, but :72–75 drops an empty allocator even if playerReleased false, only cumulative error remains; report process player ownership separately, do not equate empty blocks with successfully retired decoder. :31–51 obtains owner snapshot and queries allocators outside owner monitor, not atomic across allocators: label sampled aggregate and use terminal snapshot after verified quiescence. Media3SourceAllocationLedger.kt:29–55 atomic per-kind capacities and on-empty listener; not track sample bytes, no extra pool. ArchiveBufferHold.kt:11–23 qualified byte cap remains soft with time floor; ArchiveMeasuredLoadControl.kt:83–128 delegates default first, recent rebuffer restores default, scheduler/producer qualifies exact forward hold; ArchiveSchedulerFactory.kt:34–74 public selected child observer. Do not lower archive lead or default reserve to reduce baseline MiB. NetworkBandwidthEvidence.kt:25–31 cross-route samples dropped; never infer source bandwidth solely from active-network validation. PlanSNetworkRecoveryTracker.kt:27–75 records only observed playhead and validation; add real new-epoch delivered bytes and actual correct pictures separately. Existing measures should not be relabelled as display/render proof. Tests Media3MemoryOwnersTest, MediaMemoryAccountingTest, ArchiveMeasuredLoadControlMedia3Test, NetworkBandwidthEvidenceTest, PlanSNetworkRecoveryTrackerTest. Report per-source block capacity and owner inventory separate from PSS, future commitment and codec/GPU external residency, no double counting.

**M11 — finite timeline checked arithmetic and sidecar lifecycle.** ArchiveDashSegmentSelector.kt:18–22 checks adjusted ordering, but addition and signed distance (:46,72,103,110–114) can overflow on pathological timing values. Use checked addition/subtraction and bounded validation so malformed extremes decline rather than produce wrong alignment. Preserve stable duplicate tie handling, monotonic indexed path and existing unordered fallback only for validated data. ArchiveSidecarDiscovery.kt:31–60 publishes within owner lock, deferred sidecars start at playback or explicit await; :82–89 clears pending and cancels root job without proving actual work retired. If T owns resources, explicit dispose callback for loaded but unpublished result (check actual caller type before change), and actual retirement gate/queue evidence, no blocking foreground startup. Test ArchiveDashSegmentSelectorTest extreme timing/duplicate/malformed windows; ArchiveSidecarDiscoveryTest close while load ignores cancellation and release of unpublished resources. ArchiveAudioSelectionPlan.kt:1–22, ArchiveTimelineSearch.kt:1–17 reviewed: preserve exact verified audio alignment and binary search; no optimization needed.

### Exact consecutive baseline intervals actually inspected in second pass

|File (prefix omitted within tiled / root / native src)|Inclusive intervals|
|---|---|
|tiled/ArchiveAheadFetch.kt|1–93|
|tiled/ArchiveFetchBatch.kt|1–43|
|tiled/ArchiveFetchOrder.kt|1–25|
|tiled/ArchiveNetworkParallelism.kt|1–25|
|tiled/ArchivePreparedHandoff.kt|1–59|
|tiled/ArchiveInitializationBacking.kt|1–64|
|tiled/ArchiveSegmentDelivery.kt|1–168|
|tiled/ArchiveCompositionStartup.kt|1–44, 62–169 (45–61 output truncation, not counted)|
|tiled/ArchiveAudioSelectionPlan.kt|1–22|
|tiled/ArchiveDashSegmentSelector.kt|1–120|
|tiled/ArchiveTimelineSearch.kt|1–17|
|tiled/ArchiveSidecarDiscovery.kt|1–91|
|tiled/HevcArchiveVodSession.kt|260–425, 1270–1510, 1855–2070, 2105–2170|
|root/ArchiveBufferHold.kt|1–25|
|root/ArchiveCompositionSourcePolicy.kt|1–73|
|root/ArchiveForwardBufferPolicy.kt|1–242 (tail separately pending)|
|root/ArchiveLoadEvidenceThrottle.kt|1–27|
|root/ArchiveMeasuredLoadControl.kt|1–129|
|root/ArchiveSchedulerFactory.kt|1–75|
|root/NetworkBandwidthEvidence.kt|1–37|
|root/MediaMemoryAccounting.kt|1–118|
|root/Media3MemoryOwners.kt|1–166|
|root/Media3SourceAllocationLedger.kt|1–71|
|root/MediaRequestRole.kt|1–17|
|root/OptionalGroupReceipt.kt|1–15|
|root/PlanRMediaTransport.kt|1–478|
|root/NativePlanRMediaSource.kt|1–165|
|root/NativePlanRHttp.java|1–17|
|root/PlanRCronetGuard.java|1–60|
|root/PlanRNativeFallbackPolicy.kt|1–16|
|root/PlanSNetworkRecoveryTracker.kt|1–75|
|root/PlanSProgressiveNetwork.kt|1–27|
|root/NetworkRetryBudget.kt|1–136|
|root/TransportProtocolDiagnostics.kt|1–31|
|native/progressive_network.rs|1–138|
|native/engine.rs|1–466|

Additional first-pass consecutive segments retained in M01–M06: root OriginRecoveryDataSource entire, OriginRecoveryGate entire, DefaultNetworkEpoch 1–87; tiled FiniteArchiveMetadataReuse 1–220, CmafHttpReader 1–200, NativeFragmentLease 1–180, F1HlsFeedCapture 120–200, ArchiveBufferPolicy 1–220; native media_http 80–170/218–355 and JNI bridge 289–385/2010–2067. Root AppState 4145–4288 reviewed within picker lane. **Remaining inventory not independently fully read in these passes**; do not mark comprehensive source review complete merely because A1 historically covered it or because filenames/line counts have been enumerated.
