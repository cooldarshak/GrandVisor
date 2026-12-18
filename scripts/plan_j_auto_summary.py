"""Read the unattended inventory. Saved/reused never means qualified."""
import argparse
import json
import math
import re
from pathlib import Path
from plan_j_archive import TRACE_MAX,TRACE_GZIP_MAX

PROFILES=tuple("J-MOB-0"+str(i) for i in range(7))
PROFILE_INVENTORY=json.loads(Path(__file__).with_name("plan_j_profile_inventory.json").read_text())
PROFILE_INVENTORY_VERSION=PROFILE_INVENTORY["version"]
REGISTRY_VERSION=PROFILE_INVENTORY["registryVersion"]
PHONE_PROFILES=tuple(PROFILE_INVENTORY["phone"])
TV_PROFILES=tuple(PROFILE_INVENTORY["tv"])
if PHONE_PROFILES!=PROFILES or not TV_PROFILES or len(TV_PROFILES)!=len(set(TV_PROFILES)):
    raise RuntimeError("invalid versioned Plan J profile inventory")
STEPS=("NATIVE","JAVA","SYSTEM","FUNCTIONAL","PERFORMANCE","ENDURANCE","SEEK")
EXPECTED=[(p,s) for p in PROFILES for s in STEPS]
SECONDS=dict(zip(STEPS,(90,25,60,30,120,300,120)))
TRACE_STEPS=set(STEPS[:3])
IDENTITY=("sourceSha","apkSha256","deviceFingerprint","pid","logEpoch","layout","environment")
ORIGIN_FIELDS=("durationSeconds","actualDurationMs","captureId","traceFile","traceSha256","traceBytes","route","traceCompressedBytes","traceCompressedSha256")

def layout_difference(saved,current):
    if saved==current:return None
    def rect(value):
        r=tuple(map(float,value.split(",")))
        if len(r)!=4 or not all(math.isfinite(v) for v in r) or min(r[2:])<0:raise ValueError("invalid rectangle")
        return r
    def parse(value):
        p=value.split("|")
        if len(p)<13 or not p[10].startswith("map=") or not p[11].startswith("tower="):raise ValueError("layout")
        tiles=[]
        for t in p[12:]:
            a=t.split(":")
            if len(a)!=6 or a[5] not in ("true","false") or not math.isfinite(float(a[4])):raise ValueError("tile")
            tiles.append((a[0]+":"+a[1],a[2],rect(a[3]),float(a[4]),a[5]))
        if len(set(t[0] for t in tiles))!=len(tiles):raise ValueError("duplicate feeds")
        return p[:10],rect(p[10].split("=",1)[1]),rect(p[11].split("=",1)[1]),tiles
    def near(a,b):return all(abs(x-y)<=1.0 for x,y in zip(a,b))
    def overlap(a,b):return min(a[0]+a[2],b[0]+b[2])-max(a[0],b[0])>1.0 and min(a[1]+a[3],b[1]+b[3])-max(a[1],b[1])>1.0
    def cmp(a,b):return (a>b)-(a<b)
    try:
        x,y=parse(saved),parse(current)
        if x[0]!=y[0]:return "layout options"
        if not near(x[1],y[1]) or not near(x[2],y[2]):return "overlay geometry"
        a,b=x[3],y[3]
        if [t[0] for t in a]!=[t[0] for t in b]:return "feed identities/order"
        for i,(t,u) in enumerate(zip(a,b)):
            if t[1]!=u[1] or t[4]!=u[4] or not near(t[2],u[2]):return "feed quality/audio/geometry"
            for j in range(i):
                if (overlap(t[2],a[j][2]) or overlap(u[2],b[j][2])) and cmp(t[3],a[j][3])!=cmp(u[3],b[j][3]):return "overlapping feed stacking order"
        return None
    except (ValueError,IndexError,TypeError):
        return "unrecognized layout signature"

def collection_environment_matches(a,b):
    if not isinstance(a,str) or not isinstance(b,str) or not a or not b:return False
    if a==b:return True
    x,y=a.split(),b.split()
    if "autoBrightness=1" in x and "autoBrightness=1" in y:
        return [v for v in x if not v.startswith("brightness=")]==[v for v in y if not v.startswith("brightness=")]
    return False

def identity(summary):
    begin=[r for r in summary["records"] if r.get("kind")=="BEGIN"]
    if len(begin)!=1 or any(begin[0].get(k) in (None,"") for k in IDENTITY):
        raise ValueError("missing continuation identity")
    if not re.fullmatch(r"[a-f0-9]{64}",begin[0]["apkSha256"]):
        raise ValueError("invalid APK identity")
    return tuple(begin[0][k] for k in IDENTITY)

