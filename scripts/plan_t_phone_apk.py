from rename_compatibility import require_current_namespace
"""Build a phone candidate using native bytes from a verified full release."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import zipfile
from xml.etree import ElementTree

import ci_resume as ci
from architecture_g0_stage import digest
from plan_s_layout_diagnostic import APK, certificates, libraries, require, version
from stage_hud_swappy_jni import EXPECTED as HUD_LIBRARIES


def native_inventory(apk):
    with zipfile.ZipFile(apk) as archive:
        names = [name for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")]
        required = set(libraries(apk)) | {"lib/" + path for path in HUD_LIBRARIES}
        require(len(set(names)) == len(names) and required <= set(names), "Incomplete baseline native or HUD ABI set")
        return {name: hashlib.sha256(archive.read(name)).hexdigest() for name in names}


def validate_inputs(paths, old_workflow, current_workflow):
    allowed = {ci.WORKFLOW, "scripts/plan_t_phone_apk.py", "scripts/plan_t_phone_instrumentation.sh"}
    for path in paths:
        if path in allowed or path.startswith(("docs/", "app/src/test/", "app/src/androidTest/")):
            continue
        if re.fullmatch(r"app/src/main/java/.+\.(?:kt|java)|scripts/test_[^/]+\.py", path):
            continue
        raise ValueError(f"Changed build input requires the full release workflow: {path}")

    def native_workflow(text):
        header, jobs = text.split("\njobs:\n", 1)
        parts = re.split(r"(?m)^  ([a-z0-9_]+):\n", jobs)
        # Only the diagnostic job and its dispatch selector may differ.
        protected = {name: block for name, block in zip(parts[1::2], parts[2::2])
                     if name not in ("plan_s_layout_diagnostic", "plan_i_prepare")}
        before_inputs, dispatch = header.split("\n  workflow_dispatch:", 1)
        return before_inputs, dispatch.split("\npermissions:\n", 1)[1], protected

    require(native_workflow(old_workflow) == native_workflow(current_workflow),
            "Full release or native workflow changed; use the full build")


def validate_run(run, repo):
    require(run["head_branch"] == ci.BRANCH and run["path"] == ci.WORKFLOW
            and run["head_repository"]["full_name"] == repo
            and run["status"] == "completed" and run["conclusion"] == "success",
            "Baseline must be a successful release from this branch and repository")


def prepare(root, run_id):
    require(bool(re.fullmatch(r"[1-9][0-9]*", run_id)), "Expected numeric full release run ID")
    repo = os.environ["GITHUB_REPOSITORY"]
    head = ci.git("rev-parse", "HEAD")
    require(head == os.environ["GITHUB_SHA"] and os.environ["GITHUB_REF"] == "refs/heads/" + ci.BRANCH,
            "Unexpected candidate checkout")
    run = ci.api(f"repos/{repo}/actions/runs/{run_id}")
    validate_run(run, repo)
    base = run["head_sha"]
    require_current_namespace(base)
    subprocess.run(["git", "merge-base", "--is-ancestor", base, head], check=True)
    changed = ci.git("diff", "--name-only", "--no-renames", base, head).splitlines()
    validate_inputs(changed, ci.git("show", f"{base}:{ci.WORKFLOW}"), ci.git("show", f"{head}:{ci.WORKFLOW}"))
    artifacts = ci.artifact_catalog(ci.list_all(repo, run_id, "artifacts"))
    root.mkdir(parents=True, exist_ok=False)
    ci.download(repo, artifacts["grandvisor-hevc-output-parameter-validation"], root / "media")
    fixture, = (root / "media").rglob("tizen_grid_composed_2x1.hevc")
    # These three metadata tests select only the first feed. Their HLS fixture
    # builder needs two elementary streams to construct its in-memory origin.
    (root / "metadata-test").mkdir()
    for name in ("feed_a.hevc", "feed_b.hevc"):
        os.link(fixture, root / "metadata-test" / name)
    ci.download(repo, artifacts["plan-j-release-provenance"], root / "release")
    ci.download(repo, artifacts["grandvisor-debug-apk"], root / "prior")
    proof = ci.read(root / "release/plan-j-release.json")
    prior = root / "prior/app-debug.apk"
    require(proof["sourceSha"] == base and proof["apkSha256"] == digest(prior)
            and proof["qualification"] == "CLEAR_DECODER_REGRESSION_NOT_PHYSICAL_ACCEPTANCE",
            "Baseline APK must match the full release playback proof")
    hashes = native_inventory(prior)
    with zipfile.ZipFile(prior) as archive:
        for name in set(libraries(prior)) | {"lib/" + path for path in HUD_LIBRARIES}:
            directory = "hud-jni" if name.removeprefix("lib/") in HUD_LIBRARIES else "jni"
            target = root / directory / Path(name).relative_to("lib")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(name))
    ci.dump(root / "candidate.json", dict(sourceSha=head, nativeSourceSha=base, nativeSourceRun=run_id,
            priorApkSha256=proof["apkSha256"], nativeLibraries=hashes, changedFiles=changed))


def test_count(directory):
    reports = [ElementTree.parse(path).getroot() for path in directory.glob("TEST-*.xml")]
    cases = [case for report in reports for case in report.findall("testcase")]
    require(cases and all(not any(case.find(tag) is not None for tag in ("skipped", "error", "failure"))
                          for case in cases), "Focused tests missing, skipped or failed")
    warm = {case.get("name") for case in cases if case.get("classname", "").endswith(".F1HlsFeedCaptureTest")}
    require({"speculativelyWarmedMetadataUsesOnlyExistingClearOfferAndNeverFetchesMedia",
             "noStoreMetadataCannotReportASuccessfulWarmup", "obsoleteWarmupStopsBeforeTheNextRequest"} <= warm,
            "Missing picker metadata evidence")
    return len(cases)


def verify(root):
    proof = ci.read(root / "candidate.json")
    prior = root / "prior/app-debug.apk"
    require(native_inventory(APK) == proof["nativeLibraries"], "Native packaging mismatch")
    require(certificates(APK) == certificates(prior), "Candidate signer differs from installed release")
    package, code = version(APK)
    old_package, old_code = version(prior)
    require(package == old_package == "app.grandvisor" and code > old_code
            and code == 100000 + 2 * (1236 + int(os.environ["GITHUB_RUN_NUMBER"])), "Invalid upgrade")
    proof.update(apkSha256=digest(APK), versionCode=code, qualification="COMBINED_PHONE_TEST_CANDIDATE",
                 focusedJvmTestsPassed=test_count(Path("app/build/test-results/testDebugUnitTest")), physicalAcceptance="pending", fullReleaseMatrix="not run on candidate")
    ci.dump(root / "candidate.json", proof)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("prepare", "verify"))
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.action == "prepare":
        prepare(args.directory, os.environ["BASELINE_RUN"])
    else:
        verify(args.directory)
