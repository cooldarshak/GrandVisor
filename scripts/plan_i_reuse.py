"""Fail-closed cross-run evidence reuse for Plan I proof-only campaigns.
Original source SHA, run, attempt, job and archive digest are preserved.
Never relabel historical performance results as fresh measurements.
"""
import collections
import hashlib
import ast
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import ci_resume as c
import ci_workers as w
import emulator_shards as g
import rust_feed_benchmark as rust

require=rust.require
FIRST_BUILD=1015
# Build 1025 used the exact signed Build 1024 APK. Only the test-side
# raw-marker liveness assertion was repaired; production/fixture bytes in
# source are unchanged. A complete prior comparison remains valid on its
# ORIGINAL measured identity, not an exact measurement of the new APK.
PRE_RAW_GATE_RUN=47067716219
PRE_RAW_GATE_TOOLING="27931c84b72d3b8186334a2448971a1850b9fed6"
PRE_RAW_GATE_TEST="app/src/androidTest/java/app/grandvisor/OverlayProductionComparisonAndroidTest.kt"
PRE_RAW_GATE_TEST_SHA="4a27d180328cfb6cdae88bd2ec79f81aac47e59967faa235a85a76cff1f06d82"
POST_RAW_GATE_TEST_SHA="5216557bc101dfef2ce34938661eeffce93757b55a6a208f1871c680345c28a3"
PRE_RAW_GATE_MEASURED=dict(source="11f52a235c5e86eb969739730a3781897b76de0d",
    bundle="4b59f28c0e920b61611db016309dc929643b053db46fdb7eeeb5eba495142691",
    apks={"benchmark":"f7d0d4c1aaf3fe4c67aeaca8b3e289b8faf07652c43f7ab1d2c72991fc882f6a",
          "debug":"bedba92ac6851558f21475383547fbb10de27f8a9b0a6fd134f6f999e6efafb0",
          "tests":"f85f270ccf985cc09d713bed7a9260398a848c011e77a06c7cebd6cf31477a11"})
PRE_RAW_GATE_SELECTION=dict(id=15701300569,name="plan-i-v2-selection",
    digest="sha256:f5c4795c8aba3bbde52e2ad7c5f912255e5a02d1d3e73f6aeb5b0111dfdbd30b",size_in_bytes=182646)
PRE_RAW_GATE_QUALIFICATION="ORIGINAL_COMPLETE_UNIT_BEFORE_RAW_GATE_REPAIR"
CURRENT_TEST_SHA="92e569a7f8b8f4578e36bc3ba50a2f76d73fae7c9f2020ad9ec5a7b60f3354e5"
POST_RAW_GATE_RUN=47076347810
POST_RAW_GATE_TOOLING="caee3f629760c4358e92331a997df0a24faace36"
POST_RAW_GATE_MEASURED={'source': 'caee3f629760c4358e92331a997df0a24faace36', 'bundle': '611329f094b3b31d7699c29aa9b749cd9598447c357a11810ac6d0d45d6ef905', 'apks': {'benchmark': '7dd6d8d4c8b9d78cdfb46a40be917a90a26b463b6ce2326a9e0a1c83b3afe487', 'debug': 'd82ed84aecf3af304e9cd00b20f05259737f518b4f8739d8b48157c6ce137b54', 'tests': 'e3638fe1283f1355cc31841d119137c4714f7cab9ef352fe7365c45737cb3fa9'}}
POST_RAW_GATE_SELECTION={'id': 15705553454, 'name': 'plan-i-v2-selection', 'digest': 'sha256:968e63d9f97c8c84de4f93bd16b34832ee464c613d927bd96e539fc614271a47', 'size_in_bytes': 185580}
POST_RAW_GATE_QUALIFICATION="ORIGINAL_COMPLETE_UNIT_BEFORE_WORKLOAD_LIVENESS_REPAIR"
PRIOR_HARNESS_EPOCHS={
    PRE_RAW_GATE_RUN:dict(tooling=PRE_RAW_GATE_TOOLING,test_sha=PRE_RAW_GATE_TEST_SHA,
        identity=PRE_RAW_GATE_MEASURED,selection=PRE_RAW_GATE_SELECTION,qualification=PRE_RAW_GATE_QUALIFICATION),
    POST_RAW_GATE_RUN:dict(tooling=POST_RAW_GATE_TOOLING,test_sha=POST_RAW_GATE_TEST_SHA,
        identity=POST_RAW_GATE_MEASURED,selection=POST_RAW_GATE_SELECTION,qualification=POST_RAW_GATE_QUALIFICATION),
}


