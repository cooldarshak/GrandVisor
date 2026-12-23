import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile
from a4_resources import AVC_CPU_STAGES, audit, avc_app_cpu, compare, load_reports, select_reports


def fixture():
    order=[1,4,8,8,4,1]*3
    rows=[]
    for count in order:
        samples=[]
        for i in range(13):
            samples.append(dict(owners=dict(videoDecoders=1,localPlayers=1,audioTracks=1,audioDecoders=1,
                                    hostGeneration=7,cast=False,radio=False,externalDisplay=False,selection=False), frames=i*120, audioUnderruns=0, pssKiB=300000,
                                processCpuMs=i*5000, elapsedMs=i*5000,thermalPlaybackAdaptation=False,
                                deviceEvidence=dict(networkValidated=True,networkTransports=['WIFI'],
                                    displayRefreshHz=60,brightnessMode=0,brightnessSetting=80,batteryPlugged=0)))
        rows.append(dict(feeds=count, samples=samples, sourceHeights=[540]*count, startingThermal=0,
                         requestedMs=60000, metrics=dict(feeds=count, wallMs=60000, cpuPct=100,
                                                        peakPssKiB=300000, batteryNwhPerFrame=None,
                                                        resourceScreen='WITHIN_LIMITS',renderedFrames=1440)))
    return dict(kind='A4_RESOURCES',resourceSchema=1,bothOverlays=True,result='Resource sampling completed',restoredOriginalSelectionAndVisualMode=True,
                device='fixture',contentId=1,sourceSha='fixture',apkSha256='fixture',playbackSpeed=1,
                resourceWindows=rows,workload='STEADY',order=order)


def hud_fixture():
    cells = []
    states = (("TOWER", False, True, 15000), ("OFF", False, False, 12000),
              ("BOTH", True, True, 18000), ("MAP", True, False, 14400))
    for index, (name, map_on, tower_on, cpu) in enumerate(states):
        start = index * 20000
        cells.append(dict(cell=name, feeds=4, block=0, map=map_on, tower=tower_on, requestedWindowMs=12000,
                          playbackSpeed=1.5, detailedObserver=False, result="OBSERVED", qualification="QUALIFIED_INTERNAL",
                          geometryVerdict="PASS", mapWorkObserved=map_on, towerWorkObserved=tower_on,
                          routeEvidence="LOCAL|ATLAS|0|1=1080,2=540,3=540,4=540", displayEvidence="0|1|60.0", thermal=0,
                          observedThermalStatuses=[0],
                          targetMeasurementStartMs=40000, startOffsetMs=80, windowStartElapsedMs=start,
                          windowEndElapsedMs=start+12000, durationMs=12000, advancedMs=18040, cpuMs=cpu,
                          cpuPercentOneCore=cpu/120, peakSampledProcessPssKiB=None if map_on else 345000,
                          observedPssSamples=0 if map_on else 4))
    return dict(schema=5, kind="A4_HUD_SCREEN", measurementScope="SCREENING_ONLY", windowMs=12000,
                restoredOriginalSelectionAndVisualMode=True, result="COMPLETE", networkRouteStable=True,
                networkAtStart=dict(validated=True), sourceSha="a"*40, apkSha256="b"*64, device="phone", run=123,
                tv=False, contentId=1, playbackSpeed=1.5, layout="FEATURED", profile="STANDARD", cells=cells,
                cpuEffects=[dict(overlay=name, cpuPercentagePointDelta=delta, feeds=4, block=0, matched=True)
                            for name, delta in (("MAP", 20), ("TOWER", 25), ("BOTH", 50))])


def raw_hud_windows(report):
    envelopes = {}
    for index, row in enumerate(report["cells"], 1):
        samples = [dict(thermalStatus=row["observedThermalStatuses"][0], thermalPlaybackAdaptation=row["thermal"] != "OFF",
                        pssKiB=row["peakSampledProcessPssKiB"], deviceEvidence=dict(networkValidated=True,
                            networkTransports=["WIFI"], brightnessSetting=80, brightnessMode=0, batteryPlugged=0,
                            displayId=0, displayModeId=1, displayRefreshHz=60.0,
                            powerSaveMode=False)) for _ in range(max(1, row["observedPssSamples"]))]
        window = dict(row, windowStartMediaMs=row["targetMeasurementStartMs"]+row["startOffsetMs"], systemSamples=samples,
                      overlayWork=dict(owners=[dict(owner=owner, samples=1)
                                               for owner in ("map", "tower") if row[owner]]))
        envelopes[index] = dict(kind="OVERLAY_CPU_WINDOW", orderSeed=report.get("orderSeed", report["run"]), window=window,
                                **{key: report[key] for key in ("run", "sourceSha", "apkSha256", "device")})
    return envelopes


