#!/usr/bin/env python3
"""Seal A2 physical comparison scope before collection. Never signs off a release.

This is an inventory and receipt-completeness checker, not an entitled playback
driver or a substitute for independent moving-picture witnesses. Use the
existing app's benchmark and physical capture tools for actual data.
"""
import argparse
import hashlib
import itertools
import json
import random
from pathlib import Path

from plan_a2_qualification import digest, hex_id, require

DEVICES = ("S22_ULTRA", "TCL_55C655")
NETWORKS = ("WIFI", "MOBILE")
SPEEDS = (1.0, 1.5)
OVERLAYS = ("OFF", "MAP", "TOWER", "BOTH")
FEEDS = (1, 4, 8)
OUTCOMES = {"OBSERVED", "FAILED", "CANCELLED", "UNAVAILABLE"}


def inventory():
    rows = []
    def add(kind, device, network, speed, **scope):
        label = "-".join(str(x) for x in (kind, device, network, speed, *scope.values()))
        rows.append(dict(id=label, kind=kind, device=device, network=network,
                         speed=speed, quality="MANUAL_1080P", **scope))
    # Full 1x and 1.5x device/network/overlay resource matrix.
    for d,n,s,f,h in itertools.product(DEVICES, NETWORKS, SPEEDS, FEEDS, OVERLAYS):
        add("STEADY", d, n, s, feeds=f, overlays=h, minimumMs=120_000)
    # All 56 directed transitions on each device. Include 5->1 with
    # continuously enabled map/tower; do not switch them to force relayout.
    for d,a,b in itertools.product(DEVICES, range(1,9), range(1,9)):
        if a != b:
            add("DIRECTED", d, "WIFI", 1.0, fromFeeds=a, toFeeds=b, overlays="BOTH")
    # Cold/warm targeted transition matrix independently on both networks.
    for d,n,s,pair,temp in itertools.product(DEVICES, NETWORKS, SPEEDS,
            ((1,4),(4,8),(5,1)), ("COLD","WARM")):
        add("PREPARATION",d,n,s,fromFeeds=pair[0],toFeeds=pair[1],overlays="BOTH",cache=temp)
    for d,n,s in itertools.product(DEVICES,NETWORKS,SPEEDS):
        for action in ("SAME_COUNT_REPLACE","SEEK_FORWARD","SEEK_BACK","PAUSE_RESUME","AUDIO_CAPTIONS",
                       "QUALITY","NETWORK_RECOVERY","LIFECYCLE"):
            add("ACTION",d,n,s,action=action)
        add("ENDURANCE",d,n,s,feeds=1,overlays="BOTH",minimumMs=600_000)
        add("ENDURANCE",d,n,s,feeds=8,overlays="BOTH",minimumMs=600_000)
    for route in ("NATIVE_ANDROID_TV","FCast","GOOGLE_CAST","PIP","LIVE"):
        add("ROUTE","S22_ULTRA","WIFI",1.0,route=route,feeds=4,overlays="BOTH")
    require(len({r["id"] for r in rows})==len(rows),"duplicate inventory")
    return rows


def canonical(value):
    return json.dumps(value,sort_keys=True,separators=(",",":"),allow_nan=False).encode()


def schedule(seed, pairs):
    require(type(seed) is int and 3 <= pairs <= 128,"invalid balanced screen")
    first=["CONTROL" if i%2==0 else "CANDIDATE" for i in range(pairs)]
    rng=random.Random(seed)
    if rng.randrange(2): first=["CANDIDATE" if x=="CONTROL" else "CONTROL" for x in first]
    rng.shuffle(first)
    return [(i,arm) for i,a in enumerate(first) for arm in
            (a,"CANDIDATE" if a=="CONTROL" else "CONTROL")]


def seal(control, candidate, seed, pairs):
    for v in (control,candidate):
        require(hex_id(v.get("appSourceSha"),40) and hex_id(v.get("apkSha256"),64),"invalid APK identity")
    require(control["apkSha256"]!=candidate["apkSha256"],"same APK is not an engine A/B")
    expected=inventory()
    rows=[{"cell":r["id"],"pair":i,"arm":arm} for r in expected
          for i,arm in schedule(seed^int.from_bytes(hashlib.sha256(r["id"].encode()).digest()[:8],"big"),pairs)]
    data={"schema":1,"control":{k:control[k] for k in ("appSourceSha","apkSha256")},
          "candidate":{k:candidate[k] for k in ("appSourceSha","apkSha256")},
          "seed":seed,"pairs":pairs,"inventory":expected,"schedule":rows,
          "qualification":"SCREEN_ONLY_PHYSICAL_REVIEW_REQUIRED"}
    data["sealSha256"]=hashlib.sha256(canonical(data)).hexdigest()
    return data


