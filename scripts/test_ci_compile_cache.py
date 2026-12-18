import re
import unittest
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
WF=(ROOT/".github/workflows/android-debug-apk.yml").read_text()
INIT=(ROOT/"scripts/ci_compile_cache.gradle").read_text()

class CompileCacheTest(unittest.TestCase):
    def test_cache_only_compilers_fresh_tests(self):
        self.assertIn("JavaCompile",INIT)
        self.assertIn('task.class.name.contains("KotlinCompile")',INIT)
        self.assertIn('doNotCacheIf("CI cache is compiler-only") { !(compiler || androidBytecode) }',INIT)
        self.assertIn("task.outputs.upToDateWhen { false }",INIT)
        blocks = re.split(r"(?m)^  ([a-z0-9_]+):\n", WF.split("\njobs:\n", 1)[1])
        jobs = dict(zip(blocks[1::2], blocks[2::2]))
        expected = {"build": 2, "plan_s_1126_repair_prepare": 1, "plan_s_layout_diagnostic": 1}
        # Plan V uses one compile invocation and two cache actions (restore/save).
        # Still require exact compiler-only action inventory across all jobs.
        for marker, plan_v_count in (
            ("--build-cache --no-configuration-cache --init-script scripts/ci_compile_cache.gradle", 1),
            ("path: ${{ runner.temp }}/pitwall-gradle-compile-cache", 2),
        ):
            self.assertEqual(dict(expected, build=3 if marker.startswith("--build-cache") else 2, plan_v_phone=plan_v_count), {name: block.count(marker) for name, block in jobs.items() if marker in block})
        self.assertNotIn("configuration-cache/",WF)
        save=WF.split("name: Save bounded compiler-only Gradle task cache",1)[1].split("- name:",1)[0]
        self.assertIn("success() && github.ref == 'refs/heads/feature/architecture-g-rust-stitching'",save)
        self.assertNotIn("keystore",save)
        self.assertNotIn("app/build",save)
    def test_native_verification_parallel_and_mandatory(self):
        native=WF.split("  native_kernel_checks:\n",1)[1].split("  build:\n",1)[0]
        for cmd in ("cargo test --locked","cargo clippy --locked --all-targets -- -D warnings","cargo +nightly-2025-11-15 test --locked --lib"):
            self.assertIn(cmd,native)
        critical=WF.split("  g0_critical:\n",1)[1].split("  g0_emulator:\n",1)[0]
        self.assertIn("needs: [build, native_kernel_checks, campaign_validate]",critical)
        self.assertIn("needs.native_kernel_checks.result == 'success'",critical)
        publish=WF.split("  g0_publish:\n",1)[1]
        self.assertIn('test "$NATIVE_RESULT" = success',publish)
        self.assertIn("verify_architecture_g0_apk.sh",WF)
    def test_native_cache_exact_source_and_image(self):
        cache=WF.split("name: Restore exact native release compiler outputs",1)[1].split("- name:",1)[0]
        for value in ("steps.native_cache_image.outputs.version","Cargo.lock","Cargo.toml","rust-toolchain.toml","src/**",".cargo/**"):
            self.assertIn(value,cache)
        self.assertIn("restore-keys",cache)
        prefix=cache.split("restore-keys:",1)[1]
        for value in ("ndk28.2.13676358-api29","steps.native_cache_image.outputs.version","Cargo.lock","Cargo.toml","rust-toolchain.toml",".cargo/**"):
            self.assertIn(value,prefix)
        self.assertNotIn("src/**",prefix)
        compile=WF.split("name: Architecture G.0 host kernel and Android ABI feasibility",1)[1].split("- name:",1)[0]
        self.assertLess(compile.index("cargo clean --release --package pitwall_g0"),compile.index("cargo build --locked --release --bins"))
        self.assertLess(compile.index('cargo clean --release --package pitwall_g0 --target "$target"'),compile.index("cargo ndk --platform 29"))
        candidate_cache=WF.split("name: Restore reusable dependency compiler outputs; root crate rebuilt below",1)[1].split("- name:",1)[0]
        self.assertIn(prefix.strip(),candidate_cache)
        self.assertNotIn("keystore",cache)
        self.assertIn("cargo ndk --platform 29",WF)

    def test_soak_parallel_but_mandatory(self):
        soak=WF.split("  g0_soak:\n",1)[1].split("  g0_emulator:\n",1)[0]
        self.assertIn("needs: [build, native_kernel_checks, campaign_validate]",soak)
        self.assertIn("scripts/ci_workers.py run",soak)
        self.assertIn("inputs.plan_i_phase == 'plan-j-release' && 'g0releasesoak' || 'g0soak'",soak)
        for name in ("g0_emulator","rust_feed_matrix"):
            job=__import__("re").split(r"\n  [a-z0-9_]+:\n", WF.split("  "+name+":\n",1)[1],maxsplit=1)[0]
            self.assertTrue("needs: [build, g0_critical" in job or "needs: [build, native_kernel_checks" in job)
            self.assertNotIn("g0_soak",job)
        publish=WF.split("  g0_publish:\n",1)[1]
        self.assertIn('test "$SOAK_RESULT" = success',publish)
        self.assertIn('test "$HAS_SOAK" = false',publish)
        self.assertIn("Adaptive inventory missing",publish)

    def test_aligned_admission_gate_is_in_apk_job(self):
        native=WF.split("  native_kernel_checks:\n",1)[1].split("  build:\n",1)[0]
        build=WF.split("  build:\n",1)[1].split("  g0_critical:\n",1)[0]
        label="Require actual aligned uniform archive admission JVM proof"
        self.assertNotIn(label,native)
        self.assertLess(build.index("Run unit tests, including Kotlin"),build.index(label))
        self.assertLess(build.index(label),build.index("Assemble debug APK"))

    def test_focused_decision_report_is_in_required_endurance_gate(self):
        report=WF.split("  rust_endurance_report:\n",1)[1].split("  hud_select:\n",1)[0]
        self.assertIn("rust-adaptive-comparison",report)
        self.assertIn("rust-feed-complete-comparison",report)
        self.assertIn("scripts/ci_adaptive.py decision",report)
        self.assertIn("decision-evidence.json",report)
        self.assertIn("rust-endurance-summary",report)
        self.assertIn('test "$ENDURANCE_REPORT_RESULT" = success',WF)