class Resources(unittest.TestCase):
    def test_media3_resource_route_distinguishes_atlas_from_direct(self):
        report = fixture()
        for row in report["resourceWindows"]:
            count = row["feeds"]
            row.update(videoRoute="MEDIA3_ATLAS", installedAtlas=dict(slots=count,
                displayWidth=1920, displayHeight=1080, codedWidth=1920, codedHeight=1088))
        row = report["resourceWindows"][0]
        self.assertEqual("MEDIA3_ATLAS", audit(report)["windowTelemetry"][0]["videoRoute"])
        row["installedAtlas"]["slots"] = 4
        with self.assertRaisesRegex(ValueError, "different feed count"):
            audit(report)
        for row in report["resourceWindows"]:
            if row["feeds"] == 1:
                row["videoRoute"] = "MEDIA3_DIRECT"
                del row["installedAtlas"]
        self.assertEqual("MEDIA3_DIRECT", audit(report)["windowTelemetry"][0]["videoRoute"])

    def test_one_feed_hud_screen_preserves_feed_count_in_all_arm_evidence(self):
        report = hud_fixture()
        report["screenFeeds"] = 1
        for row in report["cells"] + report["cpuEffects"]:
            row["feeds"] = 1
        result = audit(report, raw_hud_windows(report))
        self.assertEqual(1, result["feeds"])
        self.assertEqual(4, len(result["reconciledRawWindows"]))
        report["cpuEffects"][0]["feeds"] = 4
        with self.assertRaisesRegex(ValueError, "HUD CPU effect"):
            audit(report)

    def test_steady_measurement_accepts_only_verified_parked_archive_players(self):
        report = fixture()
        row = report['resourceWindows'][1]
        for sample in row['samples']:
            sample['owners']['localPlayers'] = 4
            sample['parkedArchivePlayers'] = [dict(id=id, output='UNATTACHED', playing=False,
                mediaItems=0, inUseBytes=0, freeBytes=8192, videoDecoders=0, audioDecoders=0, audioTracks=0)
                for id in (2, 3, 4)]
        evidence = audit(report)['windowTelemetry'][1]
        self.assertEqual(3, evidence['parkedArchivePlayers'])
        self.assertEqual(24576, evidence['parkedArchivePeakFreeBytes'])
        sample = row['samples'][-1]
        owner = sample['parkedArchivePlayers'][0]
        for key, bad in (('inUseBytes', 1), ('output', 'DIRECT_SURFACE_VIEW'), ('playing', True),
                         ('mediaItems', 1), ('audioTracks', 1), ('id', 3), ('id', 5)):
            with self.subTest(field=key, invalid=bad):
                old = owner[key]
                owner[key] = bad
                with self.assertRaisesRegex(ValueError, 'archive owner'):
                    audit(report)
                owner[key] = old
        sample['owners']['localPlayers'] = 5
        with self.assertRaisesRegex(ValueError, 'Invalid playback owner count'):
            audit(report)
        sample['owners']['localPlayers'] = 4
        del sample['parkedArchivePlayers']
        with self.assertRaisesRegex(ValueError, 'Missing or excessive parked archive owners'):
            audit(report)

    def test_resource_thread_cpu_uses_matched_endpoint_scope(self):
        report = fixture()
        row = report['resourceWindows'][1]
        thread = dict(role='VIDEO_GL', matchedThreads=1, cpuNs=300, runQueueNs=100)
        row['threadCpuEvidence'] = dict(scope='MATCHED_THREAD_SCHEDSTAT_ENDPOINTS_NOT_WALL_OR_GPU',
            startElapsedMs=13, endElapsedMs=60009, windowStartElapsedMs=0,
            windowEndElapsedMs=60000, roleTotalsMatchedOnly=[thread])
        observed = audit(report)['windowTelemetry'][1]['threadCpuEvidence']
        self.assertEqual(dict(status='MATCHED_THREADS_ONLY', startOffsetMs=13, endOffsetMs=9,
                              durationMs=59996, roles=[thread]), observed)
        row['threadCpuEvidence']['windowEndElapsedMs'] = 59999
        self.assertEqual('UNMATCHED_ENDPOINTS', audit(report)['windowTelemetry'][1]['threadCpuEvidence']['status'])

    def test_hud_raw_resource_observations_keep_sample_and_submission_scopes(self):
        report = hud_fixture()
        raw = raw_hud_windows(report)
        window = raw[2]["window"]
        window["uniqueComposedFrameSubmissions"] = 592
        for i, sample in enumerate(window["systemSamples"]):
            sample["deviceEvidence"] = dict(graphicsPssKiB=29000 + i, javaHeapPssKiB=None,
                                            artCumulative={"bytes-allocated": 5000 + 100*i,
                                                           "bytes-freed": 900 - 100*i,
                                                           "gc-count": i})
        result = audit(report, {2: raw[2]})
        detail = result["rawResourceObservations"]["OFF"]
        self.assertEqual(592 / 12, detail["uniqueAppFrameSubmissionsPerSecond"])
        self.assertEqual(dict(minimum=29000, maximum=29003, samples=4), detail["graphicsPssKiB"])
        self.assertNotIn("javaHeapPssKiB", detail)
        self.assertEqual({"bytes-allocated": 300, "gc-count": 3}, detail["artDeltaBetweenSamples"])
        self.assertEqual("UNVERIFIED", result["physicalAcceptance"])
        self.assertEqual({}, audit(report)["rawResourceObservations"])

    def test_hud_screen_recomputes_deltas_without_physical_or_memory_inference(self):
        report = hud_fixture()
        result = audit(report)
        self.assertEqual(["TOWER", "OFF", "BOTH", "MAP"], result["overlayOrder"])
        self.assertEqual(dict(MAP=20, TOWER=25, BOTH=50), result["cpuPercentagePointsVsOff"])
        self.assertIsNone(result["windows"]["MAP"]["peakSampledProcessPssKiB"])
        self.assertEqual("SCREENING_ONLY", result["measurementScope"])
        self.assertEqual("UNVERIFIED", result["physicalAcceptance"])
        with self.assertRaisesRegex(ValueError, "distinct captures"):
            compare(report, report, experiment="repeat")

    def test_eight_feed_hud_screen_reconciles_replay_order_seed(self):
        report = hud_fixture()
        report.update(screenFeeds=8, orderSeed=report["contentId"])
        for row in report["cells"] + report["cpuEffects"]:
            row["feeds"] = 8
        raw = raw_hud_windows(report)
        self.assertEqual(8, audit(report, raw)["feeds"])
        raw[1]["orderSeed"] = report["run"]
        with self.assertRaisesRegex(ValueError, "different run, schedule or candidate"):
            audit(report, raw)

    def test_hud_comparison_uses_raw_windows_and_keeps_screen_scope(self):
        control, candidate = hud_fixture(), hud_fixture()
        candidate.update(run=124, sourceSha="c"*40, apkSha256="d"*64)
        candidate["cells"][2].update(cpuMs=16800, cpuPercentOneCore=140,
                                      peakSampledProcessPssKiB=351000, observedPssSamples=4)
        next(effect for effect in candidate["cpuEffects"] if effect["overlay"] == "BOTH")["cpuPercentagePointDelta"] = 40
        left, right = raw_hud_windows(control), raw_hud_windows(candidate)
        result = compare(control, candidate, control_raw=left, candidate_raw=right)
        self.assertEqual("MATCHED_SCREEN_ONLY", result["comparisonStatus"])
        self.assertEqual("UNVERIFIED", result["physicalAcceptance"])
        self.assertEqual(dict(cpuPctPoints=-10, cpuPctPointsVsOff=-10, peakSampledProcessPssKiB=None),
                         result["candidateMinusControl"]["BOTH"])
        del right[4]
        incomplete = compare(control, candidate, control_raw=left, candidate_raw=right)
        self.assertEqual(["Both screens need all four raw windows"], incomplete["reasons"])
        self.assertNotIn("candidateMinusControl", incomplete)

    def test_hud_video_output_compares_only_an_observed_clear_renderer_change(self):
        control, candidate = hud_fixture(), hud_fixture()
        control.update(clearSurfaceRequested=False, matchedConfiguration="same", bootCount=1)
        candidate.update(run=124, clearSurfaceRequested=True, matchedConfiguration="same", bootCount=1)
        raw = []
        for report, path in ((control, "COMPOSED_TEXTURE_VIEW"), (candidate, "COMPOSED_SURFACE_VIEW")):
            for row in report["cells"]:
                row["routeEvidence"] = f"CLEAR_FINITE|{path}|0|1=1080,2=540,3=540,4=540"
            windows = raw_hud_windows(report)
            for envelope in windows.values():
                stamp = dict(route="CLEAR_FINITE", videoProtection="CLEAR", presentationPath=path,
                             decodedAtlasSourceCount=4, installedAtlasGeneration=10,
                             codedWidth=2880, codedHeight=2176, displayWidth=2880, displayHeight=2176)
                envelope["window"].update(start=dict(stamp), samples=[dict(stamp)], end=dict(stamp))
            raw.append(windows)

        def result(experiment="video-output"):
            return compare(control, candidate, experiment, control_raw=raw[0], candidate_raw=raw[1])

        self.assertEqual("MATCHED_SCREEN_ONLY", result()["comparisonStatus"])
        self.assertEqual("UNVERIFIED", result()["physicalAcceptance"])
        self.assertIn("Changed routeEvidence", result("repeat")["reasons"])
        raw[1][3]["window"]["samples"][0]["presentationPath"] = "COMPOSED_TEXTURE_VIEW"
        self.assertEqual(["Changed or unverified clear atlas geometry or output path"], result()["reasons"])
        self.assertNotIn("candidateMinusControl", result())
        raw[1][3]["window"]["samples"][0]["presentationPath"] = "COMPOSED_SURFACE_VIEW"
        candidate["matchedConfiguration"] = "different"
        self.assertEqual(["Changed or unverified playback settings or boot"], result()["reasons"])

    def test_single_feed_comparison_matches_direct_replay_and_one_slot_atlas(self):
        control, candidate = hud_fixture(), hud_fixture()
        candidate["run"] = 124
        raw = []
        for report, route, path in ((control, "DIRECT_REPLAY", "DIRECT_TEXTURE_VIEW"),
                                   (candidate, "CLEAR_FINITE", "COMPOSED_TEXTURE_VIEW")):
            report.update(screenFeeds=1, clearSurfaceRequested=False, matchedConfiguration="same", bootCount=1)
            for row in report["cells"]:
                row.update(feeds=1, routeEvidence=f"{route}|{path}|0|F1_LIVE=[1920,1080]")
            for effect in report["cpuEffects"]:
                effect["feeds"] = 1
            windows = raw_hud_windows(report)
            for envelope in windows.values():
                composed = route == "CLEAR_FINITE"
                sample = dict(route=route, videoProtection="CLEAR", presentationPath=path, feedCount=1,
                              localActiveVideoDecoders=1, installedAtlasGeneration=4 if composed else None,
                              decodedAtlasSourceCount=1 if composed else None, outputWidth=1920, outputHeight=1080,
                              displayWidth=1920, displayHeight=1080, codedWidth=1920, codedHeight=1088)
                envelope["window"].update(start=dict(sample), samples=[dict(sample)], end=dict(sample))
            raw.append(windows)

        def result():
            return compare(control, candidate, "single-feed-route", control_raw=raw[0], candidate_raw=raw[1])

        self.assertEqual("MATCHED_SCREEN_ONLY", result()["comparisonStatus"])
        self.assertEqual("UNVERIFIED", result()["physicalAcceptance"])
        raw[1][1]["window"]["start"]["decodedAtlasSourceCount"] = 4
        self.assertEqual("UNMATCHED", result()["comparisonStatus"])
        self.assertNotIn("candidateMinusControl", result())

    def test_hud_run_selection_preserves_each_raw_capture_from_combined_zip(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "Benchmark.zip"
            with ZipFile(path, "w") as bundle:
                for run in (123, 124):
                    report = dict(hud_fixture(), run=run)
                    prefix = f"pitwall-plan-r-{run}"
                    bundle.writestr(f"{prefix}-a4-hud-screen.json", json.dumps(report))
                    for index, window in raw_hud_windows(report).items():
                        bundle.writestr(f"{prefix}-overlay-{index}.json", json.dumps(window))
            self.assertEqual(2, len(select_reports(path, None)))
            [(name, report, raw)] = select_reports(path, 124)
            self.assertIn("124", name)
            self.assertEqual(124, report["run"])
            self.assertEqual(4, len(audit(report, raw)["reconciledRawWindows"]))
            with self.assertRaisesRegex(ValueError, "one resource or HUD report"):
                select_reports(path, 125)

    def test_hud_comparison_detects_moved_clock_order_heat_and_power(self):
        control, candidate = hud_fixture(), hud_fixture()
        candidate.update(run=124, sourceSha="c"*40, apkSha256="d"*64)
        rows = candidate["cells"]
        rows[0], rows[3] = rows[3], rows[0]
        for index, row in enumerate(rows):
            row.update(windowStartElapsedMs=index*20000, windowEndElapsedMs=index*20000+12000,
                       targetMeasurementStartMs=42000, observedThermalStatuses=[1], thermal="OFF")
        for row in control["cells"]:
            row["thermal"] = "OFF"
        left, right = raw_hud_windows(control), raw_hud_windows(candidate)
        right[1]["window"]["systemSamples"][0]["deviceEvidence"]["powerSaveMode"] = True
        result = compare(control, candidate, control_raw=left, candidate_raw=right)
        self.assertEqual("UNMATCHED", result["comparisonStatus"])
        self.assertEqual([
            "Overlay order differs", "Replay starts differ by over 1 s",
            "Observed thermal status differs, changed or is unverified",
            "Observed network, display, brightness, charging or power policy changed or is unverified",
        ], result["reasons"])
        self.assertEqual(2000, result["maxReplayStartDifferenceMs"])
        self.assertNotIn("candidateMinusControl", result)

    def test_hud_screen_rejects_unmatched_or_inconsistent_observations(self):
        changes = [
            ("routeEvidence", "different feeds", "Unmatched HUD"),
            ("mapWorkObserved", True, "Unverified HUD geometry"),
            ("playbackSpeed", True, "Unmatched HUD"),
            ("targetMeasurementStartMs", 50000, "Unmatched HUD"),
            ("advancedMs", 100, "sampling or playback clock"),
            ("cpuPercentOneCore", 60, "HUD CPU differs"),
            ("observedPssSamples", 0, "Inconsistent HUD process PSS"),
        ]
        for field, value, error in changes:
            with self.subTest(field=field):
                report = hud_fixture()
                report["cells"][1][field] = value
                with self.assertRaisesRegex(ValueError, error):
                    audit(report)
        report = hud_fixture()
        report["cells"][1]["tower"] = True
        with self.assertRaisesRegex(ValueError, "Duplicate HUD"):
            audit(report)
        report = hud_fixture()
        report["cpuEffects"][0]["cpuPercentagePointDelta"] = 22
        with self.assertRaisesRegex(ValueError, "effect differs"):
            audit(report)

    def test_hud_zip_keeps_an_incomplete_run_beside_a_valid_run(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "device.zip"
            report = hud_fixture()
            with ZipFile(path, "w") as bundle:
                bundle.writestr("phone-a4-hud-screen.json", json.dumps(report))
                for index, window in raw_hud_windows(report).items():
                    bundle.writestr(f"phone-overlay-{index}.json", json.dumps(window))
                bundle.writestr("tv-a4-hud-screen.json", json.dumps(dict(hud_fixture(), tv=True, result="PARTIAL")))
                bundle.writestr("unrelated.json", "not a report")
            self.assertEqual(2, len(list(load_reports(path))))
            run = subprocess.run([sys.executable, str(Path(__file__).with_name("a4_resources.py")), str(path)],
                                 capture_output=True, text=True, check=False)
            self.assertEqual(1, run.returncode)
            result = json.loads(run.stdout)
            self.assertEqual("SCREENING_ONLY", result[0]["audit"]["measurementScope"])
            self.assertEqual(["TOWER", "OFF", "BOTH", "MAP"], result[0]["audit"]["reconciledRawWindows"])
            self.assertEqual("STABLE", result[0]["audit"]["thermalSampleMatch"])
            self.assertEqual("UNVERIFIED", result[1]["status"])
            self.assertIn("Incomplete", result[1]["reason"])

    def test_hud_raw_scope_and_counters_reject_mixed_windows(self):
        for field, value, error in (("run", 124, "different run"), ("cpuMs", 1, "differs from the summary"),
                                    ("windowStartMediaMs", 1, "start differs"),
                                    ("overlayWork", dict(owners=[dict(owner="track", samples=1)]), "work differs"),
                                    ("systemSamples", [dict(thermalStatus=0, pssKiB=123)], "PSS differs")):
            with self.subTest(field=field):
                report = hud_fixture()
                raw = raw_hud_windows(report)
                target = raw[2] if field == "run" else raw[2]["window"]
                target[field] = value
                with self.assertRaisesRegex(ValueError, error):
                    audit(report, raw)

    def test_hud_heat_remains_visible_when_adaptation_is_off(self):
        report = hud_fixture()
        for row, thermal in zip(report["cells"], (1, 1, 2, 3)):
            row.update(thermal="OFF", observedThermalStatuses=[thermal])
        raw = raw_hud_windows(report)
        self.assertEqual("CHANGED", audit(report, raw)["thermalSampleMatch"])
        self.assertEqual("UNVERIFIED", audit(report, {1: raw[1]})["thermalSampleMatch"])

    def test_avc_texture_transfer_reports_only_window_deltas(self):
        window = dict(frameSource="AVC_MOVING_TEXTURE", mediaOwnerId=9, avcProgrammeOwnerId=9)
        first = dict(scope="APP_THREAD_CPU", available=True,
                     **{stage: dict(cpuNs=1, calls=1) for stage in AVC_CPU_STAGES})
        second = dict(first)
        self.assertNotIn("textureTransfer", avc_app_cpu([dict(avcAppCpu=first), dict(avcAppCpu=second)], window))
        first["textureTransfer"] = dict(bytes=100, uploads=2, reuses=1)
        second["textureTransfer"] = dict(bytes=300, uploads=3, reuses=6)
        samples = [dict(avcAppCpu=first), dict(avcAppCpu=second)]
        self.assertEqual(dict(bytes=200, uploads=1, reuses=5), avc_app_cpu(samples, window)["textureTransfer"])
        second["textureTransfer"]["uploads"] = 2
        with self.assertRaisesRegex(ValueError, "changed without an upload"):
            avc_app_cpu(samples, window)

    def test_resource_samples_reject_unobserved_or_replaced_default_network(self):
        report = fixture()
        self.assertEqual("UNVERIFIED_LEGACY", audit(report)["networkEpochEvidence"])
        report["resourceNetworkEpoch"] = 10
        for row in report["resourceWindows"]:
            for sample in row["samples"]:
                sample["deviceEvidence"]["defaultNetworkEpoch"] = 10
        self.assertEqual("VERIFIED", audit(report)["networkEpochEvidence"])
        network = report["resourceWindows"][-1]["samples"][-1]["deviceEvidence"]
        for value in (11, True, None):
            network["defaultNetworkEpoch"] = value
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "network changed"):
                audit(report)
        network["defaultNetworkEpoch"] = 10
        del report["resourceNetworkEpoch"]
        with self.assertRaisesRegex(ValueError, "Missing resource network epoch"):
            audit(report)

    def test_thermal_adaptation_requires_matching_boolean_samples_and_header(self):
        control, candidate = fixture(), fixture()
        for report in (control, candidate):
            report.update(tv=False, layout="MAIN", mapMode="TRACK", tower=True,
                          inputChannels=list(range(8)), replayDurationMs=7200000)
            for row in report["resourceWindows"]:
                row["positionMs"] = 1000
        self.assertEqual("UNVERIFIED_LEGACY", audit(control)["thermalAdaptationEvidence"])
        with self.assertRaisesRegex(ValueError, "Unverified thermal adaptation"):
            compare(control, candidate, "repeat")
        control["thermalAdaptation"] = candidate["thermalAdaptation"] = False
        self.assertEqual("VERIFIED", audit(control)["thermalAdaptationEvidence"])
        for invalid in (0, 1, None, "false"):
            with self.subTest(header=invalid), self.assertRaisesRegex(ValueError, "thermal adaptation header"):
                audit(dict(control, thermalAdaptation=invalid))
        sample = candidate["resourceWindows"][-1]["samples"][-1]
        for invalid in (0, 1, None, "false"):
            sample["thermalPlaybackAdaptation"] = invalid
            with self.subTest(sample=invalid), self.assertRaisesRegex(ValueError, "thermal adaptation sample"):
                audit(candidate)
        del sample["thermalPlaybackAdaptation"]
        with self.assertRaisesRegex(ValueError, "thermal adaptation sample"):
            audit(candidate)
        # Matching headers and individually stable runs can mask a policy change.
        for row in candidate["resourceWindows"]:
            for sample in row["samples"]:
                sample["thermalPlaybackAdaptation"] = True
        with self.assertRaisesRegex(ValueError, "differs from declared policy"):
            compare(control, candidate, "repeat")
        candidate["thermalAdaptation"] = True
        self.assertEqual("VERIFIED", audit(candidate)["thermalAdaptationEvidence"])
        with self.assertRaisesRegex(ValueError, "Changed thermalAdaptation"):
            compare(control, candidate, "repeat")

    def test_recompute_media_advance_from_post_inventory_clock(self):
        report = fixture()
        self.assertEqual("UNVERIFIED_LEGACY", audit(report)["clockEvidence"])
        report.update(playbackSpeed=1.5, replayDurationMs=200000)
        for row in report["resourceWindows"]:
            row["samples"][-1].update(elapsedMs=60001, processCpuMs=60001)
            row["metrics"]["wallMs"] = 60001
            row.update(matchedAnchorMs=10000, positionMs=10000, measuredPositionMs=10500,
                       endPositionMs=100001, remainingMs=99999, expectedAdvanceMs=90001,
                       mediaAdvanceMs=89501, clockVerified=True)
        result = audit(report)
        self.assertEqual("VERIFIED", result["clockEvidence"])
        self.assertEqual(-500, result["windowTelemetry"][0]["clockDriftMs"])
        row = report["resourceWindows"][0]
        for change in (dict(clockVerified=1), dict(clockVerified=False), dict(expectedAdvanceMs=90002),
                       dict(mediaAdvanceMs=89500), dict(remainingMs=100000),
                       dict(endPositionMs=100000, remainingMs=100000, mediaAdvanceMs=89500),
                       dict(measuredPositionMs=10501, endPositionMs=100002, remainingMs=99998)):
            report["resourceWindows"][0] = dict(row, **change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                audit(report)
        report["resourceWindows"][0] = fixture()["resourceWindows"][0]
        with self.assertRaisesRegex(ValueError, "replay clock"):
            audit(report)

    def test_sample_clock_detects_stall_and_catchup_on_both_routes(self):
        from copy import deepcopy
        report = fixture()
        report.update(playbackSpeed=1.5, replayDurationMs=200000, thermalAdaptation=False,
                      mapMode="TRACK", tower=True)
        for row in report["resourceWindows"]:
            row.update(matchedAnchorMs=10000, positionMs=10000, measuredPositionMs=10000,
                       endPositionMs=100000, remainingMs=100000, expectedAdvanceMs=90000,
                       mediaAdvanceMs=90000, clockVerified=True)
            if row["feeds"] > 1:
                row.update(frameSource="AVC_MOVING_TEXTURE", avcGeneration=12)
                for s in row["samples"]:
                    s.update(avcProgrammeOwnerId=51, avcProgrammeVisible=False, detachedAvcProgramme=True,
                             avcDescriptors=row["feeds"], parkedAvcPlayers=0, avcGaps=0, dropped=0)
        legacy = deepcopy(report)
        self.assertEqual("UNVERIFIED_LEGACY", audit(legacy)["sampleClockEvidence"])
        report["sampleClockVersion"] = 1
        for row in report["resourceWindows"]:
            for s in row["samples"]:
                s.update(mediaOwnerId=51, mediaPositionMs=10000 + s["elapsedMs"] * 3 // 2, mediaPlaying=True)
                if row["feeds"] > 1:
                    s["avcGeneration"] = 12
        self.assertEqual("VERIFIED", audit(report)["sampleClockEvidence"])
        with self.assertRaisesRegex(ValueError, "Sample clock evidence differs"):
            compare(report, legacy, "repeat")
        for version in (True, None, 2):
            with self.assertRaisesRegex(ValueError, "unsupported sample clock"):
                audit(dict(report, sampleClockVersion=version))
        for row in report["resourceWindows"][:2]:
            samples = row["samples"]
            first, second = samples[1:3]
            first["mediaPositionMs"] -= 500
            self.assertEqual(500, audit(report)["windowTelemetry"][0 if row["feeds"] == 1 else 1]
                             ["maxAbsIntervalDriftMs"])
            # Each point can be within 500 ms of its cumulative target while
            # the interval in between reveals a full second of catch-up.
            second["mediaPositionMs"] += 500
            with self.assertRaisesRegex(ValueError, "catch-up"):
                audit(report)
            second["mediaPositionMs"] -= 500
            first["mediaPositionMs"] += 500
            for idx, key, value in ((1, "mediaPositionMs", 10000), (1, "mediaPositionMs", 9999),
                                    (1, "mediaPositionMs", True), (0, "mediaPositionMs", 10001),
                                    (-1, "mediaPositionMs", 99999), (1, "mediaPlaying", 1),
                                    (1, "mediaOwnerId", 52), (1, "avcGeneration", 13)):
                old = samples[idx].copy()
                samples[idx][key] = value
                with self.subTest(feeds=row["feeds"], key=key, value=value), self.assertRaises(ValueError):
                    audit(report)
                samples[idx] = old
            del samples[2]["mediaPositionMs"]
            with self.assertRaisesRegex(ValueError, "Missing or reversed"):
                audit(report)
            samples[2]["mediaPositionMs"] = 25000
        for sample in report["resourceWindows"][1]["samples"]:
            sample["mediaOwnerId"] = 52
        with self.assertRaisesRegex(ValueError, "Different AVC programme"):
            audit(report)

    def test_avc_thread_counters_are_optional_scoped_deltas_only(self):
        report = fixture()
        row = report["resourceWindows"][1]
        report.update(workload="RACE", order=[4], resourceWindows=[row], sampleClockVersion=1,
                      initialPositionMs=0, replayDurationMs=66000)
        row.update(positionMs=1000, measuredPositionMs=1000, endPositionMs=61000,
                   remainingMs=5000, expectedAdvanceMs=60000, mediaAdvanceMs=60000, clockVerified=True)
        samples = row["samples"]
        stages = ("extract", "pack", "unpack", "i420", "render", "swap")
        for i, sample in enumerate(samples):
            sample.update(mediaOwnerId=15, mediaPositionMs=1000 + sample["elapsedMs"], mediaPlaying=True,
                          avcAppCpu=dict(scope="APP_THREAD_CPU", available=True,
                                         **{stage: dict(cpuNs=800 + i*n, calls=5+i)
                                            for n, stage in enumerate(stages, 1)}))
        with self.assertRaisesRegex(ValueError, "verified AVC sample clock"):
            audit(report)
        row.update(frameSource="AVC_MOVING_TEXTURE", avcGeneration=12)
        for sample in samples:
            sample.update(avcGeneration=12, avcProgrammeOwnerId=15, avcProgrammeVisible=True,
                          detachedAvcProgramme=False, avcDescriptors=3, parkedAvcPlayers=0, avcGaps=0, dropped=0)
        result = audit(report)
        cpu = result["windowTelemetry"][0]["avcAppCpu"]
        self.assertEqual("APP_THREAD_CPU", cpu["scope"])
        self.assertTrue(cpu["available"])
        self.assertEqual("NOT_MEASURED", cpu["gpuExecution"])
        self.assertEqual("NOT_MEASURED", cpu["codecExecution"])
        self.assertEqual({stage: dict(cpuNs=12*n, calls=12) for n, stage in enumerate(stages, 1)}, cpu["deltas"])
        point = samples[4]
        receipt = point["avcAppCpu"]
        for target, field, invalid in ((point, "avcGeneration", 13), (point, "mediaOwnerId", 16),
                                       (receipt, "scope", "GPU"), (receipt, "available", 1),
                                       (receipt, "available", False), (receipt, "i420", None),
                                       (receipt["render"], "cpuNs", -1), (receipt["pack"], "calls", True),
                                       (receipt["swap"], "calls", 1), (receipt["unpack"], "cpuNs", 2),
                                       (receipt["extract"], "calls", 8)):
            original = target[field]
            target[field] = invalid
            with self.subTest(field=field, invalid=invalid), self.assertRaises(ValueError):
                audit(report)
            target[field] = original
        del point["avcAppCpu"]
        with self.assertRaisesRegex(ValueError, "invalid AVC CPU sample"):
            audit(report)
        point["avcAppCpu"] = receipt
        samples[-1]["avcAppCpu"]["available"] = False
        missing_time = audit(report)["windowTelemetry"][0]["avcAppCpu"]
        self.assertFalse(missing_time["available"])
        self.assertTrue(all(s == dict(cpuNs=None, calls=12) for s in missing_time["deltas"].values()))
        for sample in samples:
            del sample["avcAppCpu"]
        baseline = audit(report)
        self.assertNotIn("avcAppCpu", baseline["windowTelemetry"][0])
        for key in ("withinCpuAndPss", "physicalAcceptance", "observedCpuPct"):
            self.assertEqual(baseline[key], result[key])

    def test_race_clock_checks_actual_replay_remaining(self):
        report = fixture()
        row = report["resourceWindows"][1]
        report.update(workload="RACE", order=[4], resourceWindows=[row],
                      initialPositionMs=0, replayDurationMs=66000)
        row.update(positionMs=1000, measuredPositionMs=1000, endPositionMs=60500,
                   remainingMs=5500, expectedAdvanceMs=60000, mediaAdvanceMs=59500, clockVerified=True)
        self.assertEqual("VERIFIED", audit(report)["clockEvidence"])
        report["replayDurationMs"] += 1
        row["remainingMs"] += 1
        with self.assertRaisesRegex(ValueError, "ended early"):
            audit(report)

    def test_pair_checks_measured_start_after_inventory(self):
        from copy import deepcopy
        control = fixture()
        row = control["resourceWindows"][1]
        control.update(workload="RACE", order=[4], resourceWindows=[row], initialPositionMs=0,
                       replayDurationMs=66000, inputChannels=list(range(4)), tv=False,
                       layout="MAIN", mapMode="TRACK", tower=True, thermalAdaptation=False)
        row.update(positionMs=1000)
        candidate = deepcopy(control)
        row.update(measuredPositionMs=1000, endPositionMs=61000, remainingMs=5000,
                   expectedAdvanceMs=60000, mediaAdvanceMs=60000, clockVerified=True)
        with self.assertRaisesRegex(ValueError, "clock evidence differs"):
            compare(control, candidate, "repeat")
        other = candidate["resourceWindows"][0]
        other.update(measuredPositionMs=2000, endPositionMs=62000, remainingMs=4000,
                     expectedAdvanceMs=60000, mediaAdvanceMs=60000, clockVerified=True)
        self.assertEqual("VERIFIED", compare(control, candidate, "repeat")["clockEvidence"])
        other.update(measuredPositionMs=2001, endPositionMs=62001, remainingMs=3999)
        with self.assertRaisesRegex(ValueError, "Measured replay starts"):
            compare(control, candidate, "repeat")

    def test_matched_pairs_preserve_order_and_reject_confounds(self):
        a,b=fixture(),fixture()
        for report in (a,b):
            report.update(tv=False,layout="MAIN",mapMode="TRACK",tower=True,thermalAdaptation=False,
                          inputChannels=list(range(8)),replayDurationMs=7200000)
            for i,r in enumerate(report["resourceWindows"]):
                r["positionMs"]=i*65000
        b["apkSha256"]="other"
        for r in b["resourceWindows"][::6]:
            r["metrics"]["cpuPct"]=90
            for s in r["samples"]:
                s["processCpuMs"]=s["elapsedMs"]*9//10
        result=compare(a,b)
        self.assertEqual(result["candidateMinusControl"][0]["cpuPctPoints"]["mean"],-10)
        self.assertEqual(result["candidateMinusControl"][5]["cpuPctPoints"]["mean"],0)
        self.assertFalse(result["pairedEnergyAvailable"])
        from copy import deepcopy
        a['run'] = 1
        repeat = deepcopy(a)
        repeat['run'] = 2
        self.assertEqual(compare(a,repeat,"repeat")["experiment"],"repeat")
        with self.assertRaisesRegex(ValueError, 'distinct captures'):
            compare(a,deepcopy(a),"repeat")
        duplicate = deepcopy(repeat)
        duplicate['run'] = 1
        duplicate['resourceWindows'][0]['positionMs'] += 1
        with self.assertRaisesRegex(ValueError, 'distinct captures'):
            compare(a,duplicate,"repeat")
        off=dict(a,mapMode="OFF",tower=False,bothOverlays=False)
        off['run'] = 3
        self.assertEqual(compare(off,a,"overlays")["experiment"],"overlays")
        with self.assertRaises(ValueError):
            compare(a,a,"overlays")
        with self.assertRaises(ValueError):
            compare(a,a)
        with self.assertRaises(ValueError):
            compare(a,dict(b,inputChannels=list(reversed(range(8)))))
        b["resourceWindows"][9]["positionMs"]+=1001
        with self.assertRaises(ValueError):
            compare(a,b)

    def test_heat_drops_and_anchor_integrity(self):
        run=fixture()
        for row in run["resourceWindows"]:
            row.update(matchedAnchorMs=10000,positionMs=10010)
            for i,s in enumerate(row["samples"]):
                s.update(thermalStatus=3 if i>6 else 0,batteryTemperatureTenthsC=300+i,dropped=i)
        observed=audit(run)["windowTelemetry"][0]
        self.assertEqual(observed["firstSevereMs"],35000)
        self.assertEqual(observed["batteryRiseC"],1.2)
        self.assertEqual(observed["dropped"],12)
        run["resourceWindows"][1]["positionMs"]=10501
        with self.assertRaises(ValueError):
            audit(run)
        run["resourceWindows"][1]["positionMs"]=10000
        run["resourceWindows"][0]["samples"][-1]["dropped"]=0
        with self.assertRaises(ValueError):
            audit(run)

    def test_unverified_energy(self):
        result=audit(dict(fixture(),mapMode="TRACK",tower=True))
        self.assertTrue(result['withinCpuAndPss'])
        self.assertFalse(result['energyAvailable'])
        self.assertEqual(result['reverseMinusForwardPctPoints'][8]['high'],0)
        self.assertEqual(result['physicalAcceptance'],'UNVERIFIED')

    def test_missing_or_changed_conditions(self):
        for key, val in [('audioUnderruns',1),('frames',0),('pssKiB',0),('elapsedMs',20_000)]:
            report=fixture()
            report['resourceWindows'][0]['samples'][1][key]=val
            with self.assertRaises(ValueError):
                audit(report)
        report=fixture()
        report['resourceWindows'][-1]['startingThermal']=1
        with self.assertRaises(ValueError):
            audit(report)
        report=fixture()
        report['resourceWindows'].pop()
        with self.assertRaises(ValueError):
            audit(report)

    def test_resource_confounds_preserve_windows_without_qualifying_the_run(self):
        report = dict(fixture(), mapMode="TRACK", tower=True)
        report["resourceWindows"][1]["samples"][0]["deviceEvidence"]["brightnessSetting"] = 42
        report["resourceWindows"][5]["startingThermal"] = 1
        with self.assertRaisesRegex(ValueError, "Conditions changed: brightnessSetting"):
            audit(report)
        observed = audit(report, describe_confounds=True)
        self.assertEqual("UNMATCHED_DIAGNOSTIC", observed["measurementScope"])
        self.assertEqual("UNVERIFIED", observed["physicalAcceptance"])
        self.assertIsNone(observed["withinCpuAndPss"])
        self.assertNotIn("cpuPctByPosition", observed)
        self.assertNotIn("reverseMinusForwardPctPoints", observed)
        self.assertEqual(["Conditions changed: brightnessSetting", "Starting thermal state unmatched"],
                         observed["confounds"])
        row = observed["windowTelemetry"][1]
        self.assertEqual((2, 4, 100, 300000, 24), tuple(row[k] for k in (
            "window", "feeds", "cpuPct", "peakPssKiB", "framesPerSecond")))
        self.assertEqual([42, 80], [sample["brightnessSetting"] for sample in row["sampledConditions"]])
        with TemporaryDirectory() as folder:
            path = Path(folder) / "resource.json"
            path.write_text(json.dumps(report))
            cli = subprocess.run([sys.executable, str(Path(__file__).with_name("a4_resources.py")),
                                  str(path), "--describe-confounds"], capture_output=True, text=True)
            self.assertEqual(1, cli.returncode)
            self.assertEqual(observed["confounds"], json.loads(cli.stdout)["confounds"])
        report["resourceWindows"][1]["metrics"]["peakPssKiB"] = 42
        with self.assertRaisesRegex(ValueError, "Invalid counters"):
            audit(report, describe_confounds=True)

    def test_no_overlay_or_energy_credit_without_evidence(self):
        report=fixture()
        legacy = audit(report)
        self.assertEqual("UNVERIFIED_LEGACY", legacy["overlayEvidence"])
        self.assertIsNone(legacy["withinCpuAndPss"])
        report['bothOverlays']=False
        self.assertIsNone(audit(report)['withinCpuAndPss'])
        report['resourceWindows'][0]['metrics']['resourceScreen']='UNVERIFIED'
        with self.assertRaises(ValueError):
            audit(report)

    def test_standalone_overlay_ceilings_require_consistent_visual_headers(self):
        report = fixture()
        for mode in ("OFF", "TRACK", "EDGE", "PIT"):
            for tower in (False, True):
                both = mode != "OFF" and tower
                run = dict(report, mapMode=mode, tower=tower, bothOverlays=both)
                result = audit(run)
                self.assertEqual("VERIFIED", result["overlayEvidence"])
                self.assertIs(True if both else None, result["withinCpuAndPss"])
                self.assertEqual("UNVERIFIED", result["physicalAcceptance"])
                with self.assertRaisesRegex(ValueError, "Overlay mismatch"):
                    audit(dict(run, bothOverlays=not both))
        for patch in (dict(tower=True), dict(mapMode="TRACK"), dict(mapMode="?", tower=True),
                      dict(mapMode="TRACK", tower=1), dict(bothOverlays=1)):
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                audit(dict(report, **patch))

    def test_cycles_reconcile_policy_across_all_device_samples(self):
        report = fixture()
        owners = report["resourceWindows"][0]["samples"][0]["owners"]
        rows = [dict(cycle=i, owners=owners) for i in range(101)]
        for row in rows[::5]:
            row["device"] = dict(pssKiB=100000)
        report.update(workload="CYCLES", completedCycles=100, resourceWindows=rows)
        self.assertEqual("UNVERIFIED_LEGACY", audit(report)["thermalAdaptationEvidence"])
        for row in rows[::5]:
            row["device"]["thermalPlaybackAdaptation"] = False
        self.assertEqual("UNVERIFIED_LEGACY", audit(report)["thermalAdaptationEvidence"])
        middle = rows[55]["device"]
        middle["thermalPlaybackAdaptation"] = True
        with self.assertRaisesRegex(ValueError, "changed during sampling"):
            audit(report)
        report["thermalAdaptation"] = False
        with self.assertRaisesRegex(ValueError, "differs from declared policy"):
            audit(report)
        for value in (0, None, "false"):
            middle["thermalPlaybackAdaptation"] = value
            with self.assertRaisesRegex(ValueError, "thermal adaptation sample"):
                audit(report)
        del middle["thermalPlaybackAdaptation"]
        with self.assertRaisesRegex(ValueError, "thermal adaptation sample"):
            audit(report)
        middle["thermalPlaybackAdaptation"] = False
        with self.assertRaisesRegex(ValueError, "thermal adaptation header"):
            audit(dict(report, thermalAdaptation=0))
        result = audit(report)
        self.assertEqual("VERIFIED", result["thermalAdaptationEvidence"])
        self.assertEqual("UNVERIFIED", result["physicalAcceptance"])

    def test_thermal_policy_generation_rejects_off_on_off_between_samples(self):
        report = fixture()
        report.update(thermalAdaptation=False, thermalPolicyGenerationNs=42)
        samples = [sample for row in report["resourceWindows"] for sample in row["samples"]]
        for sample in samples:
            sample["thermalPolicyGenerationNs"] = 42
        self.assertEqual("VERIFIED", audit(report)["thermalAdaptationEvidence"])
        samples[-1]["thermalPolicyGenerationNs"] = 44
        with self.assertRaisesRegex(ValueError, "generation changed during sampling"):
            audit(report)
        del samples[-1]["thermalPolicyGenerationNs"]
        with self.assertRaisesRegex(ValueError, "Missing thermal policy generation"):
            audit(report)

    def test_sustained_pairs_do_not_invent_thermal_or_energy_deltas(self):
        from copy import deepcopy
        for mode in ("ENDURANCE", "RACE"):
            a = fixture()
            row = a["resourceWindows"][1]
            a.update(workload=mode, order=[4], resourceWindows=[row], tv=False, layout="MAIN",
                     mapMode="TRACK", tower=True, thermalAdaptation=False, initialPositionMs=0,
                     inputChannels=list(range(4)), replayDurationMs=1805000)
            row.update(positionMs=0, requestedMs=1800000)
            row["samples"] = [dict(row["samples"][0], elapsedMs=i*5000, processCpuMs=i*5000,
                                   frames=i*120, thermalStatus=0, energyNwh=500000-i*120, dropped=0)
                              for i in range(361)]
            row["metrics"].update(renderedFrames=43200, wallMs=1800000,
                                  batteryNwhPerFrame=1, batteryNwhPerMinute=1440)
            b = deepcopy(a)
            b["apkSha256"] = "new"
            target = b["resourceWindows"][0]
            target["samples"][-1].update(thermalStatus=3, dropped=7)
            pair = compare(a,b)
            self.assertEqual(pair["candidateTelemetry"]["firstSevereMs"],1800000)
            delta = pair["candidateMinusControl"][0]
            self.assertIsNone(delta["firstSevereMs"])
            self.assertEqual(delta["dropped"],7)
            self.assertEqual(delta["batteryNwhPerMinute"],0)
            target["metrics"]["batteryNwhPerMinute"] = 99
            with self.assertRaises(ValueError):
                compare(a,b)

    def test_steady_rejects_a_change_of_rust_authority(self):
        report=fixture()
        for row in report["resourceWindows"]:
            for sample in row["samples"]:
                sample["owners"]["rustSelectionEnabled"]=True
        audit(report)
        report["resourceWindows"][0]["samples"][3]["owners"]["rustSelectionEnabled"]=False
        with self.assertRaises(ValueError):
            audit(report)

    def test_steady_owner_and_counter_evidence(self):
        for key,value in (("hostGeneration",8),("audioTracks",2),("audioDecoders",2),
                          ("radio",True),("cast",True),("externalDisplay",True),
                          ("selection",True),("videoDecoders",True)):
            report=fixture()
            report["resourceWindows"][0]["samples"][3]["owners"][key]=value
            with self.subTest(key=key), self.assertRaises(ValueError):
                audit(report)
        report=fixture()
        report["resourceWindows"][0]["metrics"]["resourceScreen"]="OVER_LIMIT"
        with self.assertRaises(ValueError):
            audit(report)

    def test_avc_standbys_separate_player_owners_and_descriptors(self):
        report = fixture()
        for row in report["resourceWindows"]:
            if row["feeds"] == 1:
                continue
            row.update(frameSource="AVC_MOVING_TEXTURE", avcGeneration=12)
            for sample in row["samples"]:
                sample.update(parkedAvcPlayers=2, avcDescriptors=row["feeds"] - 3, avcGaps=4, dropped=0)
                sample["owners"]["localPlayers"] = 3
        result = audit(report)["windowTelemetry"]
        self.assertEqual("MEDIA3_OUTPUT", result[0]["frameSource"])
        self.assertEqual("AVC_MOVING_TEXTURE", result[1]["frameSource"])
        self.assertEqual("UNVERIFIED_LEGACY", result[1]["avcProgrammeEvidence"])
        self.assertEqual(1, result[1]["avcDescriptors"])
        self.assertEqual(5, result[2]["avcDescriptors"])
        self.assertEqual(2, result[2]["parkedAvcPlayers"])
        row = report["resourceWindows"][2]
        sample = row["samples"][1]
        for target, key, invalid in ((row, "avcGeneration", 0), (row, "frameSource", "MEDIA3_OUTPUT"),
                                     (sample, "avcDescriptors", 4), (sample, "parkedAvcPlayers", True),
                                     (sample, "avcGaps", 5), (sample, "dropped", 1),
                                     (sample["owners"], "localPlayers", 8), (sample["owners"], "videoDecoders", 2)):
            old = target[key]
            target[key] = invalid
            with self.subTest(key=key), self.assertRaises(ValueError):
                audit(report)
            target[key] = old
        for point in row["samples"]:
            point["avcDescriptors"] = 4
        with self.assertRaises(ValueError):
            audit(report)

    def test_detached_avc_programme_requires_a_stable_owner_and_all_visible_standbys(self):
        from copy import deepcopy
        report = fixture()
        report.update(tv=False, layout="MAIN", mapMode="TRACK", tower=True, thermalAdaptation=False,
                      inputChannels=list(range(8)), replayDurationMs=7200000)
        for row in report["resourceWindows"]:
            row["positionMs"] = 1000
            if row["feeds"] == 1:
                continue
            row.update(frameSource="AVC_MOVING_TEXTURE", avcGeneration=12)
            detached = row["feeds"] == 8
            for sample in row["samples"]:
                sample.update(parkedAvcPlayers=2, avcDescriptors=6 if detached else 1, avcGaps=0, dropped=0,
                              avcProgrammeOwnerId=51, detachedAvcProgramme=detached, avcProgrammeVisible=not detached)
                sample["owners"]["localPlayers"] = 3
        windows = audit(report)["windowTelemetry"]
        self.assertTrue(windows[1]["avcProgrammeVisible"])
        self.assertTrue(windows[2]["detachedAvcProgramme"])
        self.assertEqual(51, windows[2]["avcProgrammeOwnerId"])
        other = deepcopy(report)
        for window in other["resourceWindows"]:
            if window["feeds"] == 8:
                for point in window["samples"]:
                    point.update(detachedAvcProgramme=False, avcProgrammeVisible=True, avcDescriptors=5)
        with self.assertRaisesRegex(ValueError, "Changed AVC programme route"):
            compare(report, other, "repeat")
        row = report["resourceWindows"][2]
        sample = row["samples"][1]
        for target, key, invalid in ((sample, "avcProgrammeOwnerId", 52), (sample, "avcProgrammeVisible", True),
                                     (sample, "detachedAvcProgramme", 1), (sample["owners"], "localPlayers", 4),
                                     (sample["owners"], "audioTracks", 0), (sample["owners"], "audioDecoders", 0),
                                     (sample["owners"], "videoDecoders", 2)):
            old = target[key]
            target[key] = invalid
            with self.subTest(key=key), self.assertRaises(ValueError):
                audit(report)
            target[key] = old
        for key in ("avcProgrammeOwnerId", "detachedAvcProgramme", "avcProgrammeVisible"):
            old = sample.pop(key)
            with self.subTest(missing=key), self.assertRaises(ValueError):
                audit(report)
            sample[key] = old
        omitted = deepcopy(report)
        for point in omitted["resourceWindows"][2]["samples"]:
            for key in ("avcProgrammeOwnerId", "detachedAvcProgramme", "avcProgrammeVisible"):
                del point[key]
        with self.assertRaisesRegex(ValueError, "Unaccounted AVC standby"):
            audit(omitted)
        for point in row["samples"]:
            point["avcDescriptors"] = 5
        with self.assertRaisesRegex(ValueError, "Unaccounted AVC standby"):
            audit(report)
        for point in row["samples"]:
            point.update(detachedAvcProgramme=False, avcProgrammeVisible=True)
        with self.assertRaisesRegex(ValueError, "programme route changed"):
            audit(report)

    def test_cycle_measurements_match_distinct_edits_and_isolate_growth(self):
        from a4_resources import OWNER_COUNTERS
        report=fixture()
        owners=report["resourceWindows"][0]["samples"][0]["owners"]
        rows=[dict(cycle=i,owners=owners,selectionTrace=i*2) for i in range(101)]
        for i,row in enumerate(rows):
            if i:
                row["addTrace"]=i*2-1
            if i%5==0:
                row["device"]=dict(elapsedMs=1000*i,pssKiB=100000 + (5000 if i==60 else 0))
                row["memoryOwners"]=dict.fromkeys(OWNER_COUNTERS,0)
        report.update(workload="CYCLES",cycleEvidenceVersion=1,completedCycles=100,resourceWindows=rows)
        self.assertEqual("OBSERVED",audit(report)["cycleOwnership"])
        self.assertIsNone(audit(report)["admissionForecastBytes"])
        for index, row in enumerate(rows[::5]):
            row["memoryOwners"].update(optionalReservedBytes=2 if index == 2 else 0,
                mandatoryReservedBytes=1, optionalPeakReservedBytes=index, mandatoryPeakReservedBytes=1)
        result = audit(report)
        self.assertEqual("OBSERVED", result["cycleOwnership"])
        self.assertEqual(1, result["admissionForecastBytes"]["optional"]["activeSamples"])
        self.assertNotIn("optionalPeakReservedBytes", result["ownerSeries"])
        rows[10]["memoryOwners"]["optionalReservedBytes"] = 3
        with self.assertRaisesRegex(ValueError, "Inconsistent reservation peak"):
            audit(report)
        rows[10]["memoryOwners"]["optionalReservedBytes"] = 2
        owners["selection"]=True
        self.assertEqual("REVIEW",audit(report)["cycleOwnership"])
        owners["rustSelectionEnabled"]=True
        with self.assertRaises(ValueError):
            audit(report)
        owners["selection"]=False
        self.assertTrue(audit(report)["rustSelectionEnabled"])
        for row in rows[::5]:
            row["memoryOwners"]["allocatorUsedBytes"]=row["cycle"]*4096
        rows[-1]["memoryOwners"].update(graphicsPending=1,allocatorFailures=1)
        result=audit(report)
        self.assertEqual(["allocatorUsedBytes"],result["risingSeries"])
        self.assertEqual(4096,result["ownerSeries"]["allocatorUsedBytes"]["perCycle"])
        self.assertEqual(["allocatorFailures","graphicsPending"],result["retirementFlags"])
        self.assertEqual("REVIEW",result["cycleOwnership"])
        from a4_resources import AVC_COUNTERS
        self.assertNotIn("AVC_DIRECTOwnedBytes", result["ownerSeries"])
        for row in rows[::5]:
            row["memoryOwners"].update(dict.fromkeys(AVC_COUNTERS, 0))
            row["memoryOwners"]["AVC_DIRECTOwnedBytes"] = row["cycle"] * 128
        result = audit(report)
        self.assertIn("AVC_DIRECTOwnedBytes", result["risingSeries"])
        self.assertEqual(128, result["ownerSeries"]["AVC_DIRECTOwnedBytes"]["perCycle"])
        rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"] = 1
        with self.assertRaises(ValueError):
            audit(report)
        del rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"]
        with self.assertRaises(ValueError):
            audit(report)
        rows[0]["memoryOwners"]["AVC_TEXTURE_PAYLOADPinnedBytes"] = 0
        for target,field,value in [(rows[88],"addTrace",176),(rows[3],"selectionTrace",5),
                (rows[40]["device"],"elapsedMs",35000),(rows[45]["memoryOwners"],"decoderTextures",False),
                (rows[50]["memoryOwners"],"graphicsFailures",2),(rows[25]["memoryOwners"],"SIDECARPinnedBytes",1)]:
            old=target[field]
            target[field]=value
            with self.subTest(field=field),self.assertRaises(ValueError):
                audit(report)
            target[field]=old
        del report["cycleEvidenceVersion"]
        with self.assertRaises(ValueError):
            audit(report)

    def test_retirement(self):
        report=fixture()
        report.update(workload='CYCLES',completedCycles=100,resourceWindows=[
            dict(cycle=i,owners=dict(videoDecoders=1,localPlayers=1,audioTracks=1,audioDecoders=1,
                                    hostGeneration=7,cast=False,radio=False,externalDisplay=False,selection=False),
                 device=dict(pssKiB=100000+i)) for i in range(101)])
        self.assertEqual(audit(report)['settledDeltaKiB'],90)
        self.assertEqual(audit(report)['cycleOwnership'],'UNVERIFIED_LEGACY')
        report['resourceWindows'][19]['owners']['localPlayers']=2
        with self.assertRaises(ValueError):
            audit(report)
