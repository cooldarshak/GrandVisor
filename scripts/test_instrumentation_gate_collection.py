"""Exercise the actual mandatory runner against deterministic fake adb results."""
import os
import re
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
RUNNER = ROOT / "scripts/run_rendernode_instrumentation.sh"
SPRITE_TEST_COUNT = len(re.findall(r"@Test\s+fun\s+", (ROOT /
    "app/src/androidTest/java/app/grandvisor/OverlaySpriteRendererAndroidTest.kt").read_text()))

class InstrumentationGateCollectionTest(unittest.TestCase):
    def run_runner(self, failures, tls_only=False, missing_map="", missing_long="", minified=False, mode="full", hang_gate="", missing_codec="", emulator_codec=False, historical_baseline="", install_fault=""):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for path in ("app/build/outputs/apk/debug/app-debug.apk",
                         "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
                         "app/build/outputs/apk/benchmark/app-benchmark.apk",
                         "baseline.apk"):
                target = root / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"fixture")
            aapt = root / "sdk/build-tools/36.0.0/aapt"
            aapt.parent.mkdir(parents=True)
            aapt.write_text("#!/usr/bin/env bash\n" +
                            'package=app.grandvisor\n' +
                            'if [[ "$*" == *baseline.apk && -n "$HISTORICAL_BASELINE" ]]; then package=$HISTORICAL_BASELINE; fi\n' +
                            'echo "package: name=\'$package\' versionCode=\'100001\'"\n')
            aapt.chmod(0o755)
            adb = root / "adb"
            adb.write_text("""#!/usr/bin/env bash
case "$*" in
  'shell getprop sys.boot_completed') echo 1 ;;
  'shell getprop ro.build.version.sdk') echo 31 ;;
  'shell getprop ro.kernel.qemu') echo "$EMULATOR_CODEC" ;;
  'shell run-as app.grandvisor cat files/g0-upgrade-marker'|'shell run-as app.legacyviewer_custom cat files/g0-upgrade-marker'|'shell run-as app.pitlane_custom cat files/g0-upgrade-marker')
    [[ "$INSTALL_FAULT" != lost-marker ]] || exit 1
    echo g0-baseline ;;
  'install -r '*)
    if [[ "$*" == *app-debug.apk ]]; then touch "$INSTALL_STATE"; fi ;;
  'shell pm path app.grandvisor')
    if [[ -f "$INSTALL_STATE" || "$INSTALL_FAULT" == preinstalled ]]; then echo package:/data/app/grandvisor/base.apk; fi ;;
  'shell pm path app.legacyviewer_custom'|'shell pm path app.pitlane_custom')
    [[ "$INSTALL_FAULT" != missing-old ]] || exit 0
    echo "package:/data/app/$HISTORICAL_BASELINE/base.apk" ;;
  'shell run-as app.grandvisor test ! -e files/g0-upgrade-marker')
    [[ "$INSTALL_FAULT" != leaked-marker ]] || exit 1 ;;
  'shell pm list packages -U --user 0 app.legacyviewer_custom'|'shell pm list packages -U --user 0 app.pitlane_custom') echo "package:$HISTORICAL_BASELINE uid:10101" ;;
  'shell pm list packages -U --user 0 app.grandvisor')
    if [[ "$INSTALL_FAULT" == same-uid ]]; then echo 'package:app.grandvisor uid:10101';
    elif [[ "$INSTALL_FAULT" != missing-uid ]]; then echo 'package:app.grandvisor uid:10102'; fi ;;
  'shell am instrument '*)
    while [[ "$1" != "-e" ]]; do shift; done
    name="${3##*.}"
    if [[ "$name" == "OverlayProductionComparisonAndroidTest" ]]; then
      scope="${6}"
      echo "$scope" > "$CURRENT_SCOPE"
      if [[ " $* " == *" -e overlayProof cadence50 "* ]]; then
        echo cadence50 > "$CURRENT_PROOF"
        echo "$name-$scope-cadence50" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof history50 "* ]]; then
        echo history50 > "$CURRENT_PROOF"
        echo "$name-$scope-history50" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof raw25 "* || " $* " == *" -e overlayProof raw50 "* ]]; then
        family="${9}"
        echo "$family" > "$CURRENT_PROOF"
        echo "$name-$scope-$family" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof surface25 "* ]]; then
        echo surface25 > "$CURRENT_PROOF"
        echo "$name-$scope-surface25" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof coord25 "* ]]; then
        echo coord25 > "$CURRENT_PROOF"
        echo "$name-$scope-coord25" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof atlas25 "* ]]; then
        echo atlas25 > "$CURRENT_PROOF"
        echo "$name-$scope-atlas25" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof surface50 "* ]]; then
        echo surface50 > "$CURRENT_PROOF"
        echo "$name-$scope-surface50" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof coord50 "* ]]; then
        echo coord50 > "$CURRENT_PROOF"
        echo "$name-$scope-coord50" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof atlas50 "* ]]; then
        echo atlas50 > "$CURRENT_PROOF"
        echo "$name-$scope-atlas50" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof full25 "* || " $* " == *" -e overlayProof full50 "* ]]; then
        family="${9}"
        echo "$family" > "$CURRENT_PROOF"
        echo "$name-$scope-$family" >> "$CALLS"
      elif [[ " $* " == *" -e overlayProof long50 "* ]]; then
        echo long50 > "$CURRENT_PROOF"
        echo "$name-$scope-long50" >> "$CALLS"
      else
        echo smoke25 > "$CURRENT_PROOF"
        echo "$name-$scope" >> "$CALLS"
      fi
    else
      echo "$name" >> "$CALLS"
    fi
    case ",$FAILURES," in
      *",$name,"*) echo 'FAILURES!!!'; exit 1 ;;
    esac
    case "$name" in
      OverlaySpriteRendererAndroidTest) echo "OK ($SPRITE_TEST_COUNT tests)" ;;
      ArchitectureG0AndroidTest|NativePlanVTimingAndroidTest) echo 'OK (4 tests)' ;;
      ArchitectureGBAndroidTest) echo 'OK (15 tests)' ;;
      PlanJProductionAndroidTest) echo 'OK (7 tests)' ;;
      SingleFeedRelayoutAndroidTest) echo 'OK (3 tests)' ;;
      PlanA2SelectionShadowObserverAndroidTest) echo 'OK (4 tests)' ;;
      PlanA2NativeSessionShadowAndroidTest) echo 'OK (7 tests)' ;;
      ArchitectureGAAndroidTest|OverlayRetainedRenderNodeAndroidTest|ArchiveSegmentDeliveryAndroidTest|PitwallTlsAndroidTest|SurfaceDecoderSceneInstrumentationTest|HevcSingleDecoderInstrumentationTest) echo 'OK (2 tests)' ;;
      ArchiveStartupPlaybackAndroidTest) echo 'OK (5 tests)' ;;
      HudPanelParityAndroidTest) echo 'OK (3 tests)' ;;
      BakedCastCaptureAndroidTest) echo 'OK (4 tests)' ;;
      *) echo 'OK (1 test)' ;;
    esac ;;
  'logcat -d -s GrandVisorHevcProof:I '*)
    kind=HARDWARE; hw=true; evidence=PASS
    if [[ "$EMULATOR_CODEC" == 1 ]]; then kind=EMULATOR; hw=false; evidence=NOT_TESTED; fi
    if [[ "$MISSING_CODEC" != single ]]; then
      for asset in reassembled.mp4 reassembled_2x2.mp4; do
        echo "SYNTHETIC_SINGLE_${kind}_DECODER_PASS asset=$asset decoder=c2.android.hevc.decoder hardwareAccelerated=$hw hardwareProof=$evidence"
      done
    fi ;;
  'logcat -d -s GrandVisorHevcMedia3:I '*)
    if [[ "$MISSING_CODEC" != composed ]]; then
      if [[ "$EMULATOR_CODEC" == 1 ]]; then
        echo "MEDIA3_COMPOSED_CMAF_EMULATOR_PASS decoder=c2.android.hevc.decoder hardwareAccelerated=false hardwareProof=NOT_TESTED"
      else
        echo "MEDIA3_COMPOSED_CMAF_PASS decoder=fixture.hardware.hevc hardwareAccelerated=true hardwareProof=PASS"
      fi
    fi ;;
  'logcat -d -s PitwallPlanI:I '*)
    for host in CONTROL RAW COMBINED_RAW HWUI COMBINED_HWUI; do
      [[ "$MISSING_LONG" == ORACLE && "$host" == HWUI ]] && continue
      echo "PLAN_I_CLEAR_ORACLE host=$host forwardCorrectUpperMs=10 backwardCorrectUpperMs=20 settledParity=PASS qualification=CLEAR_SCREENSHOT_PROXY_NOT_SCANOUT"
    done ;;
  'logcat -d -s PitwallMinifiedProof:I '*) echo MINIFIED_NATIVE_RUNTIME_OK ;;
  'logcat -d -s PitwallLatchProof:I '*) echo LATCH_PROOF_ACTIVE ;;
  'logcat -d -s PitwallArchiveProof:I '*) echo ARCHIVE_MATCHED_SUMMARY; echo ARCHIVE_VISIBLE_HANDOFF; echo ARCHIVE_VISIBLE_ROLLBACK; echo ARCHIVE_PROGRESSIVE_DECODE_PARITY ;;
  'logcat -d -s PitwallCastProof:I '*) echo BAKED_REAL_AV_PROOF ;;
  'logcat -d -s PitwallR4Soak:I '*) echo R4_ROUTE_SOAK_COMPLETE ;;
  'logcat -d -s PitwallOverlayTrial:I '*)
    scope="$(cat "$CURRENT_SCOPE")"
    if [[ "$(cat "$CURRENT_PROOF")" == raw50 || "$(cat "$CURRENT_PROOF")" == raw25 ]]; then
      family="$(cat "$CURRENT_PROOF")"
      max=2
      if [[ "$scope" == BOTH ]]; then max=3; fi
      for ordinal in $(seq 1 "$max"); do
        echo "trial=$ordinal map=TRACK fixture=clear scope=$scope proof=$family fullRawViews=1"
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == full25 || "$(cat "$CURRENT_PROOF")" == full50 ]]; then
      family="$(cat "$CURRENT_PROOF")"
      max=9; [[ "$scope" == BOTH ]] && max=15; [[ "$scope" == OFF ]] && max=1
      for ordinal in $(seq 1 "$max"); do
        echo "trial=$ordinal fixture=22drivers_22rows_clear_atlas${family:4} scope=$scope proof=$family "
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "surface50" ]]; then
      max=1
      if [[ "$scope" == BOTH ]]; then max=2; fi
      for strategy in $(seq 0 "$max"); do
        echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=$scope proof=surface50 panelStrategy=$strategy panelActive=1"
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "coord50" ]]; then
      for trial in 1 2 3 4; do
        requested=false; [[ "$trial" == 2 || "$trial" == 3 ]] && requested=true
        echo "trial=$trial map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=BOTH proof=coord50 coordinatedRequested=$requested overlaySwaps=10"
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "atlas50" ]]; then
      if [[ "$MISSING_LONG" != "ATLAS" ]]; then
        max=7
        if [[ "$scope" == TOWER ]]; then max=8; fi
        for ordinal in $(seq 1 "$max"); do
          echo "trial=$ordinal map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=$scope proof=atlas50 atlasRequested=true"
        done
      fi
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "surface25" ]]; then
      max=1
      if [[ "$scope" == BOTH ]]; then max=2; fi
      for strategy in $(seq 0 "$max"); do
        echo "map=TRACK fixture=22drivers_22rows_clear_atlas25 scope=$scope proof=surface25 panelStrategy=$strategy panelActive=1"
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "coord25" ]]; then
      for trial in 1 2 3 4; do
        requested=false; [[ "$trial" == 2 || "$trial" == 3 ]] && requested=true
        echo "trial=$trial map=TRACK fixture=22drivers_22rows_clear_atlas25 scope=BOTH proof=coord25 coordinatedRequested=$requested overlaySwaps=10"
      done
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "atlas25" ]]; then
      if [[ "$MISSING_LONG" != "ATLAS" ]]; then
        max=7
        if [[ "$scope" == TOWER ]]; then max=8; fi
        for ordinal in $(seq 1 "$max"); do
          echo "trial=$ordinal map=TRACK fixture=22drivers_22rows_clear_atlas25 scope=$scope proof=atlas25 atlasRequested=true"
        done
      fi
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "cadence50" ]]; then
      if [[ "$MISSING_LONG" != "CADENCE" ]]; then
        for entry in "FULL 15000000 false" "FULL 30000000 false" "FULL 45000000 false" "SAMPLE_ONLY 15000000 false" "FULL 15000000 true"; do
          read -r mode interval frozen <<< "$entry"
          echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=BOTH mapBackend=COMPOSE towerBackend=COMPOSE foreground=$mode rowOffscreen=true intervalNs=$interval frozen=$frozen proof=cadence50"
        done
      fi
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "history50" ]]; then
      if [[ "$MISSING_LONG" != "HISTORY" ]]; then
        echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=BOTH mapBackend=COMPOSE towerBackend=COMPOSE foreground=FULL rowOffscreen=true intervalNs=15000000 frozen=false proof=history50"
        echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=BOTH mapBackend=COMPOSE towerBackend=COMPOSE foreground=RETAINED rowOffscreen=false intervalNs=15000000 frozen=false proof=history50"
      fi
      exit 0
    fi
    if [[ "$(cat "$CURRENT_PROOF")" == "long50" ]]; then
      if [[ "$scope" != "$MISSING_LONG" ]]; then
        trials="1"
        if [[ "$scope" == "BOTH" ]]; then trials="1 2 3"; fi
        if [[ "$scope" == "MAP" ]]; then
          for mode in FULL STATIC_ONLY DOTS_ONLY RETAINED; do
            echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=MAP mapBackend=COMPOSE towerBackend=COMPOSE foreground=$mode rowOffscreen=true intervalNs=15000000 frozen=false proof=long50"
          done
        elif [[ "$scope" == "TOWER" ]]; then
          for offscreen in true false; do
            echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=TOWER mapBackend=COMPOSE towerBackend=COMPOSE foreground=FULL rowOffscreen=$offscreen intervalNs=15000000 frozen=false proof=long50"
          done
        else
          for i in $trials; do
            echo "map=TRACK fixture=22drivers_22rows_clear_atlas50 scope=$scope"
          done
        fi
      fi
      exit 0
    fi
    maps="TRACK EDGE PIT"
    trials="1 2 3 4 5 6"
    if [[ "$scope" == "TOWER" || "$scope" == "OFF" ]]; then maps="TRACK"; fi
    if [[ "$scope" == "OFF" ]]; then trials="1 2"; fi
    for map in $maps; do
      if [[ "$scope:$map" != "$MISSING_MAP" ]]; then
        for i in $trials; do
          echo "map=$map fixture=22drivers_22rows_clear2tile scope=$scope"
        done
      fi
    done ;;
esac
exit 0
""")
            adb.chmod(0o755)
            sleep = root / "sleep"
            sleep.write_text("#!/bin/sh\nexit 0\n")
            sleep.chmod(0o755)
            # Even a stray OK footer cannot convert a hung test into a pass.
            real_timeout = __import__("shutil").which("timeout")
            watchdog = root / "timeout"
            watchdog.write_text("#!/usr/bin/env bash\n" +
                'if [[ -n "$HANG_GATE" && "$*" == *"am instrument"* && "$*" == *"$HANG_GATE"* ]]; then\n' +
                '  echo "OK (1 test)"; exit 124\nfi\n' +
                'exec "' + real_timeout + '" "$@"\n')
            watchdog.chmod(0o755)
            calls = root / "calls"
            calls.touch()
            env = dict(os.environ, PATH=str(root)+os.pathsep+os.environ["PATH"],
                       RUNNER_TEMP=str(root), ANDROID_SDK_ROOT=str(root/"sdk"),
                       HISTORICAL_BASELINE=historical_baseline, INSTALL_FAULT=install_fault,
                       INSTALL_STATE=str(root/"installed"), PITWALL_G0_BASELINE_APK=str(root/"baseline.apk"),
                       SPRITE_TEST_COUNT=str(SPRITE_TEST_COUNT), CALLS=str(calls), FAILURES=",".join(failures), HANG_GATE=hang_gate,
                       MISSING_MAP=missing_map, MISSING_LONG=missing_long, CURRENT_SCOPE=str(root/"scope"),
                       CURRENT_PROOF=str(root/"proof"), PITWALL_TEST_PROFILE="",
                       PITWALL_MINIFIED_NATIVE_PROOF="1" if minified else "0",
                       MISSING_CODEC=missing_codec, EMULATOR_CODEC="1" if emulator_codec else "0")
            result = subprocess.run(["bash", str(RUNNER)] + (["tls-only"] if tls_only else [mode]),
                                    cwd=root, env=env, capture_output=True, text=True, timeout=60)
            if hang_gate:
                timings=(root/"pitwall-gate-timings.tsv").read_text()
                self.assertIn("TIMEOUT",timings)
                self.assertNotIn("\tPASS", "\n".join(line for line in timings.splitlines() if hang_gate in line))
                self.assertTrue(list(root.glob("pitwall-gate-timeout-*.txt")))
            return result, calls.read_text().splitlines()

    def test_same_package_upgrade_requires_retained_data(self):
        result, _ = self.run_runner([], mode="integration")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("G0 signed upgrade/data retention PASS", result.stdout)
        self.assertNotIn("G0 separate install/package data isolation PASS", result.stdout)
        result, _ = self.run_runner([], mode="integration", install_fault="lost-marker")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("G0 signed upgrade/data retention PASS", result.stdout)

    def test_historical_package_requires_real_separate_install_isolation(self):
        for baseline in ("app.legacyviewer_custom", "app.pitlane_custom"):
            with self.subTest(baseline=baseline):
                result, _ = self.run_runner([], mode="integration", historical_baseline=baseline)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("G0 separate install/package data isolation PASS (not an upgrade)", result.stdout)
                self.assertNotIn("G0 signed upgrade/data retention PASS", result.stdout)
                for fault in ("preinstalled", "lost-marker", "missing-old", "leaked-marker", "same-uid", "missing-uid"):
                    with self.subTest(fault=fault):
                        result, _ = self.run_runner([], mode="integration", historical_baseline=baseline, install_fault=fault)
                        self.assertNotEqual(0, result.returncode)
                        self.assertNotIn("G0 separate install/package data isolation PASS", result.stdout)
                        self.assertNotIn("G0 signed upgrade/data retention PASS", result.stdout)

    def test_unknown_historical_package_is_rejected(self):
        result, _ = self.run_runner([], mode="integration", historical_baseline="app.unrelated")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("G0 separate install/package data isolation PASS", result.stdout)


    def test_missing_clear_oracle_is_mandatory(self):
        result,_=self.run_runner([],mode="integration",missing_long="ORACLE")
        self.assertNotEqual(0,result.returncode)
        self.assertIn("HudPanelParityAndroidTest",result.stderr)

    def test_clear_emulator_codec_evidence_is_required(self):
        result, _ = self.run_runner([], mode="integration", emulator_codec=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        for missing, marker in (("single", "SingleDecoderEvidence"), ("composed", "ComposedDecoderEvidence")):
            result, _ = self.run_runner([], mode="integration", emulator_codec=True, missing_codec=missing)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(marker, result.stderr)

    def test_parallel_partition_matches_serial_calls(self):
        from collections import Counter
        result, serial = self.run_runner([], minified=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        combined = []
        from emulator_shards import shards
        for mode in shards(True):
            result, calls = self.run_runner([], minified=True, mode=mode)
            self.assertEqual(result.returncode, 0, result.stderr)
            combined.extend(calls)
        self.assertEqual(Counter(serial), Counter(combined))

    def test_watchdog_timeout_is_hard_failure(self):
        result, calls = self.run_runner([], minified=True, mode="minified",
                                       hang_gate="MinifiedNativeRuntimeAndroidTest")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("INSTRUMENTATION_TIMEOUT", result.stderr)
        self.assertNotIn("retrying", result.stdout)
        self.assertIn("Mandatory instrumentation failed: MinifiedNativeRuntimeAndroidTest", result.stderr)

    def test_parallel_shard_missing_evidence_fails(self):
        result, _ = self.run_runner([], missing_long="HISTORY", mode="history-cadence")
        self.assertNotEqual(result.returncode, 0)
        result, _ = self.run_runner([], missing_map="MAP:PIT", mode="smoke25")
        self.assertNotEqual(result.returncode, 0)

    def test_all_independent_failures_are_collected_without_publishing(self):
        failed = ["ArchitectureGBAndroidTest", "SceneAsyncTextureLatchAndroidTest"]
        result, calls = self.run_runner(failed)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(calls), len(__import__("emulator_shards").expected_gates("full",False)))
        self.assertEqual(len(set(calls)), len(__import__("emulator_shards").expected_gates("full",False)))
        self.assertEqual(calls[-1], "PitwallTlsAndroidTest")
        for name in failed:
            self.assertIn("Mandatory instrumentation failed: " + name, result.stderr)

    def test_minified_native_runtime_is_independently_mandatory(self):
        result, calls = self.run_runner([], minified=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("R4RouteOwnershipSoakAndroidTest",calls)
        self.assertEqual(calls[-1],"MinifiedNativeRuntimeAndroidTest")
        result, calls = self.run_runner(["MinifiedNativeRuntimeAndroidTest"], minified=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Mandatory instrumentation failed: MinifiedNativeRuntimeAndroidTest", result.stderr)

    def test_all_passing_and_tls_only_failure(self):
        result, calls = self.run_runner([])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(calls), len(__import__("emulator_shards").expected_gates("full",False)))
        result, calls = self.run_runner(["ArchitectureGAAndroidTest"], tls_only=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["ArchitectureG0AndroidTest", "ArchitectureGAAndroidTest",
                                 "ArchitectureGBAndroidTest", "NativePlanVTimingAndroidTest",
                                 "NativePlanVPrefixDigestAndroidTest", "PlanA2NativeSessionShadowAndroidTest",
                                 "PlanA2SelectionShadowObserverAndroidTest", "OverlaySpriteRendererAndroidTest",
                                 "PlanJProductionAndroidTest", "PitwallTlsAndroidTest"])
        self.assertIn("Mandatory instrumentation failed: ArchitectureGAAndroidTest", result.stderr)

    def test_plan_j_production_gate_is_mandatory(self):
        result,calls=self.run_runner(["PlanJProductionAndroidTest"],tls_only=True)
        self.assertNotEqual(result.returncode,0)
        self.assertIn("PlanJProductionAndroidTest",calls)
        self.assertIn("Mandatory instrumentation failed: PlanJProductionAndroidTest",result.stderr)

    def test_missing_map_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_map="MAP:PIT")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(len(calls), len(__import__("emulator_shards").expected_gates("full",False)))
        self.assertIn("Mandatory instrumentation failed: OverlayProductionComparisonEvidence-MAP-PIT", result.stderr)

    def test_missing_track_ablation_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="MAP")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-MAP-long50", calls)
        self.assertIn("Mandatory instrumentation failed: OverlayProductionTrackForegroundEvidence-RETAINED", result.stderr)

    def test_missing_tower_offscreen_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="TOWER")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-TOWER-long50", calls)
        self.assertIn("Mandatory instrumentation failed: OverlayProductionTowerOffscreenEvidence-false", result.stderr)

    def test_missing_history_proof_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="HISTORY")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-BOTH-history50", calls)
        self.assertIn("Mandatory instrumentation failed: OverlayProductionHistory50Evidence-RETAINED", result.stderr)

    def test_missing_cadence_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="CADENCE")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-BOTH-cadence50", calls)
        self.assertIn("Mandatory instrumentation failed: OverlayProductionCadence50Evidence-FULL-30000000-false", result.stderr)

    def test_missing_atlas_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="ATLAS", mode="hud50")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-MAP-atlas50", calls)
        self.assertIn("OverlayProductionAtlas50Evidence-MAP-1", result.stderr)

    def test_missing_long_evidence_is_fatal(self):
        result, calls = self.run_runner([], missing_long="BOTH")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("OverlayProductionComparisonAndroidTest-BOTH-long50", calls)
        self.assertIn("Mandatory instrumentation failed: OverlayProductionLong50Evidence-BOTH", result.stderr)

if __name__ == "__main__":
    unittest.main()
