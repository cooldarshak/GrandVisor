"""Regression contracts for source actually wired into Pitwall's player and receiver.

These tests catch orphaned policy classes or removed production entry points.
They are not device playback/DRM acceptance; those remain separate gates.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]


def contents(path):
    return (ROOT / path).read_text(encoding="utf-8")


class ProductionWiringTests(unittest.TestCase):
    def test_next_camera_prepares_before_the_publication_wait_on_all_offer_paths(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        # A cached offer can dispatch inline, while the previous capture
        # owns both the handoff and the publication fence.
        apply = app.split('"PICKER_APPLY warmEpoch=', 1)[1].split('freed.isEmpty() -> addFeeds', 1)[0]
        self.assertRegex(apply, r"picker\s*=\s*null")
        overlap = app.split('private fun prepareWhilePublishing(', 1)[1].split('private fun prepareParallelCameras(', 1)[0]
        self.assertIn('CameraDemand.canOverlapPublication(cameraPublication?.isActive == true', overlap)
        self.assertIn('compositionHandoffOwner, playbackWork.capture, compositionReleaseGateOwner', overlap)
        self.assertNotIn('compositionHandoffOwner != null', overlap)
        self.assertIn('prepareParallelCameras(', overlap)
        for method, guard in [('addFeeds', 'currentAddition'), ('applyPickedFeedBatch', 'currentSelection'),
                              ('switchFeed', 'currentSwitch')]:
            offer = app.split('fun ' + method + '(', 1)[1]
            wait = offer.index('awaitCameraPublication(::' + guard + ')')
            self.assertIn('prepareWhilePublishing(', offer[:wait], method)

    def test_live_director_requires_admitted_output_and_a_prepared_camera_window(self):
        overlay = contents("app/src/main/java/app/grandvisor/OvertakeOverlay.kt")
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("val observeOnly = directorObservesOnly(", overlay)
        self.assertIn("castController && app.canDirectPairedAtlas(requireLive = app.isLive)", overlay)
        paired = app.split("internal fun canDirectPairedAtlas(", 1)[1].split("private fun clearProgrammeOutputAllowed", 1)[0]
        for gate in ("!requireLive || session.live", "localNativeLiveContinuationSupported",
                     "session.liveProgrammeClock() != null", "localRetainedLayoutReceiptSupported",
                     "localConnection?.secureSession != null", "castPlaybackHandedOff && castSceneConfirmed"):
            self.assertIn(gate, paired)
        self.assertIn("val director = !baked && app.settings.directorMode != DirectorMode.OFF", overlay)
        self.assertIn("if (pitDirector || observePitStops) directorPitFrame(t.laps, tick.utc, priorDirectorUtc, priorPits)", overlay)
        self.assertIn("if (pitDirector && pits != null) app.directorPitTick(tick.epoch, pits)", overlay)
        self.assertIn("if (pitDirector) app.directorCoverageTick(tick.epoch, tick.utc", overlay)
        staged = app.split("if (liveDirectorProgramme != null) {", 1)[1].split("// Prepare new owners", 1)[0]
        self.assertIn("newFeed(stream, startWithVideo = false)", staged)
        self.assertLess(staged.index("if (!currentAddition()) return@task"), staged.index("player.seekTo(position)"))
        self.assertLess(staged.index("if (positions.size != staged.size)"), staged.index("player.seekTo(position)"))
        reserve = app.split("private fun directorLiveProgrammeHasReserve(", 1)[1].split(
            "private fun directorMayStartCamera()", 1)[0]
        for proof in ("canDirectPairedAtlas(requireLive = true)", "!api.hasMultiview", "castRemoteBuffering",
                      "pairedAdvancing(", "pairedPlaybackClock(localLoadId)", "abs(it - clock.utcBaseMs) <= 1L"):
            self.assertIn(proof, reserve)
        self.assertIn("(sample.bufferedMs ?: 0L) >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS", reserve)
        self.assertRegex(reserve, r"totalBufferedDuration \?: 0L\) >=\s+PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS")
        self.assertIn("playing && directorLiveProgrammeHasReserve()", app)

    def test_manual_and_director_manifest_admission_rechecks_the_original_programme_after_recovery(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        readiness = app.split("private suspend fun awaitCameraProgrammeReady(", 1)[1].split(
            "private fun waitForDirectorRead(", 1)[0]
        self.assertIn("recovery.awaitReady(android.os.SystemClock::elapsedRealtime)", readiness)
        self.assertLess(readiness.index("MediaOriginRecovery.awaitProgrammeIdle()"),
                        readiness.index("return current()"))
        director = app.split("private fun waitForDirectorRead(", 1)[1].split(
            "private fun prepareDirectorDemand(", 1)[0]
        self.assertIn("programme.feed===audio && protectedCompositionHost?.feed===video", director)
        self.assertLess(director.index("awaitCameraProgrammeReady(audio, video, ::current)"),
                        director.index("acquireDirectorDemand(programme,pending)"))
        published = app.split("private fun preparePublishedWindows(", 1)[1].split("private fun liveOfferReady(", 1)[0]
        self.assertIn("programme.feed.takeUnless { receiver }", published)
        self.assertIn("awaitCameraProgrammeReady(localAudio, localVideo, ::eligibleToProbe)", published)
        self.assertIn("programmeBusy=waitForRefill", published)

    def test_director_automation_uses_an_owned_installed_exchange(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        arm = app.split("private fun applyInstalledDirectorCut(", 1)[1].split("internal fun clearDirectorSuggestion()", 1)[0]
        self.assertIn("playOfferMutex.tryLock()", arm)
        self.assertIn("session.channelStream(hidden.channel, slot.contentId)", arm)
        self.assertNotIn("streamFor(", arm)
        self.assertIn("pendingOffer = true, revealControls = false", arm)
        begin = arm.index("beginCameraSelection(")
        exchange = arm.index("projectFiniteArchiveSelection(")
        accept = arm.index("selectionTransitions.accept(transition)")
        cancel = arm.index("selectionTransitions.cancel(transition)")
        self.assertTrue(begin < exchange < accept < cancel)

    def test_director_prepared_cut_requires_the_armed_cut_and_uses_the_current_offer(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        stage = app.split("private class PickerPreparedArchive(", 1)[1].split("private class DirectPickerPreload(", 1)[0]
        self.assertIn("cut(applied = false)", stage)
        self.assertIn("val currentCut = cut(applied = true) ?: return null", stage)
        self.assertIn("if (!allowSameParentAdvance && currentCut.startUs != armedCut) return null", stage)
        self.assertIn("allowSameParentAdvance = directorAdmission == null && !requirePreparedArchive", app)
        auto = app.split("private fun advanceDirectorPreparedCut(", 1)[1].split("internal fun directorTick(", 1)[0]
        self.assertLess(auto.index("promotePickerMetadata("), auto.index("switchFeed("))
        self.assertNotIn("streamFor(", auto)
        switch = app.split("val switchJob = taskWithJob(", 1)[1].split("switchJob.invokeOnCompletion", 1)[0]
        self.assertIn("val stream = directorCut?.offer ?: try", switch)
        self.assertIn("requirePreparedArchive = directorCut != null", switch)
        required = app.index("if (adopted == null && requirePreparedArchive)")
        cold = app.index("adopted ?: if (preserveProgramme", required)
        self.assertLess(required, cold)
        self.assertIn("else prepareCapture()", app[cold:app.index("} finally", cold)])

    def test_cold_replay_timing_waits_for_its_live_tile_even_after_a_slow_start(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        gate = app.split("if (videoFirst && leader.contentId == contentId", 1)[1].split("} else loadTiming(leader.contentId)", 1)[0]
        self.assertIn("feed.hasRenderedFirstFrame || leader !in tiles || leader.feed !== feed", gate)
        self.assertNotIn("withTimeoutOrNull", gate)
        self.assertIn("feed.hasRenderedFirstFrame && leader in tiles && leader.feed === feed", gate)
        self.assertIn("leaderTile()?.contentId == contentId && needsTiming(contentId)", gate)

    def test_director_pit_trial_is_debug_only_and_uses_the_authorized_selection(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        trial = app.split("private fun currentDirectorPitTrial()", 1)[1].split("internal fun directorPlaybackReady()", 1)[0]
        for fence in ("!BuildConfig.DEBUG", "!DiagnosticLogs.recording", "auth != AuthState.SIGNED_IN",
                      "runningClearProgramme(programme.contentId)", "adaptiveVideoEligible", "exactDirectorRoute(owner)",
                      "DiagnosticLogs.benchmarkLogEpoch", "network.generation", "it == currentDirectorPitTrial()"):
            self.assertIn(fence, trial)
        pit = app.split("internal fun directorPitTick(", 1)[1].split("private fun rollbackDirectorPitDraft(", 1)[0]
        self.assertIn("session.channelStream(channel, programme.contentId)", pit)
        self.assertIn("directorPitEnabled() && directorPitVisits.containsAll(batch)", pit)
        self.assertIn("hudClockEpoch == epoch && auth == AuthState.SIGNED_IN", pit)
        self.assertIn("directorAdmission?.requirePreparationCurrent(directorSpliceArmed)", app)
        release = app.split("releaseSources = release@{", 1)[1].split("override fun", 1)[0]
        self.assertLess(release.index("directorAdmission?.requireCurrent(armed = false)"),
                        release.index("host.feed.beginArchiveVideoSplice("))
        self.assertIn("owner.activeVideoDecoderCount == 1 && observedActiveVideoDecoders == 1", pit)
        self.assertNotIn("streamFor(", pit)

    def test_failed_camera_run_recovers_under_ownership_guards_without_overwriting_failure(self):
        benchmark = contents("app/src/main/java/app/grandvisor/PlanRProductionBenchmark.kt")
        recovery = benchmark.split("runA401(channels,anchor)", 1)[1].split("else if(picker)", 1)[0]
        self.assertIn("catch (failure: StageTimeout)", recovery)
        self.assertIn("withTimeoutOrNull(30_000L)", recovery)
        self.assertLess(recovery.index("guard()"), recovery.index("select(originalChannels"))
        self.assertIn("app.a401SingleReady()", recovery)
        self.assertIn("app.tiles.map { it.channel } == originalChannels", recovery)
        self.assertIn("throw cancel", recovery)
        self.assertIn("throw failure", recovery)
        self.assertNotIn("switches.put", recovery)

    def test_recheck_player_after_transient_buffering_before_admitting_handoff(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        recovery = state.split("suspend fun protectActivePlayer(", 1)[1].split("fun compatibleHostHandoff", 1)[0]
        for check in ("validateSelection()", "archiveSceneSession !== previousScene", "playerOrNull !== player",
                      "STATE_BUFFERING", "recoveryLeftMs", "CameraBlock.BUFFERING"):
            self.assertIn(check, recovery)
        self.assertIn("protectActivePlayer(mediaAdmission = true)", state)
        release = state.split("releaseSources = release@{", 1)[1].split("val spec=videoSplice", 1)[0]
        self.assertIn("protectActivePlayer()", release)
        self.assertLess(release.index("protectActivePlayer()"), release.index("directorAdmission.canStart()"))
        self.assertIn("host.feed.canRetainArchiveDecoder", state)

    def test_committed_archive_seeks_prime_only_the_exact_target(self):
        base = "app/src/main/java/app/grandvisor/"
        session = contents(base+"tiled/HevcArchiveVodSession.kt")
        player = contents(base+"FeedPlayer.kt")
        hint, commit = session.split("fun hintSeek(",1)[1].split("fun prioritizeSeek(",1)
        self.assertNotIn("primeCommittedSeek",hint)
        self.assertLess(commit.index("productionEpoch++"),commit.index("primeCommittedSeek(positionMs)"))
        self.assertIn("if (budgetWarmLimit == 0) return@submit",session)
        self.assertIn("number..number",session)
        splice = player.split("fun seekArchiveSplice(",1)[1].split("fun seekFromControls(",1)[0]
        self.assertLess(splice.index("check(ownsArchiveSeekProgramme"),splice.index("session.primeCommittedSeek"))
        self.assertLess(splice.index("session.primeCommittedSeek"),splice.index("startArchiveVodPlayback("))

    def test_archive_audio_recovery_checks_optional_startup_on_the_worker(self):
        base = "app/src/main/java/app/grandvisor/"
        session = contents(base + "tiled/HevcArchiveVodSession.kt")
        ahead = session.split("private fun startAheadDuringProof(", 1)[1].split("internal fun startStartupWarmup(", 1)[0]
        queued = ahead.split("ahead.start(candidate,epoch,warmer)", 1)[1]
        self.assertLess(queued.index("if (programmeRecovering()) return@start null"), queued.index("fetch(candidate,"))
        startup = session.split("internal fun startStartupWarmup(", 1)[1].split("private class OptionalPause(", 1)[0]
        worker = startup.split("warmTask = warmer.submit", 1)[1]
        self.assertLess(worker.index("if (programmeRecovering()) return@submit"), worker.index("warmReceipt = receipt"))
        capture = contents(base + "tiled/F1HlsFeedCapture.kt")
        self.assertLess(capture.index("programmeRecovery?.let(preparedSession::protectProgramme)"),
                        capture.index("preparedSession.prepare(probePosition,observedClock)"))
        feed = contents(base + "FeedPlayer.kt")
        self.assertIn("spec.source.protectProgramme(programmeRecovery)", feed)
        self.assertIn("archiveVodSession = session\n            session.protectProgramme(programmeRecovery)", feed)
        app = contents(base + "AppState.kt")
        gate = app.split("private fun directorCutHasReserve(", 1)[1].split("private fun directorLiveProgrammeHasReserve(", 1)[0]
        self.assertIn("!castPlaybackHandedOff && programme.feed.recoveringProgramme", gate)

    def test_camera_claim_retires_only_old_layout_and_refill_precedes_requests(self):
        base = "app/src/main/java/app/grandvisor/"
        chunks = contents(base + "tiled/AdaptiveArchiveChunks.kt")
        claim = chunks.split("if (candidate != null) {", 1)[1].split("active = candidate", 1)[0]
        self.assertIn("if (active !== candidate) {", claim)
        self.assertLess(claim.index("active.retireVideoPrefetch()"),claim.index("active.retainRemovedInputs("))
        session = contents(base + "tiled/HevcArchiveVodSession.kt")
        retirement = session.split("fun retireVideoPrefetch()", 1)[1].split("}", 1)[0]
        self.assertIn("videoPrefetchRetired = true", retirement)
        self.assertIn("optionalDeferred(): Boolean = videoPrefetchRetired ||", session)
        app = contents(base + "AppState.kt").split("fun protectProgramme(", 1)[1]
        self.assertNotIn("delay(", app.split('protectProgramme("metadata")', 1)[0])
        self.assertNotIn("refillRemaining", app)
        self.assertLess(app.index('protectProgramme("metadata")'), app.index("capture.prepareVod("))
        clock = app.split("startupClock =", 1)[1].split("}) else null)", 1)[0]
        refill = clock.index('protectProgramme("media")')
        self.assertLess(clock.index("firstMediaCheck = false"), refill)
        self.assertLess(refill, clock.index("val queue=previousVideoGraph?.currentQueue()"))

    def test_real_and_scripted_camera_edits_share_retirement_preemption(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        picker = app.split("internal suspend fun planVScenarioPickerSelect(", 1)[1].split(
            "internal val planRScenarioLayoutReady", 1)[0]
        self.assertIn("planRPreparationActive && currentCameraRetirement(contentId) == null", picker)
        self.assertEqual(2, picker.count("blocked()?.let"))
        self.assertLess(picker.index("warmPickedMetadata(sheet"), picker.index("watchPicked(scripted = true)"))
        warm = app.split("private fun warmPickedMetadata(", 1)[1].split("private fun promotePickerMetadata(", 1)[0]
        self.assertLess(warm.index("prioritizeCameraEdit("), warm.index('"FOREGROUND_PREPARING"'))
        apply = app.split("internal fun watchPicked(", 1)[1].split("private suspend fun awaitPreparedTimelines", 1)[0]
        self.assertLess(apply.index("prioritizeCameraEdit("), apply.index("addFeeds("))
        remove = app.split("private fun removeSelected(", 1)[1].split("private fun removeCommitted(", 1)[0]
        self.assertLess(remove.index("prioritizeCameraEdit("), remove.index("projectFiniteArchiveSelection("))
        capture = app.split("private fun startArchiveSingleDecoderComposition(", 1)[1]
        self.assertLess(capture.index("markCameraRetirement"), capture.index("playbackWork.launchCapture("))
        self.assertLess(capture.index("claimCameraHandoff"), capture.index("compositionHandoffOwner = capture"))
        self.assertEqual(1, app.count("retirement = projection.retirement"))

    def test_picker_readd_checks_the_owned_picture_before_starting_another_graph(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        add = app.split("private fun addFeeds(", 1)[1].split("private suspend fun streamFor(", 1)[0]
        immediate, foreground = add.split('task("Starting feeds"', 1)
        reveal = immediate.index("projectFiniteArchiveSelection(")
        for guard in ("cameraPublication == null", "playOfferMutex.tryLock()", "installedCameraProjection(",
                      "api.hasMultiview", "offer != hidden.offer", "network == DefaultNetworkEpoch.snapshot()"):
            self.assertLess(immediate.index(guard), reveal)
        restore = foreground.index("projectFiniteArchiveSelection(")
        self.assertLess(foreground.index("awaitCameraPublication("), restore)
        self.assertLess(restore, foreground.index("startArchiveSingleDecoderComposition("))
        project, retirement = app.split("private fun projectFiniteArchiveSelection(", 1)[1].split(
            "private fun scheduleCameraRetirement", 1)
        decision = project.index("RetainedArchiveProjection.adaptiveRetention(")
        for guard in ('it.channel == channel } ?: return decline("NOT_INSTALLED")',
                      'if (hidden.offer != offer) return decline("OFFER_CHANGED")', "isInstalledClearSceneOwner(", "if (!fitsInstalledProjection(",
                      "binding.atlas.ownsReplay("):
            self.assertLess(project.index(guard), decision)
        self.assertNotIn("RetainedArchiveProjection.undoDeadline(", project)
        self.assertLess(decision, project.index("newFeed("))
        self.assertLess(project.index("clearProjection = projection"), project.index("scheduleCameraRetirement("))
        self.assertLess(retirement.index("cameraUndoJob?.cancel()"),
                        retirement.index("projection.undoDeadlineMs ?: return"))

    def test_director_readd_does_not_require_a_running_cleanup_job(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        installed = app.split("private fun installedCameraProjection(", 1)[1].split(
            "private fun retainedPreviewReady(", 1)[0]
        self.assertNotIn("ownsCameraRetirement", installed)
        for guard in ("compositionHandoffOwner != null", "compositionReleaseGateOwner != null",
                      "cameraPublication != null", "cameraRetirementOutputAllowed(projection)",
                      "activeClearProjection(owner.installedArchiveAtlas)"):
            self.assertIn(guard, installed)
        reveal = app.split("private fun directorRetainedProjection(", 1)[1].split(
            "private fun directorReadyRetainedCameras(", 1)[0]
        self.assertIn("installedCameraProjection(contentId)", reveal)
        self.assertNotIn("currentCameraRetirement(contentId)", reveal)
        self.assertIn("if (archiveCompositionStarting", reveal)
        preempt = app.split("private fun prioritizeDirectorEvent(", 1)[1].split(
            "private fun noteDirectorCameraPublication(", 1)[0]
        maintenance = app.split("private fun currentCameraMaintenance(",1)[1].split(
            "private fun installedCameraProjection(",1)[0]
        for guard in ("currentCameraRetirement(contentId)", "ownsCameraRetirement(it.qualityUpgrade)",
                      "it.removed.isEmpty()", "it.visiblePreviewHeights.isNotEmpty()", "it === upgrade"):
            self.assertIn(guard,maintenance)
        yield_edit = app.split("private fun prioritizeCameraEdit(",1)[1].split(
            "private var retentionPressureUntilMs",1)[0]
        self.assertLess(yield_edit.index("retainIncumbentDuringSupersession("),
                        yield_edit.index("yieldCameraRetirement(ticket)"))
        self.assertIn("if (upgrade) projection.qualityUpgrade else projection.retirement",yield_edit)
        for guard in ("currentCameraMaintenance(", "directorMayStartCamera()", "directorCutHasReserve(",
                      "directorOfferCompatible(", "projection.yieldedToDirector"):
            self.assertLess(preempt.index(guard), preempt.index("prioritizeCameraEdit("))

    def test_build29_committed_picker_and_apply_share_projection_and_authority_guards(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        fit = app.split("private fun fitsInstalledProjection(",1)[1].split("private fun reservePickerUndo(",1)[0]
        for guard in ("settings::hasQualityOverride", "localHeights(", "archive.actualSourceDimensions",
                      "return RetainedArchiveProjection.admitted(binding.tiles"):
            self.assertIn(guard, fit)
        reserve = app.split("private fun reservePickerUndo(",1)[1].split("private fun warmPickedMetadata(",1)[0]
        for guard in ("sheet.selected.map", "slot.offer!=", "!fitsInstalledProjection(", "network==DefaultNetworkEpoch.snapshot()",
                      "owner.archiveSceneSession===archive", "principal.entitlement==entitlement", "picker===sheet"):
            self.assertIn(guard, reserve)
        for method in ("fun togglePick(", "fun planVScenarioPickerSelect("):
            body = app.split(method,1)[1].split("warmPickedMetadata(sheet",1)[0]
            self.assertIn("sheet.undoReservation=reservePickerUndo(sheet)",body)
        self.assertEqual(2, app.count("=reservePickerUndo(sheet)"))
        self.assertIn("picker?.undoReservation?.remainingMs(projection.retirement", app)

    def test_build29_staged_removal_requires_the_live_publication_and_active_splice(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        stage = app.split("expansion.mask.staged(capture)",1)[1].split("expansion?.mask?.endStage(capture)",1)[0]
        for guard in ("cameraPublication===publishing", "archiveSceneSession===previousScene",
                      "archiveVideoGraph===previousVideoGraph", "reduceArchiveVideoSplice("):
            self.assertIn(guard,stage)
        remove = app.split("private fun hideDuringExpansion(",1)[1].split("private fun projectFiniteArchiveSelection(",1)[0]
        self.assertLess(remove.index("ids, handoff)) return false"), remove.index("tiles.removeAll(remove)"))

    def test_single_camera_replacement_checks_existing_picture_before_composition(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        switch = app.split("private fun switchFeed(",1)[1].split("switchJob.invokeOnCompletion",1)[0]
        reuse = switch.index("projectFiniteArchiveSelection(")
        self.assertLess(switch.index("streamFor("),reuse)
        self.assertLess(switch.index("awaitCameraPublication("),reuse)
        self.assertLess(switch.index("rejectIncompatibleProgrammeSelection("),reuse)
        self.assertLess(reuse,switch.index("startArchiveSingleDecoderComposition("))
        self.assertIn("selectionTransitions.accept(transition)",switch[reuse:switch.index("val old = requestedOwner")])
        project = app.split("private fun projectFiniteArchiveSelection(",1)[1].split("private fun scheduleCameraRetirement",1)[0]
        self.assertLess(project.index('if (hidden.offer != offer) return decline("OFFER_CHANGED")'),project.index("exchangeSlot("))
        self.assertLess(project.index("if (!fitsInstalledProjection("),project.index("tiles.removeAll(freed)"))

    def test_a401_keeps_ordinary_owner_across_replay_seek_and_atlas_rebind(self):
        runner = contents("app/src/main/java/app/grandvisor/PlanRProductionBenchmark.kt")
        launch = runner.split("private suspend fun executeScenarios(", 1)[1].split("ScenarioRun(app, view)", 1)[0]
        self.assertIn("if (!a401Suite) app.bindOrdinaryReplay(false)", launch)
        snapshot = runner.split("private class ScenarioRun(", 1)[1].split("var configuration=configurationNow()", 1)[0]
        self.assertIn("val a401=a401Suite", snapshot)
        self.assertIn("if (a401) app.manualSelectionCandidate else app.rustSelectionCandidateEnabled", snapshot)
        self.assertIn("configurationNow()!=configuration||app.settings.clearSceneSurfaceExperiment", runner)

    def test_replay_rebind_follows_the_installed_scene_without_retiring_cache(self):
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        owner = viewer.split("fun OrdinaryReplayOwners(", 1)[1].split("@Composable", 1)[0]
        self.assertIn("DisposableEffect(app, ordinaryReplay)", owner)
        self.assertIn("if (ordinaryReplay) app.singleDecoderScenePlayer?.installedArchiveAtlas else null", owner)
        retry = owner.split("LaunchedEffect(app, ordinaryReplay, installed)", 1)[1]
        self.assertLess(retry.index("app.awaitOrdinarySelection()"), retry.index("app.bindOrdinaryReplay(true)"))
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        wait = state.split("suspend fun awaitOrdinarySelection()", 1)[1].split("fun bindOrdinaryReplay(", 1)[0]
        self.assertIn("while (awaitingOrdinarySelection())", wait)
        self.assertIn("combine(playbackWork.pendingSeek.busySignal, selectionTransitions.busySignal)", wait)
        self.assertIn("seek, edit -> seek || edit", wait)
        self.assertIn(".first { !it }", wait)
        self.assertNotIn("delay(", wait)
        self.assertNotIn("app.bindOrdinaryReplay(false)", retry)

    def test_selection_counters_survive_recoverable_failure_and_cancellation(self):
        runner=contents("app/src/main/java/app/grandvisor/PlanA2AutomaticRunner.kt")
        attempt=runner.split("var selectionCompleted = false",1)[1].split("if(pair.factor!=",1)[0]
        operation,cleanup=attempt.split("} finally {",1)
        self.assertLess(operation.index("val failure=select("),operation.index("selectionCompleted = true"))
        self.assertIn("PlanA2ActivationEvidence.finishWindow(window)",cleanup)
        self.assertIn("PROCESS_CPU_DURING_INCOMPLETE_SELECTION",cleanup)
        self.assertIn("transitionA.optString(\"scope\")==transitionScope",runner)
        self.assertIn("countsA.optLong(fallback,-1L)==0L",runner)

    def test_clear_control_router_has_one_platform_consumer_per_opcode(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        for op, consumer in enumerate(("applyQualityChoice", "applyAudioChoice", "applySpeedChoice",
                                       "applyDecoderMode", "applyFullSceneCast", "applyLayoutChoice"), 1):
            self.assertEqual(1, state.count(f"controls.dispatch({op},"))
            tail = state.split(f"controls.dispatch({op},", 1)[1].split(f"private fun {consumer}", 1)[0]
            self.assertEqual(1, tail.count(consumer + "("))
            self.assertEqual(2, state.count(consumer + "("))
        self.assertNotIn("receipt==null || selectionTransitions.claimEffect", state)
        self.assertEqual(2, state.count("selectionTransitions.reservePlaybackEffect("))
        self.assertEqual(2, state.count("selectionTransitions.claimEffect(receipt)"))

    def test_catalogue_reads_are_capped_and_disconnected_by_caller_cancellation(self):
        api=contents("app/src/main/java/app/grandvisor/F1TvApi.kt")
        self.assertIn("private val openConnection: (URL) -> HttpURLConnection",api)
        self.assertIn("CoroutineStart.UNDISPATCHED",api)
        self.assertIn("fun disconnectOwned()",api)
        self.assertIn("try { awaitCancellation() } finally { disconnectOwned() }",api)
        self.assertIn("retirement.cancel()",api)
        self.assertIn("retirement.cancel()\n            disconnectOwned()",api)
        self.assertIn("currentCoroutineContext().ensureActive()",api)
        self.assertIn("declared > MAX_RESPONSE_BYTES",api)
        self.assertIn("count > MAX_RESPONSE_BYTES - out.size()",api)
        self.assertNotIn("readText()",api)
        fault=contents("app/src/test/java/app/grandvisor/F1TvApiConnectionOwnershipTest.kt")
        for case in ("cancellingOwningCoroutineDisconnectsTheBlockingRequest",
                     "declaredOversizeBodyIsRejectedBeforeReadingAndConnectionCloses",
                     "unknownLengthBodyStillStopsAtExactResponseCap"):
            self.assertIn(case,fault)

    def test_catalogue_pages_and_capture_launch_use_exact_current_owners(self):
        state=contents("app/src/main/java/app/grandvisor/AppState.kt")
        pages=state.split("private fun <T> loadCataloguePage(",1)[1].split("    /** Plays a catalog item",1)[0]
        self.assertIn("catalogueFlights.begin(key)",pages)
        self.assertLess(pages.index("currentCoroutineContext().ensureActive()"),pages.index("publish(loaded)"))
        self.assertIn("catalogueCurrent(generation,owner)&&catalogueFlights.isCurrent(flight.ticket)",pages)
        self.assertIn('loadCataloguePage("collection:$pageId"',pages)
        self.assertIn('loadCataloguePage("archive"',pages)
        invalidate=state.split("private fun invalidateCatalogue(",1)[1].split("private fun catalogueCurrent",1)[0]
        self.assertLess(invalidate.index("cataloguePageLoads.clear()"),invalidate.index("catalogueFlights.invalidate()"))
        self.assertLess(invalidate.index("catalogueFlights.invalidate()"),invalidate.index("retiredHome?.cancel()"))
        self.assertEqual(1, state.count("else playbackWork.prepareCapture(capture)"))
        self.assertEqual(2, state.count("else playbackWork.prepareCapture(capture, afterDrain = releaseGroup)"))
        self.assertEqual(3, len(re.findall(r"if\s*\(!playbackWork\.ownsCapture\(captureTicket\)\)", state)))
        clear = state.split("if (!playbackWork.ownsCapture(captureTicket))", 1)[1].split("if (retirement", 1)[0]
        self.assertLess(clear.index("pickerArchive?.close()"), clear.index("return"))
        self.assertEqual(4, len(re.findall(r"playbackWork.launchCapture\(scope,\s*captureTicket", state)))
        publisher=contents("app/src/main/java/app/grandvisor/cast/CastTimingPublisher.kt")
        self.assertGreaterEqual(publisher.count("currentTimingOverlayKey(app.timingOverlayOwner,app.timing)"),3)

    def test_native_engine_retirement_releases_registry_mutex_but_fences_admission(self):
        native=contents("native/architecture-g/src/jni_bridge.rs")
        close=native.split("fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeClose(",1)[1].split("fn Java_app_grandvisor_tiled_NativeStitchingEngine_nativeProtectedHeader",1)[0]
        self.assertLess(close.index("r.retirement.begin(handle)"),close.index("r.active.take()"))
        self.assertLess(close.index("r.active.take()"),close.index("\n        };\n        session.engine.request_close()"))
        self.assertLess(close.index("session.engine.request_close()"),close.index("ENGINE_UNPINNED.wait_while"))
        self.assertIn("Arc::strong_count(&session)>1",close)
        join = 'Arc::get_mut(&mut session).expect("drained engine").engine.close()'
        self.assertLess(close.index("drop(drained)"),close.index(join))
        self.assertLess(close.index(join),close.index("drop(session)"))
        self.assertLess(close.index("drop(session)"),close.index("r.retirement.finish(handle)"))
        admission=native.split("impl Admission {",1)[1].split("impl Drop for Admission",1)[0]
        self.assertLess(admission.index("if r.reserving || r.retirement.retiring() {return None;}"),
                        admission.index("r.reserving=true"))
        opening=native.split("fn open_session(",1)[1].split("#[no_mangle]",1)[0]
        self.assertLess(opening.index("Admission::reserve() else {return BACKPRESSURE;}"),
                        opening.index("if r.active.is_some()||r.retirement.retiring(){return BACKPRESSURE;}"))
        self.assertLess(opening.index("if r.active.is_some()||r.retirement.retiring(){return BACKPRESSURE;}"),opening.index("Engine::new_atlas"))
        self.assertIn("if r.retirement.retiring(){return usize::MAX;}",native)
        self.assertIn("if r.reserving || r.retirement.retiring(){return std::ptr::null_mut();}",native)
        archive=contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        close_base = archive.split("private fun closeBase(publishedVideo: Boolean)", 1)[1].split(
            "private fun ", 1
        )[0]
        retire_graph = archive.split("internal fun retireAfterPlayerRelease(", 1)[1].split(
            "private fun closeBase(", 1
        )[0]
        for body, owner in ((close_base, "retirement"), (retire_graph, "steps")):
            retirement = re.search(
                r"synchronized\(cacheLock\)\s*\{\s*"
                rf"{owner}\.run\s*\{{\s*preparedHandoff\.clear\(\)\s*\}}\s*"
                rf"{owner}\.run\s*\{{\s*recoveryPredecessor\.clear\(\)\s*\}}\s*\}}", body,
            )
            self.assertIsNotNone(retirement)
            later = "retirement.run { releaseOwner(publishedVideo) }" if owner == "retirement" else "steps.finish()"
            self.assertLess(retirement.end(), body.index(later))
        self.assertIn("if (!publishedVideo) return shutdown()",archive)
        self.assertLess(archive.index("if (remaining == 0) { closed = true"),archive.index("ArchiveSpliceCleanup.process.retire"))

    def test_optional_playback_trim_keeps_cast_and_new_owner_generations(self):
        activity=contents("app/src/main/java/app/grandvisor/MainActivity.kt")
        start=activity.split("override fun onStart()",1)[1].split("override fun onStop()",1)[0]
        trim=activity.split("private fun trimOptionalPlaybackMemory(",1)[1].split("override fun onTrimMemory",1)[0]
        memory=activity.split("override fun onTrimMemory",1)[1].split("/** Back in front",1)[0]
        self.assertIn("optionalTrimGeneration++",start)
        self.assertIn("if (!ownsController()) return",trim)
        self.assertIn("if (!::app.isInitialized || app.retainForCast()) return",trim)
        self.assertLess(trim.index("generation != optionalTrimGeneration"),trim.index("Media3MemoryOwners.trimMedia3Pools()"))
        self.assertLess(trim.index("generation != optionalTrimGeneration"),trim.index("Media3MemoryOwners.trimUnused()"))
        self.assertIn("idle && generation == optionalTrimGeneration",trim)
        self.assertIn("level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> trimOptionalPlaybackMemory()",memory)
        self.assertIn("foregroundPressure -> trimOptionalPlaybackMemory(media3Only = true)",memory)
        self.assertIn("::app.isInitialized && ownsController() && !app.retainForCast()",memory)

    def test_local_progressive_delivery_is_generation_fenced_and_native_packaged(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        stream = contents(base + "ProgressiveCmafLocalRead.kt")
        session = contents(base + "HevcArchiveVodSession.kt")
        capture = contents(base + "ProgressiveNetworkCapture.kt")
        native = contents("native/architecture-g/src/clear_atlas.rs")
        self.assertIn("NativeProgressiveDownload.deliveryUnitOwned", capture)
        self.assertIn("NativeFragmentLease.fromProgressive(header.long,header.int)",capture)
        self.assertIn("deliveryOrdinal++",capture)
        self.assertIn("earlyReader::canOffer",session)
        self.assertIn("NativeProgressiveDownload.splitParentHeaders", session)
        self.assertIn("earlyReader.offer(ordinal,unit", session)
        self.assertIn("progressive?.let { load ->", session)
        self.assertIn("productionEpoch==epoch", session)
        self.assertIn("view.matches(ordinal,proof.size,proof.digest)", stream)
        self.assertIn("eligible()=accepts() && ordinal==proofs.size",stream)
        self.assertLess(stream.index("val proof=ProgressiveUnitProof(unit.size,digestLease(unit))"),stream.index("if (!eligible() || ordinal==0"))
        self.assertIn("queuedBytes",stream)
        self.assertIn("unit.lease.close()",stream)
        self.assertIn("Progressive parent failed after early publication", stream)
        self.assertIn("first_delivery_unit", native)
        self.assertIn("continuation_unit", native)
        self.assertIn("clear_cmaf::unit_range",native)
        self.assertIn("preflight=true",session)
        self.assertIn("installColdProgressiveInit",session)
        self.assertIn("nativeClear.publish(capture.epoch)",session)
        self.assertIn("unit.inspect(report)",session)
        self.assertIn("candidate.preparedTransfer()",session)
        self.assertIn('PreparedTransfer.QUEUED_NATIVE_UNIT -> "COLD_QUEUED_NATIVE_UNIT_TRANSFER"',session)
        self.assertIn('PreparedTransfer.VALIDATED_PARENT -> "COLD_VALIDATED_PARENT_TRANSFER"',session)
        self.assertNotIn('"COLD_NATIVE_PREFIX_TRANSFER"',session)
        self.assertIn("noteProgressiveFirstRenderedFrame(renderTimeMs, eventTime.eventPlaybackPositionMs)",contents("app/src/main/java/app/grandvisor/FeedPlayer.kt"))
        self.assertIn("match_timing(&metadata(a)", native)
    def test_screenshot_independent_native_prefix_unit_never_publishes_incomplete_parent(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        atlas = contents("native/architecture-g/src/clear_atlas.rs")
        prefix = atlas.split("pub(crate) fn first_independent_unit(",1)[1].split("pub fn finish(",1)[0]
        self.assertIn("!layout.terminal_mdat",prefix)
        self.assertIn("independent_idr(first.bytes,source.nal_prefix)",prefix)
        self.assertIn("Fragment::parse(&unit,&init)",prefix)
        self.assertIn("parsed.bytes!=data",prefix)
        self.assertIn("self.feeds.iter().all(|f|f.bytes.len()==f.total)",prefix)
        self.assertIn("size>max_bytes || size>self.limit",prefix)
        stream = contents(base + "ProgressiveNetworkCapture.kt")
        self.assertIn("exactExtents.all{it}",stream)
        self.assertIn("NativeProgressiveDownload.proveFirstIndependentUnit(handle,1024*1024)",stream)
        self.assertIn("PACKAGED_AND_REPARSED_IDR_NOT_PLAYBACK",stream)
        self.assertIn("NativeProgressiveDownload.finishOwned(owned,incremental)",stream)
        reader = contents(base + "CmafHttpReader.kt")
        self.assertIn("declare(candidate,false)",reader)
        self.assertIn("declare(exact,",reader)
        declaration=reader.split("fun declare(",1)[1].split("fun offerProtected(",1)[0]
        self.assertLess(declaration.index("progressiveBorrow=bytes"),declaration.index("progressive.declaredBuffer(bytes,exact)"))

    def test_screenshot_production_composition_api_has_no_reference_callback(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        bridge = contents(base + "NativeClearArchiveBridge.kt")
        production = bridge.split("fun composeProduction(",1)[1].split("private fun nativeGeometry(",1)[0]
        self.assertNotIn("reference:",production)
        self.assertNotIn("composeOnWorker(",production)
        self.assertIn("check(requireNativeOutput)",production)
        self.assertIn("composeNativeOnly(",production)
        fixture = bridge.split("private fun composeOnWorker(",1)[1]
        self.assertIn('check(!requireNativeOutput) { "Reference worker is fixture-only" }',fixture)
        archive = contents(base + "HevcArchiveVodSession.kt")
        rolling = contents(base + "ClearCmafArchiveComposition.kt")
        self.assertIn("if (requireNativeOutput) return nativeClear.composeProduction",archive)
        self.assertIn("if (productionNative) nativeClear.composeProduction",rolling)
    def test_screenshot_progressive_direct_input_and_observed_fallback(self):
        jni=contents("native/architecture-g/src/jni_bridge.rs")
        push=jni.split("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_push(",1)[1].split("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_finishOwned(",1)[0]
        self.assertNotIn("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_finish(",jni)
        self.assertIn("stream.push_with",push)
        self.assertIn("get_byte_array_region(&data,offset,dst)",push)
        self.assertNotIn("vec![0u8;count as usize]",push)
        atlas=contents("native/architecture-g/src/clear_atlas.rs")
        self.assertIn("self.bytes.truncate(start)",atlas)
        self.assertIn("if end>self.total || end>self.bytes.capacity()",atlas)
        self.assertIn("input.append_with(count,fill)?",atlas)
        transport=contents("app/src/main/java/app/grandvisor/PlanRMediaTransport.kt")
        self.assertIn('marker.fallback=true;request?.fallback="INELIGIBLE_NATIVE";observedOrdinary()',transport)
        self.assertIn('marker.fallback=true;request?.fallback="CRONET_UNAVAILABLE";observedOrdinary()',transport)
        self.assertIn("check(selected is NativePlanRMediaSource && PlanRProduction.canUseNativeAdmissionFallback(admission.code))",transport)
        self.assertIn("fallbackRoute=${marker.fallback}",transport)
        profile=contents("app/src/main/java/app/grandvisor/PlanRProductionProfile.kt")
        self.assertIn("!usedFallback&&actual==expected",profile)

    def test_strict_progressive_rejection_recovers_using_complete_rust(self):
        bridge = contents("app/src/main/java/app/grandvisor/tiled/NativeClearArchiveBridge.kt")
        strict = bridge.split("private fun composeNativeOnly(",1)[1].split("private fun detachEngineForReplacement()",1)[0]
        self.assertIn("fun validateOutput(out: NativeClearArchiveJob.WindowOutput)", strict)
        self.assertIn("fragment.sampleTimings.size == fragment.sampleCount", strict)
        self.assertIn("source.sampleTimings.size == source.sampleCount", strict)
        recovery = strict.split("var validatedReuse:",1)[1].split("while (output == null)",1)[0]
        self.assertIn("validatedReuse = validateOutput(requireNotNull(output))", recovery)
        self.assertIn("catch (cancelled: java.io.InterruptedIOException)", recovery)
        self.assertIn("catch (cancelled: java.util.concurrent.CancellationException)", recovery)
        self.assertIn("output?.wipe()", recovery)
        self.assertIn("output = null", recovery)
        self.assertIn("progressiveReuse.reset()", recovery)
        self.assertIn("progressive = false", recovery)
        self.assertIn("OWNED_PREFIX_VALIDATION_RETRY_COMPLETE_RUST", recovery)
        self.assertIn("NativeClearArchiveJob.executeWindow", strict)
        self.assertIn("validatedReuse ?: validateOutput(out)", strict)
        self.assertNotIn("reference()", recovery)

    def test_progressive_owned_finish_does_not_copy_full_media_through_jni(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        stream = contents(base + "ProgressiveNetworkCapture.kt")
        lease = contents(base + "NativeFragmentLease.kt")
        jni = contents("native/architecture-g/src/jni_bridge.rs")
        arena = contents("native/architecture-g/src/fragment_storage.rs")
        owned = jni.split("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_finishOwned(",1)[1].split("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_close(",1)[0]
        self.assertIn("stream.finish()",owned)
        self.assertIn("adopt_progressive(packet,offset",owned)
        self.assertIn("incremental.saturating_sub(committed)",owned)
        self.assertIn("byte_array_from_slice(&descriptor)",owned)
        self.assertNotIn("byte_array_from_slice(&packet)",owned)
        pending=jni.split("impl Drop for PendingFragment",1)[1].split("struct DownloadClaim",1)[0]
        self.assertIn("if self.0>0 {crate::fragment_storage::release(self.0);}",pending)
        self.assertLess(pending.index("!e.staged && !e.closing"),pending.index("self.0=0"))
        self.assertLess(pending.index("!confirm()"),pending.index("self.0=0"))
        self.assertLess(owned.index("adopt_progressive(packet,offset"),owned.index("let lease=PendingFragment(id)"))
        self.assertLess(owned.index("let lease=PendingFragment(id)"),owned.index("byte_array_from_slice(&descriptor)"))
        self.assertLess(owned.index("let value=result.ok()?"),owned.index("lease.publish(handle,||true)?"))
        self.assertLess(owned.index("lease.publish(handle,||true)?"),owned.index("Some(value.into_raw())"))
        unit=jni.split("fn Java_app_grandvisor_tiled_NativeProgressiveDownload_deliveryUnitOwned(",1)[1].split("#[no_mangle]",1)[0]
        self.assertLess(unit.index("let lease=PendingFragment(id)"),unit.index("byte_array_from_slice(&descriptor)"))
        self.assertLess(unit.index("let value=result.ok()?"),unit.index("lease.publish(handle,||stream.confirm_delivery(ordinal))?"))
        self.assertIn("NativeProgressiveDownload.finishOwned(owned,incremental)",stream)
        self.assertIn("WindowOutput(init,emptyList(),nativeMedia=owned)",stream)
        self.assertIn("NativeFragmentLease.fromProgressive(id,mediaSize)",stream)
        self.assertIn("fun matches(other: NativeFragmentLease)",lease)
        self.assertIn("a.adopt_progressive(packet, offset, incremental)",arena)
        self.assertIn("let mut pending = Some(packet)",arena)
        self.assertIn("Admission::Progressive(incremental), || pending.take()",arena)
        self.assertIn("if let Some(mut unused) = pending { unused.fill(0); }",arena)
        self.assertIn("MAX_QUEUE_BYTES.saturating_sub(self.pinned_capacity(&self.unit_birth)+self.wiping_units)",arena)
        self.assertIn("MAX_HANDOFF_BYTES.saturating_sub(self.pinned_capacity(&self.parent_birth)+self.wiping_parents)",arena)
        release=arena.split("pub fn release(id: i64)",1)[1].split("pub fn trim()",1)[0]
        self.assertLess(release.index("a.detach(id)"), release.index("drop(a)"))
        self.assertLess(release.index("drop(a)"), release.index("Arena::wipe(&mut bytes)"))
        self.assertLess(release.index("Arena::wipe(&mut bytes)"), release.index("a.finish_release(id,bytes)"))
        self.assertIn("capacity > MAX_BYTES.saturating_sub(self.charged)",arena)
        self.assertIn("capacity > incremental",arena)
        self.assertNotIn("NativeProgressiveDownload.finish(owned)",stream)

    def test_no_new_direct_reference_stitching_entry_points(self):
        # Scan all production Kotlin/Java files, not merely the current player.
        # Reference implementations remain available for explicit differential tests.
        main = ROOT / "app/src/main/java"
        allowed = {
            "HevcClearCmafGridComposer.compose": {
                "app/grandvisor/tiled/HevcArchiveVodSession.kt",
                "app/grandvisor/tiled/ClearCmafArchiveComposition.kt",
            },
            "HevcOutputParameterSetWriter.generate": {
                "app/grandvisor/tiled/HevcTizenGridComposer.kt",
                "app/grandvisor/tiled/ProtectedHevcLiveComposition.kt",
            },
            "ProtectedHevcLiveComposition.selectFeeds": set(),
        }
        for path in main.rglob("*"):
            if path.suffix not in {".kt", ".java"}:
                continue
            body = path.read_text(encoding="utf-8")
            relative = path.relative_to(main).as_posix()
            for entry, files in allowed.items():
                cls, method = entry.split(".")
                pattern = r"\b" + re.escape(cls) + r"\s*\.\s*" + re.escape(method) + r"\s*\("
                if re.search(pattern, body):
                    self.assertIn(relative, files, msg=f"Unexpected stitching entry: {entry} in {relative}")

    def test_plan_s_completed_progressive_reuse_requires_exact_source_and_periodic_proof(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        bridge = contents(base + "NativeClearArchiveBridge.kt")
        stream = contents(base + "ProgressiveNetworkCapture.kt")
        gate = contents(base + "ProgressiveReuseGate.kt")
        strict = bridge.split("private fun composeNativeOnly(",1)[1].split("private fun detachEngineForReplacement()",1)[0]
        self.assertIn("streamed.matchesSources(inits,media)",strict)
        self.assertIn("progressiveReuse.allows(trial,selected.epoch,exactPrior)",strict)
        self.assertIn("output = checkNotNull(streamed).takeWindow()",strict)
        self.assertIn("val out = if(streamMatches){",bridge)
        self.assertIn("checkNotNull(streamed).takeWindow()",bridge.split("val out = if(streamMatches){",1)[1].split("} else run {",1)[0])
        self.assertNotIn("checkNotNull(streamed).take()",bridge)
        self.assertIn("requireClear(fragment)",strict)
        self.assertIn("streamed.matchesNative(out.initialization, out)",strict)
        self.assertIn("networkPrefixReused=$reusedProgressive",strict)
        self.assertIn("earlyPlayback=false",strict)
        self.assertIn("sourceBuffers[it] === media[it][0]",stream)
        self.assertIn("sourceInits[it].contentEquals(inits[it])",stream)
        self.assertIn("directCount < maxDirect",gate)
        self.assertIn("progressiveReuse.reset()",bridge)
        self.assertIn("require(!requireNativeOutput || direct)",contents(base + "NativeProtectedPlan.kt"))

    def test_revised_scope_strict_entry_points_and_batched_scene(self):
        b = "app/src/main/java/app/grandvisor/"
        state = contents(b + "AppState.kt")
        cast = contents(b + "cast/NativeComposedCastSession.kt")
        capture = contents(b + "tiled/F1ArchiveFeedCapture.kt")
        protected = contents(b + "tiled/ProtectedHevcLiveComposition.kt")
        scene = contents(b + "scene/SingleDecoderSceneView.kt")
        progressive = contents("native/architecture-g/src/progressive_network.rs")
        self.assertNotIn("ProtectedHevcLiveComposition.selectFeeds(", state)
        self.assertNotIn("ProtectedHevcLiveComposition.selectFeeds(", cast)
        self.assertIn("nativeContext: android.content.Context,", protected.split("fun selectProductionFeeds(",1)[1].split("fun selectFeeds(",1)[0])
        self.assertIn("startupContext ?: nativeContext", capture)
        self.assertIn("GL_TRIANGLES, 0, triangleBatch.vertexCount", scene)
        self.assertIn("lastSyncLatchNs <= lastSyncSubmitted", scene)
        self.assertIn("packet:&mut packet,start,ceiling", progressive)
        self.assertIn("finish_to", progressive)
        self.assertNotIn("result.fill(0);Ok(packet)", progressive)

    def test_plan_s_independent_parts_are_native_and_authorized(self):
        base = "app/src/main/java/app/grandvisor/"
        session = contents(base + "tiled/HevcArchiveVodSession.kt")
        rolling = contents(base + "tiled/ClearCmafArchiveComposition.kt")
        bridge = contents(base + "tiled/NativeClearArchiveBridge.kt")
        self.assertIn("PlanSIndependentParts.plan(parent.startUs,parent.durationUs,metadata)", session)
        self.assertIn("PlanSRapEvidence.hasAlignedInitialIdr(candidates)", session)
        self.assertIn("if (units == null) result += parent", session)
        self.assertIn("parentRequestIssued=false", session)
        self.assertIn("mixed?.cells ?: if (fullPictures)", rolling)
        self.assertIn("produced.verifiedInitialization ?: CmafBoxInspector.inspect", rolling)
        self.assertIn("if (requireNativeOutput) return", bridge.split("fun disable(",1)[1].split("fun invalidateForSeek",1)[0])

    def test_plan_s_actual_position_cache_and_first_read_fast_path(self):
        base = "app/src/main/java/app/grandvisor/"
        session = contents(base + "tiled/HevcArchiveVodSession.kt")
        state = contents(base + "AppState.kt")
        player = contents(base + "FeedPlayer.kt")
        benchmark = contents(base + "PlanRProductionBenchmark.kt")
        transport = contents(base + "PlanRMediaTransport.kt")
        pin = session.split("internal fun tryRetainCachedHandoffAt", 1)[1].split("// S-26:", 1)[0]
        self.assertIn("cache.readLease(number)", pin)
        self.assertNotIn("delivery.obtain", pin)
        self.assertIn("session.tryRetainCachedHandoffAt(target)", state)
        self.assertIn("session.tryRetainCachedHandoffAt(observed)", state)
        fast = session.split("private fun localSegmentLease", 1)[1].split("private fun <T> requestSegment", 1)[0]
        self.assertLess(fast.index("return prepared"), fast.index("return requestSegment"))
        self.assertIn("productionEpoch != epoch", fast)
        self.assertIn("lifecycleUnchanged=$unchanged", player)
        self.assertIn("private suspend fun runScenarioMatrix", benchmark)
        self.assertIn("::guard,::select,::visuals,::seek,::resume,{count->qualityTransition(count)}", benchmark)
        self.assertIn("if (retired && !responseRecorded)", transport)

    def test_plan_s_progressive_rolling_storage_and_compatible_host(self):
        base = "app/src/main/java/app/grandvisor/"
        archive = contents(base + "tiled/HevcArchiveVodSession.kt")
        capture = contents(base + "tiled/ProgressiveNetworkCapture.kt")
        rolling = contents(base + "tiled/ClearCmafArchiveComposition.kt")
        player = contents(base + "FeedPlayer.kt")
        state = contents(base + "AppState.kt")
        cached = re.search(
            r"if\s*\(cachedSource\s*!=\s*null\)\s*progressiveFeed\?\.cached\(bytes,\s*hit\?\.usage\)",
            archive,
        )
        self.assertIsNotNone(cached)
        inspection = archive.rindex("HevcClearCmafGridComposer.InspectedMedia.inspect(bytes,", 0, cached.start())
        self.assertIn("require(report.errors.isEmpty()&&report.fragments.size==1)", archive[inspection:cached.start()])
        self.assertNotRegex(archive, r"if\s*\(cachedSource\s*!=\s*null\)\s*progressiveFeed\?\.decline\(")
        self.assertIn("arrived.set(index,bytes.size)", capture)
        self.assertIn("retainNativeArchiveMedia = windowCount == 1", rolling)
        self.assertIn("nativeMedia = nativeFragment", rolling)
        self.assertIn("nativeFragment?.close()", rolling)
        self.assertIn("current.matchesInitialization(next)", player)
        session = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        heap = contents("app/src/main/java/app/grandvisor/tiled/HeapFragmentLease.kt")
        self.assertIn("right.use { left.matches(right) }", session)
        self.assertIn("left.shared.bytes.contentEquals(right.shared.bytes)", heap)
        self.assertIn("if (!retainCompatibleHostDecoder || it !== host)", state)
        self.assertIn("observedActiveVideoDecoders != 0", state)
        self.assertIn("actualReuse=UNVERIFIED", state)

    def test_m53_all_current_player_construction_paths_use_named_policy(self):
        root = ROOT / "app/src/main/java"
        found = {}
        for path in root.rglob("*.kt"):
            source = path.read_text(encoding="utf-8")
            if "ExoPlayer.Builder(" in source:
                found[path.name] = source.count("ExoPlayer.Builder(")
                if path.name == "DirectSourcePreload.kt":
                    self.assertIn(".setLoadControl(loadControl)", source)
                    self.assertIn("builder.buildExoPlayer(ExoPlayer.Builder(context))", source)
                    self.assertIn("PRELOAD_STATUS_SOURCE_PREPARED", source)
                    self.assertNotIn("specifiedRangeLoaded", source)
                    self.assertIn("PitwallPlayerMemoryPolicy.loadControl(", contents("app/src/main/java/app/grandvisor/FeedPlayer.kt"))
                else:
                    self.assertEqual(source.count("ExoPlayer.Builder("),
                                     source.count("PitwallPlayerMemoryPolicy.build("), path.name)
        self.assertEqual(found, {"FeedPlayer.kt": 1, "DirectSourcePreload.kt": 1, "AppState.kt": 1,
                                 "PitwallReceiverActivity.kt": 1, "HevcComposedPlayback.kt": 1})
        for path in root.rglob("*.kt"):
            if path.name != "PitwallPlayerMemoryPolicy.kt":
                self.assertNotIn("DefaultLoadControl.Builder()", path.read_text(encoding="utf-8"), path.name)

    def test_m51_m52_unknown_driver_retirement_and_adaptive_envelope_are_explicit(self):
        base = "app/src/main/java/app/grandvisor/"
        factory = contents(base + "ComposedCodecBufferFactory.kt")
        self.assertIn("configured(MediaFormat.KEY_MAX_WIDTH)", factory)
        self.assertIn("configured(MediaFormat.KEY_MAX_HEIGHT)", factory)
        self.assertIn("vendorPoolBytes=NOT_MEASURED", factory)
        for name in ("SingleDecoderSceneView.kt", "ProtectedDecoderSceneView.kt"):
            self.assertIn("remove(graphicsOwnerId, steps.failedCount)", contents(base + "scene/" + name))
        self.assertIn("sceneUnverifiedRetirements", contents(base + "scene/SceneGraphicsOwners.kt"))

    def test_receiver_surface_and_independent_tower_generation_wiring(self):
        base = "app/src/main/java/app/grandvisor/"
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        self.assertIn("PlayerView.switchTargetView(next, old, replacement)", receiver)
        self.assertIn("standardLifecycle.acknowledge(output, renderTimeMs)", receiver)
        self.assertIn("DirectSurfaceRecovery.Action.REBIND", receiver)
        self.assertIn("if (player !== current || standardOwner?.owns(view) != true)", receiver)
        self.assertIn('retire("standard-view") { standard?.close() }', receiver)
        timing = contents(base + "cast/CastTimingReceiver.kt")
        layer = contents(base + "cast/CastTimingLayer.kt")
        self.assertIn("towerFrame = null; towerGeometry = null", timing)
        self.assertIn("towerGeometry = geometry?.takeIf", timing)
        self.assertIn("val f = state.towerFrame", layer)
        self.assertIn("state.towerGeometry?.takeIf", layer)

    def test_archive_native_publication_and_user_thermal_override(self):
        base = "app/src/main/java/app/grandvisor/"
        archive = contents(base + "tiled/HevcArchiveVodSession.kt")
        job = contents(base + "tiled/NativeClearArchiveJob.kt")
        lease = contents(base + "tiled/NativeFragmentLease.kt")
        cache = contents(base + "tiled/ArchiveBufferPolicy.kt")
        engine = contents(base + "tiled/NativeStitchingEngine.java")
        self.assertIn("retainNativeArchiveMedia = true", archive)
        self.assertIn("cache.putNative(", archive)
        self.assertIn("NativeFragmentLease.fromEngine", job)
        self.assertIn("engine.readToFragment", lease)
        self.assertIn("native.readTo", cache.replace("requireNotNull(native).", "native."))
        self.assertIn("if (!libraryReady) return null", engine)
        self.assertIn("segmentLease(", contents(base + "cast/SceneCastRelay.kt"))
        self.assertIn("ARCHIVE_PARKED", contents(base + "FeedPlayer.kt"))
        self.assertIn('getBoolean("thermalPlaybackAdaptation", true)', contents(base + "Settings.kt"))
        self.assertIn("setThermalPlaybackAdaptation", contents(base + "Sheets.kt"))
        self.assertIn("playbackThermalStatus", contents(base + "AppState.kt"))
        self.assertIn("effectiveStatus", contents(base + "AdaptivePlaybackCadence.kt"))
        for name in ("SingleDecoderSceneView.kt", "ProtectedDecoderSceneView.kt"):
            scene = contents(base + "scene/" + name)
            self.assertIn("pendingAgeNs = frameDemand.pendingAgeNs", scene)
            self.assertIn("SceneBufferQueueEvidence.cadenceFields", scene)
        self.assertIn('name: "android.heapprofd"', contents("docs/perfetto/pitwall-memory.cfg"))

    def test_gc_shared_forecast_and_unique_owner_accounting(self):
        archive = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        relay = contents("app/src/main/java/app/grandvisor/cast/RelayResourceStore.kt")
        diagnostic = contents("app/src/main/java/app/grandvisor/ProcessMemoryDiagnostic.kt")
        fixture = contents("native/architecture-g/src/bin/gb_clear_grid.rs")
        before, prebuild = archive.split("internal fun prebuildUpcomingCut(", 1)
        prebuild, after = prebuild.split("private fun prebuiltWindow(", 1)
        self.assertEqual((before + after).count("SpeculativeMemoryAdmission.process.tryReserve("), 3)
        self.assertEqual(prebuild.count("SpeculativeMemoryAdmission.process.tryReserve("), 1)
        self.assertLess(prebuild.index("SpeculativeMemoryAdmission.limit(memory)"),
                        prebuild.index("NativeProgressiveDownload.openStaged("))
        self.assertIn("store.resume(target,prebuildSession,epoch,donor,owners) ?: openDraft()", prebuild)
        self.assertLess(prebuild.index("parked = store.park(draft)"),
                        prebuild.index("NativeProgressiveDownload.incumbentRows(handle)"))
        self.assertIn("Triple(handle,receipts,draft.reservation).also { handedOff = true }", prebuild)
        self.assertIn("if (!handedOff && !parked) store.discard(draft)", prebuild)
        self.assertIn("finally { input.bytes.fill(0) }", prebuild)
        self.assertIn("reservation.close()", prebuild)
        self.assertIn("SpeculativeMemoryAdmission.limit(fresh)", archive)
        self.assertIn("SpeculativeMemoryAdmission.limit(currentMemory)", archive)
        self.assertIn("reservation?.close()", archive)
        self.assertIn("cache.trimBehind(number)", archive)
        self.assertIn("pinned.filterNot { it.current }", relay)
        self.assertIn("nativeEngineReservedBytes", diagnostic)
        self.assertIn("speculativePeakForecastBytes", diagnostic)
        self.assertIn("verify_native_lease_mode(packet, expected, false)", fixture)
        self.assertIn("verify_native_lease_mode(packet, expected, true)", fixture)
        self.assertIn("engine.allocated_payload_bytes(), pair", fixture)

    def test_gc_memory_ownership_diagnostics_and_speculative_gate(self):
        diagnostics = contents("app/src/main/java/app/grandvisor/DiagnosticLogs.kt")
        memory = contents("app/src/main/java/app/grandvisor/ProcessMemoryDiagnostic.kt")
        feed = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        archive = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        arena = contents("native/architecture-g/src/fragment_storage.rs")
        engine = contents("native/architecture-g/src/engine.rs")
        self.assertIn("ProcessMemoryDiagnostic.sample(context)", diagnostics)
        self.assertIn("if (token == generation) runCatching", diagnostics)
        self.assertIn("memory.totalPss", memory)
        self.assertIn("nativeFragmentArena=UNAVAILABLE", memory)
        factory = contents("app/src/main/java/app/grandvisor/PitwallPlayerMemoryPolicy.kt")
        self.assertIn("playbackAllocator, PitwallPlayerMemoryPolicy.Role.FEED, archiveForwardBuffers", feed)
        self.assertIn("receiverAllocator, PitwallPlayerMemoryPolicy.Role.RECEIVER", receiver)
        self.assertIn("DefaultLoadControl.Builder().setAllocator(allocator)", factory)
        self.assertIn("const val REBUFFER_FLOOR_MS = 2_000", factory)
        self.assertRegex(factory, r"DEFAULT_MIN_BUFFER_MS,\s*DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, 1_000, REBUFFER_FLOOR_MS")
        self.assertIn("setBufferDurationsMs(5_000, 15_000, 1_000, REBUFFER_FLOOR_MS)", factory)
        self.assertEqual(archive.count("cache.canSpeculate("), 5)
        self.assertIn("!cache.canSpeculate(candidate,output)", archive)
        self.assertIn("!cache.canSpeculate(candidate, sizes.output)", archive)
        self.assertIn("if (!cache.canSpeculate(candidate, currentSizes.output)) break", archive)
        self.assertIn("cacheRetiredPinnedBytes", archive)
        self.assertIn("reusable_capacity(size,b.capacity())", arena)
        self.assertIn("size <= capacity && capacity <= size.saturating_add((size / 8).min(MAX_REUSE_SLACK))", arena)
        self.assertIn("const MAX_FREE_BYTES: usize = 8 * 1024 * 1024", arena)
        self.assertIn("const MAX_BYTES: usize = 64 * 1024 * 1024", arena)
        # Check the new selection invariant, not the obsolete first-free search.
        selector = engine.split("fn free_slot_for(", 1)[1].split("fn owned_running(", 1)[0]
        self.assertIn("filter(|(_,slot)|slot.stage==Stage::Free)", selector)
        self.assertIn("let fits=a>=input && b>=output", selector)
        self.assertIn("(!fits, if fits {a.saturating_add(b)}", selector)
        self.assertIn("s.free_slot_for(required_input,required_output)", engine)
        self.assertIn("fn warm_slot_selection_fits_actual_demand_without_retaining_two()", engine)
        self.assertIn("slot.stage==Stage::Free && Some(i)!=warm", engine)
        self.assertIn("slot.stage==Stage::Running", engine)

    def test_active_composition_generation_owns_diagnostics_and_remove_revokes_old_state(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        owner = contents("app/src/main/java/app/grandvisor/CompositionDiagnosticOwner.kt")
        self.assertIn("private val compositionDiagnosticOwner = CompositionDiagnosticOwner()", app)
        finite = app.split("private fun startArchiveSingleDecoderComposition(", 1)[1].split("private fun startRollingArchiveSingleDecoderComposition(", 1)[0]
        rolling = app.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split("private fun startTvLiveCompositionIfEligible(", 1)[0]
        self.assertIn("val recovered=startupRollbackGeneration?.takeIf(compositionDiagnosticOwner::isOwner)", finite)
        self.assertIn("if(recovered==null&&(!compositionDiagnosticOwner.isOwner(diagnosticGeneration)||playbackWork.capture!==capture))return", finite)
        self.assertIn("val rolledBack=rollingRollbackGeneration?.takeIf(compositionDiagnosticOwner::isOwner)", rolling)
        self.assertIn("if(rolledBack==null&&(!compositionDiagnosticOwner.isOwner(diagnosticGeneration)||playbackWork.capture!==capture))return", rolling)
        self.assertIn("rollingRollbackGeneration=compositionDiagnosticOwner.recoverAfterRollback(diagnosticGeneration)", rolling)
        self.assertIn("compositionDiagnosticOwner.invalidate()", app)
        remove = app.split("    fun remove(tile: Tile) {", 1)[1].split("\n    fun stopAll()", 1)[0]
        self.assertIn("invalidateCompositionDiagnostic()", remove)
        stop = app.split("    fun stopProtectedCompositionPresentation(", 1)[1].split("\n    /** Single-decoder selections", 1)[0]
        self.assertIn("invalidateCompositionDiagnostic()", stop)
        self.assertIn("Current feeds: ${app.tiles.size}", viewer)
        self.assertIn("Composition feeds: ${selected.size}", app)
        self.assertIn("Composition feeds: ${selectedTiles.size}", app)
        self.assertNotIn('singleDecoderDiagnostic = singleDecoderDiagnostic?.replace(', app)
        self.assertIn("fun isOwner(generation: Long)", owner)

    def test_m51_m52_m56_codec_and_graphics_ownership(self):
        base = "app/src/main/java/app/grandvisor/"
        policy = contents(base + "ComposedCodecBufferPolicy.kt")
        factory = contents(base + "ComposedCodecBufferFactory.kt")
        renderer = contents(base + "FrameThinning.kt")
        player = contents(base + "FeedPlayer.kt")
        app = contents(base + "AppState.kt")
        viewer = contents(base + "Viewer.kt")
        settings = contents(base + "Settings.kt")
        browse = contents(base + "BrowseScreens.kt")
        self.assertIn("api >= 30 && enabled && composed && hevc && hardware && !protected", policy)
        self.assertIn("surface && supported && !existingHint", policy)
        self.assertIn("info.secure || configuration.crypto != null || format.drmInitData != null", factory)
        self.assertIn("CodecCapabilities.FEATURE_LowLatency", factory)
        self.assertIn("if (!trial) return pace(delegate.createAdapter(configuration))", factory)
        self.assertIn("MediaFormat(configuration.mediaFormat)", factory)
        self.assertIn("it.duplicate()", factory)
        self.assertIn("info, trialFormat, format, configuration.surface, configuration.crypto", factory)
        self.assertIn("baseline = { delegate.createAdapter(configuration) }", factory)
        self.assertIn("rejected = true", factory)
        self.assertIn("ComposedCodecBufferFactory(", renderer)
        self.assertIn("OwnedCodecAdapterFactory(context, DefaultMediaCodecAdapterFactory(context), audio = false", renderer)
        self.assertIn("outputCadence, archive?.readAhead",renderer)
        self.assertIn("graph != null && untilMs > elapsedRealtimeUs / 1000L",renderer)
        self.assertIn("active && !probe && !CameraPacing.comparing",renderer)
        self.assertIn("CameraPacing.unreadCut(graph.rendererReadUs, queue.cuts, queue.parents, preparedCut?.positionUs)", renderer)
        self.assertIn("it.expiresMs > elapsedRealtimeUs / 1000L", renderer)
        read_ahead = contents(base + "ArchiveCameraReadAhead.kt")
        self.assertIn("nearUnreadCut(it, readUs) && (it in cuts || it in parents)", read_ahead)
        self.assertIn("?: earliestUnreadCut(readUs, cuts, parents)", read_ahead)
        self.assertIn("CameraPacing.nearUnreadCut(guardedCutUs, queuedUs)",contents(base+"ArchiveCameraReadAhead.kt"))
        self.assertIn("CameraPacing.comparing || active.totalBufferedDuration < 6000L -> 0L",player)
        self.assertIn("graph.editReadAheadUntilMs = 0L",player)
        self.assertIn("@Volatile var enabled = false", contents(base+"ArchiveCameraReadAhead.kt"))
        self.assertIn("decoderLowLatencyTrial = initialDecoderLowLatencyTrial", player)
        self.assertIn("initialDecoderLowLatencyTrial = settings.decoderLowLatencyTrial", app)
        self.assertIn("val decoderLowLatencyTrial: Boolean = false", settings)
        self.assertIn('prefs.getBoolean("independentTextureLatch", true)', settings)
        self.assertEqual(viewer.count("independentLatchEnabled = app.settings.independentTextureLatch"), 2)
        self.assertEqual(browse.count(".memoryCachePolicy(CachePolicy.DISABLED)"), 2)
        self.assertEqual(browse.count(".data(F1TvApi.picture(image, 1920, 1080))"), 2)
        self.assertIn("context.imageLoader.execute(ImageRequest.Builder(context).data(image).size(640, 360).build())", browse)
        self.assertNotIn("context.imageLoader.enqueue", browse)
        stop = app.split("private fun stopAllInternal(cancelOffer: Boolean) {", 1)[1].split("// Chrome:", 1)[0]
        self.assertLess(stop.index("timingWork.close()"), stop.index("retirePlaybackOwners("))
        self.assertLess(stop.index("retirePlaybackOwners("), stop.index("tiles.clear()"))
        for scene in ("SingleDecoderSceneView.kt", "ProtectedDecoderSceneView.kt"):
            release = contents(base + "scene/" + scene).split("fun release() {", 1)[1].split("private fun initialize", 1)[0]
            self.assertIn("scene = null", release)
            self.assertIn("onFailure = {}", release)

    def test_batch1_media3_upgrade_and_clear_ab_are_production_wired(self):
        gradle = contents("app/build.gradle.kts")
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        settings = contents("app/src/main/java/app/grandvisor/Settings.kt")
        sheets = contents("app/src/main/java/app/grandvisor/Sheets.kt")
        policy = contents("app/src/main/java/app/grandvisor/ClearSceneOutputPolicy.kt")
        scene = contents("app/src/main/java/app/grandvisor/scene/ProtectedDecoderSceneView.kt")
        texture = contents("app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt")
        self.assertIn('val media3 = "1.11.1"', gradle)
        self.assertEqual(6, gradle.count('"androidx.media3:media3-'))
        self.assertIn("androidx.media3:media3-datasource-cronet", gradle)
        self.assertNotIn('val media3 = "1.5.1"', gradle)
        self.assertIn('prefs.getBoolean("clearSceneSurfaceExperiment", false)', settings)
        self.assertIn("s::updateClearSceneSurfaceExperiment", sheets)
        self.assertIn("app.bakedCastSession != null || app.bakedQualityTransitionActive || app.castingActive", viewer)
        self.assertIn("app.replayClipRequested || app.replayClipRunning", viewer)
        self.assertIn("app.externalDisplayActive", viewer)
        self.assertIn("selectClearSceneOutput(", viewer)
        self.assertIn("if (app.protectedRollingSceneActive || independentClearSurface)", viewer)
        self.assertIn("ProtectedDecoderSceneView(context, protectedOutput = secureRolling,", viewer)
        self.assertIn("SingleDecoderSceneView(context,", viewer)
        self.assertIn("CLEAR_SURFACE_AB_REVERT", viewer)
        self.assertIn("kotlinx.coroutines.withTimeoutOrNull(5_000L)", viewer)
        self.assertIn("app.settings.updateClearSceneSurfaceExperiment(false)", viewer)
        self.assertIn("backend=", viewer)
        self.assertIn("CLEAR_ARCHIVE", viewer)
        self.assertIn("!protectedRollingScene && !windowCaptureRequired", policy)
        self.assertIn("if (protectedOutput) setSecure(true)", scene)
        self.assertIn('"PitwallClearSurfaceScene"', scene)
        self.assertIn('Trace.setCounter("PitwallSurfaceSceneLatched5s"', scene)
        self.assertIn('Trace.setCounter("PitwallTextureSceneLatched5s"', texture)
        frame_thinning = contents("app/src/main/java/app/grandvisor/FrameThinning.kt")
        self.assertIn("isAdaptiveFormatChange: Boolean", frame_thinning)
        self.assertIn("super.canReuseCodec(codecInfo, oldFormat, newFormat, isAdaptiveFormatChange)",
                      frame_thinning)
        self.assertIn("sampleStreamIsResetToKeyFrame: Boolean", frame_thinning)
        self.assertIn("super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)",
                      frame_thinning)
        self.assertIn("metrics.latched.coerceAtLeast(0L)", scene)
        self.assertIn("metrics.latched.coerceAtLeast(0L)", texture)
        android_renderer_test = contents(
            "app/src/androidTest/java/app/grandvisor/scene/SingleDecoderSceneInstrumentationTest.kt"
        )
        self.assertIn("codec!!.isHardwareAccelerated || (isEmulator && !offersHardwareHevc)",
                      android_renderer_test)
        self.assertIn("physicalHardwareGate=", android_renderer_test)
        self.assertIn("maxActive.get()", android_renderer_test)
        self.assertIn("captureUntil { moved ->", android_renderer_test)
        instrumentation = contents("scripts/run_rendernode_instrumentation.sh")
        self.assertIn("app.grandvisor.scene.SurfaceDecoderSceneInstrumentationTest", instrumentation)
        self.assertIn("app.grandvisor.scene.SingleDecoderSceneInstrumentationTest", instrumentation)
        tests = contents("app/src/test/java/app/grandvisor/ClearSceneOutputPolicyTest.kt")
        for test in ("productionDefaultIsTextureView", "optedInClearCompositionUsesIndependentSurfaceView",
                     "protectedVideoIsNeverChangedByClearExperiment",
                     "castAndReplayRequireOriginalCaptureCompatibleOutput",
                     "switchingCaptureStateRevertsAndRestoresIndependentLayer"):
            self.assertIn(test, tests)

    def test_batch2_output_epoch_seek_capture_and_measurement_wiring(self):
        prefix = "app/src/main/java/app/grandvisor/"
        for name in ("SingleDecoderSceneView", "ProtectedDecoderSceneView"):
            renderer = contents(prefix + "scene/" + name + ".kt")
            self.assertIn("val surfaceEpoch = renderEpoch", renderer)
            self.assertIn("outputReadiness.matches(surfaceEpoch)", renderer)
            self.assertIn("acknowledgeSubmittedFrame(surfaceEpoch)", renderer)
            self.assertNotIn("val surfaceEpoch = outputReadiness.generation()", renderer)
            self.assertIn("coalescedTextureLatches=", renderer)
        viewer = contents(prefix + "Viewer.kt")
        self.assertIn("key(host, scene.atlasGeneration.takeUnless { retainClearOwner }, app.protectedRollingSceneActive,",viewer)
        self.assertIn("secureRolling, independentClearSurface, bakedSession, retainClearOwner,retainedCompatibility)",viewer)
        self.assertIn("!app.protectedRollingSceneActive && !independentClearSurface",viewer)
        self.assertIn("!app.settings.independentTextureLatch && !windowCaptureRequired",viewer)
        self.assertIn("!app.inPip && captureOverlay == null && bakedSession == null",viewer)
        clear=contents(prefix+"scene/SingleDecoderSceneView.kt")
        self.assertLess(clear.index('detachDecoderInput("atlas-generation-replaced")'),clear.index("replaceClearDecoderInput(bindingEpoch, lifetime)"))
        self.assertIn("ClearSceneOwnerReusePolicy.compatible",clear)
        self.assertIn("inputAtlasGeneration != generation",clear)
        self.assertGreaterEqual(viewer.count("kotlinx.coroutines.withTimeoutOrNull(5_000L)"), 2)
        state = contents(prefix + "AppState.kt")
        self.assertIn("playbackWork.coalesceSeek(scope, targetMs, canCommit = {", state)
        self.assertIn("onTimeout = {", state)
        self.assertIn("pendingSeek.offer(targetMs)", contents("app/src/main/java/app/grandvisor/PlaybackWorkCoordinator.kt"))
        self.assertIn("seekToNow(latest)", state)
        stop = state.split("private fun stopAllInternal(cancelOffer: Boolean) {", 1)[1].split("fun showChrome()", 1)[0]
        self.assertLess(stop.index("cancelControlSeek()"), stop.index("selectionTransitions.retireSession()"))
        self.assertLess(stop.index("playbackWork.pendingSeek.setObserver(null)"), stop.index("selectionTransitions.retireSession()"))
        self.assertLess(stop.index("selectionTransitions.retireSession()"), stop.index("cancelPickerWarmup()"))
        self.assertIn("playbackWork.cancelCastRestart()", state)
        self.assertIn("val crop = owner.crop ?: return protectedActualRenditions[label]", state)
        self.assertIn("owner.descriptor -> crop.originalSizes[label]", state)
        self.assertIn("crop.target -> protectedActualRenditions[label]", state)
        player = contents(prefix + "FeedPlayer.kt")
        self.assertIn("bufferEpisodes.onState", player)
        self.assertIn("cause=UNATTRIBUTED", player)
        self.assertIn("SeekParameters.EXACT", player)
        self.assertIn("releaseGate.beginRelease()", player)
        self.assertIn('check(playerReleaseConfirmed){"Previous player release was not confirmed"}',player)
        self.assertIn("RELEASE_MEDIA_OBSERVER_FAILED",player)
        self.assertIn("try{retireMediaObserver?.invoke()}catch(error:Exception)",player)
        self.assertLess(player.index("player.releaseWithCodecConfirmation()\n                playerReleased = true"),player.index("playerReleaseConfirmed=true"))
        self.assertIn("nativeSourceRendition =", player)
        self.assertIn("observedLoads.size >= 128", player)
        self.assertIn("processGcCount=", contents(prefix + "WindowFrameDiagnostics.kt"))
        self.assertIn("MAX_RETAINED_WINDOWS = 24", contents(prefix + "scene/SceneQuadBufferCache.kt"))

    def test_thermal_startup_notice_has_initialized_compose_message_state(self):
        # Kotlin executes property initializers and init blocks in source order.
        # Merely compiling a delegated property does not catch an early setter
        # dereferencing its not-yet-initialized delegate when startup is warm.
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertLess(app.index("var announcement by mutableStateOf<Pair<Long,String?>>(0L to null)"),
                        app.index("power?.addThermalStatusListener(context.mainExecutor, thermalListener)"))
        self.assertLess(app.index("var announcement by mutableStateOf<Pair<Long,String?>>(0L to null)"),
                        app.index("VideoThermalBudget.startupNotice(thermal)?.let { message = it }"))
        self.assertIn("VideoThermalBudget.transitionNotice(status, before)?.let { message = it }", app)
        self.assertEqual(app.count("var announcement by mutableStateOf<Pair<Long,String?>>(0L to null)"), 1)

    def test_mixed_atlas_checks_real_decoder_support_before_publishing(self):
        session = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        atlas = contents("app/src/main/java/app/grandvisor/tiled/HevcMixedArchiveAtlasPlan.kt")
        probe = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveDecoderCapability.kt")
        self.assertIn("outputEligible = { width, height ->", session)
        self.assertIn("HevcArchiveDecoderCapability.supportsClearAtlas(width, height, sourceRate)", session)
        self.assertIn("atlasDecoderCandidatesRejected=", session)
        self.assertIn("smallestAreaProven = !searchBudgetLimited || bestArea == sourceAreaLowerBound", atlas)
        self.assertIn("capabilities.videoCapabilities?.areSizeAndRateSupported(", probe)
        self.assertIn("FEATURE_SecurePlayback", probe)
        self.assertIn("allDeviceRejectedCandidatesFailClosedRatherThanSwitchingDecoders",
                      contents("app/src/test/java/app/grandvisor/tiled/HevcMixedArchiveAtlasPlanTest.kt"))

    def test_main_and_cast_receiver_use_real_expressive_theme(self):
        activity = contents("app/src/main/java/app/grandvisor/MainActivity.kt")
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        design = contents("app/src/main/java/app/grandvisor/Design.kt")
        dependencies = contents("app/build.gradle.kts")
        self.assertRegex(activity, r"AppTheme\(appearance, app\.settings\.style\)\s*\{\s*"
                                   r"PipSetup\(app\)\s*Root\(app\)\s*\}")
        self.assertIn("setContent { AppTheme(captionSettings.appearance, captionSettings.style) { ReceiverScreen() } }", receiver)
        self.assertIn("MaterialExpressiveTheme(", design)
        self.assertIn("LocalReduceMotion provides reducedMotion", design)
        self.assertIn('implementation("androidx.compose.material3:material3:1.5.0")', dependencies)

    def test_playback_controls_never_resize_the_media_or_map(self):
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        screen = viewer.split("fun ViewerScreen(app: AppState)", 1)[1].split("val controllerOnly =", 1)[0]
        self.assertIn("onTap = { app.toggleChrome() }", screen)
        self.assertIn("val videoTransform = voteSheetTransform(fixedVideoGeometry, sheetSide, sheetShift)", screen)
        self.assertNotIn("chromeVisible", screen)
        self.assertIn("app.voteSheetOpen && narrow", screen)
        self.assertIn("app.voteSheetOpen && !narrow", screen)
        layers = viewer.split("internal fun ViewerLayers(", 1)[1].split("fun androidx.compose.foundation.layout.BoxScope.ViewerChrome(", 1)[0]
        self.assertRegex(layers, r"\.then\(videoTransform\)\s*\.mapGestures\(")
        self.assertNotIn("liftState", viewer)
        self.assertNotIn("feedScale", layers)

    def test_player_browser_and_remote_path_apply_reduce_motion(self):
        activity = contents("app/src/main/java/app/grandvisor/MainActivity.kt")
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        motion = contents("app/src/main/java/app/grandvisor/Motion.kt")
        chrome = contents("app/src/main/java/app/grandvisor/ChromeLayoutPolicy.kt")
        # Opening the player switches roots immediately, even at full motion.
        destination = activity.split("internal fun PlaybackDestination(", 1)[1].split("internal fun Root(", 1)[0]
        self.assertIn("if (watching) viewer() else browse()", destination)
        self.assertNotIn("AnimatedContent", destination)
        self.assertIn("AuthState.SIGNED_IN -> PlaybackDestination(", activity)
        self.assertNotIn("targetState = watching", activity)
        self.assertIn("val reducedMotion = LocalReduceMotion.current || app.isTv", activity)
        self.assertIn("delayMillis = if (reducedMotion) 0 else 60", activity)
        self.assertIn("if (reducedMotion) 0 else Motion.SCREEN_MS", activity)
        self.assertIn("if (reducedMotion) ReducedArtBounds else ArtBounds", motion)
        self.assertIn("ChromeLayoutPolicy.compact(", viewer)
        self.assertRegex(viewer, r"if \(!app\.isTv\) AnimatedVisibility\(\s*app\.chromeVisible && !controllerOnly,")
        self.assertIn("PlayerRail(app, entryFocus = feedsFocus", viewer)
        self.assertIn("if (app.isTv) TvPlayerTools(app, feedsFocus, openCameras)", viewer)
        layout = viewer.split("private fun LayoutSheet(", 1)[1].split("private fun MapSheet(", 1)[0]
        self.assertIn("val panelScroll = rememberLazyListState()", layout)
        self.assertIn('items(presets, key = { "preset:${it.id}" }', layout)
        self.assertNotIn("app.namedLayouts.forEach", layout)
        self.assertIn("widthDp < 1200f", chrome)
        self.assertIn(".horizontalScroll(rememberScrollState())", viewer)
        self.assertIn(".clear(cutout, 8.dp)", viewer)
        self.assertIn("of.end", viewer)
        for name in ("GoogleCastPlayerButton(app)", "TowerPanel(app", "MapPanelView(app"):
            self.assertIn(name, viewer)

    def test_portrait_browse_is_wired_into_real_shelf_and_hero(self):
        browse = contents("app/src/main/java/app/grandvisor/BrowseScreens.kt")
        policy = contents("app/src/main/java/app/grandvisor/BrowseLayoutPolicy.kt")
        unit = contents("app/src/test/java/app/grandvisor/BrowseLayoutPolicyTest.kt")
        self.assertIn("portrait = compactPortrait", browse)
        self.assertIn("fontSize = if (compactPortrait) 32.sp else 38.sp", browse)
        self.assertIn("BrowseSectionGap()", browse)
        self.assertIn("HOME_GEOMETRY portrait=", browse)
        self.assertIn("fun compactPortrait(isPortrait: Boolean, widthDp: Float)", policy)
        self.assertIn("fun portraitPhoneBalancesReadableCardsAndNextPreview()", unit)
        self.assertIn("cardTitleMaxLines(portrait, config.screenWidthDp.toFloat())", browse)
        self.assertIn("cardSubtitleMaxLines(portrait, config.screenWidthDp.toFloat(), fontScale)", browse)
        self.assertIn("available * (if (posters) 0.55f else 0.60f)", policy)
        self.assertIn("val reducedMotion = LocalReduceMotion.current", browse)
        self.assertIn(".crossfade(if (reducedMotion) 0 else Motion.BROWSE_FADE_MS)", browse)

    def test_source_archive_cleanup_and_error_classification_are_wired(self):
        session = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        ownership = contents("app/src/main/java/app/grandvisor/tiled/ArchiveInitializationBacking.kt")
        delivery = contents("app/src/main/java/app/grandvisor/tiled/ArchiveSegmentDelivery.kt")
        self.assertIn("ArchiveInitializationBacking(inputs.map { it.initialization })", session)
        self.assertIn("sourceInitialization.read { inits ->", session)
        self.assertIn("retirement.run { sourceInitialization.close() }", session)
        self.assertIn("if (retired && readers == 0)", ownership)
        self.assertIn("arrays?.forEach { it.fill(0) }", ownership)
        self.assertIn("root !is java.net.SocketTimeoutException", session)
        self.assertIn("it is java.net.SocketTimeoutException", delivery)
        self.assertIn("fun foregroundJoinerRecoversFromCancelledPrefetchWithoutDuplicatingProduction()",
                      contents("app/src/test/java/app/grandvisor/tiled/ArchiveSegmentDeliveryTest.kt"))

    def test_real_window_metrics_include_frame_stage_p95_and_heap_snapshots(self):
        diagnostics = contents("app/src/main/java/app/grandvisor/WindowFrameDiagnostics.kt")
        self.assertIn("jvmHeapUsedMiB=$heapUsedMiB", diagnostics)
        self.assertIn("nativeHeapAllocatedMiB=$nativeHeapMiB", diagnostics)
        for stage in ("layout", "draw", "sync", "command", "swap", "gpu"):
            self.assertIn(stage + "P95UpperMs=", diagnostics)
        self.assertIn("window.addOnFrameMetricsAvailableListener(listener", diagnostics)

    def test_archive_policy_reaches_real_datasource_without_extra_warm_copy(self):
        session = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        policy = contents("app/src/main/java/app/grandvisor/tiled/ArchiveBufferPolicy.kt")
        delivery = contents("app/src/main/java/app/grandvisor/tiled/ArchiveSegmentDelivery.kt")
        self.assertIn("private val cache = BoundedArchiveFragmentCache()", session)
        self.assertIn("private val production = ArchiveSegmentSingleFlight()", session)
        self.assertIn("production.runCurrent(number, owner, generation, ::currentGeneration,", delivery)
        self.assertIn("ArchiveFetchDeadline.remainingNs(requestedAt, nowNs())", delivery)
        self.assertIn("if (!flight.finished.isDone)", policy)
        self.assertIn("generationOf()==generation",delivery)
        self.assertIn("composeAndPublishScoped.invoke(number,requestedAt,owner,generation,entry)",delivery)
        self.assertIn("private val delivery = ArchiveSegmentDelivery(", session)
        self.assertIn("delivery.prove(probe, dispatch)", session)
        proof = delivery.split("fun prove(number: Int, entry: app.grandvisor.CameraDecision.Transfer? = null)", 1)[1].split("fun obtainLease", 1)[0]
        self.assertIn("obtainInternal(number, true, { if (contains(it)) Unit else null }, entry = entry)", proof)
        self.assertNotIn("readCopy", proof)
        self.assertIn("delivery.obtainLease(number, loaderOwnsRetry = true, entry = dispatch)", session)
        self.assertIn("delivery.obtain(candidate, copyForCaller = false, owner = receipt)", session)
        self.assertIn("ArchiveWarmupFailurePolicy.classify(", session)
        self.assertIn("ARCHIVE_VOD_PREFETCH_STOP", session)
        self.assertIn("ARCHIVE_VOD_DELIVERY_CACHE_RACE", session)
        self.assertNotIn("runCatching { ensureCached(", session)
        self.assertIn("MAX_EVICTION_RETRIES = 2", delivery)
        self.assertIn("production.close()", session)
        self.assertIn("ArchiveFetchDeadline.remainingNs(", session)
        self.assertIn("onEvictionRace = { number, attempt ->", session)
        self.assertNotIn("composeOrRead(candidate).fill(0)", session)
        self.assertIn("cache.readCopy(number)", delivery)
        composer = contents("app/src/main/java/app/grandvisor/tiled/HevcClearCmafGridComposer.kt")
        grid = contents("app/src/main/java/app/grandvisor/tiled/HevcTizenGridComposer.kt")
        rewriter = contents("app/src/main/java/app/grandvisor/tiled/HevcSliceHeaderRewriter.kt")
        self.assertIn("HevcTizenGridComposer.composeNalSpans(", composer)
        self.assertIn("HevcBitstream.NalSpan(bytes, offset, nalLength)", composer)
        self.assertIn("HevcSliceHeaderRewriter.rewriteClearParts(", grid)
        self.assertIn("nal = located.nal", grid)
        self.assertIn("false, nal.offset, nal.length", rewriter)
        self.assertIn("tailStart = sourceOffset + sourceTailOffset", rewriter)
        self.assertIn("output.put(backing, tailStart, copiedTailBytes)", rewriter)
        self.assertIn("rewritten.verifyHeader(outputSps, outputPps)", grid)
        self.assertIn("(!preserveOpaqueCabacTail && clearNalBytes == sourceLength)", rewriter)
        self.assertIn("cache.readLease(number)", delivery)
        reader = session.split("private class ResourceDataSource",1)[1].split("companion object",1)[0]
        self.assertIn("private val route = (graph ?: session).localVideoSplice", reader)
        self.assertIn("val source = if (graph != null) session else route.sourceFor(number) ?: session", reader)
        self.assertLess(reader.index("route.checkReader(graph, session, number)"),reader.index("source.localSegmentLease("))
        # A delayed callback must recheck the same graph after IO and before delivery credit.
        io = reader.split("override fun read(",1)[1].split("private fun readResource",1)[0]
        read = io.index("val count = readResource(")
        self.assertLess(io.index("route.checkReader(graph, session, deliveryNumber)"),read)
        self.assertGreater(io.rindex("route.checkReader(graph, session, deliveryNumber)"),read)
        self.assertLess(reader.index("route.acceptsReader(graph, session, number)"),reader.index("source.completeLocalDelivery("))
        chunks = contents("app/src/main/java/app/grandvisor/tiled/AdaptiveArchiveChunks.kt")
        self.assertIn("session.videoChunkDataSource(graph)", chunks)
        self.assertIn("graph.localVideoSplice.claimBoundary(index.toInt(), continuation, indexedHead)", chunks)
        self.assertIn("cut.source.hasPreparedProgressiveCut(cut, info.playbackPositionUs)", chunks)
        self.assertIn("graph.localVideoSplice.discardSpec { cut ->", chunks)
        self.assertIn("it.startTimeUs == cut", chunks)
        self.assertIn("session.pieces(requireNotNull(deliveryNumber),body)", reader)
        self.assertIn("queue.lastOrNull()?.nextChunkIndex", chunks)
        self.assertIn("discardSpec(positionUs) === plan", chunks)
        self.assertIn("val production = source.productionEpoch", session)
        self.assertIn("source.localSegmentLease(number, production)", session)
        self.assertIn("delivery.obtainLease(number, loaderOwnsRetry = true, entry = dispatch) { !closed && productionEpoch == epoch }", session)
        self.assertIn("if (!currentGeneration() || !foreground", delivery)
        self.assertIn("body.readInto(buffer, offset, cursor, count)", session)
        # Complete-delivery proof is evaluated while the exact read lease is
        # still pinned; cleanup must remain unconditional even if proof fails.
        close = session.split("private class ResourceDataSource", 1)[1].split(
            "override fun close()", 1)[1].split("companion object", 1)[0]
        self.assertIn("val body = resource", close)
        self.assertIn("delivered == body.size.toLong() && cursor == end && end == body.size", close)
        self.assertIn("pieceDelivery.complete(body.storageIdentity, epoch,", close)
        self.assertIn("delivered == part.size.toLong() && end == part.size", close)
        self.assertIn("val source = streamingOwner ?: deliverySession ?: session", close)
        self.assertIn("source.completeLocalDelivery(number, body, epoch)", close)
        self.assertLess(close.index("source.completeLocalDelivery("), close.index("} finally {"))
        cleanup = close.split("} finally {", 1)[1]
        self.assertIn("resource = null", cleanup)
        self.assertIn("body?.close()", cleanup)
        self.assertNotIn("resource?.close()", cleanup)
        self.assertIn("ArrayBlockingQueue<Runnable>", session)
        self.assertIn("admission.run(ArchiveFetchDeadline.remainingNs(", session)
        group = session.split("val foreground = if (warm) null else SpeculativeMemoryAdmission.process.beginGroup(", 1)[1]
        self.assertRegex(group, r"try \{ composeAndPublishAdmitted\(number, requestedAt, epoch, receipt, foreground, acquisition\) \}\s+finally \{ foreground\?\.close\(\) \}")
        self.assertIn("capture?.useGroupBudget(foreground)", group)
        self.assertIn("retirement.run { foregroundAdmission.close() }", session)
        self.assertIn("retirement.run { prefetchAdmission.close() }", session)
        self.assertIn("retirement.run { production.close() }", session)
        self.assertIn("lane.purge()", session)
        lane=policy.split("internal class ArchiveWorkAdmission(",1)[1].split("internal object ArchiveFetchDeadline",1)[0]
        self.assertIn("nativeLane?.candidateDecision(ArchiveLaneCandidate.RELEASE,nativeTicket)",lane)
        self.assertRegex(lane,r"busy = false\s+changed\.signalAll\(\)")
        self.assertIn("if(!claimed)nativeLane?.candidateDecision(ArchiveLaneCandidate.CANCEL",lane)
        self.assertLess(lane.index("val admission=enterAdmission(nativeTicket)"),lane.index("if(admission==ArchiveLaneCandidate.FULL)"))
        self.assertIn("nativeLane?.candidateDecision(ArchiveLaneCandidate.ENTER,ticket)",lane)
        self.assertIn("private fun kotlinAdmission():Int",lane)
        self.assertIn("cache.contains(number)", delivery)
        self.assertIn("cache.put(number, output)", session)
        self.assertIn("MAX_RETAINED_MEDIA_BYTES", policy)
        self.assertIn("pending.forEach { it.finished.completeExceptionally", policy)

    def test_protected_resource_retirement_and_idempotent_archive_audio_are_wired(self):
        source = contents("app/src/main/java/app/grandvisor/tiled/ProtectedHevcLiveDashSource.kt")
        self.assertIn("previous.values.forEach(::retire)", source)
        self.assertIn("retired.remove(resource)", source)
        self.assertIn("PROTECTED_DASH_RESOURCE_BYTES", source)
        self.assertIn("resources.replace(next, publishedMetadata.mapTo(mutableSetOf()) { it.sequenceNumber })", source)
        host = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        audio = host.split("internal fun selectArchiveAudio(", 1)[1].split("internal fun releaseArchiveOwnership", 1)[0]
        self.assertLess(audio.index("archiveProgrammeLabel == label"), audio.index("startArchiveVodPlayback("))
        self.assertIn("archiveSelectedAudioUri = previousAudio", host)
        self.assertIn("archiveSelectedAudioUri = audioUri", host)
        self.assertIn("archiveSelectedAudioUri = null", host)

    def test_production_cadence_audio_seek_thermal_and_async_log_wiring(self):
        prefix = "app/src/main/java/app/grandvisor/"
        player = contents(prefix + "FeedPlayer.kt")
        receiver = contents(prefix + "cast/local/PitwallReceiverActivity.kt")
        self.assertIn("AdaptivePlaybackCadenceObserver(context, sceneCodecCorrelation)", player)
        self.assertIn("AdaptivePlaybackCadenceObserver(this, correlation)", receiver)
        self.assertIn("setReceiverOutputDisplay(displayOwner, displayId)", receiver)
        for name in ("SingleDecoderSceneView", "ProtectedDecoderSceneView"):
            renderer = contents(prefix + "scene/" + name + ".kt")
            self.assertIn("recordPipelineWindow(input, now, now - lastLogNs", renderer)
            self.assertIn("pipelineHealthy()", renderer)
        self.assertIn("ArchiveAudioSelectionPlan.sameTimeline(", contents(prefix + "tiled/F1HlsFeedCapture.kt"))
        self.assertIn("val offers = session.trackOffersSnapshot()", player)
        self.assertIn("ArchiveAudioSelectionPlan.children(audioUri, offers.stableAudioUris)", player)
        self.assertIn("setOverrideForType(override)", player)
        selection = player.split("internal fun selectArchiveAudio(", 1)[1].split("internal fun releaseArchiveOwnership", 1)[0]
        self.assertLess(selection.index("applyArchiveAudioTrack(audio, player.currentTracks)"),
                        selection.index("startArchiveVodPlayback("))
        state = contents(prefix + "AppState.kt")
        self.assertIn("singleDecoderScenePlayer?.isArchiveVodPlayback == true", state)
        self.assertIn("singleDecoderScenePlayer?.hintArchiveSeek(targetMs)", state)
        self.assertIn("singleDecoderScenePlayer?.prioritizeArchiveSeek(target)", state)
        seek_session = contents(prefix + "tiled/HevcArchiveVodSession.kt")
        hint = seek_session.split("fun hintSeek(", 1)[1].split("fun prioritizeSeek(", 1)[0]
        self.assertNotIn("invalidateForSeek()", hint)
        self.assertNotIn("productionEpoch++", hint)
        self.assertIn("preemptUnrelatedWarmup(target, seek = true)", hint)
        self.assertIn("archiveForwardBuffers.unbindProduction()", player)
        load_control = contents(prefix + "ArchiveMeasuredLoadControl.kt")
        self.assertIn("archive && !parameters.rebuffering", load_control)
        self.assertNotIn("archive && parameters.playWhenReady", load_control.split("val reason = if (normal",1)[0])
        self.assertIn("val reason = if (normal && archive && parameters.playWhenReady && !parameters.rebuffering",load_control)
        self.assertIn("policy.distantLoadHold(now, parameters.bufferedDurationUs, parameters.playbackSpeed)",load_control)
        forward = contents(prefix+"ArchiveForwardBufferPolicy.kt")
        self.assertIn("bufferedUs<15_000_000L", forward)
        self.assertIn("!pendingInventoryComplete || pending.isNotEmpty()) return null", forward)
        self.assertIn("scheduler!=null && bufferedUs>=20_000_000L", forward)
        self.assertIn("production?.recentDistantPressure(nowMs)==true", forward)
        self.assertIn("if (schedulerAgrees(nowMs)) reason else null", forward)
        self.assertIn("protectedCompositionHost?.feed?.updateArchiveThermalStatus(archiveWorkThermalStatus)", state)
        self.assertIn("archiveWorkThermalStatus: Int get() = VideoThermalBudget.archiveStatus(thermal, settings.thermalPlaybackAdaptation)", state)
        self.assertIn("initialThermalStatus = archiveWorkThermalStatus", state)
        self.assertIn("session.updateThermalStatus(VideoThermalBudget.archiveStatus(archivePower?.currentThermalStatus ?: -1))", player)
        session = contents(prefix + "tiled/HevcArchiveVodSession.kt")
        self.assertIn("ArchiveTimelineSearch.floorIndex(", session)
        # Preserve thermal gating and require memory gating before scheduling
        # and before each speculative fetch.
        self.assertIn("warmLimit = next", session)
        self.assertIn("ArchiveBufferPolicy.speculativeWarmLimit(status)", session)
        # M19 combines the thermal cap with fresh local playback demand before
        # applying memory admission. Shared Cast owners retain the original cap.
        self.assertRegex(session, r"val localLimit = ArchiveBufferPolicy\.demandWarmLimit\(1,warmLimit, nativeDemand,\s*android\.os\.SystemClock\.elapsedRealtime\(\), owners\.get\(\) == 1 && !baseReleased\.get\(\),\s*trace=archiveTrace,generation=requestEpoch,group=number\)")
        self.assertRegex(session, r"val memoryWarmLimit = if \(constrained\s*\|\|\s*!app\.grandvisor\.PlanRProduction\.prefetch\) 0 else\s+ArchiveBufferPolicy\.memoryWarmLimit\(localLimit, headroom, observed\.input, observed\.output\)")
        self.assertIn("NativeStitchingDeviceBudget.observePressure(headroom)", session)
        self.assertIn("if (NativeStitchingDeviceBudget.observePressure(currentMemory)) break", session)
        self.assertRegex(session, r"delivery\.obtain\(candidate, copyForCaller = false, owner = receipt\)\s*\{\s*!closed && requestEpoch == productionEpoch\s*\}")
        self.assertIn("val budgetWarmLimit = ArchiveBufferPolicy.demandWarmLimit(2,memoryWarmLimit", session)
        self.assertIn("ArchiveBufferPolicy.demandWarmLimit(2,currentLimit", session)
        self.assertIn("ArchiveBufferPolicy.warmFollowing(number, groups.lastIndex, budgetWarmLimit)", session)
        # An already scheduled second group must recheck the live local
        # demand, not just reuse the limit captured by the scheduling thread.
        worker = session.split("for (candidate in next)", 1)[1].split("private fun preemptUnrelatedWarmup", 1)[0]
        self.assertRegex(worker, r"val currentLimit = ArchiveBufferPolicy\.demandWarmLimit\(1,warmLimit, nativeDemand,\s*android\.os\.SystemClock\.elapsedRealtime\(\), owners\.get\(\) == 1 && !baseReleased\.get\(\),\s*trace=archiveTrace,generation=requestEpoch,group=candidate\)")
        self.assertIn("if (closed || requestEpoch != productionEpoch || Thread.currentThread().isInterrupted || currentLimit == 0 || candidate - number > currentLimit) break", worker)
        owner_delivery="delivery.obtain(candidate, copyForCaller = false, owner = receipt)"
        self.assertLess(worker.index("candidate - number > currentLimit"), worker.index(owner_delivery))
        self.assertIn("deferRead(seekTarget:Boolean) = videoPrefetchRetired || (!seekTarget && optionalDeferred())",session)
        self.assertLess(worker.index("if (!app.grandvisor.PlanRProduction.prefetch || deferRead(seekTarget)) break"),
                        worker.index(owner_delivery))
        self.assertRegex(session, r"if \(maxOf\(1,candidate - number\) > ArchiveBufferPolicy\.memoryWarmLimit\(warmLimit, currentMemory,\s*currentSizes\.input, currentSizes\.output\)\) break")
        policy = contents(prefix + "tiled/ArchiveBufferPolicy.kt")
        self.assertIn("nativeArchiveWarmLimit", policy)
        self.assertIn("if(accepted)return actual", policy)
        self.assertIn("return if(op==1)localWarmLimit(limit,demand,nowMs,localOnly)", policy)
        self.assertIn("if (headroom == null) return thermalLimit", policy)
        self.assertIn("if (headroom.lowMemory || headroom.available <= headroom.threshold) return 0", policy)
        self.assertIn("return minOf(thermalLimit, (spare / charge)", policy)
        logs = contents(prefix + "DiagnosticLogs.kt")
        self.assertIn("appendQueue.offer(text)", logs)
        self.assertIn("appendQueue.drain(token, close = closeQueue)", logs)
        self.assertIn("DIAGNOSTIC_DIRECT_QUEUE_OVERFLOW", logs)
        self.assertIn('text.startsWith("FATAL EXCEPTION")', logs)
        self.assertIn("if (token == generation) status = value", logs)

    def test_plan_r_transport_retirement_and_benchmark_window_wiring(self):
        prefix = "app/src/main/java/app/grandvisor/"
        transport = contents(prefix + "PlanRMediaTransport.kt")
        self.assertIn("@Synchronized fun prepareNative(", transport)
        self.assertIn("@Synchronized fun retireNative()", transport)
        self.assertIn("error as? HttpDataSource.InvalidResponseCodeException", transport)
        close = transport.split("override fun close(){", 1)[1]
        self.assertIn("finally {", close)
        self.assertLess(close.index("trial = null"), close.index("observed?.record"))
        self.assertIn("if (retired) {", close)
        self.assertIn("if (retired && !responseRecorded)", close)
        self.assertIn("A2_PROVIDER_CLOSE", close)
        self.assertNotIn("retired ||", close)
        self.assertIn("provider = null", close)
        benchmark = contents(prefix + "PlanRProductionBenchmark.kt")
        self.assertLess(benchmark.index("val startupNetwork = trial.snapshot()"), benchmark.index("val steady=trial.snapshot()"))
        self.assertIn('put("steadyNetworkIsCumulative",true)', benchmark)
        self.assertIn('put("startupToSteadyCompletionDelta",steadyDelta)', benchmark)

    def test_baked_capture_observes_the_full_tile_header_fade(self):
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        header = viewer.split("private fun TileHeader(", 1)[1].split("private fun ChannelRow(", 1)[0]
        self.assertLess(header.index("(slot?.w ?: tile.w).toDp()"), header.index("AnimatedVisibility(app.chromeVisible"))
        self.assertIn("if(transition.isRunning)BakedUnknownLayer()", header)
        self.assertNotIn("visibility.isIdle) return", header)

    def test_plan_r_rendered_source_and_clock_handoffs(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        add = state.split("private fun addFeeds(", 1)[1].split("private fun newFeed(", 1)[0]
        self.assertIn("observedActiveVideoDecoders == 1", add)
        self.assertIn("renderedDirectSurvivor(tiles.filter { it.contentId == contentId })", add)
        survivor = state.split("private fun renderedDirectSurvivor(", 1)[1].split("private fun resumeLocalSingleFallback(", 1)[0]
        self.assertIn("tile.feed.hasRenderedFirstFrame && tile.feed.activeVideoDecoderCount == 1", survivor)
        self.assertIn("tile.feed.archiveSceneSession == null", survivor)
        self.assertLess(add.index("singleDecoderFallbackTileId = directPreview.id"), add.index("val feed = staged[channel]?:newFeed("))
        self.assertIn("if(!currentAddition())return@task",add)
        self.assertIn("if(isLive||leaderTile()?.contentId!=contentId)null",add)
        self.assertLess(add.index("staged[channel]=feed"),add.index("restoreCompositionForSelection("))
        self.assertLess(add.index("stagedSurvivors[tile]=feed"),add.index("restoreCompositionForSelection("))
        self.assertLess(add.index('if(!ready)throw IOException("Added timelines are not ready; previous playback retained")'),add.index("restoreCompositionForSelection("))
        self.assertIn("origin==candidate.windowStartMs()",add)
        self.assertLess(add.index("tile.feed.release()"),add.index("tile.feed=replacement"))
        self.assertIn("ADDITION_STAGED_RELEASE_FAILED",add)
        remove=state.split("fun remove(tile: Tile)",1)[1].split("fun stopAll()",1)[0]
        self.assertIn("if(tile !in tiles)return",remove)
        self.assertIn("canStageDirectSurvivor(survivor)",remove)
        self.assertIn("traceSelection(tile.contentId",remove)
        self.assertIn("removeTileAction(tile, false)", remove.split("internal fun benchmarkRemoveTile", 1)[0])
        handler = remove.split("private fun removeTileAction(", 1)[1].split("private fun removeSelected(", 1)[0]
        self.assertLess(handler.index("val actionTrace = traceSelection(tile.contentId"), handler.index("removeSelected(tile, actionTrace)"))
        selected = remove.split("private fun removeSelected(", 1)[1].split("private fun stageAvcProgrammeRemoval(", 1)[0]
        self.assertIn("removeSelected(tile, actionTrace, allowProgrammeAudioStage = false)", selected)
        self.assertIn("applyPickedFeedBatch(tile.contentId, listOf(tile), emptyList(), fromStart = false, "
                      "actionTrace = actionTrace, allowClearProjection = allowProgrammeAudioStage)", " ".join(selected.split()))
        admissible=state.split("private fun canStageDirectSurvivor(",1)[1].split("private fun presentedSurvivor(",1)[0]
        self.assertIn("observedActiveVideoDecoders == 1",admissible)
        self.assertIn("host.hasRenderedFirstFrame",admissible)
        self.assertIn("survivor.feed.sourceStream.profileLabel in atlas.sourceLabels",admissible)
        batch=state.split("fun applyPickedFeedBatch(",1)[1].split("private fun startArchiveSingleDecoderComposition(",1)[0]
        self.assertIn("newArchiveEditFeed(contentId, stream, start, prospectiveKeepHost)",batch)
        self.assertIn("it.playerOrNull?.playWhenReady=false",batch)
        self.assertLess(batch.index("configureStagedPlaybackOwner(feed,register)"),batch.index("trackDeferredSource(it,contentId,channel)"))
        self.assertIn("it.setAudible(false)",batch)
        self.assertIn("ready && next.windowStartMs() == origin && !next.player.isCurrentMediaItemLive",batch)
        self.assertIn("canStageDirectSurvivor(directSurvivor) && qualityFor(directSurvivor) == quality",batch)
        self.assertLess(batch.index("awaitPreparedTimelines(listOf(next), 2_000L"),batch.index("staged[directSurvivor] = directSurvivor.channel to next"))
        self.assertLess(batch.index("staged[directSurvivor] = directSurvivor.channel to next"),batch.index("restoreCompositionForSelection(keepSourceVideoDisabled=single"))
        self.assertLess(batch.index("tile.feed.release()"),batch.index("tile.feed = replacement.second"))
        self.assertIn("REMOVE_PREPARATION_DECLINED",batch)
        self.assertIn("candidate?.release()",batch)
        self.assertIn("BATCH_STAGED_RELEASE_FAILED",batch)
        committed=remove.split("private fun removeCommitted(",1)[1]
        self.assertIn("val outgoing = timelineGroup ?: directorGroup ?: listOf(tile)",committed)
        self.assertIn("val retainedGroup = timelineGroup != null || directorGroup != null",committed)
        self.assertIn("directorGroup != null && !ownsDirectorCamera(it)",committed)
        self.assertIn("survivors.none { it.audible && it === protectedCompositionHost }",committed)
        removal = committed.split("for (removed in outgoing)",1)[1].split("preparedSurvivor?.let",1)[0]
        self.assertLess(removal.index("removed.feed.release()"),removal.index("tiles.remove(removed)"))
        self.assertLess(committed.index("removed.feed.release()"),committed.index("survivor.feed=prepared"))
        self.assertLess(committed.index("if (retainedGroup && !keepFiniteHost) return"),
                        committed.index("stopProtectedCompositionPresentation("))
        self.assertLess(committed.index("survivor.feed.release()"),committed.index("survivor.feed=prepared"))
        self.assertIn("remaining.channel==channel&&!castingActive&&!castBusy&&!castPlaybackHandedOff",remove)
        self.assertLess(remove.index("if (stillSingle() && playOfferEpoch.owns(ticket) && api === owner"),remove.index("sessions.remove(remaining.contentId)"))
        self.assertIn("if (it !== directPreview", add)
        self.assertIn("newArchiveEditFeed(contentId, stream, startAt ?: C.TIME_UNSET, keepFiniteHost)",add)
        self.assertIn("feed.playerOrNull?.playWhenReady=false",add)
        switch = state.split("fun switchFeed(", 1)[1].split("fun chooseLayout(", 1)[0]
        self.assertIn("if (singleDecoderSceneActive || protectedRollingSceneActive)", switch)
        self.assertIn("if (clock.isCurrentMediaItemLive)", switch)
        self.assertIn("tile.feed===requestedOwner", switch)
        self.assertIn("selectionTransitions.isPending(transition)",switch)
        self.assertLess(switch.index("if (tile !in tiles || channel == tile.channel)"),switch.index("streamFor(tile.contentId"))
        self.assertIn("switchJob.invokeOnCompletion { selectionTransitions.cancel(transition) }",switch)
        completion = add.split("addJob.invokeOnCompletion {", 1)[1].split("\n        }", 1)[0]
        self.assertIn("selectionTransitions.cancel(transition)", completion)
        self.assertIn("if (!captureOwnsPicker) pickerArchive?.close()", completion)
        self.assertIn("tile.channel==requestedChannel", switch)
        self.assertIn("startWithVideo = false", switch)
        self.assertLess(switch.index("val feed = preloaded ?: newArchiveEditFeed("),
                        switch.index("restoreCompositionForSelection("))
        verified_preload = switch.split("val verifiedPreload =", 1)[1].split("val old = requestedOwner", 1)[0]
        self.assertIn("it.stream == stream && it.prepared && it.valid() && tiles.size == 1", verified_preload)
        self.assertIn("!singleDecoderSceneActive && !protectedRollingSceneActive", verified_preload)
        self.assertLess(verified_preload.index("it.revalidateNetwork(context)"), verified_preload.index("if (!currentSwitch())"))
        self.assertLess(switch.index("verifiedPreload?.take(stream,start)"), switch.index("old.release()"))
        self.assertIn("if (preloaded == null) directCandidate?.close()", switch)
        self.assertIn("else actionTrace?.directPreloadConsumed()", switch)
        self.assertLess(switch.index("feed.setAudible(false)"), switch.index("old.release()"))
        self.assertLess(switch.index("old.release()"), switch.index("tile.feed = feed"))
        self.assertIn("if (tile.feed !== feed) retirePlaybackOwners", switch)
        self.assertIn("playing&&!keepFiniteHost&&!castPlaybackHandedOff", switch)
        readiness=state.split("private suspend fun awaitPreparedTimelines(",1)[1].split("/** Resolve every replacement offer",1)[0]
        self.assertIn("PreparedTimelineAwaiter.await(candidates.map{it.player}",readiness)
        timeline=contents("app/src/main/java/app/grandvisor/PreparedTimelineAwaiter.kt")
        self.assertIn("!timeline.getWindow(index,window).isPlaceholder",timeline)
        self.assertIn("owns()",timeline)
        self.assertIn("registered.forEach { runCatching { it.removeListener(listener) } }",timeline)
        self.assertIn("Player.EVENT_TIMELINE_CHANGED",timeline)
        self.assertIn("origin==feed.windowStartMs()",switch)
        self.assertIn("feed.player.playerError?.let{throw IOException",switch)
        self.assertLess(switch.index("awaitPreparedTimelines(listOf(feed),8_000L"),switch.index("restoreCompositionForSelection("))
        self.assertLess(switch.index('if(!ready)throw IOException("Replacement timeline is not ready; previous playback retained")'),switch.index("restoreCompositionForSelection("))
        ingress=contents("app/src/main/java/app/grandvisor/scene/SceneDecoderIngress.kt")
        drain=ingress.split("private val drain = Runnable",1)[1].split("fun hasQueuedFrame",1)[0]
        snapshot=drain.split("synchronized(lock) {",1)[1].split("if (batchCount != 0L)",1)[0]
        for assignment in ("batchCount = count","batchFirst = first","batchLast = last","count = 0L","dispatching = true"):
            self.assertIn(assignment,snapshot)
        self.assertLess(snapshot.index("batchCount = count"),snapshot.index("count = 0L"))
        self.assertLess(snapshot.index("count = 0L"),snapshot.index("dispatching = true"))
        self.assertIn("consume(batchCount, batchFirst, batchLast)", drain)
        self.assertIn("synchronized(lock) { dispatching = false }", drain)
        self.assertNotIn("Triple(", drain)
        self.assertIn("count>0L||dispatching",ingress)
        latch=contents("app/src/main/java/app/grandvisor/scene/SceneAsyncTextureLatch.kt")
        discard=latch.split("fun discard()",1)[1].split("override fun close()",1)[0]
        self.assertNotIn("renderAccess",discard)
        self.assertIn("discardedAtNs=System.nanoTime()",discard)
        self.assertIn("imageNotificationNs>discardedAtNs",latch)
        self.assertIn("if (!imageCurrent() || !eligible(frames.timestamp, latchedAt)) return 0L",latch)
        self.assertIn("event.lastNs>discardedAtNs",latch)
        self.assertNotIn("if (last <= discardedAtNs)",latch)
        self.assertIn("frames.updateTexImage()",latch)
        for name in ("SingleDecoderSceneView.kt","ProtectedDecoderSceneView.kt"):
            renderer=contents("app/src/main/java/app/grandvisor/scene/"+name)
            self.assertIn("syncDiscardedAtNs=System.nanoTime()",renderer)
            target="withOutput" if name=="ProtectedDecoderSceneView.kt" else "guarded"
            self.assertLess(renderer.index("frames.updateTexImage()"),renderer.index("if(lastNs<=syncDiscardedAtNs)return@"+target))
        instrumentation=contents("app/src/androidTest/java/app/grandvisor/scene/SceneAsyncTextureLatchAndroidTest.kt")
        self.assertIn("Obsolete producer image was not drained",instrumentation)
        self.assertIn("Obsolete atlas was drawn",instrumentation)
        tv = state.split("private fun replaceTvFeed(", 1)[1].split("// Track map.", 1)[0]
        self.assertLess(tv.index("next.setAudible(false)"), tv.index("previous.release()"))
        self.assertLess(tv.index("previous.release()"), tv.index("tile.feed = next"))
        self.assertIn("if (tile.feed !== next) retirePlaybackOwners", tv)
        toggle = state.split("fun togglePlay()", 1)[1].split("fun ", 1)[0]
        self.assertIn("if (compositionHandoffOwner == null)", toggle)
        self.assertIn("val rollingHost = protectedRollingScenePlayer", toggle)
        self.assertIn("clock?.player?.playWhenReady = sourcesMayPlay", toggle)
        live = state.split("private fun startRealF1DashCapture(", 1)[1].split("private fun showProtectedCompositionPresentation(", 1)[0]
        self.assertIn("playWhenReady = playing, validatePrepared = ::validateLiveSelection", live)
        self.assertIn("audioTile?.feed?.player?.playWhenReady = playing", live)
        retained, initial = live.split("} else if (!composedPlaybackStarted) {", 1)
        self.assertLess(retained.index("host.feed.replaceRollingAtlas"), retained.index("planRHostGeneration++"))
        self.assertLess(initial.index("host.feed.installPreparedProtectedPlayback"), initial.index("planRHostGeneration++"))

    def test_plan_r_cast_candidate_and_matched_evidence(self):
        prefix = "app/src/main/java/app/grandvisor/"
        state = contents(prefix + "AppState.kt")
        cast = state.split("private fun prepareNativeComposedCast(", 1)[1].split("private suspend fun awaitCastLayout(", 1)[0]
        self.assertIn("selection != tiles.map { it.id to it.feed }", cast)
        self.assertIn("while (accepted == null)", cast)
        self.assertLess(cast.index("val candidate = awaitCastLayout"),
                        cast.index("if (incumbentClockReady() && (liveEdge || next.coversHandoffClock(admittedTarget))) accepted = candidate"))
        self.assertLess(cast.index("if (!incumbentClockReady() || !liveEdge && !next.coversHandoffClock(admittedTarget))"),
                        cast.index("loadNativeComposedCast(next"))
        self.assertLess(cast.index("next.selectAudio(latestAudio.feed.sourceStream.profileLabel)"), cast.index("loadNativeComposedCast(next"))
        rebase = cast.split("// Keep pacing a capture that has produced no usable", 1)[1]
        self.assertIn("if (!next.ready && incumbentClockReady()) kotlinx.coroutines.delay(CAST_EXTERNAL_STATUS_POLL_MS)", rebase)
        self.assertIn("pairedClockRevision.first { it != observedClock }", rebase)
        self.assertIn("(nativeComposedCast ?: preparingNativeCast)?.let", state)
        self.assertIn("nativeComposedCast != null || preparingNativeCast != null", state)
        benchmark = contents(prefix + "PlanRProductionBenchmark.kt")
        self.assertIn('if(!row.optBoolean("matchedRoute"))"INCONCLUSIVE_ROUTE"', benchmark)
        self.assertIn('PlanRBenchmarkQualification.protocolStatus(', benchmark)
        self.assertIn('steadyDelta.optLong("protocolMatchedRequests"),startupNetwork.optLong("protocolMatchedRequests")',benchmark)
        self.assertIn('steady.optLong("protocolFallbackOrUnknown"),steady.optLong("failed")',benchmark)
        self.assertIn('PlanRBenchmarkQualification.nativeStatus(',benchmark)
        self.assertNotIn('row.optLong("nativeFallbacks")',benchmark)
        self.assertIn('row=JSONObject(steady.toString()).put("startupNetwork",startupNetwork)',benchmark)
        self.assertLess(benchmark.index('row.put("playbackComparisonResult",comparison)'),benchmark.index('val seekStart=SystemClock.elapsedRealtime()',benchmark.index('row.put("playbackComparisonResult",comparison)')))
        self.assertIn('if(row.has("playbackComparisonResult"))',benchmark)
        self.assertIn('.put("incompleteTransitionPhase",phase)',benchmark)
        self.assertIn('.put("afterSeekResumeNetwork",trial.snapshot())',benchmark)
        qualification=contents(prefix+"PlanRBenchmarkQualification.kt")
        self.assertIn('"networkProgressiveProofs" to "MEASURED_NETWORK_PREFIX"',qualification)
        self.assertIn("for((key,label) in evidence)if(steady(key)>0L)return if(startupFallbacks>0L)",qualification)
        self.assertIn('{key->steadyDelta.optLong(key)}, {key->startupNetwork.optLong(key)}',benchmark)
        self.assertIn("if(start>=0&&end>=start)end-start else -1", benchmark)

    def test_plan_r_layout_and_actual_overlay_evidence(self):
        prefix = "app/src/main/java/app/grandvisor/"
        state = contents(prefix + "AppState.kt")
        layout = state.split("fun chooseLayout(", 1)[1].split("fun savedLayout(", 1)[0]
        self.assertIn("!singleDecoderSceneActive && !protectedRollingSceneActive && !archiveCompositionStarting", layout)
        self.assertIn("protectedRollingSceneActive || archiveCompositionStarting", layout)
        self.assertNotIn("layoutMode = previousLayout", state)
        choose = state.split("fun chooseDecoderMode(", 1)[1].split("private var composedArchiveOriginMs", 1)[0]
        self.assertNotIn("leader.contentId in knownLiveContentIds", choose)
        self.assertIn("startArchiveSingleDecoderComposition(leader.contentId)", choose)
        probe = contents(prefix + "OverlayPerformanceProbe.kt")
        self.assertIn("evidenceRecorder.record(this,owner", probe)
        evidence = contents(prefix + "PlanROverlayEvidence.kt")
        self.assertIn("IdentityHashMap<Any, Entry>()", evidence)
        self.assertIn("entries.size>=128", evidence)
        self.assertIn("if(closed)return null",evidence)
        self.assertIn("ACTUAL_OVERLAY_WORK_NOT_PHYSICAL_FPS", evidence)
        benchmark = contents(prefix + "PlanRProductionBenchmark.kt")
        self.assertIn("app.actualSourceRendition(label)?:return null", benchmark)
        self.assertIn("sample(context,true)", benchmark)
        self.assertIn('put("gpuExecution","NOT_MEASURED")', benchmark)
        self.assertIn("PlanROverlayEvidence.end", benchmark)
        self.assertIn('put("overlayWork",overlays)', benchmark)

    def test_a2_source_install_rollback_is_platform_rebind_not_labels_only(self):
        feed=contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        rollback=feed.split("private fun rollbackMediaSource(",1)[1].split("internal var installedArchiveAtlas",1)[0]
        self.assertIn("Media3SourceRollback.restore(player,prior,boundary,failure",rollback)
        platform=contents("app/src/main/java/app/grandvisor/Media3SourceRollback.kt")
        self.assertIn("player.setMediaSource(prior.composed,prior.positionMs)",platform)
        self.assertIn("player.prepare()",platform)
        self.assertIn("try{player.stop()}finally{player.clearMediaItems()}",platform)
        self.assertIn("installedArchiveAtlas=null",rollback)
        archive=feed.split("internal fun startArchiveVodPlayback(",1)[1].split("private fun applyArchiveAudioTrack(",1)[0]
        self.assertIn("sourceBoundary.install { player.setMediaSource(mediaSource",archive)
        self.assertLess(archive.index("sourceBoundary.install"),archive.index("player.prepare()"))
        self.assertLess(archive.index("rollbackMediaSource(sourceBoundary,priorMedia,failure)"),archive.index("previousArchive?.closeAfterReplacingGraph(session)"))
        self.assertIn("restoredArchiveOwner=previousArchive",archive)
        protected=feed.split("internal fun installPreparedProtectedPlayback(",1)[1].split("internal suspend fun startProtectedComposedPlayback(",1)[0]
        self.assertLess(protected.index("rollbackMediaSource(sourceBoundary,priorMedia,error)"),protected.index("nextSource.release()"))
        state=contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("host.feed.archiveRollbackDispatched(previousScene,previousBinding.atlas)",state)
        self.assertIn("pictureProof=UNVERIFIED",state)

    def test_a2_descriptor_restoration_prepares_separate_owners_before_commit(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        preparation = state.split("private suspend fun restoreCompositionForSelection(",1)[1].split("fun stopProtectedCompositionPresentation(",1)[0]
        self.assertIn("newFeed(tile.feed.sourceStream,position,startWithVideo=false",preparation)
        self.assertIn("configureStagedPlaybackOwner(candidate,{ prepared[tile]=it })",preparation)
        self.assertIn("it.player.playWhenReady=false",preparation)
        self.assertIn("it.setAudible(false)",preparation)
        self.assertIn("scopes[it] === it.feed && ownsDeferredSource(it)",preparation)
        self.assertLess(preparation.index("awaitPreparedTimelines(prepared.values.toList()"),preparation.index("preparedDescriptors=prepared"))
        self.assertIn("prepared.values.filter { it !in installed }",preparation)
        stop = state.split("fun stopProtectedCompositionPresentation(",1)[1].split("private fun renderedDirectSurvivor",1)[0]
        self.assertNotIn("materializeDeferredSource(",stop)
        self.assertLess(stop.index("Deferred source timeline is not verified"),stop.index("playbackWork.cancelCapture()"))
        self.assertLess(stop.index("it.feed = prepared"),stop.index("retirePlaybackOwners(listOf(descriptor)"))
        route=state.split("private fun restoreDeferredOrdinaryRoute(",1)[1].split("private var deferredModeRestoreToken",1)[0]
        self.assertIn("routeCurrent()",route)
        self.assertLess(route.index("restoreCompositionForSelection(true,selected,::owns)"),route.index("afterRestore()"))
        self.assertIn('restoreDeferredOrdinaryRoute("rolling playback")',state)
        self.assertIn('restoreDeferredOrdinaryRoute("Cast",routeCurrent=',state)

    def test_retained_clear_camera_edits_admit_descriptors_without_creating_parked_players(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        policy = state.split("private fun deferOrdinaryClearSource(", 1)[1].split(
            "private val directorAndroidOutput", 1)[0]
        self.assertIn("keepHost && singleDecoderSceneActive && !protectedRollingSceneActive", policy)
        self.assertIn("stream.licenseUrl == null", policy)
        factory = state.split("private fun newArchiveEditFeed(", 1)[1].split("private fun makeFeed(", 1)[0]
        self.assertIn("startWithVideo = false", factory)
        self.assertIn("deferOrdinaryClearSource(keepFiniteHost, stream)", factory)
        self.assertIn("deferClearOrdinaryPrepare = defer, installedProjection = defer", factory)
        for call in (
            "newArchiveEditFeed(contentId, stream, start, prospectiveKeepHost)",
            "newArchiveEditFeed(contentId, stream, startAt ?: C.TIME_UNSET, keepFiniteHost)",
            "preloaded ?: newArchiveEditFeed(tile.contentId, stream, start, keepFiniteHost)",
        ):
            self.assertIn(call, state)
        projection = state.split("private fun projectFiniteArchiveSelection(", 1)[1].split(
            "private fun currentCameraRetirement(", 1)[0]
        self.assertIn("installedProjection = adaptive)", projection)
        self.assertIn("trackDeferredSource(feed, contentId, hidden.channel)", projection)

    def test_plan_r_batch_picker_and_rolling_controls(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        picker = state.split("fun watchPicked(",1)[1].split("fun applyPickedFeedBatch(",1)[0]
        self.assertNotIn("while (freed.isNotEmpty()", picker)
        self.assertIn("traceSelection(sheet.contentId",picker)
        self.assertIn("applyPickedFeedBatch(sheet.contentId, freed, adds, fromStart, actionTrace)", picker)
        batch = state.split("fun applyPickedFeedBatch(",1)[1].split("private fun startArchiveSingleDecoderComposition(",1)[0]
        self.assertEqual(batch.count("taskWithJob("),1)
        self.assertEqual(batch.count("startArchiveSingleDecoderComposition("),1)
        self.assertLess(batch.index("offers[channel] = stream"),batch.index("restoreCompositionForSelection("))
        self.assertLess(batch.index('if(!ready)throw IOException("Replacement timelines are not ready; previous playback retained")'),batch.index("restoreCompositionForSelection("))
        self.assertIn("origin==candidate.windowStartMs()",batch)
        self.assertIn("if(!currentBatch())throw kotlinx.coroutines.CancellationException",batch)
        self.assertIn("newArchiveEditFeed(contentId, stream, start, prospectiveKeepHost)",batch)
        self.assertLess(batch.index("tile.feed.release()"),batch.index("tile.feed = replacement.second"))
        self.assertIn("currentSelection()",batch)
        self.assertIn("if (isLive) C.TIME_UNSET else castFramePositionMs.coerceAtLeast(0L)",batch)
        self.assertIn("filter { it !in installed }",batch)
        toggle = state.split("fun togglePlay()",1)[1].split("var playbackSpeed",1)[0]
        self.assertIn("rollingHost!=null && composedArchiveOriginMs!=null",toggle)
        self.assertIn("ArchiveBufferPolicy.audioMayPlay",toggle)
        live = state.split("fun goLive()",1)[1].split("fun syncTick()",1)[0]
        self.assertIn("defaultPositionMs",live)
        self.assertIn("seekTo(target)",live)

    def test_plan_r_real_window_evidence_and_picker_generation(self):
        prefix="app/src/main/java/app/grandvisor/"
        state=contents(prefix+"AppState.kt")
        self.assertIn("if (picker !== sheet) return@launch",state)
        scheduler=contents(prefix+"OverlayHudScheduler.kt")
        self.assertIn("queue.drainDue(System.nanoTime(),ready)",scheduler)
        self.assertIn("ticker !in cancelledDuringDispatch",scheduler)
        frames=contents(prefix+"WindowFrameDiagnostics.kt")
        self.assertIn("PlanROverlayEvidence.recordWindow(this,role,frameVsyncNs",frames)
        accumulator=contents(prefix+"PlanRWindowFrameAccumulator.kt")
        self.assertIn("vsyncNs<startedNs||vsyncNs<=lastVsync",accumulator)
        self.assertIn("else invalidGpu++",accumulator)
        benchmark=contents(prefix+"PlanRProductionBenchmark.kt")
        self.assertLess(benchmark.index("val steady=trial.snapshot()"),benchmark.index("val lastSample=sample(context,true)"))
        self.assertIn("deviceSampleIntervalMs",benchmark)
        workflow=contents(".github/workflows/android-debug-apk.yml")
        self.assertIn("--tests app.grandvisor.FeedSelectionBatchTest",workflow)
        self.assertIn("--tests app.grandvisor.PlanRWindowFrameAccumulatorTest",workflow)

    def test_plan_r_profile_restart_and_cleanup_block_indentation(self):
        benchmark = contents("app/src/main/java/app/grandvisor/PlanRProductionBenchmark.kt")
        preparation = benchmark.split("var overlayWindow:PlanROverlayEvidence.Window?=null", 1)[1].split("app.chromeVisible=false", 1)[0]
        # A profile's preparation, timer and restart are sibling statements.
        for statement in (
            "try{",
            "if(!mode.cronet)PlanRMediaTransport.retireHttp3()",
            "val beforeOwner=checkNotNull(app.benchmarkPlaybackOwner)",
            "val previousFrame=beforeOwner.planRFirstFrameSerial",
            "val previousHost=app.planRHostGeneration",
            "val started=SystemClock.elapsedRealtime()",
            'check(app.restartPlanRPlayback(anchor)){"Playback restart not admitted"}',
        ):
            indent = 16 if statement == "try{" else 20
            self.assertIn(" " * indent + statement, preparation.splitlines())

    def test_plan_r_rolling_inspection_and_qualified_comparison(self):
        prefix="app/src/main/java/app/grandvisor/"
        reader=contents(prefix+"tiled/CmafHttpReader.kt")
        self.assertIn("validateClearFraming||validateContainerFraming",reader)
        self.assertIn("if(validateClearFraming&&!speculative&&planRTrial!=null && !trackClearMemory)",reader)
        self.assertIn("PlanRRangeReader.tryRead",reader)
        for name in ("F1DashFeedCapture.kt","F1HlsFeedCapture.kt"):
            capture=contents(prefix+"tiled/"+name)
            self.assertIn("validateContainerFraming=true",capture)
            self.assertRegex(capture, r"reports\[index\]\s*=")
            self.assertIn("inspectors.withPermit",capture)
            self.assertIn("trial?.rollingGroup(",capture)
        benchmark=contents(prefix+"PlanRProductionBenchmark.kt")
        self.assertIn("!baselineQualified",benchmark)
        self.assertIn("PlanRBenchmarkQualification.playbackStatus(",benchmark)
        self.assertIn("PlanRBenchmarkQualification.progressiveStatus(",benchmark)
        self.assertIn('{key->steadyDelta.optLong(key)}, {key->startupNetwork.optLong(key)}',benchmark)
        qualification=contents("app/src/main/java/app/grandvisor/PlanRBenchmarkQualification.kt")
        for key in ("protectedColdProgressivePictures","protectedColdProgressiveFragments"):
            self.assertIn(key,qualification)
            self.assertIn(key,benchmark)
        self.assertIn("MEASURED_PROTECTED_COLD_DIFFERENTIAL_PICTURES",qualification)
        self.assertIn("if(nativeFallbacks!=startupFallbacks)return",qualification)
        self.assertIn('steadyDelta.optLong("bytes"),startupNetwork.optLong("bytes")',benchmark)
        self.assertIn('steadyDelta.optLong("rollingGroups")',benchmark)

    def test_plan_r_physical_1118_regression_contract(self):
        prefix="app/src/main/java/app/grandvisor/"
        benchmark=contents(prefix+"PlanRProductionBenchmark.kt")
        self.assertIn('put("profileExecutionResult",result)',benchmark)
        self.assertIn('put("matchedNetwork",networkMatch=="MATCHED_TRANSPORT")',benchmark)
        self.assertIn('"INCONCLUSIVE_NETWORK_COMPARISON"',benchmark)
        self.assertIn('terminalStartupFailure?.let{throw StageTimeout(it)}',benchmark)
        state=contents(prefix+"AppState.kt")
        self.assertIn("PlanRProduction.current===strictStartupTrial",state)
        self.assertIn("retainingPreviousScene&&!clearHandoff.decoderReleaseStarted",state)
        self.assertIn("strictStartupTrial.failStrictHttp3Startup(failure.orEmpty())",state)
        transport=contents(prefix+"PlanRMediaTransport.kt")
        self.assertIn("requestTrial?.nativeTransportFailure(reason)",transport)
        capture=contents(prefix+"tiled/F1HlsFeedCapture.kt")
        self.assertNotIn('PREVIOUS_SCENE_RETAINED_JVM_BOOTSTRAP',capture)
        self.assertIn('requireNativeOutput = productionContext != null',capture)
        self.assertIn('startupContext ?: coldNativeProbe ?: nativeContext',capture)
        self.assertIn('productionContext?.let(preparedSession::enableColdProbe)',capture)
        self.assertIn('coldNativeProbe = context,',state)
        bridge=contents(prefix+"tiled/NativeClearArchiveBridge.kt")
        self.assertIn('strictWork.lockInterruptibly()',bridge)
        self.assertIn('previous?.detachEngineForReplacement()',bridge)
        self.assertIn('return composeNativeOnly(request, priorInitialization, foreground, timeoutMs,',bridge)
        strict=bridge.split("private fun composeNativeOnly(",1)[1].split("private fun detachEngineForReplacement()",1)[0]
        self.assertNotIn("referenceOutput()",strict)
        self.assertNotIn("HevcClearCmafGridComposer.compose(",strict)
        self.assertIn("S_NATIVE_ENGINE_TRANSFER reused=true",bridge)
        self.assertIn("proof=INDEPENDENT_NATIVE_VALIDATION",strict)
        self.assertIn("streamed.matchesNative(out.initialization, out)",strict)
        self.assertIn("nativeIndependent=true",strict)
        self.assertIn("earlyPlayback=false",strict)
        self.assertIn('S_NATIVE_OUTPUT_BLOCKED',bridge)
        self.assertIn('jvmPublished=false',bridge)
        self.assertIn('return fallback("NATIVE_CLEAR_WORKER_BACKPRESSURE")',bridge)
        self.assertIn('Rust-only bridge cannot publish a JVM result',bridge)
        session=contents(prefix+"tiled/HevcArchiveVodSession.kt")
        self.assertIn('Production clear multiview must publish verified Rust output',session)
        rolling=contents(prefix+"tiled/ClearCmafArchiveComposition.kt")
        self.assertIn('Production rolling clear output must be native',rolling)
        self.assertIn('MAX_ATLAS_PACKET=32*1024*1024',contents(prefix+"tiled/NativeStitchingEngine.java"))
        self.assertIn('MAX_ATLAS_BYTES: usize = 32 * 1024 * 1024',contents("native/architecture-g/src/bmff.rs"))
        self.assertIn('S37_CMAF_RAP_CANDIDATES',session)
        self.assertIn('preparedProgrammeDataSourceFactory(network)',contents(prefix+"FeedPlayer.kt"))
        self.assertIn('S26_PREPARED_PROGRAMME_PLAYLIST_HIT',contents(prefix+"tiled/PreparedArchivePlaylistStore.kt"))
        self.assertIn('S_NETWORK_RESPONSE protocol=',contents(prefix+"PlanRMediaTransport.kt"))
        self.assertIn('predictedHandoffPositionMs',session)
        self.assertIn('HevcClearCmafGridComposer.rapCandidates',session)
        self.assertIn('sourceCrops=$sourceCrops visibleRects=$visibleRects',session)
        ranges=contents(prefix+"tiled/PlanRRangeReader.kt")
        self.assertIn('if(!trial.rangeProbeAllowed())return declined("PROBE_BUDGET_EXHAUSTED")',ranges)
        self.assertIn("proofFailure=rejected!=null",ranges)
        self.assertIn('Unsupported("STRONG_ETAG_MISSING")',ranges)
        self.assertIn("trial.ranges(true)",ranges)
        bridge=contents(prefix+"tiled/NativeClearArchiveBridge.kt")
        self.assertIn('progressiveDeclined("COMPLETE_PREFIX_REJECTED")',bridge)

    def test_plan_r_real_scenario_matrix_uses_production_owners(self):
        prefix="app/src/main/java/app/grandvisor/"
        state=contents(prefix+"AppState.kt")
        scenario=state.split("internal fun planRScenarioAdmission(",1)[1].split("internal val planRPreparationActive",1)[0]
        self.assertIn("traceSelection(contentId,channels,\"SCRIPTED_SELECTION\")",scenario)
        self.assertIn("applyPickedFeedBatch(contentId,freed,adds,false,actionTrace,allowClearProjection)",scenario)
        self.assertIn("observedActiveVideoDecoders==1",scenario)
        self.assertIn("if(freed.any{it.audible})return false",scenario)
        self.assertNotIn("prefs.edit()",scenario)
        benchmark=contents(prefix+"PlanRProductionBenchmark.kt")
        runner=benchmark.split("private suspend fun executeScenarios(",1)[1].split("private suspend fun executeObservation(",1)[0]
        matrix=benchmark.split("private suspend fun runScenarioMatrix(",1)[1].split("private suspend fun executeScenarios(",1)[0]
        self.assertIn("PlanRScenarioSchedule.overlays",matrix)
        self.assertIn("PlanRScenarioSchedule.counts",matrix)
        self.assertIn("runScenarioMatrix(app,context,trial",runner)
        self.assertIn("app.planRScenarioSelect",runner)
        self.assertIn("app.planRScenarioPlaybackReady",runner)
        self.assertIn("app.seekTo(target)",runner)
        self.assertIn("COMPOSED_TO_SINGLE_",matrix)
        self.assertIn("INAPPLICABLE_CHANNELS",matrix)
        self.assertIn("NOT_RUN",runner)
        sampler=benchmark.split("private suspend fun observeScenarioWindow(",1)[1].split("private suspend fun runScenarioMatrix(",1)[0]
        self.assertIn("observeScenarioWindow(app,context,trial,cell,row,guard)",matrix)
        self.assertIn("PlanROverlayEvidence.begin(detailed=!lean)",sampler)
        self.assertIn("if (!overlayClosed) row.put(\"partialOverlayWork\", PlanROverlayEvidence.end(overlayWindow))",sampler)
        self.assertIn("PlanROverlayEvidence.end(overlayWindow)",sampler)
        self.assertIn("startScenarios(app)",contents(prefix+"Sheets.kt"))
        self.assertIn("startScenarios(app)",contents(prefix+"Viewer.kt"))

    def test_plan_r_protected_group_commit_and_transient_quality(self):
        prefix="app/src/main/java/app/grandvisor/"
        protected=contents(prefix+"tiled/ProtectedHevcLiveComposition.kt")
        batch=protected.split("fun recordAlignedMediaGroup(",1)[1].split("fun status(",1)[0]
        self.assertEqual(batch.count("tryCompose(session,isCurrent=isCurrent)"),1)
        self.assertIn("catch(cancelled:kotlinx.coroutines.CancellationException)",batch)
        publish=batch.index("publishPrepared(session,prepared)")
        revision="requireCaptureCurrent { current() && sessions[group]===session && session.coldOwner==null }"
        self.assertLess(batch.index(revision),batch.index("snapshots+=state.inputSnapshot()"))
        self.assertIn("sourceRevision == it.sourceRevision",batch)
        self.assertLess(batch.index("prepared+=prepareMediaFragment"),batch.rindex(revision))
        self.assertLess(batch.rindex(revision),publish)
        compose=protected.split("private fun tryCompose(",1)[1].split("private fun deriveFrameRate(",1)[0]
        self.assertGreaterEqual(compose.count("requireCaptureCurrent(isCurrent)"),5)
        self.assertIn('unpublished = ownedFragment\n            check(!session.retired){"Protected composition selection retired"}\n            requireCaptureCurrent(isCurrent)',compose)
        self.assertLess(compose.rindex("requireCaptureCurrent(isCurrent)"),compose.index("session.outputHistory += newOutput"))
        self.assertLess(batch.index("prepared+=prepareMediaFragment"),publish)
        self.assertIn("prepared.forEach(PreparedWindow::close)",batch)
        self.assertIn("snapshots.forEach(FeedState::clearAll)",batch)
        transaction=protected.split("private inline fun publishPrepared(",1)[1].split("private fun captureMediaFragment(",1)[0]
        self.assertLess(transaction.index("windows.forEach { it.stage(session) }"),transaction.index("compose()"))
        self.assertLess(transaction.index("compose()"),transaction.index(
            "if(session.composedFragments!=before) windows.forEach { it.advance(session) }"))
        self.assertIn("else session.feeds.values.forEach(FeedState::clearWindow)",transaction)
        self.assertLess(compose.index("session.nativeEpoch.get()==nativeEpoch }"),compose.index("session.outputHistory += newOutput"))
        self.assertLess(compose.index("session.outputHistory += newOutput"),compose.index("oldHistory.forEach(OutputFragment::zero)"))
        for name in ("F1DashFeedCapture.kt","F1HlsFeedCapture.kt"):
            self.assertIn("ProtectedHevcLiveComposition.recordAlignedMediaGroup(group,alignedMedia)",contents(prefix+"tiled/"+name))
        settings=contents(prefix+"Settings.kt")
        quality=settings.split("internal fun setPlanRQuality(",1)[1].split("fun updateFeedVideoQuality(",1)[0]
        self.assertNotIn("prefs.edit",quality)
        self.assertIn("planRQualityOverrides[label] ?: feedQualityOverrides[label]",quality)
        runner=contents(prefix+"PlanRProductionBenchmark.kt")
        self.assertIn("qualityTransition(count)",runner)
        self.assertIn("app.actualSourceRendition(label)?.second==choice.targetHeight",runner)
        self.assertIn("transientQualityLabel?.let{app.clearPlanRScenarioQuality(it)}",runner)

    def test_plan_r_rolling_rollback_and_programme_fallback(self):
        prefix="app/src/main/java/app/grandvisor/"
        state=contents(prefix+"AppState.kt")
        rolling=state.split("private fun startRollingArchiveSingleDecoderComposition(",1)[1].split("private fun startTvLiveCompositionIfEligible(",1)[0]
        rollback=rolling.split("fun restore(replacedHost: Boolean)",1)[1].split("fun restoreRollingAttempt(",1)[0]
        self.assertIn("if((!rollingReleaseStarted&&!replacedHost) || ownsFiniteFallback())",rollback)
        self.assertLess(rollback.index("retainRollingFallback()"),rollback.index("stopProtectedCompositionPresentation("))
        self.assertIn("restoreSources = ::restoreRollingAttempt",rolling)
        self.assertIn("rollingRollbackGeneration=compositionDiagnosticOwner.recoverAfterRollback",rolling)
        self.assertIn("resumeLocalSingleFallback(selectedTiles,audioMaster)",rolling)
        self.assertIn("selectedTiles.map(::qualityFor)==selectedQualities",rolling)
        fallback=state.split("private fun resumeLocalSingleFallback(",1)[1].split("val feedSelectionLimit",1)[0]
        self.assertIn("PlanRNativeFallbackPolicy.choose",fallback)
        self.assertIn("it.id==id||it.audible",fallback)
        self.assertIn("compositionReleaseGateOwner!=null",fallback)
        audio=state.split("fun setAudio(",1)[1].split("private fun deferArchiveAudioSelection(",1)[0]
        self.assertIn("protectedRollingSceneActive&&tile===protectedCompositionHost",audio)
        self.assertIn("resumeLocalSingleFallback(selected,tile)",audio)
        self.assertIn("!isLive && (restartRollingComposition || restartPreflightComposition) -> target",state)
        self.assertIn("--tests app.grandvisor.PlanRNativeFallbackPolicyTest",contents(".github/workflows/android-debug-apk.yml"))

    def test_plan_r_detached_protected_retirement_and_surface_watchdog(self):
        prefix="app/src/main/java/app/grandvisor/"
        protected=contents(prefix+"tiled/ProtectedHevcLiveComposition.kt")
        retire=protected.split("fun retireExcept(",1)[1].split("fun selectProductionFeeds(",1)[0]
        self.assertIn("it.retired=true",retire)
        self.assertIn("sessions[group]===old",retire)
        self.assertIn("current[label]===old",retire)
        self.assertRegex(protected,r"fun current\(\)\s*=\s*!session\.retired\s*&&\s*isCurrent\(\)\s*&&\s*snapshots\.all")
        state=contents(prefix+"AppState.kt")
        clear=state.split("private fun clearLocalHevcComposition()",1)[1].split("fun stopProtectedCompositionPresentation",1)[0]
        self.assertIn("playbackWork.retireDetached(retire)",clear)
        self.assertNotIn("clearAll(",clear)
        work=contents(prefix+"PlaybackWorkCoordinator.kt")
        self.assertIn("fun retireDetached(retirement:()->Unit)",work)
        self.assertIn("latestCleanup=completed",work)
        self.assertIn("val prior=previous?.await()!=false",work)
        self.assertIn("firstIntervals<3",contents(prefix+"DirectSurfaceRecovery.kt"))

    def test_plan_r_clear_frozen_proof_preserves_owner_and_exact_tv_quality(self):
        state=contents("app/src/main/java/app/grandvisor/AppState.kt")
        finite=state.split("private fun startArchiveSingleDecoderComposition(",1)[1].split("private fun startRollingArchiveSingleDecoderComposition(",1)[0]
        restore=finite.split("fun restore() {",1)[1].split("fun recoverAfterRollback()",1)[0]
        self.assertIn("if(!clearHandoff.requiresRecovery)",restore)
        self.assertIn("requiresRecovery get() = decoderReleaseStarted || claimFailed",
                      contents("app/src/main/java/app/grandvisor/tiled/ArchiveCompositionStartup.kt"))
        self.assertIn("host.feed.rejectClaimedArchiveSplice(previousVideoGraph,attempted)",finite)
        self.assertIn("clearHandoff.rejectClaim()",finite)
        self.assertIn("host.feed.archiveSceneSession===previousScene",restore)
        self.assertIn("host.feed.playerOrNull?.playWhenReady=playing",restore)
        # S-25: the old owner keeps playing during catch-up. A pinned,
        # exact, current lease (not cache presence) is required before freeze.
        handoff=finite.split("releaseSources = release@{",1)[1].split("replaceHost = { session ->",1)[0]
        self.assertIn("val fixedStart = reservedStartupPositionMs ?: diagnosticAnchorMs",handoff)
        fixed=handoff.split("if(fixedStart!=null){",1)[1].split("}else{",1)[0]
        self.assertLess(fixed.index("session.prepareHandoffAt(fixedStart"),fixed.index("check(session.hasRetainedHandoffAt(fixedStart))"))
        self.assertLess(fixed.index("check(session.hasRetainedHandoffAt(fixedStart))"),fixed.index("clearHandoff.freezeClock()"))
        self.assertIn("preparedHandoffPosition=fixedStart",fixed)
        restart=state.split("internal fun restartPlanRPlayback(",1)[1].split("private fun seekToNow(",1)[0]
        self.assertIn("PlanVTransportAnchor.exact(targetMs,session.durationUs) ?: return false",restart)
        self.assertNotIn("targetMs.coerceIn(0L,durationMs",restart)
        comparison=contents("app/src/main/java/app/grandvisor/PlanVTransportComparison.kt")
        self.assertIn('if(app.benchmarkSeekTargetMs!=target)return failed("ANCHOR_DISPATCH_MISMATCH")',comparison)
        self.assertNotIn("throw Stop(",comparison)
        self.assertNotIn("throw Failure(",comparison)
        self.assertIn("stopAfterAttempt?.let{outcome=it.reason;return}",comparison)
        self.assertIn("PlanVTransportRunPolicy.thermalStop",comparison)
        self.assertIn("recoverAfterAttempt(attempt)",comparison)
        self.assertNotIn('outcome="PENDING_PREVIOUS_PROVIDER_READERS"',comparison)
        self.assertIn("attempt.seal()",comparison)
        self.assertIn('attempt.startWarmSource()',comparison)
        transport=contents("app/src/main/java/app/grandvisor/PlanRMediaTransport.kt")
        self.assertIn("issueIfCurrent(session.epoch",transport)
        self.assertIn("allowRetainedDiagnosticFailure=true",comparison)
        handoff=handoff.split("// The old source (including a replaced composed scene)",1)[1]
        prepare=handoff.index("session.prepareHandoffAt(predictedTarget, retainForDecoder = true)")
        observed=handoff.index("var observed = handoffClock.currentPosition")
        matching=handoff.index("session.tryRetainCachedHandoffAt(observed)")
        failure=handoff.index('throw IOException("Replacement fragment not ready at moving playback position")')
        confirmed=handoff.index("check(session.hasRetainedHandoffAt(exactTarget))")
        freeze=handoff.index("clearHandoff.freezeClock()")
        pause=handoff.index("programmeClockFeed.player.playWhenReady = false")
        release=handoff.index("clearHandoff.beginDecoderRelease()")
        decoder=handoff.index("val before = selected.sumOf")
        self.assertEqual(sorted([prepare,observed,matching,failure,confirmed,freeze,pause,release,decoder]),
                         [prepare,observed,matching,failure,confirmed,freeze,pause,release,decoder])
        self.assertIn("while (attempts < 4 && readyPosition == null)",handoff[:freeze])
        self.assertIn("kotlinx.coroutines.withTimeoutOrNull(remaining)",handoff[:freeze])
        self.assertIn("PreparedTimelineAwaiter.awaitClock(handoffClock, budgetMs, wakeAtMs = targetMs)",handoff[:freeze])
        self.assertIn("programmeClockFeed.playerOrNull !== handoffClock",handoff[:freeze])
        self.assertIn("awaitHandoffProgress(predictedTarget, minOf(waitMs, budget))",handoff[:freeze])
        self.assertNotIn("kotlinx.coroutines.delay(",handoff[:freeze])
        self.assertNotIn("prepareHandoffAt(",handoff[freeze:])
        self.assertNotIn("runInterruptible(",handoff[freeze:release])
        self.assertNotIn("playWhenReady = false",handoff[:freeze])
        self.assertIn("observedActiveVideoDecoders != 0",handoff[release:])
        session=contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        gate=session.split("internal fun hasRetainedHandoffAt(",1)[1].split("private val firstMedia3FragmentOpened",1)[0]
        self.assertIn("owners.get() == 1",gate)
        self.assertIn("!baseReleased.get()",gate)
        self.assertIn("preparedHandoff.matches(segmentAt(ArchiveTimelineSearch.msToUs(positionMs)), productionEpoch)",gate)
        lease=contents("app/src/main/java/app/grandvisor/tiled/ArchivePreparedHandoff.kt")
        self.assertIn("it.number == number && it.epoch == epoch && nowMs() < it.expires",lease)
        self.assertIn("selected.associate{it.feed.sourceStream.profileLabel to qualityFor(it).targetHeight}==desired",finite)
        rolling=state.split("private fun startRollingArchiveSingleDecoderComposition(",1)[1].split("private fun startTvLiveCompositionIfEligible(",1)[0]
        self.assertIn("composedQuality.targetHeight.takeIf { it > 0 }\n                ?: if (selectedTiles.size > 4) 540 else 720",rolling)
        self.assertNotIn("minOf(composedQuality.targetHeight.takeIf",rolling)
        self.assertIn("--tests app.grandvisor.tiled.ClearHandoffBoundaryTest",contents(".github/workflows/android-debug-apk.yml"))

    def test_plan_r_cast_return_and_retired_protected_owner(self):
        prefix="app/src/main/java/app/grandvisor/"
        state=contents(prefix+"AppState.kt")
        handback=state.split("private fun returnCastPlayback(",1)[1].split("fun showGoogleCastStatus()",1)[0]
        self.assertIn("PlanRNativeFallbackPolicy.choose",handback)
        self.assertLess(handback.index("applyVideoBudget()"),handback.index("prepareAfterRemoteHandback()"))
        self.assertIn("if(single&&returning.size>=2)",handback)
        self.assertIn("if(it.feed !== preparedExternalFeed && (finiteHost==null||it===finiteHost)) it.feed.prepareAfterRemoteHandback()",handback)
        self.assertIn("seekFromControls(localTarget)",handback)
        clear=state.split("private fun prepareFullSceneCast(",1)[1].split("private fun prepareBakedCast(",1)[0]
        self.assertIn("val sourceOwners=castTiles.map{it.id to it.feed}",clear)
        self.assertIn("tiles.map{it.id to it.feed}==sourceOwners",clear)
        self.assertIn("if(!ownsPreparation())throw",clear)
        native=contents(prefix+"cast/NativeComposedCastSession.kt")
        self.assertLess(native.index("suspend fun update("),native.index("ProtectedHevcLiveComposition.selectProductionFeeds("))
        self.assertIn("castNativeHeader = true, requireFreeSlot = true",native)
        self.assertIn("if(registered) release(\"composition\")",native)
        protected=contents(prefix+"tiled/ProtectedHevcLiveComposition.kt")
        self.assertIn("fun nativeEnabled() = !session.retired",protected)
        self.assertIn('unpublished = ownedFragment\n            check(!session.retired)',protected)

    def test_plan_r_live_replacement_retains_exact_owner_and_recovers_failed_install(self):
        state=contents("app/src/main/java/app/grandvisor/AppState.kt")
        policy=state.split("private fun canRetainLiveHost(",1)[1].split("private fun startTvLiveCompositionIfEligible(",1)[0]
        self.assertIn("labels.containsAll(installed.filterNot(retiring::contains).map",policy)
        self.assertIn("(host in installed || host === detachedProtectedVideoHost()) && audio in installed",policy)
        self.assertIn("audio.feed.player.isCurrentMediaItemLive",policy)
        self.assertIn("observedActiveVideoDecoders==1",policy)
        live=state.split("private fun startRealF1DashCapture(",1)[1].split("private fun showProtectedCompositionPresentation(",1)[0]
        self.assertIn("protectedRollingScene===previousScene",live)
        self.assertIn("retainedAudio?.feed===retainedAudioFeed",live)
        self.assertIn("if(canRestoreRetainedLive()&&!liveInstallAttempted)",live)
        initial=live.split("} else if (!composedPlaybackStarted) {",1)[1]
        self.assertLess(initial.index("host.feed.prepareProtectedComposedPlayback"),initial.index("liveReleaseStarted=true"))
        self.assertLess(initial.index("observedActiveVideoDecoders!=0"),initial.index("liveInstallAttempted=true"))
        retained=live.split("if (!composedPlaybackStarted && ownsRetainedLive()) {",1)[1].split(
            "} else if (!composedPlaybackStarted) {",1)[0]
        self.assertIn("host.feed.replaceRollingAtlas(",retained)
        self.assertIn("playbackWork.beginRollingRefreshRetirement(captureTicket)",retained)
        self.assertLess(retained.index("publishInstalledRollingScene"),retained.index("priorRetirement?.await()"))
        self.assertNotIn("playWhenReady",retained)
        self.assertIn("val writerGroup = alternate?.group ?: group",live)
        self.assertIn("val latestOutputVersion = ProtectedHevcLiveComposition.latestOutputVersion(writerGroup)",live)
        self.assertIn("preflightDeadline",live)
        self.assertIn("firstFrameDeadline",live)
        self.assertIn("recoverLiveOwner()",live)

    def test_plan_r_receiver_authorizes_before_retiring_existing_decoder(self):
        prefix="app/src/main/java/app/grandvisor/"
        receiver=contents(prefix+"cast/local/PitwallReceiverActivity.kt")
        play=receiver.split("private fun play(body: JSONObject)",1)[1].split("private fun selectNativeAudio(",1)[0]
        auth=contents(prefix+"cast/local/ReceiverWidevine.kt")
        account=auth.split("suspend fun prepareAccount(",1)[1]
        authorize="requireNotNull(account).authorize(request, prepareSharedProgramme = reserved)"
        self.assertIn("val retainPrevious=active&&player!=null&&renderingReported",play)
        self.assertIn("pendingAuthorization!==candidate",play)
        self.assertLess(play.index("verifyRelayManifest(nextBody,preflightFactory)"),
                        play.index("requireNativeRelayVideoFormat(it, request != null)"))
        self.assertLess(play.index("requireNativeRelayVideoFormat(it, request != null)"), play.index(authorize))
        self.assertLess(play.index(authorize),play.index("loadingJob=null // Do not cancel"))
        self.assertLess(play.index("verifyRelayManifest(nextBody,preflightFactory)"),play.index("loadingJob=null // Do not cancel"))
        self.assertIn("connection!==priorConnection",play)
        self.assertIn("!authorizationStarted && retainedLoadRollback === rollback",play)
        self.assertIn("pendingAuthorization !== candidate || !rollback.entitlementUntouched",play)
        self.assertIn("candidate.retainedTransport(PendingReceiverLoad.Transport(",play)
        self.assertIn("incumbent.playWhenReady = transport.playing",play)
        self.assertIn("retainedLoadRollback?.takeIf{it.owner===priorPlayer}",play)
        self.assertLess(play.index("rollback?.entitlementUntouched = false"),play.index(authorize))
        self.assertNotIn("priorPlayer?.pause()", play)
        self.assertLess(play.index(authorize), play.index("var requested = requestedPosition()"))
        self.assertIn("retainedLoadRollback = null",receiver.split("private fun beginReplayContinuation(",1)[1])
        self.assertIn("callTimeout(2L,java.util.concurrent.TimeUnit.SECONDS)",receiver)
        self.assertIn("ReceiverMediaPolicy.validateResource(spec.uri.toString(), peer, origin, scopedPitwallPeer)",receiver)
        self.assertIn("else relayDataFactory(body)",receiver)
        self.assertLess(play.index("loadingJob=null // Do not cancel"),play.index("beginRequestedLoad(nextBody"))
        self.assertLess(play.index("ReceiverWidevine.prepareAccount"),play.index(authorize))
        self.assertLess(play.index("account?.requireCurrent"),play.index(authorize))
        self.assertIn("activeGrant?.continuationAccount(it.contentId)", play)
        self.assertIn('failure.status != 401 || failure.endpoint != "CONTENT/PLAY"', play)
        self.assertLess(play.index("refreshed.matchesAccount(reusableAccount)"), play.index("refreshed.authorize(request)"))
        self.assertIn("api.login(token)",account)
        self.assertNotIn("api.contentPlay(",account)
        self.assertNotIn("api.multiPlay(",account)
        self.assertLess(play.index("rejectUnvalidatedPlay(body)"),play.index("stopPlayback()"))
        early_refusal=receiver.split("private fun rejectUnvalidatedPlay(",1)[1].split("private fun beginRequestedLoad(",1)[0]
        self.assertIn("if (busy && (inFlight == null || current.currentMediaItem?.mediaId != retainedId)) return true",early_refusal)
        self.assertIn("FcastProtocol.retainedLoadError(retainedId, candidateId, message, inFlight?.id)",early_refusal)
        self.assertNotIn("stopPlayback()",early_refusal)
        self.assertLess(play.index("verifyRelayManifest(nextBody,preflightFactory)"),play.index("if(request!=null){"))
        self.assertLess(play.index("rollback.checkingReplacement = false"),play.index(authorize))
        self.assertLess(play.index("prepareRelayReplayTimeline(nextBody,"),play.index(authorize))
        window_check = "checkReplayWindow()\n                    if (!ownsCandidate()) return@launch"
        self.assertLess(play.index(window_check), play.index(authorize))
        self.assertLess(play.index("val pendingAccount"), play.index("val initialTimeline"))
        self.assertLess(play.index("val relayReadyMs"), play.index("pendingAccount?.await()"))
        self.assertLess(play.index("refreshed.authorize(request)"), play.index("var requested = requestedPosition()"))
        self.assertLess(play.index("NativeAudioControl.containsProgramme(verifiedDash, programme)"),
                        play.index(authorize))
        self.assertIn("candidate.snapshot(displayedControllerPosition())",play)
        self.assertIn("startPlayer(nextBody, preparedStartMs)",play)
        timeline=receiver.split("private suspend fun prepareRelayReplayTimeline(",1)[1].split(
            "private fun verifyRelayManifest(",1)[0]
        self.assertIn("DrmSessionManager.DRM_UNSUPPORTED",timeline)
        self.assertIn("incumbent.playbackLooper",timeline)
        self.assertIn("window.positionInFirstPeriodUs",timeline)
        self.assertIn("preflight.retire().await()",timeline)
        self.assertNotIn("createPeriod(",timeline)
        self.assertIn('put("retainedProgramme", JSONObject().put("playbackId", playbackId())',receiver)
        self.assertIn('.put("time", displayedControllerPosition().coerceAtLeast(0L) / 1_000.0)',receiver)
        controller=contents(prefix+"AppState.kt")
        self.assertIn("?.programmeClock?.accept(body)",controller)

    def test_local_cast_timeout_requests_retention_before_stopping_the_receiver(self):
        prefix = "app/src/main/java/app/grandvisor/"
        controller = contents(prefix + "AppState.kt")
        receiver = contents(prefix + "cast/local/PitwallReceiverActivity.kt")
        play = receiver.split("private fun play(body: JSONObject)", 1)[1].split("private fun ownReplayStartup(", 1)[0]
        watchdog = controller.split("private fun watchLocalLoad(", 1)[1].split("private fun watchGoogleLoad(", 1)[0]
        self.assertLess(watchdog.index('put("action", "cancelReplacement")'), watchdog.index("FcastProtocol.STOP"))
        self.assertIn("it.nextId == loadId && it.connection === connection", watchdog)
        self.assertIn("FcastProtocol.matchesReplacementCancellation(request, playbackId(), candidate.id)", receiver)
        self.assertIn("FcastProtocol.matchesReplacementCancellation(request, changing.previousLoad, changing.rejectedLoad)", receiver)
        keep = receiver.split("private fun retainReceiverProgramme(", 1)[1].split("private fun selectNativeAudio(", 1)[0]
        self.assertLess(keep.index("!rollback.entitlementUntouched"), keep.index("++loadEpoch"))
        self.assertLess(keep.index("pendingAuthorization = null"), keep.index("previousJob?.cancel()"))
        self.assertIn("else retained?.programmeClock?.positionForPublishing()",controller)
        owners=contents(prefix+"cast/CastResourceCoordinator.kt")
        self.assertIn("nativePump = retiredNativePump",owners)
        self.assertIn("retiredNativePump?.cancel()",owners)
        self.assertIn("pendingLoad.seek(target)",receiver)
        self.assertIn("pendingAuthorization?.snapshot()?.positionMs ?: pendingReplayPositionMs ?: displayedControllerPosition()",receiver)
        self.assertIn("val requestedMs = candidate.snapshot(displayedControllerPosition()).positionMs", play)
        self.assertIn("ReceiverReplayWindow.startPositionMs(it, retainedOrigin, targetMs, window.positionInFirstPeriodUs)", receiver)
        self.assertIn("if (active && current != null && (pendingReplayPositionMs == null || samePlayerReplayLoad != null))", receiver)
        self.assertIn("next.playWhenReady = pendingReplayPositionMs == null && desiredPlaying", receiver)
        self.assertIn("CastTimingLayer(timingState, model.width, model.height, remember { { displayedControllerPosition() } }",receiver)
        self.assertIn("setReceiverPlaying(!requested)",receiver)
        self.assertIn("candidate?.playing = playing",receiver)
        self.assertIn("pendingAuthorization==null && desiredSpeed != parameters.speed",receiver)
        old_error=receiver.split("override fun onPlayerError(error: PlaybackException)",1)[1].split("override fun onVideoSizeChanged",1)[0]
        self.assertLess(old_error.index("if(pendingAuthorization!=null)"),old_error.index("liveWindowRecovery.tryRecover"))
        old_state=receiver.split("override fun onPlaybackStateChanged(state: Int)",1)[1].split("override fun onIsPlayingChanged",1)[0]
        self.assertLess(old_state.index("if(pendingAuthorization!=null)return"),old_state.index("if (state == Player.STATE_ENDED) stopPlayback()"))
        self.assertRegex(receiver,r"if \(!active \|\| renderingReported \|\| pendingAuthorization!=null \|\| pendingReplayPositionMs != null \|\|\s+retiringFailedContinuation\(\)\) return")
        self.assertIn("NativeAudioControl.canConfirmPicture(picturePresented, nativeProgrammeAudio,",receiver)
        self.assertIn("if (waitingForWindow || nativeProgrammeAudio && confirmedNativeAudio == null) 0f else desiredVolume",receiver)
        self.assertIn("setPreferredAudioLabels(NativeAudioControl.representationId(it))",receiver)
        self.assertIn("if(pendingAuthorization!=null){updateReceiverMemoryOwner();return}",receiver)
        self.assertIn("if(previous!=null&&!playerReleased)receiverRetirementUnverified=true",receiver)
        self.assertIn("check(player==null&&!receiverRetirementUnverified)",receiver)
        status=receiver.split("private fun sendPlayback()",1)[1].split("private fun stopPlayback()",1)[0]
        self.assertLess(status.index("pendingAuthorization?.let"),status.index("val current = player"))
        self.assertIn('.put("playbackId",pendingLoad.id)',status)
        self.assertIn('.put("buffering",true)',status)

    def test_repeated_quality_checks_installed_receiver_before_new_load(self):
        app=contents("app/src/main/java/app/grandvisor/AppState.kt")
        relay=app.split("private fun applyFullSceneCast(",1)[1].split("private fun startBaked",1)[0]
        proof=relay.index("priorQualityRelay.keepsQuality")
        for fence in ("castRelay === priorQualityRelay","priorGoogleQualityLoad == googleLoadId",
                      "googleCastLoadedUrl == relay.googleCastMediaUrl",
                      "previousPairedArchive == localLoadId","googleCastSession === originalGoogleSession"):
            self.assertIn(fence,relay[:proof])
        for action in ("SceneCastRelay(session,", "loadGoogleCastMedia(", "loadLocalCastMedia("):
            self.assertLess(proof,relay.index(action))
        self.assertIn("ownedSession?.close()",relay[proof:])
        native=app.split("private fun prepareNativeComposedCast(",1)[1]
        retry=native.index("if (qualityRetry && director == null && continueProgramme")
        load=native.index("loadNativeComposedCast(next,")
        self.assertLess(retry,load)
        for fence in ("incumbent.feeds == captureFeeds","streams.all(incumbent::ownsInstalledOffer)",
                      "incumbent.audioLabel == next.audioLabel","sameExplicitFallback("):
            self.assertIn(fence,native[retry:load])
        self.assertIn("castResources.closeNativeSession(owned)",native[load:])

    def test_plan_r_finite_to_rolling_preflight_keeps_exact_fixed_clock(self):
        app=contents("app/src/main/java/app/grandvisor/AppState.kt")
        rolling=app.split("private fun startRollingArchiveSingleDecoderComposition(",1)[1].split("private fun startTvLiveCompositionIfEligible(",1)[0]
        self.assertIn("candidate.feed.archiveSceneSession?.sourceLabels == labels",rolling)
        self.assertIn("feeds.all { ManifestProtocol.fromUrl(it.manifestUrl) == ManifestProtocol.DASH }",rolling)
        self.assertIn("previousProgramme.feed.isParkedArchiveProgramme",rolling)
        self.assertIn("val programme=stagedFiniteOrdinary[audioMaster]?:audioMaster.feed",rolling)
        self.assertIn("programme.warmParkedArchiveProgramme(preflightClock().currentPosition",rolling)
        self.assertLess(rolling.index("check(!programme.isDescriptorOnly)"), rolling.index("programme.warmParkedArchiveProgramme(preflightClock().currentPosition"))
        self.assertIn("GrowingHlsHandoffClock.reference(",rolling)
        self.assertIn("validateGrowingClock()",rolling)
        self.assertIn("if(retainGrowingFinite&&warmedProgramme&&tile===audioMaster)",rolling)
        self.assertIn("audioMaster.feed.suspendForArchiveComposition()",rolling)
        self.assertIn("previousFiniteFeed?.archiveSceneSession === previousFiniteSession",rolling)
        self.assertIn("val captureClockMs = clockPositionOrNull(captureClock)",rolling)
        self.assertIn("var observedClockMs = clockPositionOrNull(captureClock)",rolling)
        self.assertLess(rolling.index("else awaitLocalPreflightClock(captureClock, deadline)"),
                        rolling.index("captureProgramme(captureClockMs,"))
        self.assertIn("observedClockMs = awaitLocalPreflightClock(captureClock, deadline)", rolling)
        local_wait = rolling.split("suspend fun awaitLocalPreflightClock(", 1)[1].split("var prepared:", 1)[0]
        self.assertIn("PreparedTimelineAwaiter.awaitClock(clock, remaining, recheckMs = 100L", local_wait)
        self.assertIn("preflightClock() === clock", local_wait)
        self.assertLess(local_wait.index("preflightClock() !== clock"), local_wait.index("return clockPositionOrNull(clock)"))
        self.assertLess(rolling.index("if (observedClockMs == null)"), rolling.index("ArchiveBufferPolicy.preflightClockInvalidated(captureClockMs, observedClockMs"))
        self.assertIn("PreparedTimelineAwaiter.awaitClock(captureClock, remaining, recheckMs = 100L)", rolling)
        self.assertIn("ArchiveBufferPolicy.rollingPreflightReady(snapshot.outputTiming, observedClockMs,", rolling)
        release=rolling.split("releaseSources = {",1)[1].split("replaceHost = {",1)[0]
        self.assertIn("!ownsFiniteFallback() && playing && !browsing && clock.isPlaying",release)
        self.assertIn("clock === audioMaster.feed.playerOrNull",release)
        self.assertIn("clock !== programmeOwner || !audioMaster.audible",release)
        self.assertIn("keepRenderedRollingFallback||movingSource||retainedRolling",release)
        self.assertIn("if (!keepingVideoRole) compositionReleaseGateOwner=capture",release)
        self.assertIn("val pureRollingAddition = single && protectedRollingSceneActive",app)
        self.assertIn("!fromStart && changed.isEmpty() && stagedAdds.isNotEmpty()",app)
        self.assertIn("if (!pureRollingAddition) playbackWork.cancelCapture()",app)
        self.assertIn("val overlap = (pendingRemoval || additive || qualityRefresh) &&",rolling)
        self.assertIn("val retainUntilInstall = directorEdit != null || qualityRefresh",rolling)
        self.assertIn("if (!retainUntilInstall) playbackWork.drainRollingRefresh(captureTicket)",release)
        self.assertIn("if (retainUntilInstall) {\n                            val clock = preflightClock()", release)
        self.assertRegex(release, r'if \(retainUntilInstall \|\| reserveProgramme && clock.isPlaying\)\s+throw IOException\("Rolling candidate lost its moving programme window"\)')
        self.assertIn("if (retainUntilInstall && !keepingVideoRole)", release)
        self.assertIn("if (draining.await()) playbackWork.allowRollingRefresh(captureTicket)",rolling)
        self.assertIn("if(!intactDraft && !retainRollingFallback()",rolling)
        self.assertIn("if (directorEdit == null) canOverlapProtectedCapture() else hasProtectedCaptureSlot()",rolling)
        self.assertIn("geometryChanged && playbackWork.refreshing(capture)",rolling)
        incumbent = rolling.split("if (playbackWork.refreshing(capture)) {",1)[1].split("val captureStarted=",1)[0]
        self.assertNotIn("selectedTiles.map(::qualityFor)",incumbent)
        for fence in ("installed.descriptor.owner !== host.feed",
                      "installed.descriptor.codecFormatId != installedRepresentationId",
                      "installed.binding.tiles !== rollingTileBinding",
                      "installed.installedQualities != selectedQualities",
                      "!rollingTileBinding.matches"):
            self.assertIn(fence,incumbent)
        self.assertNotIn("Retiring producer cannot replace the atlas",rolling)
        self.assertLess(release.index("playbackWork.drainRollingRefresh(captureTicket)"),
                        release.index("rollingReleaseStarted=true"))
        self.assertIn("val releaseOwners = if (pendingRemoval) tiles.toList() else selectedTiles",release)
        self.assertIn("keepingVideoRole = stillOwnsRollingVideo()",release)
        self.assertIn("if (keepingVideoRole) selectedTiles.filter { it !== host } else releaseOwners",release)
        self.assertIn("selectionTransitions.authority().epoch == removalEpoch",rolling)
        commit=rolling.split("replaceHost = { (window, scene) ->",1)[1]
        self.assertLess(commit.index("check(observedActiveVideoDecoders == 0)"),commit.index("tiles.removeAll(outgoing"))
        self.assertLess(commit.index("host.feed.installPreparedProtectedPlayback"),commit.index("tiles.removeAll(outgoing"))
        for identity in ("protectedCompositionHost?.feed?.playerOrNull === removalVideo",
                         "original.feed.playerOrNull === removalAudio",
                         "successor.feed.playerOrNull === removalSuccessor"):
            self.assertIn(identity,rolling)
        self.assertIn("if (pendingRemoval && currentRemoval() && playbackWork.capture === capture",rolling)
        self.assertIn("playbackWork.restoreRollingRefresh(captureTicket)",rolling)
        self.assertIn("ProtectedRemovalPreview(incumbent.descriptor, captureTicket",rolling)
        self.assertLess(commit.index("retireRemovalPreview()"),commit.index("tiles.removeAll(outgoing"))
        self.assertNotIn("preparedProtected=null",commit.split("dispose = { window ->",1)[0])
        self.assertIn("retiring.forEach { tile ->",release)
        self.assertIn("retiring.map { tile -> async { tile.feed.awaitVideoDecoderRelease",release)
        self.assertIn("if (keepingVideoRole && !stillOwnsRollingVideo())",rolling)
        self.assertIn("host.feed.canKeepRollingVideoRole(previousRollingAtlas,capture.clearOutput)",rolling)
        self.assertIn("audioMaster.feed.playerOrNull === programmeOwner",rolling)
        self.assertIn("it.feed.playerOrNull === rollingProgramme && localProgrammeMayAdvance(it)",app)
        self.assertIn("protectedCompositionAudioMaster === it",app)
        self.assertIn("withTimeoutOrNull(releaseBudgetMs) { releases.awaitAll() }",release)
        self.assertIn("if (it !== audioMaster || movingProgramme == null && !wirelessPreparation)",rolling)
        self.assertLess(commit.index("requireRetainedArchiveProgramme(movingProgramme)"),
                        commit.index('rollingPause("INSTALL_HOLD")'))
        self.assertIn("if (incumbentUntouchedByEdit()) return", rolling)
        self.assertIn("if(!incumbentUntouchedByEdit() && !retainRollingFallback())", rolling)
        install = commit.split("host.feed.installPreparedProtectedPlayback", 1)[1].split(
            "playbackWork.claimCameraHandoff", 1
        )[0]
        self.assertIn("validatePrepared = {", install)
        self.assertLess(install.index("validateReplayInstallCut()"),
                        install.index("retainedInstallAttempted = retainUntilInstall"))
        self.assertEqual(2, app.count("startRollingArchiveSingleDecoderComposition(contentId, attempt, actionTrace?.id)"))
        self.assertIn("it.id == traceId && it.contentId == contentId",rolling)
        self.assertIn("observeSelectionOwner(host.feed, trace)",rolling)
        self.assertIn("trace.bindWindowIdentities(selectedTiles.associate",rolling)
        self.assertIn("removeCommitted(tile, actionTrace)",app)
        for cause in ("PROGRAMME_REPLACED", "FREEZE_BEFORE_RELEASE", "RELEASE_TIMEOUT", "INSTALL_HOLD", "STARTUP_TIMEOUT"):
            self.assertIn(f'activeTrace()?.rollingPause("{cause}")',rolling)
        self.assertIn("if (movingProgramme === installedAudio)",rolling)
        self.assertIn("withTimeoutOrNull(remainingMs) { startupReady.await() }",rolling)
        expiry = rolling.split("withTimeoutOrNull(remainingMs) { startupReady.await() }",1)[1].split("installedAudio.playWhenReady = false",1)[0]
        self.assertIn("wake.checkReady()",expiry)
        self.assertIn("validateSelection()",expiry.split("wake.checkReady()",1)[1])
        self.assertIn("host.feed.playerOrNull === installedVideo",expiry)
        self.assertIn("audioMaster.feed.playerOrNull === installedAudio",expiry)
        self.assertIn("composedArchiveFillingBuffer && compositionHandoffOwner === capture",expiry)
        self.assertIn("val frozen = ArchiveBufferPolicy.freezeCoveredPosition(",release)
        self.assertIn("positionMs = { clockPosition(clock) }",release)
        self.assertLess(release.index("if (ownsFiniteFallback()) frozenFinitePosition = frozen"),
                        release.index("rollingReleaseStarted=true"))
        policy=contents("app/src/main/java/app/grandvisor/tiled/ArchiveBufferPolicy.kt")
        freeze=policy.split("fun freezeCoveredPosition(",1)[1].split("fun audioMayPlay(",1)[0]
        self.assertLess(freeze.index("if (!covered(positionMs())) return null"),freeze.index("freeze()"))
        self.assertLess(freeze.index("freeze()"),freeze.index("return positionMs().takeIf { covered(it) }"))
        self.assertLess(rolling.index("releaseResults.any { !it } || remaining != 0"),rolling.index("tile.feed.stopProtectedComposedPlayback(target, playWhenReady=false, enableVideo=false)"))
        self.assertLess(rolling.index("finiteTransitionRetired = true"),rolling.index("host.feed.installPreparedProtectedPlayback"))
        self.assertIn("restorePositionOverride=frozenFinitePosition",rolling)
        self.assertIn("val startPosition = (frozenFinitePosition ?: replacementProgrammePosition ?:",rolling)
        self.assertIn("val programmePosition = frozenFinitePosition ?: clockPositionOrNull(audioMaster.feed.player)",rolling)
        self.assertIn("frozenFinitePosition = null",rolling)
        self.assertIn("composedArchiveFillingBuffer && frozenFinitePosition == null",rolling)
        self.assertIn("Selected programme playback failed",rolling)

    def test_a2_retained_finite_descriptor_rolling_handoff_stages_exact_owners(self):
        app=contents("app/src/main/java/app/grandvisor/AppState.kt")
        rolling=app.split("private fun startRollingArchiveSingleDecoderComposition(",1)[1].split("private fun startTvLiveCompositionIfEligible(",1)[0]
        self.assertIn("if(needsDeferredModeRestore() && previousFiniteHost == null)",rolling)
        self.assertIn("selectedTiles.filter{deferredSourceScopes.containsKey(it.feed)}.associateWith{it.feed}",rolling)
        self.assertIn("tile.feed!==owner || !ownsDeferredSource(tile)",rolling)
        self.assertIn("feed.sourceStream===deferredFiniteOwners.getValue(tile).sourceStream",rolling)
        self.assertIn("feed.windowStartMs()==origin",rolling)
        preflight=rolling.split("preflight = {",1)[1].split("releaseSources = {",1)[0]
        self.assertIn("newFeed(owner.sourceStream,target,startWithVideo=false",preflight)
        self.assertIn("configureStagedPlaybackOwner(candidate,{stagedFiniteOrdinary[tile]=it})",preflight)
        self.assertIn("it.player.playWhenReady=false",preflight)
        self.assertIn("it.setAudible(false)",preflight)
        self.assertIn("awaitPreparedTimelines(stagedFiniteOrdinary.values.toList()",preflight)
        self.assertIn("if(programme===audioMaster.feed)",preflight)
        self.assertNotIn("tile.feed=feed",preflight)
        self.assertNotIn("materializeDeferredSource",preflight)
        release=rolling.split("releaseSources = {",1)[1].split("replaceHost = {",1)[0]
        self.assertIn("stagedFiniteOriginsReady()",release)
        self.assertIn("releaseResults.any { !it } || remaining != 0",release)
        transfer=rolling.split("replaceHost = {",1)[1].split("restoreSources =",1)[0]
        self.assertIn("rollingReleaseStarted && observedActiveVideoDecoders == 0",transfer)
        self.assertLess(transfer.index("stagedFiniteOrdinary.values.forEach{it.seekFromControls(target)}"),transfer.index("Deferred finite source timelines changed before owner transfer"))
        self.assertLess(transfer.index("Deferred finite source timelines changed before owner transfer"),transfer.index("stagedFiniteOrdinary.forEach{(tile,feed)->tile.feed=feed}"))
        self.assertLess(transfer.index("tile.feed=feed"),transfer.index("sourceIdentity=selectedTiles.map{it.id to it.feed}"))
        self.assertLess(transfer.index("sourceIdentity=selectedTiles.map{it.id to it.feed}"),transfer.index("finiteTransitionRetired = true"))
        self.assertLess(transfer.index("finiteTransitionRetired = true"),transfer.index("retirePlaybackOwners(deferredFiniteOwners.values"))
        self.assertIn("if(tile in stagedFiniteOrdinary)",transfer)
        self.assertLess(transfer.index("retirePlaybackOwners(deferredFiniteOwners.values"),transfer.index("host.feed.installPreparedProtectedPlayback"))
        self.assertIn("if((!rollingReleaseStarted&&!replacedHost) || ownsFiniteFallback())",rolling)
        self.assertIn("retirePlaybackOwners(stagedFiniteOrdinary.values.filter{it !in installed}",rolling)

    def test_plan_r_rolling_to_finite_preflight_retains_exact_programme(self):
        app=contents("app/src/main/java/app/grandvisor/AppState.kt")
        finite=app.split("private fun startArchiveSingleDecoderComposition(",1)[1].split("private fun startRollingArchiveSingleDecoderComposition(",1)[0]
        self.assertIn("backendConfirmed = knownRolling || retainForFiniteProbe",finite)
        self.assertIn("protectedRollingScene?.sourceLabels == selected.map",finite)
        self.assertIn("installed.matches(requested)) || installed.canHoldForResize(requested)",finite)
        self.assertIn("streams.any { it === host.feed.sourceStream }",app)
        self.assertIn("streams.any { it === audio.feed.sourceStream }",app)
        self.assertIn("val programmeClockFeed = programmeClockTile.feed",finite)
        self.assertIn("capture.prepareVod(sourcePlan.feeds, capturePosition, programmeClockFeed.sourceStream.profileLabel",finite)
        self.assertIn("PickerWarmSelectionPolicy.sameParent(window,", finite)
        self.assertIn("previousVideoGraph?.nextPickerMediaWindow(player.currentPosition, player.playbackParameters.speed)", finite)
        self.assertIn("val preparedWindow = warmConsumption?.upcoming?.takeIf",finite)
        self.assertIn("previousVideoGraph.adaptiveVideoEligible",finite)
        self.assertIn("val capturePosition = preparedWindow?.positionMs ?: probePositionMs",finite)
        self.assertIn("val handoffClock = programmeClockFeed.player",finite)
        self.assertIn("val target = handoffClock.currentPosition",finite)
        self.assertIn("restorePositionOverride=preparedHandoffPosition.takeIf { retainingRollingForClear }",finite)
        self.assertLess(finite.index("clearHandoff.beginDecoderRelease()"),finite.index("protectedRollingScene = null"))
        self.assertIn("previous rolling scene retained",finite)
        self.assertIn("playbackWork.prepareRetainedCameraCapture(it, capture)", finite)
        retirement = finite.index("playbackWork.beginRollingRefreshRetirement(captureTicket)")
        self.assertLess(finite.index("host.feed.startArchiveVodPlayback("), retirement)
        self.assertIn("if (!transferred && !clearHandoff.requiresRecovery && ownsRetainedRolling())", finite)
        self.assertIn("playbackWork.restoreRollingRefresh(captureTicket)", finite)
        fallback = finite.split("if (useExistingBackend && compositionDiagnosticOwner.isOwner(diagnosticGeneration))", 1)[1]
        self.assertLess(fallback.index("if (ownsRetainedRolling())"),
                        fallback.index("startRollingArchiveSingleDecoderComposition("))
        player=contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        install=player.split("internal fun startArchiveVodPlayback(",1)[1].split("private fun applyArchiveAudioTrack(",1)[0]
        self.assertIn("protectedLiveDashSource = previousProtected",install)
        self.assertLess(install.index("player.prepare()"),install.index("previousProtected?.release()"))

    def test_switch_and_removal_wait_for_video_ownership_before_retiring_players(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        transfer = state.split("private suspend fun awaitCameraPublication(",1)[1].split("return false\n    }",1)[0]
        self.assertIn("ArchiveCameraChange.awaitPublication", transfer)
        self.assertIn("ArchiveCameraChange.awaitTransfer", transfer)
        self.assertIn("playbackWork.capture === owner", transfer)
        self.assertIn("PreparedTimelineAwaiter.awaitClock(installedPlayer,",transfer)
        self.assertIn("feed.activeVideoDecoderCount == 1 && feed.hasRenderedFirstFrame",transfer)
        self.assertIn("currentInstalledSceneBinding() === scene",transfer)
        self.assertIn("feed.playerOrNull === installedPlayer",transfer)
        self.assertIn("feed.hasRenderedFirstFrame",transfer)
        self.assertIn("composedArchiveFillingBuffer",transfer)
        for request in ("currentAddition", "currentSelection", "currentSwitch"):
            self.assertEqual(1,state.count("awaitCameraPublication(::"+request+")"))
        switch = state.split("private fun switchFeed(",1)[1].split("switchJob.invokeOnCompletion",1)[0]
        self.assertLess(switch.index("awaitCameraPublication"),switch.index("val clock ="))
        self.assertLess(switch.index("awaitCameraPublication"),switch.index("old.release()"))
        remove = state.split("private fun removeSelected(",1)[1].split("private fun removeCommitted",1)[0]
        for gate in ("cameraPublication", "compositionHandoffOwner", "compositionReleaseGateOwner"):
            self.assertIn(gate+" != null", remove)
        self.assertIn("applyPickedFeedBatch(",remove)
        self.assertIn("decoderChanging",remove)
        self.assertIn("observedActiveVideoDecoders",transfer)
        self.assertIn("feed.activeVideoDecoderCount",transfer)

    def test_camera_selection_preserves_programme_on_capacity_miss(self):
        app=contents("app/src/main/java/app/grandvisor/AppState.kt")
        scene=app.split("internal fun videoScene(",1)[1].split("private fun logStitchingEngine",1)[0]
        self.assertIn("owner === atlas",scene)
        self.assertIn("!selectionMatchesInstalledAtlas(atlas)",scene)
        self.assertIn("previous.copy(windows=previous.windows.filter",scene)
        self.assertIn("mask?.isHidden(it.id)!=true",scene)
        self.assertIn("retainedSlots==null || it.source in retainedSlots",scene)
        self.assertIn("it.binding.atlas===atlas",scene)
        self.assertIn("playbackWork.ownsCapture(it.ticket)",scene)
        finite=app.split("private fun startArchiveSingleDecoderComposition(",1)[1].split("private fun startRollingArchiveSingleDecoderComposition(",1)[0]
        release=finite.split("releaseSources = release@{",1)[1].split("replaceHost = { session ->",1)[0]
        renderer = contents("app/src/main/java/app/grandvisor/FrameThinning.kt")
        self.assertIn("it.codecFormatId == format.id", renderer)
        self.assertIn("AdaptiveCodecEnvelope.playbackRate(", renderer)
        self.assertIn("session?.frameRate", renderer)
        self.assertNotIn("REPLACE_FOR_CAPACITY", release)
        self.assertLess(release.index("if ((sameProgramme || preserveProgramme || reservedReplacement) && !reconfigureTcl)"),
                        release.index("clearHandoff.freezeClock()"))
        self.assertLess(release.index("session.tryRetainCachedHandoffAt(target)"),
                        release.index("clearHandoff.beginDecoderRelease()"))
        retry=app.split("fun retrySingleDecoder()",1)[1].split("fun chooseDecoderMode",1)[0]
        self.assertIn("allowPersistentVideoSplice = false",retry)

    def test_picker_activation_queries_the_authorized_cache_scope(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        picker = app.split("private fun pickerReadiness(", 1)[1].split("private class AvcPickerPrepared", 1)[0]
        self.assertIn("val dataScope = PlanRMediaTransport.metadataCacheScope()", picker)
        self.assertIn("warm.receipt.readyBefore(dataScope, handlerNs,", picker)
        self.assertIn("graph.nextPickerMediaWindow(positionMs, speed)", picker)
        self.assertIn("owner.archiveSceneSession?.residentPickerIncumbents(target, retained, dataScope, handlerNs) == true", picker)
        apply = app.split("val warmBeforeApply = pickerMetadataWarm", 1)[1].split("if (actionTrace != null", 1)[0]
        self.assertIn("residentMetadata(dataScope)", apply)
        self.assertIn("residentFragments(dataScope)", apply)

    def test_plan_r_progressive_aligned_picture_plans_require_full_proof(self):
        prefix="app/src/main/java/app/grandvisor/tiled/"
        cache=contents(prefix+"ProtectedProgressivePictureCache.kt")
        self.assertIn("entry.match!=match||entry.offsets!=proof.offsetsByFeed",cache)
        self.assertIn("owners.indices.any{owners[it]!==entry.owners[it]}",cache)
        self.assertIn("entry.epoch!=epoch||entry.direct!=direct",cache)
        self.assertIn("HevcPictureSequenceAligner.isAuthentic(proof)",cache)
        self.assertIn("bytes !in 1..(maxBytes-used)",cache)
        protected=contents(prefix+"ProtectedHevcLiveComposition.kt")
        self.assertIn("arrivedByLabel[label]=committed to bytes.size",protected)
        self.assertIn("if(active()&&networkPending()&&!rejected",protected)
        self.assertIn("native.matchedSlices==picture.contributions.size",protected)
        self.assertIn("earlyPictures?.take(buffers.first().picture.sequenceSampleOrdinal,match,proof,buffers,nativeEpoch,direct=directNative)",protected)
        self.assertIn("val earlyGeometryMatches=nativePlan!=null&&earlyGeometry?.matches",protected)
        self.assertIn("val direct=session.requireNativeOutput||session.nativeVerifiedEpoch==g.epoch",protected)
        self.assertIn("(!direct||native.matchedBatches==1)",protected)
        self.assertIn("native.matchedSlices==picture.contributions.size",protected)
        self.assertIn("direct=direct,",protected)
        self.assertIn("earlySlices=earlyNative,requireNativeOutput=session.requireNativeOutput",protected)
        self.assertIn("(session.requireNativeOutput||session.nativeVerifiedEpoch==g.epoch)==direct",protected)
        self.assertIn("nativePlan.matchedMaps+earlyPictureCount == composedSamples.size",protected)
        self.assertIn("earlyTrial?.protectedProgressive(nativePlan.earlyMatchedSlices+earlyPictureSlices,earlyPictureCount)",protected)

    def test_plan_r_protected_prefix_candidates_require_exact_complete_group(self):
        prefix="app/src/main/java/app/grandvisor/tiled/"
        extractor=contents(prefix+"ProtectedHevcCmafSampleExtractor.kt")
        self.assertIn("range.offset + range.size <= committed",extractor)
        self.assertIn("this.bytes === bytes && lastCommitted == bytes.size",extractor)
        self.assertIn("report.fragments.singleOrNull() == info.fragment",extractor)
        self.assertIn("box.endExclusive != data.size",extractor)
        protected=contents(prefix+"ProtectedHevcLiveComposition.kt")
        self.assertIn("it.cursor.matchesComplete(item.bytes,item.report)",protected)
        prepare = protected.split("override fun prepare(item: AlignedMedia)", 1)[1].split(
            "override fun confirmColdInitializations", 1)[0]
        self.assertLess(prepare.index("arrivedByLabel[item.label]=item.bytes.size to item.bytes.size"),
                        prepare.index("synchronized(this)"))
        self.assertIn("assembledAfterFullValidation=$assembledPictures", protected)
        self.assertIn("tryCompose(session, earlyNative=earlyNative.takeIf",protected)
        self.assertIn("session.nativeVerifiedEpoch==it.epoch",protected)
        self.assertIn("coldProgressiveGeometry(session)",protected)
        self.assertIn("val direct=session.requireNativeOutput||session.nativeVerifiedEpoch==g.epoch",protected)
        self.assertIn("val layout=outputLayout(session,configs,mixedPlan,mixedSizes,codingParametersCompatible)",protected)
        self.assertIn("earlyTrial?.protectedColdProgressive(nativePlan.earlyMatchedSlices+earlyPictureSlices,earlyPictureCount)",protected)
        self.assertIn("coldProtectedInit",contents(prefix+"F1HlsFeedCapture.kt"))
        self.assertIn("earlySlices?.takeReference",contents(prefix+"NativeProtectedPlan.kt"))
        self.assertIn("rewritten.parts.adoptVerifiedNativePrefix(staged.prefix,staged.input.tail)",contents(prefix+"NativeProtectedPlan.kt"))
        self.assertIn("(committedByLabel[label]?:bytes.size)<bytes.size",protected)
        self.assertIn("app.grandvisor.PlanRProduction.current===earlyTrial",protected)
        plan=contents(prefix+"NativeProtectedPlan.kt")
        self.assertIn("earlySlices?.take(sources, outputSets, inputs, allowPartial = true)", plan)
        self.assertIn("require(prepared.size + staged.size == inputs.size)", plan)
        self.assertIn("require(next.input === input)", plan)
        self.assertIn("inputs.any{it !in pending}",plan)
        self.assertIn("val parts = accept(entry.prefix, i.tail)",plan)
        self.assertIn("pending.values.forEach{it.fill(0)}",plan)
        reader=contents(prefix+"CmafHttpReader.kt")
        self.assertIn("offerProtected(exact,readAt)",reader)
        protected_offer=reader.split("fun offerProtected(",1)[1].split("fun declineProgressive(",1)[0]
        self.assertLess(protected_offer.index("protectedBorrow=bytes"),protected_offer.index("protectedPrefix.invoke(bytes,committed)"))
        self.assertIn("tx.prefix(", contents(prefix + "F1HlsFeedCapture.kt"))
        dash = contents(prefix + "F1DashFeedCapture.kt")
        self.assertRegex(dash, r"currentTransaction\.get\(\)\?\.takeIf \{ it\.acceptsPrefixes \}\s*\?\.prefix\(feed\.feed\.label, bytes, committed\)")
        benchmark=contents("app/src/main/java/app/grandvisor/PlanRProductionBenchmark.kt")
        qualification=contents("app/src/main/java/app/grandvisor/PlanRBenchmarkQualification.kt")
        self.assertIn('"protectedProgressiveFragments" to "MEASURED_PROTECTED_NATIVE_PREFIX"',qualification)
        self.assertIn("for((key,label) in evidence)if(steady(key)>0L)return if(startupFallbacks>0L)",qualification)
        self.assertIn('{key->steadyDelta.optLong(key)}, {key->startupNetwork.optLong(key)}',benchmark)
        self.assertIn("(protectedPrefix != null || progressive != null && validateClearFraming)",reader)
        self.assertIn("declare(candidate,false)",reader)
        self.assertIn("offerProgressive(candidate,total,count,readAt)",reader)
        self.assertIn("progressive is AsyncClearPrefix && validateClearFraming",reader)
        self.assertIn("!validateContainerFraming && protectedPrefix == null",reader)
        offer = reader.split("fun offerProgressive(", 1)[1].split("fun offerProtected(", 1)[0]
        self.assertIn("if (asyncPrefix == null) progressive?.read(bytes, offset, count, arrivedAt)", offer)
        self.assertIn("else asyncPrefix.read(bytes, offset, count, arrivedAt)", offer)
        response = reader.split("fun response(bytes:", 1)[1].split("if (size > limit)", 1)[0]
        self.assertLess(response.index("prefixInlineDrain = asyncPrefix.finish()"), response.index("return Response("))
        completed = reader.split("if(extra==C.RESULT_END_OF_INPUT){", 1)[1].split("if(extra!=1", 1)[0]
        self.assertLess(completed.index("verifyDeferred(candidate,candidate.size)"),
                        completed.index("return response(candidate, provisionalCopyBytes)"))
        decline=reader.split("fun declineProgressive(",1)[1].split("fun free(",1)[0]
        self.assertLess(decline.index("declineAttempted=true"),decline.index("progressive.decline()"))
        self.assertLess(decline.index("progressive.decline()"),decline.index("progressiveBorrow=null"))
        self.assertLess(decline.index("asyncPrefix.decline()"),decline.index("progressiveBorrow=null"))
        cleanup=reader.split("var cleanupFailure:Throwable?",1)[1]
        self.assertLess(cleanup.index("cleanup(::declineProgressive)"),cleanup.index("cleanup{free(bytes)}"))
        self.assertIn("if(result==null||progressiveBorrow!==result)",cleanup)
        self.assertIn("if(bytes===result)continue",cleanup)
        self.assertIn("if(bytes===progressiveBorrow||bytes===protectedBorrow)",reader)

    def test_plan_r_early_protected_feed_preparation_is_transactional(self):
        prefix="app/src/main/java/app/grandvisor/tiled/"
        protected=contents(prefix+"ProtectedHevcLiveComposition.kt")
        early=protected.split("fun beginAlignedPreparation(",1)[1].split("fun status(",1)[0]
        self.assertIn("state.initializationReport !== initializations[i]",early)
        self.assertIn("sourceRevision == revisions[i]",early)
        self.assertIn("candidate.bytes === item.bytes && candidate.report === item.report",early)
        extraction=early.index("prepareMediaFragment(requireNotNull(snapshot), item.bytes, item.report)")
        self.assertLess(early.index("session.feeds.getValue(item.label).inputSnapshot()"),extraction)
        self.assertLess(early.index("prefixInputs.remove(item.label)"),extraction)
        self.assertLess(early.index("snapshot=state"),extraction)
        self.assertIn("prefixInputs.values.forEach(FeedState::clearAll)",early)
        self.assertLess(extraction,early.index("prepared[item.label] = Candidate(item, window)", extraction))
        commit=early.index("publishPrepared(session,session.labels.map { prepared.getValue(it).window })")
        self.assertLess(early.index("candidate.bytes === item.bytes && candidate.report === item.report"),commit)
        self.assertLess(extraction,commit)
        self.assertLess(commit,early.index("tryCompose(session, earlyNative="))
        self.assertIn("coldCommitted=session.composedFragments!=version",early)
        self.assertIn("snapshot?.clearAll()",early)
        self.assertLess(early.index("prepared.keys == session.labels.toSet()"),early.index("tryCompose(session, earlyNative="))
        self.assertIn("prepared.values.forEach { it.window.close() }",early)
        for name in ("F1DashFeedCapture.kt","F1HlsFeedCapture.kt"):
            capture=contents(prefix+name)
            self.assertIn("ProtectedHevcLiveComposition.beginAlignedPreparation(group",capture)
            if name=="F1HlsFeedCapture.kt":
                self.assertIn("transaction.prepare(ProtectedHevcLiveComposition.AlignedMedia(",capture)
                self.assertIn("if (commitTransaction != null) commitTransaction.commit(alignedMedia)",capture)
            else:
                aligned=capture.split("private suspend fun captureAlignedMedia(",1)[1].split(
                    "/** Defensive copy of the selected DASH representation",1)[0]
                self.assertLess(aligned.index("waitForInitialization()"),
                                aligned.index("beginAlignedPreparation(group"))
                self.assertLess(aligned.index("beginAlignedPreparation(group"),
                                aligned.index("currentTransaction.set(it)"))
                self.assertLess(aligned.index("val response = reader.read(request, MAX_MEDIA_FRAGMENT_BYTES"),
                                aligned.index("if (retained == null) runInterruptible { freshRead() }"))
                read = aligned.index("if (retained == null) runInterruptible { freshRead() }")
                self.assertLess(read, aligned.index("init?.await()", read))
                self.assertIn("committed == bytes.size && inspected == null && firstUnitPreparation == null", aligned)
                self.assertIn("bytes === owned[index] && initState === sourceInit", aligned)
                self.assertIn("val inspection = async(Dispatchers.Default)", aligned)
                self.assertIn("inspection.invokeOnCompletion { inspectors.release() }", aligned)
                self.assertIn("reports[index] = inspection.await()", aligned)
                self.assertIn("onFramedProtectedUnit = offerFirstUnit", aligned)
                self.assertLess(aligned.index("firstUnitPreparation?.await()"),
                                aligned.index("verified.prepare(ProtectedHevcLiveComposition.AlignedMedia("))
                self.assertIn("staged.candidate.item.bytes.contentEquals(body)", protected)
                self.assertIn("staged.matchedBody === item.bytes && first.item.report === item.report", protected)
                self.assertLess(aligned.index("matchFirstUnit("),
                                aligned.index("verified.prepare(ProtectedHevcLiveComposition.AlignedMedia("))

                self.assertLess(aligned.index("init?.await()"),
                                aligned.index("verified.prepare(ProtectedHevcLiveComposition.AlignedMedia("))
                self.assertIn("CmafBoxInspector.inspect(bytes, init.report)", aligned)
                self.assertIn("if (transaction != null) transaction.commit(alignedMedia)",aligned)
            self.assertIn("try { earlyGroup?.close() }",capture)
        hls=contents(prefix+"F1HlsFeedCapture.kt")
        self.assertIn("if (early && (clearOutput == false || coldProtectedInit))",hls)
        self.assertIn("track?.encrypted==true&&track.protectionScheme==\"cbcs\"",hls)
        self.assertIn("config.parameterSetErrors.isEmpty()",hls)
        self.assertLess(hls.index("recordCmafResponse(group,labels[index],inits[index].bytes,inits[index].report)"),hls.index("beginAlignedPreparation(group, labels,"))
        self.assertIn("discovery?.complete(media[index],requireNotNull(reports[index]))",hls)
        self.assertIn("resolvedDuringFetch[index]?.let{return@map it}",hls)
        self.assertIn("discoveries.forEach{it?.close()}",hls)
        discovery=contents(prefix+"Hev1InbandParameterSetRecovery.kt")
        self.assertIn("active.matchesComplete(bytes,fragment)",discovery)
        self.assertIn("candidate.finish(minOf(active.info.fragment.sampleCount,MAX_DISCOVERY_SAMPLES),logVerified=false)",discovery)
        self.assertIn("beginColdAlignedPreparation(group,labels,",hls)
        self.assertIn("offerCold(index,discovery?.provisional())",hls)
        self.assertIn("candidate.confirmColdInitializations(resolvedReports)",hls)
        self.assertIn("session.coldOwner!=null",protected)
        self.assertIn("session.hasPublishedOutput||session.composedFragments!=0L",protected)
        self.assertIn("check(coldOwner==null||coldConfirmed)",protected)
        self.assertIn("if(coldCommitted)session.coldOwner=null",protected)
        self.assertIn("xs.indices.any{!xs[it].contentEquals(ys[it])}",protected)
        self.assertIn("nal.clearNalPrefixBytes == nal.nalLength",discovery)
        self.assertIn("captured.values.forEach{it.fill(0)}",discovery)
        extractor=contents(prefix+"ProtectedHevcCmafSampleExtractor.kt")
        self.assertIn("next < visitLimit",extractor)
        self.assertIn("prefixSampleLimit!=null",extractor)
        self.assertIn("if (!clear && commitTransaction == null)",hls)
        self.assertIn("val transactionInits=inits.map{it.verifiedInband?:it.report}",hls)
        self.assertIn("xs.indices.all{xs[it].contentEquals(ys[it])}",hls)
        self.assertIn("resolvedDuringFetch[index]===transactionInits[index]",hls)
        self.assertIn("preparedReports.all{it!=null}",hls)
        self.assertLess(hls.index("withContext(compositionDispatcher){transaction.close()}"),hls.index("if (!clear && commitTransaction == null)"))
        self.assertLess(hls.index("commitTransaction.commit(alignedMedia)"),hls.index("inits[index].verifiedInband=if(coldCommit!=null)"))

    def test_plan_r_exact_rolling_route_hint_and_remote_replay_clock(self):
        state=contents("app/src/main/java/app/grandvisor/AppState.kt")
        policy=contents("app/src/main/java/app/grandvisor/ArchiveCompositionSourcePolicy.kt")
        self.assertIn("previous.owners[it] === owners[it]",policy)
        self.assertIn("heights.any { it <= 0 }",policy)
        self.assertIn("nowMs - previous.observedMs < ttlMs",policy)
        self.assertIn("val allowRouteHint = PlanRProduction.reuse",state)
        self.assertIn("backend is app.grandvisor.tiled.ProtectedArchiveBackendRequired",state)
        self.assertIn("backendConfirmed = knownRolling",state)
        self.assertIn("if (singleDecoderSceneActive && previousFiniteHost == null)",state)
        sign_in=state.split("private fun signIn(token: String) {",1)[1].split("val hasVideoPlan",1)[0]
        stop=state.split("private fun stopAllInternal(cancelOffer: Boolean) {",1)[1].split("// Chrome:",1)[0]
        self.assertIn("rollingRouteHint.clear()",sign_in)
        self.assertIn("rollingRouteHint.clear()",stop)
        self.assertIn("fun stopAll() = stopAllInternal(cancelOffer = true)",state)
        add=state.split("private fun addFeeds(",1)[1].split("private fun newFeed(",1)[0]
        self.assertIn("val joinAt = if (castPlaybackHandedOff) {",add)
        self.assertIn("if(isLive||leaderTile()?.contentId!=contentId)null",add)
        self.assertIn("else castFramePositionMs.coerceAtLeast(0L)",add)
        self.assertIn("}else leaderTile()?.takeIf",add)
        self.assertGreaterEqual(state.count("if (isLive) C.TIME_UNSET else castFramePositionMs.coerceAtLeast(0L)"),2)

    def test_plan_r_exact_cast_load_admission_and_extraction_cancellation(self):
        prefix="app/src/main/java/app/grandvisor/"
        state=contents(prefix+"AppState.kt")
        for begin,end in [
            ("private fun loadLocalCastMedia(","private fun handOffCastPlayback("),
            ("private fun loadLocalBakedCast(","private fun loadGoogleBakedCast("),
            ("private fun prepareDirectCast(","private fun directCastScene("),
            ("private fun loadNativeComposedCast(","private fun sendLocalCastScene(")]:
            part=state.split(begin,1)[1].split(end,1)[0]
            self.assertLess(part.index("link.sendPlaybackLoad(body,"),part.index("beginLocalCastLoad(nextLoadId"))
        direct=state.split("private fun prepareDirectCast(",1)[1].split("private fun directCastScene(",1)[0]
        self.assertIn("castReplacementPending get() = retainedLocalLoad != null || castResources.hasRetiredMedia",state)
        self.assertIn("if (castReplacementPending)",direct)
        self.assertLess(direct.index("link.sendPlaybackLoad(body,"),direct.index("castResources.retireNative("))
        self.assertIn("retainedLoad(link, nextLoadId, LocalCastMedia.Direct(state))",direct)
        native=state.split("private fun loadNativeComposedCast(",1)[1].split("private fun sendLocalCastScene(",1)[0]
        self.assertIn("retainedLoad(link, nextLoadId, LocalCastMedia.Native(session))",native)
        self.assertIn("retainedLoad(link, nextLoadId, LocalCastMedia.Archive(relay))",state)
        rollback=state.split("private fun restoreRetainedLocalLoad(",1)[1].split("private fun handOffCastPlayback(",1)[0]
        self.assertIn("castResources.restoreLocalMedia(load.incumbent, load.replacement)",rollback)
        self.assertIn("startDirectCastSceneUpdates(incumbent.route)",rollback)
        self.assertIn("startNativeCastSceneUpdates(session)",rollback)
        pump=state.split("private fun startNativeCastPump(",1)[1].split("private suspend fun awaitCastLayout",1)[0]
        self.assertIn("if (nativeComposedCast === session && retainedLocalLoad != null && !castSceneConfirmed)",pump)
        self.assertLess(pump.index("snapshotFlow { retainedLocalLoad == null || castSceneConfirmed }"),pump.index("session.update(position)"))
        self.assertIn("pairedClockRevision.first { it != clockBeforeRestore && localLoadId == pumpLoad }",pump)
        resources=contents(prefix+"cast/CastResourceCoordinator.kt")
        restore=resources.split("fun restoreLocalMedia(",1)[1].split("fun closeBakedSession(",1)[0]
        self.assertLess(restore.index("localMedia() != rejected"),restore.index("direct = incumbent.route"))
        self.assertIn("retiredNative.singleOrNull() === incumbent.session && retiredArchive.isEmpty()",restore)
        self.assertIn("closeNativeSession(rejected.session)",restore)
        self.assertIn("is LocalCastMedia.Direct -> direct = null",restore)
        connection=contents(prefix+"cast/local/FcastConnection.kt")
        self.assertIn("if (enqueueControl(Outbound(packets))) return true",connection)
        rolling=state.split("fun retainRollingFallback()",1)[1].split("var lastSnapshot:",1)[0]
        self.assertIn("audioMaster.feed.playerOrNull?.playWhenReady=mayPlay",rolling)
        extractor=contents(prefix+"tiled/ProtectedHevcCmafSampleExtractor.kt")
        self.assertIn("sampleIndices.sorted().forEach { index ->\n                checkCurrent()",extractor)
        protected=contents(prefix+"tiled/ProtectedHevcLiveComposition.kt")
        self.assertIn("validatedConfiguration = hevc,\n                isCurrent = isCurrent",protected)

    def test_plan_r_cancelled_writers_and_versioned_rolling_publication(self):
        prefix="app/src/main/java/app/grandvisor/"
        writer=contents(prefix+"tiled/ProtectedHevcCmafFragmentWriter.kt")
        self.assertIn("if (failure is kotlinx.coroutines.CancellationException) throw failure",writer)
        self.assertGreaterEqual(writer.count("checkCurrent()"),8)
        self.assertLess(writer.index("if (!transferred) { heap?.fill(0); native?.close() }"),
                        writer.index("return writeInternal(outputInitializationSegment, request, context, false"))
        protected=contents(prefix+"tiled/ProtectedHevcLiveComposition.kt")
        self.assertIn("isCurrent = { !session.retired && isCurrent() }",protected)
        clear=contents(prefix+"tiled/ClearCmafArchiveComposition.kt")
        self.assertIn("nativeClear.publish(produced.nativeEpoch) {\n                checkCurrent()",clear)
        self.assertLess(clear.index("checkCurrent()",clear.index("nativeClear.publish(")),clear.index("geometry = plan.geometry"))
        hls=contents(prefix+"tiled/F1HlsFeedCapture.kt")
        self.assertIn("clearComposition.latestOutputVersion()",hls)
        self.assertIn("isCurrent = { owner[kotlinx.coroutines.Job]?.isActive!=false }",hls)
        archive=contents(prefix+"tiled/F1ArchiveFeedCapture.kt")
        self.assertIn("hls.latestOutputVersion(group)",archive)
        state=contents(prefix+"AppState.kt")
        self.assertIn("rollingPublication.shouldPublish(outputVersion)",state)
        self.assertIn("installedRepresentationId = installed.codecFormatId", state)
        self.assertIn("if(!inPlace && !host.feed.publishProtectedComposedOutput(outputWindow, pssh, installedRepresentationId))", state)
        self.assertLess(state.index("if(!inPlace && !host.feed.publishProtectedComposedOutput(updated, pssh, installedRepresentationId))"),
                        state.index("rollingPublication.published(requireNotNull(outputVersion),snapshot.outputTiming)"))
        installed = state.index("rollingPublication.published(outputVersion, lastSnapshot?.outputTiming)")
        release = state.index("rollingPublication.coversProgramme(", installed)
        poll = state.index("captureProgramme(programmePosition)", installed)
        self.assertLess(installed, release)
        self.assertLess(release, poll)
        self.assertIn("protectedCompositionAudioMaster !== audioMaster", state[installed:release])
        self.assertIn("composedArchiveFillingBuffer = false", state[release:poll])
        self.assertIn("startupJob?.isActive != true", state[installed:release])
        self.assertIn("host.feed.playerOrNull !== installedVideo", state[installed:release])
        self.assertIn("audioMaster.feed.playerOrNull !== installedAudio", state[installed:release])
        self.assertIn("(!castPlaybackHandedOff || stagingWireless) && pressurePausedFeed !== host.feed", state[release:poll])
        self.assertIn("installedVideo.playWhenReady = true", state[release:poll])
        self.assertIn("installedAudio.playWhenReady = true", state[release:poll])
        self.assertIn("startupWake?.close()", state[poll:])
        live=state.split("private fun startTvLiveCompositionIfEligible(",1)[1].split("private suspend fun acquireLocalCompositionWindow(",1)[0]
        start_live = "startRealF1DashCapture(contentId, labels, retainedOutput = output, reserveProgramme = reserveProgramme)"
        self.assertLess(live.index("sessionTiles.map { it.feed.sourceStream.profileLabel } != labels"),
                        live.index(start_live))
        self.assertLess(live.index("!protectedFeedsShareLicense("),live.index(start_live))
        self.assertIn("return protectedLiveDashSource === source",contents(prefix+"FeedPlayer.kt"))
        cast=contents(prefix+"cast/NativeComposedCastSession.kt")
        self.assertLess(cast.index("videoPublication.shouldPublish(outputVersion)"),cast.index("capture.outputWindow(group"))
        self.assertLess(cast.index("publication.publish(relay)"),cast.index("videoPublication.published("))

    def test_clear_and_protected_writers_remain_real_player_sources(self):
        session = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        clear = contents("app/src/main/java/app/grandvisor/tiled/HevcClearCmafGridComposer.kt")
        protected = contents("app/src/main/java/app/grandvisor/tiled/ProtectedHevcLiveComposition.kt")
        source = contents("app/src/main/java/app/grandvisor/tiled/ProtectedHevcLiveDashSource.kt")
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        self.assertIn("HevcClearCmafGridComposer.compose(", session)
        self.assertIn("HevcClearCmafFragmentWriter.writeNalParts(", clear)
        self.assertIn("emitNalParts = true", clear)
        self.assertIn("ProtectedOutputHistoryPolicy.evictions(", protected)
        self.assertIn("takeOwnership = true", source)
        self.assertIn("ProtectedDecoderSceneView(", viewer)
        self.assertIn("SingleDecoderSceneView(", viewer)

    def test_accessible_pickers_and_settings_share_live_callbacks(self):
        sheets = contents("app/src/main/java/app/grandvisor/Sheets.kt")
        self.assertIn("app.togglePick(channel)", sheets)
        self.assertIn("role = Role.Checkbox", sheets)
        self.assertIn("Role.RadioButton", sheets)
        self.assertIn(".toggleable(value = checked, role = Role.Switch", sheets)
        self.assertIn("onClick = { app.watchPicked(input = input) }", sheets)
        self.assertIn("internal fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit)", sheets)
        self.assertIn("private fun SettingRow(", sheets)

    def test_real_frame_benchmark_api_compiles_before_apk_and_has_installable_target(self):
        # A source contract that complements, never replaces, the mandatory
        # executable Kotlin compilation of BOTH benchmark variants in CI.
        # Build 811 failed late because the JUnit4 Rule was imported from the
        # wrong AndroidX package; Build 812 lacked an updated regression test.
        benchmark = contents(
            "macrobenchmark/src/main/java/app/grandvisor/macrobenchmark/"
            "PitwallFrameTimingBenchmark.kt"
        )
        module = contents("macrobenchmark/build.gradle.kts")
        application = contents("app/build.gradle.kts")
        workflow = contents(".github/workflows/android-debug-apk.yml")
        self.assertIn(
            "import androidx.benchmark.macro.junit4.MacrobenchmarkRule", benchmark
        )
        self.assertNotIn(
            "import androidx.benchmark.macro.MacrobenchmarkRule", benchmark
        )
        self.assertIn("@OptIn(ExperimentalMacrobenchmarkApi::class)", benchmark)
        self.assertIn("compilationMode = CompilationMode.Ignore()", benchmark)
        self.assertIn("metrics = listOf(FrameTimingMetric())", benchmark)
        self.assertIn('id("com.android.test")', module)
        self.assertIn('targetProjectPath = ":app"', module)
        self.assertIn("isDebuggable = false", application)
        self.assertIn(
             "testDebugUnitTest :app:lintDebug :macrobenchmark:compileDebugKotlin "
            ":macrobenchmark:compileBenchmarkKotlin", workflow
        )
        self.assertIn(":app:assembleBenchmark :macrobenchmark:assembleBenchmark", workflow)
        self.assertIn("name: pitwall-benchmark-target-apk", workflow)
        self.assertIn("path: app/build/outputs/apk/benchmark/*.apk", workflow)
        self.assertIn("name: pitwall-macrobenchmark-instrumentation", workflow)

    def test_m75_trial_is_opt_in_exact_codec_and_retries_baseline(self):
        base = "app/src/main/java/app/grandvisor/"
        settings = contents(base + "Settings.kt")
        sender = contents(base + "AppState.kt")
        archive = contents(base + "tiled/HevcArchiveVodSession.kt")
        codec = contents(base + "ComposedCodecBufferFactory.kt")
        self.assertIn("val compactClearAtlasTrial: Boolean = false", settings)
        self.assertIn("compactTrialBaseline = compactTrialBaseline", sender)
        self.assertIn("HevcArchiveDecoderCapability.supportsExactClearAtlas(baseline.codec", archive)
        self.assertIn("ClearCompactAtlasTrial.register(atlasDiagnosticSession,it)", archive)
        self.assertIn("ClearCompactAtlasTrial.accepts(compactProof,info.name", codec)
        self.assertIn("ClearCompactAtlasTrial.configured(trialSession,compactProof)", codec)
        self.assertIn("startupRollbackGeneration = recoverAfterRollback()", sender)
        self.assertIn("val recoveryGeneration = rolledBack ?: recoverAfterRollback()", sender)
        self.assertIn("if (compactTrialPreparing)", sender)
        self.assertIn("if (compactTrialPreparing || archive.compactTrialActive)", sender)
        self.assertNotIn("canApplyCompactAtlasTrial", sender)
        viewer = contents(base + "Viewer.kt")
        self.assertNotIn("Apply atlas A/B setting", viewer)
        self.assertIn('GlyphButton(Icons.Rounded.Refresh, "Retry single decoder", hint, onClick = app::retrySingleDecoder)', viewer)
        self.assertIn("suppressCompactTrial = true", sender)
        self.assertIn("ClearCompactAtlasTrial.retire(atlasDiagnosticSession)", archive)

    def test_settings_categories_and_diagnostic_visibility(self):
        base = "app/src/main/java/app/grandvisor/"
        sheets = contents(base + "Sheets.kt")
        screen = sheets.split("fun SettingsScreen(app: AppState)", 1)[1].split("fun PlanPrompt", 1)[0]
        for key in ("account", "decoder", "playback", "onboards", "live", "map", "advanced", "diagnostics", "updates", "help"):
            self.assertIn('item(key = "' + key + '")', screen)
        self.assertIn("rememberSaveable", screen)
        self.assertIn("BackHandler(enabled = openSection != null)", screen)
        playback = screen.split('item(key = "playback")', 1)[1].split('item(key = "onboards")', 1)[0]
        self.assertIn('SettingsDropdown("Commentary"', playback)
        self.assertNotIn('SwitchRow("Closed captions"', screen)
        advanced = screen.split('item(key = "advanced")', 1)[1].split('item(key = "diagnostics")', 1)[0]
        for label in ("Stream stats on tiles", "Clear-video SurfaceView", "Independent texture latch"):
            self.assertIn('SwitchRow("' + label + '"', advanced)
        self.assertIn('SettingsDropdown("Streaming type"', advanced)
        diagnostic = screen.split('item(key = "diagnostics")', 1)[1].split('item(key = "updates")', 1)[0]
        self.assertEqual(diagnostic.count("SwitchRow("), 10)
        self.assertIn('SwitchRow("Rust selection shadow (A2)"',diagnostic)
        lean_section = diagnostic.split("if (app.isTv || s.mobileRendererExperiments || s.diagnosticLogging ||",1)[1].split("if (s.diagnosticLogging)",1)[0]
        self.assertIn('SwitchRow("Rust replay session authority (experimental)"',lean_section)
        self.assertIn("For an installed clear multifeed replay",lean_section)
        self.assertIn('SwitchRow("Rust validated metadata lookup (A2 experimental)"',diagnostic)
        self.assertIn('SwitchRow("Rust archive group lanes (A2 experimental)"',diagnostic)
        stop_logging = diagnostic.split('SwitchRow("Enable diagnostic logs"',1)[1].split("s.updateDiagnosticLogging(enabled)",1)[0]
        self.assertIn("if (app.rustSelectionShadowEnabled) app.updateRustSelectionShadow(false)",stop_logging)
        self.assertIn("app.manualSelectionCandidate", lean_section)
        for name in ("Selection", "ArchiveCache", "ArchiveLane"):
            self.assertNotIn(f"app.updateRust{name}Candidate(false)",diagnostic)
        self.assertIn("app.updateRustArchiveSchedulerShadow(false)", stop_logging)
        self.assertIn('SwitchRow("Rust Track map pose (A2 experimental)"',diagnostic)
        self.assertIn('SwitchRow("Descriptor-only clear sources (experimental)"',diagnostic)
        self.assertIn('SettingsDropdown("Original overlay renderer (comparison)"', diagnostic)
        self.assertIn('PlanJRenderingSettings(app)',advanced)
        self.assertIn('PlanJRenderingSettings(app,closeViewerOnApply=true)',contents(base+'Viewer.kt'))
        self.assertIn('SwitchRow("Experimental OpenGL performance hints"', diagnostic)
        self.assertIn("s::updateOverlayPerformanceHints", diagnostic)
        self.assertIn("s.updateDiagnosticLogging(enabled)", diagnostic)
        viewer = contents(base + "Viewer.kt")
        layout = viewer.split("private fun LayoutSheet(app: AppState)", 1)[1].split("private fun MapSheet", 1)[0]
        gated = layout.split("if (app.settings.diagnosticLogging && app.tiles.isNotEmpty())", 1)[1].split("if (app.canMakeReplayClip", 1)[0]
        self.assertIn("app.singleDecoderDiagnostic", gated)
        self.assertIn("app.observedActiveVideoDecoders", gated)
        self.assertIn("app.chooseLayout(mode)", layout)
        self.assertIn("role = Role.RadioButton; selected = app.layoutMode == mode", layout)
        self.assertIn("app.settings.onboardMetrics", contents(base + "DriverCard.kt"))
        self.assertIn('putStringSet("onboardMetrics"', contents(base + "Settings.kt"))
        self.assertIn('if (protectedOutput) setSecure(true)', contents(base + "scene/ProtectedDecoderSceneView.kt"))

    def test_fresh_install_playback_defaults(self):
        settings=contents("app/src/main/java/app/grandvisor/Settings.kt")
        self.assertIn('DecoderMode.entries.firstOrNull { it.name == prefs.getString("decoderMode", null) } ?: DecoderMode.SINGLE',settings)
        self.assertIn('prefs.getBoolean("softwareDrm", true)',settings)
        self.assertIn('prefs.getBoolean("thermalPlaybackAdaptation", true)',settings)
        self.assertIn('putString("decoderMode", value.name)',settings)

    def test_mobile_production_renderer_and_rust_preference(self):
        base="app/src/main/java/app/grandvisor/"
        settings=contents(base+"Settings.kt")
        selection=contents(base+"PlanJSelection.kt")
        sheets=contents(base+"Sheets.kt")
        viewer=contents(base+"Viewer.kt")
        app=contents(base+"AppState.kt")
        auto=contents(base+"PlanJAutoBenchmark.kt")
        self.assertIn('MOBILE_DEFAULT="J-MOB-03"',selection)
        self.assertIn('if(tv)saved else PlanJSelection(MOBILE_DEFAULT,saved.custom)',selection)
        self.assertIn('if(tv)"TvV2" else "MobileV2"',selection)
        self.assertIn('PlanJDevicePolicy.startup(planJTvDevice',settings)
        self.assertIn('putString(planJKey("planJSelection")',settings)
        self.assertIn('putString(planJKey("planJCustom")',settings)
        self.assertIn('putString(planJKey("planJLastWorking")',settings)
        self.assertNotIn('putString("planJSelectionV1"',settings)
        self.assertIn('val nativeRustStitching: Boolean = true',settings)
        self.assertIn('.remove("nativeRustStitching")',settings)
        self.assertNotIn('fun updateNativeRustStitching',settings)
        self.assertNotIn('fun setNativeStitchingPreference',app)
        self.assertNotIn('SwitchRow(NativeStitchingSelection.LABEL',sheets)
        self.assertIn('if(!app.isTv&&!s.mobileRendererExperiments)',sheets)
        self.assertIn('SwitchRow("Developer rendering experiments"',sheets)
        self.assertIn('if(app.isTv||s.mobileRendererExperiments)',sheets)
        self.assertIn('!app.castingActive && (app.isTv || app.settings.mobileRendererExperiments)',viewer)
        self.assertIn('!probeOnly&&!app.isTv&&!app.settings.mobileRendererExperiments',auto)
        self.assertIn('filter{it.id==PlanJDevicePolicy.MOBILE_DEFAULT}',auto)
        self.assertIn('val mobile = listOf(',contents(base+"PlanJProfileRegistry.kt"))
        self.assertIn('val tv = listOf(',contents(base+"PlanJProfileRegistry.kt"))

    def test_f1_reserved_map_and_no_apk_preflight(self):
        layout = contents("app/src/main/java/app/grandvisor/Layouts.kt")
        workflow = contents(".github/workflows/android-debug-apk.yml")
        self.assertIn("if (mode.isF1Style) return reservedF1Map(", layout)
        self.assertIn("val reserved = reservedF1Map(mode, n, feeds.w, feeds.h, landscape, visibleOnboards)", layout)
        self.assertIn("width * 0.75f", layout)
        self.assertIn("height * 0.75f", layout)
        isolated = workflow.split("  android_unit_proof:", 1)[1].split("  build:", 1)[0]
        for name in ("LayoutsTest", "F1StyleLayoutTest", "ChromeLayoutPolicyTest",
                     "FeedPickerLayoutPolicyTest", "NamedLayoutPresetsTest", "ExpressiveUiAccessibilityTest"):
            self.assertIn("--tests app.grandvisor." + name, isolated)
        self.assertIn("test -z", isolated)

    def test_player_ui_audit_no_invalid_formats_or_eager_radio_history(self):
        base = "app/src/main/java/app/grandvisor/"
        viewer = contents(base + "Viewer.kt")
        sheets = contents(base + "Sheets.kt")
        radio = contents(base + "Radio.kt")
        app = contents(base + "AppState.kt")
        self.assertNotRegex(viewer + sheets, r"%\\+?0\\.\\d+f")
        self.assertNotIn("timing.radio.take(heard)", radio)
        self.assertNotIn("Animatable(0f)", radio)
        self.assertIn("RadioUiPolicy.heardCount(timing.radio", radio)
        self.assertIn("derivedStateOf { RadioUiPolicy.heardCount", radio)
        self.assertIn("Layouts.savedSlotsFit(positions", app)
        self.assertIn("items(count = heard", radio)
        self.assertIn("onValueChangeFinished = app::finishRadioDockResize", viewer)
        self.assertIn("RadioUiPolicy.nearestEligible(", app)

    def test_retired_diagnostics_trials_cannot_reactivate_on_upgrade(self):
        base = "app/src/main/java/app/grandvisor/"
        settings = contents(base + "Settings.kt")
        sheets = contents(base + "Sheets.kt")
        for key, declaration in (
            ("decoderLowLatencyTrial", "val decoderLowLatencyTrial: Boolean = false"),
            ("compactClearAtlasTrial", "val compactClearAtlasTrial: Boolean = false"),
            ("archiveSoftBudgetMiB", "val archiveSoftBudgetMiB: Int = 55"),
            ("archiveInFlightGuardTrial", "val archiveInFlightGuardTrial: Boolean = false"),
            ("steadyArchiveFreeTrimTrial", "val steadyArchiveFreeTrimTrial: Boolean = false"),
        ):
            self.assertIn(declaration, settings)
            self.assertIn(f'.remove("{key}")', settings)
            self.assertNotIn(f'prefs.getBoolean("{key}"', settings)
            self.assertNotIn(f'prefs.getInt("{key}"', settings)
            self.assertNotIn(f"s.{key}", sheets)
        self.assertNotIn("Clear archive buffer budget (A/B)", sheets)
        self.assertNotIn("Apply atlas A/B setting", sheets)
        self.assertIn('SwitchRow("Clear-video SurfaceView",', sheets)
        self.assertIn('SwitchRow("Independent texture latch",', sheets)
        self.assertIn('prefs.getBoolean("clearSceneSurfaceExperiment", false)', settings)
        self.assertIn('prefs.getBoolean("independentTextureLatch", true)', settings)

    def test_architecture_g_requires_explicit_workflow_dispatch(self):
        workflow = contents(".github/workflows/android-debug-apk.yml")
        push = workflow.split("  push:\n", 1)[1].split("  workflow_dispatch:\n", 1)[0]
        self.assertNotIn("- feature/architecture-g-rust-stitching", push)
        self.assertIn("- feature/pitwall-performance-audit-plan", push)
        self.assertIn("android_unit_proof_only:", workflow)
        self.assertIn("host_proof_only:", workflow)
        self.assertIn("inputs.android_unit_proof_only != true", workflow)

    def test_ci_never_assembles_or_publishes_an_apk_after_failure(self):
        workflow = contents(".github/workflows/android-debug-apk.yml")
        build, rest = workflow.split("\n  g0_emulator:\n", 1)
        matrix, publish = rest.split("\n  g0_publish:\n", 1)
        publish=publish.split("\n  resume_final:\n",1)[0]
        self.assertRegex(build,
            r"- name: Assemble debug APK\s+id: assemble_apks\s+if: success\(\)")
        self.assertNotIn("if: always() && !cancelled()", workflow)
        # Existing release/legacy runs cancel superseded runs; distinct Plan I
        # evidence stages must not cancel a still useful earlier run.
        self.assertIn("cancel-in-progress: ${{ inputs.plan_i_phase == '' || inputs.plan_i_phase == 'none' }}", workflow)
        self.assertIn("format('plan-i-{0}', inputs.plan_i_phase)",workflow)
        legacy = "github.ref != 'refs/heads/feature/architecture-g-rust-stitching'"
        self.assertIn("if: " + legacy + " && success() && steps.assemble_apks.outcome == 'success' && env.APK_SIGNING_READY == 'true'", build)
        self.assertLess(build.index("- name: Execute native RenderNode recording and replay instrumentation"),
                        build.index("- name: Upload debug APK"))
        self.assertIn("needs: [build, native_kernel_checks, campaign_validate]", matrix)
        self.assertIn("needs.build.result == 'success'", matrix)
        self.assertIn("fail-fast: false", matrix)
        self.assertIn("max-parallel: 20", matrix)
        self.assertIn("fromJSON((needs.build.outputs.test_matrix || needs.campaign_validate.outputs.test_matrix))", matrix)
        from emulator_shards import matrix as emulator_matrix
        profiles = emulator_matrix("serial",False)["include"]
        self.assertEqual({r["profile_id"] for r in profiles},{"phone31","tv31-lowram","phone36"})
        self.assertEqual([r["api"] for r in profiles].count(31),2)
        self.assertEqual([r["api"] for r in profiles].count(36),1)
        tv = next(r for r in profiles if r["profile_id"] == "tv31-lowram")
        self.assertEqual((tv["target"],tv["arch"],tv["ram"]),("android-tv","x86","2048M"))
        self.assertIn("scripts/ci_workers.py run", matrix)
        self.assertIn("inputs.plan_i_phase == 'plan-j-release' && 'g0releaseperf' || 'g0perf'",matrix)
        final=workflow.split("  campaign_regression_report:\n",1)[1].split("  focus_repair:\n",1)[0]
        self.assertIn("needs: [campaign_validate, native_kernel_checks, build, g0_critical, g0_emulator, g0_soak, m66_allocator_proof, m75_host_proof, plan_j_playback_matrix]",final)
        self.assertLess(final.index("Require all mandatory job results"),final.index("Verify phone 1–8 and TV 1/4/8 feed cases"))
        self.assertLess(final.index("Verify phone 1–8 and TV 1/4/8 feed cases"),final.index("Upload debug APK only after all regression gates"))
        self.assertIn("success() && inputs.plan_i_phase == 'plan-j-release'",final)
        self.assertIn('test "$PLAN_J_MATRIX" = success',final)
        self.assertIn('test "$APK_REUSED" = false',final)
        workers = contents("scripts/ci_workers.py")
        self.assertIn("scripts/run_rendernode_instrumentation.sh", workers)
        self.assertIn("g0.seal(dest", workers)
        self.assertIn("scripts/ci_workers.py flatten", publish)
        self.assertIn("needs: [validate_repair_dispatch, build, g0_critical, g0_soak, g0_emulator, native_kernel_checks, m75_host_proof, m66_allocator_proof, hud_thermal, hud_select, hud_deep, rust_feed_matrix, rust_feed_report, rust_adaptive_select, rust_adaptive_matrix, rust_adaptive_report, rust_endurance_select, rust_endurance_matrix, rust_endurance_report]", publish)
        self.assertIn('test "$M75_RESULT" = success', publish)
        self.assertIn('test "$M66_RESULT" = success', publish)
        self.assertIn("needs.build.result == 'success'", publish)
        self.assertIn("!inputs.resume_run_id", publish)
        self.assertIn('test "$THERMAL_RESULT" = success', publish)
        self.assertIn('test "$MATRIX_RESULT" = success', publish)
        gate = "success() && needs.g0_emulator.result == 'success'"
        restore = publish.split("- name: Restore verified APKs only after all gates", 1)[1].split("- name:", 1)[0]
        self.assertIn(gate, restore)
        self.assertIn("architecture_g0_stage.py unpack", restore)
        names = ("grandvisor-debug-apk", "pitwall-benchmark-target-apk",
                 "pitwall-macrobenchmark-instrumentation", "grandvisor-hevc-single-decoder-instrumentation")
        def uploads(job, artifact):
            return [step for step in job.split("      - name: ")
                    if "uses: actions/upload-artifact@" in step
                    and "name: " + artifact + "\n" in step]
        for name in names:
            legacy_steps = uploads(build, name)
            self.assertEqual(len(legacy_steps), 1)
            self.assertIn(legacy + " && success()", legacy_steps[0])
            steps = uploads(publish, name)
            self.assertEqual(len(steps), 1)
            self.assertIn(gate, steps[0])
            self.assertFalse(uploads(matrix, name))
        stage = build.split("- name: Upload encrypted internal test bundle", 1)[1].split("- name:", 1)[0]
        self.assertIn("g0-stage.gpg", stage)
        self.assertNotIn(".apk", stage)
        instrumentation = contents("scripts/run_rendernode_instrumentation.sh")
        self.assertIn("app.grandvisor.tiled.ArchiveSegmentDeliveryAndroidTest", instrumentation)
        self.assertIn("'OK (2 tests)'", instrumentation)
        self.assertIn("ArchitectureG0AndroidTest", instrumentation)
        self.assertIn("'OK (4 tests)'", instrumentation)


    def test_batch2_decoder_producer_detaches_before_texture_consumer_replacement(self):
        # Real production callsites, not standalone sample/test-only policy.
        for path, created, destroyed in (
            ("app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt",
             "override fun onSurfaceTextureAvailable", "override fun onSurfaceTextureDestroyed"),
            ("app/src/main/java/app/grandvisor/scene/ProtectedDecoderSceneView.kt",
             "override fun surfaceCreated", "override fun surfaceDestroyed"),
        ):
            source = contents(path)
            self.assertIn("owner.clearVideoSurface(old)", source)
            self.assertIn("SCENE_CODEC_INPUT_ATTACH", source)
            self.assertIn("SCENE_CODEC_INPUT_DETACH", source)
            self.assertIn("SCENE_CODEC_INPUT_RELEASE", source)
            self.assertIn("bufferQueueStage=", source)
            self.assertIn("physicalQueueDepth=NOT_MEASURED", source)
            creation = source.split(created, 1)[1].split("override fun", 1)[0]
            self.assertLess(creation.index('detachDecoderInput("output-replaced")'),
                            creation.index("val lifetime = surfaceLifetime.advance()"))
            self.assertIn("detachDecoderInput(", source.split(destroyed, 1)[1])
            self.assertIn("SceneFrameRatePolicy.composedOutputHint(", source)
        stage = contents("app/src/main/java/app/grandvisor/scene/SceneBufferQueueEvidence.kt")
        self.assertIn("mDequeueTimeout=0", stage)
        self.assertNotIn("NETWORK_STARVATION", stage)
        cadence = contents("app/src/main/java/app/grandvisor/scene/SceneFrameCadenceGate.kt")
        self.assertIn("SceneFrameRatePolicy.composedOutputHint", cadence)



    def test_batch2_strict_codec_surface_lease_and_adaptive_output_are_production_wired(self):
        for path in (
            "app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt",
            "app/src/main/java/app/grandvisor/scene/ProtectedDecoderSceneView.kt",
        ):
            source = contents(path)
            self.assertIn("attachedCodecPlayer: ExoPlayer?", source)
            self.assertIn("attachedCodecSurface: Surface?", source)
            self.assertIn("inputGeneration = lifetime", source)
            self.assertIn("attachDecoderInput(it, inputGeneration)", source)
            self.assertIn("!outputReadiness.canAttachInput()",source)
            bind=source.split("fun bind(nextPlayer:",1)[1].split("override fun ",1)[0]
            self.assertIn("val bindingChanged = firstBinding || atlasChanged || playerChanged",bind)
            self.assertIn("if (invalidatedEpoch == null) input?.let",bind)
            self.assertLess(bind.index("asyncInput?.discard()"),bind.index("outputReadiness.prepareInput(bindingEpoch)"))
            self.assertLess(bind.index("applyDecoderBufferSize(it, nextScene.atlasWidth, nextScene.atlasHeight)"),bind.index("outputReadiness.prepareInput(bindingEpoch)"))
            self.assertIn("if (outputReadiness.matches(bindingEpoch))",bind)
            self.assertIn("if (scene != null && outputReadiness.prepareInput(readinessEpoch))",source)
            self.assertIn("!surfaceLifetime.matches(epoch)", source)
            self.assertIn("!surface.isValid", source)
            self.assertIn("thermalForOutput()", source)
            self.assertIn("outputPower?.currentThermalStatus", source)
            self.assertIn("SceneFrameRatePolicy.composedOutputHint(", source)
        video = contents("app/src/main/java/app/grandvisor/FrameThinning.kt")
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        policy = contents("app/src/main/java/app/grandvisor/AdaptivePlaybackCadence.kt")
        self.assertIn("outputCadence.outputFps(thinner.estimatedSourceFps(), playbackSpeed)", video)
        self.assertIn("AdaptivePlaybackCadenceObserver(context)", video)
        self.assertIn("ThinningRenderersFactory(context, outputCadence, programmeTrace, archiveRenderer)", player)
        self.assertIn("archiveRenderer.terminal = directTerminal", player)
        self.assertIn("ArchiveProgrammeDrm(drmManager)", player)
        self.assertIn("outputCadence.composedSingle = true", player)
        self.assertIn("outputCadence.composedSingle = false", player)
        self.assertIn("composedSingle && pipelineHealthy && canDisplayAll && thermalStatus in 0..1", policy)
        self.assertIn("if (speed <= 1.15f) return media.toFloat()", policy)
        # Codec/DRM producer must be released before wiping the CMAF source it
        # might still be reading; no DRM bypass or per-tile extra player.
        release = player.split("    fun release() {", 1)[1].split("    private fun explain(", 1)[0]
        self.assertLess(release.index("player.releaseWithCodecConfirmation()"), release.index("archive?.close()"))
        archive = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        self.assertIn("private val uniformAtlasPlan:", archive)
        self.assertIn("private val uniformCells:", archive)
        self.assertIn("val mixedInputs = sourceTiles", archive)
        self.assertIn("val cells = mixedAtlas?.cells ?: compact?.cells ?: uniformCells", archive)


    def test_batch12_hardening_media3_source_ownership_is_transactional(self):
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        protected = player.split("    internal fun installPreparedProtectedPlayback(", 1)[1].split(
            "    internal suspend fun startProtectedComposedPlayback(", 1)[0]
        self.assertIn("val previous = protectedLiveDashSource", protected)
        self.assertIn("if (protectedLiveDashSource === nextSource) protectedLiveDashSource = previous", protected)
        self.assertIn("if (!handoffInstalled)", protected)
        self.assertLess(protected.index("player.prepare()"), protected.index("previous?.release()"))
        clear = player.split("    internal fun startArchiveVodPlayback(", 1)[1].split(
            "    internal fun selectArchiveAudio", 1)[0]
        self.assertIn("val previousArchive = archiveVodSession", clear)
        self.assertIn("if (archiveVodSession === session) {", clear)
        self.assertIn("archiveVodSession = previousArchive", clear)
        self.assertLess(clear.index("player.prepare()"), clear.index("previousArchive?.closeAfterReplacingGraph(session)"))
        restore = player.split("    fun stopProtectedComposedPlayback(", 1)[1].split(
            "    /** Clears only the source-tile video lock", 1)[0]
        self.assertIn("val priorProtected = protectedLiveDashSource", restore)
        self.assertIn("val priorArchive = archiveVodSession", restore)
        self.assertLess(restore.index("player.setMediaItem("), restore.index("priorProtected?.release()"))
        self.assertLess(restore.index("prepareOrdinarySource()"), restore.index("priorArchive?.close()"))
        ordinary=player.split("private fun prepareOrdinarySource()",1)[1].split("private var directSelectionReceipt",1)[0]
        self.assertIn("player.prepare()",ordinary)
        release = player.split("    fun release() {", 1)[1].split(
            "    private fun explain(", 1)[0]
        self.assertLess(release.index("player.releaseWithCodecConfirmation()"), release.index("archive?.close()"))
        self.assertLess(release.index("player.releaseWithCodecConfirmation()"), release.index("protectedSource?.release()"))

    def test_batch12_hardening_decoder_follows_real_scene_display_not_default_display(self):
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        observer = contents("app/src/main/java/app/grandvisor/AdaptivePlaybackCadence.kt")
        viewer = contents("app/src/main/java/app/grandvisor/Viewer.kt")
        self.assertIn("@Volatile var activeDisplayId: Int = -1", observer)
        self.assertIn("displayManager.getDisplay(requestedDisplay)?.refreshRate", observer)
        self.assertNotIn("Display.DEFAULT_DISPLAY", observer)
        self.assertIn("setComposedOutputDisplay(owner: Any, displayId: Int?)", player)
        self.assertIn("if (outputDisplayOwner !== owner) return", player)
        self.assertIn("outputCadence.activeDisplayId = -1", player)
        self.assertIn("app.protectedRollingScenePlayer === host", viewer)
        self.assertIn("app.installedAtlasFor(host) === atlas", viewer)
        self.assertEqual(viewer.count("if (displayId == null || currentOwner()) host.setComposedOutputDisplay(target, displayId)"), 2)
        self.assertIn("app.isInstalledClearSceneOwner(host, atlas)",viewer)
        for scene in (
            "app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt",
            "app/src/main/java/app/grandvisor/scene/ProtectedDecoderSceneView.kt",
        ):
            source = contents(scene)
            self.assertIn("var onDisplaySelected: (Int?) -> Unit", source)
            self.assertIn("onDisplaySelected(null)", source)
            self.assertIn("onDisplaySelected(", source)

    def test_batch12_archive_datasource_rejects_malformed_ranges_without_overflow(self):
        source = contents("app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt")
        self.assertIn("spec.length < 0L && spec.length != C.LENGTH_UNSET.toLong()", source)
        self.assertIn("val extent = piece?.size ?: body.size", source)
        self.assertIn("spec.position !in 0..extent.toLong()", source)
        self.assertIn("val available = extent.toLong() - spec.position", source)
        self.assertIn("offset > buffer.size - length", source)
        self.assertIn("if (cursor >= end) return C.RESULT_END_OF_INPUT", source)

    def test_batch12_hardening_all_error_surface_messages_redact_tokens(self):
        feed = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("return DiagnosticRedaction.redact(", feed)
        self.assertIn("Composed source initialization failed: ${DiagnosticRedaction.redact(", app)
        self.assertIn("terminalReason = DiagnosticRedaction.redact(", app)
        self.assertIn("castStatus = DiagnosticRedaction.redact(", app)

    def test_post833_cast_leases_caption_source_and_control_ownership(self):
        base = "app/src/main/java/app/grandvisor/"
        cast = contents(base + "cast/ComposedCmafRelay.kt")
        archive = contents(base + "cast/SceneCastRelay.kt")
        native = contents(base + "cast/NativeComposedCastSession.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        sender = contents(base + "AppState.kt")
        capture = contents(base + "tiled/F1HlsFeedCapture.kt")
        player = contents(base + "FeedPlayer.kt")
        self.assertIn("RelayResourceStore(", cast)
        self.assertIn("RelayHttpRange.parse(", cast)
        self.assertIn("session.segmentLease(", archive)
        self.assertIn("lease.writeTo(output", archive)
        self.assertIn("takeOwnership = true", native)
        self.assertIn("if (!windowTransferred) window.zero()", native)
        self.assertIn("ReceiverMediaPolicy.validateResource(spec.uri.toString()", receiver)
        self.assertIn("CaptionControlProtocol.matchesLoad(", receiver)
        self.assertIn("CastSessionCoordinator()", sender)
        self.assertIn("archiveCaptionSource(", capture)
        self.assertIn("setOf(C.TRACK_TYPE_TEXT)", player)
        self.assertIn("ClearCaptionPlaylist.rewrite(", archive)
        self.assertIn("ClearCaptionPlaylist.isWebVtt(bytes)", archive)

    def test_google_archive_scene_wakes_on_adoption_before_handoff_proof(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        owner = sender.split("private fun googleArchiveSceneSender(", 1)[1].split("private fun wakeForAdoptedGoogleSceneLoad(", 1)[0]
        self.assertIn("googleSceneAdoptedLoad == googleLoadId && ownedGoogleRemoteClient() != null", owner)
        status = sender.split("val relay = castRelay ?: return\n            val matches =", 1)[1].split("fun openCastPicker(", 1)[0]
        self.assertLess(status.index("if (!matches)"), status.index("wakeForAdoptedGoogleSceneLoad()"))
        self.assertLess(status.index("wakeForAdoptedGoogleSceneLoad()"), status.index("canHandOffGoogle("))
        scene_loop = sender.split("private fun startCastSceneUpdates(", 1)[1].split("private fun canReplaceCastSelection(", 1)[0]
        self.assertIn("googleArchiveProjection(relay,programme)", scene_loop)
        self.assertIn("if (localChosen || googleSender != null && !projectionRejected) castVideoScene(relay.session,projection)", scene_loop)
        self.assertIn('put("retainedArchive",true)', scene_loop)
        self.assertIn("matchesPublishedLanes(scene,relay.session.sourceLabels,windowIds)", scene_loop)
        self.assertIn("installedWindowIds = windowIds", scene_loop)
        self.assertLess(scene_loop.index("observeReceiverRevision("), scene_loop.index("sender.sendMessage("))
        binding = sender.split("private fun matchingReceiverPublication(", 1)[1].split("private fun matchesPublishedLanes(", 1)[0]
        self.assertIn("if (localChosen) castSceneConfirmed", binding)
        self.assertIn("googleArchiveSceneSender(relay) === receiver", binding)

    def test_google_camera_load_requests_initial_motion_before_remote_status(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        load = sender.split("private fun loadGoogleCastMedia(", 1)[1].split("private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        self.assertIn("replacingLoad != null && replacingLoad == googleLoadId", load)
        self.assertIn("matchesPublishedLanes(it, relay.session.sourceLabels)", load)
        self.assertIn("pendingReceiverCameraAddition(CameraPlaybackOwner.GOOGLE_CAST) === cameraEdit", load)
        self.assertLess(load.index("observeReceiverRevision("), load.index("googleMotionReceipt.request("))
        self.assertLess(load.index("googleMotionReceipt.request("), load.index('put("pitwallMotionRevision"'))
        self.assertLess(load.index('put("pitwallMotionRevision"'), load.index("client.load("))
        self.assertIn("initialGoogleScene = initialMotionScene.takeIf { initialRevision != null }", load)
        listener = sender.split('"layoutMoving" -> if (!localChosen && googleCastSession === session', 1)[1]
        self.assertLess(listener.index("googleMotionReceipt.receive(session,googleLoadId"), listener.index("googleArchiveLoad = true"))

    def test_native_manual_and_director_edits_cannot_replace_the_playing_programme(self):
        source = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        validate = source.split("private fun validatePlay(", 1)[1].split("private data class PreparedPlay", 1)[0]
        self.assertIn('custom?.optBoolean("pitwallCameraMotion") == true && custom.has("pitwallStream")', validate)
        self.assertIn('custom.has("pitwallReplayContinuation") || custom.has("pitwallLiveContinuation")', validate)

        play = source.split("private fun play(body: JSONObject)", 1)[1].split("private suspend fun replayContinuation(", 1)[0]
        self.assertIn('metadata.has("pitwallStream") && metadata.optBoolean("pitwallCameraMotion")', source)
        self.assertIn('val continuityRequired = requiresProgrammeContinuity(candidateMetadata)', play)
        self.assertLess(play.index("require(!requiresProgrammeContinuity(metadata) || retainPrevious && relayPreflight)"),
                        play.index("stopPlayback()"))
        self.assertIn('if (!continuityRequired) return true', play)
        self.assertLess(play.index("require(!continuityRequired) {"),
                        play.index('requireNotNull(account).authorize(request, prepareSharedProgramme = reserved)'))
        self.assertLess(play.index("queueReplayCut(candidate, nextBody, continuation"),
                        play.index("if (continuityRequired) {"))
        self.assertLess(play.index("if (continuityRequired) {"), play.index("installReplayContinuation("))
        self.assertIn("!authorizationStarted && retainedLoadRollback === rollback", play)
        self.assertIn('val edge = if (continuityRequired || continuation?.resized == true) null', play)


    def test_standard_google_replacement_waits_for_receiver_clock_before_retiring_the_incumbent(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        status = sender.split("private val googleRemoteCallback =", 1)[1].split("fun openCastPicker", 1)[0]
        self.assertLess(status.index("replacementClock.ready("), status.index("handOffCastPlayback(remote."))
        self.assertIn("remote.mediaStatus?.streamPosition", status)
        self.assertIn("expectPlaying = playing", status)
        load = sender.split("private fun loadGoogleCastMedia(", 1)[1].split("private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        self.assertIn("if (!usesLayoutCastReceiver && incumbentRelay != null)", load)
        self.assertIn("standardGoogleReplacementClock === proof && currentGoogleMediaMatches(client)", load)
        self.assertIn("client.requestStatus()", load)
        self.assertIn("StandardGoogleReplacementClock(loadId, startPosition,", load)
        self.assertIn("originalEntry=${replacementClock.originalEntry} evidence=RECEIVER_MEDIA_STATUS", status)
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        queue = receiver.split("private fun queueReplayCut(", 1)[1].split("private fun isProgrammeSelected(", 1)[0]
        self.assertLess(queue.index("cache.matchesCut("), queue.index("cache.sealCut("))

        resources = contents("app/src/main/java/app/grandvisor/cast/CastResourceCoordinator.kt")
        self.assertIn("retiredNativePump != null || retiredBaked.isNotEmpty()", resources)

    def test_cast_cold_replacements_keep_the_camera_request_that_started_preparation(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        archive = sender.split("private fun applyFullSceneCast(", 1)[1].split("private fun prepareBakedCast(", 1)[0]
        native = sender.split("private fun prepareNativeComposedCast(", 1)[1].split("private fun nativeQualityWindowOpen(", 1)[0]
        self.assertIn("val relayRoute = if (usingLocalReceiver) CameraPlaybackOwner.GRANDVISOR_CAST else CameraPlaybackOwner.GOOGLE_CAST", archive)
        for preparation, route, start in ((archive, "relayRoute", "F1ArchiveFeedCapture("),
                                          (native, "CameraPlaybackOwner.GRANDVISOR_CAST", "NativeComposedCastSession(")):
            self.assertLess(preparation.index(f"pendingReceiverCameraAddition({route})"),
                            preparation.index(start))
            self.assertIn(f"matchingReceiverSelection({route})", preparation)
            self.assertIn("cameraEdit = cameraEdit", preparation)
            self.assertLess(preparation.index("watchCameraPreparation("), preparation.index(start))
            self.assertIn("retirementWatch?.cancel()", preparation)
        load = sender.split("private fun loadNativeComposedCast(", 1)[1].split("private fun sendLocalCastScene(", 1)[0]
        self.assertIn("matchesPublishedLanes(layout, session.sourceLabels)", load)
        self.assertLess(load.index('put("pitwallCameraMotion"'), load.index("link.sendPlaybackLoad("))
        self.assertIn("else cameraEdit.takeIf { measureCamera }", load)
        self.assertIn("publication.dispatchTo(nextLoadId,revision,System.nanoTime(),::send)", load)
        self.assertIn("link.sendPlaybackLoad(body,playing,preserveOnBackpressure = continuationEdit)", load)
        receipt = sender.split("val nativeDrawPeer = ", 1)[1].split("if (sampleWallBase", 1)[0]
        self.assertLess(receipt.index("pairedNativeDraws.observe("),
                        receipt.index("confirmPairedCameraReplacement(nativeDrawPeer, pairedNativeDraws, at, receivedNs)"))
        self.assertLess(receipt.index("pairedArchiveDraws.observe("),
                        receipt.index("confirmPairedCameraReplacement(archivePeer, pairedArchiveDraws, at, receivedNs)"))
        binding = sender.split("private fun confirmPairedCameraReplacement(", 1)[1].split(
            "private fun matchingReceiverPublication(", 1)[0]
        self.assertIn("tiles.map { it.channel },draws,atMs,atNs", binding)
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        self.assertIn('val requestedCameraMotion = custom?.optBoolean("pitwallCameraMotion") == true', receiver)
        self.assertIn('requestedCameraMotion && custom?.has("pitwallClearArchive") == true', receiver)
        self.assertIn("sampleCameraStart(model)", receiver)
        self.assertIn("frame.formatId != atlas.codecFormatId", receiver)
        self.assertIn("initialThermalStatus = if (!castPlaybackHandedOff && !qualityReplacement)", archive)
        consent = archive.index("needsGoogleArchiveVideoOnlyConsent(googleArchiveTimingDescriptor())")
        self.assertLess(consent, archive.index("castResources.retireArchive(relay)"))
        self.assertLess(consent, archive.index("loadGoogleCastMedia(requireNotNull(relay)"))
        self.assertLess(archive.index("val incumbentGoogleRelay"), archive.index("castResources.retireArchive(relay)"))
        google = sender.split("private fun loadGoogleCastMedia(", 1)[1].split("private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        restore = google.split("fun restoreIncumbentAfterFailedLoad()", 1)[1].split("val media = ", 1)[0]
        self.assertIn("googleLoadId != loadId", restore)
        self.assertIn("googleCastSession !== incumbentSession", restore)
        self.assertLess(restore.index("CastRecoveryPolicy.matchesGoogleLoad"), restore.index("castResources.restoreLocalMedia"))
        self.assertLess(restore.index("castResources.restoreLocalMedia"), restore.index("googleLoadId = incumbentId"))
        self.assertEqual(google.count("if (!restoreIncumbentAfterFailedLoad())"), 2)
        timeout_callback = google.split('watchGoogleLoad(loadId, if (usesLayoutCastReceiver)', 1)[1].split(
            "val startPosition", 1)[0]
        self.assertLess(timeout_callback.index("retireFailedCameraLoad()"),
                        timeout_callback.index("restoreIncumbentAfterFailedLoad()"))
        watchdog = sender.split("private fun watchGoogleLoad(", 1)[1].split("private fun failGoogleCastLoad(", 1)[0]
        self.assertLess(watchdog.index("googleLoadId == loadId && !googleHasPlayed && !localChosen"),
                        watchdog.index("restoreIncumbent?.invoke()"))
        self.assertLess(watchdog.index("restoreIncumbent?.invoke()"), watchdog.index("failGoogleCastLoad("))

    def test_cast_archive_load_waits_for_concurrent_validation_and_correlates_the_new_load(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        archive = sender.split("private fun applyFullSceneCast(", 1)[1].split("private fun prepareBakedCast(", 1)[0]
        self.assertLess(archive.index("val timelineReady = async"), archive.index("val audioReady = async"))
        self.assertLess(archive.index("requireNotNull(relay).validateAudio()"), archive.index("timelineReady.await()"))
        self.assertLess(archive.index("val scene = if (usingLocalReceiver"), archive.index("val validatedAudioNs = audioReady.await()"))
        self.assertLess(archive.index("val validatedTimelineNs = timelineReady.await()"),
                        archive.index("loadLocalCastMedia(requireNotNull(relay)"))
        self.assertLess(archive.index("val validatedAudioNs = audioReady.await()"),
                        archive.index("loadGoogleCastMedia(requireNotNull(relay)"))
        entry = archive.index("val entryPosition = CastRecoveryPolicy.validatedArchivePosition(")
        self.assertLess(archive.index("session.checkRelayTimeline(relayPosition)"), entry)
        self.assertLess(entry, archive.index("castResources.retireArchive(relay)"))
        self.assertIn("time = entryPosition", archive[entry:])
        self.assertIn("validatedPositionMs = entryPosition", archive[entry:])
        google = sender.split("private fun loadGoogleCastMedia(", 1)[1].split("private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        self.assertIn("val startPosition = validatedPositionMs ?: castFramePositionMs.coerceAtLeast(0L)", google)
        self.assertIn('put("pitwallArchiveEntry", JSONObject().put("previousId", replacingLoad)', google)
        self.assertIn('.put("positionMs", validatedPositionMs)', google)
        load = sender.split("private fun loadLocalCastMedia(", 1)[1].split("private fun retainedLoad(", 1)[0]
        self.assertIn("matchesPublishedLanes(scene, relay.session.sourceLabels)", load)
        self.assertIn("preserveOnBackpressure = publication != null", load)
        self.assertLess(load.index("if (cameraEdit != null && publication == null)"), load.index("link.sendPlaybackLoad("))
        native = sender.split("private fun loadNativeComposedCast(", 1)[1].split("private fun sendLocalCastScene(", 1)[0]
        self.assertLess(native.index("if (cameraEdit != null && !measureCamera)"), native.index("link.sendPlaybackLoad("))
        self.assertLess(load.index("publication.dispatchTo"), load.index("beginLocalCastLoad"))
        self.assertLess(load.index("beginLocalCastLoad"), load.index("trackPairedCameraReplacement"))

    def test_paired_clear_archive_preflight_leaves_load_independent_of_its_video_read(self):
        base = "app/src/main/java/app/grandvisor/cast/local/"
        receiver = contents(base + "PitwallReceiverActivity.kt")
        staging = receiver.split("if (key is PairedArchivePreparationKey) {", 1)[1].split(
            "check(key is PairedReplayPreparationKey)", 1)[0]
        self.assertIn("::displayedControllerPosition", staging)
        self.assertLess(staging.index("early.manifest.publish()"), staging.index("prepareArchiveResources("))
        self.assertIn("ownsEarlyReplay(early) && current.playbackState == Player.STATE_READY", staging)
        commit = receiver.split("val bytesStaged = startup?.seal(allowIncompleteMedia = allowIncompleteMedia) ?: 0", 1)[1].split(
            "startPlayer(nextBody, preparedStartMs)", 1)[0]
        self.assertLess(commit.index("early?.worker?.cancel()"), commit.index("stopPlayback()"))
        self.assertNotIn("early?.worker?.join", commit)
        self.assertIn("step=VIDEO_USED", receiver)
        self.assertIn("key is PairedArchivePreparationKey || key is PairedReplayPreparationKey && !key.automatic", receiver)
        cache = contents(base + "ReceiverReplayStartup.kt")
        self.assertIn("spec.uriPositionOffset != 0L || !ordinaryFullRead(spec)", cache)
        self.assertIn("now() < mediaExpiresAtMs && read.readyBytes() > 0", cache)
        transfer = contents(base + "ReceiverProgressiveRead.kt")
        self.assertIn("source.uri != uri || length !in 1L..byteLimit.toLong()", transfer)
        self.assertIn("available < bytes.size && !reportedEarly", transfer)
        self.assertIn("firstFramedMediaEnd?.takeIf { position >= it }", transfer)
        self.assertIn("CAST_REPLAY_PROGRESSIVE_UNIT bytes=$it beforeRelayEof=true scope=FRAMING", transfer)

    def test_paired_native_preflight_reuses_only_the_exact_authorized_joint_cut(self):
        base = "app/src/main/java/app/grandvisor/cast/local/"
        receiver = contents(base + "PitwallReceiverActivity.kt")
        stage = receiver.split("private fun stageEarlyReplay(", 1)[1].split("private fun adoptEarlyReplay(", 1)[0]
        self.assertIn("grant?.coversContinuation(authorization) != true", stage)
        self.assertIn("account.matchesCurrent(this@PitwallReceiverActivity)", stage)
        self.assertIn("early.cache.planCut(manifest, key.originUs", stage)
        self.assertLess(stage.rindex("early.manifest.publish()"), stage.index("early.cache.prepareCut("))
        self.assertIn("earlyReady.cutResources == cutPlan", receiver)
        self.assertIn("stagedMotion == firstPlan", receiver)
        self.assertIn("cache.coversCut(queuedPlan) &&", receiver)
        self.assertIn("retainedGrant?.coversContinuation(request) == true", receiver)
        self.assertIn("cache.sealCut(plan) ?: run {", receiver)
        self.assertIn("programme != null && sameQueuedProgramme(candidateMetadata, continuation.owner, programme)", receiver)
        cache = contents(base + "ReceiverReplayStartup.kt")
        self.assertIn("cut.programmeTimeUs - originUs", cache)
        self.assertIn("index.getTimeUs(number) != periodPositionUs", cache)

    def test_standard_google_archive_load_retires_camera_without_claiming_motion(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        load = app.split("private fun loadGoogleCastMedia(", 1)[1].split("private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        failure = load.split("fun retireFailedCameraLoad()", 1)[1].split("fun restoreIncumbentAfterFailedLoad()", 1)[0]
        self.assertIn("else if (castRelay === relay && googleCastRemoteClient === client && googleLoadId == loadId)", failure)
        self.assertIn("cameraEdit?.retireUnsent()", failure)
        self.assertIn("if (!usesLayoutCastReceiver) cameraEdit?.retireUnsent()", load)
        self.assertIn("usesLayoutCastReceiver && castSceneConfirmed && playing", load)

    def test_cast_camera_replacement_cooldown_is_scoped_to_the_attempted_selection(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        check = sender.split("private fun canReplaceCastSelection()", 1)[1].split("val castFramePositionMs", 1)[0]
        self.assertNotIn("castRetryAfter", sender)
        self.assertLess(check.index("!castSceneConfirmed || castBusy || castReplacementPending"),
                        check.index("castCoordinator.canPrepareSelection("))
        self.assertIn("rejectedLocalSelection == selection", check)
        for start, end in (("applyFullSceneCast", "prepareBakedCast"),
                           ("prepareDirectCast", "startDirectCastSceneUpdates"),
                           ("prepareNativeComposedCast", "nativeQualityWindowOpen")):
            with self.subTest(start=start):
                route = sender.split(f"private fun {start}(", 1)[1].split(f"private fun {end}(", 1)[0]
                self.assertIn("castCoordinator.noteSelectionAttempt(", route)
        direct = sender.split("private fun startDirectCastSceneUpdates(", 1)[1].split("private fun directCastScene(", 1)[0]
        self.assertIn("pulse.await(castSceneWake, wakeAtStart)", direct)

    def test_cast_retirement_wakes_admission_only_after_worker_exit(self):
        path = "app/src/main/java/app/grandvisor/"
        sender = contents(path + "AppState.kt")
        resources = contents(path + "cast/CastResourceCoordinator.kt")
        inventory = contents(path + "cast/CastRetirementInventory.kt")
        self.assertIn("if (inventory.track(owner)) scope.launch", resources)
        self.assertIn("{ awaitRetirement(owner) } == true) onMediaRetired()", resources)
        self.assertIn("runInterruptible(Dispatchers.IO)", inventory)
        self.assertIn("it.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)", inventory)
        for relay in ("SceneCastRelay", "ComposedCmafRelay"):
            wait = contents(path + f"cast/{relay}.kt").split("internal suspend fun awaitRetirement()", 1)[1]
            self.assertLess(wait.index("releaseCompleted.await()"), wait.index("awaitRelayWorkerTermination("))
            self.assertIn("&& retirementVerified()", wait.split("\n    }", 1)[0])
        native = contents(path + "cast/NativeComposedCastSession.kt")
        self.assertIn("captureReleaseCompleted.await()", native)
        self.assertIn("captureRetired && !releaseFailed && relay.awaitRetirement()", native)
        self.assertIn("owner.mediaRetirementVerified() && owner.graphicsRetirementVerified()", resources)
        self.assertIn("closingNative, owner, NativeComposedCastSession::awaitRetirement", resources)
        self.assertIn("closingArchive, owner, SceneCastRelay::awaitRetirement", resources)
        self.assertIn("closingBaked, owner, BakedCastLiveSession::awaitMediaRetirement", resources)
        self.assertIn("castSceneWake.update { it + 1 }", sender)
        self.assertIn("if (!castSceneConfirmed || castBusy || castReplacementPending) return false", sender)

    def test_google_route_chooser_does_not_stop_the_working_destination(self):
        base = "app/src/main/java/app/grandvisor/"
        button = contents(base + "cast/GoogleCastPlayerButton.kt")
        lifetime = contents(base + "PlaybackLifetime.kt")
        sender = contents(base + "AppState.kt")
        self.assertIn("super.showDialog().also", button)
        self.assertNotIn("stopFullSceneCast", button)
        self.assertIn("app.onGoogleCastSessionStarting(session)", lifetime)
        self.assertIn("app.onGoogleCastSessionStarted(session)", lifetime)
        started = sender.split("fun onGoogleCastSessionStarted(", 1)[1].split(
            "fun onGoogleCastSessionAvailable(", 1)[0]
        self.assertLess(started.index("finishGoogleSessionStart(session)"),
                        started.index("googleCastSourceUnavailable(tiles)"))
        self.assertLess(started.index("client == null || !session.isConnected || unavailable != null"),
                        started.index("stopFullSceneCast()"))
        rejection = sender.split("private fun rejectNewGoogleCastSession(", 1)[1].split(
            "fun startFullSceneCast(", 1)[0]
        self.assertIn("installed === session", rejection)
        self.assertIn("manager.currentCastSession === session", rejection)
        self.assertIn("manager.endCurrentSession(false)", rejection)
        self.assertNotIn("stopFullSceneCast()", rejection)
        refresh = sender.split("fun onGoogleCastSessionAvailable(", 1)[1].split(
            "private fun activateGoogleCastSession(", 1)[0]
        self.assertIn("castCoordinator.isStartingGoogleSession(session)", refresh)
        self.assertNotIn("stopFullSceneCast()", refresh)
        stop = sender.split("private fun stopCasting(", 1)[1].split("private fun prepareDirectCast(", 1)[0]
        self.assertIn("castCoordinator.cancelGoogleSessionStart()", stop)
        self.assertLess(stop.index("googleTimingNegotiationJob?.cancel()"), stop.index("releaseCastRelay("))
        activation = sender.split("private fun activateGoogleCastSession(", 1)[1].split(
            "fun onGoogleCastSessionEnded(", 1)[0]
        self.assertLess(activation.index("|| !googleCastSelected) return"), activation.index("loadGoogleCastMedia(relay)"))
        disconnection = sender.split("fun onGoogleCastSessionEnded(", 1)[1].split(
            "fun onGoogleCastStartFailed(", 1)[0]
        self.assertLess(disconnection.index("if (localChosen || !googleCastSelected) return"),
                        disconnection.index("releaseCastRelay()"))
        self.assertNotIn("fun openMiracast()", sender)
        self.assertNotIn("ExternalDisplayController(this, app)", contents("app/src/main/java/app/grandvisor/MainActivity.kt"))
        activate_wireless = sender.split("internal fun activateExternalDisplay(", 1)[1].split(
            "internal fun ownsExternalDisplay(", 1)[0]
        self.assertLess(activate_wireless.index("if (!externalDisplayRequested || tiles.isEmpty()) return false"),
                        activate_wireless.index("stopCasting(resumeLocal = true)"))

    def test_wireless_presentation_waits_for_paired_receiver_rendering(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        connect = sender.split("internal fun connectLocalCast(", 1)[1].split(
            "private fun connectLocalCastAttempt(", 1)[0]
        self.assertIn("if (externalDisplayActive) stopCasting(resumeLocal = true) else stopFullSceneCast()", connect)
        receipt = sender.split("protocol.RENDERING ->", 1)[1].split("protocol.PLAYBACK_UPDATE ->", 1)[0]
        self.assertLess(receipt.index("castCoordinator.accepts(renderedId)"), receipt.index("handOffCastPlayback()"))
        self.assertLess(receipt.index("handOffCastPlayback()"), receipt.index("sendLocalCastVolume()"))
        handoff = sender.split("private fun handOffCastPlayback(", 1)[1].split("private fun returnCastPlayback(", 1)[0]
        self.assertLess(handoff.index("suspendForRemotePlayback(true)"), handoff.index("stopExternalDisplay()"))
        prepare = sender.split("private fun applyFullSceneCast(", 1)[1].split("private fun prepareBakedCast(", 1)[0]
        self.assertIn("val bakeClear = verifiedClear && !retainPresentation", prepare)
        self.assertIn("retainPresentation && verifiedClear && activeComposition == null", prepare)

    def test_paired_clear_archive_waits_for_wireless_video_and_receiver_mute_before_takeover(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        handback = sender.split("private fun stageExternalArchiveHandback(", 1)[1].split(
            "private suspend fun muteExternalArchiveReceiver(", 1)[0]
        request = handback.index("val muted = muteExternalArchiveReceiver(handoff)")
        self.assertLess(handback.index("feed.prepareMutedOutputAudio()"), handback.index("hasExternalHandoffFrame"))
        self.assertLess(handback.index("hasExternalHandoffFrame"), request)
        self.assertLess(request, handback.index("preparedExternalFeed = feed"))
        ack = sender.split('action == "outputHandoffMuted"', 1)[1].split('action == "retainedLayoutSubmitted"', 1)[0]
        self.assertLess(ack.index("handoff.ticket == body.optString"), ack.index("handoff.muted.complete(true)"))
        google = sender.split("private suspend fun muteExternalArchiveReceiver(", 1)[1].split(
            "private fun cancelExternalArchiveHandback(", 1)[0]
        self.assertLess(google.index("receiver.client.setStreamMute(true)"), google.index("handoff.muted.complete(result.status.isSuccess)"))
        self.assertLess(google.index("ownsExternalArchiveReceiver(handoff)"), google.index("handoff.muted.complete(result.status.isSuccess)"))
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        mute = receiver.split('"outputHandoffMute" -> {', 1)[1].split('"cancelReplacement"', 1)[0]
        self.assertLess(mute.index("applyReceiverVolume(current)"), mute.index("current.createMessage"))
        self.assertIn("setLooper(current.playbackLooper)", mute)

    def test_direct_handback_checks_secure_picture_and_reuses_prepared_feed(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        eligibility = sender.split("private fun directChannelHandback(", 1)[1].split(
            "private fun externalArchivePosition(", 1)[0]
        self.assertIn("it.secureSession != null", eligibility)
        self.assertIn("output.supportsProtectedEdits()", eligibility)
        self.assertIn("playOfferEpoch.owns(permission)", eligibility)
        picture = sender.split("private fun hasExternalHandoffFrame(", 1)[1].split(
            "private fun stageExternalArchiveHandback(", 1)[0]
        self.assertIn("handoff.feed.hasLoadedDrmKeys", picture)
        self.assertIn("requireSurfaceView = origin.protectedVideo", picture)
        resume = sender.split("private fun returnCastPlayback(", 1)[1].split("fun showGoogleCastStatus(", 1)[0]
        self.assertLess(resume.index("if (it.feed === preparedExternalFeed) return@forEach"), resume.index("seekFromControls(localTarget)"))

        position = sender.split("private fun externalHandoffPosition(", 1)[1].split(
            "private fun ownsExternalArchiveReceiver(", 1)[0]
        self.assertIn("it.loadId == handoff.loadId && it.epoch == castTimingEpoch", position)
        self.assertIn("now - it.receivedAtMs in 0L..CAST_EXTERNAL_LIVE_CLOCK_AGE_MS", position)
        self.assertIn("!player.isCurrentMediaItemLive || !player.isCurrentMediaItemSeekable", position)
        self.assertIn("directorLiveJoinPosition", position)

    def test_live_cast_handback_waits_for_receiver_clock_and_media_events(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        direct = sender.split("private fun stageExternalArchiveHandback(", 1)[1].split(
            "private suspend fun stageExternalNativeArchive(", 1)[0]
        self.assertIn("stateChanges = pairedClockRevision.map { current() }", direct)
        self.assertLess(direct.index("if (!aligned || !current())"), direct.index("feed.seekFromControls(target)"))
        native = sender.split("private suspend fun stageExternalNativeArchive(", 1)[1].split(
            "private suspend fun stageExternalBakedArchive(", 1)[0]
        self.assertIn("PreparedTimelineAwaiter.awaitClock(audio, CAST_EXTERNAL_HANDOFF_TIMEOUT_MS", native)
        self.assertNotIn("while (current() && audio.playbackState != Player.STATE_READY", native)
        self.assertLess(native.index("if (!audioReady || !current()"), native.index("val target = exactTarget()"))

    def test_clear_wireless_google_transfer_primes_paused_and_waits_for_aligned_rendering(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        load = sender.split("private fun loadGoogleCastMedia(", 1)[1].split(
            "private suspend fun awaitAlignedGoogleArchive(", 1)[0]
        self.assertIn("client.load(media, presentationTransfer == null && playing, startPosition)", load)
        self.assertIn('put("pitwallOutputHandoff", true)', load)
        transfer = sender.split("private fun startGooglePresentationTransfer(", 1)[1].split(
            "private fun watchLocalLoad(", 1)[0]
        alignment = sender.split("private suspend fun awaitAlignedGoogleArchive(", 1)[1].split(
            "private fun startGooglePresentationTransfer(", 1)[0]
        self.assertLess(alignment.index("setGoogleHandoffMute(client, true)"), alignment.index("client.play()"))
        self.assertIn("abs(drift) <= CAST_EXTERNAL_HANDOFF_DRIFT_MS", alignment)
        self.assertLess(transfer.index("awaitAlignedGoogleArchive("), transfer.index("handOffCastPlayback("))
        self.assertLess(transfer.index("localMuted.await()"), transfer.index("setGoogleHandoffMute(client, requestedMute)"))
        self.assertLess(transfer.index("setGoogleHandoffMute(client, requestedMute)"), transfer.index("handOffCastPlayback("))
        self.assertLess(transfer.index("handOffCastPlayback("), transfer.index("applyGoogleOwnedPlaybackSettings(client)"))
        self.assertIn("requiresFrameReceipt = usesLayoutCastReceiver", transfer)
        self.assertIn("client.requestStatus().setResultCallback", alignment)
        self.assertIn("reported > positionBeforePlay", alignment)
        callback = alignment.split("val handoffStatus =", 1)[1]
        self.assertLess(callback.index("client.registerCallback(handoffStatus)"), callback.index("while (current())"))
        self.assertIn("googleHandoffRevision.first { it != observed }", alignment)
        self.assertIn("awaitReceiverUpdate(observed, CAST_EXTERNAL_STATUS_POLL_MS)", callback)
        self.assertIn("awaitReceiverUpdate(observed, 40L)", callback)
        self.assertLess(callback.index("while (current() && matches())"), callback.index("client.unregisterCallback(handoffStatus)"))
        self.assertIn("finally {\n            client.unregisterCallback(handoffStatus)", callback)
        self.assertNotIn("delay(", callback)
        self.assertIn("if (!ready || !current() || !currentGoogleMediaMatches(client)", transfer)
        self.assertIn("else \"STANDARD_MEDIA_STATUS\"", transfer)

    def test_google_late_load_stops_only_the_abandoned_media(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        cleanup = sender.split("private fun stopAbandonedGoogleLoad(", 1)[1].split(
            "private fun applyGoogleOwnedPlaybackSettings(", 1)[0]
        self.assertLess(cleanup.index("currentGoogleMediaMatches(client)"), cleanup.index("client.stop()"))
        self.assertIn('url, loadId, media.contentId, media.customData?.optString("playbackId")', cleanup)
        for start, end in (("loadGoogleBakedCast", "loadGoogleCastMedia"),
                           ("loadGoogleCastMedia", "awaitAlignedGoogleArchive")):
            with self.subTest(load=start):
                load = sender.split(f"fun {start}(", 1)[1].split(f"fun {end}(", 1)[0]
                callback = load.split(".setResultCallback { result ->", 1)[1]
                self.assertLess(callback.index("googleLoadId != loadId"), callback.index("stopAbandonedGoogleLoad("))
                self.assertIn("if (result.status.isSuccess) stopAbandonedGoogleLoad(client, url, loadId)", callback)
                self.assertLess(callback.index("return@setResultCallback"), callback.index("googleLoading = false"))

    def test_baked_handoff_waits_for_the_selected_receiver_clock(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        probe = sender.split("private class BakedGoogleClockProbe(", 1)[1].split(
            "private var googleRenderingPositionMs", 1)[0]
        self.assertLess(probe.index("field = value"), probe.index("revision.value++"))
        self.assertLess(probe.index('event.optString("ticket") != ticket'), probe.index("sample = Sample(position"))
        handoff = sender.split("private suspend fun stageExternalBakedArchive(", 1)[1]
        clock = handoff.split("val clockRevision = ", 1)[1].split("if (!current() || player.playbackState", 1)[0]
        self.assertIn("baked.clockProbe?.clockRevision ?: pairedClockRevision", clock)
        self.assertLess(clock.index("val observed = clockRevision.value"), clock.index("requestFresh("))
        self.assertIn("clockRevision.first { it != observed }", clock)
        self.assertIn("withTimeoutOrNull(CAST_EXTERNAL_STATUS_POLL_MS)", clock)
        self.assertNotIn("delay(", clock)

    def test_paired_archive_keeps_incumbent_until_google_output_and_paired_mute(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        transfer = sender.split("private fun tryStagePairedToGoogle(", 1)[1].split(
            "fun onGoogleCastSessionAvailable(", 1)[0]
        self.assertIn("hasVerifiedClearCastScene(tiles)", transfer)
        self.assertIn("address, peer = peer, programmeLabel = incumbent.programmeLabel", transfer)
        self.assertLess(transfer.index("awaitAlignedGoogleArchive("), transfer.index('put("action", "outputHandoffMute")'))
        self.assertLess(transfer.index("transfer.muted.await()"), transfer.index("stopCasting(resumeLocal = false"))
        self.assertLess(transfer.index("setGoogleHandoffMute(client, requestedMute)"), transfer.index("stopCasting(resumeLocal = false"))
        self.assertLess(transfer.index("castPlaybackHandedOff = true"), transfer.index("applyGoogleOwnedPlaybackSettings(client)"))
        self.assertIn('put("action", "outputHandoffRestore")', transfer)
        self.assertIn("registerGoogleReceiverMessages(session)", transfer)
        self.assertIn("framePosition = if (requiresFrameReceipt) ({ transfer.framePositionMs }) else null", transfer)
        listener = sender.split("private fun registerGoogleReceiverMessages(", 1)[1].split(
            "private fun activateGoogleCastSession(", 1)[0]
        self.assertIn('event.optString("playbackId") == transfer.googleLoadId', listener)
        start = sender.split("fun onGoogleCastSessionStarted(", 1)[1].split(
            "private fun ownsPairedGoogleIncumbent(", 1)[0]
        for attempt in ("tryStageBakedGoogleReceiver(session, client, baked)",
                        "tryStagePairedToGoogle(session, client)"):
            with self.subTest(attempt=attempt):
                staged = start.index(attempt)
                refusal = start.index("Playback stayed on GrandVisor TV.", staged)
                self.assertLess(start.index("return", refusal), start.index("stopFullSceneCast()"))

    def test_clear_archive_keeps_incumbent_until_paired_picture_clock_and_volume(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        transfer = sender.split("private fun tryStagePairedDestination(", 1)[1].split(
            "private suspend fun confirmPairedIdentity(", 1)[0]
        self.assertIn("confirmPairedIdentity(secured, null, televisionCode)", transfer)
        self.assertIn("tls = secured.session", transfer)
        self.assertIn('put("pitwallDirect", true).put("pitwallLicense", request.encode())', transfer)
        self.assertIn("listOf(route.channel), route.channel", transfer)
        self.assertIn('if (media.live) put("pitwallHandoffLiveEdge", true)', transfer)
        self.assertIn("it.loadId == incumbentLoad && it.epoch == castTimingEpoch", transfer)
        self.assertIn("sample.liveWindowUtcMs, sample.durationMs", transfer)
        self.assertIn('put("volume", 0)', transfer)
        self.assertLess(transfer.index("candidate.requestAlignment("), transfer.index("mutePairedDestinationIncumbent(transfer)"))
        self.assertLess(transfer.index("mutePairedDestinationIncumbent(transfer)"), transfer.index("candidate.volumeApplied.await()"))
        self.assertLess(transfer.index("candidate.volumeApplied.await()"), transfer.index("stopCasting(resumeLocal = false"))
        self.assertLess(transfer.index("candidate.timingReady("), transfer.index("mutePairedDestinationIncumbent(transfer)"))
        self.assertIn("stagedTiming?.adoptActiveClock()", transfer)
        self.assertIn("if (transfer.muteRequested) restorePairedDestinationIncumbent(transfer)", transfer)
        mute = sender.split("private suspend fun mutePairedDestinationIncumbent(", 1)[1].split(
            "private fun restorePairedDestinationIncumbent(", 1)[0]
        self.assertIn("setGoogleHandoffMute(origin.client, true)", mute)
        self.assertIn('put("action", "outputHandoffMute").put("playbackId", transfer.incumbentLoadId)', mute)
        self.assertIn("transfer.muted.await()", mute)
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        aligned = receiver.split("private fun reportOutputHandoffAlignment(", 1)[1].split(
            "private fun applyOutputHandoffVolume(", 1)[0]
        self.assertIn("correlation.latestSubmittedFrame()", aligned)
        self.assertIn("it.generation > alignment.beforeSeekGeneration", aligned)
        self.assertIn("it.surfaceGeneration == standardLifecycle.generation", aligned)
        self.assertIn("it.clockEpoch == timingState.clockEpoch", aligned)
        volume = receiver.split("private fun applyOutputHandoffVolume(", 1)[1].split("private fun showReceiverControls", 1)[0]
        self.assertLess(volume.index("applyReceiverVolume(current)"), volume.index("current.createMessage"))
        self.assertIn("setLooper(current.playbackLooper)", volume)

    def test_post834_protected_payload_written_directly_to_final_fragment(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        live = contents(base + "ProtectedHevcLiveComposition.kt")
        picture = contents(base + "ProtectedHevcPictureComposer.kt")
        rewriter = contents(base + "ProtectedHevcSliceHeaderRewriter.kt")
        writer = contents(base + "ProtectedHevcCmafFragmentWriter.kt")
        self.assertIn("ProtectedHevcPictureComposer.plan(", live)
        self.assertIn("plannedPayload = composed.payload", live)
        self.assertIn("plannedPictures.forEach { it.close() }", live)
        self.assertIn("ProtectedHevcSampleComposer.planBorrowed(", picture)
        self.assertIn("rewriteInspectedProtectedParts(", rewriter)
        self.assertIn("parts.verifyCopiedTail(output, offset)", rewriter)
        self.assertIn("sample.copyInto(result, cursor)", writer)
        self.assertIn("else sample.writeTo(output)", writer)
        self.assertIn("NativeFragmentLease.build(totalFragmentBytes.toInt(), nativeContext)", writer)
        self.assertIn("writeBytes(output, null)", writer)
        self.assertIn("validate(readable)", writer)
        self.assertIn("plannedPayload", writer)
        self.assertIn("encryption.subsampleRanges == sample.subsampleRanges", writer)
        self.assertNotIn("sample.copyOfRange(mapped.nalOffset, sourceNalEnd)", rewriter)

    def test_gb_rolling_clear_dispatch_uses_existing_validated_native_engine(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        rolling = contents(base + "ClearCmafArchiveComposition.kt")
        capture = contents(base + "F1HlsFeedCapture.kt")
        archive = contents(base + "F1ArchiveFeedCapture.kt")
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("nativeClear.composeProduction(validated", rolling)
        self.assertIn("nativeClear.publish(produced.nativeEpoch)", rolling)
        self.assertIn("independentlyDecodable && previous == 0", rolling)
        self.assertIn("previous > 0", rolling)
        self.assertIn("windowCount in 1..NativeClearArchiveJob.MAX_WINDOW", rolling)
        self.assertIn("nativeClear.invalidateForSeek()", rolling)
        self.assertIn("nativeClear.close()", rolling)
        self.assertIn("CLEAR_WINDOW_UNANCHORED_OR_OUTSIDE_NATIVE_BOUND", rolling)
        bridge = contents(base + "NativeClearArchiveBridge.kt")
        worker = contents("native/architecture-g/src/atlas_job.rs")
        atlas = contents("native/architecture-g/src/clear_atlas.rs")
        self.assertIn("NativeClearArchiveJob.encodeParts", bridge)
        self.assertIn("val parts = encodeParts(", contents(base + "NativeClearArchiveJob.kt"))
        self.assertIn("NativeClearArchiveJob.executeWindow", bridge)
        self.assertIn('b"GBC2"', worker)
        self.assertIn("previous_end = Some(end)", worker)
        self.assertIn("previous_end.is_none() && index == 0", atlas)
        self.assertIn("clearComposition.compose(", capture)
        self.assertIn("nativeRequested = nativeRequested", capture)
        self.assertIn("nativeRequested = nativeRequested", archive)
        self.assertIn("nativeContext = context, nativeRequested = { settings.nativeRustStitching", app)

    def test_gc_compact_atlas_and_cast_native_ownership(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        cast = "app/src/main/java/app/grandvisor/cast/"
        java = contents(base + "NativeStitchingEngine.java")
        jni = contents("native/architecture-g/src/jni_bridge.rs")
        engine = contents("native/architecture-g/src/engine.rs")
        job = contents(base + "NativeClearArchiveJob.kt")
        from verify_native_hot_path_symbols import application_required
        checked = application_required(ROOT/"app/src/main/java/app/grandvisor")
        for name in ("nativeOpenAtlas", "nativeSubmitAtlasParts", "nativeSubmitAtlasOwnedParts", "nativeAdoptAtlasFragment", "nativeReadAtlasArray", "nativeFragmentAllocateBounded"):
            self.assertIn(name, java)
            self.assertIn(name, jni)
            self.assertIn("Java_app_grandvisor_tiled_NativeStitchingEngine_" + name, checked)
        self.assertIn("reserved_atlas", engine)
        self.assertIn("Self::new_reserved(budget, budget.reserved_atlas()?, true)", engine)
        self.assertIn("if compact_atlas {None} else", engine)
        self.assertIn("fn compact_owned_input_materializes_only_submitted_bytes_and_reuses_capacity()", engine)
        # Check the new selection invariant, not the obsolete first-free search.
        selector = engine.split("fn free_slot_for(", 1)[1].split("fn owned_running(", 1)[0]
        self.assertIn("filter(|(_,slot)|slot.stage==Stage::Free)", selector)
        self.assertIn("let fits=a>=input && b>=output", selector)
        self.assertIn("(!fits, if fits {a.saturating_add(b)}", selector)
        self.assertIn("s.free_slot_for(required_input,required_output)", engine)
        self.assertIn("fn warm_slot_selection_fits_actual_demand_without_retaining_two()", engine)
        self.assertIn("slot.stage==Stage::Free && Some(i)!=warm", engine)
        enqueue=engine.split("fn enqueue_with(",1)[1].split("pub fn acquire(",1)[0]
        self.assertIn("let required_input=if owned {len} else {self.budget.input}", enqueue)
        self.assertIn("let required_output=if owned {0} else {self.budget.output}", enqueue)
        self.assertLess(enqueue.index("slot.stage=Stage::Filling"),enqueue.index("drop(s)"))
        for allocation in ("buffer(required_input)", "buffer(required_output)"):
            self.assertLess(enqueue.index("drop(s)"), enqueue.index(allocation))
            self.assertLess(enqueue.index(allocation), enqueue.index("fill(&mut buffers.input[..len])"))
        publication=enqueue.split("fill(&mut buffers.input[..len])",1)[1].split("slot.stage=Stage::Queued",1)[0]
        for check in ("self.shared.0.lock()", "generation!=s.generation", "retire_on_recycle", "Instant::now()>=deadline"):
            self.assertIn(check, publication)
        self.assertLess(publication.index("buffers.input.fill(0)"),publication.index("slot.stage=Stage::Free"))
        self.assertIn("Command::ClearAtlasOwned", engine)
        self.assertIn("std::mem::take(output)", engine)
        self.assertIn("submitClearAtlasOwnedParts", job)
        lease = contents(base + "NativeFragmentLease.kt")
        self.assertIn("engine.adoptFragment(token, offset, size, incremental,", lease)
        self.assertIn("h != null && !h.lowRam && !h.lowMemory && incremental > 0", lease)
        self.assertIn("NativeStitchingDeviceBudget.fragmentHeadroom(h, engine.budget)", lease)
        self.assertIn("engine.readToFragment", lease)
        self.assertIn("write_window_fragment_to", contents("native/architecture-g/src/atlas_job.rs"))
        self.assertIn("FragmentOutput::Owned", contents("native/architecture-g/src/atlas_job.rs"))
        self.assertIn("fragment_storage::output_buffer", contents("native/architecture-g/src/clear_atlas.rs"))
        self.assertIn("runInterruptible(Dispatchers.IO)", contents(base + "F1HlsFeedCapture.kt"))
        self.assertIn("transferMediaOwnership = true", contents(base + "HevcArchiveVodSession.kt"))
        config = contents("docs/perfetto/pitwall-memory.cfg")
        script = contents("docs/perfetto/capture-memory.sh")
        self.assertIn(config, script)
        self.assertIn("android.heapprofd", config)
        self.assertIn("MODE_DUMP", config)
        self.assertIn("--background-wait", script)
        self.assertIn("fn compact_spare_slot_is_lazy_and_preserves_foreground_admission()", engine)
        self.assertIn("get_byte_array_region", jni)
        self.assertIn("set_byte_array_region", jni)
        self.assertIn("parts.add(inits[i])", job)
        self.assertIn("submitClearAtlasParts", job)
        live = contents(base + "ProtectedHevcLiveComposition.kt")
        self.assertIn("updateCastNativeHeaderPreference", live)
        self.assertIn("session.lastNativePublication", live)
        self.assertIn("shareNative = true", contents(cast + "NativeComposedCastSession.kt"))
        self.assertIn("video.nativeResources", contents(cast + "CastDashPublication.kt"))
        self.assertIn("lease.storageIdentity", contents(cast + "RelayResourceStore.kt"))
        self.assertIn("32 * 1024", contents(base + "NativeFragmentLease.kt"))
        session = contents(base + "HevcArchiveVodSession.kt")
        self.assertIn("nativeJobTimeoutMs", session)
        self.assertIn("memoryWarmLimit", session)

    def test_gc_dashed_capture_slab_and_measured_bandwidth_are_wired(self):
        base = "app/src/main/java/app/grandvisor/"
        tiled = base + "tiled/"
        rust = "native/architecture-g/src/"
        dash = contents(tiled + "F1DashFeedCapture.kt")
        reader = contents(tiled + "CmafHttpReader.kt")
        app = contents(base + "AppState.kt")
        player = contents(base + "FeedPlayer.kt")
        archive = contents(tiled + "F1ArchiveFeedCapture.kt")
        hls = contents(tiled + "F1HlsFeedCapture.kt")
        planner = contents(tiled + "HevcArchiveRenditionPlan.kt")
        self.assertIn("reader.read(dataSpec, maximumBytes, verifyEnd = true)", dash)
        self.assertNotIn("ByteArrayOutputStream(", dash)
        self.assertIn("val size = source.open(spec)", reader)
        self.assertIn("source.read(probe, 0, 1)", reader)
        self.assertIn("val exact = allocate(expectedSize.toInt())", reader)
        allocation=reader.split("fun allocate(",1)[1].split("fun declare(",1)[0]
        self.assertLess(allocation.index("charge?.add(size)"),allocation.index("ByteArray(size).also { check(owned.add(it)) }"))
        free=reader.split("fun free(",1)[1].split("fun release(",1)[0]
        self.assertIn("if(bytes===progressiveBorrow||bytes===protectedBorrow)",free)
        self.assertIn("MediaMemoryAccounting.process.record(bytes,kind,bytes.size.toLong())",free)
        self.assertIn("else{\n                bytes.fill(0)\n                charge?.remove(bytes.size)",free)
        self.assertIn("catch(failure:Throwable)",reader)
        self.assertIn("cleanup{free(bytes)}",reader)
        self.assertIn("runCatching { source.close() }",reader)
        self.assertIn("compositionBandwidthMeter.addEventListener(", app)
        self.assertIn("compositionBandwidthMeter.removeEventListener(compositionBandwidthListener)", app)
        self.assertIn("compositionBandwidthEvidence.current(DefaultNetworkEpoch.snapshot())", app)
        self.assertIn("compositionBandwidthEvidence.sample(DefaultNetworkEpoch.snapshot(),", app)
        bandwidth_section=app.split("private val compositionBandwidthMeter",1)[1].split("private fun readThermalStatus",1)[0]
        self.assertNotIn("activeNetwork",bandwidth_section)
        network=contents(base+"NetworkBandwidthEvidence.kt")
        self.assertIn("active != network",network)
        self.assertIn("bytes < 64L * 1024",network)
        self.assertIn("elapsedMs > nowMs - changedAtMs",network)
        self.assertIn("val selectedQualities = castTiles.map(::qualityFor)", app)
        self.assertIn("autoBandwidthBps = compositionBandwidthBudget(selectedQualities)", app)
        cast_setup = app.split("private fun applyFullSceneCast(", 1)[1].split("private fun prepareBakedCast(", 1)[0]
        self.assertIn("preferredHeights = captureHeights", cast_setup)
        self.assertIn("if (height == 0 && label in onboards) 540 else height", cast_setup)
        self.assertIn("else requestedHeights", cast_setup)
        self.assertIn("QualityDisclosurePolicy.canReuseCastComposition(requestedHeights,", app)
        self.assertIn('throw kotlinx.coroutines.CancellationException("Cast source quality changed during preparation")', app)
        self.assertIn("DefaultBandwidthMeter.getSingletonInstance(context)", player)
        self.assertIn("autoBandwidthBps = autoBandwidthBps", archive)
        self.assertIn("aggregateBitrates", dash)
        self.assertIn("aggregateBitrates", hls)
        self.assertIn("sizes.all { (bandwidthCosts[it] ?: 0L) > 0L }", planner)
        atlas = contents(rust + "clear_atlas.rs")
        dispatch = contents(rust + "atlas_job.rs")
        self.assertIn("rewrite_tile_into_slab", atlas)
        self.assertIn("clear_cmaf::PreparedSlabFragment::new(&samples,header_slab,self.output_nal_prefix)",atlas)
        self.assertLess(atlas.index("let required = prepared.size()"),atlas.index("prepared.write(self.track,sequence"))
        self.assertIn("if required > output.len() { return Err(Error::Capacity); }",atlas)
        self.assertIn("PreparedSlabFragment::new(samples,slab,length_size)?.write",contents(rust+"clear_cmaf.rs"))
        self.assertIn("header_slab.clear()", atlas)
        self.assertIn("boundary: FragmentBoundary", atlas)
        self.assertIn("let FragmentBoundary { previous_end, standalone } = boundary;", atlas)
        self.assertIn("FragmentBoundary { previous_end: None, standalone: true }", atlas)
        self.assertIn("FragmentBoundary { previous_end, standalone: count == 1 }", dispatch)
        signature = atlas.split("fn write_window_fragment(", 1)[1].split(") -> Result", 1)[0]
        self.assertLessEqual(len([arg for arg in signature.splitlines() if arg.strip().endswith(",")]), 7)
        self.assertEqual(atlas.count("#[allow(clippy::too_many_arguments)]"), 1)
        self.assertIn("#[allow(clippy::too_many_arguments)]\n    fn rewrite_picture", atlas)
        self.assertIn("&mut self.header_slab", dispatch)
        self.assertIn("self.header_slab = Vec::new()", dispatch)
        engine = contents(rust + "engine.rs")
        bridge = contents(rust + "jni_bridge.rs")
        lib = contents(rust + "lib.rs")
        self.assertIn('NativeTrace::begin(c"PitwallNativeAtlas")', engine)
        self.assertIn("pub(crate) use crate::jni_bridge::NativeTrace;", engine)
        self.assertNotIn("unsafe extern", engine)
        self.assertNotIn("unsafe {", engine)
        self.assertNotIn("allow(unsafe_code)", engine)
        self.assertIn("#![deny(unsafe_code)]", lib)
        unsafe_modules = re.findall(
            r'#\[cfg\(target_os = "android"\)\]\n#\[allow\(unsafe_code\)\]\nmod (\w+);', lib)
        self.assertEqual(unsafe_modules, ["jni_bridge", "player_probe", "hud_jni", "hud_gl_jni"])
        self.assertEqual(lib.count("#[allow(unsafe_code)]"), len(unsafe_modules))
        self.assertIn("#[allow(unsafe_code)]\nmod jni_bridge;", lib)
        self.assertIn('fn ATrace_beginSection(name: *const std::ffi::c_char);', bridge)
        self.assertIn("std::marker::PhantomData<std::rc::Rc<()>>", bridge)
        self.assertIn("if self.active { unsafe { ATrace_endSection() }; }", bridge)
        self.assertIn('NativeTrace::begin(c"PitwallNativePictures")', atlas)

    def test_gc_reuse_and_auto_preparation_are_wired(self):
        base = "app/src/main/java/app/grandvisor/"
        tiled = base + "tiled/"
        app = contents(base + "AppState.kt")
        quality = contents(base + "PerFeedQualityPolicy.kt")
        archive = contents(tiled + "F1ArchiveFeedCapture.kt")
        dash = contents(tiled + "F1DashFeedCapture.kt")
        hls = contents(tiled + "F1HlsFeedCapture.kt")
        atlas = contents("native/architecture-g/src/clear_atlas.rs")
        self.assertIn("qualities.any { it != VideoQuality.AUTO }", quality)
        start = app.index("val autoBaseline = ComposedAutoQualityPolicy.finiteReplayBaseline(reservedSlots ?: selected.size)")
        finish = app.index('autoCompositionHeight("FINITE_CLEAR", selected, autoBaseline, lowMemory)', start)
        preflight = app[start:finish]
        self.assertLess(preflight.index("withContext(kotlinx.coroutines.Dispatchers.IO)"), preflight.index("compositionLowMemory()"))
        self.assertLess(preflight.index("compositionLowMemory()"), preflight.index("validateSelection()"))
        self.assertIn('autoCompositionHeight("ROLLING_LOCAL", selectedTiles, maxHeight)', app)
        self.assertIn('autoCompositionHeight("LIVE_LOCAL",', app)
        self.assertIn("autoPreferredHeight = autoPreferredHeight", archive)
        self.assertIn("preferred ?: maximumVideoHeight", dash)
        self.assertIn("autoPreferredHeight?.coerceIn(1, maximumHeight)", hls)
        self.assertIn("source.slices_into(incoming, slices)", atlas)
        self.assertIn("slices.clear();", atlas)
        self.assertIn("picture_parts.chunks_exact(self.placements.len())", atlas)
        self.assertIn("pictures.checked_mul(self.placements.len())", atlas)
        self.assertNotIn("picture_parts.push(nals)", atlas)
        bridge = contents(tiled + "NativeClearArchiveBridge.kt")
        job = contents(tiled + "NativeClearArchiveJob.kt")
        for metric in ("submitUs=", "waitUs=", "readUs=", "validateUs="):
            self.assertIn(metric, bridge)
        self.assertIn("readyAt - started", job)

    def test_gb_native_profile_and_protected_chunk_admission_remain_wired(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        bridge = contents(base + "NativeClearArchiveBridge.kt")
        job = contents(base + "NativeClearArchiveJob.kt")
        native = contents("native/architecture-g/src/clear_atlas.rs")
        worker = contents("native/architecture-g/src/atlas_job.rs")
        parser = contents("native/architecture-g/src/cmaf_input.rs")
        protected = contents(base + "NativeProtectedPlan.kt")
        self.assertIn("loopAcrossTiles = pps.loopFilterAcrossTiles == true", bridge)
        self.assertIn("if (geometry.loopAcrossTiles) 0x33", job)
        self.assertIn('b"GBC3"', worker)
        self.assertIn("filter != can_gate_filter", worker)
        self.assertIn("loop_across_tiles && !own_seams", native)
        self.assertIn("coding_key()? != key", native)
        self.assertIn("slice.prediction != first_slice.1.prediction", native)
        self.assertIn("sample.borrow(mdat.payload)", parser)
        self.assertIn("if offset<mdat_start||offset>mdat_end{return Err(Error::Extent);}", parser)
        self.assertIn("if end>mdat_end{return Err(Error::Extent);}", parser)
        self.assertIn("run.finish()?", parser)
        self.assertIn("if cursor!=mdat_end{return Err(Error::Extent);}", parser)
        self.assertIn("batchChunks(sources, outputSets, inputs, maxBatchSlices)", protected)
        self.assertIn("candidate(3, { encodeBatch(sources, outputSets, chunk) }", protected)
        self.assertIn("require(prepared.size == inputs.size)", protected)
        rejected = protected.split("if (!transferred) {", 1)[1].split("\n            }", 1)[0]
        self.assertIn("prepared.forEach { it.prefix.fill(0) }", rejected)
        self.assertIn("staged?.forEach { it.prefix.fill(0) }", rejected)

    def test_gb_atlas_admission_uses_headroom_and_bounded_capacity_retry(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        rust = "native/architecture-g/src/"
        java = contents(base + "NativeStitchingEngine.java")
        bridge = contents(base + "NativeClearArchiveBridge.kt")
        session = contents(base + "HevcArchiveVodSession.kt")
        job = contents(base + "NativeClearArchiveJob.kt")
        engine = contents(rust + "engine.rs")
        jni = contents(rust + "jni_bridge.rs")
        self.assertIn("long ceiling=surplus/8", java)
        self.assertIn("Math.min(MAX_ATLAS_BUDGET,ceiling-javaTransient)", java)
        self.assertIn("javaTransient>jvmHeadroom", java)
        self.assertIn("b.reservedBytes+atlasWorkspaceBytes(input,output)<=b.ceilingBytes", java)
        self.assertIn("if (h.lowMemory) null", bridge)
        self.assertIn("GB_CLEAR_MEMORY_ADMISSION", bridge)
        self.assertIn("catch (capacity: NativeClearArchiveJob.OutputCapacityException)", bridge)
        self.assertIn("require(required > priorCapacity)", bridge)
        self.assertIn("if (capacityRetried) throw capacity", bridge)
        self.assertIn("if (deadlineRetried || !retainNativeArchiveMedia)", bridge)
        self.assertIn("NativeStitchingEngine.DEADLINE", job)
        self.assertIn("MAX_ARCHIVE_WORKER_WAIT_MS = 5_000L", bridge)
        self.assertIn("hardDeadlineMs=$hardTimeout", bridge)
        self.assertIn("GB_CLEAR_FAILURE reason=$reason", bridge)
        self.assertIn("val remaining = hardTimeout -", bridge)
        self.assertIn("actualStitcher=", session)
        self.assertIn("stitcherReason=", session)
        self.assertIn("NativeStitchingEngine.OUTPUT_CAPACITY", job)
        self.assertIn("crate::bmff::Error::Capacity { OUTPUT_CAPACITY }", engine)
        self.assertIn("length, crate::bmff::MAX_ATLAS_BYTES", jni)

    def test_gb_semantic_parameter_equivalence_and_protected_output_setup(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        rust = "native/architecture-g/src/"
        atlas = contents(rust + "clear_atlas.rs")
        keys = contents(rust + "hevc_output.rs")
        params = contents(rust + "hevc_parameters.rs")
        cmaf = contents(rust + "cmaf_input.rs")
        poc = contents(rust + "hevc_poc.rs")
        plan = contents(rust + "protected_plan.rs")
        jni = contents(rust + "jni_bridge.rs")
        adapter = contents(base + "NativeProtectedPlan.kt")
        production = contents(base + "ProtectedHevcLiveComposition.kt")
        self.assertIn("parameter_identity(sets, &candidate, false)? != self.parameter_identity", atlas)
        self.assertIn("short: metadata.short.clone()", keys)
        self.assertIn("ordering: prefix.ordering", keys)
        self.assertIn("sps.finish_rbsp()?", params)
        self.assertIn('optional(b"mfhd")?', cmaf)
        self.assertIn("take_end_of_sequence", atlas)
        self.assertIn("take_end_of_sequence", poc)
        self.assertIn('b"GBO1"', plan)
        self.assertIn("4 => crate::protected_plan::output_parameters(&input)", jni)
        self.assertIn("response = generate(packet, 4)", adapter)
        self.assertIn("require(nal.contentEquals(expected[index]))", adapter)
        self.assertIn("NativeProtectedPlan.matchingOutputParameters(listOf(sourceVps, sourceSps, sourcePps), outputRequest, null)",production)
        self.assertIn("Protected production rejected incomplete Rust composition; no JVM publication",production)
        self.assertIn("Native protected slice rejected; reference rewrite prohibited",contents(base+"HevcSliceHeaderRewriter.kt"))
        self.assertIn("Native protected encryption-map rejected; reference map prohibited",contents(base+"ProtectedHevcSampleComposer.kt"))
        self.assertIn("Native protected fragment header rejected; reference header prohibited",contents(base+"ProtectedHevcCmafFragmentWriter.kt"))
        self.assertIn("requireNativeOutput = session.requireNativeOutput",production)
        self.assertIn("NativeStitchingEngine.protectedInit(source, replacement, fields)",contents(base+"ProtectedHevcCmafInitSegmentWriter.kt"))
        self.assertIn("requireNotNull(sample.plannedPayload).writeNativeTo(output)",contents(base+"ProtectedHevcCmafFragmentWriter.kt"))
        self.assertIn("Protected native fragment storage not admitted",contents(base+"ProtectedHevcCmafFragmentWriter.kt"))
        self.assertIn("nativeProtectedInit(",jni)
        self.assertIn("nativeProtectedSample(",jni)
        self.assertIn("NativeProtectedPlan.matchingOutputParameters(", production)
        self.assertIn("session.nativeParameterEpoch == nativeEpoch", production)
        self.assertIn("listOf(nativeParameters.vps, nativeParameters.sps, nativeParameters.pps)", production)

    def test_gb_frame_rate_reduction_is_api29_compatible_and_checked(self):
        base = "app/src/main/java/app/grandvisor/tiled/"
        rolling = contents(base + "ClearCmafArchiveComposition.kt")
        protected = contents(base + "ProtectedHevcLiveComposition.kt")
        helper = contents(base + "HevcFrameRate.kt")
        self.assertIn("reducePositiveHevcFrameRate(timescale, sampleDuration)", rolling)
        self.assertIn("reducePositiveHevcFrameRate(n,d)", protected)
        self.assertIn("val vps=valid(vpsN,vpsD)", protected)
        self.assertIn("val vui=valid(vuiN,vuiD)", protected)
        self.assertIn("require(vps==null || vui==null || vps==vui)", protected)
        self.assertNotIn(".longValueExact()", rolling)
        self.assertNotIn(".intValueExact()", protected)
        self.assertIn("Math.toIntExact(numerator / a)", helper)
        self.assertIn("Math.toIntExact(denominator / a)", helper)
        self.assertIn("require(numerator > 0L && denominator > 0L)", helper)
        archive = contents(base + "HevcArchiveVodSession.kt")
        self.assertIn("reducePositiveHevcFrameRate(trackScale, step)", archive)
        self.assertNotIn(".longValueExact()", archive)
        self.assertIn("scaleHevcMicrosToTicks(us, scale)", archive)
        self.assertIn("java.math.BigInteger.valueOf(Long.MIN_VALUE)", helper)
        self.assertIn("java.math.BigInteger.valueOf(Long.MAX_VALUE)", helper)
        composer = contents(base + "HevcClearCmafGridComposer.kt")
        init = contents(base + "HevcClearCmafInitSegmentWriter.kt")
        self.assertIn("nalLengthSize = first.config.nalLengthSize", composer)
        self.assertIn("writeHevcConfiguration(output, sps, request.nalLengthSize)", init)

    def test_post834_pitwall_control_and_media_use_paired_tls(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        tls = contents(base + "cast/local/PitwallTls.kt")
        relay = contents(base + "cast/ComposedCmafRelay.kt")
        archive = contents(base + "cast/SceneCastRelay.kt")
        self.assertIn("PitwallTls.connect(", sender)
        self.assertIn("decision.await()", sender)
        self.assertIn("PitwallTls.controlServer(", receiver)
        self.assertIn("PitwallTls.accept(identity, socket)", receiver)
        self.assertIn("sslSocketFactory(tls.socketFactory, tls.trustManager)", receiver)
        self.assertIn('origin.scheme == "https"', receiver)
        self.assertIn("needClientAuth = true", tls)
        self.assertIn("MessageDigest.isEqual(pinned.encoded, cert.encoded)", tls)
        self.assertIn("tls?.mediaServer(", relay)
        self.assertIn("tls?.mediaServer(", archive)
        self.assertIn("castResources.releaseMedia(keepBaked)", sender)
        self.assertIn("castResources.retainedCompositionGroups()", sender)

    def test_post834_native_audio_and_declared_text_use_actual_receiver_tracks(self):
        base = "app/src/main/java/app/grandvisor/"
        native = contents(base + "cast/NativeComposedCastSession.kt")
        audio = contents(base + "cast/CmafCastAudio.kt")
        text = contents(base + "cast/CmafCastText.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        scheduling = native.split("internal suspend fun <V> prepareNativeCastPackage(", 1)[1].split("internal class NativeComposedCastSession(", 1)[0]
        overlap = scheduling.split("return coroutineScope", 1)[1]
        self.assertLess(overlap.index("val programmeAudio = async { capturePrimary() }"),
                        overlap.index("val video = async { prepareVideo() }"))
        self.assertLess(overlap.index("programmeAudio.await()"), overlap.index("captureSidecars()"))
        self.assertLess(overlap.index("captureSidecars()"), overlap.index("video.await()"))
        self.assertLess(native.index("val video = prepareNativeCastPackage("), native.index("publication.publish(relay)"))
        self.assertIn("alternate.compatibleWith(primary)", native)
        self.assertIn("track.appendTo(publication", native)
        self.assertIn("textTracks.values.forEach { it.appendTo(publication) }", native)
        self.assertIn("acceptPssh(", audio)
        self.assertIn("it.type == C.TRACK_TYPE_TEXT", text)
        self.assertIn("!f.sampleEncryptionBoxPresent", text)
        self.assertIn("group.isTrackSelected(index)", receiver)
        self.assertIn("NativeAudioControl.acknowledgment(playbackId(), requested, selected)", receiver)

    def test_a11_cast_onboard_recovery_preserves_programme_and_explicit_quality(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        session = contents(base + "cast/NativeComposedCastSession.kt")
        selector = state.split("private fun passiveQualityOnboards(", 1)[1].split("private fun startNativeCastPump(", 1)[0]
        for guard in ("!tile.channel.hasBroadcastGraphics", "!tile.audible", "!tile.pinned", "!isMainTile(tile)",
                      "!settings.hasQualityOverride(label)"):
            self.assertIn(guard, selector)
        self.assertIn("incumbent.improvesInstalledCrop(next, streams, qualityOnboards, localNativeQualityResizeSupported)", state)
        self.assertGreaterEqual(state.count("passiveQualityOnboards(selected, promoteOnboards) != eligiblePassiveOnboards"), 2)
        self.assertIn("CameraReadPolicy.measuredUpgradesOnly(measuredSizes,next.measuredSizes,targets)", session)
        self.assertIn("CameraReadPolicy.hasMeasuredUpgrade(current,target", session)
        preparation = state.split("private fun preparePublishedWindows(", 1)[1]
        self.assertIn("effectiveFeedQuality(label, incoming.racingNumber != null && !incoming.isDefault)", preparation)
        quality = state.split("private fun effectiveFeedQuality(", 1)[1].split("private fun a13Promote(", 1)[0]
        self.assertIn("CameraReadPolicy.quality(settings.videoQualityForFeed(label), onboard, settings.hasQualityOverride(label))",
                      " ".join(quality.split()))
        self.assertIn("a13Limit <= 0 || !onboard", quality)
        self.assertIn("it.audible && it.feed.sourceStream.profileLabel == label", quality)

    def test_a11_paired_quality_resize_requires_negotiated_adaptation_and_programme_continuity(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        envelope = contents(base + "cast/local/ReceiverCodecEnvelope.kt")
        self.assertIn('localNativeQualityRecoverySupported && body.optInt("pitwallQualityResize") == 1', state)
        self.assertIn('.put("pitwallQualityResize", 1)', receiver)
        self.assertIn('require(!qualityResize || custom?.optBoolean("pitwallQualityRecovery") == true)', receiver)
        self.assertIn('continuation?.resized == candidateMetadata.optBoolean("pitwallQualityResize")', receiver)
        self.assertIn('metadata.optBoolean("pitwallQualityRecovery")): ReplayContinuation?', receiver)
        self.assertIn("codedWidth !in 1..width || codedHeight !in 1..height", envelope)
        self.assertIn("REUSE_RESULT_YES_WITH_FLUSH -> !continuous", envelope)
        self.assertIn("queueReplayCut(candidate, nextBody, continuation", receiver)
        self.assertIn('if (qualityRecovery) throw java.io.IOException("No uninterrupted receiver quality cut")', receiver)
        confirmation = receiver.split("private fun reportRendering()", 1)[1].split("renderingReported = true", 1)[0]
        self.assertIn("decoderCount == 1 && videoDecoderSerial == baseline.decoderSerial", receiver)
        self.assertIn("incumbent.resizeBaseline?.let(::matchesQualityResizeBaseline) == false", receiver)
        self.assertIn("!matchesQualityResizeBaseline(baseline)", confirmation)
        self.assertIn('ProgrammeSinkTrace.verdict(baseline.pcm, after) != "ADVANCING"', confirmation)
        self.assertIn('recoverReceiverContinuation("QUALITY_RESIZE_CONTINUITY")', confirmation)

    def test_a11_rolling_hls_recovery_uses_known_rungs_and_gates_the_retained_crop(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("var triedOfferRevision = -1L", state)
        recovery = state.split("suspend fun recoverRollingOffer(", 1)[1].split("var waitingSince: Long?", 1)[0]
        self.assertIn("revision <= triedOfferRevision || cropProducer != null", recovery)
        self.assertIn("val eligible = passiveQualityOnboards(selectedTiles)", recovery)
        self.assertIn("protectedActualRenditions == sizes && passiveQualityOnboards(selectedTiles) == eligible", recovery)
        self.assertIn("host.feed.nextRollingSequence(installedRepresentationId) == sequence", recovery)
        self.assertLess(recovery.index("CameraReadPolicy.hasMeasuredUpgrade("), recovery.index("draft.read(feeds,"))
        self.assertIn("return tryMeasuredRollingSuffix(", recovery)
        shared = state.split("private suspend fun tryMeasuredRollingSuffix(", 1)[1].split("private var protectedDirectorSubmission", 1)[0]
        self.assertLess(shared.index("CameraReadPolicy.measuredUpgradesOnly(cut.sizes,after,cut.targets)"),
                        shared.index("tryRollingCropChange("))
        self.assertIn("if (!committed) kotlinx.coroutines.withContext", shared)
        self.assertNotIn("replaceRollingAtlas(", shared)
        self.assertNotIn("replaceRollingAtlas(", recovery)

    def test_a11_finite_dash_recovery_uses_the_existing_timestamp_and_owned_crop(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        recovery = state.split("suspend fun recoverRollingOffer(", 1)[1].split("var waitingSince: Long?", 1)[0]
        successor = contents(base + "tiled/RollingQualitySuccessor.kt")
        capture = contents(base + "tiled/F1DashFeedCapture.kt")
        self.assertIn("fixedDash && liveProgrammeClock == null && !isLive", recovery)
        self.assertIn("capture.finiteDashSuccessorReady -> ManifestProtocol.DASH", recovery)
        self.assertIn("!cameraProgrammeBusy(audioMaster.feed,host.feed)", recovery)
        self.assertIn("val exactStartUs = end.takeIf { protocol == ManifestProtocol.DASH }", recovery)
        self.assertIn("capture.captureDashSuccessor(group, feeds, positionMs, exactStartUs, liveClock)", successor)
        self.assertIn("it.absoluteStartUs == exactStartUs", capture)
        self.assertIn("candidate.index?.isExplicit == true", capture)
        self.assertIn("installed == initializationKey(group, item, candidate)", capture)

    def test_a11_positioned_live_dash_checks_the_incumbent_clock_and_published_window(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        recovery = state.split("suspend fun recoverRollingOffer(", 1)[1].split("var waitingSince: Long?", 1)[0]
        archive = contents(base + "tiled/F1ArchiveFeedCapture.kt")
        capture = contents(base + "tiled/F1DashFeedCapture.kt")
        self.assertIn("composedLiveProgrammeClock == liveProgrammeClock", recovery)
        self.assertIn("capture.admitsPublishedDashSuccessor(liveProgrammeClock)", recovery)
        self.assertIn("publishedLiveSuccessorOriginMs == clock.dashPublicationOriginMs", archive)
        self.assertIn("exactStartUs?.let(clock::dashSourceTimeUs)", archive)
        self.assertIn("return if (requirePublished) emptyList() else candidates", capture)
        self.assertIn("successor.publicationOriginMs != null && !publishedAlignment", capture)

    def test_a11_live_edge_upgrade_uses_installed_fragment_and_both_buffers(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        pump = state.split("private fun startRealF1DashCapture(", 1)[1].split(
            "private fun showProtectedCompositionPresentation(", 1)[0]
        attempt = pump.split("suspend fun recoverLiveEdgeQuality(", 1)[1].split("            try{", 1)[0]
        capture = contents(base + "tiled/F1DashFeedCapture.kt")
        self.assertIn("liveQualityBudgetMs(sound.totalBufferedDuration, video.totalBufferedDuration)", attempt)
        self.assertIn("capture.publishedLiveSuccessorOriginMs == origin", attempt)
        self.assertIn("host.feed.nextRollingSequence(installedRepresentationId) == sequence", attempt)
        self.assertIn("timing != capture.liveEdgeSuccessorTiming", attempt)
        self.assertIn("tryMeasuredRollingSuffix(host.feed", attempt)
        self.assertNotIn("replaceRollingAtlas(", attempt)
        self.assertLess(pump.index("if (recoverLiveEdgeQuality()) continue"),
                        pump.index("capture.captureNext(group, feeds, published = probes,"))
        self.assertIn("if (alternate != null) {", pump)
        self.assertIn("check(!geometryChanged && next.startUs <= expected && next.endUs > expected)", pump)
        self.assertIn("segment.absoluteStartUs == startUs", capture)
        self.assertIn("feed.index.getDurationUs(segment.number, feed.periodDurationUs) == durationUs", capture)

    def test_post835_timing_capture_and_tls_regressions(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        worker = contents(base + "scene/BakedCastCaptureWorker.kt")
        timing = contents(base + "TimingWorkCoordinator.kt")
        audio = contents(base + "cast/CmafCastAudio.kt")
        self.assertIn("timingWork.load(", state)
        self.assertIn("val owner = begin(contentId)", timing)
        self.assertIn("timingWork.owns(timingOwner)", state)
        self.assertIn("timingWork.loadSpeeds(", state)
        self.assertIn("if (completeSpeed(request, loaded)) publish(loaded)", timing)
        self.assertIn("playbackWork.cancelControlSeek()", state)
        self.assertIn("current === owner", timing)
        self.assertIn('steps.run("capture") { oldCapture?.close() }', worker)
        self.assertNotIn("PixelCopy.request", worker)
        self.assertIn("pending?.let { gl.removeCallbacks(it.timeout) }", contents(base + "scene/BakedCastGpuCapture.kt"))
        self.assertIn("init = budget.own(bytes)", audio)
        self.assertIn("report = inspected; initKey = key", audio)
        controller = contents(base + "MainActivity.kt")
        self.assertIn("window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE", controller)
        self.assertNotIn("clearFlags(", controller)
        owner = contents(base + "cast/local/BakedCastPresentationOwner.kt")
        self.assertIn("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", owner)
        self.assertNotIn("VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR", owner)
        self.assertNotIn("VIRTUAL_DISPLAY_FLAG_SECURE", owner)
        self.assertIn("app.protectedRollingSceneActive))", contents(base + "Viewer.kt"))
        self.assertIn("if (protectedOutput) setSecure(true)", contents(base + "scene/ProtectedDecoderSceneView.kt"))
        self.assertIn('jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")', contents("app/build.gradle.kts"))

    def test_programme_captions_and_buffer_ownership_reach_actual_playback(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        capture = contents(base + "tiled/F1HlsFeedCapture.kt")
        player = contents(base + "FeedPlayer.kt")
        native = contents(base + "cast/NativeComposedCastSession.kt")
        relay = contents(base + "cast/RelayResourceStore.kt")
        viewer = contents(base + "Viewer.kt")
        self.assertIn("preparedSession.installPreparedTracks(stableAudioUris, captionSources)", capture)
        self.assertIn("preparedSession.discoverOptionalTracks(", capture)
        self.assertIn("archiveCaptionChildren[archiveProgrammeLabel]", player)
        self.assertIn("MergingMediaSource(true, false, ArchiveSchedulerFactory(scheduler),", player)
        self.assertIn("video, *(audioSources + captionChildren).toTypedArray()", player)
        self.assertIn("CaptionPolicy.castProgramme(group.getTrackFormat(index).id) == programme", receiver)
        self.assertIn("archiveProgrammeLabel = label", player)
        self.assertIn("captionOutputReady", viewer)
        self.assertIn("CaptionAppearanceControls(", viewer)
        self.assertIn("CaptionAppearanceControls(", receiver)
        self.assertIn("settings.captionAppearance).apply", sender)
        self.assertIn("capture.hlsProgrammes", native)
        self.assertIn("RollingWebVtt.cues(", contents(base + "cast/HlsCastText.kt"))
        self.assertIn("acquired.forEach { owner ->", relay)
        self.assertIn("try { owner.release() }", relay)
        self.assertIn("failure.addSuppressed(cleanup)", relay)
        self.assertIn("owner.previousCleanup?.await()", contents(base + "PlaybackWorkCoordinator.kt"))
        self.assertNotIn("playbackWork.capture?.reset()", sender)

    def test_baked_cast_encodes_the_live_clear_viewer_layers_on_the_media_clock(self):
        base = "app/src/main/java/app/grandvisor/"
        viewer = contents(base + "Viewer.kt")
        scene = contents(base + "scene/SingleDecoderSceneView.kt")
        worker = contents(base + "scene/BakedCastCaptureWorker.kt")
        gpu = contents(base + "scene/BakedCastGpuCapture.kt")
        self.assertIn(".recordBakedCastOverlay(captureOverlay, showOnSender = !controllerOnly)", viewer)
        self.assertIn("if (!captionsInViewerOverlay) ViewerComposedCaptions(app)", viewer)
        self.assertIn("val graph = host.archiveVideoGraph", viewer)
        self.assertIn("host.archiveVideoGraph === graph && app.bakedCastSession === bakedSession", viewer)
        self.assertIn("::drawBakedCastVideo, ::detachBakedCastVideo", scene)
        self.assertIn("direct.draw(placement)", worker)
        self.assertIn("mediaClock.timestampNs(position)", worker)
        self.assertNotIn("PixelCopy.request", worker)
        self.assertIn("suppressLocalPreview()", scene)
        self.assertIn("CAST_PRODUCER_OUTPUT", scene)
        self.assertIn("check(!closed && !captureFailed && !awaitingDraw && pending == null)", gpu)
        overlay = contents(base + "scene/BakedCastOverlay.kt")
        self.assertIn("scope.drawContent()", overlay)
        self.assertIn("display.nativeCanvas.drawRenderNode(content)", overlay)
        self.assertIn("surface.lockHardwareCanvas()", overlay)
        self.assertIn("canvas.drawRenderNode(content)", overlay)
        self.assertIn("surface.unlockCanvasAndPost(canvas)", overlay)
        self.assertIn("overlay.submit(targetSurface, width, height)", gpu)
        self.assertIn("overlayProducer.attach()", gpu)
        self.assertIn("finally { overlayProducer.detach() }", gpu)
        self.assertIn("overlayProducer.retire {", gpu)
        self.assertNotIn("BakedCastGpuCapture", contents(base + "scene/ProtectedDecoderSceneView.kt"))
        self.assertIn("BakedCastCaptureAndroidTest", contents("scripts/run_rendernode_instrumentation.sh"))

    def test_baked_cast_layout_probe_follows_latched_and_advertised_video(self):
        base = "app/src/main/java/app/grandvisor/"
        scene = contents(base + "scene/SingleDecoderSceneView.kt")
        worker = contents(base + "scene/BakedCastCaptureWorker.kt")
        capture = contents(base + "scene/BakedCastGpuCapture.kt")
        relay = contents(base + "cast/BakedCastLiveSession.kt")
        self.assertIn("EGLExt.eglPresentationTimeANDROID(display, output, stamp)", scene)
        self.assertIn("target.stampScene(stamp, sampledScene, sourcePts)", scene)
        self.assertIn("submitted.getAndSet(null)?.takeIf { it.timestampNs == timestampNs }", capture)
        self.assertIn("videoTarget?.takeScene(video.latch())", capture)
        self.assertIn("session.encodingScene(timestamp / 1000L, direct.draw(placement))", worker)
        self.assertIn("direct.discard()", worker)
        self.assertLess(relay.index("hls.append(ready.orderedSamples(), ready.durationUs)"),
                        relay.index("ready.video.any { sample -> sample.ptsUs == it }"))
        self.assertIn("onLayoutTarget?.invoke(layoutWindow)", relay)
        self.assertNotIn("onLayoutTarget", relay.split("fun videoSample(", 1)[1])
        sender = contents(base + "AppState.kt")
        self.assertIn('put("targetUtcMs",window.targetUtcMs).put("endUtcMs",window.endUtcMs)', sender)
        baked = sender.split("next.onLayoutTarget = { window ->", 1)[1].split("host.player.volume", 1)[0]
        self.assertNotIn("observeReceiverRevision", baked)
        receipt = sender.split('"layoutMoving" ->', 1)[1].split('"bakedClockReply" ->', 1)[0]
        self.assertIn("if (bakedCastSession == null)", receipt)
        self.assertIn('recordBakedCompositeInterval(baked, event, it, "GOOGLE", "COMPOSITE_DRAW", null)', receipt)

    def test_a11_baked_attribution_is_bound_to_the_clear_atlas_and_published_samples(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        fence = contents(base + "scene/SceneAtlasFrameFence.kt")
        relay = contents(base + "cast/BakedCastLiveSession.kt")
        receiver = contents(base + "cast/CastMotionReceipt.kt")
        self.assertIn("archive.adaptiveVideoEligible && !archive.observesProgressiveEgl", relay)
        self.assertIn("singleDecoderScenePlayer?.installedArchiveAtlas === bakedAtlas", sender)
        self.assertIn("sources[tile.id] == tile.feed.sourceStream.profileLabel", sender)
        self.assertIn("staged == null && timedCrop == null && latchNs > reducedThroughNs && latchNs == eligibleLatch", fence)
        self.assertLess(relay.index("hls.append(ready.orderedSamples(), ready.durationUs)"),
                        relay.index("sourceFrames[sample.ptsUs]"))
        self.assertIn("frames.provenWindows(firstUtc,nextUtc)", receiver)
        self.assertIn("load == it.load", receiver)
        self.assertIn("now-it.atMs in 0L..1_500L", receiver)

    def test_a11_baked_source_replacement_rebinds_after_clear_splice_commit(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        relay = contents(base + "cast/BakedCastLiveSession.kt")
        receiver = contents(base + "cast/CastMotionReceipt.kt")
        splice = sender.split("check(host.feed.publishArchiveVideoSplice(previousVideoGraph,session))",1)[1].split(
            "session.startupStage(\"COMPATIBLE_VIDEO_SPLICE_SUBMITTED\")",1)[0]
        self.assertLess(splice.index("selectionTransitions.publishInstalled(clearSceneBinding)"),
                        splice.index("retainedBakedOutput?.publishAttributionAtlas(host.feed)"))
        self.assertIn("host.archiveVideoGraph === root", relay)
        self.assertIn("host.sceneCodecCorrelation.atlasFence.installedDescriptor() === it", relay)
        reset = relay.split("if (attributionAtlas === next || stopped) return",1)[1].split(
            "@Synchronized internal fun encodingScene",1)[0]
        self.assertIn("sourceFrames.clear()", reset)
        self.assertIn("targetUs = null", reset)
        self.assertIn("!attributionProbeCarried", relay)
        self.assertIn("it.sourceRevision == sourceRevision", receiver)

    def test_a11_paired_baked_receipt_uses_an_existing_surface_and_sender_camera_proof(self):
        base = "app/src/main/java/app/grandvisor/"
        renderer = contents(base + "FrameThinning.kt")
        extractor = contents(base + "cast/local/BakedHlsExtractorFactory.kt")
        peer = contents(base + "cast/local/PitwallReceiverActivity.kt")
        sender = contents(base + "AppState.kt")
        receipt = contents(base + "cast/CastMotionReceipt.kt")
        self.assertLess(renderer.index("super.renderOutputBufferV21("), renderer.index("bakedSurfaceProbe?.submitted("))
        self.assertIn("mediaPtsFromTransportUs(timeUs-offset)", extractor)
        probe = peer.split("private fun observeBakedSurface", 1)[1].split("private fun alignOutputHandoff", 1)[0]
        for fence in ("it.secureSession != null", "decoderCount == 1", "!secureOutput",
                      "standardLifecycle.generation == surface", "timingState.clockEpoch == epoch",
                      "current.currentMediaItem?.mediaId == load", "!currentSurface()"):
            self.assertIn(fence, probe)
        self.assertIn('put("action","bakedSurfaceMoving")', probe)
        self.assertIn('recordBakedCompositeInterval(baked, body, it, "PAIRED", "SURFACE_SUBMISSION",', sender)
        self.assertIn("surfaceSubmission = true", sender)
        self.assertIn("Evidence.RECEIVER_SURFACE_SUBMISSION", sender)
        self.assertIn("firstUtc = zero + first", receipt)

    def test_a11_baked_recovery_keeps_the_sender_and_receiver_owners(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        quality = sender.split("private fun upgradeVisibleCamera", 1)[1].split("internal fun updateCameraRecovery", 1)[0]
        self.assertIn("bakedQualityProjection(owner, atlas, baked)", quality)
        self.assertIn("!confirmedBakedReceiver(baked)", quality)
        self.assertIn("passiveQualityOnboards(tiles) - baked.programmeLabel - archive.clockLabel", quality)
        self.assertIn("existing?.removed?.isNotEmpty() == true", quality)
        archive = contents(base + "tiled/HevcArchiveVodSession.kt")
        proof = archive.split("internal fun preservesBakedUpgradeInputs", 1)[1].split("private fun sourceGroupsMatch", 1)[0]
        self.assertIn("!adaptiveTimelineMatches(next,programme)", proof)
        self.assertIn("before.format != after.format", proof)
        self.assertIn("return sourceGroupsMatch(next,retained)", proof)
        startup = sender.split("private fun startArchiveSingleDecoderComposition", 1)[1]
        preflight = startup.split("beforeRelease = { session ->", 1)[1].split("},\n                )", 1)[0]
        self.assertIn("previousScene?.preservesBakedUpgradeInputs", preflight)
        handoff = contents(base + "tiled/ArchiveCompositionStartup.kt")
        self.assertLess(handoff.index("beforeRelease(prepared)"), handoff.index("releaseSources()"))
        self.assertLess(startup.index('if (bakedUpgrade != null) throw IOException("Baked camera upgrade has no continuous video cut")'),
                        startup.index('clearHandoff.beginDecoderRelease()'))
        owner = sender.split("private fun confirmedBakedReceiver", 1)[1].split("private fun sendPairedBakedSurfaceProbe", 1)[0]
        self.assertIn("!castPlaybackHandedOff", owner)
        probe = sender.split("private fun sendPairedBakedSurfaceProbe", 1)[1].split("private fun loadLocalBakedCast", 1)[0]
        self.assertIn("confirmedBakedReceiver(session)", probe)
        coverage = sender.split("private fun sampleCameraMotion", 1)[1].split("private var priorCameraDemand", 1)[0]
        self.assertEqual(2, coverage.count("takeIf(::confirmedBakedReceiver)"))
        self.assertIn("singleDecoderScenePlayer?.installedArchiveAtlas === bakedAtlas", coverage)

    def test_a11_baked_director_refresh_uses_published_frames_and_the_active_receiver_clock(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        relay = contents(base + "cast/BakedCastLiveSession.kt")
        self.assertLess(relay.index("hls.append(ready.orderedSamples(), ready.durationUs)"),
                        relay.index("publishedMotion.record("))
        self.assertIn("publishedMotion.clear()", relay)
        self.assertIn("publishedMotion.near(absoluteOriginMs + positionMs,atlas.sourceRevision)", relay)
        coverage = sender.split("private fun sampleGoogleBakedDirector", 1)[1].split("private var priorCameraDemand", 1)[0]
        self.assertIn("clock.position(advancing = true,speed = playbackSpeed)", coverage)
        self.assertIn("pairedBakedPosition(localLoadId,advancing = true,speed = playbackSpeed)", coverage)
        self.assertIn("sampleCameraMotion(epoch, keys.isNotEmpty() || a13NeedsMotion())", coverage)
        self.assertIn("watchMotion && playing && !castRemoteBuffering", coverage)
        self.assertIn("sendPairedBakedSurfaceProbe(baked,window,baked.absoluteOriginMs + position)", coverage)
        self.assertIn("sendGoogleBakedProbe(sender,window,baked.absoluteOriginMs + position)", coverage)
        self.assertIn('recordBakedCompositeInterval(baked, event, it, "GOOGLE", "COMPOSITE_DRAW", null)', sender)
        self.assertIn('isBakedRefresh(event.optLong("layoutRevision"))', sender)

    def test_consolidated_memory_ownership_and_regression_paths(self):
        base = "app/src/main/java/app/grandvisor/"
        self.assertIn("MediaMemoryAccounting", contents(base + "ProcessMemoryDiagnostic.kt"))
        self.assertIn("Media3MemoryOwners", contents(base + "ProcessMemoryDiagnostic.kt"))
        self.assertIn("Media3MemoryOwners.register", contents(base + "FeedPlayer.kt"))
        self.assertIn("HeapFragmentLease", contents(base + "tiled/ProtectedHevcLiveComposition.kt"))
        self.assertIn("shareNative = true", contents(base + "cast/NativeComposedCastSession.kt"))
        self.assertIn("beginForeground", contents(base + "tiled/F1HlsFeedCapture.kt"))
        self.assertIn("beginForeground", contents(base + "tiled/F1DashFeedCapture.kt"))
        self.assertIn("trim_idle_payload", contents("native/architecture-g/src/engine.rs"))
        self.assertIn("allocate_headroom", contents("native/architecture-g/src/fragment_storage.rs"))
        self.assertIn("GC_HOST_ALLOCATOR", contents("native/architecture-g/src/bin/gb_clear_grid.rs"))
        self.assertIn("gc-memory-host.txt", contents(".github/workflows/android-debug-apk.yml"))


    def test_build892_quality_replacement_and_pressure_retirement_wiring(self):
        base = "app/src/main/java/app/grandvisor/"
        app = contents(base + "AppState.kt")
        viewer = contents(base + "Viewer.kt")
        publisher = contents(base + "cast/CastTimingPublisher.kt")
        arena = contents("native/architecture-g/src/fragment_storage.rs")
        receiver = contents("web/cast/cast-scene-controller.mjs")
        self.assertIn("BakedQualityTransitionPolicy.canRestart(", app)
        self.assertIn("releaseCastRelay(preserveQualityRestart = true)", app)
        self.assertIn("host.archiveSceneSession === archive", app)
        self.assertIn("app.bakedQualityTransitionActive", viewer)
        self.assertIn("googleCastLoadedUrl == relay.googleCastMediaUrl && currentGoogleMediaMatches(remote)", app)
        self.assertIn("client.mediaInfo?.contentId, client.mediaInfo?.customData?.optString", app)
        self.assertIn("CastRecoveryPolicy.matchesGoogleLoad(", app)
        self.assertIn('event.optString("playbackId") != googleLoadId', app)
        self.assertIn("data.playbackId===playbackId", receiver)
        self.assertIn("val text = withContext(Dispatchers.Default) { tableFingerprint.text(rows,stoppedDrivers) }", publisher)
        self.assertIn("publicationMutex.withLock",publisher)
        self.assertNotIn("JSONObject(currentGeometry.toString())", publisher)
        self.assertIn("self.discard_through = self.serial", arena)
        self.assertIn("if id <= self.discard_through", arena)
        self.assertIn("a.trim_pressure()", arena)

    def test_direct_receiver_quality_uses_load_owned_default_selector(self):
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        quality = receiver.split("private fun applyDirectQuality(", 1)[1].split("private fun startPlayer(", 1)[0]
        self.assertIn("player !== current", quality)
        self.assertIn("val selector = receiverTrackSelector ?: return", quality)
        self.assertIn("val params = selector.buildUponParameters()", quality)
        self.assertIn(".setExceedVideoConstraintsIfNecessary(false)", quality)
        self.assertIn("selector.parameters = params", quality)
        self.assertNotIn("current.trackSelectionParameters.buildUpon()", quality)
        self.assertIn("receiverTrackSelector = selector", receiver)
        self.assertIn("receiverTrackSelector = null", receiver)

    def test_tv_decoder_discovery_does_not_block_playback_budget(self):
        app = contents("app/src/main/java/app/grandvisor/AppState.kt")
        budget = app.split("private fun videoDecoderBudget(", 1)[1].split("var auth by", 1)[0]
        self.assertLess(budget.index("tvDecoderBudgets[pool]?.let"), budget.index("pendingTvDecoderBudgets.add(pool)"))
        off_main = budget.split("withContext(kotlinx.coroutines.Dispatchers.IO)", 1)[1].split("}", 1)[0]
        self.assertIn("queryVideoDecoderBudget(pool)", off_main)
        self.assertLess(budget.index("if (catalogueClosed) return@launch"), budget.index("tvDecoderBudgets[pool] = budget"))
        self.assertIn("if (budget.slots > 1 && tiles.size > 1) applyVideoBudget()", budget)
        self.assertIn("return reportedVideoDecoderBudget(null, isTv = true)", budget)

    def test_cast_acknowledgement_waits_for_picture_and_ready_playback(self):
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        ready = receiver.split("if (state == Player.STATE_READY) {", 1)[1].split("} else", 1)[0]
        picture = receiver.split("private fun reportPicture()", 1)[1].split("private fun reportRendering()", 1)[0]
        self.assertIn("reportRendering()", ready)
        self.assertIn("reportRendering()", picture)
        report = receiver.split("private fun reportRendering()", 1)[1].split("private fun showReceiverControls()", 1)[0]
        for gate in ("if (player?.playbackState != Player.STATE_READY) return",
                     "NativeAudioControl.canConfirmPicture(picturePresented"):
            self.assertLess(report.index(gate), report.index("FcastProtocol.RENDERING"))

    def test_clear_cast_requires_the_current_installed_camera_binding(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        clear = sender.split("private fun hasVerifiedClearCastScene(", 1)[1].split(
            "private fun googleCastSourceUnavailable(", 1)[0]
        self.assertIn("bindingFor(atlas)", clear)
        self.assertIn("binding.presentation[tile.id]?.channel == tile.channel", clear)
        self.assertIn("binding.tiles.source(tile.id, label)", clear)
        baked = sender.split("private fun prepareBakedCast(", 1)[1].split(
            "val secureWindow = controllerSecurity.secure()", 1)[0]
        self.assertIn("if (!hasVerifiedClearCastScene(castTiles))", baked)

    def test_cast_retained_camera_layout_is_confirmed_by_the_current_renderer(self):
        base = "app/src/main/java/app/grandvisor/"
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        report = receiver.split("private fun reportRetainedLayout(", 1)[1].split("private fun reportRendering(", 1)[0]
        self.assertEqual(receiver.count("onSceneSubmitted = { reportReceiverScene(current, viewGeneration, it) }"), 2)
        self.assertLess(report.index("model !== submitted"), report.index("owner.send(FcastProtocol.UI_CONTROL"))
        self.assertLess(report.index("receipt.playbackId != playbackId()"), report.index("owner.send(FcastProtocol.UI_CONTROL"))
        sender = contents(base + "AppState.kt")
        received = sender.split('action == "retainedLayoutSubmitted"', 1)[1].split('action == "nativeAudioResult"', 1)[0]
        self.assertLess(received.index("receipt != pending.submission"), received.index("pendingRetainedLayout = null"))
        self.assertLess(received.index("retainedLayoutWait(pending, now)"), received.index("pendingRetainedLayout = null"))
        queue = sender.split("private fun startNativeCastSceneUpdates(", 1)[1].split("private fun castVideoScene(", 1)[0]
        self.assertIn("session.ownsInstalledOffer(it.feed.sourceStream)", queue)
        self.assertLess(queue.index("retireRetainedLayout(pending,"), queue.index("val installedOffers"))
        self.assertIn("!awaitingLayout && !keepForUndo && canReplaceCastSelection()", queue)

    def test_paired_smart_director_projects_only_acknowledged_authorized_windows(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        scene = sender.split("private fun selectNativeDirectorScene(", 1)[1].split("private fun nativeDirectorPitTick(", 1)[0]
        self.assertIn("base != undo.scene", scene)
        self.assertIn("installed.windows.singleOrNull { it.source == source }", scene)
        self.assertIn("playOfferEpoch.owns(permission)", scene)
        self.assertIn("tiles.all { session.ownsInstalledOffer(it.feed.sourceStream) }", scene)
        self.assertNotIn("prepareNativeComposedCast(", scene)
        receipt = sender.split('action == "retainedLayoutSubmitted"', 1)[1].split('action == "nativeAudioResult"', 1)[0]
        self.assertLess(receipt.index("receipt != pending.submission"), receipt.index("recordPairedDirectorMotion("))
        self.assertLess(receipt.index("directed.exposure.accept(now,receipt.revision)"), receipt.index("recordPairedDirectorMotion("))
        self.assertIn("nativeDirectorScene === directed && nativeDirectorSceneCurrent(directed, now)", receipt)
        motion = sender.split('action == "retainedLayoutMoving"', 1)[1].split('action == "retainedLayoutSubmitted"', 1)[0]
        self.assertLess(motion.index("pairedMotionReceipt.receive("), motion.index("recordPairedDirectorMotion("))
        proof = sender.split("private fun recordPairedDirectorMotion(", 1)[1].split("private fun prepareColdNativeDirector(", 1)[0]
        self.assertIn("directed.presented = true", proof)
        self.assertLess(proof.index("directed.exposure.motionReceiptNs(revision)"), proof.index("publication.receive("))
        coverage = sender.split("private fun nativeDirectorCoverageTick(", 1)[1].split(
            "internal fun hasConfirmedClearPresentation(", 1)[0]
        self.assertIn("pairedDirectorCut(ordered, visibleDrivers, available", coverage)
        self.assertIn("visible?.takeIf { it.completeShot }?.shot", coverage)
        self.assertIn("if (completeShot) presentation?.submitted(now)", sender)
        publisher = sender.split("private fun startNativeCastSceneUpdates(", 1)[1].split("private fun castVideoScene(", 1)[0]
        self.assertIn("val model = directed?.scene ?: base", publisher)
        self.assertIn("sendRetainedDirectorLayout(directed,connection,receipt,::send)", publisher)
        stage = sender.split("private fun sendRetainedDirectorLayout(", 1)[1].split("private fun recordPairedDirectorMotion(", 1)[0]
        self.assertLess(stage.index("beginPairedDirectorPublication("), stage.index("publication.dispatchTo("))
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        self.assertIn("installedScene = continuation.model", receiver)
        self.assertIn('put(if (archiveDraw) "archiveDrawSample" else "programmeSample",JSONObject()', receiver)
        self.assertIn('body.optJSONObject("programmeSample")', sender)
        self.assertIn("retireRetainedLayout(pending, retainedLayoutWait(pending, now), now)", publisher)
        retire = sender.split("private fun retireRetainedLayout(", 1)[1].split("private var retainedCastUndo", 1)[0]
        self.assertIn("if (pending.directorScene != null && nativeDirectorScene === pending.directorScene)", retire)
        self.assertIn("nativeDirectorScene = null", retire)

    def test_cold_paired_director_tracks_its_original_request_through_actual_replacement_motion(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        intent = sender.split("private fun prepareColdNativeDirector(", 1)[1].split("private fun adoptPreparedDirectorLayout(", 1)[0]
        self.assertLess(intent.index("directorEventCoverage.signalNs("), intent.index("beginPairedDirectorPublication("))
        self.assertLess(intent.index("beginPairedDirectorPublication("), intent.index("prepareNativeComposedCast("))
        self.assertRegex(intent, r"beginPairedDirectorPublication\(programme\.contentId,epoch,signal,required,owner,\s+naturalReceiverDirectorDrivers\(epoch,view,eventDrivers,signal\)\) \?: return false")
        load = sender.split("private fun loadNativeComposedCast(", 1)[1].split("private fun sendLocalCastScene(", 1)[0]
        self.assertLess(load.index("publication.dispatchTo(nextLoadId,"), load.index("if (!sent) throw"))
        self.assertLess(load.index("if (!sent) throw"), load.index("retainedLocalLoad = retained"))
        self.assertIn("edit.awaitIntentRetirement()", sender)
        self.assertIn("director.replacementLoadId = nextLoadId", load)
        self.assertIn("preparedDirector.replacementLoadId == renderedId", sender)
        self.assertIn("preparedDirector.ownsIntent()", sender)
        proof = sender.split("val nativeDrawPeer = pairedNativeDrawReceiver()?.takeIf", 1)[1].split("if (sampleWallBase != null)", 1)[0]
        self.assertLess(proof.index("pairedNativeDraws.sceneStart("), proof.index("recordPairedDirectorMotion(directed, null, at, acquisition)"))
        self.assertIn("directed.exposure.motion(at,null,firstDraw,receivedNs=receivedNs)", proof)
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        sample = receiver.split("private fun sampleCameraStart(", 1)[1].split("private fun reportContinuationAudio(", 1)[0]
        self.assertNotIn("totalBufferedDuration", sample)
        self.assertLess(sample.index("if (!publishPlayback(sampleOnly = true)) continue"),
                        sample.index("firstPts = frame.ptsUs"))
        status = receiver.split("private fun publishPlayback(", 1)[1].split("pendingAuthorization?.let", 1)[0]
        self.assertRegex(status, r"(?s)if \(!sampleOnly\) \{.*retireEarlyReplay\(\).*\n        }")

    def test_camera_delivery_is_independent_of_transport_and_metering(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        for gate in ("isActiveNetworkMetered", "restrictBackgroundStatus", "hasTransport(",
                     "PlanSProgressiveNetwork.observe("):
            self.assertNotIn(gate, state)
        self.assertNotIn("isActiveNetworkMetered", contents(base + "PlanVTransportComparison.kt"))
        self.assertIn("DefaultNetworkEpoch.snapshot() != network",state)
        self.assertIn("networkEpoch.known",state)

    def test_optional_camera_reads_never_publish_video(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        for start, end in [
            ("private fun maintainCameraHeaders(", "internal fun pickerOnboards("),
            ("private fun refreshPickerViewport(", "private fun settlePickerLane("),
            ("internal fun preparePredictedCamera(", "private fun preparePublishedWindows("),
            ("private fun preparePublishedWindows(", "private fun liveOfferReady("),
            ("private fun prepareParallelCameras(", "private fun takeDirectorCoverageWarm("),
        ]:
            with self.subTest(start=start):
                work = state.split(start, 1)[1].split(end, 1)[0]
                if "refreshPickerViewport" in start:
                    # Only an opted-in, settled picker may *prepare* a masked
                    # composition. It still has no authority to reveal a feed.
                    self.assertEqual(work.count("prepareSelectedOnboard("), 1)
                    self.assertIn("cameraRecovery.level == CameraLevel.MOVING", work)
                    self.assertIn("installed.isEmpty()", work)
                    self.assertIn("!settings.previewCameras", work)
                    self.assertIn("sheet.selected.isNotEmpty()", work)
                    self.assertIn("hiddenTileIds = standby?.drafts", state)
                    self.assertIn("!host.feed.adaptiveDecoderFits(session)", state)
                    self.assertIn("standby.clock.installed(checkNotNull(firstPts)", state)
                    self.assertNotIn("projectFiniteArchiveSelection(", work)
                else:
                    self.assertNotIn("prepareSelectedOnboard(", work)
                for publisher in ["startArchiveSingleDecoderComposition(",
                                  "prepareNativeComposedCast(", "prepareColdNativeDirector(", "addFeeds("]:
                    self.assertNotIn(publisher, work)
        rolling = state.split("private fun preparePublishedWindows(", 1)[1].split("private fun liveOfferReady(", 1)[0]
        self.assertIn("previous.incumbentOwners == owners", rolling)
        self.assertIn("proof.covers(prepared.probes, requested, now, feeds[owners.size + index])", rolling)
        self.assertIn("publishedFeedHandoff !== prepared", rolling)
        press = state.split("internal fun pickerPressIntent(", 1)[1].split("private fun pickerMetadataHeight(", 1)[0]
        self.assertLess(press.index("if (hintOnly) return"), press.index("prepareSelectedOnboard(sheet, channel)"))
        self.assertIn("pickerPressIntent(sheet, hint, pressed = true, hintOnly = true)", state)
        self.assertIn("pickerPressIntent(sheet, channel, pressed = true, hintOnly = true)", state)
        selected = state.split("private fun prepareSelectedOnboard(", 1)[1].split(
            "private fun cancelPickerArchivePreparation(", 1)[0]
        self.assertIn("picker !== sheet", selected)
        self.assertIn("installedLabels != visibleLabels", selected)
        self.assertIn("picker === sheet", selected)
        self.assertIn("owner.activeVideoDecoderCount != 1", selected)

    def test_a11_replay_forecast_uses_the_existing_authorized_manifest_handoff(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        forecast = state.split("internal fun preparePredictedCamera(", 1)[1].split("private fun replayManifestOwner()", 1)[0]
        self.assertLess(forecast.index("if (isLive || replayManifestOwner())"),
                        forecast.index("if (castPlaybackHandedOff) return"))
        self.assertIn("preparePublishedWindows(programme,channels,epoch,target,due = due)", forecast)
        path = state.split("private fun preparePublishedWindows(", 1)[1].split("private fun liveOfferReady(", 1)[0]
        self.assertIn("nativeComposedCast === pairedOwner && localConnection === pairedConnection", path)
        self.assertIn("previous.priority.code >= readPriority.code", path)
        self.assertIn("previous.priority != CameraDecision.ReadPriority.SPECULATIVE", path)
        self.assertIn("settings.predictCameras && settings.directorMode == DirectorMode.AUTO", path)
        self.assertIn("scope=MANIFEST_ONLY", path)
        self.assertIn("takePublishedFeeds(contentId, captureFeeds, receiver = true)", state)
        self.assertIn("takePublishedFeeds(contentId, feeds, receiver = false)", state)
        self.assertIn("feeds.mapNotNull { prepared.pool.takeReady(it, now) }", state)

    def test_a11_google_director_coverage_requires_the_adopted_receiver_owner(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        coverage = state.split("private fun sampleCameraMotion(", 1)[1].split("private var priorCameraDemand", 1)[0]
        self.assertIn("usesLayoutCastReceiver && bakedCastSession == null", coverage)
        self.assertIn("val owner = googleArchiveSceneSender(relay)", coverage)
        self.assertIn("googleMotionReceipt.recentSources(owner,googleLoadId,epoch,now)", coverage)
        self.assertIn("val index = labels.indexOf(tile.feed.sourceStream.profileLabel)", coverage)
        self.assertIn("val window = windowIds[index] ?: tile.id", coverage)
        self.assertIn("if (index >= 0 && sources[window] == index)", coverage)
        self.assertIn("DirectorEventCoverage.ReceiverOwner(owner, googleLoadId)", coverage)
        self.assertRegex(coverage, r"directorEventCoverage\.sampleOwned\(epoch,route,utc,keys,submitted,evidence,\s+receiver \?: currentDirectorReceiver\(\),injected = a12Replay\)")
        self.assertIn("r.firstByDriver[driver]?.minus(r.detected)", coverage)

    def test_a11_google_director_receipt_pulse_has_current_event_and_load_owners(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        loop = state.split("private fun startCastSceneUpdates(", 1)[1].split("\n    private fun", 1)[0]
        self.assertIn("sample.owner.connection === googleSender", loop)
        self.assertIn("sample.owner.playbackId == googleLoadId && sample.epoch == hudClockEpoch", loop)
        self.assertIn("elapsedRealtime() - sample.observedAtMs in 0L..1_500L", loop)
        self.assertIn("val observeNow = directorObserved && !observingDirector", loop)
        self.assertIn("pulse.restartRefresh(1_000L)", loop)
        self.assertIn("googleTimingLoadId != null || directorObserved", loop)

    def test_a11_receiver_ticks_only_request_already_encoded_google_director_lanes(self):
        base = "app/src/main/java/app/grandvisor/"
        state = contents(base + "AppState.kt")
        overlay = contents(base + "OvertakeOverlay.kt")
        sampled = state.split("internal fun observeDirectorCoverageTick(", 1)[1].split(
            "private fun applyDirectorCoverageTick(", 1)[0]
        self.assertIn("else if (observeOnly && director) app.observeDirectorCoverageTick(tick.epoch, tick.utc, shots, pits)", overlay)
        self.assertIn("if (a12Replay || epoch != hudClockEpoch) return", sampled)
        self.assertIn("recordEventCoverage(epoch, utc, detected, pits)", sampled)
        self.assertIn("preferGoogleDirectorLayout(epoch,detected,pits)", sampled)
        self.assertNotIn("prepareDirectorDemand", sampled)
        self.assertNotIn("applyDirectorCoverageTick(", sampled)
        route = state.split("private fun preferGoogleDirectorLayout(", 1)[1].split("private var bakedDirectorClock", 1)[0]
        self.assertIn("googleArchiveSceneSender(relay) ?: return null", route)
        self.assertIn("projection.owns(source,offer)", route)
        self.assertIn("cameraDecisions.begin(content,epoch,signal,2,required,CameraPlaybackOwner.GOOGLE_CAST)", route)
        self.assertNotIn("prepareFullSceneCast(", route)
        loop = state.split("private fun startCastSceneUpdates(", 1)[1].split("private fun canReplaceCastSelection(", 1)[0]
        self.assertLess(loop.index("directed.publication.dispatch(load,revision,System.nanoTime())"),
                        loop.index("sender.sendMessage("))

    def test_a11_paired_archive_lane_proof_stays_separate_from_programme_audio(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        receiver = contents(base + "cast/local/PitwallReceiverActivity.kt")
        self.assertIn("!nativeProgrammeAudio && !secureOutput", receiver)
        self.assertIn('put(if (archiveDraw) "archiveDrawSample" else "programmeSample"', receiver)
        self.assertIn('pairedArchiveDraws.observe(archivePeer,receipt,at,body.optJSONObject("archiveDrawSample"))', sender)
        self.assertIn('val nativeSample = body.optJSONObject("programmeSample")', sender)
        self.assertIn("if (programmePeer != null) pairedProgramme.observe(programmePeer,receipt,at,nativeSample)", sender)
        self.assertIn("pairedArchiveDraws.current(peer,localLoadId,castTimingEpoch,now,requireAudio = false)", sender)
        self.assertIn("pairedArchiveDraws.containsLane(tile.id,index)", sender)

    def test_a11_paired_native_lane_receipts_do_not_authorize_audio_admission(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        receipt = sender.split("val nativeDrawPeer = ", 1)[1].split("if (sampleWallBase", 1)[0]
        coverage = sender.split("private fun sampleCameraMotion(", 1)[1].split("private var priorCameraDemand", 1)[0]
        self.assertIn("val programmePeer = nativeDrawPeer?.takeIf", receipt)
        self.assertIn("(bufferedMs ?: 0L) >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS", receipt)
        self.assertIn("if (nativeDrawPeer == null || decoded == null) pairedNativeDraws.reset()", receipt)
        self.assertIn("pairedNativeDraws.observe(nativeDrawPeer,receipt,at,nativeSample)", receipt)
        self.assertIn("if (programmePeer != null) pairedProgramme.observe(programmePeer,receipt,at,nativeSample)", receipt)
        self.assertIn("pairedNativeDraws.current(localConnection,localLoadId,castTimingEpoch,now,requireAudio = false)", coverage)
        self.assertIn("pairedNativeDraws.containsLane(window,index)", coverage)
        self.assertNotIn("pairedNativeDraws", sender.split("private fun pairedAdvancing(", 1)[1].split("\n\n", 1)[0])
        owner = sender.split("private fun pairedNativeDrawReceiver()", 1)[1].split(
            "private fun clearProgrammeOutputAllowed", 1)[0]
        self.assertIn("nativeComposedCast?.installedLayout != null", owner)
        self.assertIn("castCoordinator.accepts(localLoadId)", owner)
        self.assertIn("peer.secureSession != null", owner)
        self.assertNotIn("localNativeLiveContinuationSupported", owner)
        self.assertIn("pairedNativeDrawReceiver()?.let", coverage)
        self.assertIn("canContinueNative = nativeDrawPeer != null && canDirectPairedAtlas()", receipt)
        self.assertIn("if (nativeDrawPeer != null && canContinueNative)", receipt)

    def test_a11_cast_passive_bitrate_retry_preserves_the_installed_programme_and_fixed_lanes(self):
        base = "app/src/main/java/app/grandvisor/"
        sender = contents(base + "AppState.kt")
        retry = sender.split("private suspend fun retryArchiveCastBitrate(", 1)[1].split(
            "private fun startCastSceneUpdates(", 1)[0]
        self.assertIn("val eligibleOnboards = passiveQualityOnboards(selected) - programme - graph.clockLabel", retry)
        self.assertIn("playOfferEpoch.owns(permission)", retry)
        self.assertIn("passiveQualityOnboards(tiles) - programme - graph.clockLabel == eligibleOnboards", retry)
        self.assertIn("relay.tryImproveBitrate(candidate, proof, ::current, eligibleOnboards)", retry)
        self.assertIn("priorQualityRelay.tryImproveBitrate(session, qualityProof, ::sameQualityLoad)", sender)
        relay = contents(base + "cast/SceneCastRelay.kt")
        retry_cut = relay.split("internal suspend fun tryImproveBitrate(", 1)[1].split("private var releaseFailed", 1)[0]
        self.assertLess(retry_cut.index("relayBitrateImproves(candidate, programmeLabel, upgradeLanes)"),
                        retry_cut.index("val expected = videoFence.nextVerifiedCut(session.segmentCount)"))
        self.assertLess(retry_cut.index("session.relayCutCompatible(candidate, target, boundary)"),
                        retry_cut.index("videoFence.reserve(expected,boundary,target,1L)"))
        self.assertIn("if (videoFence.snapshot() === expected) return false", retry_cut)
        quality_load = sender.split("if (priorQualityRelay != null) {", 1)[1].split(
            "val relayPosition = castFramePositionMs", 1)[0]
        self.assertIn("if (!sameQualityLoad()) throw", quality_load)
        self.assertIn("Playback continues at the current quality.", quality_load)
        self.assertTrue(quality_load.strip().endswith("return@launch\n                }"))
        self.assertIn("ProtectedArchiveBackendRequired && priorQualityRelay == null", sender)
        archive = contents(base + "tiled/HevcArchiveVodSession.kt")
        check = archive.split("internal fun relayBitrateImproves(", 1)[1].split("private fun sameSpliceMedia(", 1)[0]
        self.assertIn("label == programme || label == clockLabel || label !in eligibleOnboards", check)
        self.assertIn("sameRelayResource(before.initializationMap, before.playlist.baseUri", check)
        self.assertIn("val beforeMap = before.initializationSegment ?: return false", check)
        self.assertIn("!sameRelayResource(before, beforeBase, after, afterBase)", check)
        self.assertIn("!sameRelayResource(beforeMap, beforeBase, afterMap, afterBase)", check)
        self.assertIn("before.byteRangeOffset == after.byteRangeOffset && before.byteRangeLength == after.byteRangeLength", check)

    def test_protected_source_preflight_transfers_the_prepared_media3_source(self):
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        prepared = player.split("internal class PreparedProtectedPlayback(", 1)[1].split(
            "internal suspend fun startProtectedComposedPlayback(", 1)[0]
        self.assertIn("Media3TimelinePreflight(mediaSource, player.playbackLooper", prepared)
        self.assertIn("PreparedProtectedPlayback(source, lease?.source ?: mediaSource, lease)", prepared)
        self.assertIn("val mediaSource = prepared.mediaSource", prepared)
        self.assertLess(prepared.index("player.prepare()"), prepared.index("prepared.markInstalled()"))
        self.assertLess(prepared.index("preflight.playerAttached.await()"), prepared.index("preflight.retire().await()"))

    def test_relay_reuses_the_ready_player_only_with_a_compatible_authorized_replay_proof(self):
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        play = receiver.split("private fun play(body: JSONObject)", 1)[1].split("private fun ownReplayStartup(", 1)[0]
        gate = "replayContinuation(priorPlayer, candidateMetadata, nativeFormat, continuationManifest, retainedGrant ?: owned)"
        self.assertLess(play.index("requireNotNull(account).authorize(request, prepareSharedProgramme = reserved)"), play.index(gate))
        self.assertLess(play.index("activeGrant.coversContinuation(request)"), play.index("retainedGrant = requireNotNull(activeGrant)"))
        self.assertIn("require(it === widevine && it.coversContinuation(requireNotNull(request)) && continuation != null", play)
        fast = play.split("if (continuation != null)", 1)[1].split("stopPlayback()", 1)[0]
        self.assertIn("samePlayerPreviousAuthorization = widevine", fast)
        self.assertLess(fast.index("widevine = owned"), fast.index("installReplayContinuation"))
        self.assertIn("return@launch", fast)
        proof = receiver.split("private suspend fun replayContinuation(", 1)[1].split("private fun installReplayContinuation(", 1)[0]
        self.assertIn("currentFormat.drmInitData == null && isClearReplayManifest(manifest)", proof)
        self.assertIn("authorization?.secureOutput == true", proof)
        self.assertIn("authorization.sessions != null", proof)
        install = receiver.split("private fun installReplayContinuation(", 1)[1].split(
            "private fun beginReplayContinuation(", 1)[0]
        begin = receiver.split("private fun beginReplayContinuation(", 1)[1].split(
            "private fun awaitContinuationPicture(", 1)[0]
        self.assertLess(install.index("beginReplayContinuation(continuation, body"), install.index("current.setMediaSource"))
        self.assertIn("correlation.atlasFence.install(continuation.atlas", begin)
        self.assertNotIn("ExoPlayer.Builder", install)
        self.assertIn("nativeReceiverDashSource(data, mediaItem)", install)
        self.assertIn("widevine?.sessions?.let { sessions -> setDrmSessionManagerProvider { sessions } }", receiver)
        self.assertIn("window.mediaItem.mediaId != playbackId()", receiver)
        self.assertIn("retainedCodec=${samePlayerDecoderSerial == videoDecoderSerial}", receiver)
        self.assertIn("if (retainedPlayerLoad == null) showReceiverControls()", receiver)
        underrun = receiver.split("override fun onAudioUnderrun(", 1)[1].split("override fun onAudioPositionAdvancing(", 1)[0]
        self.assertLess(underrun.index("if (owner != null && owner == playbackId())"),
                        underrun.index('cancelOptionalReplayWarmup("AUDIO_UNDERRUN")'))
        self.assertIn("programmeTrace?.recovery?.active(SystemClock.elapsedRealtime()) != false", underrun)
        self.assertIn('cancelOptionalReplayWarmup("PROGRAMME_RESERVE", bufferedMs)', receiver)

    def test_sink_recovery_precedes_analytics_and_yields_optional_renderer_work(self):
        trace = contents("app/src/main/java/app/grandvisor/ProgrammeSinkTrace.kt")
        listener = trace.split("override fun setListener(", 1)[1].split("override fun configure(", 1)[0]
        self.assertLess(listener.index("trace.underrun(id, elapsedRealtimeMs(), bufferSizeMs)"),
                        listener.index("listener.onUnderrun("))
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        underrun = player.split("override fun onAudioUnderrun(", 1)[1].split("override fun onAudioTrackInitialized(", 1)[0]
        self.assertIn("if (programmeRecovery.active(now))", underrun)
        self.assertNotIn("programmeRecovery.underrun(", underrun)
        renderer = contents("app/src/main/java/app/grandvisor/FrameThinning.kt")
        self.assertIn("!graph.programmeRecovering(elapsedRealtimeUs / 1000L)", renderer)

    def test_protected_director_keeps_draft_cameras_out_of_the_installed_selection(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        policy = sender.split("private fun protectedDirectorPolicy(", 1)[1].split(
            "private fun directorIndependentEditBlocked(", 1)[0]
        self.assertIn("if (isLive) it.protectedLiveEdits else it.protectedReplayEdits", policy)
        rolling = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private fun hasProtectedCaptureSlot(", 1)[0]
        release = rolling.split("releaseSources = {", 1)[1].split("replaceHost = {", 1)[0]
        self.assertLess(release.index("stillOwnsRollingVideo()"), release.index("drainRollingRefresh(captureTicket)"))
        self.assertLess(release.index("Rolling candidate lost its moving programme window"), release.index("freezeCoveredPosition("))
        swap = rolling.split("replaceHost = {", 1)[1].split("restoreSources = ::restoreRollingAttempt", 1)[0]
        self.assertLess(swap.index("installPreparedProtectedPlayback"),swap.index("claimCameraHandoff(captureTicket)"))
        self.assertLess(swap.index("claimCameraHandoff(captureTicket)"),swap.index("beginRollingRefreshRetirement(captureTicket)"))
        self.assertLess(swap.index("beginRollingRefreshRetirement(captureTicket)"), swap.index("directorDraft.forEach { tile -> tiles.add(tile)"))
        self.assertIn("retireDirectorDraft()", rolling)

    def test_rejected_live_install_keeps_rollback_authority(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        live_swap = player.split("internal suspend fun replaceRollingAtlas(", 1)[1].split(
            "internal suspend fun installQualifiedRollingReplacement(", 1
        )[0]
        self.assertLess(live_swap.index("onInstallStarting()"), live_swap.index("installQualifiedRollingReplacement("))
        self.assertIn("onQualified = onInstalled", live_swap)
        swap = player.split("internal suspend fun installQualifiedRollingReplacement(", 1)[1].split(
            "internal suspend fun publishProtectedComposedOutput", 1
        )[0]
        self.assertIn("retainPreviousSource = true", swap)
        self.assertLess(swap.index("check(timelineQualified)"), swap.index("onQualified()"))
        commit = swap.split("check(timelineQualified)", 1)[1].split("} catch (failure: Throwable)", 1)[0]
        self.assertLess(commit.index("validatePrepared()"), commit.index("onQualified()"))
        self.assertLess(commit.index("installedComposedSource === prepared.mediaSource"), commit.index("onQualified()"))
        self.assertIn("throw failure\n        }\n        previous.release()", swap)
        wait = swap.split("val timelineQualified", 1)[1]
        rollback = wait.split("} catch (failure: Throwable) {", 1)[1]
        self.assertLess(rollback.index("playerOrNull === owner && protectedLiveDashSource === installed"),
                        rollback.index("rollbackMediaSource(boundary, prior, failure)"))
        self.assertLess(rollback.index("rollbackMediaSource(boundary, prior, failure)"),
                        rollback.index("installed.release()"))
        self.assertIn("retainedFeed?.ownsRollingAtlasSource(previousScene?.descriptor?.codecFormatId)", sender)
        self.assertLess(rollback.index("incumbentRestored = rollbackMediaSource"),
                        rollback.index("throw app.grandvisor.scene.RollingAtlasPreviousSourceRestored"))
        replay = sender.split("catch (restored: app.grandvisor.scene.RollingAtlasPreviousSourceRestored)", 1)[1]
        self.assertLess(replay.index("ownsRollingAtlasSource(installedRepresentationId)"),
                        replay.index("rollingPublication.rolledBack"))
        live = sender.split("if (error is app.grandvisor.scene.RollingAtlasPreviousSourceRestored)", 1)[1]
        self.assertLess(live.index("ownsRollingAtlasSource(installedRepresentationId)"),
                        live.index("publication.rolledBack"))

        self.assertLess(wait.index("val revision = rollingTimelineRevision.value"), wait.index("val timeline = player.currentTimeline"))
        self.assertIn("rollingTimelineRevision.first { it != revision }", wait)
        actual = wait.split("val actual = timeline.getWindow", 1)[1]
        self.assertLess(actual.index("programmePositionAtQualification?.invoke()"), actual.index("planPosition(qualifiedTarget"))
        self.assertLess(actual.index("planPosition(qualifiedTarget, actual.positionInFirstPeriodMs, actual.durationMs)"),
                        actual.index("player.seekTo(exact)"))
        self.assertLess(actual.index("player.seekTo(exact)"), actual.index("onQualified()"))
        self.assertNotIn("delay(20L)", wait)
        for callback in ("onTimelineChanged", "onPositionDiscontinuity", "onPlayerError"):
            self.assertIn("rollingTimelineRevision.value++", player.split("override fun " + callback + "(",1)[1].split("override fun ",1)[0])
        handoff=sender.split("host.feed.replaceRollingAtlas(outputWindow, pssh, false,",1)[1].split("validatePrepared = ::validateLiveSelection",1)[0]
        self.assertIn("retainedProgramme = programme", handoff)
        self.assertIn("retainedProgramme?.captureRollingProgrammeClock()", live_swap)
        self.assertIn("programmePositionAtQualification = qualificationClock", live_swap)
        self.assertLess(handoff.index("onInstalled = {"),handoff.index("claimCameraHandoff("))
        self.assertLess(handoff.index("claimCameraHandoff("),handoff.index("beginRollingRefreshRetirement("))
        self.assertIn("host.feed.canKeepRollingVideoRole(previousRollingAtlas, capture.clearOutput)",sender)

    def test_retained_protected_replay_qualifies_timeline_before_retiring_incumbent(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        replay = sender.split("fun validateReplayInstallCut()", 1)[1].split(
            "if (directorEdit != null) {", 1
        )[0]
        self.assertIn("protectedEditRequest != null && (it === host || it === audioMaster)", replay)
        qualified = replay.index("installQualifiedRollingReplacement(")
        self.assertLess(qualified, replay.index("request.planRollingCut", qualified))
        clock = replay.split("programmePositionAtQualification = {", 1)[1].split("onQualified =", 1)[0]
        self.assertIn("movingProgramme?.isPlaying == true", clock)
        self.assertIn("clockPosition(audioMaster.feed.player) - nextArchiveOrigin", clock)
        self.assertLess(replay.index("onQualified = { retainedInstallAttempted = true }", qualified),
                        replay.index("playbackWork.beginRollingRefreshRetirement", qualified))

    def test_protected_live_director_keeps_staged_cameras_offscreen_until_install(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        live = sender.split("private fun startRealF1DashCapture(", 1)[1].split(
            "private fun showProtectedCompositionPresentation(", 1)[0]
        self.assertIn("!liveSelectionSharesOffer(contentId, selectedTiles.map { it.feed.sourceStream })", live)
        self.assertIn("directorEdit.admission.requireCurrent(armed = liveInstallAttempted)", live)
        self.assertIn("!composedPlaybackStarted && !ownsProtectedPlaybackOutput(editOutput)", live)
        self.assertIn("externalProgrammeFrameReady(requireNotNull(audioTile))", live)
        self.assertLess(live.index("requireDirectorProgramme()", live.index("onInstallStarting = {")),
                        live.index("claimCameraHandoff(captureTicket)", live.index("onInstallStarting = {")))
        self.assertLess(live.index("host.feed.replaceRollingAtlas"), live.index("tiles.removeAll(retiring)"))
        self.assertLess(live.index("tiles.removeAll(retiring)"), live.index("publishInstalledRollingScene"))
        self.assertIn("retireLiveDirectorDraft()", live)

    def test_protected_wireless_edit_uses_the_current_presentation_submission(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        receipt = sender.split("internal fun onRollingSceneSubmitted(", 1)[1].split(
            "private fun publishInstalledRollingScene(", 1)[0]
        self.assertLess(receipt.index("viewerOutput !== presentation.video"), receipt.index("rolling.submitted = scene"))
        self.assertIn("presentation == null && viewerOutput?.presentationDisplayId != null", receipt)
        visible = sender.split("internal fun externalProgrammeFrameReady(", 1)[1].split(
            "internal fun hasConfirmedClearPresentation(", 1)[0]
        self.assertIn("rolling ?: singleDecoderScenePlayer", visible)
        self.assertIn("output.video.hasSubmitted(atlas.generation, atlas.sourceRevision, programme.id)", visible)
        owner = sender.split("private fun ownsProtectedPlaybackOutput(", 1)[1].split("internal var stopExternalDisplay", 1)[0]
        self.assertIn("owner.presentation === externalDisplayOutput", owner)
        self.assertIn("it.supportsProtectedEdits()", owner)

    def test_first_protected_camera_refuses_before_decoder_handoff(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        owner = sender.split("private fun hasStandaloneProtectedProgramme(contentId: Long)", 1)[1].split(
            "private fun retainsProtectedProgrammeOnRemoval(", 1
        )[0]
        self.assertIn("programme.feed.sourceStream.licenseUrl != null", owner)
        self.assertIn("castPlaybackHandedOff", owner)
        self.assertNotIn("hasRenderedFirstFrame", owner)
        self.assertNotIn("activeVideoDecoderCount", owner)
        batch = sender.split("internal fun applyPickedFeedBatch(", 1)[1]
        self.assertLess(batch.index("hasStandaloneProtectedProgramme(contentId)"), batch.index("val rebaseOwner"))
        addition = sender.split("private fun addFeeds(", 1)[1]
        refusal = addition.index("hasStandaloneProtectedProgramme(contentId)")
        self.assertLess(refusal, addition.index("val proposedStreams"))
        self.assertLess(refusal, addition.index("val keepLiveHost"))
        self.assertIn("return@task", addition[refusal:addition.index("val proposedStreams")])

    def test_protected_edits_refuse_before_mutating_installed_selection(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        gate = "if (single && !fromStart && adds.isNotEmpty() && requiresRetainedProtectedCameraEdit(contentId))"
        self.assertIn(gate, sender)
        refusal = sender.index(gate)
        self.assertLess(sender.index("stageMixedRollingEdit(contentId, freed, offers"), refusal)
        admission = sender.split("private fun canStageMixedRollingEdit(", 1)[1].split("private fun stageMixedRollingEdit(", 1)[0]
        self.assertIn("canStageMixedRollingEdit(freed, hasAdditions = true)", sender[:refusal])
        self.assertIn("(hasAdditions || retiring.isNotEmpty())", admission)
        self.assertIn("retiring.all { tile ->", admission)
        self.assertLess(refusal, sender.index("stagedAdds.sortBy", refusal))
        addition = sender.index("if (manualProtected && manualAdmission == null)")
        self.assertLess(addition, sender.index("draft += Tile", addition))
        switch = sender.split("private fun switchFeed(tile: Tile, channel: Channel, directCandidate:", 1)[1]
        self.assertLess(switch.index("applyPickedFeedBatch("), switch.index("val transition=beginCameraSelection"))

    def test_reserved_protected_live_camera_uses_the_existing_decoder(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        startup = sender.split("val reservedLiveStartup =", 1)[1].split("if (deferredCameras.isNotEmpty())", 1)[0]
        self.assertIn("startTvLiveCompositionIfEligible(contentId, reserveProgramme = true)", startup)
        self.assertIn("if (!reserveInitialAtlas && !reservedLiveStartup && !reservedReplayStartup) applyVideoBudget()", startup)
        capture = sender.split("private fun startRealF1DashCapture(", 1)[1].split(
            "private fun showProtectedCompositionPresentation", 1)[0]
        reserve = capture.index("ProtectedHevcLiveComposition.seedIsolatedSuccessor")
        read = capture.index("capture.captureNext(group")
        self.assertLess(reserve, read)
        handoff = capture.split("if (firstReservedEdit) {", 1)[1].split(
            "host.feed.replaceRollingAtlas(outputWindow", 1)[0]
        self.assertIn("host.feed.tryRollingCrop(", handoff)
        self.assertIn("fence.submittedDescriptor() !== replacement", handoff)
        self.assertNotIn("installPreparedProtectedPlayback(", handoff)
        self.assertIn("submittedAtlas = submittedAtlas", capture)

    def test_protected_rolling_capture_cannot_publish_a_newer_camera_request(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        publisher = sender.split("private fun publishInstalledRollingScene(", 1)[1].split("private fun sameRollingAtlasGeometry(", 1)[0]
        self.assertIn("publication: CameraPublication?", publisher)
        self.assertIn("cameraBinding !== edit", publisher)
        self.assertNotIn("cameraBinding?.takeIf", publisher)
        receipt = sender.split("internal fun onRollingSceneSubmitted(", 1)[1].split("private fun captureRollingCameraPublication(", 1)[0]
        self.assertLess(receipt.index("matchesPublishedLanes(scene, rolling.sourceLabels)"), receipt.index("observeLocalRevision("))
        for start, binding in (("startRollingArchiveSingleDecoderComposition", "selectedQualities"), ("startRealF1DashCapture", "liveQualities")):
            attempt = sender.split("private fun " + start + "(", 1)[1]
            capture = attempt.index("captureRollingCameraPublication(selectedTiles)")
            self.assertIn("val protectedEditRequest = localPublication?.request?.takeIf", attempt)
            self.assertIn("val request = protectedEditRequest", attempt)
            ownership = attempt.index("protectedEditRequest?.current() == false")
            preflight = attempt.index("protectedEditRequest.readWhileCurrent")
            publish = attempt.index("rollingTileBinding, " + binding + ", localPublication, outputVersion, rollingCut")
            self.assertLess(capture, ownership)
            self.assertLess(ownership, preflight)
            self.assertLess(preflight, publish)

        self.assertIn("directorEdit != null || removalPublication != null ||", sender)
        self.assertIn("val protectedEditRequest = localPublication?.request?.takeIf { overlap }", sender)

    def test_protected_director_edit_requires_an_owned_request_before_capture(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        for start in ("startRollingArchiveSingleDecoderComposition", "startRealF1DashCapture"):
            attempt = sender.split("private fun " + start + "(", 1)[1]
            binding = attempt.index("captureRollingCameraPublication(selectedTiles)")
            refusal = attempt.index("if (directorEdit != null && (localPublication !== directorEdit.publication")
            self.assertLess(binding, refusal)
            self.assertLess(refusal, attempt.index("playbackWork.prepareCapture("))
        removal = sender.split("private fun startProtectedDirectorRemoval(", 1)[1].split(
            "/** Independent feeds", 1
        )[0]
        self.assertIn('if (!existingIntent) cameraInput(programme.contentId, survivors.map { it.channel }, "DIRECTOR_VIEW_CLOSE")',
                      removal)
        self.assertLess(removal.index("captureRollingCameraPublication(survivors) ?: return false"),
                        removal.index("selectionTransitions.accept(epoch)"))
        self.assertIn("return edit.captureAccepted", removal)
        addition = sender.split("private fun addFeeds(", 1)[1]
        self.assertLess(addition.index("val requestedPublication = cameraBinding"),
                        addition.index("val publication = requestedPublication?.takeIf"))
        self.assertIn("cameraBinding === it && it.request.current()", addition)

    def test_protected_manual_removal_keeps_the_original_coordinator_request(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        picker = sender.split("internal fun applyPickedFeedBatch(", 1)[1]
        entry = picker.index("val requestedPublication = cameraBinding")
        binding = picker.index("captureRollingCameraPublication(tiles.filterNot(freed::contains))")
        self.assertLess(entry, binding)
        self.assertIn("?.takeIf { it === requestedPublication }", picker[binding:binding+220])
        self.assertLess(picker.index("successor == null && publication == null", binding),
                        picker.index("removalPublication = publication", binding))
        replay = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1]
        self.assertLess(replay.index("localPublication !== removalPublication"),
                        replay.index("playbackWork.prepareCapture("))
        self.assertLess(replay.index("(removalPublication != null || retainedRolling && localPublication != null) && !overlapsInstalled"),
                        replay.index("playbackWork.prepareCapture("))
        self.assertIn("directorEdit != null || removalPublication != null ||", replay)
        self.assertIn("protectedEditRequest.readWhileCurrent", replay)

    def test_protected_source_install_preserves_incumbent_frame_until_source_mutation(self):
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        install = player.split("internal fun installPreparedProtectedPlayback(", 1)[1].split(
            "internal suspend fun startProtectedComposedPlayback(", 1
        )[0]
        boundary = install.index("sourceBoundary.install {")
        self.assertLess(install.index("setSpeed(1f)"), boundary)
        for clear in ("firstFrameRendered=false", "sceneCodecCorrelation.atlasFence.install(null)"):
            self.assertLess(boundary, install.index(clear))
            self.assertLess(install.index(clear), install.index("player.setMediaSource"))
        rollback = install.split("val restored=rollbackMediaSource(", 1)[1]
        self.assertLess(rollback.index("if (restored)"), rollback.index("setSpeed(previousSpeed)"))
        self.assertLess(rollback.index("setSpeed(previousSpeed)"), rollback.index("nextSource.release()"))

    def test_protected_manual_live_shrink_reuses_retained_publication(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        remove = sender.split("private fun removeSelected(", 1)[1].split(
            "private fun stageAvcProgrammeRemoval(", 1
        )[0]
        self.assertLess(remove.index("isLive && retainsProtectedProgrammeOnRemoval"),
                        remove.index("applyPickedFeedBatch"))
        picker = sender.split("internal fun applyPickedFeedBatch(", 1)[1]
        staged = picker.index("stageMixedRollingEdit(contentId, freed, emptyMap()")
        self.assertLess(staged, picker.index("return@taskWithJob", staged))
        self.assertLess(picker.index("return@taskWithJob", staged), picker.index("val clock = leaderTile()", staged))
        self.assertIn("requestedPublication, ::currentSelection", picker[staged:staged+200])
        guard = sender.split("private fun retainsProtectedProgrammeOnRemoval(", 1)[1].split(
            "private fun canStageMixedRollingEdit", 1
        )[0]
        self.assertIn("!it.audible", guard)
        self.assertIn("it !== protectedCompositionHost && it !== protectedCompositionAudioMaster", guard)

    def test_local_protected_preflight_prioritizes_the_retained_programme_and_incoming_lanes(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        replay = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private fun startRealF1DashCapture(", 1)[0]
        live = sender.split("private fun startRealF1DashCapture(", 1)[1]
        self.assertIn("CameraDemand.rollingEditPrerequisites(installed.sourceLabels, labels,", replay)
        self.assertIn("audioMaster.feed.sourceStream.profileLabel, localPublication?.request)", replay)
        self.assertIn("captureProgramme(captureClockMs, prerequisiteLanes = localPrerequisites)", replay)
        self.assertIn("captureProgramme(programmePosition)", replay)
        self.assertIn("CameraDemand.rollingEditPrerequisites(previousScene.sourceLabels, labels, programme, localPublication?.request)", live)
        self.assertIn("prerequisiteLanes = if (composedPlaybackStarted) emptySet() else localPrerequisites", live)
        self.assertIn("prerequisiteLanes = prerequisiteLanes, mediaPriority = prerequisiteLanes", replay)
        self.assertIn("openedLocalPublishedFeed(localPublication?.request, feeds, prerequisiteLanes)", replay)
        self.assertIn("openedLocalPublishedFeed(localPublication?.request, feeds, localPrerequisites)", live)
        adoption = sender.split("private fun openedLocalPublishedFeed(", 1)[1].split(
            "private fun clearPublishedPreparation(", 1)[0]
        self.assertIn("request.deadline - System.nanoTime()", adoption)
        self.assertIn("publishedFeedHandoff === handoff && request.current() && handoff.authorized()", adoption)
        capture = contents("app/src/main/java/app/grandvisor/tiled/F1HlsFeedCapture.kt")
        self.assertIn("priority = mediaPriority.ifEmpty { urgentLanes }", capture)
        self.assertIn("prerequisiteLanes = mediaPriority, mediaPriority = mediaPriority", capture)

    def test_paired_reserved_hls_startup_requires_verified_finite_protected_capture(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        cast = sender.split("private fun applyFullSceneCast(", 1)[1].split("private fun loadGoogleCastMedia(", 1)[0]
        self.assertIn("ManifestProtocol.fromUrl(programme.feed.sourceStream.url) != ManifestProtocol.UNKNOWN", cast)
        native = contents("app/src/main/java/app/grandvisor/cast/NativeComposedCastSession.kt")
        startup = native.split("if (reserveProgrammeSlot) {")[-1].split("val sizes = castPublishedSourceSizes", 1)[0]
        self.assertIn("capture.finiteProtectedHlsReplay() != null", startup)
        self.assertIn("require(!capture.clearOutput)", startup)

    def test_paired_protected_startup_qualifies_only_a_fresh_grant_and_retains_on_first_camera_failure(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        cast = sender.split("private fun applyFullSceneCast(", 1)[1].split("private fun loadGoogleCastMedia(", 1)[0]
        self.assertIn("a12PairedProgrammeArm.also { a12PairedProgrammeArm = null }", cast)
        self.assertIn("!localChosen || !localReservedProgrammeStartupSupported || replace || castingActive", cast)
        self.assertIn("programme.feed.sourceStream !== pairedQualification.offer", cast)
        self.assertIn("prepareNativeComposedCast(castTiles, reserveProgramme = true)", cast)
        self.assertIn("prepareNativeComposedCast(castTiles, reserveProgramme = true, allowReservedFallback = true)", cast)
        self.assertIn("else prepareDirectCast(programme)", cast)
        self.assertIn("reservedPreparationFailed && !receiverLoadAttempted && ordinaryReserve != null", sender)
        self.assertIn("localReservedProgrammeStartupVersion == 2", cast)

        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        self.assertIn("ReceiverReservedProgrammePolicy.markerAllowed(", receiver)
        self.assertIn("require(!prepareOnly && !active && player == null && pendingAuthorization == null", receiver)
        self.assertIn("prepareSharedProgramme = reserved", receiver)
        self.assertIn("require(!continuityRequired) {", receiver)
        self.assertIn("if (continuityRequired) {", receiver)
        self.assertIn("encodedSlots = model.sources", receiver)
        ready = receiver.split("fun continuingProgrammeReady()", 1)[1].split("return replayOrigin", 1)[0]
        self.assertIn("if (!continuityRequired) return true", ready)
        self.assertIn("continuation.resized || qualityRecovery || addingReservedCamera", receiver)
        self.assertIn("require(!continuityRequired || canQueue)", receiver)
        self.assertIn("continuingProgrammeReady() &&\n                            queueReplayCut", receiver)

    def test_google_archive_preflight_precedes_relay_retirement(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        block = sender.split("val incumbentGoogleRelay = castRelay?.takeIf", 1)[1].split(
            "} catch (_: kotlinx.coroutines.TimeoutCancellationException)", 1)[0]
        self.assertLess(block.index("googleArchiveLoadAdmissionFailure(candidate, layout, originalGoogleReceiver)"),
                        block.index("castResources.retireArchive(relay)"))
        preflight = sender.split("private fun googleArchiveLoadAdmissionFailure(", 1)[1].split(
            "private fun loadGoogleCastMedia(", 1)[0]
        for condition in ("googleCastRemoteClient !== expectedClient", "needsGoogleArchiveVideoOnlyConsent",
                          "usesLayoutCastReceiver && scene == null", "googleArchiveQualityDescriptor",
                          "CastSceneProtocol.encode"):
            self.assertIn(condition, preflight)
        self.assertNotIn("releaseCastRelay(", preflight)

    def test_a12_finite_protected_hls_successor_keeps_exact_programme_anchor(self):
        hls = contents("app/src/main/java/app/grandvisor/tiled/F1HlsFeedCapture.kt")
        archive = contents("app/src/main/java/app/grandvisor/tiled/F1ArchiveFeedCapture.kt")
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        self.assertIn("exactStartUs = startUs, retainedReplay = retained", archive)
        self.assertIn("playlists.all { it.hasEndTag && it.hasProgramDateTime }", hls)
        self.assertIn("offset != retainedReplay.mediaOffsetUs", hls)
        self.assertIn("RollingSourceHistory.initializationId(inits.first().bytes)", hls)
        self.assertIn("startsUs.all { it == boundaryUs }", hls)
        self.assertLess(hls.index("!retainedReplay.accepts(finiteReplay"),
                        hls.index('stage = if (clear) "clear-hevc-tile-composition"'))
        self.assertIn("capture.seedIsolatedSuccessor(group, sequence, boundary.protocol)", sender)
        self.assertIn("snapshot.outputTiming?.startUs == cut.endUs", sender)

    def test_a12_paired_invalid_load_preserves_incumbent_and_pending_load(self):
        source = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        part = source.split("private fun rejectUnvalidatedPlay(", 1)[1].split(
            "private fun beginRequestedLoad(", 1)[0]
        self.assertLess(part.index("current.currentMediaItem?.mediaId != retainedId"),
                        part.index("retainedLoadError(retainedId, candidateId, message, inFlight?.id)"))
        self.assertIn("if (!busy) status = message", part)
        self.assertIn("if (!busy) sendPlayback()", part)
        self.assertNotIn("pendingAuthorization =", part)
        self.assertNotIn("abortQueuedReplay", part)

    def test_a12_paired_cut_checks_incumbent_ownership_before_transition(self):
        source = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        validate = source.split("private fun queuedWindowMatches(", 1)[1].split(
            "private fun adoptQueuedReplay(", 1)[0]
        for guard in ("player !== incumbent.owner", "pendingAuthorization !== queue.request",
                      "connection !== incumbent.connection", "widevine !== incumbent.grant",
                      "DefaultNetworkEpoch.snapshot() != incumbent.network", "decoderCount != 1",
                      "videoDecoderSerial != queue.decoderSerial"):
            self.assertLess(validate.index(guard), validate.index("window.manifest"))
        self.assertIn("queuedWindowMatches(queued, window)", source)
        self.assertIn("if (!candidate.isPlaceholder && !queuedWindowMatches(queued, candidate))", source)

    def test_a125_google_rollback_reapplies_mute_and_pause_only_to_confirmed_incumbent(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        restore = sender.split("fun restoreIncumbentAfterFailedLoad(): Boolean", 1)[1].split("val media = ", 1)[0]
        self.assertLess(restore.index("CastRecoveryPolicy.matchesGoogleLoad"),
                        restore.index("googlePendingControls.restorePrevious(loadId, incumbentId)"))
        self.assertLess(restore.index("googleLoadId = incumbentId"), restore.index("googleSettingsAppliedId = null"))
        self.assertLess(restore.index("googleSettingsAppliedId = null"), restore.index("googleRemoteCallback.onStatusUpdated()"))

    def test_a125_cold_paired_rollback_reapplies_audio_only_after_restoring_the_exact_load(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        rollback = sender.split("private fun restoreRetainedLocalLoad(", 1)[1].split(
            "private fun handOffCastPlayback(", 1)[0]
        restored = rollback.index("castCoordinator.restoreLoad(load.nextId, load.previousId, load.previousClockEpoch)")
        self.assertLess(restored, rollback.index("sendLocalCastVolume()"))
        self.assertLess(restored, rollback.index("session.selectAudio(desiredAudio)"))
        self.assertIn("it.feed.sourceStream.profileLabel in session.sourceLabels", rollback)
        self.assertIn("NativeAudioControl.command(load.previousId, index)", rollback)
        self.assertNotIn("prepareNativeComposedCast(", rollback)

    def test_a125_retained_rolling_timeout_does_not_pause_programme(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        route = sender.split("val startupReady = kotlinx.coroutines.CompletableDeferred<Unit>()", 1)[1].split(
            "val draining = rollingRetirement", 1)[0]
        self.assertIn("!retainUntilInstall && composedArchiveFillingBuffer", route)
        self.assertIn("(!retainUntilInstall || startupReady.isCompleted) && compositionHandoffOwner === capture", route)
        self.assertIn("retainUntilInstall && !ownsProtectedPlaybackOutput(handoffOutput)", route)
        self.assertIn("return@admit host.feed.recoverRetainedRollingStartup", route)
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        recovery = player.split("fun recoverRetainedRollingStartup(", 1)[1].split(
            "internal fun canSeekBufferedProtectedArchive", 1)[0]
        self.assertIn("canSeekBufferedPosition(target)", recovery)
        self.assertIn("activeVideoDecoderCount == 1", recovery)
        self.assertIn("player.seekTo(target)", recovery)

    def test_a125_retained_rolling_replay_installs_require_the_actual_media3_timeline(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        route = state.split("val prepared = requireNotNull(preparedProtected)", 1)[1].split(
            "playbackWork.claimCameraHandoff(captureTicket)", 1)[0]
        self.assertIn("val retainUntilInstall = directorEdit != null || qualityRefresh || protectedEditRequest != null", state)
        self.assertIn("if (retainUntilInstall) {", route)
        self.assertLess(route.index("installQualifiedRollingReplacement"), route.index("installPreparedProtectedPlayback"))
        self.assertIn("programmePositionAtQualification", route)
        self.assertIn("onQualified = { retainedInstallAttempted = true }", route)
        self.assertIn("host.feed.ownsRollingAtlasSource(previousRollingAtlas?.codecFormatId)", route)

    def test_a125_failed_manual_rolling_edit_keeps_untouched_programme(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        proof = state.split("fun incumbentUntouchedByEdit()", 1)[1].split("fun requireRetainedArchiveProgramme", 1)[0]
        self.assertIn("retainUntilInstall && !retainedInstallAttempted", proof)
        self.assertIn("stillOwnsRollingVideo()", proof)
        failure = state.split("val untouchedIncumbent = incumbentUntouchedByEdit()", 1)[1].split(
            'playback = "FAILED"', 1)[0]
        self.assertIn("val intactDraft = untouchedIncumbent ||", failure)
        self.assertIn("!intactDraft && !retainRollingFallback() && !resumeLocalSingleFallback", failure)

    def test_a125_transient_upgrade_refund_requires_the_original_projection(self):
        state = contents("app/src/main/java/app/grandvisor/AppState.kt")
        route = state.split(
            "if (upgradePreviews.isNotEmpty() && !transferred && !clearHandoff.requiresRecovery) {", 1
        )[1].split("if (qualityChange", 1)[0]
        for guard in ("clearProjection === upgradeProjection", "upgradeProjection.upgradeInFlight == label",
                      "!startup.sourceDecodersTouched", "host.feed.archiveSceneSession === previousScene"):
            self.assertLess(route.index(guard), route.index("CameraDemand.retryTransientUpgrade("))
        self.assertIn("return@launchCapture", route)

    def test_a125_active_recovery_stages_identical_format_before_abandoning(self):
        source = contents("app/src/main/java/app/grandvisor/CatchUpCodecAdapter.kt")
        poll = source.split("private fun pollDuringReserve(", 1)[1].split(
            "override fun dequeueOutputBufferIndex(", 1)[0]
        self.assertLess(poll.index("stageRepeatedFormat(run.request, next)"),
                        poll.index('abandonOverlap(run, "FORMAT")'))
        self.assertIn("stageFormat(run, next)", poll)
        repeat = source.split("private fun stageRepeatedFormat(", 1)[1].split(
            "private fun stageFormat(", 1)[0]
        self.assertIn("!repeatedClearFormat(old, next, adaptiveWidth, adaptiveHeight)", repeat)
        self.assertIn("beforeFormat = ready.size", repeat)

    def test_a125_exact_protected_hls_overlaps_only_the_bounded_camera_body(self):
        hls = contents("app/src/main/java/app/grandvisor/tiled/F1HlsFeedCapture.kt")
        capture = hls.split("retainedReplay: FiniteProtectedReplay? = null", 1)[1].split("fun stitchingRoute(", 1)[0]
        for guard in ("retainedReplay != null && previousStartUs == null",
                      "aligned.all { it.absoluteStartUs == exactStartUs }",
                      "segments.last().byteRangeLength in 1L..MAX_MEDIA_BYTES.toLong()",
                      "verifyEnd = true, validateContainerFraming = true",
                      "if (index == selected.lastIndex) pendingBody?.await()",
                      "if (media[index].isEmpty()) runInterruptible",
                      "media.forEach { it.fill(0) }; forecast.close()"):
            self.assertIn(guard, capture)
        self.assertLess(capture.index("val pendingBody = if (overlapIncoming) async"),
                        capture.index("runInterruptible { loadInit"))
        self.assertLess(capture.index("pendingBody?.await()"),
                        capture.index("!retainedReplay.accepts(finiteReplay"))

    def test_a125_rolling_video_fallback_keeps_exact_local_programme_play_state(self):
        source = contents("app/src/main/java/app/grandvisor/AppState.kt")
        rolling = source.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private suspend fun acquireLocalCompositionWindow(", 1)[0]
        fallback = rolling.split("fun retainProgrammeAfterDeniedVideoFallback(", 1)[1].split("val movingSource", 1)[0]
        for guard in ("!directAvcRoute()", "!castPlaybackHandedOff", "ownsProtectedPlaybackOutput(handoffOutput)",
                      "programmeFeed, audioMaster.feed, programmeOwner, audioMaster.feed.playerOrNull",
                      "original.first === tile.feed && original.second === player", "if (!preserveProgramme) applyVideoBudget()"):
            self.assertIn(guard, fallback)
        self.assertEqual(3, rolling.count("retainProgrammeAfterDeniedVideoFallback("))

    def test_a12_reserved_local_startup_recovery_preserves_programme_owner(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        live = sender.split("fun recoverLiveOwner()", 1)[1].split("val publication =", 1)[0]
        reserved = live.split("if (reservedVideo != null) {", 1)[1].split(
            "// Never admit another decoder", 1)[0]
        self.assertIn("reservedAudio?.feed === reservedProgrammeFeed", reserved)
        self.assertIn("terminalPlayerReleased && observedActiveVideoDecoders == 0", reserved)
        self.assertNotIn("playWhenReady=false", reserved)
        self.assertTrue(reserved.rstrip().endswith("return\n                }"))
        replay = sender.split("var reservedRetirementFailed = false", 1)[1].split(
            "data class PreparedWindow", 1)[0]
        self.assertIn("tiles.singleOrNull()?.feed === reservedProgrammeFeed", replay)
        self.assertIn("!reservedRetirementFailed", replay)

    def test_a12_finite_selection_uses_codec_and_exact_scene_events(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        callback = sender.split("internal fun onClearSceneSubmitted(", 1)[1].split(
            "internal fun projectedSelectionReady(", 1)[0]
        self.assertIn("clearSelectionWake?.takeIf { it.host === host }", callback)
        self.assertIn("scene.sourceRevision == atlas.sourceRevision", callback)
        self.assertNotIn("settleSelection()", callback)
        waiter = sender.split("fun selectionReady(): Boolean", 1)[1].split("} catch (backend:", 1)[0]
        for check in ("playbackWork.ownsCapture(captureTicket)", "host.feed !== installedOwner",
                      "installedOwner.archiveSceneSession !== prepared", "observedActiveVideoDecoders != 1",
                      "isInstalledClearSceneOwner(installedOwner, atlas)", "scene.atlasGeneration == atlas.generation",
                      "scene.sourceRevision == atlas.sourceRevision", "snapshotFlow", "wake.revision",
                      "if (clearSelectionWake === wake)", "readinessWakeJob?.cancel()",
                      "kotlinx.coroutines.delay(500L)"):
            self.assertIn(check, waiter)

    def test_a12_exact_range_replay_has_one_guarded_publication_before_origin_returns(self):
        prefix = "app/src/main/java/app/grandvisor/"
        dash = contents(prefix + "tiled/F1DashFeedCapture.kt")
        composition = contents(prefix + "tiled/ProtectedHevcLiveComposition.kt")
        sender = contents(prefix + "AppState.kt")
        player = contents(prefix + "FeedPlayer.kt")
        self.assertIn("onExactEarlyOutput != null && candidate.exactBoundedRange", dash)
        self.assertIn("val exact = indexedOffer && exactDuration", dash)
        self.assertIn("if (tx.commitExactFirstUnits()) onExactEarlyOutput?.invoke()", dash)
        self.assertIn("picture.nalUnitType !in 19..20", composition)
        self.assertIn("if (firstUnitsCommitted) return@synchronized", composition)
        cut = sender.split("if (firstReservedReplay) {", 1)[1].split("var directorArmed = false", 1)[0]
        self.assertLess(cut.index("early.onAwait { it }"), cut.index("oldVideo.tryRollingCrop("))
        self.assertLess(cut.index("oldVideo.tryRollingCrop("), cut.index("val confirmed = authoritative.await()"))
        self.assertIn("confirmed.outputTiming == snapshot.outputTiming", cut)
        self.assertIn("gate.attempt(key)", player)
        self.assertIn("fence.ownsUnservedBoundary(next, boundary.presentationTimeUs)", player)

    def test_a12_protected_replay_qualification_owns_a_cancelled_candidate_through_refill(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        startup = sender.split("private suspend fun startup(row:JSONObject)", 1)[1].split("private suspend fun director(", 1)[0]
        self.assertIn('row.optString("candidate") == CameraCoordinator.Candidate.ACQUISITION.name', startup)
        self.assertIn("a12ReservedReplayContent = null", startup)
        self.assertIn("val audioFeed = main.feed", startup)
        self.assertIn("val videoFeed = benchmarkPlaybackOwner ?: audioFeed", startup)
        self.assertIn("val reserveProtectedReplay = (!cameraSuiteRunning || a12ReservedReplayContent == contentId)", sender)
        self.assertIn("liveSelectionSharesOffer(contentId, listOf(offer))", sender)
        self.assertIn("ManifestProtocol.fromUrl(offer.url) in setOf(ManifestProtocol.DASH, ManifestProtocol.HLS)", sender)
        self.assertIn("protectedRollingScene === installed.first", sender)
        self.assertIn('row.put("reservedReplayOwnerAtAdd", retainsStart)', sender)
        replay = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private suspend fun acquireLocalCompositionWindow(", 1)[0]
        cut = replay.split("if (firstReservedReplay) {", 1)[1].split("var directorArmed = false", 1)[0]
        self.assertIn("captureSuccessor(cut.endUs, allowEarly = true)", cut)
        self.assertIn("capture.captureReservedHlsReplaySuccessor", cut)
        self.assertIn("capture.captureDashSuccessor(group, feeds, startUs / 1_000L, startUs, null, onEarly)", cut)
        self.assertLess(cut.index("request.planRollingCut(version"), cut.index("oldVideo.tryRollingCrop("))
        self.assertIn("requestIsCurrent = { request.ownsRollingCut(rollingCut, version) }", cut)
        self.assertIn("if (drewCamera && request.ownsRollingCut(rollingCut, version))", cut)
        self.assertIn("localPublication, version, rollingCut,\n                                    submittedAtlas = replacement", cut)
        self.assertLess(cut.index("fence.suppressPublishedReservedCamera(replacement)"),
                        cut.index("promoteSuppressedReservedCamera(replacement)"))
        self.assertLess(cut.index("reveal.complete(Unit)"),
                        cut.index("promoteSuppressedReservedCamera(replacement)"))
        self.assertIn("InstalledClearTileBinding.suppressedReservedProgramme", cut)
        self.assertIn("request.retireUnstagedProtectedEdit()", cut)

    def test_paired_camera_transition_requires_the_exact_two_window_queue(self):
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        transition = receiver.split("override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int)", 1)[1]
        transition = transition.split("override fun onTimelineChanged", 1)[0]
        self.assertLess(transition.index("timeline.windowCount != 2"), transition.index("timeline.getWindow"))
        self.assertIn("next.currentMediaItemIndex != 1", transition)
        self.assertIn("adoptQueuedReplay(queued, valid = false)", transition)
        rollback = receiver.split("private fun abortQueuedReplay(", 1)[1]
        self.assertIn("current.currentMediaItemIndex !in 0 until timeline.windowCount", rollback)

    def test_paired_camera_reserves_incumbent_before_sealing_prepared_resources(self):
        receiver = contents("app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt")
        cut = receiver.split("private fun queueReplayCut(", 1)[1].split("private fun isProgrammeSelected", 1)[0]
        self.assertLess(cut.index("incumbentSource.prepareEndCut"), cut.index("cache.sealCut"))
        self.assertIn("incumbentSource.discardUnpostedEndCut(incumbentCut)",
                      cut.split("cache.sealCut", 1)[1].split("val queue", 1)[0])
        source = contents("app/src/main/java/app/grandvisor/cast/local/ReceiverProgrammeWindows.kt")
        self.assertIn("if (proposedCut.compareAndSet(cut, null)) cut.cancel()", source)
        self.assertLess(cut.index("cache.sealCut"), cut.index("current.addMediaSource"))

    def test_first_reserved_protected_camera_uses_contiguous_cut_and_waits_for_draw(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        live = sender.split("private fun startRealF1DashCapture(", 1)[1].split(
            "private fun showProtectedCompositionPresentation(", 1)[0]
        # The candidate's timestamp and sequence come from the incumbent
        # publication. A live-edge sample can jump over the unserved cut.
        self.assertIn("return !reserveProgramme || reservedArchiveStartupOwner?.let { it === playbackWork.capture } == true", sender)
        self.assertIn("if (reservedVideo != null) reservedArchiveStartupOwner = capture", live)
        self.assertLess(live.index("reservedArchiveStartupOwner = capture"),
                        live.index("val launched = playbackWork.launchCapture"))
        recovery = live.split("fun recoverLiveOwner()", 1)[1].split("val publication =", 1)[0]
        self.assertLess(recovery.index("reservedArchiveStartupOwner = null"),
                        recovery.index("resumeLocalSingleFallback"))
        self.assertLess(recovery.index("if (reservedVideo.feed.terminalPlayerReleased && observedActiveVideoDecoders == 0"),
                        recovery.index("resumeLocalSingleFallback"))
        admission = live.split("val reservedBoundary =", 1)[1].split("val overlap =", 1)[0]
        self.assertIn("scene.liveBoundary ?: return", admission)
        self.assertIn("retainedFeed?.nextRollingSequence(scene.descriptor.codecFormatId) != boundary.nextSequence", admission)
        self.assertIn("reservedBoundary?.originMs", admission)
        self.assertIn("reservedBoundary?.endUs", admission)
        self.assertNotIn("liveEdgeSuccessorTiming", admission)
        self.assertIn("ProtectedLiveBoundary(origin, timing.endUs, sequence)", live)
        self.assertEqual(2, live.count("recordReservedLiveBoundary(sourceTiming, sourceOrigin)"))
        self.assertLess(live.index("recordReservedLiveBoundary(sourceTiming, sourceOrigin)"),
                        live.index("playbackWork.allowRollingRefresh(captureTicket)", live.index("recordReservedLiveBoundary(sourceTiming, sourceOrigin)")))
        self.assertIn("ProtectedHevcLiveComposition.seedIsolatedSuccessor(group, reservedNextSequence)", live)
        self.assertIn("capture.capturePublishedSuccessor(group, feeds, reservedStartUs / 1_000L,", live)
        self.assertIn("reservedStartUs, reservedLiveOrigin, probes, localPrerequisites, opened)", live)

        cut = live.split("if (firstReservedEdit) {", 2)[-1].split("host.feed.replaceRollingAtlas(outputWindow", 1)[0]
        self.assertLess(cut.index("host.feed.tryRollingCrop("), cut.index("submittedDescriptor() !== replacement"))
        callback = cut.split("onPublished = {", 1)[1].split("validateLiveSelection()", 1)[0]
        self.assertLess(callback.index("published = true"), callback.index("liveInstallAttempted = true"))
        self.assertIn("if (playbackWork.ownsCapture(captureTicket))", callback)
        self.assertIn("playbackWork.claimCameraHandoff(captureTicket)", callback)
        crop = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt").split(
            "internal suspend fun tryRollingCrop(", 1)[1].split("private fun captureRollingProgrammeClock(", 1)[0]
        self.assertLess(crop.index("withContext(kotlinx.coroutines.NonCancellable)"),
                        crop.index("fun publish(): Boolean = source.publishAtBoundary"))
        self.assertLess(crop.index("fun publish(): Boolean = source.publishAtBoundary"),
                        crop.index("if (published) onPublished()"))
        self.assertIn("requestIsCurrent = { handoffRequest.ownsRollingCut(rollingCut, outputVersion) }", cut)
        self.assertIn("caller?.isActive != false && requestIsCurrent()", crop)
        self.assertIn("playbackWork.prepareRetainedCameraCapture(it, capture, releaseGroup)", live)
        replay = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private suspend fun acquireLocalCompositionWindow(", 1)[0]
        self.assertIn("prepareRetainedCameraCapture(it, capture, releaseGroup)", replay)
        self.assertLess(crop.index("if (published) onPublished()"), crop.index("return published"))
        self.assertLess(cut.index("submittedDescriptor() !== replacement"),
                        cut.index("playbackWork.beginRollingRefreshRetirement(captureTicket)"))
        self.assertIn("correlation.awaitTimedSubmissionAfter(latch, generation)", cut)
        self.assertIn("!ownsRetainedLive()", cut)
        self.assertIn("submittedAtlas = replacement", cut)
        self.assertNotIn("replaceRollingAtlas(", cut)

    def test_local_rolling_publication_uses_the_checked_window_and_one_prepared_source(self):
        sender = contents("app/src/main/java/app/grandvisor/AppState.kt")
        replay = sender.split("private fun startRollingArchiveSingleDecoderComposition(", 1)[1].split(
            "private suspend fun acquireLocalCompositionWindow(", 1)[0]
        acquire = sender.split("private suspend fun acquireLocalCompositionWindow(", 1)[1].split(
            "private fun startRealF1DashCapture(", 1)[0]
        self.assertIn("if (window?.publicationVersion == version)", acquire)
        self.assertLess(acquire.index("acquired = window"), acquire.index("inspect(window)"))
        self.assertIn("acquired?.zero()", acquire)
        self.assertIn("acquireLocalRollingPublication(requireNotNull(outputVersion), rollingGeometry", replay)
        live = sender.split("private fun startRealF1DashCapture(", 1)[1].split("private fun ", 1)[0]
        self.assertIn("acquireLocalRollingPublication(requireNotNull(latestOutputVersion), rollingGeometry", live)
        self.assertNotIn("ProtectedHevcSceneGeometry.fromWindow(", live)
        self.assertIn("val outputVersion = requireNotNull(window.publicationVersion)", replay)
        self.assertIn("rollingPublication.published(outputVersion, lastSnapshot?.outputTiming)", replay)
        self.assertLess(replay.index("request.planRollingCut(outputVersion,"), replay.index("installPreparedProtectedPlayback("))
        self.assertIn("stageRollingRevision(descriptor.sourceRevision, rollingCut, outputVersion)", sender)
        player = contents("app/src/main/java/app/grandvisor/FeedPlayer.kt")
        live_swap = player.split("internal suspend fun replaceRollingAtlas(", 1)[1].split(
            "internal suspend fun publishProtectedComposedOutput(", 1)[0]
        self.assertIn("if (planPosition != null && preflight == null)", live_swap)
        self.assertLess(live_swap.index("planPosition(target, offset, duration)"),
                        live_swap.index("installPreparedProtectedPlayback("))
        self.assertNotIn("ProtectedHevcComposedDashPackageBuilder.build(", replay)
        self.assertEqual(1, replay.count("host.feed.prepareProtectedComposedPlayback("))
        preflight = replay.split("releaseSources =", 1)[0]
        self.assertEqual(2, preflight.count("ProtectedHevcSceneGeometry.fromWindow("))
        self.assertIn("replaceHost = { (window, scene) ->", replay)
        prepared = replay.split("beforeRelease={ (window) ->", 1)[1]
        self.assertLess(prepared.index("prepareProtectedComposedPlayback("), prepared.index("preflightPassed = true"))
        startup = contents("app/src/main/java/app/grandvisor/tiled/ArchiveCompositionStartup.kt")
        self.assertLess(startup.index("beforeRelease(prepared)"), startup.index("releaseSources()"))

    def test_build896_tv_admission_transport_and_generation_fences(self):
        base = "app/src/main/java/app/grandvisor/"
        capture = contents(base + "tiled/F1HlsFeedCapture.kt")
        publisher = contents(base + "cast/CastTimingPublisher.kt")
        receiver = contents(base + "cast/CastTimingReceiver.kt")
        app = contents(base + "AppState.kt")
        workflow = contents(".github/workflows/android-debug-apk.yml")
        android = contents("app/src/androidTest/java/app/grandvisor/tiled/ArchitectureGBAndroidTest.kt")
        self.assertIn("verifyBuild896TvAdmission(input, expected)", android)
        self.assertIn("NativeStitchingEngine.open(budget).use", android)
        foundation = contents("app/src/test/java/app/grandvisor/NativeStitchingFoundationTest.kt")
        engine = contents("native/architecture-g/src/engine.rs")
        vectors = [
            (5474084, 7002945, 621977600, 150994944, 303428224),
            (5226177, 6258463, 651563008, 150994944, 321931440),
            (5591105, 6324612, 619515904, 150994944, 268680776),
            (5221449, 6295460, 672854016, 150994944, 323391488),
        ]
        def observed(source):
            return [tuple(map(int, row)) for row in re.findall(
                r"longArrayOf\((\d+),\s*(\d+),\s*(\d+),\s*(\d+),\s*(\d+)\)", source)]
        android_admission = android.split("private fun verifyBuild896TvAdmission(", 1)[1].split(
            "private fun verifyCompactTransfer(", 1)[0]
        host_admission = foundation.split(
            "fun build896TvForegroundAtlasAdmissionKeepsNativeAndJavaReserves()", 1)[1].split("@Test", 1)[0]
        rust_admission = engine.split(
            "fn build896_tv_exact_native_budget_accepts_workspace_but_not_one_byte_less()", 1)[1].split("#[test]", 1)[0]
        self.assertEqual(observed(android_admission), vectors)
        self.assertEqual(observed(host_admission), vectors)
        self.assertEqual([tuple(map(int, row)) for row in re.findall(
            r"\((\d+),\s*(\d+)\)", rust_admission)], [v[:2] for v in vectors])
        self.assertIn("val retirement = ArchiveRetirementSteps(error)", capture)
        self.assertLess(publisher.index("else output.flatMap(TimingMessageChunks::split)"),
                        publisher.index("publicationEpoch.commit(epoch)"))
        encoded=publisher.split("val packets = withContext(Dispatchers.Default)",1)[1].split("publicationEpoch.commit(epoch)",1)[0]
        self.assertIn("output.onEach(TimingMessageChunks::validateLocal)",encoded)
        self.assertIn("currentEpoch()!=epoch || refreshSerial!=refresh",encoded)
        self.assertIn("requestFullRefresh()",encoded)
        self.assertLess(receiver.index("val next = decodedFrame ?: CastTimingProtocol.decodeFrame"),
                        receiver.index("if (epoch != null) clockEpoch = epoch"))
        self.assertIn("watchLocalLoad(id)", app)
        self.assertIn("googlePendingControls.take(googleLoadId, true)", app)
        self.assertIn("tools/validate_baked_rust_ts.py", workflow)
        self.assertIn("PITWALL_BAKED_TS_FIXTURE_DIR", workflow)

    def test_every_candidate_junit_requirement_has_a_selected_class(self):
        from fnmatch import fnmatchcase
        workflow = contents(".github/workflows/grandvisor-candidate.yml")
        selection, check = workflow.split(":app:testDebugUnitTest",1)[1].split("<<'PYTEST'",1)
        patterns = re.findall(r"--tests '([^']+)'",selection)
        required = set(re.findall(r'^ +"(\w+)",',check.split("PYTEST",1)[0],re.M))
        self.assertIn("cycleSnapshotSeparatesPendingGraphicsFromFailedRelease",required)
        self.assertIn("avcHeadersRejectIncompatibleInputsWithoutExposingMediaOrApprovingSamples",required)
        # Gradle selects classes. One Kotlin file can contain differently
        # named test classes, and a selected sibling cannot cover another.
        for path in (ROOT/"app/src/test").rglob("*.kt"):
            source = path.read_text()
            classes = list(re.finditer(r"^(?:(?:internal|public|private|open) +)*class +(\w+)\b", source, re.M))
            for index, cls in enumerate(classes):
                if any(fnmatchcase(cls[1], p) for p in patterns):
                    end = classes[index + 1].start() if index + 1 < len(classes) else len(source)
                    required.difference_update(re.findall(
                        r"@(?:org\.junit\.)?Test\b(?:\([^)]*\))?\s+"
                        r"(?:@Config\([^)]*\)\s+)?fun\s+(\w+)\(", source[cls.end():end]))
        self.assertEqual(set(),required,"Required tests outside the candidate Gradle filters")

    def test_candidate_acceptance_requires_both_emulator_routes(self):
        workflow = contents(".github/workflows/grandvisor-candidate.yml")
        native, remaining = workflow.split("\n  candidate:", 1)
        candidate, remaining = remaining.split("\n  signed-smoke-pair:", 1)
        acceptance, remaining = remaining.split("\n  a4-emulator:", 1)
        matrix, smoke = remaining.split("\n  signed-smoke:", 1)
        self.assertIn("needs: [candidate-native]", candidate)
        self.assertIn("pattern: candidate-jni-*", candidate)
        self.assertIn('test -s "$RUNNER_TEMP/grandvisor-jni/$abi/libpitwall_g0.so"', candidate)
        for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
            self.assertIn("abi: "+abi+",", native)
        self.assertIn("cargo +1.91.1 test --locked --lib", native)
        self.assertIn("cargo +1.91.1 clippy --locked --lib -- -D warnings", native)
        self.assertNotIn("APK_SIGNING_", native)
        self.assertNotIn("needs:", matrix)
        self.assertIn("needs: [candidate]", smoke)
        self.assertIn("needs: [signed-smoke, a4-emulator]", acceptance)
        self.assertIn("scripts/a4_candidate_smoke.py --pair", acceptance)
        self.assertNotIn("always()", acceptance)
        self.assertIn("actions/upload-artifact@", candidate)
        self.assertIn("APK_SIGNING_KEYSTORE_BASE64", candidate)
        self.assertNotIn("APK_SIGNING_", matrix)
        self.assertNotIn("continue-on-error: true", workflow)
        self.assertNotIn("always()", candidate)
        for target in ("phone31", "tv31-lowram", "tv31-standard"):
            self.assertIn("device: "+target+",", matrix)
            self.assertIn("device: "+target+",", smoke)
        self.assertIn("script: bash scripts/run_rendernode_instrumentation.sh a4", matrix)
        self.assertIn("script: python3 scripts/a4_candidate_smoke.py", smoke)

    def test_mandatory_instrumentation_footer_matches_each_junit_class(self):
        runner = contents("scripts/run_rendernode_instrumentation.sh")
        classes = re.findall(
            r"^\s+(app\.grandvisor\.[\w.]+)\s+\\\s*\n\s+'OK \((\d+) (tests?)\)'",
            runner, re.MULTILINE)
        self.assertIn("app.grandvisor.tiled.MinifiedNativeRuntimeAndroidTest", runner)
        self.assertIn("MINIFIED_NATIVE_RUNTIME_OK", runner)
        from emulator_shards import expected_gates
        inventory = expected_gates("full", True)
        counts = {}
        for entry in inventory:
            name, _, _, footer = entry.split("|")
            count, noun = re.fullmatch(r"OK \((\d+) (tests?)\)", footer).groups()
            counts[name] = (count, noun)
        # Plan J has a dedicated feed-indexed exact-source matrix instead of
        # duplicating it in each legacy G0 shard. Verify the actual runner.
        matrix=contents("scripts/run_plan_j_playback_matrix.sh")
        self.assertIn("app.grandvisor.PlanJPlaybackMatrixAndroidTest",matrix)
        self.assertIn("verify_plan_j_playback",matrix)
        release_gate=contents("scripts/plan_j_release_gate.py")
        self.assertIn('verify_named_case(text,"app.grandvisor.PlanJPlaybackMatrixAndroidTest"',release_gate)
        self.assertIn('"oneDecoderSurvivesEveryProfileAndScope","Plan J playback instrumentation"',release_gate)
        self.assertIn('parse_statuses(text)==[(class_name,method,"0")]',release_gate)
        self.assertIn(r"^OK \(1 test\)",release_gate)
        self.assertIn("INSTRUMENTATION_ABORTED",release_gate)
        self.assertIn("plan_j_playback_coverage.py",matrix)
        self.assertIn("plan_j_playback_matrix:",contents(".github/workflows/android-debug-apk.yml"))
        counts["PlanJPlaybackMatrixAndroidTest"]=("1","test")
        counts["A1ComposedRelayoutAndroidTest"]=("1","test")
        a4 = runner.split('if [[ "$mode" == a4 ]]; then', 1)[1].split("  finish_gates", 1)[0]
        avc = re.findall(r"run_extra_integration_gate app\.grandvisor\.tiled\.AvcTemporalDecoderAndroidTest 'OK \((\d+) tests\)'", a4)
        self.assertEqual(len(avc), 1)
        self.assertIn("@Test fun directPlaneCropStrideAndOwnership()", contents(
            "app/src/androidTest/java/app/grandvisor/tiled/AvcTemporalDecoderAndroidTest.kt"))
        self.assertIn('python3 scripts/a4_avc_temporal.py --android-assets "$GRANDVISOR_HEVC_TILE_FIXTURE_DIR"',
                      contents(".github/workflows/grandvisor-candidate.yml"))
        counts["AvcTemporalDecoderAndroidTest"]=(avc[0],"tests")
        phased = re.findall(
            r"run_extra_integration_gate app\.grandvisor\.tiled\.AvcPhasedTransportAndroidTest 'OK \((\d+) test\)'", a4)
        self.assertEqual(len(phased), 1)
        counts["AvcPhasedTransportAndroidTest"] = (phased[0], "test")
        self.assertIn('if [[ "${PITWALL_TEST_PROFILE:-}" == tv31-* ]]; then\n'
                      "    run_tv_multiview_gate", a4)
        self.assertIn("run_tv_multiview_gate() {\n"
                      "  run_extra_integration_gate app.grandvisor.TvMultiviewNavigationAndroidTest 'OK (1 test)'",
                      runner)
        counts["TvMultiviewNavigationAndroidTest"] = ("1", "test")
        # The exact phone candidate has its own named-case inventory.
        phone_manifest=contents("scripts/plan_v_phone_instrumentation_manifest.json")
        self.assertIn("app.grandvisor.Media3TimelinePreflightAndroidTest#realAndroidSamePlayerTimelineLeaseTransfersWithoutRepreparing",phone_manifest)
        self.assertIn("app.grandvisor.Media3TimelinePreflightAndroidTest#actualRollingDashWindowReanchorsTheReceiverWithoutStartingADecoder",phone_manifest)
        counts["Media3TimelinePreflightAndroidTest"]=("2","tests")
        self.assertIn("app.grandvisor.PlanA25RustStreamAndroidTest#rustRangeRecoveryFeedsIdenticalSeekableAndroidSamples",phone_manifest)
        counts["PlanA25RustStreamAndroidTest"]=("1","test")
        self.assertIn("app.grandvisor.CampaignButtonsAndroidTest#fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback",phone_manifest)
        self.assertEqual(1, a4.count("run_extra_integration_gate app.grandvisor.CampaignButtonsAndroidTest 'OK (1 test)'"))
        self.assertIn('"app.grandvisor.CampaignButtonsAndroidTest": {"fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback"}', runner)
        self.assertIn('verify(Path(output).read_text(), [name + "#" + method for method in methods])', runner)
        counts["CampaignButtonsAndroidTest"]=("1","test")
        self.assertIn('"$device" == phone && "$n" == 5',matrix)
        self.assertIn('"$device" == tv && "$n" == 4',matrix)
        self.assertIn("app.grandvisor.A1ComposedRelayoutAndroidTest#fiveToOneKeepsMapAndTowerAndRestoresCorrectDirectPicture",matrix)
        self.assertIn("verify_a1_relayout",matrix)
        # Include single-line/helper-driven gates; all AndroidTest classes
        # must appear in the actual full mandatory inventory.
        actual = {p.stem for p in (ROOT / "app/src/androidTest/java").rglob("*Test.kt")}
        self.assertEqual(set(counts), actual)
        by_name = {name.rsplit(".",1)[-1]: (name, count, noun) for name,count,noun in classes}
        for p in (ROOT / "app/src/androidTest/java").rglob("*Test.kt"):
            package = re.search(r"^package ([\w.]+)", p.read_text(), re.M).group(1)
            count,noun = counts[p.stem]
            by_name[p.stem] = (package + "." + p.stem, count, noun)
        classes = list(by_name.values())
        self.assertIn("app.grandvisor.OverlaySpriteRendererAndroidTest", {name for name, _, _ in classes})
        self.assertIn("app.grandvisor.OverlayProductionComparisonAndroidTest", {name for name, _, _ in classes})
        self.assertIn("app.grandvisor.scene.SceneAsyncTextureLatchAndroidTest", {name for name, _, _ in classes})
        for name, count, noun in classes:
            with self.subTest(class_name=name):
                source = contents("app/src/androidTest/java/" + name.replace(".", "/") + ".kt")
                test_count = len(re.findall(r"^\s*@(?:org\.junit\.)?Test\b", source, re.MULTILINE))
                self.assertGreater(test_count, 0)
                self.assertEqual(int(count), test_count)
                self.assertEqual(noun, "test" if test_count == 1 else "tests")

if __name__ == "__main__":
    unittest.main()