WORKFLOW=c.WORKFLOW
# These exact host-only files cannot affect APK bytes. Unknown changes
# (including any production/test Kotlin, fixture, tool, Gradle or lockfile)
# invalidate full encrypted APK reuse.
RUNNER_ONLY={
    "scripts/ci_resume.py","scripts/ci_adaptive.py","scripts/ci_workers.py",
    "scripts/ci_rust_timing_seed.json","scripts/rust_feed_benchmark.py",
    "scripts/plan_i.py","scripts/plan_i_campaign.py","scripts/plan_i_continuous.py",
    "scripts/plan_i_reuse.py",
    "scripts/plan_i_evidence.py","scripts/test_plan_i_evidence.py",
    "scripts/plan_i_gpu.py","scripts/test_plan_i_gpu.py",
    "scripts/plan_i_requirements.py","scripts/test_plan_i_requirements.py",
    "scripts/plan_i_history.py","scripts/test_plan_i_history.py",
    "scripts/plan_i_physical.py","scripts/test_plan_i_physical.py",
    "scripts/plan_i_functional.py","scripts/test_plan_i_functional.py",
    "scripts/plan_i_tranche.py","scripts/test_plan_i_tranche.py","scripts/test_plan_i_reuse.py",
    "scripts/plan_i_focus.py","scripts/test_plan_i_focus.py",
    "scripts/plan_i_focus_recover.py","scripts/test_plan_i_focus_recover.py","scripts/plan_i_1028_job_log_audit.json",
    "scripts/run_plan_i_worker.sh","scripts/test_plan_i_worker_launch.py",
    "scripts/test_plan_i.py","scripts/test_plan_i_campaign.py",
    "scripts/test_plan_i_continuous.py","scripts/test_ci_resume.py",
    "scripts/test_ci_adaptive.py","scripts/test_ci_workers.py",
    "scripts/test_rust_feed_benchmark.py","scripts/test_architecture_g0_packaging_contract.py",
    "scripts/test_pitwall_production_wiring.py","scripts/test_ci_compile_cache.py","scripts/test_pitwall_change_contract.py",
    "scripts/test_instrumentation_gate_collection.py",
}
HUD_ONLY={
    "app/src/main/java/app/grandvisor/OverlayPerformanceProbe.kt",
    "app/src/main/java/app/grandvisor/OverlaySpriteRenderer.kt",
    "app/src/main/java/app/grandvisor/PlanIHudResearch.kt",
    "app/src/main/java/app/grandvisor/TrackMap.kt",
    "app/src/main/java/app/grandvisor/CircuitLabels.kt",
    "app/src/main/java/app/grandvisor/MapDotMotion.kt",
    "app/src/main/java/app/grandvisor/Laptop.kt",
    "app/src/main/java/app/grandvisor/TvTowerRow.kt",
    "app/src/androidTest/assets/plan_i_variants.json",
    "app/src/androidTest/java/app/grandvisor/OverlayProductionComparisonAndroidTest.kt",
}
HOST_ONLY=RUNNER_ONLY|HUD_ONLY|{
    "scripts/run_rendernode_instrumentation.sh",
    "app/src/test/java/app/grandvisor/OriginRecoveryDataSourceTest.kt",
    "app/src/androidTest/java/app/grandvisor/HudPanelParityAndroidTest.kt",
    "app/src/androidTest/java/app/grandvisor/RustFeedBenchmarkFixture.kt",
    "tools/generate_rust_feed_benchmark.py",
    "scripts/test_rust_camera_fixture_cache.py",
    "scripts/ci_ffmpeg.sh","scripts/emulator_shards.py","scripts/hud_deep_proof.py",
    "scripts/run_hud_deep_proof.sh","scripts/test_emulator_shards.py",
    "scripts/test_hud_deep_proof.py",
}
JOB_NAMES={"apk":"Test and build debug APK",
           "native":"Native kernel, host regression and browser validation",
           "browser":"Native kernel, host regression and browser validation",
           "host":"Native kernel, host regression and browser validation",
           "m66":"M66 exact Media3 allocator proof (no APK)",
           "m75":"M75 isolated native stitching proof (no APK)"}
