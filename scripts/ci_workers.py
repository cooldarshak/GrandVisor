"""Duration-balanced emulator workers. Keep logical shard IDs and raw evidence."""
import collections
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import emulator_shards as g0
import rust_feed_benchmark as rust

G0_WORKERS_PER_PROFILE = 10
CRITICAL_MODES=g0.CRITICAL_MODES

def weight(kind, row):
    if kind == "rust":
        return 15 + sum(720 if c["runKind"] == "endurance" else (rust.phase_ms(row,c)*2/1000+35)
                        for c in rust.cases(row))
    mode = row["mode"]
    if mode == "minified": return 300
    if mode == "route-soak": return 750
    if mode == "route-smoke": return 150
    if mode in ("integration", "tls-only"): return 480
    if mode == "cadence50-release": return 45 + 30 * len(g0.expected_trials(mode))
    if mode.startswith("smoke25"): return 45 + 8 * len(g0.expected_trials(mode))
    return 45 + 90 * len(g0.expected_trials(mode))

def logical(kind, layout, proof, tier="exhaustive"):
    if kind=="rust":return rust.matrix(tier)["include"]
    if kind not in ("g0","g0critical","g0soak","g0perf","g0releaseperf","g0releasesoak"):raise ValueError(kind)
    rows=g0.matrix(layout,proof)["include"]
    if kind=="g0critical":return [r for r in rows if r["mode"] in CRITICAL_MODES and r["mode"]!="route-soak"]
    if kind=="g0soak":return [r for r in rows if r["mode"]=="route-soak"]
    if kind=="g0releasesoak":
        if layout!="parallel" or not proof:raise ValueError("release ownership requires parallel proof layout")
        return [dict(r,mode="route-smoke",artifact_id=r["profile_id"]+"-route-smoke") for r in rows if r["mode"]=="route-soak"]
    if kind=="g0perf":return [r for r in rows if r["mode"] not in CRITICAL_MODES]
    # Routine publication: old smoke and cadence regression on both devices.
    # The full renderer research inventory remains unchanged in g0perf.
    if kind=="g0releaseperf":
        if layout!="parallel" or not proof:raise ValueError("release gate requires parallel proof layout")
        return [dict(r,mode=m,artifact_id=r["profile_id"]+"-"+m)
                for r in rows if r["mode"] in ("smoke25","cadence50")
                for m in (("smoke25-both","smoke25-map","smoke25-tower-off") if r["mode"]=="smoke25" else ("cadence50-release",))]
    return rows

def row_id(kind, row):
    return row["id"] if kind == "rust" else row["artifact_id"]

def historical_weights(tier):
    def read(path):
        try:
            d=json.loads(Path(path).read_text())
            if d.get("schema")!=1 or d.get("tier")!=tier:return {}
            return {k:float(v) for k,v in d["seconds"].items() if isinstance(v,(int,float)) and not isinstance(v,bool) and math.isfinite(v) and 1<=v<=18000}
        except (OSError,ValueError,KeyError,TypeError):return {}
    # B1015 passed shard wall times are scheduling hints, not evidence.
    # Fresh cache observations override the checked-in seed; missing jobs
    # still receive conservative formula weights.
    weights=read(Path(__file__).with_name("ci_rust_timing_seed.json"))
    path=os.environ.get("PITWALL_CI_TIMING_PATH")
    if path:weights.update(read(path))
    return weights

def lpt_bins(rows, count, estimate, kind):
    bins=[{"rows":[],"seconds":0} for _ in range(count)]
    for row in sorted(rows,key=lambda r:(-estimate(r),row_id(kind,r))):
        slot=min(bins,key=lambda b:b["seconds"])
        slot["rows"].append(row);slot["seconds"]+=estimate(row)
    return bins


def profile_worker_counts(rows, estimate, kind, slots=20):
    groups={p:[r for r in rows if r["profile_id"]==p] for p in sorted({r["profile_id"] for r in rows})}
    if len(groups)!=2:return {p:min(G0_WORKERS_PER_PROFILE,len(g)) for p,g in groups.items()}
    p,q=groups; total=min(slots,len(groups[p])+len(groups[q]))
    candidates=[]
    for n in range(max(1,total-len(groups[q])),min(len(groups[p]),total-1)+1):
        m=total-n
        bins=lpt_bins(groups[p],n,estimate,kind)+lpt_bins(groups[q],m,estimate,kind)
        loads=[b["seconds"] for b in bins]
        candidates.append((max(loads),sum(x*x for x in loads),abs(n-m),n,m))
    _,_,_,n,m=min(candidates)
    return {p:n,q:m}


