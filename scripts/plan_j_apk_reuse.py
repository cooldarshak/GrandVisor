"""Plan J release: reuse immutable app APKs independently of device-test Kotlin.

Original production identity and artifact digests are retained; a changed app,
fixture, compiler or dependency input requires a new full build.
"""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import zipfile
import ci_resume as ci
import architecture_g0_stage as stage
import plan_i_reuse as reuse

DEBUG = Path("app/build/outputs/apk/debug/app-debug.apk")
TEST = Path("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
ABIS = ("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
GUARD = "inputs.production_reuse_run_id == ''"
EXCLUDED_STEPS = "Independent APK reuse -"
EVIDENCE = ("grandvisor-unit-test-reports", "architecture-g0-apk-symbols",
            "pitwall-apk-footprint-audit", "grandvisor-hevc-output-parameter-validation",
            "pitwall-cast-layout-receiver")
SAFE = {ci.WORKFLOW, "scripts/plan_j_apk_reuse.py", "scripts/test_plan_j_apk_reuse.py",
        "scripts/plan_i_reuse.py", "scripts/test_plan_i_reuse.py",
        "scripts/plan_j_release_gate.py", "scripts/test_plan_j_release_gate.py",
        "scripts/test_ci_compile_cache.py", "scripts/test_architecture_g0_packaging_contract.py",
        "scripts/run_plan_j_playback_matrix.sh"}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def test_source(path):
    return path.startswith("app/src/androidTest/java/") and path.endswith((".kt", ".java"))


def build_contract(text):
    """Compare normal build commands/actions/env, excluding only new reuse steps/guards."""
    block = reuse.job_text(text, "build")
    header, steps = block.split("    steps:\n", 1)
    # Checkout depth can only change from 2 to full for ancestry inspection.
    parts = []
    for part in re.split(r"(?=^      - )", steps, flags=re.M):
        if part.startswith("      - name: " + EXCLUDED_STEPS):
            continue
        part = re.sub(r"^        if: " + re.escape(GUARD) + r"\n", "", part, flags=re.M)
        part = part.replace(" && " + GUARD, "")
        if part.startswith("      - name: Check out source"):
            part = part.replace("fetch-depth: 0", "fetch-depth: 2")
        parts.append(part.strip())
    return header.strip(), [p for p in parts if p]


def compatible(old, head):
    require(re.fullmatch("[0-9a-f]{40}", old) and re.fullmatch("[0-9a-f]{40}", head),
            "invalid source identity")
    subprocess.run(["git", "merge-base", "--is-ancestor", old, head], check=True)
    changed = ci.git("diff", "--name-only", "--no-renames", old, head).splitlines()
    invalid = [p for p in changed if not (test_source(p) or p in SAFE or p.startswith("docs/"))]
    require(not invalid, "production, fixture or compiler inputs changed: " + str(invalid))
    require(build_contract(ci.git("show", old + ":" + ci.WORKFLOW)) ==
            build_contract(ci.git("show", head + ":" + ci.WORKFLOW)),
            "normal production build contract changed")
    return changed


def apk_files(root):
    paths = {p.relative_to(root) for pattern in stage.PATTERNS for p in root.glob(pattern)}
    require(DEBUG in paths and TEST in paths, "missing required APKs")
    paths.add(Path(stage.BASELINE))
    return {p.as_posix(): stage.digest(root/p) for p in sorted(paths)}


def asset_hashes(apk):
    result = {}
    with zipfile.ZipFile(apk) as z:
        for entry in z.infolist():
            if entry.is_dir() or not entry.filename.startswith("assets/"):
                continue
            rel = PurePosixPath(entry.filename).relative_to("assets")
            require(rel.parts and ".." not in rel.parts and "\\" not in entry.filename
                    and entry.filename not in result, "unsafe/duplicate test asset")
            with z.open(entry) as f:
                result[entry.filename] = hashlib.file_digest(f, "sha256").hexdigest()
    return result


def restore_inputs(root, checkout):
    saved = root/"original"
    generated = root/"assets"
    generated.mkdir()
    with zipfile.ZipFile(saved/TEST) as z:
        for name, digest in asset_hashes(saved/TEST).items():
            rel = Path(name).relative_to("assets")
            checked = checkout/"app/src/androidTest/assets"/rel
            if checked.is_file():
                require(stage.digest(checked) == digest, "checked-in test asset differs")
                continue
            dest = generated/rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            with z.open(name) as src, dest.open("xb") as out:
                shutil.copyfileobj(src, out)
    with zipfile.ZipFile(saved/DEBUG) as z:
        for abi in ABIS:
            for folder, lib in (("jni", "libpitwall_g0.so"),
                                ("swappy", "libpitwall_hud_swappy.so"),
                                ("swappy", "libc++_shared.so")):
                dest = root/folder/abi/lib
                dest.parent.mkdir(parents=True, exist_ok=True)
                with z.open(f"lib/{abi}/{lib}") as src, dest.open("xb") as out:
                    shutil.copyfileobj(src, out)


def original_build(repo, run_id):
    require(re.fullmatch(r"[0-9]+", run_id), "invalid original run ID")
    run = ci.api(f"repos/{repo}/actions/runs/{run_id}")
    require(run["status"] == "completed" and run["head_branch"] == ci.BRANCH and
            run["path"].split("@")[0] == ci.WORKFLOW and run["event"] == "workflow_dispatch" and
            run["head_repository"]["full_name"] == repo, "original run identity mismatch")
    jobs = ci.list_all(repo, run_id, "jobs")
    build = reuse.good_job(jobs, reuse.JOB_NAMES["apk"])
    require(build and build["head_sha"] == run["head_sha"], "original APK job not green")
    for label in ("Run unit tests, including Kotlin analysis of real synthetic feeds",
                  "Assemble debug APK", "Verify G.0 signed native APK and build-ID-matched symbols",
                  "Upload encrypted internal test bundle"):
        require(any(s["name"] == label and s["conclusion"] == "success" for s in build["steps"]),
                "original full build gate missing: " + label)
    return run, build


def original_environment(repo, job):
    # Only extract the non-secret build timestamp and public Cast receiver ID.
    command = ["gh", "api", f"repos/{repo}/actions/jobs/{job}/logs"]
    response = subprocess.run(command, capture_output=True, text=True, timeout=120)
    # Recent gh versions reject ANSI escapes even when stdout is captured.
    # Retry only this known CLI incompatibility; raw logs never reach a terminal.
    if response.returncode and "response contains terminal escape sequences" in response.stderr:
        response = subprocess.run(command + ["--allow-escape-sequences"],
                                  capture_output=True, text=True, timeout=120)
    require(response.returncode == 0, "unable to retrieve original build environment")
    log = response.stdout
    def field(name):
        values = set(re.findall(r"(?m)^\S+Z +"+name+r": ([^\r\n]*)$", log))
        require(len(values) == 1, "missing/ambiguous original environment: " + name)
        return values.pop().strip()
    require(field("PITWALL_MINIFIED_NATIVE_PROOF") == "1" and
            field("PITWALL_ENABLE_HUD_SWAPPY") == "1", "original was not a full proof APK")
    stamp = field("PITWALL_BUILT_AT")
    cast = field("PITWALL_CAST_RECEIVER_ID")
    require(re.fullmatch(r"[A-Za-z]{3} [0-9]{1,2}, [0-9]{2}:[0-9]{2}", stamp),
            "invalid original build timestamp")
    require(cast == os.environ.get("PITWALL_CAST_RECEIVER_ID", ""), "Cast receiver configuration changed")
    return stamp


def prepare(run_id, root):
    require(os.environ["GITHUB_REF"] == "refs/heads/"+ci.BRANCH and
            os.environ["REUSE_PHASE"] == "plan-j-release" and
            os.environ["PITWALL_MINIFIED_NATIVE_PROOF"] == "1", "invalid reuse scope")
    repo = os.environ["GITHUB_REPOSITORY"]
    head = ci.git("rev-parse", "HEAD")
    run, build = original_build(repo, run_id)
    source = run["head_sha"]
    changed = compatible(source, head)
    stamp = original_environment(repo, build["id"])
    catalog = ci.artifact_catalog(ci.list_all(repo, run_id, "artifacts"))
    name = reuse.artifact_for(run, "apk")
    root.mkdir(parents=True, exist_ok=False)
    artifact = ci.download(repo, catalog[name], root/"encrypted")
    bundle = root/"encrypted/g0-stage.gpg"
    saved = root/"original"
    saved.mkdir()
    script = Path(__file__).resolve().with_name("architecture_g0_stage.py")
    subprocess.run([sys.executable, str(script), "unpack", name, str(bundle.resolve())],
                   cwd=saved, check=True)
    identities = apk_files(saved)
    rebuild = any(test_source(p) for p in changed)
    if rebuild:
        restore_inputs(root, Path.cwd())
    evidence = {label: ci.download(repo, catalog[label], root/"evidence"/label)
                for label in EVIDENCE}
    receipt = dict(schema=1, originalRun=run_id, originalBuild=run["run_number"],
                   originalSource=source, toolingSource=head, originalJob=build["id"],
                   originalStage=artifact, originalBundleSha256=stage.digest(bundle),
                   originalApks=identities, rebuildInstrumentation=rebuild,
                   originalEvidence=evidence, changedPaths=changed)
    ci.dump(root/"provenance.json", receipt)
    with open(os.environ["GITHUB_ENV"], "a") as f:
        for key, value in {
            "PITWALL_VERIFIED_DEBUG_RUN_NUMBER": run["run_number"],
            "PITWALL_BUILT_AT": stamp, "PITWALL_REUSED_APP_SHA": source,
            "PITWALL_REBUILD_TEST_APK": "true" if rebuild else "false",
            "PITWALL_ENABLE_HUD_SWAPPY": "1",
            "GRANDVISOR_HEVC_TILE_FIXTURE_DIR": root/"assets",
            "PITWALL_G0_JNI_LIB_DIR": root/"jni",
            "PITWALL_HUD_SWAPPY_JNI_DIR": root/"swappy",
        }.items():
            print(f"{key}={value}", file=f)
    print(f"Verified original production APKs from build {run['run_number']}; rebuild instrumentation={rebuild}")


def cert(apk, tools):
    output = subprocess.check_output([str(tools/"apksigner"), "verify", "--print-certs", str(apk)], text=True)
    certs = re.findall(r"(?m)^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F]+)$", output)
    require(len(certs) == 1, "unexpected APK signer inventory")
    return certs[0]


def finish(root, checkout, tools):
    receipt = ci.read(root/"provenance.json")
    saved = root/"original"
    require(apk_files(saved) == receipt["originalApks"], "original APKs changed")
    rebuilt = receipt["rebuildInstrumentation"]
    if rebuilt:
        require(asset_hashes(checkout/TEST) == asset_hashes(saved/TEST), "instrumentation fixture bytes changed")
        require(stage.digest(checkout/TEST) != receipt["originalApks"][TEST.as_posix()], "changed harness was not rebuilt")
    # Discard any incidental Gradle app outputs. Only original app/benchmark bytes may be staged.
    for path in receipt["originalApks"]:
        rel = Path(path)
        if rebuilt and rel == TEST:
            continue
        target = checkout/rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(saved/rel, target)
    actual = apk_files(checkout)
    require(set(actual) == set(receipt["originalApks"]), "unexpected APK output")
    require(all(actual[p] == sha for p, sha in receipt["originalApks"].items()
                if p != TEST.as_posix() or not rebuilt), "production APK identity changed")
    require(cert(checkout/DEBUG, tools) == cert(saved/DEBUG, tools) ==
            cert(checkout/TEST, tools) == cert(saved/TEST, tools), "signing identity changed")
    # Verify package and instrumentation target in the newly staged pair.
    for path, package in ((DEBUG, "app.grandvisor"), (TEST, "app.grandvisor.test")):
        badging = subprocess.check_output([str(tools/"aapt"), "dump", "badging", str(checkout/path)], text=True)
        require(f"package: name='{package}'" in badging, "wrong APK package")
        if path == DEBUG:
            expected_version = 100_000 + 2*receipt["originalBuild"]
            require(f"versionCode='{expected_version}'" in badging, "original app version mismatch")
    manifest = subprocess.check_output([str(tools/"aapt"), "dump", "xmltree", str(checkout/TEST), "AndroidManifest.xml"], text=True)
    require(re.search(r'android:targetPackage[^\n]*="app\.grandvisor"', manifest), "wrong instrumentation target")
    receipt["stagedApks"] = actual
    receipt["testSource"] = receipt["toolingSource"] if rebuilt else receipt["originalSource"]
    ci.dump(root/"provenance.json", receipt)
    with open(os.environ["GITHUB_ENV"], "a") as f:
        print(f"PITWALL_G0_BASELINE_APK={checkout/stage.BASELINE}", file=f)
    print("Verified immutable production APK bytes and compatible test APK")


def verify_receipt(receipt, head, root):
    require(receipt["schema"] == 1 and receipt["toolingSource"] == head, "reuse receipt source mismatch")
    require(compatible(receipt["originalSource"], head) == receipt["changedPaths"], "reuse source changed")
    actual = apk_files(root)
    require(actual == receipt["stagedApks"], "staged receipt APK mismatch")
    original = receipt["originalApks"]
    rebuilt = receipt["rebuildInstrumentation"]
    require(rebuilt == any(test_source(p) for p in receipt["changedPaths"]), "incorrect test reuse decision")
    require(set(actual) == set(original) and all(actual[p] == original[p] for p in actual
            if p != TEST.as_posix() or not rebuilt), "reused production identity mismatch")
    require(receipt["testSource"] == (head if rebuilt else receipt["originalSource"]), "test source mismatch")
    require(not rebuilt or actual[TEST.as_posix()] != original[TEST.as_posix()], "test APK not rebuilt")
    return receipt


if __name__ == "__main__":
    if sys.argv[1] == "prepare":
        prepare(sys.argv[2], Path(sys.argv[3]).resolve())
    elif sys.argv[1] == "finish":
        finish(Path(sys.argv[2]), Path.cwd(), Path(os.environ["ANDROID_HOME"])/"build-tools/36.0.0")
    else:
        raise ValueError("unknown reuse action")
