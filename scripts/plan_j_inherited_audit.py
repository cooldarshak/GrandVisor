"""Plan J source traceability for all 28 inherited obligations.

Hashes current sources and test paths, records the actual baseline Git diff
when history is present, and distinguishes a changed implementation from an
unchanged inherited contract. No source hash is a runtime pass.
"""
import argparse
import hashlib
import json
import subprocess
from pathlib import Path
import plan_i_requirements as prior

BASE="4f6d0e411ec8293d9d3e4808fa0696d9758eb667"
# Transitive Plan J touchpoints not listed in the original Plan I table.
EXTRA={
 "HUD-01":"OverlayRawMarkerView.kt PlanJProfileRegistry.kt PlanJRenderScope.kt",
 "HUD-02":"OverlayRawMarkerView.kt PlanJProfileRegistry.kt",
 "HUD-03":"Viewer.kt PlanJSwitch.kt PlanJCombinedHud.kt PlanJMapHost.kt HudCombinedRawSurface.kt",
 "HUD-04":"OverlayRawMarkerView.kt PlanJProfileRegistry.kt",
 "HUD-05":"OverlayGlSprites.kt OverlayRawMarkerView.kt PlanJProfileRegistry.kt",
 "HUD-06":"Laptop.kt Viewer.kt PlanJHostedDrawProof.kt PlanJCombinedHud.kt",
 "HUD-07":"PlanJBatteryCapture.kt PlanJBatteryEvidence.kt PlanJPlaybackEvidence.kt ProcessMemoryDiagnostic.kt",
 "B972-01":"PlanJMapHost.kt Viewer.kt PlanJCombinedHud.kt",
 "B972-02":"",
 "B972-03":"Viewer.kt",
 "B972-04":"",
 "B972-05":"Laptop.kt PlanJHostedDrawProof.kt PlanJCombinedHud.kt",
 "B972-06":"PlanJRenderScope.kt",
 "B972-07":"",
 "B972-08":"Viewer.kt PlanJSwitch.kt",
 "B972-09":"Viewer.kt",
 "B972-10":"FeedPlayer.kt PlanJPlaybackEvidence.kt",
 "B972-11":"scene/SingleDecoderSceneView.kt scene/ProtectedDecoderSceneView.kt PlanJSwitch.kt OverlayRawMarkerView.kt",
 "B972-12":"Viewer.kt",
 "B972-13":"FeedPlayer.kt",
 "R4-01":"PlanJMapHost.kt PlanJCombinedHud.kt PlanJRenderScope.kt",
 "R4-02":"PlanJCombinedGeometry.kt PlanJCombinedHud.kt PlanJProfileRegistry.kt",
 "R4-03":"PlanJBatteryCapture.kt PlanJBatteryEvidence.kt OverlayRawMarkerView.kt",
 "R4-04":"PlanJPlaybackEvidence.kt WindowFrameDiagnostics.kt scene/SingleDecoderSceneView.kt scene/ProtectedDecoderSceneView.kt",
 "R4-05":"PlanJSwitch.kt PlanJRenderScope.kt OverlayRawMarkerView.kt",
 "R4-06":"ProcessMemoryDiagnostic.kt PlanJRenderScope.kt PlanJSwitch.kt",
 "R4-07":"PlanJSelection.kt Settings.kt",
 "R4-08":""
}
TEST_EXTRA={
 "HUD-03":"PlanJProductionAndroidTest.kt PlanJCombinedGeometryTest.kt",
 "HUD-07":"PlanJBatteryEvidenceTest.kt",
 "B972-01":"PlanJProductionAndroidTest.kt",
 "B972-05":"PlanJProductionAndroidTest.kt",
 "R4-01":"PlanJProfileRegistryTest.kt PlanJCombinedGeometryTest.kt",
 "R4-02":"PlanJProductionAndroidTest.kt PlanJProfileRegistryTest.kt",
 "R4-03":"PlanJBatteryEvidenceTest.kt",
 "R4-05":"PlanJProductionAndroidTest.kt",
 "R4-06":"PlanJCombinedGeometryTest.kt PlanJProductionAndroidTest.kt",
 "R4-07":"PlanJProductionAndroidTest.kt PlanJProfileRegistryTest.kt"
}
CORE_PREFIXES=("app/src/main/rust/","app/src/main/cpp/","app/src/main/java/app/grandvisor/tiled/")
def git(root,*args):
    return subprocess.check_output(["git","-C",str(root),*args],stderr=subprocess.DEVNULL,text=True).strip()
def audit(root):
    root=Path(root).resolve()
    if set(EXTRA)!=set(prior.REQUIREMENTS):raise ValueError("missing inherited requirement")
    try:
        source=git(root,"rev-parse","HEAD")
        changed=set(git(root,"diff","--name-only",BASE,source).splitlines())
        baseline_available=True
    except (OSError,subprocess.CalledProcessError):
        source=None;changed=set();baseline_available=False
    rows={}
    for ident,(sources,tests,flag,gap) in prior.REQUIREMENTS.items():
        source_paths=prior.resolve(root,sources)
        for name in EXTRA[ident].split():
            if name.startswith("scene/"):
                source_paths.append("app/src/main/java/app/grandvisor/"+name)
            else:source_paths.extend(prior.resolve(root,name))
        test_paths=prior.resolve(root,tests)
        test_paths+=prior.resolve(root,TEST_EXTRA.get(ident,""))
        if ident=="R4-08":
            source_paths+=[".github/workflows/android-debug-apk.yml","scripts/plan_j_physical.py","scripts/plan_j_compare.py","scripts/run_rendernode_instrumentation.sh"]
            test_paths+=["scripts/test_plan_j_physical.py","scripts/test_plan_j_compare.py","scripts/test_instrumentation_gate_collection.py"]
        def hashes(paths):
            return {path:hashlib.sha256((root/path).read_bytes()).hexdigest() for path in sorted(set(paths))}
        all_sources=hashes(source_paths)
        rows[ident]={"sources":all_sources,"tests":hashes(test_paths),
            "changedMappedSources":sorted(set(all_sources)&changed) if baseline_available else None,
            "sourceStatus":"SOURCE_AND_TEST_PATHS_PRESENT",
            "acceptance":"NOT_ESTABLISHED","remaining":gap}
    core=sorted(x for x in changed if x.startswith(CORE_PREFIXES))
    return {"schema":1,"source":source,"baseline":BASE,"baselineDiffAvailable":baseline_available,
            "coreNativeAndStitchingChanges":core if baseline_available else None,
            "requirements":rows,"qualification":"SOURCE_TRACEABILITY_NOT_RUNTIME_OR_MEMORY_ACCEPTANCE"}
if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root",type=Path,default=Path(__file__).resolve().parents[1])
    args=parser.parse_args()
    print(json.dumps(audit(args.root),indent=2,sort_keys=True))
