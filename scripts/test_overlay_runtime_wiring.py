"""Source binding smoke checks. They complement Kotlin tests, not device validation."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/java/app/grandvisor"

def source(relative):
    return (APP / relative).read_text(encoding="utf-8")

class LiveOverlayWiringTest(unittest.TestCase):
    def test_default_phone_canvas_consumes_native_pose_before_sampling(self):
        track = source("TrackMap.kt")
        block = track.split("val pose = rustPose?.takeIf",1)[1].split("if (movingCars != null)",1)[0]
        self.assertIn("markerScene == null && rendererMode == OverlayRendererMode.COMPOSE",block)
        self.assertIn("dispatchMapPose<List<OverlayMotionCar>>",block)
        self.assertLess(block.index("motion?.drawNativePose"),block.index("motion?.carsAt"))
        self.assertEqual(2,block.count("presentMarker(car, Offset(x,y))"))
        self.assertNotIn("smoothDot",block.split("reference =")[0])
        self.assertNotIn("fit.map",block.split("reference =")[0])

    def test_retained_map_pose_uses_one_fused_compact_sample_route(self):
        track=source("TrackMap.kt")
        frame=track.split("val moving=dispatchMapPose<List<OverlayMotionCar>>(",1)[1].split("if (moving != null)",1)[0]
        self.assertEqual(1,frame.count("motion?.drawNativePose"))
        self.assertEqual(1,frame.count("motion?.carsAt(mediaTime)"))
        self.assertEqual(1,frame.count("rustPose.draw("))
        self.assertIn("reference={ cars ->",frame)
        dispatcher=source("MapPoseDispatch.kt")
        self.assertLess(dispatcher.index("return@renderStage submitted"),dispatcher.index('"GV.A31.MapSample",sample'))
        self.assertLess(dispatcher.index('"GV.A31.MapPacketAttempt") { packet(cars) }'),dispatcher.index("reference(cars)"))
        self.assertLess(dispatcher.index("return@renderStage cars"),dispatcher.index("reference(cars)"))
        self.assertLess(frame.index("motion?.drawNativePose"),frame.index("motion?.carsAt(mediaTime)"))
        self.assertIn("drawSampler.drawForNativePose(at,candidate,epoch,lag,present)",track)
        sampler=source("OverlayPositionSampler.kt")
        fused=sampler.split("internal fun drawForNativePose",1)[1].split("fun sample(atMs: Long)",1)[0]
        self.assertIn("batch.sampleMapPose",fused)
        self.assertIn("candidate.drawFused",fused)
        self.assertIn("private var fusedSlots:IntArray?=null",sampler)
        self.assertNotIn(".retired(index)",fused)
        native=sampler.split("fun sampleMapPose(now:",1)[1].split("private var closed",1)[0]
        self.assertLess(native.index("if (!poseEligibilityValid)"),native.index("if (retired(index))"))
        self.assertIn("poseEligibilityValid=false",native)
        self.assertIn("nativePoseRequested = app.rustMapPoseEnabled || retainedReplayPose",track)
        candidate=source("NativeMapPoseCandidate.kt")
        fused_candidate=candidate.split("fun drawFused",1)[1].split("fun qualityTraceControl",1)[0]
        self.assertNotIn("retainedMapPoseFrame",fused_candidate)
        self.assertIn("last_frame_kotlin_pose_packets=0",candidate)
        bridge=(ROOT/"app/src/main/java/app/grandvisor/tiled/NativeHotPath.java").read_text()
        self.assertIn("nativeSampleBoundMapPose",bridge)
        jni=(ROOT/"native/architecture-g/src/jni_bridge.rs").read_text()
        self.assertIn("Input{slot,active:eligible[i]!=0,x,y}",jni)

    def test_structural_circuit_projection_retains_single_path(self):
        track=source("TrackMap.kt").split("internal fun TrackDrawingContent",1)[1]
        block=track.split("val path = remember(fit, nativeGeometry)",1)[1].split("val measurer",1)[0]
        self.assertIn("nativeGeometry?.projectOutline(fit.nativeProjection())",block)
        self.assertIn("if(projected != null)",block)
        self.assertIn("else fit.map(o[i], o[i+1])",block)
        self.assertIn("close()",block)
        self.assertIn("kotlin_vertex_projection=0",source("NativeCircuitProjection.kt"))

    def test_tower_rank_cache_owned_by_native_generation(self):
        sampler=source("OverlayTowerSampler.kt")
        block=sampler.split("fun retainedOrder(",1)[1].split("fun orderedIndex",1)[0]
        self.assertIn("owner.order(slots,positions,rows.size,order)",block)
        self.assertNotIn("retainedOrderState",sampler)
        self.assertIn("kotlin_rank_state_words=0",block)
        self.assertIn("orderOwner?.close()",block)

    def test_live_tower_uses_cached_sampler_and_native_rows(self):
        laptop = source("Laptop.kt")
        self.assertIn("var sampler = OverlayTowerSampler(currentTiming", laptop)
        # A live snapshot is a data revision, not a new playback owner.
        tower = laptop.split("private fun TimingTower(app:", 1)[1].split(
            "internal fun TimingTowerContents(", 1)[0]
        self.assertIn("timingOverlayKey(app.timingOverlayOwner, timing", tower)
        self.assertIn("remember(app, sessionOwner)", tower)
        self.assertIn("LaunchedEffect(app, sessionOwner, nativeRequested,nativeTowerOrderCandidate,sharedHudClock,app.settings.speedUnit,timing.isRace,sampleInterval)", tower)
        # Only a local TV can slow the sampling cadence for remote input.
        # Cast receivers, baked outputs and phones keep the session interval.
        self.assertIn(
            "delay(if (app.isTv && bakedTree == null && !app.castPlaybackHandedOff && !app.castingActive) "
            "app.tvHudPacing.towerMs(sampleInterval, System.nanoTime(), "
            "app.constrainedTv && (app.mapMode != MapMode.OFF || app.tiles.size > 1)) else sampleInterval)",
            " ".join(tower.split()),
        )
        self.assertIn("currentTiming === source", tower)
        self.assertNotIn("if (timing.live || timing.radioBase.isEmpty()) timing", tower)
        self.assertNotIn("LaunchedEffect(app, sessionOwner, timing.laps", tower)
        self.assertIn("rememberUpdatedState(timing)", laptop)
        self.assertIn("val refreshed = !sampler.updateSource(source)", laptop)
        self.assertIn("sampler.close()",tower)
        self.assertIn("sampler = OverlayTowerSampler(source, probe, nativeRequested, nativeTowerOrderCandidate)", laptop)
        self.assertIn("finally { sampler.close() }",tower)
        self.assertIn("if(raw===previousRaw && source.drivers===previousDrivers)", laptop)
        self.assertIn("sampler.sample(now, speeds)", laptop)
        self.assertRegex(laptop, r"TimingTowerContents\(timing\.drivers,\s*timing\.isRace,\s*visible\.rows")
        self.assertIn("publishedDrawClock = mediaDrawClock", laptop)
        self.assertIn("TvTowerRow(drivers[number]", laptop)
        row = source("TvTowerRow.kt")
        self.assertIn("remember(number, driver?.tla, state.position, state.positionChange, state.retired, state.stopped,", row)
        self.assertIn("kmh, gear, speedUnit, sectorsForDraw, showPitInLast)", row)
        self.assertIn("mutableStateOf(preparedText, referentialEqualityPolicy())", row)
        self.assertIn("value = preparedText", row)
        self.assertIn("remember(state.sectors, state.lapSectors)", row)
        self.assertNotIn("remember(number, driver?.tla, state, tyre, kmh, gear, speedUnit)", row)

    def test_cast_and_external_display_guard_map_actions(self):
        external=source("cast/local/ExternalDisplayController.kt")
        self.assertRegex(external, r"CastDriverSelectionPolicy\.allowed\(action,\s*app\.settings\.mapDriverSelection,\s*app\.mapMode\)")
        self.assertRegex(external, r"action\s*==\s*CastDriverSelectionPolicy\.PIT")
        self.assertNotIn("{ number, pit ->",external)
        receiver=source("cast/local/PitwallReceiverActivity.kt")
        self.assertIn('{ number, action ->',receiver)
        self.assertIn('put("action",action)',receiver)

    def test_external_timing_worker_mounts_only_for_enabled_overlays(self):
        external = source("cast/local/ExternalDisplayController.kt")
        canvas, overlays = external.split("private fun ExternalTimingOverlays", 1)
        self.assertIn("PlaybackVideoCanvas(app, width, height, viewerOutput = video)", canvas)
        self.assertNotIn("CastTimingPublisher(", canvas)
        self.assertRegex(canvas, r"if \(app\.mapMode != MapMode\.OFF \|\| app\.towerOpen \|\| "
                                 r"app\.settings\.activeOvertakeOptions\.enabled\)\s*\{\s*ExternalTimingOverlays\(")
        self.assertIn('state.acceptLocal(publisher.localMessages("presentation"), "presentation")', overlays)
        self.assertIn("finally { publisher.close() }", overlays)

    def test_tower_anchors_classification_slots_for_every_android_renderer(self):
        tower=source("Laptop.kt")
        self.assertIn("items(count = rows.size, key = { it })",tower)
        self.assertNotIn("items(rows, key = { it.first })",tower)
        self.assertIn("if (item.key != item.index) continue",tower)
        self.assertIn("if(item.key!=item.index)continue",tower)
        self.assertRegex(source("cast/CastTimingLayer.kt"),
                         r"TimingTowerContents\(timing\.drivers,\s*timing\.isRace,\s*visibleTable\.rows")

    def test_receiver_raw_roles_and_tower_worker_are_bound_to_actual_painters(self):
        receiver=source("cast/CastTimingLayer.kt")
        track=source("TrackMap.kt")
        row=source("TvTowerRow.kt")
        self.assertNotIn("CAST_RAW_NOT_ADMITTED",receiver)
        self.assertIn('receiverRawReason(vector,"tower")',receiver)
        self.assertEqual(receiver.count('receiverRawReason(vector,"map")'),2)
        self.assertIn("snapshotFlow{latest.value}.conflate().collect",receiver)
        self.assertIn("val result=withContext(Dispatchers.Default)",receiver)
        self.assertIn("PreparedReceiverTower(next,text)",receiver)
        self.assertIn("preparedText=prepared?.text.orEmpty()",receiver)
        self.assertIn("visibleTable.rows, f.header, visibleTable.tyres, visibleTable.speeds",receiver)
        self.assertNotIn("EDGE_HOST_NOT_ADMITTED",track)
        self.assertIn('PlanJEmbeddedHwui("map",planJ,"HWUI_MAP","edge painter=',track)
        self.assertIn("remote.up(number,event.nativeKeyEvent.isCanceled)",row)

    def test_tv_hit_sampling_is_worker_owned_and_remote_keys_are_not_compose_state(self):
        track=source("TrackMap.kt")
        self.assertIn("snapshotFlow{metadata.value}.conflate().collect",track)
        worker = track.split("private fun rememberTvMapHitCars(", 1)[1].split("return cars", 1)[0]
        self.assertRegex(worker, r"withContext\(Dispatchers.Default\)\s*\{\s*timing.sharedSamples.cars.read\([^{}]+\)\s*\{\s*sampler.sample\(clock\)")
        self.assertIn("app.hudClockEpoch == epoch && app.timing === timing", worker)
        self.assertIn("currentTimingOverlayKey(app.timingOverlayOwner, app.timing) == session", worker)
        self.assertIn("NonCancellable + Dispatchers.Default) { acquired?.close() }", worker)
        self.assertIn('rememberTvMapHitCars(app,timing,metadata,"tv-track-hit-position")',track)
        self.assertIn('rememberTvMapHitCars(app,timing,metadata,"tv-edge-hit-position")',track)
        self.assertIn("CarTargets(app, project(cars.value))",track)
        self.assertEqual(track.count("TvMapCarTargets(app, tvHitCars, project)"),2)
        self.assertIn("positions.value.getOrNull(index)?.takeIf { it.first == number }?.second",track)
        self.assertIn("remote.down(event.nativeKeyEvent.isLongPress)",track)
        self.assertNotIn("var remotePressed by remember",track)

    def test_map_animation_is_draw_phase_and_flags_are_not_recorded_every_frame(self):
        track = source("TrackMap.kt")
        self.assertEqual(track.count("rememberOverlayFlagPulse(flags.track.ending)"), 2)
        self.assertEqual(track.count("val alpha = pulse.value"), 2)
        self.assertNotIn("rememberInfiniteTransition(label = \"flags\")", track)
        self.assertNotIn("pulse, caption, stop?.number", track)
        self.assertIn('OverlayPerformanceProbe("track-flag-pulse-draw")', track)
        self.assertIn('OverlayPerformanceProbe("edge-flag-pulse-draw")', track)
        # Both real map variants now use the allocation-bounded draw-only cursor.
        # UI hit targets and Cast sender must continue publishing immutable snapshots.
        self.assertEqual(track.count("OverlayMotionSource(drawClock"), 2)
        self.assertEqual(track.count("hitSampler?.cachedSnapshot(at)?:drawSampler.sampleForDraw(at)"), 2)
        self.assertEqual(track.count("sampler.sample(now,drawSampler)"), 2)
        self.assertEqual(track.count("timingOverlayKey(app.timingOverlayOwner, timing, timing.radioBase,"), 2)
        self.assertEqual(track.count("rememberOverlayDrawClock(motionOwner,"), 2)
        self.assertNotIn("rememberOverlayDrawClock(timing,", track)
        self.assertEqual(track.count("val drawSampler = remember(timing, app.settings.nativeRustStitching)"), 2)
        # Circuit draws both the smoothed dot and continuous label from the
        # same draw-phase media timestamp; the edge ribbon keeps its own path.
        self.assertNotIn("it.carsAt(it.positionMs.value)", track)
        self.assertIn("val mediaTime = motion?.positionMs?.value ?: now", track)
        self.assertIn("it.carsAt(mediaTime)", track)
        self.assertRegex(track, r"val epoch=sharedClock\?\.epoch\?\.value\?:0L\s+dotMotion\.beginFrame\(mediaTime,epoch\)")
        self.assertIn("drawNativePose?.invoke(mediaTime,rustPose,epoch,maxLag)",track)
        self.assertIn("val epoch = sharedClock?.epoch?.value ?: 0L", track)
        self.assertIn("pendingMotion.beginFrame(mediaTime,epoch)", track)
        self.assertNotIn("exteriorLabels.beginFrame(mediaTime)", track)
        self.assertNotIn("exteriorLabels.block(", track)
        self.assertIn("smoothDot(car.number, fit.map(car.x, car.y))", track)
        labels = source("CircuitLabels.kt")
        geometry = "".join(labels.split())
        self.assertIn("paint(x-diagonalX-labelWidth,y-diagonalY-labelHeight+underlineInset,labelWidth,labelHeight)", geometry)
        self.assertIn("withPlacement(x,y){left,top,w,h->returnLabelCell(left,top,w,h)}", geometry)
        self.assertIn("valdiagonalLength=kotlin.math.hypot(diagonalX,diagonalY)", geometry)
        self.assertNotIn("angleDelta", labels)
        self.assertNotIn("val candidates", labels)
        self.assertIn("val dx = -cells.diagonalX; val dy = -cells.diagonalY", track)
        self.assertNotIn("safeFallbackCells", labels)
        self.assertIn("touches(outline[j]", labels)
        self.assertNotIn("predictedX", labels)
        self.assertNotIn("searchRow", labels)
        draw = "".join(track.split())
        self.assertIn("exteriorLabels.withPlacement(p.x,p.y){left,top,w,h->", draw)
        self.assertNotIn("exteriorLabels.place(number,p.x,p.y)", draw)
        self.assertIn("valunderlineY=top+h-exteriorLabels.underlineInset", draw)
        self.assertIn("valat=Offset(left,underlineY-label.size.height-textPadding)", draw)
        self.assertIn("val distance = cells.diagonalLength", track)
        self.assertIn("drawLine(Color.White, point + Offset(dx * radius / distance, dy * radius / distance),", track)
        self.assertIn("drawLine(color, left, right", track)
        motion = source("OverlayRetainedDrawing.kt")
        self.assertIn("val carsAt: (Long) -> List<OverlayMotionCar>", motion)
        self.assertIn("sampler::sample", source("cast/CastTimingLayer.kt"))
        receiver = source("cast/ReceiverMotionSampler.kt")
        self.assertIn("NativeHotPath.interpolateMotion", receiver)
        self.assertIn("source.writeAt(steps,target)", receiver)
        self.assertIn("return cars", receiver)
        self.assertIn("internal interface OverlayMotionCar", track)
        sampler = source("OverlayPositionSampler.kt")
        self.assertIn("fun sampleForDraw(atMs: Long)", sampler)
        self.assertIn("private val drawCars = ArrayList<OverlayDrawCar>(entries.size)", sampler)
        self.assertIn("fun sample(atMs: Long): List<Car>", sampler)
        self.assertIn("updateForDraw(movingCars, timing.geometry)", track)

    def test_edge_backends_share_geometry_and_keep_receiver_selection(self):
        edge = source("TrackMap.kt").split("internal fun EdgeDrawingContent(", 1)[1].split("internal class RetainedEdgeMarkerScene(", 1)[0]
        self.assertEqual(edge.count("foreground(mediaTime,"), 2)
        self.assertEqual(edge.count("movingProjection.updateForDraw(movingCars, timing.geometry)"), 1)
        self.assertIn("OverlayMarkerHost(rendererMode, Modifier.fillMaxSize(), source,", edge)
        self.assertIn('role=if(completeRaw)"edge-full-raw" else "edge",rawRequired=completeRaw', edge)
        self.assertIn("if (targets != null) targets", edge)
        self.assertIn("RetainedEdgeMarkerScene", edge)
        receiver = source("cast/CastTimingLayer.kt")
        self.assertIn("motion = motion, nativeRequested = nativeRequested, rendererMode = rendererMode", receiver)

    def test_all_map_modes_and_tower_use_panel_level_renderer(self):
        pit = source("PitCircle.kt")
        self.assertIn('OverlayMarkerHost(rendererMode, layer, source, role = "pit")', pit)
        self.assertIn("Box(Modifier.fillMaxSize().graphicsLayer(alpha = opacity))", pit)
        self.assertIn("pitLabelBox(color, box, name, gap, mine)", pit)
        self.assertIn("PitSpriteCache", pit)
        tower = source("Laptop.kt").split("internal fun TimingTowerContents(", 1)[1].split("private val TOWER_WIND_DIRECTIONS", 1)[0]
        self.assertEqual(tower.count("OverlayMarkerHost("), 2)
        self.assertIn("alternate && !rawComplete && cache!=null", tower)
        self.assertIn('role="tower-full-raw",rawRequired=true', tower)
        self.assertIn("if(capture!=null && cache!=null)", tower)
        self.assertIn('role = "tower"', tower)
        self.assertIn('role = if(completeRaw)"track-full-raw" else "track"', source("TrackMap.kt"))
        self.assertIn("listState.layoutInfo.visibleItemsInfo", tower)
        self.assertIn("renderContent = !alternate", tower)
        row = source("TvTowerRow.kt")
        self.assertIn("!renderContent -> null", row)
        drawing_gate = "if (text == null) Modifier else towerRowDrawing("
        self.assertLess(row.index(".semantics { contentDescription = summary }"), row.index(drawing_gate))
        self.assertEqual(row.count("drawTowerRegion(canvas,"), 2)
        self.assertIn("val towerFontScale = density.fontScale", row)
        self.assertIn("unit, towerFontScale, driver, state, tyre, highlight, content,paintPart)", row)
        self.assertIn("identityEnd,telemetryEnd,paintPart=-1", row)
        self.assertIn("telemetryEnd,baseEnd,paintPart=-1", row)
        self.assertIn("basePart:Int=-1", row)
        self.assertIn("if(!fine) appendRegion(0,-1,base", row)
        renderer = source("OverlaySpriteRenderer.kt")
        self.assertIn("frameAssets.size <= 128 && bytes <= OVERLAY_SPRITE_BYTE_BUDGET", renderer)
        self.assertIn("mailbox.close()", renderer)
        self.assertIn("fun transform(canvas: AndroidCanvas)", renderer)
        self.assertIn("transform(canvas)", renderer)
        self.assertLess(renderer.index("canvas.clipRect"), renderer.index("canvas.drawRenderNode"))

    def test_live_replay_prefix_and_parse_do_not_hold_shared_monitor(self):
        connection = source("LiveConnection.kt")
        feed = source("LiveFeed.kt")
        listen = connection.split("suspend fun listen(", 1)[1].split("fun unlisten(", 1)[0]
        self.assertIn("ReplayPrefixInputStream(FileInputStream(it), it.length())", listen)
        self.assertIn("subscribers.putIfAbsent(listener, subscriber)", listen)
        self.assertIn("for (entry in subscriber.queue.events)", listen)
        self.assertIn("queue.offer(LiveCatchupEvent.Data(message)", connection)
        self.assertIn("subscriber.queue.consumed(entry)", listen)
        self.assertIn("actor.inbox.call(0L)", listen)
        barrier = listen.split("registered = actor.inbox.call(0L)", 1)[1].split("} catch (_: LiveRecordingAdmissionException)", 1)[0]
        self.assertLess(barrier.index("writer?.flush()"), barrier.index("subscriber.owner = actor.owner"))
        self.assertIn("actor.owner != generation", barrier)
        self.assertNotIn("listener.on", barrier)
        self.assertNotIn("synchronized(this@LiveConnection)", listen)
        release = connection.split("private fun release()", 1)[1].split("private fun retireRecording()", 1)[0]
        self.assertIn("generation++", release)
        self.assertIn("job?.cancel()", release)
        self.assertIn("recordingLifetime.withLock", connection)
        self.assertLess(connection.index("worker.join()", connection.index("actor.inbox.finish()")), connection.index("retireRecording()", connection.index("actor.inbox.finish()")))
        self.assertIn("queue.close(IOException", connection)
        self.assertIn("val parseInput = synchronized(this)", feed)
        self.assertIn("parseInput?.let { input ->", feed)
        self.assertNotIn("@Synchronized\n    private fun snapshot()", feed)
        self.assertIn("withContext(NonCancellable + Dispatchers.IO)", feed)

    def test_reserved_tower_height_is_independent_and_persisted(self):
        app = source("AppState.kt")
        viewer = source("Viewer.kt")
        radio = source("Radio.kt")
        laptop = source("Laptop.kt")
        self.assertIn("app.updateTowerHeight(with(density) { value.dp.toPx() })", viewer)
        self.assertIn("placeReservedTower(plan.tower)", app)
        self.assertIn("reservedTowerHeightShare", app)
        self.assertIn("PREF_RESERVED_TOWER_HEIGHT", app)
        self.assertIn("app.updateTowerHeight(start.h + delta.y)", radio)
        self.assertIn("app.towerHeightRange(height)", laptop)
        height = app.split("fun updateTowerHeight(", 1)[1].split("internal fun towerWidthRange(", 1)[0]
        startup = height.split("else if (towerColumnActive || tvLandscapeLayout)", 1)[1].split("} else {", 1)[0]
        self.assertIn("Layouts.reservedTowerHeightShare(heightPx, canvasH, minimum) ?: return", startup)
        self.assertNotIn("updateTowerSize(", startup)
        store = app.split("fun storeTowerPanel()", 1)[1].split("/** Feed rectangles", 1)[0]
        self.assertIn("if (!(towerColumnActive || tvLandscapeLayout)", store)

    def test_track_resize_handle_owns_canvas_gesture_before_line_drag(self):
        viewer = source("Viewer.kt")
        track = source("TrackMap.kt")
        gestures = viewer.split("private fun Modifier.mapGestures(", 1)[1].split("private fun Glyph(", 1)[0]
        self.assertLess(gestures.index("trackControlAt(app, now, density, down.position)"),
                        gestures.index("mapLineTouched(app, now"))
        self.assertIn("val resizing = control == TrackControlHit.RESIZE", gestures)
        self.assertIn("event.changes.firstOrNull { it.id == down.id }", gestures)
        self.assertIn("app.arrangeMap(Offset.Zero, mapHandleScale(", gestures)
        self.assertIn("else event.calculateZoom()", gestures)
        self.assertIn("app.mapGrabbed = false", gestures)
        self.assertIn("app.storeMapPanel()", gestures)
        self.assertIn("mapControlCenter(panel.x + x, panel.y + y", track)

    def test_foreground_media_controls_pause_local_playback_without_cast_teardown(self):
        main = source("MainActivity.kt")
        app = source("AppState.kt")
        controls = source("ForegroundMediaControls.kt")
        self.assertIn('MediaSession(context, "PitwallPlayback")', controls)
        self.assertIn("KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE", controls)
        self.assertIn("ForegroundMediaPolicy.firstPress(event.action, event.repeatCount)", controls)
        self.assertIn("visible && interactive && hasFeeds && !remote", controls)
        self.assertIn("session.release()", controls)
        self.assertIn("mediaControls?.handleKey(event)", main)
        off = main.split("Intent.ACTION_SCREEN_OFF -> {", 1)[1].split("Intent.ACTION_SCREEN_ON -> {", 1)[0]
        self.assertIn("screenInteractive = false", off)
        self.assertIn("mediaControls?.refresh()", off)
        self.assertIn("app.pauseForBackground()", off)
        on = main.split("Intent.ACTION_SCREEN_ON -> {", 1)[1].split("}", 1)[0]
        self.assertNotIn("togglePlay", on)
        pause = app.split("fun pauseForBackground() {", 1)[1].split("    /** Moves a tile", 1)[0]
        self.assertLess(pause.index("if (retainForCast()"), pause.index("togglePlay()"))
        self.assertIn("if (radioPlaying != null) stopRadio()", pause)

    def test_real_clear_protected_and_cast_frame_attribution_with_bounded_draw_ribbon(self):
        timestamp = source("scene/SceneCodecTimestampCorrelation.kt")
        self.assertIn("earlyLatchPts = LongArray(CAPACITY)", timestamp)
        self.assertIn("lateMatchedLatches: Long", timestamp)
        self.assertIn("outstandingLatches: Int", timestamp)
        for scene in ("SingleDecoderSceneView.kt", "ProtectedDecoderSceneView.kt"):
            actual = source("scene/" + scene)
            self.assertIn("codecCorrelation?.onTextureLatched(", actual)
            self.assertIn("codecCorrelation?.onSwapSubmitted(", actual)
            self.assertIn("codecPtsMissingAtLatch=", actual)
            self.assertIn("codecPtsLateMatched=", actual)
            self.assertIn("codecPtsOutstanding=", actual)
        track = source("TrackMap.kt")
        self.assertNotIn("private fun at(f: Float): Pair<Offset, Offset>", track)
        projection = track.split("private inline fun corner(", 1)[1].split("fun path()", 1)[0]
        self.assertNotIn("Pair<", projection)
        self.assertIn("return result(p, if (rr > 0f) normal / rr else normal)", projection)
        self.assertIn("private inline fun project(f: Float, result: (Offset, Offset) -> Offset)", projection)
        self.assertEqual(4, projection.count("return corner("))
        self.assertIn("fun pointWithNormal(f: Float, out: Normal): Offset = project(f) { p, normal ->", projection)
        self.assertIn("out.inward = normal", projection)
        self.assertIn("val p = ribbon.pointWithNormal(f, markerNormal)", track)
        self.assertIn("val inward = markerNormal.inward", track)
        self.assertIn("movingProjection.updateForDraw(movingCars, timing.geometry)", track)

    def test_map_draw_phase_resolves_safety_leader_once_per_static_epoch(self):
        track = source("TrackMap.kt")
        self.assertEqual(track.count("val currentSafetyLeader = remember("), 2)
        self.assertEqual(track.count("leader ?: leaderAt(timing, now)"), 2)
        self.assertEqual(track.count("val safetyLeader = currentSafetyLeader"), 2)
        self.assertIn("if (first == null || position < minPosition)", track)
        tower = source("OverlayTowerSampler.kt")
        self.assertIn("previousRowsByNumber.clear()", tower)
        self.assertNotIn("previous?.rows?.any", tower)

    def test_scene_video_demand_preserves_last_frame_on_transient_surface_loss(self):
        frame = source("scene/SceneFrameDemand.kt")
        clear = source("scene/SingleDecoderSceneView.kt")
        protected = source("scene/ProtectedDecoderSceneView.kt")
        self.assertIn("fun onDrawUnavailable(hadNewVideo: Boolean)", frame)
        for target in (clear, protected):
            self.assertIn("frameDemand.onDrawUnavailable(", target)
            self.assertIn("pacing.onDrawUnavailable()", target)
            self.assertIn("unavailableSurfaceDraws=", target)
        self.assertIn("eglMakeCurrent(display, window, window, contextGl)", protected)
        self.assertIn("eglBindNs = bindNs", protected)
        self.assertIn("EGL14.eglSwapInterval(display, 0)", protected)
        self.assertIn("physicalPresentation=NOT_MEASURED", protected)

    def test_map_and_cast_sender_are_wired_to_same_sampling_contract(self):
        track = source("TrackMap.kt")
        sender = source("cast/CastTimingPublisher.kt")
        geometry = source("LiveTiming.kt")
        self.assertIn("OverlayPositionSampler(timing", track)
        self.assertIn("OverlayPositionSampler(it, OverlayPerformanceProbe", sender)
        self.assertIn("OverlayVertexIndex(outline)", geometry)
        self.assertIn("OverlayEdgeProjection(nativeRequested)", track)
        self.assertIn("NativeCircuitProjection(timing.geometry)", track)
        cast_protocol = source("cast/CastTimingProtocol.kt")
        self.assertIn("FrameOptions(app.settings.nativeRustStitching", cast_protocol)
        self.assertIn("val nativeRequested = options.nativeRequested", sender)
        frame_worker = sender.split("val (message, carCount) = withContext(Dispatchers.Default)", 1)[1].split(
            "if (currentEpoch()!=epoch", 1)[0]
        self.assertIn("samplePitBasis(pitTiming, now, leader, nativeRequested, savedPitLoss)", frame_worker)
        self.assertIn("carFractions = fractions", frame_worker)
        self.assertNotIn("app.", frame_worker)
        self.assertIn("towerSampler?.updateSource(activeTowerTiming)", sender)
        self.assertEqual(track.count("val needsHits=app.settings.mapDriverSelection||app.pitDriver!=null"), 2)
        self.assertEqual(track.count("if(needsHits&&!app.isTv)remember("), 2)
        self.assertEqual(track.count("val cars = if(needsHits)"), 2)
        sampler = source("OverlayPositionSampler.kt")
        self.assertIn("lastMs==atMs&&lastBeforePositions==timing.beforePositions(atMs)", sampler)
        self.assertIn("timing===source&&lastDrawMs==atMs", sampler)
        self.assertIn("val shared=drawPeer?.cachedDraw(atMs,timing)", sampler)

    def test_gc_native_transport_sector_and_exact_forecast(self):
        self.assertIn("NativeHotPath.transport", source("cast/BakedCastTransportStream.kt"))
        self.assertIn("NativeFragmentLease.build", source("cast/BakedCastTransportStream.kt"))
        self.assertIn("native = native", source("cast/BakedCastHlsSession.kt"))
        self.assertIn("muxer.encodedSize(samples).toLong()", source("cast/BakedCastHlsSession.kt"))
        self.assertIn("NativeHotPath.normalizeSectors", source("DriverTiming.kt"))
        self.assertIn("sectorNormalizer.sample(number, row)", source("OverlayTowerSampler.kt"))
        self.assertIn("normalizedSectors = visible.normalizedSectors", source("Laptop.kt"))

    def test_gc_expanded_native_flag_audio_and_prediction_paths(self):
        self.assertIn("NativeHotPath.flags", source("LiveTiming.kt"))
        track_map = source("TrackMap.kt")
        self.assertIn("MapEventSample(at, timing.flags.at(at, native)", track_map)
        self.assertIn("val native = app.settings.nativeRustStitching", track_map)
        self.assertEqual(2, track_map.count("val flags = sample.flags"))
        self.assertIn("NativeCastPrediction", source("cast/CastTimingPublisher.kt"))
        prediction = source("cast/NativeCastPrediction.kt")
        self.assertIn("owner.samplePrediction(", prediction)
        self.assertIn("includeMetadata=false", prediction)
        self.assertLess(prediction.index("owner.samplePrediction("), prediction.index("for(i in 0 until steps)"))
        self.assertIn("kotlin_cursor_words=0", prediction)
        self.assertIn("NativeHotPath.audioMetadata", source("tiled/CmafBoxInspector.kt"))
        self.assertIn("CmafBoxInspector.nativeAudioTiming", source("cast/CmafCastAudio.kt"))
        self.assertIn("NativeHotPath.audioAdmit", source("cast/BakedCastSegmentQueue.kt"))
        self.assertNotIn("ByteArrayOutputStream", source("cast/BakedCastTransportStream.kt"))
        self.assertIn("packetCount, 188L", source("cast/BakedCastTransportStream.kt"))

    def test_cast_routing_does_not_silently_claim_google_timing_overlays(self):
        app = source("AppState.kt")
        sheet = source("cast/PitwallCastSheet.kt")
        receiver = source("cast/CastTimingLayer.kt")
        self.assertIn("CastOverlayDeliveryPolicy.choose(", app)
        self.assertIn("CastOverlayDeliveryPolicy.requiresVideoOnlyConsent(", app)
        self.assertIn("confirmGoogleVideoOnlyCast()", sheet)
        self.assertIn("TimingTowerContents(timing", receiver)
        self.assertIn("TrackDrawingContent(timing", receiver)
        self.assertIn("EdgeDrawingContent(timing", receiver)
        self.assertIn("PitCircleDrawing(timing", receiver)
        self.assertIn("window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0", source("Viewer.kt"))

    def test_protected_atlas_publishes_only_after_observable_host_is_registered(self):
        # Build 691 regression, screenshot 2026-11-22 10:55:47: all four
        # cameras appeared as one raw 1920x2176 atlas in a 165x188 tile.
        # Compose may skip the canvas subtree if the host field is not State.
        app = source("AppState.kt")
        viewer = source("Viewer.kt")
        self.assertIn("private var protectedCompositionHost by mutableStateOf<Tile?>(null)", app)
        rolling = app.split("replaceHost = { (window, scene) ->", 1)[1].split(
            "restoreSources = ::restoreRollingAttempt,", 1
        )[0]
        self.assertLess(
            rolling.index("host.feed.installPreparedProtectedPlayback("),
            rolling.index("showProtectedCompositionPresentation(host, selectedTiles,")
        )
        self.assertLess(
            rolling.index("showProtectedCompositionPresentation(host, selectedTiles,"),
            rolling.index("publishInstalledRollingScene(host.feed, labels, scene, selectedTiles,")
        )
        self.assertIn("check(protectedCompositionHost === host)", rolling)
        publication=app.split("private fun publishInstalledRollingScene(",1)[1].split("private fun sameRollingAtlasGeometry",1)[0]
        self.assertLess(publication.index("check(mapping.matches("),publication.index("host::commitRollingAtlas"))
        self.assertLess(publication.index("host::commitRollingAtlas"),publication.index("protectedRollingScene=ProtectedRollingScene"))
        self.assertLess(publication.index("protectedRollingScene=ProtectedRollingScene"),publication.index("selectionTransitions.publishInstalled(binding)"))
        self.assertIn("F1_SCENE_UI_ACTIVATED", rolling)
        self.assertIn("F1_SCENE_UI_BOUND", viewer)
        self.assertIn("AndroidView(factory = { context ->", viewer)
        self.assertIn("ProtectedDecoderSceneView(context, protectedOutput = secureRolling,", viewer)
        # Both EGL renderers must bind the registered host, using the same
        # source atlas translated into the actual output region when eligible.
        # Keep the original protection against rendering an unbound raw atlas.
        for renderer in ("ProtectedDecoderSceneView(context, protectedOutput = secureRolling,",
                         "SingleDecoderSceneView(context,"):
            block = viewer.split(renderer, 1)[1].split("onRelease = { it.release() }", 1)[0]
            self.assertIn("independentLatchEnabled = app.settings.independentTextureLatch", block)
            self.assertIn("it.bind(host.player, outputScene, app.playbackSpeed, host.sceneCodecCorrelation)", block)
        self.assertEqual(viewer.count(
            "it.bind(host.player, outputScene, app.playbackSpeed, host.sceneCodecCorrelation)"
        ), 2)
        self.assertIn("val outputScene = remember(scene, bounds) { bounds?.let(scene::translatedTo) ?: scene }", viewer)
        self.assertIn("onRelease = { viewerOutput?.invalidate(presentationOwner); it.release() }, modifier = outputModifier)",viewer)
        self.assertIn("viewerOutput?.invalidate(presentationOwner)",viewer)
        self.assertIn("it.release()",viewer)
        self.assertIn("app.isInstalledClearSceneOwner(host, atlas)",viewer)
        bounds = viewer.split("val canBound =", 1)[1].split("val outputScene =", 1)[0]
        self.assertIn("!windowCaptureRequired && !app.arranging && !app.inPip", bounds)
        self.assertIn("remember(scene, canBound) { scene.boundedOutput(canBound) }", bounds)
        self.assertIn("if (bounds == null) Modifier.fillMaxSize()", viewer)
        self.assertIn("Constraints.fixed(w, h)", viewer)
        self.assertIn("child.place(bounds.left, bounds.top)", viewer)
        output = source("scene/VideoScene.kt")
        self.assertIn("copy(width = bounds.width.toFloat(), height = bounds.height.toFloat(),", output)
        self.assertIn("windows = windows.map { it.copy(x = it.x - bounds.left, y = it.y - bounds.top) }", output)
        self.assertIn("if (!allowed || windows.isEmpty()", output)
        host = source("FeedPlayer.kt")
        self.assertIn("sceneCodecCorrelation.onCodecFrame(", host)
        for renderer in ("scene/SingleDecoderSceneView.kt", "scene/ProtectedDecoderSceneView.kt"):
            scene = source(renderer)
            self.assertIn("codecCorrelation?.onTextureLatched(", scene)
            self.assertIn("codecCorrelation?.onSwapSubmitted(", scene)
            self.assertIn("codecCorrelation?.snapshotAndReset(input)", scene)
            self.assertIn("codecCorrelation?.attach(surface)", scene)
            self.assertIn("codecCorrelation?.detach(old)", scene)
            self.assertIn("codecCorrelation?.onTextureLatched(input,", scene)
            self.assertIn("codecCorrelation?.onSwapSubmitted(input,", scene)
            self.assertIn("codecExactReleaseOnly=", scene)
            self.assertIn("codecMatchSemantics=EXACT_PTS_OR_RELEASE", scene)
            self.assertNotIn("codecCorrelation?.active = false", scene)

    def test_clear_live_and_archive_all_register_host_before_atlas_publication(self):
        app = source("AppState.kt")
        clear = app.split("replaceHost = { session ->", 1)[1].split(
            "restoreSources = {", 1
        )[0]
        self.assertLess(
            clear.index("showProtectedCompositionPresentation(host, selected, sceneLayout = true)"),
            clear.index("nativeArchiveTiles = selected")
        )
        self.assertIn("check(protectedCompositionHost === host)", clear)
        self.assertIn("F1_SCENE_UI_ACTIVATED path=CLEAR_ARCHIVE", clear)
        live = app.split("private fun startRealF1DashCapture(", 1)[1]
        retained, activation = live.split("} else if (!composedPlaybackStarted) {", 1)
        self.assertIn("if (!composedPlaybackStarted && ownsRetainedLive())", retained)
        self.assertLess(
            activation.index("showProtectedCompositionPresentation(host, selectedTiles, audioTile,"),
            activation.index("publishInstalledRollingScene(host.feed, labels, layout, selectedTiles,")
        )
        self.assertIn("F1_SCENE_UI_ACTIVATED path=PROTECTED_LIVE", activation)
        self.assertIn("F1_SCENE_UI_ACTIVATED path=PROTECTED_ARCHIVE", app)

    def test_cast_receiver_waits_for_gl_draw_and_rejects_raw_atlas(self):
        app = source("AppState.kt")
        receiver = source("cast/local/PitwallReceiverActivity.kt")
        self.assertIn("castVideoScene(relay.session)", app)
        self.assertIn("nativeCastScene(next)", app)
        self.assertIn("scene.quads() // Validate coordinates", source("cast/CastSceneProtocol.kt"))
        self.assertIn("raw-atlas fallback is disabled", receiver)
        self.assertIn("onFirstFrame = { if (this@PitwallReceiverActivity.player === current", receiver)
        self.assertIn("SCENE_RENDERING_CONFIRMED", receiver)
        self.assertIn("next.setVideoFrameMetadataListener(", receiver)
        self.assertIn("correlation.onCodecFrame(", receiver)
        self.assertEqual(receiver.count("bind(current, model, desiredSpeed, sceneCodecCorrelation)"), 4)
        self.assertIn("windows=${model?.windows?.size ?: 1}", receiver)

    def test_native_rendernode_instrumentation_is_run_in_ci(self):
        workflow = (ROOT / ".github/workflows/android-debug-apk.yml").read_text(encoding="utf-8")
        self.assertIn("reactivecircus/android-emulator-runner@v2", workflow)
        # Hosted runners may omit /dev/kvm. The emulator must still execute the
        # native test with TCG, rather than fail before launching or skip tests.
        self.assertIn("Select Android emulator acceleration", workflow)
        self.assertIn("disable-linux-hw-accel: auto", workflow)
        self.assertIn("ANDROID_I_WANT_MY_TCG=yes", workflow)
        self.assertIn("if [ -c /dev/kvm ] && [ -r /dev/kvm ] && [ -w /dev/kvm ]; then", workflow)
        self.assertNotIn('echo "::error::The Android emulator requires accessible KVM', workflow)
        self.assertIn("script: bash scripts/run_rendernode_instrumentation.sh", workflow)
        script = (ROOT / "scripts/run_rendernode_instrumentation.sh").read_text(encoding="utf-8")
        self.assertIn("OverlayRetainedRenderNodeAndroidTest", script)
        self.assertIn("am instrument", script)
        # Validate the shared mandatory runner, not the old one-off grep spelling.
        # Both real device suites must execute and return their exact passed footer.
        self.assertIn("run_required_instrumentation", script)
        self.assertIn('grep -Fxc "$expected_footer"', script)
        self.assertIn("INSTRUMENTATION_ABORTED", script)
        self.assertIn("'OK (2 tests)'", script)
        self.assertIn("'OK (1 test)'", script)
        self.assertIn("INSTRUMENTATION_STATUS_CODE", script)
        self.assertIn("return 1", script)
        self.assertIn("test -s", script)

    def test_independent_latch_fault_recovers_only_through_same_protection_renderer(self):
        latch = source("scene/SceneAsyncTextureLatch.kt")
        self.assertIn("throw Fault(error)", latch)
        self.assertIn("render.post { if (!closed) failure?.invoke(Fault(error)) }", latch)
        self.assertIn("if (!access.beginClose()) return", latch)
        self.assertIn("access.render(1_000L, block)", latch)
        self.assertIn("for (fence in listOfNotNull(sampled, acquired))", latch)
        self.assertIn("check(System.nanoTime() < fenceDeadlineNs)", latch)
        self.assertIn("quarantine()", latch)
        self.assertIn("report = null; signal = null; failure = null", latch)
        for name in ("SingleDecoderSceneView.kt", "ProtectedDecoderSceneView.kt"):
            actual = source("scene/" + name)
            self.assertIn("error is SceneAsyncTextureLatch.Fault && asyncInput != null && !asyncLatchDisabled", actual)
            self.assertIn("if (retryLatch) asyncLatchDisabled = true", actual)
            self.assertIn("private var asyncLatchDisabled = !independentLatchEnabled", actual)
            self.assertIn("val independent = if (asyncLatchDisabled) null", actual)
            self.assertIn("SCENE_ASYNC_LATCH_RECOVERY sameProtection=true", actual)
        protected = source("scene/ProtectedDecoderSceneView.kt")
        self.assertIn("texture, protectedOutput, gl)", protected)
        self.assertIn("surfaceCreated(holder)", protected)


    def test_tv_chrome_idle_timeout_and_featured_tower_width(self):
        viewer = source("Viewer.kt")
        app = source("AppState.kt")
        self.assertIn("TV_CHROME_HIDE_MS = 5_000L", viewer)
        self.assertIn("CHROME_HIDE_MS = 4_000L", viewer)
        hide = viewer.split("val chromeFocusManager =", 1)[1].split("LaunchedEffect(Unit)", 1)[0]
        self.assertIn("app.arranging, app.castControllerOnly", hide)
        self.assertNotIn("!(app.isTv && app.controlsFocused)", hide)
        self.assertIn("val timeout = if (app.isTv) TV_CHROME_HIDE_MS else CHROME_HIDE_MS", hide)
        self.assertIn("app.chromeIdleDeadline.remainingMs(visibleSince, timeout,", hide)
        self.assertIn("delay(remaining)", hide)
        self.assertIn("chromeIdleDeadline.onInput(android.os.SystemClock.uptimeMillis())", app)
        self.assertIn("chromeFocusManager.clearFocus(force = true)", hide)
        self.assertIn("app.controlsFocused = false", hide)
        focused = app.split("else if (controlsFocused || arranging) {", 1)[1].split("return false", 1)[0]
        self.assertIn("if (down) showChrome()", focused)
        self.assertIn("TOWER_MIN_WIDTH_DP = 100f", app)
        width = app.split("internal fun towerWidthRange", 1)[1].split("internal fun tvTowerWidthFor", 1)[0]
        # A visible radio dock reduces the usable landscape width; portrait/no dock uses full width.
        self.assertIn("val usableWidth = radioDockArea?.takeIf { canvasW > canvasH }?.x ?: width", width)
        self.assertIn("Layouts.tvTowerWidthRange(usableWidth, TOWER_MIN_WIDTH_DP * density)", width)
        self.assertIn("minOf(TOWER_MIN_WIDTH_DP * density, maxWidth)", width)
        self.assertIn("remoteFeedEdit(app, tile, resize = false)", viewer)
        self.assertIn("remoteFeedEdit(app, tile, resize = true)", viewer)
        self.assertIn("Layouts.withSnapTower", app)
        # Auto resize ON packs around fixed overlay obstacles before publishing
        # any feed positions. OFF uses independent resize and validates only
        # the selected tile; neighbours must not be pushed as in legacy Snap.
        arrange = app.split("fun arrangeBy(", 1)[1].split("fun endArrange(", 1)[0]
        self.assertIn("if (autoResize && arrangeResizedVideo", arrange)
        self.assertIn("val obstacles = listOfNotNull(tower, dedicatedMap, radioDockArea)", arrange)
        self.assertIn("AdaptiveFeedResize.solve(area, anchor, targets.size, tile === ordered.first(), obstacles, minimum)", arrange)
        self.assertIn("if (slots != null)", arrange)
        self.assertIn("if (slots == null)", arrange)
        self.assertIn("arrangeRaw = Box16(tile.x, tile.y, tile.w)", arrange)
        independent = arrange.split("// A move after an automatic pinch", 1)[1]
        self.assertIn("arranger.resizeIndependent(", independent)
        self.assertIn("if (allowed(grown)) place(tile, grown)", independent)
        self.assertIn("if (allowed(moved)) place(tile, moved)", independent)
        self.assertIn("tower?.overlaps(slot) != true && dedicatedMap?.overlaps(slot) != true", independent)
        self.assertNotIn("arranger.resize(", independent)
        self.assertNotIn("pushed", independent)
        solver = source("AdaptiveFeedResize.kt")
        self.assertIn("if (obstacles.any { intersects(it, anchorArea) }) return null", solver)
        self.assertIn("for (obstacle in obstacles) regions = regions.flatMap { subtract(it, obstacle, horizontal) }", solver)


if __name__ == "__main__":
    unittest.main()
