#!/usr/bin/env python3
"""Explicit-device startup/PSS screen for ONLY the A2 synthetic dashboard apps.

Requires both test APKs already installed and their exact package receipts.
No production app launch, media, account data, permissions, or install action.
Actual focus, IME, accessibility, gestures and hardware video surface require
separate operator/physical review; this script cannot qualify them.
"""
import argparse
import hashlib
import json
import re
import statistics
import subprocess
import time
from pathlib import Path
from plan_a2_physical_campaign import schedule

PACKAGES={"CONTROL":("app.grandvisor.a2.compose",".DashboardActivity"),
          "CANDIDATE":("app.grandvisor.a2.slint","android.app.NativeActivity")}

def startup_fields(text):
    if not re.search(r"^Status: ok\s*$",text,re.M):
        raise ValueError("activity did not start successfully")
    def field(key):
        match=re.search(r"^"+key+r":\s+(\d+)\s*$",text,re.M)
        return int(match.group(1)) if match else None
    result={k:field(k) for k in ("TotalTime","WaitTime","ThisTime")}
    if result["TotalTime"] is None or result["TotalTime"] <= 0:
        raise ValueError("actual activity launch time missing")
    return result

def meminfo_fields(text,pid,package):
    if not re.search(rf"\*\* MEMINFO in pid {pid} \[{re.escape(package)}\] \*\*",text):
        raise ValueError("memory report owner mismatch")
    pss=re.search(r"TOTAL PSS:\s*(\d+)",text)
    rss=re.search(r"TOTAL RSS:\s*(\d+)",text)
    if not pss or int(pss.group(1))<=0:raise ValueError("PSS unavailable")
    return {"pssKiB":int(pss.group(1)),"rssKiB":int(rss.group(1)) if rss else None}

def paired_resource_screen(rows, seed):
    """Descriptive paired screen only; no UI, CPU or video qualification.
    Never cherry-pick completed attempts from a partial/failed pair."""
    expected=schedule(seed,3)
    if [(r.get("pair"),r.get("arm")) for r in rows]!=expected or any(
            r.get("result")!="OBSERVED_STARTUP_PSS_ONLY" or
            r.get("cleanup")!="PROCESS_EXIT_CONFIRMED" for r in rows):
        return {"verdict":"INCOMPLETE","pairs":[]}
    pairs=[]
    for i in range(3):
        by_arm={r["arm"]:r for r in rows if r["pair"]==i}
        a,b=by_arm["CONTROL"],by_arm["CANDIDATE"]
        # Exact observed whole-process PSS and launch time, in original units.
        metrics={}
        for name,get in (("startupMs",lambda r:r["startup"]["TotalTime"]),
                         ("pssKiB",lambda r:r["medianPssKiB"])):
            x,y=get(a),get(b)
            if not isinstance(x,(int,float)) or not isinstance(y,(int,float)) or x<=0 or y<=0:
                return {"verdict":"INCOMPLETE","pairs":[]}
            metrics[name]={"control":x,"candidate":y,"improvementPercent":100*(x-y)/x}
        pairs.append(metrics)
    median={k:statistics.median(pair[k]["improvementPercent"] for pair in pairs)
            for k in ("startupMs","pssKiB")}
    return {"verdict":"PROMISING_RESOURCE_SCREEN_ONLY" if max(median.values())>=20 else "NO_20_PERCENT_RESOURCE_SCREEN_GAIN",
            "pairs":pairs,"medianImprovementPercent":median,
            "scope":"THREE_BALANCED_PAIRS_NOT_PHYSICAL_UI_OR_VIDEO_ACCEPTANCE"}

