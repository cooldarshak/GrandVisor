#!/usr/bin/env python3
"""Join actual A2 app window exports to independently reviewed video artifacts.

Never infer visible motion or camera identity from decoder/UI readiness, and
never treat a caller-authored witness manifest as an authenticated verdict.
This tool validates identity/window/artifact correlation and calculates the
paired resource screen only when all required independent inputs exist.
"""
import argparse
import json
from pathlib import Path
from plan_a2_qualification import digest, hex_id, require

KINDS = {"A2_OBSERVER_AA", "A2_RENDERER_FEATURE_PAIR"}
SCOPES = ("feeds", "map", "tower", "routeEvidence", "displayEvidence", "thermal",
          "playbackSpeed", "targetMeasurementStartMs", "requestedWindowMs")


def artifact(root, name, expected):
    require(isinstance(name,str) and hex_id(expected,64),"invalid artifact identity")
    path=(root/name).resolve()
    require(path.is_relative_to(root.resolve()) and path.is_file() and digest(path)==expected,
            "missing, changed or outside evidence artifact")
    return path


def review(report, submitted, root):
    require(report.get("kind") in KINDS and report.get("sourceSha") and
            hex_id(report["sourceSha"],40) and hex_id(report.get("apkSha256"),64),"missing A2 identity")
    rows=report.get("cells",[])
    require(isinstance(rows,list) and len(rows)==6 and len({r["cell"] for r in rows})==6,
            "complete six-window manifest required")
    require(all(type(r.get("block")) is int and 0<=r["block"]<3 for r in rows),"invalid block")
    mode=report["kind"]
    effect_key="observerEffects" if mode=="A2_OBSERVER_AA" else "rendererEffects"
    effects=report.get(effect_key,{}).get("pairs",[])
    require(len(effects)==3 and {p["pair"] for p in effects}=={0,1,2},"missing internal pair verdicts")
    by_cell={r["cell"]:r for r in rows};witnesses={};artifact_hashes=set()
    require(len(submitted)<=6,"excess receipts")
    for witness in submitted:
        cell=witness["cell"]
        require(cell in by_cell and cell not in witnesses,"unknown or duplicate receipt")
        raw_sha=witness["windowSha256"];video_sha=witness["videoSha256"]
        require(raw_sha not in artifact_hashes and video_sha not in artifact_hashes and raw_sha!=video_sha,
                "capture reused between independent arms")
        raw_path=artifact(root,witness["windowArtifact"],raw_sha)
        artifact(root,witness["videoArtifact"],video_sha)
        artifact_hashes.update((raw_sha,video_sha))
        exported=json.loads(raw_path.read_text())
        require(exported.get("kind")=="OVERLAY_CPU_WINDOW" and
                all(exported.get(k)==report.get(k) for k in ("sourceSha","apkSha256","device","run","orderSeed")),
                "raw window source/device/run identity mismatch")
        raw=exported["window"]
        row=by_cell[cell]
        require(raw.get("cell")==cell and raw.get("a2Summary")==row,"raw/terminal window mismatch")
        start=raw.get("windowStartMonoNs");end=raw.get("windowEndMonoNs")
        require(type(start) is int and type(end) is int and 0<=start<end,"missing actual monotonic window")
        require(witness.get("windowStartMonoNs")==start and witness.get("windowEndMonoNs")==end,
                "reviewed video not bound to measured window")
        require(hex_id(witness.get("scopeSha256"),64) and
                isinstance(witness.get("physicalDeviceTag"),str) and 0<len(witness["physicalDeviceTag"])<=128,
                "missing physical device/workload review scope")
        require(witness.get("pictureVerdict") in {"CORRECT_MOVING","FAILED","UNKNOWN"},"missing picture verdict")
        require(type(raw.get("cpuMs")) is int and type(raw.get("durationMs")) is int and raw["cpuMs"]>=0 and raw["durationMs"]>0,
                "invalid actual CPU interval")
        require(raw["cpuMs"]==row.get("cpuMs") and raw["durationMs"]==row.get("durationMs"),
                "summary CPU interval mismatch")
        witnesses[cell]=(witness,raw)
    # App-exported raw monotonic intervals must follow the sealed report
    # order and never overlap, including partially submitted manifests.
    previous_end=None
    for row in rows:
        item=witnesses.get(row["cell"])
        if item:
            raw=item[1]
            start,end=raw["windowStartMonoNs"],raw["windowEndMonoNs"]
            require(previous_end is None or start>=previous_end,"out-of-order or overlapping actual windows")
            require(abs((end-start)/1_000_000-raw["durationMs"])<=250,"monotonic/elapsed interval mismatch")
            previous_end=end
    # The three blocks are repeat observations of one physical workload, not
    # three interchangeable phones/TVs or semantically different streams.
    # Keep within-pair mismatch distinct, and decline any whole-campaign
    # verdict when the independently reviewed scope changes between blocks.
    external_scopes = {(w["scopeSha256"],w["physicalDeviceTag"]) for w,_ in witnesses.values()}
    external_campaign_scope = ("MISMATCH" if len(external_scopes)>1 else
                               "MATCHED" if len(witnesses)==len(rows) else "INCOMPLETE")
    pairs=[]
    for block in range(3):
        b=[r for r in rows if r["block"]==block]
        require(len(b)==2,"missing pair arms")
        if mode=="A2_OBSERVER_AA":
            require({r.get("detailedObserver") for r in b}=={True,False},"invalid observer arms")
            a,c=sorted(b,key=lambda r:r["detailedObserver"])
        else:
            mapping={"ATLAS":(0,1),"INSTANCING":(1,2),"ROW_OFFSCREEN":(0,3),"FINE_TOWER":(4,5)}
            arms=mapping.get(report[effect_key].get("comparison"))
            require(arms is not None and {r.get("rendererArm") for r in b}==set(arms),"invalid renderer arms")
            a=next(r for r in b if r["rendererArm"]==arms[0]);c=next(r for r in b if r["rendererArm"]==arms[1])
        wa=witnesses.get(a["cell"]);wc=witnesses.get(c["cell"])
        internal=next(p for p in effects if p["pair"]==block)["status"]
        status=("INTERNAL_UNQUALIFIED" if internal!="MATCHED_INTERNAL_ONLY" or report.get("networkRouteStable") is not True
                or report.get("restoredOriginalSelectionAndVisualMode") is not True
                or report.get("result")!="COMPLETE" or any(r.get("qualification")!="QUALIFIED_INTERNAL" for r in (a,c)) or any(a.get(k) is None or a.get(k)!=c.get(k) for k in SCOPES)
                else "RAW_OR_WITNESS_MISSING" if not wa or not wc
                else "EXTERNAL_SCOPE_MISMATCH" if any(wa[0][k]!=wc[0][k] for k in ("scopeSha256","physicalDeviceTag"))
                else "EXTERNAL_CAMPAIGN_SCOPE_MISMATCH" if external_campaign_scope=="MISMATCH"
                else "PICTURE_NOT_ATTESTED" if any(w[0]["pictureVerdict"]!="CORRECT_MOVING" for w in (wa,wc))
                else "PAIRED_REVIEW_INPUT_COMPLETE")
        item={"pair":block,"status":status,"reference":a["cell"],"comparison":c["cell"]}
        if status=="PAIRED_REVIEW_INPUT_COMPLETE":
            # Report one-core percentage points, not an unmeasured p95 or GPU CPU.
            item["cpuDeltaPercentagePoints"]=(wc[1]["cpuMs"]/wc[1]["durationMs"]-wa[1]["cpuMs"]/wa[1]["durationMs"])*100
        pairs.append(item)
    complete=all(p["status"]=="PAIRED_REVIEW_INPUT_COMPLETE" for p in pairs)
    return {"schema":1,"kind":mode,"pairs":pairs,"sourceSha":report["sourceSha"],"apkSha256":report["apkSha256"],
            "externalCampaignScope":external_campaign_scope,
            "reviewedObserverMaxAbsCpuPercentagePoints":max(abs(p["cpuDeltaPercentagePoints"]) for p in pairs)
                if complete and mode=="A2_OBSERVER_AA" else None,
            "scope":"EXTERNAL_REVIEW_INPUT_NOT_AUTHENTICATED_SCANOUT_OR_RELEASE",
            "physicalAcceptance":"OWNER_REVIEW_REQUIRED"}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("report",type=Path);p.add_argument("witnesses",type=Path);p.add_argument("root",type=Path)
    a=p.parse_args()
    print(json.dumps(review(json.loads(a.report.read_text()),json.loads(a.witnesses.read_text()),a.root),indent=2))
if __name__=="__main__":main()