def review(sealed, receipts, root):
    expected=seal(sealed["control"],sealed["candidate"],sealed["seed"],sealed["pairs"])
    require(sealed==expected,"campaign changed after seal")
    require(len(receipts)<=len(expected["schedule"]),"too many receipts")
    keys=[(r["cell"],r["pair"],r["arm"]) for r in expected["schedule"]]
    ordinals={key:i for i,key in enumerate(keys)}
    cells={cell["id"]:cell for cell in expected["inventory"]}
    observed={}
    device_tags={}
    capture_intervals={}
    artifact_hashes=set()
    for row in receipts:
        key=(row["cell"],row["pair"],row["arm"])
        require(key in ordinals and key not in observed,"unknown or duplicate receipt")
        require(row["outcome"] in OUTCOMES,"invalid outcome")
        require(type(row.get("captureOrdinal")) is int and row["captureOrdinal"]==ordinals[key],"receipt order differs from sealed schedule")
        require(isinstance(row.get("physicalDeviceTag"),str) and 0<len(row["physicalDeviceTag"])<=128 and
                isinstance(row.get("bootEpochTag"),str) and 0<len(row["bootEpochTag"])<=128,"missing device/boot identity")
        start,end=row.get("startMonotonicNs"),row.get("endMonotonicNs")
        require(type(start) is int and type(end) is int and 0<=start<end,"missing capture monotonic interval")
        cell=cells[row["cell"]]
        # Same physical device must be used for every cell in its assigned
        # matrix. Boot/monotonic domains may change between cells, but not
        # within a pair. A tag cannot stand for both phone and TV.
        tag=row["physicalDeviceTag"]
        assigned=device_tags.setdefault(cell["device"],tag)
        require(assigned==tag and sum(t==tag for t in device_tags.values())==1,
                "physical device assignment changed or reused across classes")
        capture_intervals.setdefault((tag,row["bootEpochTag"]),[]).append(
            (row["captureOrdinal"],start,end))
        identity=expected[row["arm"].lower()]
        require(row.get("apkSha256")==identity["apkSha256"] and row.get("appSourceSha")==identity["appSourceSha"],
                "wrong APK/source identity")
        require(hex_id(row.get("scopeSha256"),64),"missing exact workload scope")
        artifacts=row.get("artifacts",{})
        require(isinstance(artifacts,dict) and 0<len(artifacts)<=32,"missing or excessive raw capture artifacts")
        for name,sha in artifacts.items():
            p=(root/name).resolve()
            require(p.is_relative_to(root.resolve()) and p.is_file() and hex_id(sha,64) and digest(p)==sha,
                    "missing/changed/outside capture")
        # No individual raw capture may be reused, even with a second
        # unique ancillary artifact. Shared fixture identity belongs in scope.
        require(len(set(artifacts.values()))==len(artifacts) and not artifact_hashes.intersection(artifacts.values()),
                "reused capture artifact")
        artifact_hashes.update(artifacts.values())
        observed[key]=row
    # No overlapping or reversed monotonic windows anywhere on an identical
    # physical device/boot. Comparing only within pairs lets reused capture
    # periods across different cells masquerade as independent observations.
    for captures in capture_intervals.values():
        captures.sort()
        require(all(a[2]<=b[1] for a,b in zip(captures,captures[1:])),
                "overlapping or reversed capture windows within device boot")
    results=[]
    for cell in expected["inventory"]:
        for pair in range(expected["pairs"]):
            a=observed.get((cell["id"],pair,"CONTROL"));b=observed.get((cell["id"],pair,"CANDIDATE"))
            if a is None or b is None: status="MISSING"
            elif a["outcome"]!="OBSERVED" or b["outcome"]!="OBSERVED": status="FAILED_OR_UNAVAILABLE"
            elif a["scopeSha256"]!=b["scopeSha256"] or any(a[k]!=b[k] for k in ("physicalDeviceTag","bootEpochTag")):
                status="UNMATCHED_SCOPE"
            elif sorted((a,b),key=lambda row:row["captureOrdinal"])[0]["endMonotonicNs"]>sorted((a,b),key=lambda row:row["captureOrdinal"])[1]["startMonotonicNs"]:
                status="OUT_OF_ORDER_OR_OVERLAP"
            elif any(row["endMonotonicNs"]-row["startMonotonicNs"] <
                    cell.get("minimumMs",0)*1_000_000 for row in (a,b)):
                status="INSUFFICIENT_CAPTURE_DURATION"
            else: status="RAW_CAPTURE_PAIR_READY_FOR_INDEPENDENT_REVIEW"
            results.append(dict(cell=cell["id"],pair=pair,status=status))
    return dict(requiredReceipts=len(keys),submittedReceipts=len(observed),pairs=results,
                physicalAcceptance="NOT_ESTABLISHED",releaseDecision="OWNER_REVIEW_REQUIRED",
                note="Receipt completeness only; verify actual device, picture identity/motion, operator scope and metrics independently.")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("action",choices=("inventory","seal","review"))
    p.add_argument("--control",type=Path);p.add_argument("--candidate",type=Path)
    p.add_argument("--seed",type=int,default=2151);p.add_argument("--pairs",type=int,default=3)
    p.add_argument("--campaign",type=Path);p.add_argument("--receipts",type=Path);p.add_argument("--root",type=Path)
    a=p.parse_args()
    if a.action=="inventory": result={"inventory":inventory(),"physicalAcceptance":"NOT_ESTABLISHED"}
    elif a.action=="seal":
        if a.control is None or a.candidate is None:p.error("seal requires control/candidate identity manifests")
        result=seal(json.loads(a.control.read_text()),json.loads(a.candidate.read_text()),a.seed,a.pairs)
    else:
        if any(v is None for v in (a.campaign,a.receipts,a.root)):p.error("review requires campaign, receipts and evidence root")
        result=review(json.loads(a.campaign.read_text()),json.loads(a.receipts.read_text()),a.root)
    print(json.dumps(result,indent=2))

if __name__=="__main__":main()