def verify_saved(row,step):
    duration=row.get("actualDurationMs")
    if row.get("durationSeconds")!=SECONDS[step] or not isinstance(duration,int) or duration<SECONDS[step]*1000-(1000 if step in TRACE_STEPS else 0):
        raise ValueError("saved or reused stage has short or absent duration")
    if not row.get("route"):
        raise ValueError("missing actual route")
    if step in TRACE_STEPS:
        if not row.get("traceFile") or not re.fullmatch(r"[a-f0-9]{64}",row.get("traceSha256") or "") or not 0<(row.get("traceBytes") or 0)<=TRACE_MAX:
            raise ValueError("missing trace export identity")
        if row["traceFile"].endswith(".gz"):
            compressed=row.get("traceCompressedBytes")
            if not isinstance(compressed,int) or not 0<compressed<=TRACE_GZIP_MAX or not re.fullmatch(r"[a-f0-9]{64}",row.get("traceCompressedSha256") or ""):
                raise ValueError("missing compressed trace identity")
    elif not row.get("captureId"):
        raise ValueError("missing timed capture identity")

def audit(summary,prior_summaries=()):
    if summary.get("schema")==3 and summary.get("status")=="BOUNDARY_FAILURE":
        return {"status":"BOUNDARY_FAILURE","qualification":"NOT_RANKED","detail":summary.get("detail")}
    schema=summary.get("schema")
    if schema not in (1,2,3,4):
        raise ValueError("unexpected benchmark schema or inventory")
    role="phone"
    profiles=PHONE_PROFILES
    if schema==4:
        begin_rows=[r for r in summary.get("records",[]) if r.get("kind")=="BEGIN"]
        if len(begin_rows)!=1:
            raise ValueError("missing role-scoped benchmark begin")
        begin_identity=begin_rows[0]
        role=summary.get("deviceRole")
        if role not in ("phone","tv") or begin_identity.get("deviceRole")!=role:
            raise ValueError("missing or mismatched device role")
        if summary.get("profileInventoryVersion")!=PROFILE_INVENTORY_VERSION or \
                begin_identity.get("profileInventoryVersion")!=PROFILE_INVENTORY_VERSION or \
                summary.get("profileRegistryVersion")!=REGISTRY_VERSION or \
                begin_identity.get("profileRegistryVersion")!=REGISTRY_VERSION:
            raise ValueError("profile registry/inventory version mismatch")
        profiles=PHONE_PROFILES if role=="phone" else TV_PROFILES
        actual=summary.get("profiles")
        if not isinstance(actual,list) or actual!=list(profiles) or begin_identity.get("profiles")!=",".join(profiles):
            raise ValueError("profile list does not match the checked role inventory")
        if summary.get("expectedSteps")!=len(profiles)*len(STEPS):
            raise ValueError("role-specific expected step count mismatch")
    elif summary.get("expectedSteps")!=len(PHONE_PROFILES)*len(STEPS):
        raise ValueError("unexpected legacy phone benchmark inventory")
    expected=[(p,s) for p in profiles for s in STEPS]
    if summary.get("probeOnly"):
        return {"runId":summary["runId"],"status":summary["status"],"qualification":"VERIFICATION_ONLY_NOT_RANKED","records":summary["records"]}
    run=summary["runId"];source=summary["sourceSha"]
    modern=summary["schema"]>=2 or "reused" in summary
    outcomes={}
    begin=end=0
    last=-1
    attempted=0
    preflight=False
    preflight_seen=False
    prior_by_id={}
    for p in prior_summaries:
        if p["runId"]==run or p["runId"] in prior_by_id:
            raise ValueError("duplicate/self continuation origin")
        prior_by_id[p["runId"]]=p
    checked=set()
    unresolved=0
    for row in summary["records"]:
        if row.get("runId")!=run or row.get("sourceSha")!=source:
            raise ValueError("mixed run or source")
        kind=row["kind"]
        if kind=="BEGIN":
            if begin or outcomes or end:raise ValueError("misordered run begin")
            begin+=1
        elif kind=="END":
            if not begin or end:raise ValueError("misordered run end")
            end+=1
            if modern and any(row.get(k)!=summary.get(k) for k in ("status","attempted","saved","reused","failedOrSkipped")):
                raise ValueError("run counter mismatch")
        elif kind=="PREFLIGHT":
            if not begin or end or preflight_seen:raise ValueError("misordered preflight")
            preflight_seen=True
            preflight=row.get("passed") is True
        elif kind in ("STEP_END","PROFILE_SKIPPED","STEP_REUSED"):
            if not begin or end:raise ValueError("stage outside run")
            if kind=="STEP_END":attempted+=1
            profile=row["profile"]
            keys=[(profile,s) for s in STEPS] if kind=="PROFILE_SKIPPED" else [(profile,row["step"])]
            for key in keys:
                if key not in expected or key in outcomes or expected.index(key)<=last:
                    raise ValueError("unexpected, duplicate or out-of-order stage")
                last=expected.index(key)
                out=dict(row,step=key[1],saved=row.get("saved") is True,reused=kind=="STEP_REUSED")
                if modern and (out["saved"] or out["reused"]):
                    if not preflight and not (summary["schema"]==3 and preflight_seen and row.get("captureVerified") is True):raise ValueError("saved stage without passing preflight or independent capture verification")
                    identity(summary)
                    verify_saved(row,key[1])
                if out["reused"]:
                    if out["saved"] or row.get("qualification")!="REUSED_NOT_RANKED" or not row.get("priorRunId") or row["priorRunId"]==run:
                        raise ValueError("invalid continuation reference")
                    if summary["schema"]==3:
                        origin=row.get("origin") or {}
                        original=row.get("originRecord") or {}
                        current=next(r for r in summary["records"] if r.get("kind")=="BEGIN")
                        keys=("deviceFingerprint","workloadKey")
                        if any(not current.get(k) or current[k]!=origin.get(k) for k in keys) or not collection_environment_matches(current.get("environment"),origin.get("environment")) or not current.get("layout") or not origin.get("layout") or layout_difference(origin["layout"],current["layout"]) is not None:
                            raise ValueError("continuation workload mismatch")
                        if not re.fullmatch(r"[a-f0-9]{64}",origin.get("apkSha256","")) or original.get("sourceSha")!=origin.get("sourceSha"):
                            raise ValueError("missing original source or APK")
                        if origin.get("runId")!=row["priorRunId"] or original.get("runId")!=row["priorRunId"] or original.get("uptimeMs")!=row.get("priorUptimeMs") or original.get("kind")!="STEP_END" or original.get("saved") is not True or (original.get("profile"),original.get("step"))!=key:
                            raise ValueError("invalid original checkpoint")
                        if any(original.get(k)!=row.get(k) for k in ORIGIN_FIELDS+("measurementKey","startPositionMs")) or not row.get("measurementKey") or not 3600000<=row.get("startPositionMs",0)<=3635000:
                            raise ValueError("changed original checkpoint")
                        # The original raw logs and trace must still be audited; embedded
                        # checkpoint is not independent evidence or a new trial.
                        proofs=row.get("originLogProofs")
                        if not isinstance(proofs,list) or not proofs or any(not isinstance(p.get("bytes"),int) or not 0<p["bytes"]<=6*1024*1024 or not re.fullmatch(r"[0-9a-f]{64}",p.get("sha256","")) for p in proofs):
                            raise ValueError("missing original log proofs")
                        unresolved+=1
                        out["originVerified"]=False
                        outcomes[key]=out
                        continue
                    prior=prior_by_id.get(row["priorRunId"])
                    if prior is None:
                        unresolved+=1
                        out["originVerified"]=False
                    else:
                        # Do not trust a prior inventory's counters or a copied
                        # record. Find its original successful stage and identity.
                        if prior["runId"] not in checked:
                            if prior.get("schema")!=2:raise ValueError("legacy origin cannot be reused")
                            audit(prior)
                            checked.add(prior["runId"])
                        if identity(prior)!=identity(summary):
                            raise ValueError("continuation workload or provenance mismatch")
                        matches=[r for r in prior["records"] if r.get("kind")=="STEP_END"
                                 and r.get("profile")==key[0] and r.get("step")==key[1] and r.get("saved") is True
                                 and r.get("uptimeMs")==row.get("priorUptimeMs")]
                        if len(matches)!=1 or any(matches[0].get(k)!=row.get(k) for k in ORIGIN_FIELDS):
                            raise ValueError("missing or changed original stage")
                        out["originVerified"]=True
                outcomes[key]=out
    if begin!=1 or end!=1:
        raise ValueError("missing run boundaries")
    if summary["status"] in ("COMPLETED","COMPLETED_WITH_FAILURES") and set(outcomes)!=set(expected):
        raise ValueError("completed run missing stages")
    collected_unqualified=sum(x.get("collected") is True and not x["saved"] and not x["reused"] for x in outcomes.values())
    saved=sum(x["saved"] for x in outcomes.values())
    reused=sum(x["reused"] for x in outcomes.values())
    failed=len(outcomes)-saved-reused
    if saved!=summary["saved"] or reused!=summary.get("reused",0):
        raise ValueError("saved/reused stage count mismatch")
    if modern and (attempted!=summary.get("attempted") or failed!=summary.get("failedOrSkipped")):
        raise ValueError("attempted/failed stage count mismatch")
    return {"runId":run,"status":summary["status"],"deviceRole":role,"profiles":list(profiles),"expected":len(expected),"saved":saved,"reused":reused,
            "unverifiedReused":unresolved,"collectedUnqualified":collected_unqualified,"failedOrSkipped":failed,"unrecorded":len(expected)-len(outcomes),
            "qualification":"INVENTORY_ONLY; verify raw windows, original trace files, log seals and matched workload separately",
            "stages":[outcomes.get(k,dict(profile=k[0],step=k[1],saved=False,detail="UNRECORDED")) for k in expected]}

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("summary",type=Path)
    p.add_argument("--prior",type=Path,action="append",default=[])
    args=p.parse_args()
    print(json.dumps(audit(json.loads(args.summary.read_text()),[json.loads(x.read_text()) for x in args.prior]),indent=2))
