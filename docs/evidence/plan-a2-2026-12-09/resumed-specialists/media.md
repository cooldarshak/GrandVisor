# A2-00 specialist media re-audit — resumed 2026-12-10

Scope: Android `app/src/main/java/app/grandvisor/tiled`. Read-only review initially, then parent explicitly authorized the narrow candidate/cache and HTTP ownership corrections; no APK build, CI dispatch or push by this specialist. Baseline snapshots: `4215fae651586f07597889ab5b8094aa51192d89` for the first pass; immutable `4bad843225dc9f8c186bf81a881f9550c4727135` for the resumed pass. No claim of complete 30,044-line tiled package review.

## Exact newly covered whole files and partial ranges

| Commit | File | Manually displayed and reviewed ranges | Unread at that snapshot |
|---|---|---|---|
| 4215fae6 | ArchiveAheadFetch.kt | 1–115 | none |
| 4215fae6 | ArchiveFetchBatch.kt | 1–78 | none |
| 4215fae6 | ArchivePreparedHandoff.kt | 1–59 | none |
| 4215fae6 | HevcArchiveVodSession.kt | 1–2398 | none at baseline; later changed portions reviewed as exact diff |
| 4bad8432 | ArchiveMetadataSchedulerShadow.kt | 1–84 | none |
| 4bad8432 | ArchiveSchedulerShadow.kt | 1–70 | none |
| 4bad8432 | ArchiveModelTrace.kt | 1–30 | none |
| 4bad8432 | MetadataIndexShadow.kt | 1–57 | none |
| 4bad8432 | FiniteArchiveMetadataReuse.kt | 1–390 (including re-read 183–186) | none |
| 4bad8432 | CmafHttpReader.kt | 1–315 | none |
| 4bad8432 | F1HlsFeedCapture.kt | 1–1346 | none |
| 4bad8432 | ProgressiveNetworkCapture.kt | 1–466 (targeted current-tree portions cross-checked) | none |

| 4bad8432 | F1DashFeedCapture.kt | 447–521 targeted current-tree copy | all other ranges |
| 4bad8432 | ProtectedHevcLiveComposition.kt | 838–945 targeted current-tree copy | all other ranges |
| 4bad8432 | Hev1InbandParameterSetRecovery.kt | 50–140 targeted current-tree copy | all other ranges |

Additional exact 4215fae6..4bad8432 diff reviewed for HevcArchiveVodSession: parent already implemented independent retirement steps, atomic startup transfer, and catch Throwable for output/fetch ownership; the prior findings must not be reported as still open. Current read of `MediaMemoryAccounting.kt` in full established weak-owner lifetime tracking. Current cache/native adapter whole-file review and `FiniteArchiveMetadataReuseTest.kt` 1–224; `CmafHttpReaderTest.kt` 1–340; `F1HlsFeedCaptureTest.kt` 1–88 targeted test context. Historical receipts in media.md and post-rename-reconciliation.md remain separate.

## Implemented corrections (new authorized change, not measured physical qualification)

- **Native cache candidate** (`8b33d022` native agent, `47c6baee` Kotlin owner): independent native exact member snapshot and timestamp-bounded hit/miss opcode 5. Owner computes validated generation/auth/network-scope entry, only consumes native 2/3 if exact equality; failure returns the existing Kotlin choice, retires observer, and increments explicit fallback total. Default-off independent mode plus diagnostic recording gate; no reverse migration of real data, authorization, entitlement, protection, raw bytes, warm receipts, TTL, or network scheduling. Native receives opaque ordinals and bounded scalar data only. On late enable a nonempty cache remains on Kotlin until empty (unless continuously observed by an already valid shadow). Added owner-level regressions for native hit/miss, false-hit/false-miss and LinkageError fallback, exact playlist network scope and warm receipt, stale generation, expiry, late enable/default off. Actual JNI model proof is the native specialist's separate host test. No claim of faster cache lookup: equality gate deliberately retains existing work.
- **CMAF read ownership** (`7827b065`): original known-length path caught only Exception and could skip release if decline threw; original unknown-length coalesced buffer was not enrolled before copy; a throw in cleanup could strand other arrays. New identity ledger enrolls every array before callbacks/copy, captures first Throwable and independent cleanup, closes original DataSource best-effort, keeps valid exact returned array, only wipes borrowed clear backing after successful synchronous decline. Uncertain borrower array is the weak accounting owner (no additional strong reference or native memory authority). Existing protected callbacks have no explicit decline acknowledgement and may retain the original array via prefix cursors; retain original backing immutable instead of wiping on failed or trailing-box provisional response; weak charge retires as its real borrower releases. This is conservative ownership accounting, not a new protected prefix protocol. Unmodified full validation and source authorization. Added exact and unknown-length callback Error + decline-throw tests, and updated original protected retention expectations.

