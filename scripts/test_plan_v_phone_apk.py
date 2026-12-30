import unittest
import os
import json
import re
import subprocess
from xml.etree import ElementTree
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import plan_v_phone_apk as v
import plan_v_phone_instrumentation as instrumentation


class PlanVPhoneApkTest(unittest.TestCase):
    def test_pilot_uses_nonexecutable_checkout_wrapper_and_explicit_override(self):
        source = Path(__file__).resolve().parents[1] / "experiments/plan-a21-native-player/verify-and-package.sh"
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            pilot = root / "pilot"
            (pilot / "native").mkdir(parents=True)
            script = pilot / "verify-and-package.sh"
            script.write_bytes(source.read_bytes())
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            tools = root / "bin"
            tools.mkdir()
            cargo = tools / "cargo"
            cargo.write_text('#!/bin/bash\nif [[ "$1" == ndk ]]; then\n'
                             '  for abi in arm64-v8a armeabi-v7a x86 x86_64; do\n'
                             '    mkdir -p "out/$abi"; echo test > "out/$abi/libgrandvisor_player_pilot.so"\n'
                             '  done\nfi\n')
            cargo.chmod(0o755)
            ndk = root / "ndk"
            nm = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
            nm.parent.mkdir(parents=True)
            nm.write_text("#!/bin/bash\necho Java_app_grandvisor_playerpilot_PilotActivity_nativePlay\n")
            nm.chmod(0o755)
            wrapper = root / "gradlew"
            wrapper.write_text('#!/bin/bash\nprintf "%s\\n" "$@" > "$RECEIPT"\n')
            wrapper.chmod(0o644)
            receipt = root / "receipt"
            env = dict(os.environ, ANDROID_NDK_HOME=str(ndk), RECEIPT=str(receipt),
                       PATH=str(tools)+os.pathsep+os.environ["PATH"])
            env.pop("GRADLE_COMMAND", None)
            expected = ["--no-daemon", "--max-workers=1", ":app:testDebugUnitTest", ":app:compileDebugJavaWithJavac", ":app:lintDebug"]
            subprocess.run(["bash", str(script), "--verify-only"], env=env, check=True, capture_output=True)
            self.assertEqual(expected, receipt.read_text().splitlines())
            override = tools / "explicit gradle"
            override.write_bytes(wrapper.read_bytes())
            override.chmod(0o755)
            receipt.unlink()
            env["GRADLE_COMMAND"] = str(override)
            subprocess.run(["bash", str(script), "--verify-only"], env=env, check=True, capture_output=True)
            self.assertEqual(expected, receipt.read_text().splitlines())

    def test_native_rust_dispatch_is_fresh_only_and_source_bound(self):
        sha="a"*40
        with TemporaryDirectory() as tmp:
            event=Path(tmp)/"event.json"
            env={"GITHUB_SHA":sha,"GITHUB_REF":"refs/heads/native-rust",
                 "GITHUB_EVENT_NAME":"workflow_dispatch","GITHUB_EVENT_PATH":str(event)}
            with patch.dict(os.environ,env,clear=True), patch.object(v.ci,"git",return_value=sha):
                for phase,resume,valid in (("plan-v-phone-apk","1175",True),
                                           ("plan-v-phone-apk","1175:1176",False),
                                           ("plan-v-phone-apk","1175:1176:inputs-only",False),
                                           ("none","1175",False)):
                    event.write_text(json.dumps({"inputs":{"plan_i_phase":phase,"resume_run_id":resume}}))
                    if valid: self.assertEqual(sha,v.checkout())
                    else:
                        with self.assertRaisesRegex(ValueError,"Unexpected source"): v.checkout()
                event.write_text(json.dumps({"inputs":{"plan_i_phase":"plan-v-phone-apk","resume_run_id":"1175"}}))
                with patch.object(v.ci,"git",return_value="b"*40):
                    with self.assertRaisesRegex(ValueError,"Unexpected source"): v.checkout()
                os.environ["BASELINE_RUN"]="1175:1176"
                with self.assertRaisesRegex(ValueError,"Unexpected source"): v.checkout()
                del os.environ["BASELINE_RUN"]
                with self.assertRaisesRegex(ValueError,"fresh prerequisites"): v.retry(Path(tmp),"native","1175:1176")
                (Path(tmp)/"retry-origin.json").write_text("{}")
                with self.assertRaisesRegex(ValueError,"fresh native output"): v.checked_native(Path(tmp))
                os.environ["GITHUB_REF"]="refs/heads/unrelated"
                with self.assertRaisesRegex(ValueError,"Unexpected source"): v.checkout()
                os.environ["GITHUB_REF"]="refs/heads/"+v.ci.BRANCH
                self.assertEqual(sha,v.checkout())
                with self.assertRaisesRegex(ValueError,"Expected baseline"): v.retry(Path(tmp),"native","invalid")
                os.environ["GITHUB_REF"]="refs/heads/native-rust"
                os.environ["GITHUB_EVENT_NAME"]="push"
                with self.assertRaisesRegex(ValueError,"Unexpected source"): v.checkout()
        workflow=(Path(__file__).resolve().parents[1]/v.ci.WORKFLOW).read_text()
        jobs=workflow.split("\n  plan_v_native:\n",1)[1]
        self.assertEqual(5,jobs.count("github.ref == 'refs/heads/native-rust' && !contains(inputs.resume_run_id, ':')"))
        self.assertEqual(5,jobs.count("github.event_name == 'workflow_dispatch' && inputs.plan_i_phase == 'plan-v-phone-apk'"))
        push=workflow.split("  push:\n",1)[1].split("  workflow_dispatch:\n",1)[0]
        self.assertNotIn("native-rust",push)

    def test_candidate_timing_receipt_binds_source_runner_and_preupload_scope(self):
        identity={"GITHUB_SHA":"a"*40,"GITHUB_RUN_ID":"41","GITHUB_RUN_ATTEMPT":"2",
                  "RUNNER_NAME":"runner-7","RUNNER_OS":"Linux","RUNNER_ARCH":"X64",
                  "RUNNER_TEMP":"/tmp/runner-7"}
        with TemporaryDirectory() as tmp:
            started=v.timing_start(Path(tmp)/"start.json",identity,lambda:100,"start")
        proof={"sourceSha":identity["GITHUB_SHA"]}
        receipt=v.seal_timing(proof,started,identity,
                              lambda:100+v.MAX_CANDIDATE_DURATION_NS-1,"finish")
        self.assertEqual(v.TIMING_SCOPE,receipt["scope"])
        self.assertEqual(list(v.TIMING_EXCLUDED),receipt["excluded"])
        self.assertEqual("MEASURED_CANDIDATE_RUNNER_SCOPE_NOT_FULL_WORKFLOW_TIME",receipt["qualification"])
        self.assertEqual(v.MAX_CANDIDATE_DURATION_NS-1,receipt["durationNs"])

        for changed in (dict(identity,GITHUB_SHA="b"*40),dict(identity,RUNNER_NAME="other-runner")):
            with self.assertRaisesRegex(ValueError,"identity changed"):
                v.seal_timing(proof,started,changed,lambda:200,"finish")
        with self.assertRaisesRegex(ValueError,"exceeded 20 minutes"):
            v.seal_timing(proof,started,identity,
                          lambda:100+v.MAX_CANDIDATE_DURATION_NS+1,"finish")
        with self.assertRaisesRegex(ValueError,"clock interval"):
            v.seal_timing(proof,started,identity,lambda:99,"finish")

    def test_timing_finalizer_appends_receipt_to_uploaded_candidate_manifest(self):
        identity={"GITHUB_SHA":"c"*40,"GITHUB_RUN_ID":"52","GITHUB_RUN_ATTEMPT":"1",
                  "RUNNER_NAME":"runner-9","RUNNER_OS":"Linux","RUNNER_ARCH":"X64",
                  "RUNNER_TEMP":"/tmp/runner-9"}
        with TemporaryDirectory() as tmp, patch.dict(os.environ,{"GITHUB_STEP_SUMMARY":""}):
            root=Path(tmp)/"candidate";root.mkdir()
            output=Path(tmp)/"upload";start=Path(tmp)/"start.json"
            v.ci.dump(root/"candidate.json",{"sourceSha":identity["GITHUB_SHA"],"qualification":"CANDIDATE"})
            v.timing_start(start,identity,lambda:1,"start")
            receipt=v.timing_finish(root,output,start,identity,lambda:1000001,"finish")
            uploaded=v.ci.read(output/"candidate.json")
            self.assertEqual(receipt,uploaded["timingReceipt"])
            self.assertTrue((root/"candidate.json").is_file())

    def test_named_instrumentation_manifest_requires_each_exact_status_once(self):
        selected=instrumentation.cases()
        self.assertEqual(40,len(selected))
        self.assertIn("app.grandvisor.scene.PickerPredecodeBenchmarkAndroidTest#freshCameraThroughOneContinuouslyPlayingDecoder",selected)
        self.assertIn("app.grandvisor.PlanA2SelectionShadowObserverAndroidTest#originRecoveryConsumesRustAdmissionOnFirstBodyRead",selected)
        self.assertIn("app.grandvisor.CampaignButtonsAndroidTest#fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback",selected)
        self.assertIn("app.grandvisor.Media3TimelinePreflightAndroidTest#realAndroidSamePlayerTimelineLeaseTransfersWithoutRepreparing",selected)
        self.assertIn("app.grandvisor.Media3TimelinePreflightAndroidTest#actualRollingDashWindowReanchorsTheReceiverWithoutStartingADecoder",selected)
        self.assertIn("app.grandvisor.tiled.NativePlanVTimingAndroidTest#retainedLiveTimingUsesActualNativeRecordsAndSharesSealedHistory",selected)
        self.assertIn("app.grandvisor.tiled.NativePlanVTimingAndroidTest#retainedLiveCoordinateWindowsUseActualPackedBlocksAndFallbackExactly",selected)
        def report(rows,footer=None):
            footer=len(selected) if footer is None else footer
            out=[]
            for case,code in rows:
                cls,method=case.split("#")
                out += [f"INSTRUMENTATION_STATUS: class={cls}",f"INSTRUMENTATION_STATUS: test={method}",
                        "INSTRUMENTATION_STATUS_CODE: 1",f"INSTRUMENTATION_STATUS: class={cls}",
                        f"INSTRUMENTATION_STATUS: test={method}",f"INSTRUMENTATION_STATUS_CODE: {code}"]
            out.append(f"OK ({footer} tests)")
            return "\n".join(out)
        self.assertEqual(len(selected),instrumentation.verify(report([(x,"0") for x in selected])))
        invalid=(selected[:-1],selected+[selected[0]])
        for rows in invalid:
            with self.assertRaises(ValueError):instrumentation.verify(report([(x,"0") for x in rows]))
        failed=[(x,"0") for x in selected];failed[-1]=(failed[-1][0],"-3")
        with self.assertRaises(ValueError):instrumentation.verify(report(failed))
        wrong_footer=report([(x,"0") for x in selected],16)
        with self.assertRaises(ValueError):instrumentation.verify(wrong_footer)

    def test_native_manifest_requires_current_exact_source_and_all_bytes(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for abi in v.ABIS:
                binary = root / "abi" / abi / v.RUST_LIB
                binary.parent.mkdir(parents=True)
                binary.write_bytes(abi.encode())
            proof = dict(sourceSha="a"*40, nativeTree="b"*40, freshRootCrate=True,
                         toolchain="1.91.1", ndk="28.2.13676358", platform=29,
                         abis={abi:dict(unstrippedSha256=v.digest(root/"abi"/abi/v.RUST_LIB))
                               for abi in v.ABIS})
            v.ci.dump(root/"native.json", proof)
            with patch.object(v, "checkout", return_value="a"*40), patch.object(v.ci, "git", return_value="b"*40):
                self.assertEqual(proof, v.checked_native(root))
                (root/"abi"/v.ABIS[0]/v.RUST_LIB).write_bytes(b"stale")
                with self.assertRaisesRegex(ValueError, "bytes changed"):
                    v.checked_native(root)
                proof["sourceSha"]="c"*40
                v.ci.dump(root/"native.json", proof)
                with self.assertRaisesRegex(ValueError, "source"):
                    v.checked_native(root)

    def test_no_reuse_if_any_fixture_or_swappy_build_input_changed(self):
        with patch.object(v.ci, "git", return_value=""):
            v.unchanged("a", "b", v.SWAPPY_INPUTS)
        with patch.object(v.ci, "git", return_value="app/src/main/cpp/hud/CMakeLists.txt"):
            with self.assertRaisesRegex(ValueError, "Reused inputs changed"):
                v.unchanged("a", "b", v.SWAPPY_INPUTS)

    def test_only_exact_robolectric_filter_change_preserves_swappy_recipe(self):
        old="prefix\n"+v.SWAPPY_TEST_ONLY_OLD+"\nsuffix"
        new="prefix\n"+v.SWAPPY_TEST_ONLY_NEW+"\nsuffix"
        with patch.object(v.ci,"git",side_effect=["app/build.gradle.kts",old,new]):
            self.assertEqual("EXACT_SWAPPY_RECIPE_EXCEPT_ROBOLECTRIC_TEST_SDK_FILTER",
                             v.unchanged_swappy_inputs("a","b"))
        with patch.object(v.ci,"git",side_effect=["app/build.gradle.kts",old,new+"\ncompileSdk=38"]):
            with self.assertRaisesRegex(ValueError,"outside exact test-only"):
                v.unchanged_swappy_inputs("a","b")
        with patch.object(v.ci,"git",return_value="app/src/main/cpp/hud/CMakeLists.txt"):
            with self.assertRaises(ValueError):v.unchanged_swappy_inputs("a","b")

    def test_independent_baseline_app_source_is_bound_to_both_apk_hashes(self):
        base="a"*40
        app="b"*40
        self.assertEqual(base,v.sealed_app_source({"sourceSha":base},base))
        proof={"sourceSha":base,"testSourceSha":base,"appSourceSha":app,
               "originalAppBuild":1170,"apkSha256":"c"*64,"testApkSha256":"d"*64,
               "independentApkReuse":{"originalSource":app,"testSource":base,"originalBuild":1170,
                 "stagedApks":{"app/build/outputs/apk/debug/app-debug.apk":"c"*64,
                               "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk":"d"*64}}}
        self.assertEqual(app,v.sealed_app_source(proof,base))
        proof["independentApkReuse"]["stagedApks"]["app/build/outputs/apk/debug/app-debug.apk"]="f"*64
        with self.assertRaisesRegex(ValueError,"Unproven"):v.sealed_app_source(proof,base)

    def test_retry_requires_exact_explicit_pair_and_unchanged_native_recipe(self):
        self.assertEqual(("12", "34"), v.split_runs("12:34"))
        self.assertEqual(("12", ""), v.split_runs("12"))
        self.assertEqual(("12", "34"), v.split_runs("12:34:inputs-only"))
        # Exercise the legacy architecture branch explicitly; CI's ambient
        # GITHUB_REF may be native-rust, where every retry is forbidden first.
        with patch.dict(os.environ, {"GITHUB_REF": "refs/heads/" + v.ci.BRANCH}, clear=True):
            with self.assertRaisesRegex(ValueError, "fresh native compilation"):
                v.retry(Path("/unused"), "native", "12:34:inputs-only")
        with patch.dict(os.environ, {"GITHUB_REF": "refs/heads/native-rust"}, clear=True):
            with self.assertRaisesRegex(ValueError, "fresh prerequisites"):
                v.retry(Path("/unused"), "native", "12:34:inputs-only")
        for invalid in ("12:12", "12:", ":34", "12:34:56", "a2345"):
            with self.assertRaises(ValueError):
                v.split_runs(invalid)
        workflow = (Path(__file__).resolve().parents[1] / v.ci.WORKFLOW).read_text()
        self.assertIn("cargo +1.91.1 ndk --platform 29", v.compile_recipe(workflow))
        self.assertNotEqual(v.compile_recipe(workflow), v.compile_recipe(workflow.replace("--platform 29", "--platform 28")))
        self.assertIn('retry-native "$RUNNER_TEMP/plan-v-native"', workflow)
        self.assertIn('retry-inputs "$RUNNER_TEMP/plan-v-candidate"', workflow)
        native = workflow.split("\n  plan_v_native:\n", 1)[1].split("\n  plan_v_host_regression:\n", 1)[0]
        self.assertIn("contains(inputs.resume_run_id, ':') && !endsWith(inputs.resume_run_id, ':inputs-only')", native)
        self.assertEqual(7, native.count("!contains(inputs.resume_run_id, ':') || endsWith(inputs.resume_run_id, ':inputs-only')"))
        inputs = workflow.split("\n  plan_v_inputs:\n", 1)[1].split("\n  plan_v_phone:\n", 1)[0]
        self.assertIn("if: ${{ contains(inputs.resume_run_id, ':') }}", inputs)

    def test_explicit_dispatch_parallel_prerequisites_and_no_release_claim(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / v.ci.WORKFLOW).read_text()
        new = workflow.split("\n  plan_v_native:\n")[1]
        self.assertIn("cargo +1.91.1 clean --release --package pitwall_g0", new)
        self.assertIn("-t armeabi-v7a -t arm64-v8a -t x86 -t x86_64", new)
        self.assertIn("needs: [plan_v_native, plan_v_host_regression, plan_v_inputs]", new)
        self.assertIn("inputs.plan_i_phase == 'plan-v-phone-apk'", new)
        self.assertIn("F1TvApiConnectionOwnershipTest", new)
        self.assertIn("app.grandvisor.F1TvApiConnectionOwnershipTest", v.REQUIRED_CLASSES)
        self.assertIn("CatalogueGenerationOwnerTest", new)
        self.assertIn("app.grandvisor.CatalogueGenerationOwnerTest", v.REQUIRED_CLASSES)
        self.assertNotIn("plan_t_phone_apk.py prepare", new)
        self.assertLess(new.index("scripts/plan_v_phone_instrumentation.sh"),new.index("pitwall-plan-u-v-phone-candidate-NOT-RELEASE"))
        instrument = (root / "scripts/plan_v_phone_instrumentation.sh").read_text()
        self.assertIn("plan_v_phone_instrumentation.py --list", instrument)
        self.assertIn("plan_v_phone_instrumentation.py --verify", instrument)
        manifest=(root/"scripts/plan_v_phone_instrumentation_manifest.json").read_text()
        self.assertIn("SingleDecoderSceneInstrumentationTest", manifest)
        self.assertIn("SurfaceDecoderSceneInstrumentationTest", manifest)
        self.assertIn("NativePlanVTimingAndroidTest", manifest)
        self.assertIn("phone-apk-identities.sha256", instrument)

    def test_focused_command_and_gate_require_every_class_and_exact_method(self):
        root = Path(__file__).resolve().parents[1]
        job = (root / v.ci.WORKFLOW).read_text().split("\n  plan_v_phone:\n", 1)[1]
        selectors = re.search(r"for name in (CastHandoffTest.*?); do", job).group(1).split()
        classes, methods = set(), set()
        self.assertEqual(len(selectors), len(set(selectors)))
        for selector in selectors:
            if selector.rsplit(".", 1)[-1][0].islower():
                cls, method = selector.rsplit(".", 1)
                methods.add(("app.grandvisor." + cls, method))
            else:
                cls = selector
            classes.add("app.grandvisor." + cls)
            cls_path = Path(*("app.grandvisor." + cls).split("."))
            directory = root / "app/src/test/java" / cls_path.parent
            self.assertTrue(any(re.search(r"\bclass\s+" + cls_path.name + r"\b", p.read_text())
                                for p in directory.glob("*.kt")), cls)
        self.assertEqual(v.REQUIRED_CLASSES, classes)
        self.assertEqual(v.REQUIRED_METHODS, methods)
        for cls in ("A2MediaAdmissionClassificationTest", "PlanA2QualificationTest", "PlanA2SessionCoreParityTest",
                    "TimingOverlayKeyTest", "PlaybackTimingWorkCoordinatorTest", "ProcessMemoryDiagnosticTest",
                    "InstalledClearTileBindingTest", "NativeSeekCandidateTest", "ControllerSecurityOwnerTest",
                    "tiled.ArchivePreparedHandoffTest", "ControllerAttachmentTest",
                    "tiled.ArchiveLaneCandidateTest", "tiled.CmafHttpReaderTest",
                    "tiled.MetadataIndexCandidateTest", "tiled.ProgressiveReuseGateTest"):
            self.assertIn("app.grandvisor." + cls, classes)
        for cls, count in (("PlanA2NativeSessionShadowAndroidTest", 8), ("PlanA2SelectionShadowObserverAndroidTest", 4)):
            self.assertEqual(count, sum(case.startswith("app.grandvisor." + cls + "#")
                                        for case in instrumentation.cases()))

        # A report containing every named class is not sufficient if the
        # method-filtered test was silently replaced by another method.
        with TemporaryDirectory() as tmp:
            report_dir = Path(tmp)
            report = ElementTree.Element("testsuite")
            for cls in classes:
                ElementTree.SubElement(report, "testcase", classname=cls, name="anotherTest")
            for cls, method in methods:
                ElementTree.SubElement(report, "testcase", classname=cls, name=method)
            report_path = report_dir / "TEST-focused.xml"
            ElementTree.ElementTree(report).write(report_path)
            self.assertEqual(len(classes) + len(methods), v.focused_jvm_count(report_dir))
            missing_method = next(case for case in report if case.get("name") != "anotherTest")
            report.remove(missing_method)
            ElementTree.ElementTree(report).write(report_path)
            with self.assertRaisesRegex(ValueError, "methods missing"):
                v.focused_jvm_count(report_dir)
            report.append(missing_method)
            missing_class = next(cls for cls in classes if not any(c == cls for c, _ in methods))
            for case in list(report):
                if case.get("classname") == missing_class:
                    report.remove(case)
            ElementTree.ElementTree(report).write(report_path)
            with self.assertRaisesRegex(ValueError, "classes missing"):
                v.focused_jvm_count(report_dir)

    def test_external_display_route_revalidates_same_owner_protection_before_replacement(self):
        root = Path(__file__).resolve().parents[1]
        source = (root / "app/src/main/java/app/grandvisor/cast/local/ExternalDisplayController.kt").read_text()
        update = source.split("fun update() {", 1)[1].split("private fun dismiss()", 1)[0]
        self.assertLess(update.index("val protectedVideo = requiresProtectedExternalVideo(app)"),
                        update.index("canRetainPresentation"))
        self.assertLess(update.index("if (existing != null && !dismiss()) return"),
                        update.index("if (protectedVideo && !supportsProtectedDisplay(display.flags))"))
        self.assertLess(update.index("if (protectedVideo && !supportsProtectedDisplay(display.flags))"),
                        update.index("val next = ExternalPlaybackPresentation"))
        self.assertLess(update.index("next.show()"),
                        update.index("app.activateExternalDisplay(output, display.name)"))
        self.assertNotIn("app.setExternalDisplay(output", update)
        self.assertIn("ownedProtected == requestedProtected", source)
        self.assertIn("(!requestedProtected || supportsProtectedDisplay(flags))", source)
        self.assertIn("requiresProtectedExternalVideo(app) == protectedVideo", source)
        self.assertIn("if (!retired && app.externalDisplayRequested && app.ownsExternalDisplay(output)", source)
        self.assertIn("retired = true", source)
        self.assertIn("retirementUnverified = true", source)
        self.assertIn(("app.grandvisor.CastHandoffTest", "protectedExternalOutputRequiresBothSecureAndProtectedBufferFlags"),
                      v.REQUIRED_METHODS)

    def test_focused_compile_sdk_preparation_matches_declared_api(self):
        root = Path(__file__).resolve().parents[1]
        job = (root / v.ci.WORKFLOW).read_text().split("\n  plan_v_phone:\n", 1)[1]
        sdk = re.search(r"\bcompileSdk\s*=\s*(\d+)\b", (root / "app/build.gradle.kts").read_text()).group(1)
        self.assertIn(f'sdkmanager "platforms;android-{sdk}"', job)
        self.assertIn(f'sdkmanager "platforms;android-{sdk}.0"',job)
        self.assertIn('platforms="$(sdkmanager --list)"',job)
        self.assertIn('grep -E',job)
        self.assertIn(":app:checkDebugAarMetadata", job)
        self.assertLess(job.index(":app:checkDebugAarMetadata"),
                        job.index(f'test -s "$sdk/platforms/android-{sdk}.0/android.jar" || test -s "$sdk/platforms/android-{sdk}/android.jar"'))
        self.assertIn('test -x "$sdk/build-tools/35.0.0/apksigner"', job)

    def test_candidate_runner_timing_is_sealed_before_upload_with_narrow_scope(self):
        workflow=(Path(__file__).resolve().parents[1]/v.ci.WORKFLOW).read_text()
        job=workflow.split("\n  plan_v_phone:\n",1)[1]
        self.assertIn("timeout-minutes: 20",job)
        self.assertLess(job.index("scripts/plan_v_phone_apk.py timing-start"),job.index("actions/download-artifact@v4"))
        self.assertLess(job.index("scripts/plan_v_phone_apk.py verify"),job.index("scripts/plan_v_phone_apk.py timing-finish"))
        self.assertLess(job.index("scripts/plan_v_phone_apk.py timing-finish"),job.index("actions/upload-artifact@v4"))
        self.assertIn("artifact upload",v.TIMING_EXCLUDED)
        self.assertIn("plan_v_inputs",v.TIMING_EXCLUDED)