def plan(kind, layout="parallel", proof=True, tier="exhaustive"):
    rows = logical(kind, layout, proof,tier)
    history=historical_weights(tier) if kind=="rust" else json.loads(Path(__file__).with_name("ci_g0_timing_seed.json").read_text())["seconds"]
    def estimate(row):
        base=weight(kind,row)
        old=history.get(row_id(kind,row))
        return (max(base*.5,old*1.15) if kind=="rust" else old*1.08) if old is not None else base
    balanced=(kind=="g0perf" or (kind=="rust" and tier=="focused"))
    packable=[r for r in rows if kind=="rust" or r["mode"]!="full"]
    counts=profile_worker_counts(packable,estimate,kind) if balanced else {}
    workers = []
    for profile in dict.fromkeys(r["profile_id"] for r in rows):
        group = [r for r in rows if r["profile_id"] == profile]
        # Keep full diagnostic runs independent of split proof jobs.
        full = [r for r in group if kind != "rust" and r["mode"] == "full"]
        group = [r for r in group if r not in full]
        # Pack by a wall-clock target, not a fixed worker count. Existing
        # indivisible exhaustive shards may exceed the target; report that.
        cap=900 if kind=="rust" and tier in ("focused","quick") else 1200 if kind=="rust" else 1080
        bins=[]
        ordered=sorted(group,key=lambda r:(-estimate(r),row_id(kind,r)))
        if kind=="rust" and tier=="repair":
            # Keep the TV sequence intact to reproduce cumulative emulator loss.
            # Separate phone guest; neither group becomes research evidence.
            bins=[{"rows":group,"seconds":sum(estimate(r) for r in group)}]
        elif (kind=="g0perf" or (kind=="rust" and tier=="focused")) and group:
            # Two profiles share the 20 standard slots. LPT balances the actual
            # measured (or forecast Rust) shard times instead of a long tail.
            bins=lpt_bins(group,counts[profile],estimate,kind)
        else:
            for row in ordered:
                seconds=estimate(row)
                compatible=[b for b in bins if b["seconds"]+seconds<=cap]
                if kind in ("g0critical","g0soak","g0releaseperf","g0releasesoak"):compatible=[]
                slot=max(compatible,key=lambda b:b["seconds"]) if compatible else None
                if slot is None:
                    slot={"rows":[],"seconds":0};bins.append(slot)
                slot["rows"].append(row);slot["seconds"]+=seconds
        bins.extend({"rows":[r],"seconds":weight(kind,r)} for r in full)
        for i,b in enumerate(bins):
            first=b["rows"][0]
            workers.append(dict(id=f"{profile}-{kind}-w{i+1:02}",profile_id=profile,
                **{k:first[k] for k in ("api","target","arch","device","ram")},
                logical_ids=[row_id(kind,r) for r in b["rows"]],
                estimated_seconds=b["seconds"]))
    workers.sort(key=lambda r:(-r["estimated_seconds"],r["id"]))
    expected=collections.Counter(row_id(kind,r) for r in rows)
    actual=collections.Counter(x for w in workers for x in w["logical_ids"])
    if expected!=actual or any(n!=1 for n in actual.values()):
        raise ValueError("worker plan lost or duplicated a logical shard")
    if len(workers)>256:raise ValueError("Actions matrix exceeds 256 jobs")
    if any(w["estimated_seconds"]>5*3600 for w in workers):
        raise ValueError("worker estimate exceeds 5h safety budget")
    return {"include":workers}