ARTIFACTS={"native":"pitwall-native-kernel-checks","browser":"pitwall-native-kernel-checks",
           "host":"pitwall-native-kernel-checks","m66":"m66-media3-host-proof","m75":"m75-native-host-proof"}
STEP_NAMES={"native":"Fresh native kernel tests and sanitizers",
            "browser":"Verify offline receiver pixels in Chromium","host":"Fresh full host regression suite"}
JOBS={"apk":"build","native":"native_kernel_checks","browser":"native_kernel_checks",
      "host":"native_kernel_checks","m66":"m66_allocator_proof","m75":"m75_host_proof"}

# Exact Plan J app/UI and host-harness files are outside isolated native,
# receiver-browser, M66 and M75 fixture probes. Never permit APK or full host
# suite reuse on that basis. Unknown files still fail closed.
PLAN_J_ISOLATED_ONLY={
    # Audited files outside these isolated probes; never allow APK/full host reuse.
    "app/build.gradle.kts",
    "app/src/main/java/app/grandvisor/AppState.kt",
    "app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt",
    "app/src/main/java/app/grandvisor/scene/ProtectedDecoderSceneView.kt",
    "app/src/androidTest/java/app/grandvisor/PlanJPlaybackMatrixAndroidTest.kt",
    "app/src/androidTest/java/app/grandvisor/A1ComposedRelayoutAndroidTest.kt",
    # Device-only surface frame accounting, not any isolated host fixture input.
    "app/src/androidTest/java/app/grandvisor/tiled/HevcComposedPlaybackInstrumentationTest.kt",
    "scripts/plan_j_apk_reuse.py",
    "scripts/test_plan_j_apk_reuse.py",
    "scripts/test_ci_compile_cache.py",
    "app/src/androidTest/java/app/grandvisor/R4RouteOwnershipSoakAndroidTest.kt",
    "scripts/test_emulator_shards.py",
    "scripts/test_build1001_runtime_contract.py",
    "scripts/emulator_shards.py",
    "scripts/run_rendernode_instrumentation.sh",
    "scripts/plan_j_inherited_audit.py",
    "scripts/plan_j_lifecycle.py",
    "scripts/plan_j_playback_coverage.py",
    "scripts/plan_j_seal.py",
    "scripts/run_plan_j_playback_matrix.sh",
    "scripts/test_plan_j_export_e2e.py",
    "scripts/test_plan_j_inherited_audit.py",
    "scripts/test_plan_j_playback_coverage.py",
    "scripts/plan_j_release_gate.py",
    "scripts/test_plan_j_release_gate.py",
    "app/src/main/java/app/grandvisor/DiagnosticLogs.kt",
    "app/src/main/java/app/grandvisor/FeedPlayer.kt",
    "app/src/main/java/app/grandvisor/HudMediaClock.kt",
    "app/src/main/java/app/grandvisor/HudPanelSurface.kt",
    "app/src/main/java/app/grandvisor/HudCombinedRawSurface.kt",
    "app/src/main/java/app/grandvisor/OverlayGlSprites.kt",
    "app/src/main/java/app/grandvisor/OverlayRawMarkerView.kt",
    "app/src/main/java/app/grandvisor/OverlayWorkHint.kt",
    "app/src/main/java/app/grandvisor/PitCircle.kt",
    "app/src/main/java/app/grandvisor/PlanJBatteryCapture.kt",
    "app/src/main/java/app/grandvisor/PlanJBatteryEvidence.kt",
    "app/src/main/java/app/grandvisor/PlanJMapHost.kt",
    "app/src/main/java/app/grandvisor/PlanJPlaybackEvidence.kt",
    "app/src/main/java/app/grandvisor/PlanJProfileRegistry.kt",
    "app/src/main/java/app/grandvisor/PlanJRenderScope.kt",
    "app/src/main/java/app/grandvisor/PlanJSelection.kt",
    "app/src/main/java/app/grandvisor/PlanJSettingsUi.kt",
    "app/src/main/java/app/grandvisor/PlanJSwitch.kt",
    "app/src/main/java/app/grandvisor/PlanJCombinedGeometry.kt",
    "app/src/main/java/app/grandvisor/PlanJCombinedHud.kt",
    "app/src/main/java/app/grandvisor/PlanJCaptureScope.kt",
    "app/src/main/java/app/grandvisor/PlanJHostedDrawProof.kt",
    "app/src/main/java/app/grandvisor/ProcessMemoryDiagnostic.kt",
    "app/src/main/java/app/grandvisor/Radio.kt",
    "app/src/main/java/app/grandvisor/Settings.kt",
    "app/src/main/java/app/grandvisor/Sheets.kt",
    "app/src/main/java/app/grandvisor/Viewer.kt",
    "app/src/main/java/app/grandvisor/WindowFrameDiagnostics.kt",
    "scripts/plan_j_physical.py",
    "scripts/test_plan_j_physical.py",
    "scripts/plan_j_compare.py",
    "scripts/test_plan_j_compare.py",
    "scripts/android12_audit.py",
    "scripts/test_android12_audit.py",
    "scripts/test_instrumentation_gate_collection.py",
    "scripts/test_pitwall_production_wiring.py",
    "app/src/test/java/app/grandvisor/PlanJBatteryEvidenceTest.kt",
    "app/src/test/java/app/grandvisor/PlanJProfileRegistryTest.kt",
    "app/src/test/java/app/grandvisor/PlanJCombinedGeometryTest.kt",
    "app/src/androidTest/java/app/grandvisor/PlanJProductionAndroidTest.kt",
}
def changed_ok(kind,paths):
    allow=RUNNER_ONLY if kind=="apk" else HOST_ONLY
    if kind in ("native","browser","m66","m75"):allow=allow|PLAN_J_ISOLATED_ONLY
    # The M75 probe executes this script, so do not treat its changes as
    # irrelevant even when the Rust source itself is byte-identical.
    if kind=="m75":allow=allow-{"scripts/ci_ffmpeg.sh"}
    return all(p==WORKFLOW or p.startswith("docs/") or p in allow for p in paths)

