from rename_compatibility import require_current_namespace
"""Recover an immutable, signed diagnostic APK; never mark a failed release green."""
import concurrent.futures
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import ci_resume as c
import ci_workers as workers
import plan_i_functional as functional
import plan_j_release_gate as playback
import architecture_g0_stage as stage

BRANCH = "feature/architecture-g-rust-stitching"
SAFE = {".github/workflows/android-debug-apk.yml", "scripts/plan_s_diagnostic_publish.py"}

def require(ok, why):
    if not ok:
        raise ValueError(why)

def main(run, output):
    require(re.fullmatch(r"[0-9]+", run), "numeric original run ID required")
    repo = os.environ["GITHUB_REPOSITORY"]
    head = os.environ["GITHUB_SHA"]
    require(os.environ["GITHUB_REF"] == "refs/heads/" + BRANCH and c.git("rev-parse","HEAD") == head, "wrong diagnostic branch")
    original = c.api(f"repos/{repo}/actions/runs/{run}")
    source = original["head_sha"]
    require_current_namespace(source)
    require(original["head_branch"] == BRANCH and original["path"].split("@")[0] == ".github/workflows/android-debug-apk.yml"
            and original["event"] == "workflow_dispatch" and original["status"] == "completed", "wrong or incomplete original build")
    require(re.fullmatch(r"[0-9a-f]{40}",source), "invalid source")
    subprocess.run(["git","merge-base","--is-ancestor",source,head],check=True)
    changed=c.git("diff","--name-only","--no-renames",source,head).splitlines()
    require(all(p in SAFE or p.startswith("docs/") for p in changed),"production changes invalidate diagnostic APK reuse")
    pages=c.api(f"repos/{repo}/actions/runs/{run}/jobs?filter=all&per_page=100",True)
    all_jobs=[j for page in pages for j in page["jobs"]]
    require(len(all_jobs)==pages[0]["total_count"] and len({j["id"] for j in all_jobs})==len(all_jobs),"incomplete job history")
    latest={}
    for j in sorted(all_jobs,key=lambda j:j["id"]):
        if j["conclusion"]!="skipped":
            latest[j["name"]]=j
    def green(name):
        j=latest.get(name,{})
        require(j.get("conclusion")=="success" and j.get("head_sha")==source,"required original job not green: "+name)
        return {"id":j["id"],"name":name,"source":source}
    build=green("Test and build debug APK")
    host=green("Native kernel, host regression and browser validation")
    admission=green("Plan I campaign admission (no release)")
    # The original admission verified compatible host M75/M66 proof; require
    # original successful proof jobs or explicit verified reuse provenance.
    output=Path(output);output.mkdir(parents=True,exist_ok=False)
    catalog=c.artifact_catalog(c.list_all(repo,run,"artifacts"))
    staged=[a for n,a in catalog.items() if re.fullmatch(r"g0-encrypted-stage-"+run+r"-[0-9]+",n)]
    require(len(staged)==1,"missing or ambiguous exact staged APK")
    stage_art=staged[0]
    critical={}
    for kind in ("g0critical","g0releasesoak"):
        for worker in workers.plan(kind,"parallel",True)["include"]:
            ident=worker["id"]
            name=("Critical correctness " if kind=="g0critical" else "Route ownership soak ")+ident
            critical["g0-worker-"+ident]=green(name)
    matrix={}
    for device,counts in (("phone",range(1,9)),("tv",(1,4,8))):
        for n in counts:
            name=f"plan-j-playback-{n}" if device=="phone" else f"plan-j-playback-tv-{n}"
            matrix[name]=green(f"Plan J actual playback / {device} / {n} feeds")
    # No arbitrary artifact selection: original run only, verified ZIP digests.
    downloads=[(stage_art,output/"stage")]
    downloads += [(catalog[n],output/"functional"/n) for n in critical]
    downloads += [(catalog[n],output/"playback"/n) for n in matrix]
    downloads += [(catalog["plan-i-reuse-manifest"],output/"reuse")]
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        list(pool.map(lambda x:c.download(repo,x[0],x[1]),downloads))
    manifest=json.loads((output/"reuse"/"reuse.json").read_text())
    require(manifest.get("tooling")==source,"original admission identity mismatch")
    for key,name in (("m75","M75 isolated native stitching proof (no APK)"),("m66","M66 exact Media3 allocator proof (no APK)")):
        if latest.get(name,{}).get("conclusion")=="success":
            green(name)
        else:
            require(bool(manifest.get("selected",{}).get(key)),"missing compatible host proof "+key)
    bundle_file=output/"stage"/"g0-stage.gpg"
    bundle=stage.digest(bundle_file)
    # Decrypt only within trusted CI; the existing helper verifies every APK hash.
    subprocess.run([sys.executable,"scripts/architecture_g0_stage.py","unpack",stage_art["name"],str(bundle_file)],check=True)
    os.environ.pop("STAGING_KEY_MATERIAL",None)
    verified=functional.verify(output/"functional",source,bundle,c.actual_apks(),("g0critical","g0releasesoak"))
    require(verified["complete"],"critical/soak raw evidence failed: "+str(verified["errors"]))
    matrix_proof=playback.verify(output/"playback",source,bundle)
    provenance={"qualification":"PHYSICAL_DIAGNOSTIC_ONLY_NOT_RELEASE","originalRun":run,"originalSource":source,"toolingSource":head,
        "bundleSha256":bundle,"stageArtifact":stage_art["id"],"apkSha256":stage.digest(Path(playback.DEBUG)),
        "build":build,"host":host,"admission":admission,"criticalAndSoak":critical,"playbackJobs":matrix,
        "playback":matrix_proof,"deferredPerformance":[{"job":j["name"],"conclusion":j["conclusion"]} for j in latest.values() if j["name"].startswith("G.0 worker ")],
        "fullReleaseGate":"NOT_PASSED","physical":"PENDING"}
    (output/"provenance.json").write_text(json.dumps(provenance,indent=2)+"\n")
    print("Verified exact diagnostic APK "+provenance["apkSha256"],flush=True)

if __name__=="__main__":
    main(sys.argv[1],sys.argv[2])