## Remaining observations and limits

- Metadata/group schedulers still observe real callable/group lane transitions, not authorize network provider start/cancel; exact provider deadline/retirement and device parity cannot be invented. Default remains off. Group model replay captures actual scalar events and invalidates bounded/incomplete receipts.
- `ArchiveAheadFetch` clears active receipt ahead of actual worker exit; single warmer worker serialization means subsequent warm cannot physically enter until original parent returns. Child source-worker lifetime can persist after interruption; no proof that group reservation matches every lingering child socket. Actual measured ownership in fetch inspection charge is separate. Investigate through explicit worker-exit receipt/hold, not assumed performance regression. Do not introduce real native scheduler authority without qualified exact provider cancellation and deadline evidence.
- Protected prefix opaque callback retirement remains unprovable at CmafHttpReader boundary by design. No changes to protected protocol or full proof; future candidate with explicit owner-acknowledged retirement needs independent validation. Conservative no-wipe on uncertain borrow avoids corrupting live readers but may retain charged memory until actual borrower drops reference.
- No complete line-by-line claim: every tiled file not listed above or prior receipt remains unread in this resumed specialist pass, including large codec/bitstream/inspector/other protected composition and delivery models. A2-00 is not 100% based on these receipts.
- HLS whole-file continuation (361–699, 791–1346) complete. Candidate source read `loadFittingVod` prepared playlists only nonempty for independent quality choices; independent branch rejects instead of retrying alternate rendition, so no claimed stale-selection retry bug. Exact remaining metadata freshness issue: loadInit lines 1319–1320 recreates expiration from now+remaining TTL instead of response's absolute expiry, publishFiniteMetadata lines 78 and 89–90 converts it to relative TTL and rememberInit recomputes current clock after prune. Processing delay can extend upstream freshness; solution use absolute `rememberInitUntil`, cap once and reject stale at insertion. Parent authorized correction, implemented 09b1c703: absolute upstream expiry preserved through loadInit/publication, rememberInitUntil enforces original deadline after prune and cap. Delayed publication, deadline-crossing and zero freshness regressions added.
- HLS caller cleanup lines 1009–1014: earlyGroup.close failure still reaches media wipe; discoveries.forEach can skip later cursor close after first exception. Existing protected-owner retirement protocol left unchanged per parent; reader-level conservative handling does not prove this later group-owner lifecycle.

- Progressive completed Result.close 229–236: native media close throw could skip source-init wipe and borrowed-source reference release; reservation null assignment could be skipped on throwing forecast close. Parent authorized correction committed 6af48d11, independently retire completed owners after detaching fields, never wipe source media (fetch owner alone owns it). Regression verifies throwing reservation propagates once, other owners retire and source media remains intact.
- CMAF static wiring assertions updated at 51c8fff1, preserving exact new callback/retirement ordering checks. Python py_compile and all three affected tests pass. Full wiring module ran 103 tests with four failures unrelated to these hunks (separate agents addressing).
- Targeted immutable `47c6baee` Gradle run `/tmp/a2-cache-candidate-47c6.log` encountered compiler daemon EOF under concurrent heavy compilation; fallback compiler remained active. Parent authorized cancellation to free final combined suite resources; exact own Gradle client, daemon and fallback compiler terminated, exit 143. No claim that new Android JVM regressions have passed yet. Native specialist has real host JNI candidate proof; final Android integrated suite must cover all added tests.