def run_g0(row,dest,source,bundle,proof,index):
    # Retain signed upgrade proof, with clean packages for every logical shard.
    if index:
        for pkg in ("app.grandvisor.test","app.grandvisor"):
            rust.adb("shell","am","force-stop",pkg,check=False)
            if "package:" in rust.adb("shell","pm","path",pkg,check=False):
                if rust.adb("uninstall",pkg,timeout=120)!="Success":
                    raise RuntimeError("package reset failed: "+pkg)
    env=dict(os.environ,RUNNER_TEMP=str(dest),PITWALL_GATE_LEDGER=str(dest/"pitwall-gate-ledger.txt"),
        PITWALL_TEST_PROFILE=row["profile_id"],PITWALL_MINIFIED_NATIVE_PROOF=str(int(proof)))
    ok=subprocess.run(["bash","scripts/run_rendernode_instrumentation.sh",row["mode"]],env=env).returncode==0
    if ok: g0.seal(dest,row["profile_id"],row["mode"],proof,source,bundle)
    return ok

def run_rust(row,dest,source,bundle,prepared):
    return rust.run_job(row,dest,source,bundle,prepared=prepared,reset_packages=True)

def run(kind, worker, output, source, bundle, layout, proof,tier="exhaustive"):
    output=Path(output).resolve()
    output.mkdir(parents=True,exist_ok=True)
    bundle=str(Path(bundle).resolve())
    rows={row_id(kind,r):r for r in logical(kind,layout,proof,tier)}
    explicit=os.environ.get("PITWALL_WORKER_LOGICAL_IDS")
    if explicit:
        ids=json.loads(explicit)
        if not isinstance(ids,list) or not ids or len(ids)!=len(set(ids)) or any(key not in rows or not worker.startswith(rows[key]["profile_id"]+"-") for key in ids):raise ValueError("invalid worker inventory")
        selected={"logical_ids":ids}
    else:
        selected=next(w for w in plan(kind,layout,proof,tier)["include"] if w["id"]==worker)
    failures=[]
    start=time.monotonic()
    prepared=False
    timings={}
    for index,key in enumerate(selected["logical_ids"]):
        row=rows[key]
        name=("rust-feed-"+key if kind=="rust" else f'g0-instrumentation-api-{row["api"]}-{key}')
        dest=output/name
        dest.mkdir(exist_ok=(kind=="rust"))
        shard_started=time.monotonic()
        print(f"WORKER {worker} START {key}",flush=True)
        abort=False
        try:
            if kind=="rust":
                ok=run_rust(row,dest,source,bundle,prepared)
                prepared=(dest/"shard.json").is_file()
            else:
                ok=run_g0(row,dest,source,bundle,proof,index)
            if not ok: failures.append(key)
        except Exception as exc:
            (dest/"worker-error.txt").write_text(str(exc)+"\n")
            failures.append(key)
            if kind=="rust":
                prepared=False
                abort=isinstance(exc,rust.EmulatorRecoveryExhausted)
        timings[key]=round(time.monotonic()-shard_started,3)
        print(f"WORKER {worker} END {key} failed={key in failures} elapsed={timings[key]}",flush=True)
        (output/"worker-progress.json").write_text(json.dumps(dict(worker=worker,source=source,
             planned=selected["logical_ids"],attempted=index+1,failed=failures,shard_seconds=timings,
             elapsed_seconds=round(time.monotonic()-start)))+"\n")
        if abort:
            print(f"WORKER {worker} STOP: emulator recovery exhausted; remaining planned shards are unattempted",flush=True)
            break
    return not failures

def flatten(root):
    """Restore original artifact layout, rejecting duplicate logical IDs."""
    root=Path(root)
    measurements={}
    for worker in sorted(root.glob("*-worker-*")):
        if not worker.is_dir(): continue
        progress=worker/"worker-progress.json"
        if progress.is_file():measurements[worker.name]=json.loads(progress.read_text())
        for shard in sorted(worker.iterdir()):
            if not shard.is_dir(): continue
            if not re.fullmatch(r"(?:g0-instrumentation-api-|rust-feed-)[A-Za-z0-9_-]+",shard.name):
                raise ValueError("unexpected worker artifact path "+str(shard))
            dest=root/shard.name
            if dest.exists(): raise ValueError("duplicate logical shard "+shard.name)
            shard.rename(dest)
    if measurements:(root/"worker-timing-inventory.json").write_text(json.dumps(measurements,indent=2)+"\n")

