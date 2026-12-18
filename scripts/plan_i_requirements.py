"""Independent requirement traceability; no generic PASS from a green matrix.

Source/test existence is checked against the exact checkout. The performance
report links actual observation IDs; functional/physical gates remain separate.
"""
from pathlib import Path
import collections
import rust_feed_benchmark as rust

# Each entry: implementation filenames, exact test classes, experiment flags,
# and distinct outstanding proof. Filenames must resolve uniquely in app/src.
REQUIREMENTS={
 "HUD-01":("OverlayAtlasLayout.kt OverlayGlSprites.kt OverlaySpriteRenderer.kt","OverlayAtlasLayoutTest.kt OverlaySpriteRendererAndroidTest.kt","atlas","Packing/pixel parity and bounded texture bytes on real hardware"),
 "HUD-02":("OverlayInstancedSprites.kt OverlaySpriteRenderer.kt","OverlaySpriteRendererAndroidTest.kt HudPanelParityAndroidTest.kt","instancing","GLES3 active vs atlas, GLES2 fallback and actual GPU cost"),
 "HUD-03":("HudMediaClock.kt OverlayHudScheduler.kt","OverlaySampleScheduleTest.kt PlaybackTimingWorkCoordinatorTest.kt OverlayProductionComparisonAndroidTest.kt","coordinated","Stationary suppression, matched clocks and real event latency"),
 "HUD-04":("OverlaySpriteRenderer.kt","HudSwappyRuntimeFixture.kt OverlaySpriteRendererAndroidTest.kt","swappy","Eligible physical swaps and display cadence"),
 "HUD-05":("OverlaySpriteRenderer.kt","HudDamageHistoryTest.kt HudPanelParityAndroidTest.kt","damage","Actual buffer-age damage, old/new clear pixel trail and fallback"),
 "HUD-06":("TvTowerRow.kt HudTowerTextCapture.kt BakedViewerRevisions.kt","HudPanelParityAndroidTest.kt BakedCastCaptureAndroidTest.kt","fineTower","Nested capture revisions, visible dirty cells, no extra capture"),
 "HUD-07":("OverlayWorkHint.kt OverlaySpriteRenderer.kt","HudHintSessionTest.kt OverlaySpriteRendererAndroidTest.kt","hints","Physical hint sessions, safe retirement and thermal/energy"),
 "B972-01":("TrackMap.kt OverlayPositionSampler.kt HudMediaClock.kt","OverlayGeometryParityTest.kt OverlayPositionSamplerTest.kt HudPanelParityAndroidTest.kt","MAP","TCL map CPU P95 <=4ms, motion/callout parity and historical 100 seeks"),
 "B972-02":("OrderedLiveRecordingInbox.kt LiveRecordingTransaction.kt LiveRecordingTail.kt","OrderedLiveRecordingInboxTest.kt LiveRecordingTailTest.kt","NONE","Slow disk, overflow/reentrant and concurrent video+map latency"),
 "B972-03":("CastTimingReceiver.kt CastTimingPublisher.kt CastTimingHealthPolicy.kt","CastTimingHealthPolicyTest.kt CastTimingProtocolTest.kt","NONE","Real transport P95 <=300ms, saturation and stale epoch"),
 "B972-04":("RollingTimingIndex.kt ArchiveTimelineSearch.kt","RollingTimingIndexTest.kt ArchiveTimelineSearchTest.kt","NONE","Matched readiness >=20% improvement, warm P95 and peak memory"),
 "B972-05":("TvTowerRow.kt OverlayTowerSampler.kt HudTowerTextCapture.kt","OverlayTowerSamplerTest.kt HudPanelParityAndroidTest.kt","TOWER","TCL dirty-row P95 <=2ms, all fields and DPAD"),
 "B972-06":("TimingWorkCoordinator.kt CastTimingEpochPolicy.kt","TimingPreviewEpochsTest.kt CastTimingSeekGenerationTest.kt","STRESS","Original 100 mixed seeks, authoritative empty and no stale panels"),
 "B972-07":("SceneCastRelay.kt RelayResourceStore.kt RelayResourceRetirement.kt","RelayResourceStoreTest.kt RelaySocketDeadlineTest.kt RelayResourceRetirementTest.kt","NONE","Real Range stalls, READY spacing, expiry and revoke"),
 "B972-08":("CastConnectionService.kt CastSessionCoordinator.kt","CastConnectionServiceTest.kt CastSessionCoordinatorTest.kt CastLifecycleAndroidTest.kt","NONE","Physical controller-only receiver, Wi-Fi flap and screen-off"),
 "B972-09":("GoogleTimingNegotiation.kt GoogleTimingDrawGate.kt CastTimingProtocol.kt","GoogleTimingDrawGateTest.kt CastTimingProtocolTest.kt","NONE","Actual authorized CAF receiver draw ACK; no deployment authorized"),
 "B972-10":("ArchiveCompositionStartup.kt ArchivePreparedHandoff.kt","ArchiveCompositionStartupTest.kt ArchiveStartupPlaybackAndroidTest.kt","NONE","Cold/warm critical readiness >=20% and P95 no worse"),
 "B972-11":("SceneSurfaceLifetime.kt DirectSurfaceLifecycle.kt OverlayRasterOwnership.kt","SceneSurfaceLifetimeTest.kt DirectSurfaceRecoveryTest.kt SceneAsyncTextureLatchAndroidTest.kt","ALL","Actual callback/latch/swap/present, stalled fence and last picture"),
 "B972-12":("BakedViewerRevisions.kt BakedCastOverlay.kt BakedCastCaptureWorker.kt","BakedCastCaptureAndroidTest.kt BakedCastEncodedAvAndroidTest.kt","NONE","Transitive completed capture, >=24 fresh/s and AV P95 <=80ms"),
 "B972-13":("NetworkRetryBudget.kt OriginRecoveryGate.kt OriginRecoveryDataSource.kt ArchiveSegmentDelivery.kt","NetworkRetryStaggerTest.kt OriginRecoveryGateTest.kt OriginRecoveryDataSourceTest.kt ArchiveSegmentDeliveryAndroidTest.kt","NONE","Actual shared-origin outage, eight-feed fairness and auth exclusions"),
 "R4-01":("HudPanelSurface.kt PlayerSurfacePolicy.kt","HudPanelEligibilityTest.kt PlayerSurfacePolicyTest.kt PitwallTlsAndroidTest.kt","ALL","API31/36, protected alpha/z-order and ABI guards"),
 "R4-02":("TrackMap.kt TvTowerRow.kt HudPanelSurface.kt HudCombinedRawSurface.kt","HudPanelParityAndroidTest.kt OverlayRendererComparisonTest.kt OverlayProductionComparisonAndroidTest.kt","ALL","All active ordered pairs, six blocks, physical HWC/parity"),
 "R4-03":("OverlayWorkHint.kt","HudHintSessionTest.kt OverlaySpriteRendererAndroidTest.kt","hints","Separate physical >=10min thermal/power comparison"),
 "R4-04":("HudMediaClock.kt OverlayHudScheduler.kt","SceneFrameCadenceGateTest.kt HudVideoFlowTest.kt OverlayProductionComparisonAndroidTest.kt","ALL","Physical 25/50 source, supported 50/60/120 refresh"),
 "R4-05":("DirectSurfaceLifecycle.kt SceneSurfaceLifetime.kt","SurfaceDecoderSceneInstrumentationTest.kt SceneSurfaceLifetimeTest.kt","ALL","Protected recreate/seek, fence quarantine and retirement"),
 "R4-06":("Media3MemoryOwners.kt MediaMemoryAccounting.kt SteadyArchiveFreeTrimPolicy.kt","Media3MemoryOwnersTest.kt R4RouteOwnershipSoakAndroidTest.kt SteadyArchiveFreeTrimPolicyTest.kt","STRESS","Separate >=600s cross-route >=2 cycles, settled owners, M66/M75"),
 "R4-07":("NativeClearArchiveBridge.kt","MinifiedNativeRuntimeAndroidTest.kt R4UpgradeSeedAndroidTest.kt","NONE","Four ABI package and physical ARM, signed upgrade and DRM"),
 "R4-08":("scripts/plan_i_campaign.py scripts/plan_i_reuse.py scripts/plan_i_evidence.py scripts/plan_i_tranche.py","scripts/test_plan_i_campaign.py scripts/test_plan_i_reuse.py scripts/test_plan_i_evidence.py scripts/test_plan_i_tranche.py","ALL","Exact source, sealed raw artifacts, complete inventory and no false promotion"),
}