## Additional literal current-tree read receipt, immutable 8c7c37cb (11:52 UTC onward)

Whole-file reads below are consecutive numbered lines, not inferred from grep/inventory. This pass is read-only while final local tests run.

| Path relative to tiled/ | Lines reviewed |
|---|---:|
| ClearMediaDigest.kt | 1–10 |
| ArchiveTimelineSearch.kt | 1–17 |
| HlsProgrammeContext.kt | 1–17 |
| ExactNumberCompat.kt | 1–18 |
| HevcAtlasAreaEvidence.kt | 1–18 |
| LiveDashSegmentWindow.kt | 1–21 |
| RollingPublicationVersion.kt | 1–21 |
| ArchiveAudioSelectionPlan.kt | 1–22 |
| BoundedChangeLog.kt | 1–23 |
| NativeStitchingSelection.kt | 1–23 |
| ArchiveFetchOrder.kt | 1–25 |
| ArchiveNetworkParallelism.kt | 1–25 |
| ArchiveCaptionSource.kt | 1–28 |
| MediaPressurePolicy.kt | 1–29 |
| NativeClearRecoveryPolicy.kt | 1–29 |
| RollingAtlasClock.kt | 1–30 |
| ProgressiveReuseGate.kt | 1–31 |
| PlanSIndependentParts.kt | 1–33 |
| HevcFrameRate.kt | 1–35 |
| PlanSPartCapabilityAccumulator.kt | 1–35 |
| RollingStartupLead.kt | 1–35 |
| ProtectedOutputHistoryPolicy.kt | 1–36 |
| ClearAtlasCodecIdentity.kt | 1–38 |
| ProtectedValueFingerprint.kt | 1–39 |
| ClearCompactAtlasTrial.kt | 1–41 |
| HlsDiscontinuityBoundaryGate.kt | 1–41 |
| HevcRectangleAreaBound.kt | 1–43 |
| ProgressiveFirstFrameEvidence.kt | 1–44 |
| CaptureFailure.kt | 1–49 |
| HevcArchiveAtlasPlan.kt | 1–51 |
| SpeculativeMemoryAdmission.kt | 1–53 |
| ArchiveLaneCandidate.kt | 1–54 |
| ProtectedProgressivePictureCache.kt | 1–55 |
| ClearAtlasFillerAccounting.kt | 1–56 |
| HevcArchiveRenditionPlan.kt | 1–56 |
| GrowingHlsClock.kt | 1–61 |
| NativeClearGeometryCache.kt | 1–63 |
| ArchiveInitializationBacking.kt | 1–64 |
| PlanSRapEvidence.kt | 1–70 |
| CmafStreamingFraming.kt | 1–73 |
| HevcFeedCompatibility.kt | 1–75 |

Medium finding: ProtectedProgressivePictureCache.kt 49–54 closes entries sequentially; a throwing close prevents remaining disposers and clears references. Future protected-owner proof/cleanup should use independent retirement without touching in-flight media. No release blocker from these files, no code edits.
| HevcUniformArchiveLayout.kt | 1–78 |
| NativeStitchingDeviceBudget.kt | 1–93 |
| ProtectedHevcSceneGeometry.kt | 1–97 |
| HeapFragmentLease.kt | 1–99 |
| ClearCompositionCertificates.kt | 1–112 |
| HevcArchiveDecoderCapability.kt | 1–119 |
| F1ArchiveFeedCapture.kt | 1–123 |
| PreparedArchivePlaylistStore.kt | 1–167 |
| ArchiveSegmentDelivery.kt | 1–177 |

