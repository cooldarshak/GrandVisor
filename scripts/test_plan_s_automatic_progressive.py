"""Dedicated automatic progressive suite, scope and isolation checks."""
import unittest
from pathlib import Path
R=Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor"
def src(p): return (R/p).read_text()
class TestAutomaticProgressive(unittest.TestCase):
    def test_local_predecessor_can_be_indexed_before_the_successor_opens(self):
        graph = src("tiled/HevcArchiveVodSession.kt")
        probe = graph.split("var priorIndexed = false", 1)[1].split("prepareProbe(sample.positionMs", 1)[0]
        self.assertIn("localCameraInputs(spec.group - 1)", probe)
        self.assertIn("beforeSuccessor = spec.group", probe)
        self.assertLess(probe.index("retainCurrentRecoveryParent("),probe.index("successorTransferring(spec.group)"))
        self.assertLess(probe.index("if (localPrior && !priorIndexed && successorTransferring(spec.group))"),probe.index("withTimeoutOrNull("))
        self.assertLess(probe.index("localPrior ->"),probe.index("launchPrior("))
        self.assertIn("pieces(spec.group - 1, parent).any { it.endUs == group.startUs }", probe)
        self.assertLess(probe.index("priorIndexed ->"), probe.index("launchPrior("))
        self.assertIn("CameraPriorIndex(target, epoch, beforeSuccessor, fragmentNetworkScope())", graph)
        self.assertIn("reuseOnly=cacheOnly", graph)
        self.assertIn("!priorIndex.canStore(number, epoch, fragmentNetworkScope()", graph)
        self.assertIn("cameraPriorIndex !== priorIndex", graph)

    def test_graph_flight_survives_through_the_replay_store(self):
        graph = src("tiled/HevcArchiveVodSession.kt").split("val publisher = if (key != null", 1)[1]
        before_finish = graph.split("publisher.finish(bytes,", 1)[0]
        self.assertLess(len(before_finish), len(graph))
        self.assertIn("clearFlight=publisher", before_finish)
        stored = before_finish.split("finiteReuse?.rememberReplayFragment(", 1)[1]
        self.assertIn("productionEpoch == fetchEpoch", stored)
        self.assertIn("until > android.os.SystemClock.elapsedRealtime()", stored)
    def test_real_runner_and_ui(self):
        b=src("PlanRProductionBenchmark.kt")
        for token in ('startProgressiveScenarios','runProgressiveMatrix','COLD_COMPOSITION_','COLD_SINGLE_RESTART',
                      'SEEK_FORWARD_','SEEK_BACKWARD_','REMOVE_TO_FOUR','REMOVE_TO_ONE',
                      'PlanRProductionProfile.PROGRESSIVE_NATIVE','observeScenarioWindow(',
                      'NOT_EXERCISED_NO_ELIGIBLE_PREFIX','REAL_PROGRESSIVE_PLAYBACK_SUITE'):
            self.assertIn(token,b)
        self.assertIn('PlanRProductionBenchmark.startProgressiveScenarios(app)',src('Sheets.kt'))
    def test_active_player_layout_diagnostics_has_focused_action(self):
        viewer=src("Viewer.kt")
        panel=viewer.split('if (tab == "Diagnostics") {',1)[1].split('if (tab == "Presets")',1)[0]
        controls=viewer.split('internal fun CampaignDiagnosticsControls(app: AppState) {',1)[1].split('private fun LayoutSheet',1)[0]
        focused='PlayerSecondaryButton("Run automatic progressive Rust playback test"){PlanRProductionBenchmark.startProgressiveScenarios(app)}'
        long_run='PlayerSecondaryButton("Run all Plan R playback profiles"){PlanRProductionBenchmark.start(app)}'
        # The real Layout diagnostics panel, not just Settings or a comment.
        self.assertIn('app.settings.diagnosticLogging && app.tiles.isNotEmpty()',panel)
        self.assertIn('CampaignDiagnosticsControls(app)',panel)
        self.assertIn('if (running)',controls)
        self.assertIn('PlayerSecondaryButton("Stop and save benchmark") { PlanRProductionBenchmark.stop() }',controls)
        self.assertEqual(panel.count(focused),1)
        self.assertLess(panel.index(focused),panel.index(long_run))
        self.assertIn('Start with one audible replay feed',panel)
    def test_fault_only_after_admitted_native_prefix(self):
        capture=src('tiled/ProgressiveNetworkCapture.kt')
        self.assertIn('run.fault.claim(scope,deliveryOrdinal>0)',capture)
        self.assertIn('PlanRProduction.current===trial && isCurrent()',capture)
        self.assertIn('SocketTimeoutException("Plan S diagnostic media interruption")',capture)
        self.assertIn('progressive?.beforeRead()',src('tiled/CmafHttpReader.kt'))
        self.assertIn('if(read.recovering)diagnosticRun?.fault?.noteRetryVerified(faultScope)',src('tiled/HevcArchiveVodSession.kt'))
    def test_no_radio_or_privilege_changes(self):
        n=src('PlanSProgressiveNetwork.kt')
        for t in ('networkHandle','diagnosticTag()', 'NET_CAPABILITY_VALIDATED','activeNetwork'):
            self.assertIn(t,n)
        for file in ('PlanSProgressiveNetwork.kt', 'PlanJPlaybackEvidence.kt', 'PlanRProductionBenchmark.kt'):
            for gate in ('hasTransport(', 'TRANSPORT_WIFI', 'TRANSPORT_CELLULAR', 'isActiveNetworkMetered', 'restrictBackgroundStatus'):
                self.assertNotIn(gate, src(file))
        for t in ('setWifiEnabled','setDataEnabled','bindProcessToNetwork','Runtime.getRuntime().exec','Shizuku.newProcess'):
            self.assertNotIn(t,n)
        self.assertIn('fault.disarm()',src('PlanRProductionBenchmark.kt'))
    def test_replacement_output_ack_requires_current_format_and_period_first(self):
        f=src("FeedPlayer.kt")
        callback=f.split("override fun onRenderedFirstFrame(",1)[1].split("if (!firstFrameLogged)",1)[0]
        init=f.split("override fun onVideoDecoderInitialized(",1)[1].split("override fun onVideoDecoderReleased(",1)[0]
        self.assertIn("archiveVodSession != null || protectedLiveDashSource != null",init)
        self.assertLess(init.index("firstFrameRendered = false"), init.index("videoOwners.start("))
        self.assertLess(init.index("videoOwners.start("), init.index("activeVideoDecoderCount = videoOwners.size"))
        for guard in ("if (memoryOwnerRetired || remotePlaybackSuspended) return",
                      "val period = eventTime.mediaPeriodId ?: return",
                      "period != eventTime.currentMediaPeriodId",
                      "player.currentTimeline.getIndexOfPeriod(period.periodUid) == C.INDEX_UNSET) return"):
            self.assertLess(callback.index(guard), callback.index("acknowledgeOutput("))
        owner = src("VideoCodecOwners.kt")
        self.assertIn("timeMs >= it.startedMs && timeMs >= it.lastOutputMs", owner)
        candidate = callback.index("val frameOwner = videoOwners.outputCandidate(renderTimeMs)")
        reject_owner = callback.index("if (frameOwner == null)", candidate)
        self.assertLess(callback.index("return", reject_owner), callback.index("acknowledgeOutput("))
        self.assertIn("?: protectedLiveDashSource?.codecFormatId",callback)
        rolling=src("tiled/ProtectedHevcLiveDashSource.kt")
        self.assertIn("representationId = codecFormatId",rolling)
        self.assertIn("UUID.randomUUID()",rolling)
        reject=callback.index("if (!qualifiedArchiveCallback)")
        acknowledge=callback.index("atlasFence.acknowledgeOutput(output)")
        self.assertLess(reject,acknowledge)
        self.assertLess(acknowledge,callback.index("firstFrameRendered = true"))
        self.assertLess(reject,callback.index("finishPreparedHandoff()"))

    def test_directed_sweep_quality_changes_cover_all_available_counts(self):
        benchmark=src("PlanRProductionBenchmark.kt")
        sweep=benchmark.split("private suspend fun runProgressiveTransitionCoverage(",1)[1].split(
            "private suspend fun executeScenarios(",1)[0]
        self.assertIn("transitionCounts(max)",sweep)
        self.assertIn("for (count in 1..max)",sweep)
        self.assertIn("qualityTransition(count)",sweep)
        self.assertIn("EQUAL_COUNT_REPLACE_",sweep)

    def test_prefix_declines_are_group_scoped_and_differentiate_extent_headroom_and_native(self):
        capture=src("tiled/ProgressiveNetworkCapture.kt")
        for reason in ("LOCAL_UNIT_UNKNOWN_RESPONSE_EXTENT","LOCAL_UNIT_DEVICE_HEADROOM_DECLINED",
                       "LOCAL_UNIT_NATIVE_BRIDGE_NO_DESCRIPTOR","LOCAL_UNIT_NATIVE_TIMING",
                       "FIRST_IDR_STANDALONE_PROBE_DECLINED","NATIVE_OWNED_FINISH_HEADROOM_DECLINED",
                       "NATIVE_OWNED_FINISH_REJECTED"):
            self.assertIn(reason,capture)
        self.assertIn("deliveryDeclines.add(reason)",capture)
        self.assertIn("S37_PREFIX_DECLINE trial=",capture)
        self.assertIn("S37_PREFIX_GROUP_EXTENTS",capture)

    def test_continuous_observation_keeps_codec_and_egl_evidence_separate(self):
        session=src("tiled/HevcArchiveVodSession.kt")
        self.assertIn("while(localFrameProofs.size>8)",session)
        self.assertIn("proofForPosition(ptsUs)",session)
        self.assertIn("callbackNs>=it.openedNs && latchNs>=it.openedNs",session)
        self.assertIn("S37_PROGRESSIVE_EGL_OBSERVED",session)
        self.assertIn("eglObservedBeforeParent",src("PlanSProgressiveFault.kt"))
        texture = src("scene/SingleDecoderSceneView.kt")
        self.assertIn("scope=TEXTURE_VIEW_SUBMISSION_ONLY physicalPresentation=UNVERIFIED",texture)
        self.assertNotIn("notifyExactPresentation",texture)
        self.assertIn("notifyExactPresentation",src("scene/ProtectedDecoderSceneView.kt"))

    def test_scene_lifecycle_retires_local_fences_without_commanding_released_player(self):
        for renderer in ("SingleDecoderSceneView", "ProtectedDecoderSceneView"):
            with self.subTest(renderer=renderer):
                scene = src(f"scene/{renderer}.kt")
                detach = scene.split("private fun detachDecoderInput", 1)[1].split("private fun attachDecoderInput", 1)[0]
                self.assertLess(detach.index("codecCorrelation?.detach(old)"), detach.index("if (!playerReleased)"))
                self.assertIn("val playerReleased = owner.isReleased", detach)
                self.assertIn("if (!playerReleased) owner.clearVideoSurface(old)", detach)
                attach = scene.split("private fun attachDecoderInput", 1)[1]
                guard = "if (owner.isReleased || codecCorrelation?.terminal == true) return"
                self.assertLess(attach.index(guard), attach.index("owner.setVideoSurface(surface)"))

    def test_parent_wait_reasons_and_first_media_read_are_distinct_from_render(self):
        session=src("tiled/HevcArchiveVodSession.kt")
        for stage in ("PARENT_WAIT_NO_EARLY_UNIT","PARENT_WAIT_MOVING_HANDOFF",
                      "PARENT_WAIT_INELIGIBLE_LOCAL_ROUTE","PARENT_WAIT_STATIONARY_CLOCK_UNAVAILABLE",
                      "MEDIA3_FIRST_FRAGMENT_READ","MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST"):
            self.assertIn(stage,session)
        self.assertIn("startupMediaStages.compareAndSet",session)
        self.assertIn("MEDIA3_VIDEO_TRACK_SELECTED",src("FeedPlayer.kt"))

    def test_completed_progressive_result_transfers_existing_owned_init_arrays(self):
        capture=src("tiled/ProgressiveNetworkCapture.kt")
        transfer=capture.split("val transferredInitBytes=",1)[1].split("return result",1)[0]
        self.assertIn("inits,buffers.map",transfer)
        self.assertIn("inits=emptyList()",transfer)
        self.assertIn("progressiveInitTransferred",transfer)
        self.assertNotIn("inits.map{it.copyOf()}",transfer)

if __name__=='__main__': unittest.main()
