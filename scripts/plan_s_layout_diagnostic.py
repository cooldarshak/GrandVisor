from rename_compatibility import require_current_namespace
"""Narrow, explicit UI-only physical diagnostic rebuild.
Never relabel the old APK or substitute a diagnostic artifact for a release.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile
import ci_resume as c
from architecture_g0_stage import digest

PREVIOUS="e36c990a5c98c914bafc255aaf127d0169dde7fc"
SOURCE="4e28ab3ec1e9dc92fd15364a968019f44e824be9"
RUN="47878275418"
ORIGINAL="47870515345"
ARTIFACT="pitwall-build-1126-physical-diagnostic-NOT-RELEASE"
VIEWER="app/src/main/java/app/grandvisor/Viewer.kt"
SAFE={VIEWER,"scripts/plan_s_layout_diagnostic.py","scripts/test_plan_s_automatic_progressive.py",
      "scripts/test_architecture_g0_packaging_contract.py",c.WORKFLOW}
ABIS=("armeabi-v7a","arm64-v8a","x86","x86_64")
APK=Path("app/build/outputs/apk/debug/app-debug.apk")

def require(ok,message):
    if not ok:raise ValueError(message)

def libraries(apk):
    with zipfile.ZipFile(apk) as z:
        names=[p for p in z.namelist() if re.fullmatch(r"lib/[^/]+/libpitwall_g0\.so",p)]
        require(set(names)=={f"lib/{abi}/libpitwall_g0.so" for abi in ABIS} and len(names)==4,"missing/extra native ABI")
        return {p:hashlib.sha256(z.read(p)).hexdigest() for p in names}

def certificates(apk):
    signer=Path(os.environ["ANDROID_HOME"])/"build-tools/36.0.0/apksigner"
    data=subprocess.check_output([str(signer),"verify","--print-certs",str(apk)],text=True)
    certs=re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\S+)$",data,re.M)
    require(bool(certs),"signature missing")
    return certs

def version(apk):
    aapt=Path(os.environ["ANDROID_HOME"])/"build-tools/36.0.0/aapt"
    data=subprocess.check_output([str(aapt),"dump","badging",str(apk)],text=True)
    m=re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'",data,re.M)
    require(m is not None,"APK identity missing")
    return m[1],int(m[2])

def prepare(root):
    repo=os.environ["GITHUB_REPOSITORY"];head=c.git("rev-parse","HEAD")
    require_current_namespace(SOURCE)
    require(os.environ["GITHUB_REF"]=="refs/heads/"+c.BRANCH and head==os.environ["GITHUB_SHA"],"wrong source/branch")
    subprocess.run(["git","merge-base","--is-ancestor",PREVIOUS,head],check=True)
    changed=c.git("diff","--name-only","--no-renames",PREVIOUS,head).splitlines()
    require(VIEWER in changed and all(p in SAFE or p.startswith("docs/") for p in changed),"not a UI-only change")
    # Check all native/dependency files directly against the original APK source.
    diff=c.git("diff","--name-only","--no-renames",SOURCE,head).splitlines()
    require(all(p==VIEWER or p.startswith(("docs/","scripts/","app/src/androidTest/")) or p==c.WORKFLOW for p in diff),"production changes beyond Viewer invalidate native reuse")
    old=c.api(f"repos/{repo}/actions/runs/{RUN}")
    require(old["head_sha"]==PREVIOUS and old["conclusion"]=="success" and old["status"]=="completed","prior repair run not verified")
    root.mkdir(parents=True,exist_ok=False)
    art=c.artifact_catalog(c.list_all(repo,RUN,"artifacts"))[ARTIFACT]
    require(str(art["id"])=="16088235352","unexpected prior APK artifact")
    c.download(repo,art,root/"prior")
    old_apks=list((root/"prior").rglob("app-debug.apk"))
    proofs=list((root/"prior").rglob("provenance.json"))
    require(len(old_apks)==len(proofs)==1,"ambiguous prior APK/provenance")
    prior=old_apks[0]
    p=json.loads(proofs[0].read_text())
    require(p["originalRun"]==ORIGINAL and p["originalSource"]==SOURCE and
        p["qualification"]=="TARGETED_REPAIR_DIAGNOSTIC_ONLY_NOT_RELEASE" and
        p["targetedCriticalWorkers"]=="PASSED" and digest(prior)==p["originalDebugSha256"]==p["appSha256"],"prior APK not verified")
    lib_hashes=libraries(prior)
    with zipfile.ZipFile(prior) as z:
        for name in lib_hashes:
            dest=root/"jni"/Path(name).relative_to("lib")
            dest.parent.mkdir(parents=True,exist_ok=True)
            dest.write_bytes(z.read(name))
    c.dump(root/"provenance.json",dict(qualification="UI_ONLY_PHYSICAL_DIAGNOSTIC_NOT_RELEASE",
        source=head,priorRun=RUN,priorSource=SOURCE,priorArtifact=art["id"],priorApkSha256=digest(prior),
        nativeLibraries=lib_hashes,changedFiles=changed,physical="PENDING",fullReleaseGate="NOT_PASSED"))
    print("Verified prior app and extracted four exact Rust libraries")

def verify(root):
    p=c.read(root/"provenance.json")
    prior=next((root/"prior").rglob("app-debug.apk"))
    require(APK.is_file() and digest(APK)!=p["priorApkSha256"],"new APK missing")
    require(libraries(APK)==p["nativeLibraries"],"native library bytes changed")
    require(certificates(APK)==certificates(prior),"persistent signing mismatch")
    a,old=version(prior);b,new=version(APK)
    require(a==b=="app.grandvisor" and new>old and new==100000+2*int(os.environ["GITHUB_RUN_NUMBER"]),"not an installable upgrade")
    p.update(apkSha256=digest(APK),versionCode=new,nativeBytesIdentical=True,
             focusedKotlinTests="PASSED",fullReleaseGate="NOT_PASSED")
    c.dump(root/"provenance.json",p)
    print("Verified new player diagnostic APK; native libraries unchanged, signing and version correct")

if __name__=="__main__":
    mode=sys.argv[1];root=Path(sys.argv[2])
    if mode=="prepare":prepare(root)
    elif mode=="verify":verify(root)
    else:raise ValueError("unknown mode")