F1ArchiveFeedCapture 49–56 and 122: parent authorized last narrow correction `add762f2` to close successfully prepared owner if worker reset throws, preserve preparation error plus suppressed cleanup, independently retire DASH/HLS capture. Three new fault tests `F1ArchiveCaptureRetirementTest` require final integrated verification. No other edits during final test run.
| ArchiveBufferPolicy.kt | 1–650 |
| CmafMetadataInspectingDataSource.kt | 1–188 |
| DirectFiniteArchiveTap.kt | 1–234 |

Additional medium/high failure-path findings, unchanged during source freeze:
- ArchiveBufferPolicy.kt 380–397 `putEntry` puts new owner into map before old owner retirement. A throwing native disposer can make new ownership publication appear failed to caller while cache contains that new uncharged owner; caller may close it. Clear at 399–404 also stops on first disposal throw. Future fix requires transactional detachment + accounting publication separated from fallible disposal and explicit result ownership. No observed disposer failure in current device evidence.
- DirectFiniteArchiveTap.kt 107, 153–160, 181 still reconstructs relative TTL after receive/inspection; direct init parse can extend original freshness deadline. Existing HLS fix does not cover this distinct direct observer. Future exact absolute init/fragment deadline insertion, same scope/validation and no-store gates.

| ArchiveCompositionStartup.kt | 1–176 |
| ArchiveDashSegmentSelector.kt | 1–134 |
| ArchiveSidecarDiscovery.kt | 1–91 |
| ClearCmafArchiveComposition.kt | 1–254 |
| NativeFragmentLease.kt | 1–232 |
| PlanRRangeReader.kt | 1–248 |
| ProgressiveCmafLocalRead.kt | 1–281 |

Residual observations:
- ClearCmafArchiveComposition.kt 195–225 publishes history before source transfer/accounting/eviction. Later throwing disposer/callback lets finally close new fragments still referenced in history. reset 246–253 sequential retires. As with bounded cache, explicit transactional state publication + independent disposal needed when failure injection is qualified.
- ProgressiveCmafLocalRead.kt 178–181 retires pending leases sequentially; throwing native release skips remaining and queued accounting; 192–194 sets complete before disposal; exact view ownership remains safe only if disposer completes. End-of-stream range candidate PlanRRangeReader 218–245 independently defers reservation until actual pool exit, but retirement IOException replaces primary failure, a scoped experimental diagnostics concern.
- No changes for these residuals while final integrated suite freezes. No reproduced production failure evidence.

| F1DashFeedCapture.kt | 1–831 |
| HevcComposedPlayback.kt | 1–173 |
| HevcComposedDashPackageBuilder.kt | 1–187 |

DASH residuals: F1DashFeedCapture.kt 198/317 initialization and 584 manifest synchronous reads are not wrapped in runInterruptible unlike media 473; stale cancellations may wait for network read timeout. Static manifest expiry 606 reconstructs received+remaining TTL. Render selection 674–679, 691–699, 722–728 rescans raw manifest representation lists rather than reuse the valid index/init/base filtered declarations 619–624, so a higher-bitrate invalid representation may hide a same-geometry valid one. Future bounded interruptible metadata lanes with exact current owner + absolute deadline + one validated representation list; tests fixture invalid high-bitrate / valid lower bitrate same geometry and cancel stalled manifest/init. Not measured physical evidence, no source edit.

| Hev1InbandParameterSetRecovery.kt | 1–196 |
| HevcParameterSetCompatibility.kt | 1–135 |
| HevcBitstream.kt | 1–195 |
| HevcPictureIdentityCompatibility.kt | 1–140 |
| HevcFragmentSequenceCompatibility.kt | 1–220 |
| HevcFragmentTimelineAlignment.kt | 1–294 |
| HevcMixedArchiveAtlasPlan.kt | 1–277 |

These source-model compatibility and fixture files are independently bounded; no confirmed release blocker. Exact arithmetic/HEVC proof must remain mandatory; no generic weakening or Rust substitution justified by these reads alone.

| ProtectedHevcLiveComposition.kt | 1–2071 |
| HevcParameterSets.kt | 1–868 |