def job_text(text,name):
    m=re.search(r"^  "+re.escape(name)+r":\n.*?(?=^  [a-z0-9_]+:\n|\Z)",text,re.M|re.S)
    require(m is not None,"workflow job missing "+name)
    return m.group(0)

def step_contract(text,kind):
    block=job_text(text,JOBS[kind])
    # Job needs/dispatch gating may change; keep exact build environment,
    # runner and every actual command/action input for APK and host probes.
    if kind in STEP_NAMES:
        parts=re.split(r"(?=^      - )",block,flags=re.M)
        part=next(p for p in parts if p.startswith("      - name: "+STEP_NAMES[kind]+"\n"))
        # Only the precisely known reuse predicate is ignored.
        part=re.sub(r"^        if: \$\{\{ !cancelled\(\) && needs\.campaign_validate\.outputs\."+kind+r"_reused != 'true' \}\}\n",
                    "        if: ${{ !cancelled() }}\n" if kind in ("browser","host") else "",part,flags=re.M)
        return (re.search(r"^    runs-on: .+$",block,re.M).group(),part.strip())
    prefix=block.split("    steps:\n",1)[0]
    env=re.search(r"^    env:\n(?:^      .*\n)+",prefix,re.M)
    return (re.search(r"^    runs-on: .+$",block,re.M).group(),env.group() if env else "",block.split("    steps:\n",1)[1].strip())