def timing_history(root, out, tier):
    raw=json.loads((Path(root)/"worker-timing-inventory.json").read_text())
    expected={j["id"] for j in rust.matrix(tier)["include"]}
    seconds={}
    sources=set()
    for progress in raw.values():
        sources.add(progress["source"])
        if progress["failed"] or progress["attempted"]!=len(progress["planned"]):
            raise ValueError("incomplete worker timings")
        for k,v in progress["shard_seconds"].items():
            if k in seconds or k not in expected or not math.isfinite(v) or not 1<=v<=18000:
                raise ValueError("invalid timing")
            seconds[k]=v
    if set(seconds)!=expected or len(sources)!=1:raise ValueError("incomplete timing inventory")
    Path(out).write_text(json.dumps(dict(schema=1,tier=tier,seconds=seconds)))

def partial_timing_history(root, summary_path, out, tier, source):
    """Scheduling hints only; a failed research run remains failed.
    Accept only complete, successfully re-parsed individual shards from
    the exact report source, and never include missing/failed durations.
    """
    if tier=="repair":raise ValueError("repair timings are not full research history")
    root=Path(root)
    summary=json.loads(Path(summary_path).read_text())
    if summary["source"]!=source or summary["research_tier"]!=tier:
        raise ValueError("wrong timing evidence source/tier")
    expected={j["id"]:j for j in rust.matrix(tier)["include"]}
    accepted={}
    for row in summary["results"]:
        jid=row["job"]["id"]
        if jid not in expected or row["job"]!=expected[jid]:
            raise ValueError("unexpected timing evidence job")
        accepted.setdefault(jid,[]).append(row)
    eligible={jid for jid,rows in accepted.items()
              if all(r["status"]=="PASS" for r in rows)
              and [r["case"] for r in rows]==rust.cases(expected[jid])}
    raw=json.loads((root/"worker-timing-inventory.json").read_text())
    seconds={};planned=set()
    for progress in raw.values():
        ids=progress["planned"]
        if progress["source"]!=source or len(ids)!=len(set(ids)) or planned.intersection(ids) or not set(ids)<=set(expected):
            raise ValueError("wrong timing worker inventory")
        planned.update(ids)
        attempted=progress["attempted"]
        timings=progress["shard_seconds"]
        if not 0<=attempted<=len(ids) or set(timings)!=set(ids[:attempted]) or not set(progress["failed"])<=set(timings):
            raise ValueError("wrong timing attempt inventory")
        for jid,v in timings.items():
            if jid not in eligible or jid in progress["failed"]:continue
            if not isinstance(v,(int,float)) or isinstance(v,bool) or not math.isfinite(v) or not 1<=v<=18000:
                raise ValueError("invalid timing")
            seconds[jid]=v
    if not seconds:raise ValueError("no eligible scheduling timings")
    Path(out).write_text(json.dumps(dict(schema=1,tier=tier,seconds=seconds,source=source,qualification="SCHEDULING_ONLY_PARTIAL_ALLOWED")))
    print(f"Retained {len(seconds)}/{len(expected)} verified scheduling weights")


def main():
    action,*args=sys.argv[1:]
    if action=="plan":
        kind,layout,proof,*tier=args
        print(json.dumps(plan(kind,layout,proof=="1",*(tier or ["exhaustive"])),separators=(",",":")))
    elif action=="run":
        kind,worker,out,source,bundle,layout,proof,*tier=args
        sys.exit(0 if run(kind,worker,out,source,bundle,layout,proof=="1",*(tier or ["exhaustive"])) else 1)
    elif action=="estimate":
        tier=args[0];workers=plan("rust",tier=tier)["include"];rows=logical("rust","parallel",True,tier)
        print(f"Research tier: {tier}; {sum(len(rust.cases(r)) for r in rows)} cases; {len(workers)} workers; longest estimated workload {max(w['estimated_seconds'] for w in workers)/60:.1f} min; aggregate estimated runner hours {sum(w['estimated_seconds'] for w in workers)/3600:.1f}. Not a wall-clock guarantee.")
    elif action=="flatten": flatten(args[0])
    elif action=="timing-history":timing_history(*args)
    elif action=="partial-timing-history":partial_timing_history(*args)
    else: raise ValueError(action)
if __name__=="__main__":main()
