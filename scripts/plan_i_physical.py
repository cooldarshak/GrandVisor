"""Plan I 1x physical acceptance capture inventory and evidence verification.

Never launches entitled playback, changes refresh/DRM settings or reads
protected pixels. Owner uses existing phone-compatible aShell capture scripts.
A physical device result cannot be substituted with emulator data.
"""
import argparse
import hashlib
import json
import re
from pathlib import Path
import check_pitwall_diagnostic_bundle as diag

DEVICES={"S22_ULTRA":("SM-S908",("60_FIXED","120_ADAPTIVE")),
         "TCL_55C655":("55C655",("50_OR_60_SUPPORTED",))}
SCOPES=("OFF","MAP","TOWER","BOTH")
FEEDS=(1,4,8)
def scenarios():
    result=[]
    for device,(_,modes) in DEVICES.items():
        for mode in modes:
            for n in FEEDS:
                for scope in SCOPES:
                    result.append(dict(id=f"{device}-{mode}-{n}-{scope}",device=device,display_policy=mode,feeds=n,scope=scope,
                        speed=1,minimum_seconds=120,software_drm=device=="TCL_55C655",delivery="LOCAL",
                        protection="OWNER_AUTHORIZED_WIDEVINE",renderer="OWNER_SELECTED_MATCHED_REFERENCE_OR_CANDIDATE"))
    return result
def additional_scenarios():
    result=[]
    for device,(_,modes) in DEVICES.items():
        for mode in modes:
            for scope in SCOPES:
                result.append(dict(id=f"{device}-{mode}-0-{scope}-CLEAR",device=device,display_policy=mode,feeds=0,scope=scope,
                    speed=1,minimum_seconds=120,software_drm=False,delivery="LOCAL",protection="CLEAR_TEST_ONLY",
                    renderer="OWNER_SELECTED_MATCHED_REFERENCE_OR_CANDIDATE"))
    for cast in ("GOOGLE_CAST","PITWALL_CAST"):
        for n in FEEDS:
            for scope in SCOPES:
                result.append(dict(id=f"S22_ULTRA-60_FIXED-{n}-{scope}-{cast}",device="S22_ULTRA",display_policy="60_FIXED",feeds=n,scope=scope,
                    speed=1,minimum_seconds=120,software_drm=False,delivery=cast,protection="OWNER_AUTHORIZED_WIDEVINE",
                    renderer="OWNER_SELECTED_MATCHED_REFERENCE_OR_CANDIDATE",
                    checks=["controller_only","screen_off","network_reconnect","receiver_draw_and_audio"]))
    return result

def safe_path(root,value):
    p=(root/value).resolve()
    if not p.is_relative_to(root.resolve()):raise ValueError("capture outside evidence directory")
    return p
def device_identity(bundle):
    values={}
    for prop in ("ro.build.version.sdk","ro.kernel.qemu","ro.product.cpu.abi","model","fingerprint"):
        a=(bundle/(prop+"-start.txt")).read_text().strip()
        b=(bundle/(prop+"-end.txt")).read_text().strip()
        if a!=b:raise ValueError("device identity changed: "+prop)
        values[prop]=a
    # Android often leaves ro.kernel.qemu empty on real phones; reject
    # emulated/non-ARM devices, and preserve the raw empty property.
    if values["ro.kernel.qemu"] not in ("","0") or not values["ro.product.cpu.abi"].startswith(("arm64","armeabi")):
        raise ValueError("emulator or unsupported physical ABI")
    if int(values["ro.build.version.sdk"])<31 or not values["model"] or not values["fingerprint"]:
        raise ValueError("incomplete physical device identity")
    snapshots={}
    for kind in ("display","thermal"):
        for phase in ("start","end"):
            path=bundle/(kind+"-"+phase+".txt")
            if path.is_file() and path.stat().st_size:
                snapshots[path.name]=hashlib.sha256(path.read_bytes()).hexdigest()
    return dict(properties=values,snapshots=snapshots,qualification="SHELL_OBSERVED_NOT_HARDWARE_ATTESTED")

def verify(root,manifest,processor=None):
    data=json.loads(Path(manifest).read_text())
    rows={r["id"]:r for r in scenarios()+additional_scenarios()}
    seen=set();out=[]
    for item in data["captures"]:
        ident=item["scenario"]
        if ident not in rows or ident in seen:raise ValueError("unknown/duplicate scenario")
        seen.add(ident);expected=rows[ident]
        # Do not accept user-provided metadata as proof of device identity.
        bundle=safe_path(root,item["bundle"]);meta=diag.manifest(bundle/"manifest.txt")
        if meta.get("package")!=diag.PACKAGE:raise ValueError("wrong package")
        if int(meta["end_epoch"])-int(meta["start_epoch"])<expected["minimum_seconds"]:raise ValueError("short physical capture")
        identity=device_identity(bundle)
        observed=identity["properties"]
        if item.get("device_model")!=observed["model"] or str(item.get("sdk"))!=observed["ro.build.version.sdk"]:
            raise ValueError("operator/device identity mismatch")
        if not observed["model"].upper().startswith(DEVICES[expected["device"]][0]):
            raise ValueError("wrong target model")
        if item["display_policy"]!=expected["display_policy"]:raise ValueError("display policy mismatch")
        if item.get("speed")!=1 or item.get("feeds")!=expected["feeds"] or item.get("scope")!=expected["scope"]:
            raise ValueError("workload mismatch")
        if item.get("delivery","LOCAL")!=expected["delivery"]:raise ValueError("delivery mismatch")
        if expected["software_drm"] and item.get("software_drm") is not True:raise ValueError("TV software DRM setting not reported")
        qualification=diag.verify(bundle,processor)
        out.append(dict(scenario=ident,metadata_status="SHELL_OBSERVED_IDENTITY_OPERATOR_REPORTED_WORKLOAD",device_identity=identity,
            capture_status=qualification,apk_sha256=diag.hash_record(bundle/"apk-start.sha256"),
            physical_acceptance="OWNER_AND_MATCHED_ACTUAL_METRICS_REQUIRED"))
    return dict(scenarios=len(rows),captures=out,outstanding=sorted(set(rows)-seen),physical_acceptance="NOT_ESTABLISHED",
                long_duration_thermal="DISTINCT_INHERITED_GATE_NOT_REPLACED",protected_readback=False)