def compatible(kind,old,head):
    if kind=="host" and old!=head:return False # full suite also tests workflow/docs
    if subprocess.run(["git","merge-base","--is-ancestor",old,head],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode:
        return False
    paths=c.git("diff","--name-only","--no-renames",old,head).splitlines()
    if not changed_ok(kind,paths):return False
    if "app/build.gradle.kts" in paths:
        if (c.git("rev-parse",old+":app/build.gradle.kts"),c.git("rev-parse",head+":app/build.gradle.kts"))!=("62385aee3d3ed8d493adbd823f47f01193f3fa2c","6088d9d95d8714d1259371f8279bc49eba0e4551"):return False
    try:
        return step_contract(c.git("show",old+":"+WORKFLOW),kind)==step_contract(c.git("show",head+":"+WORKFLOW),kind)
    except (ValueError,StopIteration,AttributeError,subprocess.SubprocessError):
        return False

# Exact parser blob transition, audited to preserve pre-V2 raw records.
# Compare Git blob IDs rather than permit arbitrary measurement parser edits.
LIVENESS_PARSER_BLOBS={'rust_feed_benchmark.py': ('268167be24e1353898c7d95dbd7ffe8b3488eb56', 'ae355cfab5ec80492841a1db0af9aa21586709a4'), 'plan_i_gpu.py': ('5a1488cf27c2526e1feed5e78b9469fa9d8c7fe8', '309be4f13bfdb4b890eb9a7f5b69b749194721c9')}

def prior_raw_gate_compatible(head,epoch=None):
    epoch=epoch or PRIOR_HARNESS_EPOCHS[PRE_RAW_GATE_RUN]
    old=epoch["tooling"]
    if subprocess.run(["git","merge-base","--is-ancestor",old,head],
                      stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode:
        return False
    paths=c.git("diff","--name-only","--no-renames",old,head).splitlines()
    if PRE_RAW_GATE_TEST not in paths or not changed_ok("apk",[p for p in paths if p!=PRE_RAW_GATE_TEST]):
        return False
    try:
        if step_contract(c.git("show",old+":"+WORKFLOW),"apk")!=step_contract(c.git("show",head+":"+WORKFLOW),"apk"):
            return False
        # Only the precise tested liveness-only changes are admitted. The
        # old 1025 GPU comparison helper differed from 1026, so validate
        # that old revision through the already-reviewed 1026 contract.
        if old!=POST_RAW_GATE_TOOLING and not campaign_contract(old,POST_RAW_GATE_TOOLING):return False
        if c.git("diff","--name-only",POST_RAW_GATE_TOOLING,head,"--","scripts/plan_i_campaign.py","scripts/plan_i_continuous.py").strip():return False
        for filename,(before,after) in LIVENESS_PARSER_BLOBS.items():
            path="scripts/"+filename
            if c.git("rev-parse",POST_RAW_GATE_TOOLING+":"+path)!=before or c.git("rev-parse",head+":"+path)!=after:return False
        return (hashlib.sha256(c.git("show",old+":"+PRE_RAW_GATE_TEST).encode()).hexdigest()==epoch["test_sha"] and
            hashlib.sha256(c.git("show",head+":"+PRE_RAW_GATE_TEST).encode()).hexdigest()==CURRENT_TEST_SHA)
    except (ValueError,StopIteration,AttributeError,subprocess.SubprocessError):return False

def completed_benchmark_job(jobs,name):
    # A failed worker may still have a fully sealed, unrelated atomic session.
    # A cancelled job, missing step or incomplete raw unit cannot pass reuse.
    matches=[j for j in jobs if j["name"]==name and j["status"]=="completed"
        and j["conclusion"] in ("success","failure")]
    if len(matches)!=1:return None
    j=matches[0]
    if not any(s["name"]=="Run fresh matched cases without adaptive candidate elimination"
        and s["status"]=="completed" and s["conclusion"] in ("success","failure") for s in j["steps"]):return None
    return j

def run_inventory(repo,head):
    # Paginate until the original baseline; do not assume the last run
    # has all the green results. Ignore current, running or untrusted refs.
    endpoint=f"repos/{repo}/actions/workflows/android-debug-apk.yml/runs?branch={c.BRANCH}&per_page=100"
    pages=c.api(endpoint,True)
    result=[]
    for page in pages:
        for r in page["workflow_runs"]:
            if r["run_number"]<FIRST_BUILD:continue
            if r["id"]==int(os.environ["GITHUB_RUN_ID"]) or r["status"]!="completed" or r["head_branch"]!=c.BRANCH:continue
            if not re.fullmatch("[0-9a-f]{40}",r["head_sha"]):continue
            if (r.get("head_repository") or {}).get("full_name")!=repo:continue
            result.append(r)
    require(len({r["id"] for r in result})==len(result),"duplicate runs")
    return sorted(result,key=lambda r:r["run_number"],reverse=True)

def good_job(jobs,name,step=None):
    matches=[j for j in jobs if j["name"]==name and j["status"]=="completed" and j["conclusion"]=="success"]
    if len(matches)!=1:return None
    j=matches[0]
    if step and not any(s["name"]==step and s["conclusion"]=="success" for s in j["steps"]):return None
    return j

def artifact_for(r,kind):
    return f'g0-encrypted-stage-{r["id"]}-{r["run_attempt"]}' if kind=="apk" else ARTIFACTS[kind]

def proof(r,j,a):
    return dict(build=r["run_number"],run=r["id"],attempt=r["run_attempt"],
                source=r["head_sha"],job=j["id"],job_name=j["name"],
                artifact={k:a[k] for k in ("id","name","digest","size_in_bytes")})

def prepare(repo,head,out,mode):
    require(mode in ("campaign","campaign-pilot","campaign-tranche","campaign-regression","plan-j-mobile","plan-j-release") and c.git("rev-parse","HEAD")==head and os.environ["GITHUB_REF"]=="refs/heads/"+c.BRANCH,"proof-only reuse scope")
    out=Path(out);out.mkdir(parents=True,exist_ok=False)
    evidence=out/"evidence";evidence.mkdir()
    result={"schema":1,"tooling":head,"selected":{},"considered":[]}
    want=set(JOBS if mode in ("campaign","campaign-tranche","campaign-regression","plan-j-mobile") else ("apk","native","browser","host"))
    if mode=="plan-j-release":want={"native","browser","m66","m75"}
    runs=run_inventory(repo,head)
    for r in runs:
        if not want:break
        eligible=[k for k in sorted(want) if compatible(k,r["head_sha"],head)]
        result["considered"].append(dict(build=r["run_number"],run=r["id"],source=r["head_sha"],compatible=eligible))
        if not eligible:continue
        try:
            jobs=c.list_all(repo,r["id"],"jobs")
            artifacts=c.artifact_catalog(c.list_all(repo,r["id"],"artifacts"))
        except (ValueError,OSError,KeyError,subprocess.SubprocessError) as ex:
            print("Unavailable prior run",r["run_number"],str(ex)[:250],flush=True);continue
        for k in eligible:
            j=good_job(jobs,JOB_NAMES[k],STEP_NAMES.get(k))
            a=artifacts.get(artifact_for(r,k))
            if j is None or a is None or a["expired"]:continue
            # Source compatibility alone is insufficient: verify the actual
            # immutable archive before skipping the old computation.
            try:
                if k=="apk":
                    dest=out/"apk";c.download(repo,a,dest)
                    require(set(x.name for x in dest.iterdir())=={"g0-stage.gpg"} and (dest/"g0-stage.gpg").stat().st_size>0,"invalid staged bundle")
                    # Check encrypted integrity and the internal APK manifest
                    # before allowing the compile job to be skipped.
                    with tempfile.TemporaryDirectory(prefix="reuse-apk-proof-") as tmp:
                        subprocess.run([sys.executable,str(Path(__file__).with_name("architecture_g0_stage.py").resolve()),
                            "unpack",a["name"],str((dest/"g0-stage.gpg").resolve())],cwd=tmp,check=True,timeout=180)
                    value=proof(r,j,a);value["bundle_sha256"]=rust.digest(dest/"g0-stage.gpg")
                else:
                    dest=evidence/k;c.download(repo,a,dest)
                    required={"native":("ga-asan-lsan.txt",),"browser":("cast-browser-proof.txt",),"host":("host-regression.txt",),
                              "m66":("allocator.txt","in-flight-guard.txt","uniform-planner.txt","rectangle-bound.txt","tower-owner.txt"),
                              "m75":("proof.log","representative.log","jvm-scaled.log","jvm-representative.log")}[k]
                    require(all((dest/f).is_file() and (dest/f).stat().st_size>0 for f in required),"incomplete host proof")
                    value=proof(r,j,a)
            except (ValueError,OSError,KeyError,subprocess.SubprocessError) as ex:
                print("Reuse rejected",k,r["run_number"],str(ex)[:400],flush=True)
                shutil.rmtree(dest,ignore_errors=True)
                continue
            result["selected"][k]=value;want.remove(k)
            print("REUSED",k,r["run_number"],j["id"],flush=True)
    # Enumerate same-APK green worker candidates only after selecting a
    # reusable original bundle. Later workers verify every raw record.
    result["workers"]={}
    if "apk" in result["selected"]:
        for r in runs:
            if not compatible("apk",r["head_sha"],head):continue
            jobs=c.list_all(repo,r["id"],"jobs")
            artifacts=c.artifact_catalog(c.list_all(repo,r["id"],"artifacts"))
            for name,a in artifacts.items():
                if a["expired"]:continue
                if name.startswith("g0-worker-"):
                    worker=name.removeprefix("g0-worker-")
                    candidates=[prefix+worker for prefix in ("Critical correctness ","G.0 worker ","Route ownership soak ")]
                    if c.git("diff","--name-only",r["head_sha"],head,"--","scripts/run_rendernode_instrumentation.sh","scripts/emulator_shards.py").strip():continue
                elif name.startswith("plan-i-v2-worker-"):
                    if mode=="campaign-tranche":continue # four-feed uses the pinned consolidated report
                    worker=name.removeprefix("plan-i-v2-worker-")
                    candidates=["Plan I "+worker.replace("-"," ",1)]
                    if not campaign_contract(r["head_sha"],head):continue
                else:continue
                benchmark=name.startswith("plan-i-v2-worker-")
                # Only tranche recovery supports partial workers; old campaign
                # restore still requires a green full worker.
                selector=completed_benchmark_job if benchmark and mode=="campaign-tranche" else good_job
                j=next((x for n in candidates if (x:=selector(jobs,n)) is not None),None)
                if j and (not benchmark or any(s["name"]=="Run fresh matched cases without adaptive candidate elimination" and
                        s["conclusion"] in (("success","failure") if mode=="campaign-tranche" else ("success",)) for s in j["steps"])):
                    value=proof(r,j,a);value["conclusion"]=j["conclusion"]
                    result["workers"].setdefault(name,[]).append(value)
    c.dump(evidence/"reuse.json",result)
    c.dump(out/"reuse.json",result)
    outputs={k+"_reused":str(k in result["selected"]).lower() for k in JOBS}
    apk=result["selected"].get("apk")
    outputs["stage_name"]=apk["artifact"]["name"] if apk else ""
    outputs["measured_source"]=apk["source"] if apk else head
    # Carry original artifact identity, not the new upload's digest.
    outputs["bundle_sha256"]=apk["bundle_sha256"] if apk else ""
    with open(os.environ["GITHUB_OUTPUT"],"a") as f:
        for k,v in outputs.items():f.write(f"{k}={v}\n")
    print(json.dumps(result,sort_keys=True))

def campaign_contract(old,head):
    # Exact measurement implementation, not merely equal APK hashes.
    paths=("scripts/rust_feed_benchmark.py","scripts/plan_i_continuous.py")
    if c.git("diff","--name-only",old,head,"--",*paths).strip():return False
    path="scripts/plan_i_campaign.py"
    try:
        gpu="scripts/plan_i_gpu.py"
        def gpu_measurement(sha):
            tree=ast.parse(c.git("show",sha+":"+gpu))
            return [ast.dump(n) for n in tree.body if not (isinstance(n,ast.FunctionDef) and n.name=="comparison_ledger")]
        if gpu_measurement(old)!=gpu_measurement(head):return False
        def funcs(sha):
            tree=ast.parse(c.git("show",sha+":"+path))
            names={"inventory","extended_inventory","pilot_inventory","stage","chunks","run","trace_metrics","parse_hud_only","additional_hud_evidence"}
            return {n.name:ast.dump(n) for n in tree.body if isinstance(n,ast.FunctionDef) and n.name in names}
        return funcs(old)==funcs(head)
    except (subprocess.SubprocessError,SyntaxError):return False

def g0_worker_ok(folder,kind,worker,source,bundle,apks):
    plan=next(x for x in w.plan(kind,"parallel",True)["include"] if x["id"]==worker)
    logical={w.row_id(kind,r):r for r in w.logical(kind,"parallel",True)}
    expected={f'g0-instrumentation-api-{logical[k]["api"]}-{k}':logical[k] for k in plan["logical_ids"]}
    manifests={p.parent.name:p for p in folder.glob("*/pitwall-shard-manifest.json")}
    require(set(manifests)==set(expected),"worker logical inventory mismatch")
    for name,p in manifests.items():
        d=c.read(p);r=expected[name];path=p.parent
        require(d["source"]==source and d["bundle"]==bundle and d["apks"]==apks and
                d["profile"]==r["profile_id"] and d["mode"]==r["mode"],"wrong original measured identity")
        require(d["guest"]==g.validate_guest(path,d["profile"]),"wrong guest")
        require(d["ledger"]==g.digest(path/"pitwall-gate-ledger.txt") and
                d["timing_digest"]==g.digest(path/"pitwall-gate-timings.tsv"),"ledger/timing hash mismatch")
        require(d["reports"]=={f.name:g.digest(f) for f in sorted(path.glob("pitwall-overlay-production-*.txt"))},"raw trial hash mismatch")
        gates,trials=g.validate(path,d["mode"],True)
        require(gates==d["gates"] and trials==d["trials"] and d["gate_reports"]==g.gate_reports(path,gates) and
                d["route_soak"]==g.route_soak_evidence(path,gates,d["mode"]) and d["apks"]==g.apk_identities(path,True),"raw gate evidence mismatch")
        timing=(path/"pitwall-gate-timings.tsv").read_text().splitlines()
        require(timing[0]=="class\tscope\tproof\tseconds\tstatus","wrong timing header")
        records=[line.split("\t") for line in timing[1:]]
        require(all(len(x)==5 and x[3].isdigit() and x[4]=="PASS" for x in records),"bad timing outcome")
        require(collections.Counter((x[0].split(".")[-1],x[1],x[2]) for x in records)==collections.Counter(tuple(x.split("|")[:3]) for x in gates),"timing gate inventory mismatch")
    return True

def restore(repo,manifest,artifact_name,kind,worker,source,bundle,out,selection=None):
    manifest=c.read(manifest)
    require(manifest["tooling"]==os.environ["GITHUB_SHA"],"wrong reuse plan")
    bundle=rust.digest(bundle);apks=c.actual_apks()
    apk=manifest["selected"].get("apk")
    if apk is None or apk["source"]!=source or apk["bundle_sha256"]!=bundle:
        print("No compatible prior staged APK",flush=True);return False
    for record in manifest["workers"].get(artifact_name,[]):
        with tempfile.TemporaryDirectory(prefix="plan-i-worker-") as tmp:
            base=Path(tmp);folder=base/"worker"
            try:
                a=c.api(f"repos/{repo}/actions/artifacts/{record['artifact']['id']}")
                require(all(a[k]==v for k,v in record["artifact"].items()),"artifact identity changed")
                c.download(repo,a,folder)
                if kind.startswith("g0"):
                    require(g0_worker_ok(folder,kind,worker,source,bundle,apks),"G0 proof invalid")
                else:
                    import plan_i_campaign as campaign
                    require(selection is not None,"missing campaign selection")
                    plan=c.read(selection)
                    require(plan["source"]==source and plan["bundle"]==bundle and plan["apks"]==apks,"campaign selection/APK mismatch")
                    require(campaign.report(base,selection,source,base/"report",kind,worker),"campaign proof invalid")
                dest=Path(out)
                require(not dest.exists(),"refuse overwrite current retry evidence")
                original=folder/"reuse-origin.json"
                chain=c.read(original) if original.exists() else []
                require(isinstance(chain,list),"invalid prior provenance")
                shutil.copytree(folder,dest)
                original=dest/"reuse-origin.json"
                c.dump(original,chain+[record])
                print("REUSED COMPLETE WORKER",artifact_name,record["build"],flush=True)
                return True
            except (ValueError,OSError,KeyError,StopIteration,subprocess.SubprocessError) as ex:
                print("Worker reuse rejected",record["build"],str(ex)[:350],flush=True)
    return False

if __name__=="__main__":
    command,*args=sys.argv[1:]
    if command=="prepare":prepare(*args)
    elif command=="restore":
        reused=restore(*args)
        with open(os.environ["GITHUB_OUTPUT"],"a") as f:f.write("reused="+str(reused).lower()+"\n")
    else:raise ValueError(command)
