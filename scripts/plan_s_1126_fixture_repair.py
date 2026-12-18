from rename_compatibility import require_current_namespace
"""Single, fail-closed repair of the Build 1126 test harness, not its app.
The original app is never re-signed, reassembled for distribution or relabelled.
This is a narrowly scoped diagnostic path, not the existing release gate.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile
import ci_resume as c
import architecture_g0_stage as stage
import emulator_shards as g0
import ci_workers as workers

RUN="47870515345"
SOURCE="4e28ab3ec1e9dc92fd15364a968019f44e824be9"
STAGE="g0-encrypted-stage-"+RUN+"-1"
DEBUG=Path("app/build/outputs/apk/debug/app-debug.apk")
TEST=Path("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
FIXTURE="app/src/androidTest/java/app/grandvisor/tiled/ArchitectureGBAndroidTest.kt"
SAFE={FIXTURE,"scripts/run_g0_emulator_worker.py","scripts/test_g0_sdk_retry.py",
      "scripts/plan_s_1126_fixture_repair.py","scripts/test_architecture_g0_packaging_contract.py",
      ".github/workflows/android-debug-apk.yml"}
HOST=("Test and build debug APK","Native kernel, host regression and browser validation",
      "M75 isolated native stitching proof (no APK)","M66 exact Media3 allocator proof (no APK)")

def require(ok,message):
    if not ok:raise ValueError(message)

def assets(apk):
    with zipfile.ZipFile(apk) as z:
        return {i.filename:__import__("hashlib").sha256(z.read(i)).hexdigest()
                for i in z.infolist() if not i.is_dir() and i.filename.startswith("assets/")}

def prepare(root):
    repo=os.environ["GITHUB_REPOSITORY"];head=c.git("rev-parse","HEAD")
    require_current_namespace(SOURCE)
    require(os.environ["GITHUB_REF"]=="refs/heads/feature/architecture-g-rust-stitching","wrong branch")
    subprocess.run(["git","merge-base","--is-ancestor",SOURCE,head],check=True)
    changed=c.git("diff","--name-only","--no-renames",SOURCE,head).splitlines()
    require(FIXTURE in changed and all(p in SAFE or p.startswith("docs/") for p in changed),"non-test changes invalidate original APK")
    original=c.api(f"repos/{repo}/actions/runs/{RUN}")
    require(original["head_sha"]==SOURCE and original["run_number"]==1126 and original["head_branch"]=="feature/architecture-g-rust-stitching" and original["path"].split("@")[0]==c.WORKFLOW,"original identity mismatch")
    jobs=c.list_all(repo,RUN,"jobs")
    proof={}
    for name in HOST:
        match=[j for j in jobs if j["name"]==name and j["head_sha"]==SOURCE and j["conclusion"]=="success"]
        require(len(match)==1,"missing original green job "+name)
        proof[name]=match[0]["id"]
    catalog=c.artifact_catalog(c.list_all(repo,RUN,"artifacts"))
    artifact=catalog[STAGE]
    root.mkdir(parents=True,exist_ok=False)
    c.download(repo,artifact,root/"encrypted")
    original_bundle=root/"encrypted/g0-stage.gpg"
    subprocess.run([sys.executable,"scripts/architecture_g0_stage.py","unpack",STAGE,str(original_bundle)],check=True)
    saved=root/"original-apks"
    files=sorted({p for pat in stage.PATTERNS for p in Path.cwd().glob(pat)}|{Path.cwd()/stage.BASELINE})
    require(DEBUG.is_file() and TEST.is_file(),"missing original APK")
    for p in files:
        rel=p.relative_to(Path.cwd())
        dest=saved/rel;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(p,dest)
    old_assets=assets(TEST)
    generated=root/"assets";generated.mkdir()
    with zipfile.ZipFile(TEST) as z:
        for name in old_assets:
            rel=Path(name).relative_to("assets")
            require(not rel.is_absolute() and ".." not in rel.parts,"invalid asset path")
            checked=Path("app/src/androidTest/assets")/rel
            if checked.is_file():
                require(stage.digest(checked)==old_assets[name],"checked-in test asset changed")
                continue
            dest=generated/rel;dest.parent.mkdir(parents=True,exist_ok=True);dest.write_bytes(z.read(name))
    jni=root/"jni";jni.mkdir()
    with zipfile.ZipFile(DEBUG) as z:
        for abi in ("armeabi-v7a","arm64-v8a","x86","x86_64"):
            dest=jni/abi/"libpitwall_g0.so";dest.parent.mkdir()
            dest.write_bytes(z.read("lib/"+abi+"/libpitwall_g0.so"))
    provenance=dict(qualification="EXACT_ORIGINAL_APP_WITH_REBUILT_INSTRUMENTATION_NOT_RELEASE",
        originalRun=RUN,originalSource=SOURCE,toolingSource=head,originalArtifact=artifact["id"],
        originalBundleSha256=stage.digest(original_bundle),originalDebugSha256=stage.digest(DEBUG),
        originalTestSha256=stage.digest(TEST),originalGreenJobs=proof,
        originalAppSourceUnchanged=True,fullReleaseGate="NOT_PASSED",physical="PENDING")
    (root/"provenance.json").write_text(json.dumps(provenance,indent=2)+"\n")

def restore(root):
    saved=root/"original-apks"
    original=json.loads((root/"provenance.json").read_text())
    require(assets(TEST)==assets(saved/TEST),"repaired test APK fixture assets changed")
    # Only the instrumentation APK may change. Restore every other staged
    # output from the verified original, even if AGP invoked packageDebug.
    for file in saved.rglob("*.apk"):
        rel=file.relative_to(saved)
        if rel!=TEST:
            rel.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(file,rel)
    require(stage.digest(DEBUG)==original["originalDebugSha256"],"original app bytes changed")
    require(stage.digest(TEST)!=original["originalTestSha256"],"test harness not rebuilt")
    original["repairedTestSha256"]=stage.digest(TEST)
    original["appSha256"]=stage.digest(DEBUG)
    (root/"provenance.json").write_text(json.dumps(original,indent=2)+"\n")
    print("Exact Build 1126 app retained; corrected instrumentation APK differs",flush=True)

if __name__=="__main__":
    mode=sys.argv[1];root=Path(sys.argv[2])
    if mode=="prepare":prepare(root)
    elif mode=="restore":restore(root)
    else:raise ValueError("unknown repair command")