def resolve(root,names):
    result=[]
    for name in names.split():
        hits=[root/name] if "/" in name else list((root/"app/src").rglob(name))
        hits=[p for p in hits if p.is_file()]
        if len(hits)!=1:raise ValueError("unresolved/ambiguous requirement path "+name)
        result.append(str(hits[0].relative_to(root)))
    return result

def relevant(row,flag):
    if flag=="NONE":return False
    if flag=="ALL":return True
    j=row["job"]
    if flag=="STRESS":return j["kind"]=="endurance"
    if flag in ("MAP","TOWER"):return j["scope"] in (flag,"BOTH")
    return bool(rust.ALL_VARIANTS[row["case"]["variant"]].get(flag))

def ledger(results,root=None,functional=None):
    root=Path(root) if root else Path(__file__).resolve().parents[1]
    functional=functional or {}
    rows={}
    for ident,(sources,tests,flag,gap) in REQUIREMENTS.items():
        related=[r for r in results if relevant(r,flag)]
        counts=collections.Counter(r["status"] for r in related)
        active=[r for r in related if r.get("status")=="PASS" and r.get("activation") in ("ACTIVE_REFERENCE","ACTIVE_COMBINATION")]
        test_paths=resolve(root,tests)
        relevant_gates=[functional[Path(path).stem] for path in test_paths if Path(path).stem in functional]
        test_status={Path(path).stem:dict(collections.Counter(x.get("status","PASS") for x in functional.get(Path(path).stem,[]))) for path in test_paths}
        passed_classes=[name for name,status in test_status.items() if status.get("PASS",0)>0]
        missing_classes=[name for name in test_status if name not in passed_classes]
        rows[ident]=dict(sources=resolve(root,sources),tests=test_paths,
            functional_evidence=relevant_gates,functional_class_counts=test_status,
            functional_passed_classes=passed_classes,functional_outstanding_classes=missing_classes,
            source_status="SOURCE_PATHS_RESOLVED_NOT_IMPLEMENTATION_SIGNOFF",
            benchmark_counts=dict(counts),active_observations=sorted({r["observation_key"] for r in active if r.get("observation_key")}),
            activation_issues=sorted({x for r in related for x in r.get("activation_issues",[])}),
            benchmark_status="ACTIVE_RESEARCH_EVIDENCE" if active else "NO_ACTIVE_RESEARCH_EVIDENCE",
            functional_status="PARTIAL_EXACT_CLASS_EVIDENCE" if passed_classes else "SEPARATE_REQUIREMENT_GATE_NOT_ESTABLISHED_BY_THIS_REPORT",
            physical_status="PHYSICAL_REQUIRED",remaining=gap,
            rollback="RETAIN_EXISTING_PRODUCTION_DEFAULT_AND_FEATURE_SWITCH",
            acceptance="NOT_ESTABLISHED")
    return rows
