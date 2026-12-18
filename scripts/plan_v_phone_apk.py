from rename_compatibility import require_current_namespace
"""Focused phone candidate with an optional exact-input retry of successful prerequisite jobs."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import zipfile
from datetime import datetime, timezone

import ci_resume as ci
import architecture_g0_stage as stage
from architecture_g0_stage import digest
from architecture_g0_build_id import build_id
from plan_s_layout_diagnostic import APK, certificates, require, version
from plan_t_phone_apk import native_inventory, test_count, validate_run
from stage_hud_swappy_jni import EXPECTED as HUD, fingerprint, SYMBOLS
from verify_minified_native_packaging import ABIS, verify_elf, inventory, swappy_inventory, shared_runtime_inventory, swappy_notices
from plan_v_phone_instrumentation import verify as verify_named_instrumentation

RUST_ROOT = "native/architecture-g"
RUST_LIB = "libpitwall_g0.so"
MAX_CANDIDATE_DURATION_NS = 20 * 60 * 1_000_000_000
TIMING_SCOPE = "candidate runner steps after checkout through immediately before timing receipt finalization"
TIMING_EXCLUDED = ("source checkout", "plan_v_native", "plan_v_host_regression", "plan_v_inputs", "artifact upload")
SWAPPY_INPUTS = ("app/src/main/cpp/hud", "app/src/hudSwappyProof", "app/src/main/jniLibs",
                 "app/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle",
                 "scripts/stage_hud_swappy_jni.py")
# Notice generation is packaging-only, not a native compiler input. Its exact
# bytes are independently checked against the sealed prior and rebuilt APKs.
FIXTURE_INPUTS = ("tools/generate_hevc_fixtures.py", "tools/generate_hevc_tile_fixtures.py",
                  "tools/generate_hevc_tile_2x2_fixtures.py", "tools/validate_hevc_tizen_grid_composer.py",
                  "tools/validate_hevc_cmaf_grid.py", "tools/validate_hevc_output_parameters.py")
REQUIRED_CLASSES = {
    "app.grandvisor.ArchiveCompositionSourcePolicyTest",
    "app.grandvisor.A2MediaAdmissionClassificationTest",
    "app.grandvisor.B972R4PolicyTest",
    "app.grandvisor.CastHandoffTest",
    "app.grandvisor.CastTimingProtocolTest",
    "app.grandvisor.CatalogueGenerationOwnerTest",
    "app.grandvisor.ControllerAttachmentTest",
    "app.grandvisor.ControllerSecurityOwnerTest",
    "app.grandvisor.DefaultNetworkEpochTest",
    "app.grandvisor.DeferredFeedPlayerTest",
    "app.grandvisor.DriverTimingSnapshotOwnershipTest",
    "app.grandvisor.DriverTimingTest",
    "app.grandvisor.F1TvApiConnectionOwnershipTest",
    "app.grandvisor.FlagsTest",
    "app.grandvisor.HudPresentationProbeTest",
    "app.grandvisor.InstalledClearTileBindingTest",
    "app.grandvisor.LatestPreferenceSnapshotTest",
    "app.grandvisor.LiveTimingTest",
    "app.grandvisor.LiveTimingNegotiationTest",
    "app.grandvisor.SharedPlayOfferTest",
    "app.grandvisor.MediaMemoryAccountingTest",
    "app.grandvisor.MediaRequestRoleTest",
    "app.grandvisor.NativeSeekCandidateTest",
    "app.grandvisor.OriginRecoveryDataSourceTest",
    "app.grandvisor.OriginRecoveryGateTest",
    "app.grandvisor.OverlayMotionAdmissionTest",
    "app.grandvisor.OverlayPerformanceProbeTest",
    "app.grandvisor.OverlayPositionSamplerTest",
    "app.grandvisor.OverlayRetiredSnapshotCacheTest",
    "app.grandvisor.OvertakeEngineTest",
    "app.grandvisor.PerFeedQualityPolicyTest",
    "app.grandvisor.PlanA2QualificationTest",
    "app.grandvisor.PlanA2ActivationEvidenceTest",
    "app.grandvisor.PlanA2ForegroundStopTest",
    "app.grandvisor.PlanA2AutomaticScheduleTest",
    "app.grandvisor.PickerReadCancellationTest",
    "app.grandvisor.PlanA2SessionCoreParityTest",
    "app.grandvisor.PlanAActionTraceTest",
    "app.grandvisor.PlanAPhysicalGateMatrixTest",
    "app.grandvisor.PlanAThreadCpuSamplerTest",
    "app.grandvisor.PlanJWorkloadKeyTest",
    "app.grandvisor.PlanRNativeFallbackPolicyTest",
    "app.grandvisor.PlanROverlayEvidenceTest",
    "app.grandvisor.PlanRProductionProfileTest",
    "app.grandvisor.PlanRScenarioScheduleTest",
    "app.grandvisor.PlanSProgressiveFaultTest",
    "app.grandvisor.PlanSTransitionEvidenceTest",
    "app.grandvisor.PlanVExportWorkerTest",
    "app.grandvisor.PlanVOverlayComparisonTest",
    "app.grandvisor.PlanVTransportAttemptExportTest",
    "app.grandvisor.PlanA22CampaignTest",
    "app.grandvisor.PlanA22ResumeTest",
    "app.grandvisor.PlanA31PickerInputTest",
    "app.grandvisor.ReplayCoreCacheTest",
    "app.grandvisor.tiled.ArchiveCameraChangeTest",
    "app.grandvisor.PlanVTransportComparisonTest",
    "app.grandvisor.PlanVTransportPendingExportsTest",
    "app.grandvisor.PlanVTransportSealedAttemptTest",
    "app.grandvisor.PlaybackTimingWorkCoordinatorTest",
    "app.grandvisor.ProcessMemoryDiagnosticTest",
    "app.grandvisor.SelectionPresentationTraceTest",
    "app.grandvisor.SelectionTransitionCoordinatorTest",
    "app.grandvisor.TimingOverlayKeyTest",
    "app.grandvisor.TowerRegionVisualKeysTest",
    "app.grandvisor.TrackMapControlsTest",
    "app.grandvisor.ViewerOutputTest",
    "app.grandvisor.cast.BakedCastSegmentQueueTest",
    "app.grandvisor.cast.CastSidecarMetadataTest",
    "app.grandvisor.cast.RelayResourceStoreTest",
    "app.grandvisor.scene.BakedSupplementalRevisionsTest",
    "app.grandvisor.scene.ClearSceneOwnerReusePolicyTest",
    "app.grandvisor.scene.SceneAtlasFrameFenceTest",
    "app.grandvisor.scene.SceneCodecTimestampCorrelationTest",
    "app.grandvisor.scene.SceneOutputReadinessTest",
    "app.grandvisor.scene.SceneQuadBufferCacheTest",
    "app.grandvisor.scene.SelectionSwapEvidenceTest",
    "app.grandvisor.tiled.ArchiveCompositionStartupTest",
    "app.grandvisor.tiled.ArchiveDashSegmentSelectorTest",
    "app.grandvisor.tiled.ArchiveLaneCandidateTest",
    "app.grandvisor.tiled.ArchivePreparedHandoffTest",
    "app.grandvisor.tiled.ArchiveResponseFreshnessTest",
    "app.grandvisor.tiled.ArchiveSegmentDeliveryTest",
    "app.grandvisor.tiled.CmafHttpReaderTest",
    "app.grandvisor.tiled.CodecInventoryCacheTest",
    "app.grandvisor.tiled.F1HlsFeedCaptureTest",
    "app.grandvisor.tiled.FiniteArchiveMetadataReuseTest",
    "app.grandvisor.tiled.F1ArchiveCaptureRetirementTest",
    "app.grandvisor.tiled.MetadataIndexCandidateTest",
    "app.grandvisor.tiled.NativePlanVGeometryTest",
    "app.grandvisor.tiled.OptionalGroupReceiptTest",
    "app.grandvisor.tiled.PreparedArchivePlaylistStoreTest",
    "app.grandvisor.tiled.ProgressiveReuseGateTest",
}
REQUIRED_METHODS = {
    ("app.grandvisor.PickerReadCancellationTest", "cancelledMediaOpenClosesItsBodyOnEitherSideOfResponseDelivery"),
    ("app.grandvisor.PickerReadCancellationTest", "completedMediaOpenLeavesBodyOwnedByDataSource"),
    ("app.grandvisor.scene.SelectionSwapEvidenceTest", "codecResetReportsRecoveryWithoutQualifyingContinuity"),
    ("app.grandvisor.SharedPlayOfferTest", "legacyArchiveMissingSharedOfferAllowsTheSameChannelStandalone"),
    ("app.grandvisor.tiled.NativePlanVGeometryTest", "fullCanvasHasDistinctPacketAndCacheIdentity"),
    ("app.grandvisor.CastHandoffTest", "diagnosticEnabledStartupHandlesSynchronousPlaceholderTimeline"),
    ("app.grandvisor.CastHandoffTest", "protectedExternalOutputRequiresBothSecureAndProtectedBufferFlags"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "nativeVodHasOneFiniteVideoTrackAndSupportsNonSequentialReads"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "legacyAvcMasterReportsTheExactOrdinaryOfferWithoutTryingCmaf"),
    ("app.grandvisor.ArchiveCompositionSourcePolicyTest", "avcCompatibilityRequiresTheExactOrdinaryOfferAndClearHlsSelection"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "noStoreMetadataCannotReportASuccessfulWarmup"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "obsoleteWarmupStopsBeforeTheNextRequest"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "speculativelyWarmedMetadataUsesOnlyExistingClearOfferAndNeverFetchesMedia"),
    ("app.grandvisor.tiled.F1HlsFeedCaptureTest", "warmedMetadataIsConsumedByActualVodPreparation"),
}


def checkout():
    head = ci.git("rev-parse", "HEAD")
    ref = os.environ["GITHUB_REF"]
    accepted = ref == "refs/heads/" + ci.BRANCH
    if ref == "refs/heads/native-rust" and os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch":
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        inputs = event.get("inputs") or {}
        resume = inputs.get("resume_run_id") or ""
        accepted = (inputs.get("plan_i_phase") == "plan-v-phone-apk" and ":" not in resume
                    and ("BASELINE_RUN" not in os.environ or os.environ["BASELINE_RUN"] == resume))
    require(head == os.environ["GITHUB_SHA"] and accepted,
            "Unexpected source or branch")
    return head


def unchanged(base, head, paths):
    require(not ci.git("diff", "--name-only", "--no-renames", base, head, "--", *paths),
            "Reused inputs changed; use full regression build: " + ", ".join(paths))


# Only the precise already-reviewed test-runtime SDK filter change is outside
# the Swappy production recipe. Do not ignore arbitrary Gradle edits, compiler
# flags, packaging, SDK version, CMake or dependency changes.
SWAPPY_TEST_ONLY_OLD = """            // Robolectric 4.16.1 supports Android 16 / API 36 on JDK 21. Some
            // tests inherit an older maximum SDK from Compose test libraries.
            // Run the application test runtime on API 36 explicitly instead
            // of downgrading the shipping targetSdk or skipping tests.
            it.systemProperty("robolectric.enabledSdks", "36")"""
SWAPPY_TEST_ONLY_NEW = """            // Default is API 36 (robolectric.properties). Explicit API
            // 33/34 device coverage must also execute: filtering to 36
            // alone produces misleading zero-duration class placeholders
            // rather than actually running those annotated tests.
            it.systemProperty("robolectric.enabledSdks", "33,34,36")"""


def unchanged_swappy_inputs(base, head):
    changed=ci.git("diff","--name-only","--no-renames",base,head,"--",*SWAPPY_INPUTS)
    if not changed:
        return "EXACT_SWAPPY_RECIPE"
    require(changed.splitlines()==["app/build.gradle.kts"],
            "Reused Swappy inputs changed; use full regression build")
    old=ci.git("show",f"{base}:app/build.gradle.kts")
    new=ci.git("show",f"{head}:app/build.gradle.kts")
    require(old.count(SWAPPY_TEST_ONLY_OLD)==1 and
            old.replace(SWAPPY_TEST_ONLY_OLD,SWAPPY_TEST_ONLY_NEW,1)==new,
            "Reused Swappy Gradle recipe changed outside exact test-only SDK filter")
    return "EXACT_SWAPPY_RECIPE_EXCEPT_ROBOLECTRIC_TEST_SDK_FILTER"


def unique(root, name):
    paths = list(root.rglob(name))
    require(len(paths) == 1 and paths[0].is_file(), "Missing or ambiguous input: " + name)
    return paths[0]


def timing_identity(env):
    keys = ("GITHUB_SHA", "GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT", "RUNNER_NAME",
            "RUNNER_OS", "RUNNER_ARCH", "RUNNER_TEMP")
    require(all(isinstance(env.get(k), str) and env[k] for k in keys), "Missing candidate runner timing identity")
    require(re.fullmatch(r"[0-9a-f]{40}", env["GITHUB_SHA"]) is not None, "Invalid timing source SHA")
    return {"sourceSha": env["GITHUB_SHA"], "runId": env["GITHUB_RUN_ID"],
            "runAttempt": env["GITHUB_RUN_ATTEMPT"],
            "runner": {"name": env["RUNNER_NAME"], "os": env["RUNNER_OS"],
                       "arch": env["RUNNER_ARCH"], "temp": str(Path(env["RUNNER_TEMP"]).resolve())}}


def timing_start(path, env=None, monotonic_ns=time.monotonic_ns, wall_utc=None):
    env = os.environ if env is None else env
    identity = timing_identity(env)
    receipt = {"schema": 1, **identity, "scope": TIMING_SCOPE,
               "startedMonotonicNs": monotonic_ns(),
               "startedAtUtc": wall_utc or datetime.now(timezone.utc).isoformat(),
               "excluded": list(TIMING_EXCLUDED)}
    ci.dump(path, receipt)
    return receipt


def seal_timing(proof, started, env=None, monotonic_ns=time.monotonic_ns, wall_utc=None):
    env = os.environ if env is None else env
    identity = timing_identity(env)
    require(started.get("schema") == 1 and started.get("scope") == TIMING_SCOPE and
            started.get("excluded") == list(TIMING_EXCLUDED), "Invalid candidate timing start receipt")
    for key, value in identity.items():
        require(started.get(key) == value, "Candidate timing runner/source identity changed")
    require(proof.get("sourceSha") == identity["sourceSha"], "Candidate timing source differs from manifest")
    end_ns = monotonic_ns()
    start_ns = started.get("startedMonotonicNs")
    require(isinstance(start_ns, int) and 0 <= start_ns <= end_ns, "Invalid candidate monotonic clock interval")
    elapsed = end_ns - start_ns
    require(elapsed <= MAX_CANDIDATE_DURATION_NS, "Candidate runner scope exceeded 20 minutes")
    return {"schema": 1, **identity, "scope": TIMING_SCOPE,
            "excluded": list(TIMING_EXCLUDED), "startedAtUtc": started["startedAtUtc"],
            "finishedAtUtc": wall_utc or datetime.now(timezone.utc).isoformat(),
            "durationNs": elapsed, "durationMs": elapsed // 1_000_000,
            "limitMs": MAX_CANDIDATE_DURATION_NS // 1_000_000,
            "qualification": "MEASURED_CANDIDATE_RUNNER_SCOPE_NOT_FULL_WORKFLOW_TIME"}


def timing_finish(root, output, timing_start_path, env=None, monotonic_ns=time.monotonic_ns, wall_utc=None):
    env = os.environ if env is None else env
    proof_path = root / "candidate.json"
    proof = ci.read(proof_path)
    receipt = seal_timing(proof, ci.read(timing_start_path), env, monotonic_ns, wall_utc)
    require("timingReceipt" not in proof, "Candidate timing receipt already sealed")
    proof["timingReceipt"] = receipt
    ci.dump(proof_path, proof)
    output.mkdir(parents=True, exist_ok=True)
    shutil.copy2(proof_path, output / "candidate.json")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with Path(summary).open("a", encoding="utf-8") as stream:
            stream.write(f"\nCandidate runner scope: {receipt['durationMs']} ms; limit 1200000 ms. "
                         "Scope excludes checkout, prerequisite jobs, and artifact upload.\n")
    return receipt


def fixture_hash(data):
    return hashlib.sha256(data).hexdigest()


def sealed_app_source(proof, base):
    """A successful regression can independently reuse exact production APK
    bytes while rebuilding its harness. Preserve both provenance identities."""
    require(proof.get("sourceSha")==base and proof.get("testSourceSha",base)==base,
            "Regression harness source mismatch")
    app=proof.get("appSourceSha",base)
    require(re.fullmatch(r"[0-9a-f]{40}",app or "") is not None,
            "Invalid sealed app source")
    if app!=base:
        reuse=proof.get("independentApkReuse",{})
        staged=reuse.get("stagedApks",{})
        require(reuse.get("originalSource")==app and reuse.get("testSource")==base and
                reuse.get("originalBuild")==proof.get("originalAppBuild") and
                staged.get("app/build/outputs/apk/debug/app-debug.apk")==proof.get("apkSha256") and
                staged.get("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")==proof.get("testApkSha256"),
                "Unproven independently reused baseline APK")
    return app


def prepare(root, run_id):
    head = checkout()
    staging_secret=os.environ.pop("STAGING_KEY_MATERIAL","")
    require(bool(re.fullmatch(r"[1-9][0-9]*", run_id)), "Expected numeric full regression run ID")
    repo = os.environ["GITHUB_REPOSITORY"]
    run = ci.api(f"repos/{repo}/actions/runs/{run_id}")
    validate_run(run, repo)
    base = run["head_sha"]
    require_current_namespace(base)
    subprocess.run(["git", "merge-base", "--is-ancestor", base, head], check=True)
    unchanged_swappy_inputs(base, head)
    unchanged(base, head, FIXTURE_INPUTS)
    artifacts = ci.artifact_catalog(ci.list_all(repo, run_id, "artifacts"))
    root.mkdir(parents=True, exist_ok=False)
    evidence = {}
    for name, folder in (("grandvisor-hevc-output-parameter-validation", "media"),
                         ("plan-j-release-provenance", "release"),
                         ("grandvisor-debug-apk", "prior"),
                         ("pitwall-apk-footprint-audit", "footprint")):
        evidence[name] = ci.download(repo, artifacts[name], root / folder)
    proof = ci.read(unique(root / "release", "plan-j-release.json"))
    prior = unique(root / "prior", "app-debug.apk")
    require(proof["sourceSha"] == base and proof["apkSha256"] == digest(prior)
            and proof["qualification"] == "CLEAR_DECODER_REGRESSION_NOT_PHYSICAL_ACCEPTANCE",
            "Baseline app and test APKs must match the successful full regression")
    # The successful full regression may have tested independently reused
    # production APK bytes. Bind Swappy to the actual app source, not the
    # newer test-only workflow source; still require unchanged recipe.
    app_source=sealed_app_source(proof,base)
    subprocess.run(["git","merge-base","--is-ancestor",app_source,base],check=True)
    unchanged_swappy_inputs(app_source,head)
    # Exact canonical Swappy source/ABI proof, not inherited application Rust.
    manifest = ci.read(unique(root / "footprint", "swappy-staged-jni.json"))
    require(manifest["sourceSha"] == app_source and set(manifest["native"]) == HUD,
            "Missing exact Swappy provenance")
    swappy_inventory(prior)
    shared_runtime_inventory(prior)
    swappy_notices(prior)
    with zipfile.ZipFile(prior) as apk:
        for name in sorted(HUD):
            data = apk.read("lib/" + name)
            verify_elf(data, name.split("/")[0], name)
            require(manifest["native"][name] == fingerprint(data), "Swappy canonical bytes mismatch")
            if name.endswith("libpitwall_hud_swappy.so"):
                require(all(symbol in data for symbol in SYMBOLS), "Missing Swappy JNI symbols")
            file = root / "hud-jni" / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
    # The prior marked video fixture must equal the bytes in its tested APK.
    # Re-decode both fixture types independently; these remain test inputs,
    # never evidence that the new Rust compositor already passed.
    video = unique(root / "media", "hevc_tizen_cmaf_grid.mp4")
    elementary = unique(root / "media", "tizen_grid_composed_2x1.hevc")
    # Feature branch publication retains the harness only inside the
    # encrypted exact-source stage, not a public instrument APK artefact.
    stage_name = f"g0-encrypted-stage-{run_id}-{run['run_attempt']}"
    with tempfile.TemporaryDirectory(prefix="plan-v-prior-harness-") as tmp:
        temp=Path(tmp)
        evidence[stage_name]=ci.download(repo,artifacts[stage_name],temp/"encrypted")
        bundle=unique(temp/"encrypted","g0-stage.gpg")
        require(digest(bundle)==proof["bundleSha256"],"Prior stage differs from tested regression bundle")
        decrypted=temp/"stage.tar"
        stage.crypt("unpack",bundle,decrypted,stage.derive(staging_secret,stage_name),temp/"gpg")
        stage.unpack(temp/"unpacked",decrypted)
        prior_test=unique(temp/"unpacked","app-debug-androidTest.apk")
        prior_test_sha=digest(prior_test)
        require(prior_test_sha==proof["testApkSha256"],"Baseline regression test APK differs from sealed harness")
        with zipfile.ZipFile(prior_test) as apk:
            require(fixture_hash(apk.read("assets/hevc_tizen_cmaf_grid.mp4")) == digest(video),
                    "Marked fixture differs from previously exercised asset")
    for path in (video, elementary):
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-threads", "2",
                        "-i", str(path), "-map", "0:v:0", "-f", "null", "-"], check=True, timeout=90)
    (root / "metadata-test").mkdir()
    (root / "phone-test-assets").mkdir()
    shutil.copy2(video, root / "phone-test-assets" / video.name)
    for name in ("feed_a.hevc", "feed_b.hevc"):
        os.link(elementary, root / "metadata-test" / name)
    ci.dump(root / "candidate.json", dict(sourceSha=head, fixtureSourceSha=base, fixtureSourceRun=run_id,
             priorApkSha256=digest(prior), priorTestApkSha256=prior_test_sha,
             fixtureSha256={video.name: digest(video), elementary.name: digest(elementary)},
             swappySourceSha=app_source, swappyBytes=manifest["native"], reusedArtifacts=evidence,
             qualification="UNBUILT_PHYSICAL_CANDIDATE", fullReleaseMatrix="NOT_RUN", physicalAcceptance="PENDING"))
    require(not (root / "jni").exists(), "Unexpected prior application Rust staging")


RETRY_JOBS = {
    "native": ("Plan V fresh current-source Rust Android four ABIs",
               "Compile all current Rust JNI ABIs (never reuse prior app .so)", "plan-v-current-native-abi-proof"),
    "inputs": ("Plan V independently verified unchanged fixture and Swappy inputs",
               "Verify exact prior signed baseline and independent marked fixture bytes", "plan-v-unchanged-fixture-and-swappy-inputs"),
}


def split_runs(value):
    require(re.fullmatch(r"[1-9][0-9]*(?::[1-9][0-9]*(?::inputs-only)?)?", value),
            "Expected baseline[:prior-candidate[:inputs-only]] run IDs")
    baseline, _, candidate = value.removesuffix(":inputs-only").partition(":")
    require(baseline != candidate, "Release baseline and candidate must be different runs")
    return baseline, candidate


def compile_recipe(workflow):
    job = workflow.split("\n  plan_v_native:\n", 1)[1].split("\n  plan_v_host_regression:\n", 1)[0]
    step = job.split("      - name: " + RETRY_JOBS["native"][1] + "\n", 1)[1]
    return step.split("        run: |\n", 1)[1].split("\n      - ", 1)[0]


def retry(root, kind, value):
    require(os.environ.get("GITHUB_REF") != "refs/heads/native-rust", "Native-rust requires fresh prerequisites")
    baseline, prior = split_runs(value)
    require(kind != "native" or not value.endswith(":inputs-only"), "Inputs-only retry requires fresh native compilation")
    require(prior and prior != os.environ["GITHUB_RUN_ID"], "Retry needs a previous candidate run")
    repo, head = os.environ["GITHUB_REPOSITORY"], checkout()
    run = ci.api(f"repos/{repo}/actions/runs/{prior}")
    sha = run["head_sha"]
    require_current_namespace(sha)
    require(run["id"] == int(prior) and run["event"] == "workflow_dispatch" and run["status"] == "completed"
            and run["head_branch"] == ci.BRANCH and run["path"] == ci.WORKFLOW
            and run["head_repository"]["full_name"] == repo and re.fullmatch(r"[0-9a-f]{40}", sha),
            "Wrong candidate repository, branch, workflow or run")
    subprocess.run(["git", "merge-base", "--is-ancestor", sha, head], check=True)
    job_name, proof_step, artifact_name = RETRY_JOBS[kind]
    attempt = run["run_attempt"]
    jobs = ci.list_all(repo, f"{prior}/attempts/{attempt}", "jobs")
    matched = [j for j in jobs if j["name"] == job_name]
    require(len(matched) == 1, "Missing or ambiguous candidate producer job")
    job = matched[0]
    require(job["run_id"] == int(prior) and job["head_sha"] == sha and job["run_attempt"] == attempt
            and job["status"] == "completed" and job["conclusion"] == "success"
            and any(step["name"] == proof_step and step["conclusion"] == "success" for step in job["steps"]),
            "Previous exact producer did not execute its fresh proof successfully")
    artifact = ci.artifact_catalog(ci.list_all(repo, prior, "artifacts"))[artifact_name]
    require(artifact["workflow_run"]["id"] == int(prior) and artifact["workflow_run"]["head_sha"] == sha
            and job["started_at"] <= artifact["created_at"] <= job["completed_at"],
            "Immutable artifact does not belong to the successful source job")
    evidence = dict(sourceSha=sha, runId=prior, attempt=attempt, jobId=job["id"],
                    artifact=ci.download(repo, artifact, root))
    if kind == "native":
        require(compile_recipe(ci.git("show", f"{sha}:{ci.WORKFLOW}")) ==
                compile_recipe(Path(ci.WORKFLOW).read_text()), "Native compiler recipe changed")
        unchanged(sha, head, (".cargo", "native/.cargo", "rust-toolchain.toml", "rust-toolchain"))
        checked_native(root, source=sha)
        require((root/"Cargo.lock").read_bytes() == Path(RUST_ROOT, "Cargo.lock").read_bytes()
                and "release: 1.91.1" in (root/"toolchain.txt").read_text().splitlines(),
                "Native lockfile or compiler report mismatch")
        for abi in ABIS:
            library = root/"abi"/abi/RUST_LIB
            verify_elf(library.read_bytes(), abi, str(library))
            actual = build_id(subprocess.check_output(["readelf", "-n", str(library)], text=True))
            require(actual == ci.read(root/"native.json")["abis"][abi]["buildId"], "Prior ELF build ID changed")
        require(not (root/"retry-origin.json").exists(), "Expected original native compiler output")
        ci.dump(root/"retry-origin.json", evidence)
    else:
        release = ci.api(f"repos/{repo}/actions/runs/{baseline}")
        validate_run(release, repo)
        base = release["head_sha"]
        require_current_namespace(base)
        subprocess.run(["git", "merge-base", "--is-ancestor", base, sha], check=True)
        unchanged_swappy_inputs(base, head)
        unchanged(base, head, FIXTURE_INPUTS)
        proof = ci.read(root/"candidate.json")
        require(proof["sourceSha"] == sha and proof["fixtureSourceSha"] == base
                and proof["fixtureSourceRun"] == baseline and proof["qualification"] == "UNBUILT_PHYSICAL_CANDIDATE",
                "Fixture producer did not verify this release baseline")
        manifest = ci.artifact_catalog(ci.list_all(repo, baseline, "artifacts"))
        for name, original in proof["reusedArtifacts"].items():
            require(original["digest"] == manifest[name]["digest"] and original["id"] == manifest[name]["id"],
                    "Baseline evidence identity changed")
        require({"plan-j-release-provenance", "pitwall-apk-footprint-audit", "grandvisor-debug-apk",
                 "grandvisor-hevc-output-parameter-validation",
                 f"g0-encrypted-stage-{baseline}-{release['run_attempt']}"} == set(proof["reusedArtifacts"]),
                "Baseline evidence incomplete")
        apk = root/"prior"/"app-debug.apk"
        with tempfile.TemporaryDirectory() as temp:
            ci.download(repo, manifest["plan-j-release-provenance"], Path(temp)/"proof")
            seal = ci.read(unique(Path(temp), "plan-j-release.json"))
        require(seal["sourceSha"] == base and seal["apkSha256"] == proof["priorApkSha256"] == digest(apk)
                and seal["testApkSha256"] == proof["priorTestApkSha256"]
                and seal["qualification"] == "CLEAR_DECODER_REGRESSION_NOT_PHYSICAL_ACCEPTANCE",
                "Reused inputs differ from sealed release")
        app_source=sealed_app_source(seal,base)
        require(proof["swappySourceSha"]==app_source,"Swappy original app source changed")
        subprocess.run(["git","merge-base","--is-ancestor",app_source,base],check=True)
        unchanged_swappy_inputs(app_source,head)
        swappy_notices(apk)
        hashes = proof["fixtureSha256"]
        require(digest(root/"phone-test-assets"/"hevc_tizen_cmaf_grid.mp4") == hashes["hevc_tizen_cmaf_grid.mp4"]
                and all(digest(root/"metadata-test"/n) == hashes["tizen_grid_composed_2x1.hevc"]
                        for n in ("feed_a.hevc", "feed_b.hevc")), "Marked fixture bytes changed")
        with zipfile.ZipFile(apk) as archive:
            require(set(proof["swappyBytes"]) == set(HUD) and all(
                (root/"hud-jni"/n).read_bytes() == archive.read("lib/" + n) and
                fingerprint(archive.read("lib/" + n)) == proof["swappyBytes"][n] for n in HUD),
                "Swappy input differs from release APK")
        proof.update(sourceSha=head, fixturePreparation=evidence)
        ci.dump(root/"candidate.json", proof)


def native_manifest(root):
    head = checkout()
    require(not ci.git("status", "--porcelain", "--untracked-files=all", "--", RUST_ROOT),
            "Native source differs from exact checkout")
    proof = {}
    for abi in ABIS:
        path = root / "abi" / abi / RUST_LIB
        data = path.read_bytes()
        verify_elf(data, abi, str(path))
        elf = subprocess.check_output(["readelf", "-h", "-l", "-n", str(path)], text=True)
        identifier = build_id(elf)
        # ELF LOAD page alignment (64-bit Android 16KiB page-size support).
        if abi in ("arm64-v8a", "x86_64"):
            lines = elf.splitlines()
            align = [lines[i+1].split()[-1] for i, row in enumerate(lines) if row.strip().startswith("LOAD")]
            require(bool(align) and all(int(value, 16) >= 16384 for value in align), "Native ELF alignment below 16KiB")
        proof[abi] = dict(unstrippedSha256=digest(path), buildId=identifier)
    ci.dump(root / "native.json", dict(sourceSha=head, nativeTree=ci.git("rev-parse", f"{head}:{RUST_ROOT}"),
            toolchain="1.91.1", ndk="28.2.13676358", platform=29, abis=proof, freshRootCrate=True))


def checked_native(root, source=None):
    head = checkout()
    require(os.environ.get("GITHUB_REF") != "refs/heads/native-rust" or not (root/"retry-origin.json").exists(),
            "Native-rust requires fresh native output")
    if source is None and (root/"retry-origin.json").is_file():
        requested_value = os.environ["BASELINE_RUN"]
        require(not requested_value.endswith(":inputs-only"), "Inputs-only retry must not reuse native output")
        _, requested = split_runs(requested_value)
        receipt = ci.read(root/"retry-origin.json")
        require(requested and receipt["runId"] == requested, "Unexpected native retry origin")
        source = receipt["sourceSha"]
    source = source or head
    proof = ci.read(root / "native.json")
    require(proof["sourceSha"] == source and proof["nativeTree"] == ci.git("rev-parse", f"{source}:{RUST_ROOT}") == ci.git("rev-parse", f"{head}:{RUST_ROOT}")
            and proof["freshRootCrate"] is True and proof["toolchain"] == "1.91.1"
            and proof["ndk"] == "28.2.13676358" and proof["platform"] == 29 and set(proof["abis"]) == set(ABIS),
            "Native artefact source or ABI inventory mismatch")
    for abi in ABIS:
        path = root / "abi" / abi / RUST_LIB
        require(digest(path) == proof["abis"][abi]["unstrippedSha256"], "Native artifact bytes changed")
    return proof


def focused_jvm_count(reports):
    from xml.etree import ElementTree
    methods = {(case.get("classname"), case.get("name")) for p in reports.glob("TEST-*.xml")
               for case in ElementTree.parse(p).getroot().findall("testcase")}
    classes = {class_name for class_name, _ in methods}
    require(REQUIRED_CLASSES <= classes, "Required focused regression classes missing: " + str(REQUIRED_CLASSES-classes))
    require(REQUIRED_METHODS <= methods, "Required focused regression methods missing: " + str(REQUIRED_METHODS-methods))
    return test_count(reports)


def verify(root, native):
    head = checkout()
    proof = ci.read(root / "candidate.json")
    require(proof["sourceSha"] == head, "Candidate source mismatch")
    native_proof = checked_native(native)
    prior = unique(root / "prior", "app-debug.apk")
    require(digest(prior) == proof["priorApkSha256"], "Baseline bytes changed")
    # Existing full debug verifier covers signer, upgrade, 16KiB ZIP alignment,
    # ABI/build-ID match, all NativeHotPath JNI entry points and symbolication.
    subprocess.run(["bash", "scripts/verify_architecture_g0_apk.sh", str(APK), str(prior), str(native)], check=True)
    rust = inventory(APK, require_symbols=True)
    swappy_inventory(APK)
    shared_runtime_inventory(APK)
    require(swappy_notices(APK) == swappy_notices(prior), "Swappy notice identity changed")
    with zipfile.ZipFile(APK) as apk:
        for name, expected in proof["swappyBytes"].items():
            require(fingerprint(apk.read("lib/" + name)) == expected, "Reused Swappy bytes drifted")
    package, code = version(APK)
    old_package, old_code = version(prior)
    require(certificates(APK) == certificates(prior) and package == old_package == "app.grandvisor"
            and code > old_code and code == 100000 + 2 * (1236 + int(os.environ["GITHUB_RUN_NUMBER"])),
            "Invalid signed upgrade")
    test_apk = Path("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
    observed = {}
    for line in (root / "phone-apk-identities.sha256").read_text().splitlines():
        sha, name = line.split("  ", 1)
        require(name not in observed, "Duplicate instrumentation APK identity")
        observed[name] = sha
    require(observed == {str(APK): digest(APK), str(test_apk): digest(test_apk)},
            "Candidate APK differed from emulator-tested bytes")
    with zipfile.ZipFile(test_apk) as apk:
        require(fixture_hash(apk.read("assets/hevc_tizen_cmaf_grid.mp4")) ==
                proof["fixtureSha256"]["hevc_tizen_cmaf_grid.mp4"], "Candidate harness used different marked fixture")
    reports = Path("app/build/test-results/testDebugUnitTest")
    count = focused_jvm_count(reports)
    report = (root / "phone-tests.txt").read_text()
    try:
        marked_test_count = verify_named_instrumentation(report)
    except ValueError as error:
        require(False, "Marked one-decoder Android regression incomplete: " + str(error))
    origin = ci.read(native/"retry-origin.json") if (native/"retry-origin.json").is_file() else None
    proof.update(apkSha256=digest(APK), versionCode=code, nativeSourceSha=native_proof["sourceSha"],
                 nativeSourceRun=origin["runId"] if origin else os.environ["GITHUB_RUN_ID"], nativeRetryOrigin=origin, testApkSha256=digest(test_apk),
                 rustNativeProof=native_proof, rustPackaged=rust, nativeLibraries=native_inventory(APK),
                 qualification="PLAN_U_V_PHONE_TEST_CANDIDATE_NOT_RELEASE", focusedJvmTestsPassed=count,
                 markedEmulatorTests=marked_test_count, nativeHostRegression="PASSED", physicalAcceptance="PENDING")
    ci.dump(root / "candidate.json", proof)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "native", "check-native", "retry-native", "retry-inputs", "verify", "timing-start", "timing-finish"))
    parser.add_argument("directory", type=Path)
    parser.add_argument("native", type=Path, nargs="?")
    parser.add_argument("--timing-start", type=Path)
    args = parser.parse_args()
    if args.action == "timing-start":
        timing_start(args.directory)
    elif args.action == "timing-finish":
        require(args.native is not None and args.timing_start is not None, "Timing finish requires output and start receipt paths")
        timing_finish(args.directory, args.native, args.timing_start)
    elif args.action == "prepare":
        prepare(args.directory, split_runs(os.environ["BASELINE_RUN"])[0])
    elif args.action.startswith("retry-"):
        retry(args.directory, args.action.removeprefix("retry-"), os.environ["BASELINE_RUN"])
    elif args.action == "native":
        native_manifest(args.directory)
    elif args.action == "check-native":
        checked_native(args.directory)
    else:
        verify(args.directory, args.native)