def verify_clear(root,expected_apks):
    import rust_feed_benchmark as rust
    root=Path(root)
    workload=dict(line.split("=",1) for line in (root/"workload.txt").read_text().splitlines())
    if set(workload)!={"quality","fps","feeds","scope","variant","hz","speed"}:raise ValueError("wrong clear workload")
    q=workload["quality"];fps=int(workload["fps"]);n=int(workload["feeds"]);scope=workload["scope"];v=workload["variant"];hz=int(workload["hz"])
    if q not in ("sd576","hd704","fhd1088") or (q,n)==("fhd1088",8) or n not in FEEDS or fps not in (25,50) or hz not in (50,60,120) or workload["speed"]!="1":
        raise ValueError("unsupported clear workload")
    if scope not in SCOPES or scope not in rust.ALL_VARIANTS[v]["scopes"]:raise ValueError("wrong renderer scope")
    files={}
    for line in (root/"files.sha256").read_text().splitlines():
        digest,name=line.split(None,1);name=name.strip()
        if not name.startswith("./") or "/" in name[2:] or name in files or not re.fullmatch("[0-9a-f]{64}",digest):raise ValueError("bad raw seal")
        path=safe_path(root,name)
        if rust.digest(path)!=digest:raise ValueError("changed capture bytes")
        files[name]=digest
    if set(files)!={"./"+p.name for p in root.iterdir() if p.is_file() and p.name!="files.sha256"}:raise ValueError("incomplete capture seal")
    for pkg,key in (("app.grandvisor","debug"),("app.grandvisor.test","tests")):
        before=(root/(pkg+"-before.sha256")).read_text().strip()
        after=(root/(pkg+"-after.sha256")).read_text().strip()
        if before!=after or before!=expected_apks[key]:raise ValueError("APK identity mismatch")
    props={}
    for prop in ("ro.build.version.sdk","ro.product.cpu.abi","ro.product.model","ro.build.fingerprint","ro.kernel.qemu"):
        a=(root/(prop+"-before.txt")).read_text().strip();b=(root/(prop+"-after.txt")).read_text().strip()
        if a!=b:raise ValueError("device identity changed")
        props[prop]=a
    if props["ro.kernel.qemu"] not in ("","0") or not props["ro.product.cpu.abi"].startswith(("arm64","armeabi")) or int(props["ro.build.version.sdk"])<31:
        raise ValueError("not a supported physical device")
    if not any(props["ro.product.model"].upper().startswith(d[0]) for d in DEVICES.values()):raise ValueError("not an acceptance device")
    if (root/"instrumentation-exit.txt").read_text().strip()!="0":raise ValueError("instrumentation failed")
    job=dict(profile_id="physical",quality=q,fps=fps,feeds=n,scope=scope,kind="screen",tier="plan_i_v2",protocol="short-v1",trace_schema=4)
    case=dict(id="b0-"+v,variant=v,block=0,runKind="screen")
    result=rust.parse_case(root,job,case,emulator=False)
    if abs(float(result["metrics"]["displayHz"])-hz)>.5:raise ValueError("display refresh mismatch")
    return dict(workload=workload,device=props,apks=expected_apks,raw=files,result=result,
        qualification="PHYSICAL_CLEAR_FIXTURE_ONLY",physical_acceptance="NOT_ESTABLISHED")

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("command",choices=("inventory","verify","verify-clear"))
    p.add_argument("--root",type=Path);p.add_argument("--manifest",type=Path);p.add_argument("--trace-processor",type=Path)
    a=p.parse_args()
    if a.command=="inventory":result=dict(scenarios=scenarios()+additional_scenarios(),physical_acceptance="NOT_ESTABLISHED")
    elif a.command=="verify-clear":
        if a.root is None or a.manifest is None:p.error("verify-clear requires root and exact APK identity JSON")
        result=verify_clear(a.root,json.loads(a.manifest.read_text()))
    else:
        if a.root is None or a.manifest is None:p.error("verify requires root and manifest")
        result=verify(a.root,a.manifest,a.trace_processor)
    print(json.dumps(result,indent=2))
if __name__=="__main__":main()