def collect(adb,serial,receipt,seed,thermal_adaptation=True):
    def run(*args,binary=False):
        return subprocess.check_output([adb,"-s",serial,*args],timeout=40,text=not binary)
    def shell(*args):return run("shell",*args)
    def pid_of(package):
        try:return shell("pidof",package).strip()
        except subprocess.CalledProcessError as error:
            if error.returncode==1 and not (error.output or "").strip():return ""
            raise
    def stop_confirmed(package):
        shell("am","force-stop",package)
        for _ in range(20):
            if not pid_of(package):return
            time.sleep(.1)
        raise ValueError("process retirement unconfirmed")
    identity={arm:receipt["apk"][name] for arm,name in (("CONTROL","compose"),("CANDIDATE","slint"))}
    for arm,(package,_) in PACKAGES.items():
        lines=shell("pm","path",package).strip().splitlines()
        if len(lines)!=1 or not lines[0].startswith("package:"):
            raise ValueError(f"exact standalone APK not installed: {package}")
        actual=hashlib.sha256(run("exec-out","cat",lines[0][len("package:"):],binary=True)).hexdigest()
        if identity[arm]["applicationId"]!=package or identity[arm]["sha256"]!=actual:
            raise ValueError(f"installed APK differs from receipt: {package}")
    def environment():
        thermal=re.search(r"(?im)^\s*Thermal Status:\s*(\d+)",shell("dumpsys","thermalservice"))
        return {"thermalStatus":int(thermal.group(1)) if thermal else None,
                "brightnessSetting":shell("settings","get","system","screen_brightness").strip(),
                "peakRefreshSetting":shell("settings","get","system","peak_refresh_rate").strip(),
                "fingerprint":shell("getprop","ro.build.fingerprint").strip(),
                "model":shell("getprop","ro.product.model").strip(),
                "size":shell("wm","size").strip(),"density":shell("wm","density").strip(),
                "fontScale":shell("settings","get","system","font_scale").strip()}
    base=environment()
    def same_scope(sample):
        return all(sample.get(k)==v for k,v in base.items() if thermal_adaptation or k!="thermalStatus")
    rows=[]
    for pair,arm in schedule(seed,3):
        package,activity=PACKAGES[arm]
        row={"pair":pair,"arm":arm,"package":package,"apkSha256":identity[arm]["sha256"],"result":"INCOMPLETE"}
        rows.append(row)
        try:
            row["thermalPlaybackAdaptation"]=thermal_adaptation
            row["start"]=environment()
            if not same_scope(row["start"]):raise ValueError("display/device scope changed")
            for own,_ in PACKAGES.values():stop_confirmed(own)
            row["startup"]=startup_fields(shell("am","start","-W","-n",package+"/"+activity))
            pid=pid_of(package)
            if not re.fullmatch(r"\d+",pid):raise ValueError("single exact process unavailable")
            row["pid"]=int(pid);time.sleep(2)
            samples=[]
            for _ in range(3):
                if pid_of(package)!=pid:raise ValueError("process changed")
                activities=shell("dumpsys","activity","activities")
                if not any(package+"/" in line and ("ResumedActivity" in line or "topResumedActivity" in line) for line in activities.splitlines()):
                    raise ValueError("synthetic app not foreground")
                samples.append(meminfo_fields(shell("dumpsys","meminfo",pid),int(pid),package))
                time.sleep(1)
            row["memory"]=samples
            row["medianPssKiB"]=statistics.median(s["pssKiB"] for s in samples)
            row["end"]=environment()
            row["result"]="OBSERVED_STARTUP_PSS_ONLY" if same_scope(row["end"]) and (not thermal_adaptation or base["thermalStatus"] is not None) else "SCOPE_UNVERIFIED"
        except (ValueError,subprocess.SubprocessError) as error:
            row["result"]="FAILED_OR_UNAVAILABLE";row["reason"]=type(error).__name__
        finally:
            try:
                stop_confirmed(package)
                row["cleanup"]="PROCESS_EXIT_CONFIRMED"
            except (ValueError,subprocess.SubprocessError):
                row["cleanup"]="UNVERIFIED"
    return {"schema":1,"seed":seed,"scope":"SYNTHETIC_DEBUG_STARTUP_PSS_ONLY","device":base,
            "rows":rows,"resourceScreen":paired_resource_screen(rows,seed),
            "physicalUiParity":"UNKNOWN","hardwareVideoSurface":"NOT_TESTED","promotion":"NOT_AUTHORIZED"}

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--adb",default="adb");p.add_argument("--serial",required=True)
    p.add_argument("--receipt",required=True,type=Path);p.add_argument("--seed",type=int,default=2151)
    p.add_argument("--thermal-adaptation",choices=["on","off"],default="on")
    args=p.parse_args()
    print(json.dumps(collect(args.adb,args.serial,json.loads(args.receipt.read_text()),args.seed,args.thermal_adaptation=="on"),indent=2))
if __name__=="__main__":main()
