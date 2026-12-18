"""Ensure the G.0 debug-only probe and existing regression gates stay wired."""
import pathlib
import subprocess
import sys
import tempfile
import unittest
from architecture_g0_build_id import build_id, verify
ROOT = pathlib.Path(__file__).resolve().parents[1]

class ArchitectureG0PackagingContract(unittest.TestCase):
    def test_debug_scope_and_abi_gate(self):
        wf=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
        gradle=(ROOT/"app/build.gradle.kts").read_text()
        self.assertIn('sourceSets.getByName("debug").jniLibs.srcDir(g0JniDir)',gradle)
        self.assertIn("PITWALL_G0_JNI_LIB_DIR=$report/abi",wf)
        self.assertIn("run-id: 48338620607",wf)
        self.assertIn("d509d091e7aaf6185a8f7f55d92a0f177efa7099bd9abf124646ae6ef2d8f22b",wf)
        self.assertIn("sha256sum --check --strict",wf)
        self.assertIn("scripts/verify_architecture_g0_apk.sh",wf)
        self.assertIn("cargo test --locked",wf)
        self.assertIn("cargo clippy --locked",wf)
        for gate in ("Independently decode", "Execute native RenderNode", "Execute constrained Android 12 TV instrumentation", "Execute Android 16 mutual TLS"):
            self.assertIn(gate,wf)
        script=(ROOT/"scripts/run_rendernode_instrumentation.sh").read_text()
        self.assertIn("ArchitectureG0AndroidTest",script)
        self.assertIn("ArchitectureGAAndroidTest",script)
        self.assertIn("PitwallTlsAndroidTest",script)
        self.assertIn("ga-asan-lsan.txt",wf)
        self.assertIn("detect_leaks=1:halt_on_error=1",wf)
        self.assertIn("cargo +nightly-2025-11-15 test --locked --lib",wf)
        self.assertIn("pitwall-ga-api-",script)
        self.assertIn('OK (4 tests)',script)
        self.assertIn("G0 signed upgrade/data retention PASS",script)

    def test_grandvisor_identity_and_marked_fixture_host_preparation(self):
        wf=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
        gradle=(ROOT/"app/build.gradle.kts").read_text()
        manifest=(ROOT/"app/src/androidTest/AndroidManifest.xml").read_text()
        script=(ROOT/"scripts/run_rendernode_instrumentation.sh").read_text()
        self.assertIn('applicationId = "app.grandvisor"', gradle)
        self.assertIn('namespace = "app.grandvisor"', gradle)
        self.assertIn('android:targetPackage="app.grandvisor"', manifest)
        self.assertIn('app.grandvisor.test/', (ROOT/"scripts/plan_v_phone_instrumentation.sh").read_text())
        self.assertIn('candidate_package" == app.grandvisor', script)
        prepare=wf.index("Prepare FFmpeg for actual marked fixture host gates")
        host=wf.index("Fresh full host regression suite")
        self.assertLess(prepare,host)
        self.assertIn("run: bash scripts/ci_ffmpeg.sh",wf[prepare:host])

    def test_build_id_linker_and_early_gate(self):
        build = (ROOT/"native/architecture-g/build.rs").read_text()
        wf = (ROOT/".github/workflows/android-debug-apk.yml").read_text()
        verifier = (ROOT/"scripts/verify_architecture_g0_apk.sh").read_text()
        self.assertIn("cargo:rustc-link-arg-cdylib=-Wl,--build-id=sha1", build)
        self.assertIn('Ok("android")', build)
        self.assertLess(wf.index("architecture_g0_build_id.py"), wf.index("name: Set up Gradle"))
        self.assertIn("architecture_g0_build_id.py", verifier)
        self.assertIn("llvm-addr2line", verifier)

    def test_hot_path_exports_follow_java_declarations_and_fail_loudly(self):
        from verify_native_hot_path_symbols import required, verify
        java = (ROOT/"app/src/main/java/app/grandvisor/tiled/NativeHotPath.java").read_text()
        symbols = required(java)
        self.assertIn("Java_app_grandvisor_tiled_NativeHotPath_nativeSamplePositionsPacked", symbols)
        self.assertIn("Java_app_grandvisor_tiled_NativeHotPath_nativeSampleBoundMapPose", symbols)
        self.assertNotIn("Java_app_grandvisor_tiled_NativeHotPath_nativeSamplePositions", symbols)
        self.assertIn("Java_app_grandvisor_tiled_NativeHotPath_nativeCreateCompactTelemetry", symbols)
        verify(java, "\n".join("000000 T " + symbol for symbol in symbols))
        with self.assertRaisesRegex(ValueError, "nativeSamplePositionsPacked"):
            verify(java, "\n".join(symbol for symbol in symbols if not symbol.endswith("nativeSamplePositionsPacked")))
        self.assertIn("verify_native_hot_path_symbols.py", (ROOT/"scripts/verify_architecture_g0_apk.sh").read_text())

    def test_programme_abi_gate_uses_current_declarations_for_both_elf_files(self):
        from verify_native_hot_path_symbols import application_required
        app = ROOT/"app/src/main/java/app/grandvisor"
        symbols = application_required(app)
        prefix = "Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeProgramme"
        current = prefix + "AvV3"
        self.assertIn(current, symbols)
        self.assertIn(prefix + "Seek", symbols)
        self.assertNotIn(prefix + "Av", symbols)
        self.assertNotIn(prefix + "AvV2", symbols)
        verifier = (ROOT/"scripts/verify_architecture_g0_apk.sh").read_text()
        self.assertIn("verify_native_hot_path_symbols.py app/src/main/java/app/grandvisor", verifier)
        self.assertNotIn("Java_app_grandvisor_PlanA23ReplayProbeActivity_", verifier)

        with tempfile.TemporaryDirectory() as temporary:
            full, packed = (pathlib.Path(temporary)/name for name in ("full.nm", "packed.nm"))
            def write(table, entries):
                table.write_text("".join(f"000000 T {entry}\n" for entry in sorted(entries)))
            command = [sys.executable, str(ROOT/"scripts/verify_native_hot_path_symbols.py"),
                       str(app), str(full), str(packed)]
            write(full, symbols)
            write(packed, symbols)
            subprocess.run(command, check=True, capture_output=True)
            write(packed, (symbols - {current}) | {prefix + "Av"})
            failure = subprocess.run(command, capture_output=True, text=True)
            self.assertNotEqual(failure.returncode, 0)
            self.assertIn(f"{packed}: Missing JNI exports: {current}", failure.stderr)

    def test_missing_build_id_reproduces_build_844_failure(self):
        # Build 844 unstripped and packaged notes contained only Android ident.
        notes = "Displaying notes found in: .note.android.ident\n  Android  0x00000084  NT_ANDROID_TYPE_IDENT\n"
        with self.assertRaisesRegex(ValueError, "found 0"):
            verify(notes, notes)

    def test_valid_id_and_package_mismatch(self):
        identity = "ab" * 20
        notes = "Displaying notes found in: .note.gnu.build-id\n    Build ID: " + identity + "\n"
        self.assertEqual(identity, verify(notes, notes.upper().replace("BUILD ID:", "Build ID:")))
        with self.assertRaisesRegex(ValueError, "differs"):
            verify(notes, notes.replace(identity, "cd" * 20))
        with self.assertRaisesRegex(ValueError, "found 0"):
            verify(notes, "Android ident only")
        for value in ("0" * 40, "bad", "ab" * 19):
            with self.assertRaises(ValueError):
                build_id("Build ID: " + value)
        with self.assertRaisesRegex(ValueError, "found 2"):
            build_id(notes + notes)

    def test_ci_keeps_all_checks_when_reusing_tools(self):
        wf=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
        for required in ("testDebugUnitTest", ":app:assembleDebugAndroidTest",
                         ":app:assembleBenchmark", ":macrobenchmark:assembleBenchmark",
                         "api-level: 31", "api-level: 36", "fromJSON((needs.build.outputs.test_matrix || needs.campaign_validate.outputs.test_matrix))",
                         "generate_hevc_tile_fixtures.py", "generate_hevc_tile_2x2_fixtures.py",
                         "generate_hevc_fixtures.py", "verify_architecture_g0_apk.sh",
                         "cargo test --locked", "cargo clippy --locked", "feasibility_bench"):
            self.assertIn(required,wf)
        normal, layout_and_v = wf.split("\n  plan_s_layout_diagnostic:\n", 1)
        layout, plan_v = layout_and_v.split("\n  plan_v_native:\n",1)
        cache_flags = "--daemon --build-cache --no-configuration-cache --init-script scripts/ci_compile_cache.gradle"
        self.assertEqual(normal.count(cache_flags),2)
        self.assertEqual(layout.count(cache_flags),1)
        self.assertEqual(plan_v.count(cache_flags),1)
        self.assertIn("scripts/plan_v_phone_apk.py verify",plan_v)
        self.assertIn("pitwall-plan-u-v-phone-candidate-NOT-RELEASE",plan_v)
        self.assertIn("scripts/plan_s_layout_diagnostic.py verify",layout)
        self.assertIn("pitwall-plan-s-player-layout-diagnostic-NOT-RELEASE",layout)
        self.assertIn("pitwall-kvazaar-v2-",wf)
        self.assertIn("Restore and save shared pinned Kvazaar cache",wf)
        self.assertNotIn("pitwall-ffmpeg-static-v1-",wf)
        self.assertEqual(wf.count("bash scripts/ci_ffmpeg.sh"), 4)
        self.assertIn("bash scripts/ci_ffmpeg.sh",wf)
        self.assertIn("c997f08c805bd7ec82233654e417e06fe7c83cba",wf)
        self.assertIn("success() && steps.assemble_apks.outcome == 'success' && env.APK_SIGNING_READY == 'true'",wf)
        self.assertIn("PITWALL_BUILT_AT",wf)
        self.assertIn("max-parallel: 20",wf)
        from emulator_shards import matrix
        profiles = matrix("serial",False)["include"]
        tv = next(r for r in profiles if r["profile_id"] == "tv31-lowram")
        self.assertEqual((tv["api"],tv["target"],tv["arch"],tv["ram"],tv["mode"]),(31,"android-tv","x86","2048M","full"))
        self.assertIn("fail-fast: false",wf)
        self.assertIn("needs: [validate_repair_dispatch, build, g0_critical, g0_soak, g0_emulator, native_kernel_checks, m75_host_proof, m66_allocator_proof, hud_thermal, hud_select, hud_deep, rust_feed_matrix, rust_feed_report, rust_adaptive_select, rust_adaptive_matrix, rust_adaptive_report, rust_endurance_select, rust_endurance_matrix, rust_endurance_report]",wf)
        self.assertIn("success() && needs.g0_emulator.result == 'success'",wf)
        self.assertIn("g0-encrypted-stage-",wf)
        self.assertIn("architecture_g0_stage.py unpack",wf)
        self.assertIn("cmaf_bench",wf)
        self.assertIn("cmaf_control.cpp",wf)
        self.assertIn("slice_bench",wf)
        self.assertIn("PITWALL_G0_SLICE_DIR",wf)
        self.assertIn("pitwall-cargo-ndk-v1-",wf)
        self.assertIn("cargo install cargo-ndk --version 4.1.2 --locked",wf)

    def test_workflow_has_unique_job_and_native_gate_definitions(self):
        import re
        import subprocess
        wf=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
        jobs=wf.split("\njobs:\n",1)[1]
        self.assertEqual(re.findall(r"^  ([a-z0-9_]+):$", jobs, re.M),
                         ["validate_repair_dispatch","m75_host_proof","m66_allocator_proof","plan_r_progressive_native_proof","android_unit_proof","native_kernel_checks","build","g0_critical","g0_soak","g0_emulator","rust_feed_matrix","rust_feed_report","resume_prepare","resume_screen","resume_report","rust_adaptive_select","rust_adaptive_matrix","rust_adaptive_report","rust_endurance_select","rust_endurance_matrix","rust_endurance_report","hud_thermal","hud_select","hud_deep","g0_publish","resume_final","plan_i_prepare","plan_i_execute","plan_i_report","campaign_validate","campaign_history","campaign_prepare","campaign_priority_tv","campaign_priority_phone","campaign_breadth","campaign_repeat","campaign_endurance","campaign_report","plan_j_playback_matrix","campaign_regression_report","focus_repair","focus_recovery","plan_s_device_diagnostic","plan_s_1126_repair_prepare","plan_s_1126_repair_workers","plan_s_1126_repair_performance","plan_s_1126_repair_diagnostic","plan_s_layout_diagnostic","plan_v_native","plan_v_host_regression","plan_v_inputs","plan_v_phone","plan_a21_player_pilot"])
        self.assertEqual(wf.count("name: Architecture G.0 host kernel and Android ABI feasibility"),1)
        self.assertEqual(wf.count("cargo clippy --locked --all-targets -- -D warnings"),1)
        self.assertEqual(wf.count("target/release/slice_bench "),1)
        lines=wf.splitlines()
        for i,line in enumerate(lines):
            if line.strip() != "run: |":
                continue
            indent=len(line)-len(line.lstrip())+2
            block=[]
            for child in lines[i+1:]:
                if child.strip() and len(child)-len(child.lstrip())<indent:
                    break
                block.append(child[indent:])
            p=subprocess.run(["bash","-n"],input="\n".join(block)+"\n",
                             text=True,capture_output=True)
            self.assertEqual(p.returncode,0,f"workflow line {i+1}: {p.stderr}")

    def test_host_proof_dispatch_isolated_from_all_apk_jobs(self):
        import re
        wf=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
        self.assertRegex(wf,r"host_proof_only:\s*\n\s*description:.*\n\s*type: boolean\n\s*default: false")
        self.assertIn("inputs.host_proof_only && 'host-proof'",wf)
        self.assertIn("inputs.android_emulator_proof_only && format('emulator-proof-{0}', inputs.android_test_layout || 'parallel') || 'apk'",wf)
        jobs=dict(re.findall(r"^  ([a-z0-9_]+):\n(.*?)(?=^  [a-z0-9_]+:\n|\Z)",wf.split("\njobs:\n",1)[1],re.M|re.S))
        for name in ("m75_host_proof","m66_allocator_proof"):
            block=jobs[name]
            self.assertIn("!inputs.resume_run_id && (github.ref == 'refs/heads/feature/architecture-g-rust-stitching' && inputs.android_unit_proof_only != true)",block)
            self.assertIn("inputs.plan_i_phase == 'none'",block)
            self.assertIn("inputs.plan_i_phase == 'campaign'",block)
            self.assertIn("inputs.host_proof_only == false",block)
            self.assertNotIn("inputs.host_proof_only == true",block)
            for forbidden in ("./gradlew","secrets.","APK_SIGNING","assembleDebug","android-actions/setup-android"):
                self.assertNotIn(forbidden,block)
            self.assertIn("persist-credentials: false",block)
            self.assertIn("actions/upload-artifact@v4",block)
        self.assertIn("github.event_name != 'workflow_dispatch' || (inputs.host_proof_only != true && inputs.android_unit_proof_only != true)",jobs["build"])
        android = jobs["android_unit_proof"]
        self.assertIn("github.event_name == 'workflow_dispatch' && inputs.android_unit_proof_only == true",android)
        self.assertIn(":app:testDebugUnitTest",android)
        self.assertIn("ArchiveMeasuredLoadControlMedia3Test",android)
        self.assertIn("LocalPreviewBufferStateTest",android)
        for forbidden in ("secrets.", "APK_SIGNING", "assembleDebug", "assembleBenchmark", "cargo ndk"):
            self.assertNotIn(forbidden,android)
        self.assertIn("inputs.android_unit_proof_only && 'android-unit-proof'",wf)
        for name in ("g0_emulator","rust_feed_matrix","rust_feed_report","g0_publish"):
            self.assertIn("needs.build.result == 'success'",jobs[name])
        self.assertIn("needs: [validate_repair_dispatch, build, g0_critical, g0_soak, g0_emulator, native_kernel_checks, m75_host_proof, m66_allocator_proof, hud_thermal, hud_select, hud_deep, rust_feed_matrix, rust_feed_report, rust_adaptive_select, rust_adaptive_matrix, rust_adaptive_report, rust_endurance_select, rust_endurance_matrix, rust_endurance_report]",jobs["g0_publish"])
        for name in ("M75_RESULT","M66_RESULT","MATRIX_RESULT","RUST_FEED_RESULT","RUST_REPORT_RESULT"):
            self.assertIn(f'test "${name}" = success',jobs["g0_publish"])
        self.assertIn("m75_native_fixture.py",jobs["m75_host_proof"])
        self.assertIn("run_media3_allocator_probe.py",jobs["m66_allocator_proof"])
        for name in ("build","native_kernel_checks","g0_critical","g0_soak","g0_emulator","hud_thermal","hud_select","hud_deep","rust_feed_matrix","rust_feed_report","g0_publish"):
            self.assertIn("!inputs.resume_run_id",jobs[name].split("    steps:",1)[0])
        self.assertIn("test \"$THERMAL_RESULT\" = success",jobs["g0_publish"])
        self.assertIn("test \"$REPAIR_DISPATCH_RESULT\" = success",jobs["g0_publish"])
        self.assertIn("needs: [resume_prepare, resume_screen, resume_report, rust_adaptive_select, rust_adaptive_matrix, rust_adaptive_report, rust_endurance_select, rust_endurance_matrix, rust_endurance_report]",jobs["resume_final"])
        self.assertIn('test "$status" = success',jobs["resume_final"])
        for name in ("resume_prepare","resume_screen","resume_report","resume_final"):
            for artifact in ("grandvisor-debug-apk","pitwall-benchmark-target-apk","pitwall-macrobenchmark-instrumentation","grandvisor-hevc-single-decoder-instrumentation"):
                self.assertNotIn("name: "+artifact+"\n",jobs[name])

    def test_repair_dispatch_skips_research_workers_and_research_gate(self):
        wf = (ROOT / ".github/workflows/android-debug-apk.yml").read_text()
        for job in ("rust_feed_matrix", "rust_feed_report"):
            header = wf.split("\n  " + job + ":\n", 1)[1].split("\n    runs-on:", 1)[0]
            self.assertIn("inputs.rust_research_tier != 'repair'", header)
        gate = wf.split("- name: Require requested Rust feed proof", 1)[1].split("- name:", 1)[0]
        self.assertIn("inputs.rust_research_tier != 'repair'", gate)
        self.assertIn('test "$RUST_FEED_RESULT" = success', gate)
        self.assertIn('test "$RUST_REPORT_RESULT" = success', gate)

    def test_archive_budget_reuses_verified_fragment_without_duplicate_local(self):
        # Regression for Build 855: duplicate ByteArray/Long outputBytes locals.
        import re
        source=(ROOT/"app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt").read_text()
        producer=source.split("private fun composeAndPublishAdmitted(",1)[1]
        producer=producer.split("private fun ",1)[0]
        self.assertEqual(len(re.findall(r"\bval\s+outputBytes\b",producer)),1)
        # Build 885 introduced mutually exclusive native and heap ownership.
        # Preserve the original single-local and exact-byte accounting invariant
        # for BOTH routes, including the absence of a second heap media copy.
        self.assertEqual(len(re.findall(r"\bval\s+outputSize\b",producer)),1)
        self.assertIn("val outputBytes = if (nativeFragment == null) composed.mediaFragments.single() else {",producer)
        self.assertIn("check(composed.mediaFragments.isEmpty())",producer)
        self.assertIn("val outputSize = nativeFragment?.size ?: requireNotNull(outputBytes).size",producer)
        self.assertIn("nativeBudgetObservation.observe(sourceInputBytes,outputSize.toLong())",producer)
        self.assertIn('"outputBytes=$outputSize archiveStorage=',producer)
        for publication in ("cache.put(number, output)", "cache.putNative(number, nativeFragment)"):
            self.assertLess(producer.index(publication),
                            producer.index("nativeBudgetObservation.observe("))
        self.assertIn("if (!publishedNative) retirement.run{nativeFragment?.close()}",producer)
        self.assertIn("composed.mediaFragments.forEach { if (it !== publishedFragment) retirement.run{it.fill(0)} }",producer)
        self.assertIn("val retirement=ArchiveRetirementSteps(outputFailure)",producer)
        self.assertIn("retirement.finish()",producer)
        self.assertNotIn("nativeFragment.copyBytes()",producer)

    def test_only_audited_android_jni_modules_can_use_unsafe(self):
        lib=(ROOT/"native/architecture-g/src/lib.rs").read_text()
        self.assertIn("#![deny(unsafe_code)]",lib)
        expected=("jni_bridge","player_probe","hud_jni","hud_gl_jni")
        actual=tuple(line.split("mod ",1)[1].removesuffix(";") for line in lib.splitlines()
            if line.startswith("mod ") and any(name in line for name in expected))
        self.assertEqual(expected,actual)
        self.assertEqual(lib.count("#[allow(unsafe_code)]"),len(expected))
        for module in expected:
            self.assertIn(f"#[cfg(target_os = \"android\")]\n#[allow(unsafe_code)]\nmod {module};",lib)
        annex=(ROOT/"native/architecture-g/src/annex_b.rs").read_text()
        self.assertNotIn("unsafe {",annex)

    def test_a23_replay_probe_is_android_only_bounded_and_not_exported(self):
        rust=(ROOT/"native/architecture-g/src/player_probe.rs").read_text()
        manifest=(ROOT/"app/src/main/AndroidManifest.xml").read_text()
        activity=(ROOT/"app/src/main/java/app/grandvisor/PlanA23ReplayProbeActivity.java").read_text()
        verifier=(ROOT/"scripts/verify_architecture_g0_apk.sh").read_text()
        self.assertIn('android:name=".PlanA23ReplayProbeActivity" android:exported="false" android:process=":a23_player_probe"',manifest)
        self.assertIn("if programme_clock.is_some() { 2 } else { 1 }",rust)
        self.assertIn("check_extractor(ex.0, opened, expected_tracks",rust)
        self.assertIn("AMediaExtractor_getTrackCount(extractor)",rust)
        self.assertIn("if tracks != expected_tracks",rust)
        self.assertIn("AMediaExtractor_getSampleFlags(ex.0) & 2 != 0",rust)
        self.assertIn("if observe_resize { Duration::from_secs(24) } else { Duration::from_secs(15) }",rust)
        self.assertIn("while started.elapsed() < timeout",rust)
        self.assertIn("Java_app_grandvisor_PlanA23ReplayProbeActivity_nativeAdaptive",rust)
        self.assertIn("let max_pts = if observe_resize { 18_000_000 } else { 10_000_000 }",rust)
        self.assertIn("AMediaCodec_stop(codec.0)",rust)
        self.assertIn("AMediaCodec_delete(codec.0)",rust)
        self.assertIn("SAMPLE_FLAG_ENCRYPTED",activity)
        self.assertIn("32_000_000",activity)
        self.assertIn("verify_native_hot_path_symbols.py app/src/main/java/app/grandvisor", verifier)

    def test_retained_hud_jni_is_owner_thread_bounded_and_part_of_the_probe(self):
        rust=(ROOT/"native/architecture-g/src/hud_gl_jni.rs").read_text()
        bounds=(ROOT/"native/architecture-g/src/jni_buffers.rs").read_text()
        kotlin=(ROOT/"app/src/main/java/app/grandvisor/NativeRetainedHudGl.kt").read_text()
        bridge=(ROOT/"app/src/main/java/app/grandvisor/tiled/NativeHotPath.java").read_text()
        probe=(ROOT/"scripts/plan_a2_map_pose_host_probe.sh").read_text()
        self.assertIn('#[link(name = "EGL")]',rust)
        self.assertIn('#[link(name = "GLESv2")]',rust)
        self.assertIn("thread: ThreadId",rust)
        self.assertIn("self.thread == std::thread::current().id()",rust)
        self.assertIn("MAX_ASSETS: usize = 128",rust)
        self.assertIn("MAX_TEXTURE_BYTES: usize = 4 * 1024 * 1024",rust)
        self.assertIn("nativeHudGlTexturePresence",rust)
        self.assertIn("texture_presence_extents(count,input_len,output_len)",rust.replace(" ",""))
        self.assertIn("MAX_PLACEMENTS: usize = 1024",bounds)
        self.assertIn("ranges_disjoint",bounds)
        self.assertIn("if !ranges_disjoint",rust)
        pose=(ROOT/"native/architecture-g/src/hud_jni.rs").read_text()
        self.assertIn("!ranges_disjoint(",pose)
        self.assertIn("ranges_disjoint(0x1000, 384, 0x1000, 256)",bounds)
        self.assertIn("bounded_presence_extents_cover_single_normal_and_max_batches",bounds)
        self.assertIn("direct_buffer_aliases_are_rejected_before_mutable_slices",bounds)
        self.assertIn("nativeHudGlAbandon",rust)
        self.assertIn("abandonAfterContextDestroyed",kotlin)
        self.assertIn("hudGlMetrics",bridge)
        self.assertIn("hudGlTexturePresence(owner,textureIds,frame.sprites.size,texturePresence)",kotlin)
        self.assertNotIn("hudGlHasTexture(owner",kotlin)
        renderer=(ROOT/"app/src/main/java/app/grandvisor/OverlaySpriteRenderer.kt").read_text()
        self.assertIn('val replayHud = ordinaryHudEligible(LocalReplayHud.current,mode,',renderer)
        eligibility=(ROOT/"app/src/main/java/app/grandvisor/HudPanelEligibility.kt").read_text()
        self.assertIn('replay && mode==OverlayRendererMode.GLES && !raw && !atlas && !instancing && !damage && !swappy',eligibility)
        for option,default in zip(('raw','atlas','instancing','damage','swappy'),('rawSurface','requested','instancing','damage','swappy')):
            self.assertIn(f'vector?.{option} ?: OverlayAtlasExperiment.{default}',renderer)
        self.assertIn('OverlayGlMarkerView(it, role, nativeHudRequested=nativeHudForPanel)',renderer)
        self.assertEqual(2,renderer.count('nativeHudRequested=nativeHudForPanel'))
        self.assertIn('replayHud || if (panel == "tower") vector?.nativeRetainedTowerCandidate == true else vector?.nativeRetainedHudCandidate == true'," ".join(renderer.split()))
        self.assertIn("if(nativeHudForPanel)OverlayRendererProofWindows.RUST_HUD else 0",renderer)
        self.assertIn("rustHudActivationMatches(nativeHudForPanel,flags)",renderer)
        self.assertIn("if(rust)OverlayRendererProofWindows.RUST_HUD else 0",renderer)
        self.assertNotIn("premultiplyArgb(pixels[it])",kotlin)
        self.assertIn("hudGlUploadUnpremultipliedTexture(owner,id,asset.width,asset.height,pixels)",kotlin)
        self.assertIn("nativeHudGlUploadUnpremultipliedTexture",rust)
        self.assertIn("(value*alpha+127)/255",rust)
        self.assertIn('cp "$native/src/hud_jni.rs"',probe)
        self.assertIn('cp "$native/src/jni_buffers.rs"',probe)
        self.assertIn("mod hud_jni;",probe)
        self.assertIn("mod jni_buffers;",probe)

if __name__ == "__main__":
    unittest.main()