Protected session residuals (rare disposer failure path, no measured failure): OutputWindow.zero 92–95, Session.clear 209–228, EarlyAlignedPreparation.close 1064–1085, final unpublished/planned retire 2027–2031 sequential cleanup. PreparedWindow.commit 1295–1297 briefly drops accounting before destination record; existing separate source proof remains mandatory. Small parameter reader 796–800 copies NAL redundantly; bounded tiny metadata, no measured optimization priority.

| ProtectedHevcPictureComposer.kt | 1–762 |
| ProtectedHevcCmafSampleExtractor.kt | 1–699 |
| HevcSliceHeaderRewriter.kt | 1–661 |

Protected sample extraction/composer review preserved application DRM and actual authorization boundaries; these paths independently verify protected metadata and ownership, not candidate transport authority. No scoped change justified by this review.

| HevcPictureSequenceAligner.kt | 1–546 |
| NativeProtectedPlan.kt | 1–529 |
| ProtectedHevcCmafFragmentWriter.kt | 1–472 |
| ProtectedHevcAccessUnitInspector.kt | 1–384 |
| HevcClearCmafInitSegmentWriter.kt | 1–334 |
| ProtectedHevcSampleComposer.kt | 1–280 |
| HevcStreamAlignmentAnalyzer.kt | 1–271 |
| HevcClearCmafFragmentWriter.kt | 1–255 |
| ProtectedHevcSampleLayout.kt | 1–208 |
| ProtectedCmafSampleGroupCompatibility.kt | 1–92 |

Remaining optimization candidate from this pass (not implemented; requires real profile attribution): ProtectedHevcSampleLayout.kt 119–155 maps each sequential NAL by scanning clear/protection extent lists from start. It can preserve byte-for-byte validation while moving monotonic scalar cursors through already ordered extents instead of repeating scans; compare exact reports against reference and retain protection gates. Do not weaken current independent checks or claim a physical gain without profiling.

### Current-source reconciliation

The prior full `4215fae6` reads of ArchiveAheadFetch, ArchiveFetchBatch, ArchivePreparedHandoff are unchanged at 8c7c37cb; HevcArchiveVodSession changed only across 4215fae6..4bad8432 and that exact diff was already reviewed in previous pass. Prior full 4bad8432 ArchiveMetadataSchedulerShadow/ArchiveSchedulerShadow/ArchiveModelTrace unchanged at 8c7c37cb. The other five 4bad8432 files changed only in directly reviewed/implemented candidate/cache/expiry/HTTP/progressive patches listed above. Later 8c7c37cb..current tiled diff at 12:03 UTC consists only of own reviewed F1ArchiveFeedCapture correction add762f2. Thus exact current-source reconciliation covers the earlier full baselines, not merely file names.

### Remaining exact inventory delegated to native reviewer (B half)

- CmafBoxInspector.kt: 1–1576, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcAccessUnitInspector.kt: 1–267, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcClearCmafGridComposer.kt: 1–791, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcFragmentCompatibility.kt: 1–432, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcOutputParameterSetWriter.kt: 1–506, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcSliceHeaderParser.kt: 1–647, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcSourceCellComposerModel.kt: 1–427, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcTileStreamAssembler.kt: 1–213, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- HevcTizenGridComposer.kt: 1–678, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- NativeClearArchiveBridge.kt: 1–1197, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- NativeClearArchiveJob.kt: 1–311, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- NativeProtectedHeader.kt: 1–139, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- ProtectedHevcCmafInitSegmentWriter.kt: 1–294, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- ProtectedHevcLiveDashSource.kt: 1–759, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.
- ProtectedHevcSliceHeaderRewriter.kt: 1–231, assigned native specialist for literal full-file read; this specialist only has earlier separate targeted receipts.

Additional current pass: 85 complete files, 16220 lines. Previous full baseline coverage distinct: 12 files (current diffs reconciled). This specialist completed 97 distinct files. Remaining delegated to native reviewer: 15 files (8468 lines total). This receipt alone is not a claim of complete global manual audit.
