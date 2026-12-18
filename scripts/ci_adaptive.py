"""Escalate matched, active screening candidates to full-duration paired trials."""
import json,sys,math
from pathlib import Path
import rust_feed_benchmark as rust

def validate_summary(summary,source,tier,jobs):
    rust.require(summary["source"]==source and summary["research_tier"]==tier,"wrong evidence source or tier")
    planned={(j["id"],c["id"]):(j,c) for j in jobs for c in rust.cases(j)}
    rust.require(not summary["errors"] and summary["counts"].get("PASS")==len(planned)==summary["planned_cases"],"incomplete screen or repeat")
    rust.require(summary["bundle"] and summary["apks"],"unsealed screen identity")
    observed=set()
    for row in summary["results"]:
        ident=(row["job"]["id"],row["case"]["id"])
        rust.require(ident in planned and ident not in observed and planned[ident]==(row["job"],row["case"]) and row["status"]=="PASS","wrong summary inventory")
        observed.add(ident)
    rust.require(observed==set(planned),"missing summary inventory")

ACTIVE_STATES = {"ACTIVE_REFERENCE", "ACTIVE_COMBINATION"}

def active(row):
    return row.get("activation") in ACTIVE_STATES

def vector(row):
    m=row["metrics"]
    a=tuple(float(m[k]) for k in ("submitted_1x_per_s","submitted_15x_per_s","peak_pss_mib","cpu_core_pct"))
    rust.require(all(math.isfinite(v) and v>=0 for v in a),"invalid screening metric")
    rust.require(min(a[:3])>0,"missing throughput or PSS")
    return a

def relative(row,control):
    a,n=vector(row),vector(control)
    pace=min(a[0]/n[0],a[1]/n[1])
    memory=a[2]/n[2]
    cpu=a[3]/max(.001,n[3])
    # Use correlated video gap evidence when available; never substitute a
    # missing measurement with zero or treat window FPS as physical FPS.
    gaps=[]
    for speed in ("1x","15x"):
        key="flowMaxGapNs"+speed
        x=row["metrics"].get(key);y=control["metrics"].get(key)
        try:
            a_gap,n_gap=float(x),float(y)
        except (TypeError,ValueError):continue
        if math.isfinite(a_gap) and math.isfinite(n_gap) and a_gap>0 and n_gap>0:
            gaps.append(a_gap/n_gap)
    gap=max(gaps) if len(gaps)==2 else None
    smooth=pace if gap is None else min(pace,1/max(.001,gap))
    return dict(variant=row["case"]["variant"],shard=row["job"]["id"],
                throughput_ratio=pace,peak_pss_ratio=memory,cpu_ratio=cpu,
                max_gap_ratio=gap,smoothness_proxy=smooth,
                score=pace-.5*memory-.25*cpu,
                publication_qualification=rust.publication_label(row,control))

def contenders(rows,control_name,focused):
    # Each candidate must have its OWN matched control in the same shard,
    # never borrow a control from another emulator worker or map style.
    by_shard={}
    for row in rows:by_shard.setdefault(row["job"]["id"],[]).append(row)
    matched=[];unmatched=[]
    for shard,items in by_shard.items():
        if items[0]["job"].get("control_variant",control_name)!=control_name:
            continue # EDGE and PIT are separately reported, not TRACK contenders.
        control=next((r for r in items if r["case"]["variant"]==control_name),None)
        for row in items:
            name=row["case"]["variant"]
            if name==control_name or rust.VARIANTS[name].get("map","TRACK")!=rust.VARIANTS[control_name].get("map","TRACK"):continue
            if control is None or row["fixtureSha256"]!=control["fixtureSha256"]:
                unmatched.append(dict(variant=name,shard=shard,reason="MISSING_MATCHED_ACTIVE_CONTROL"))
                continue
            if rust.publication_label(row)!=rust.publication_label(control):
                unmatched.append(dict(variant=name,shard=shard,reason="DIFFERENT_LIVE_VS_BUFFERED_PUBLICATION_MODE"))
                continue
            matched.append(relative(row,control))
    if not matched:return [],matched,unmatched
    def rank(r):return (r["score"],r["variant"])
    primary=max(matched,key=rank)
    picks=[primary]
    if focused:
        # Separate memory and playback priorities. Retest a meaningful
        # alternate or a close result rather than selecting a single noisy
        # 10-second screen winner. Keep all other measurements in the report.
        memory=min(matched,key=lambda r:(r["peak_pss_ratio"],-r["smoothness_proxy"],r["variant"]))
        smooth=max(matched,key=lambda r:(r["smoothness_proxy"],-r["peak_pss_ratio"],r["variant"]))
        for alternate in (memory,smooth):
            if alternate["variant"] not in {r["variant"] for r in picks} and (
                alternate["peak_pss_ratio"]<primary["peak_pss_ratio"]-.02 or
                alternate["smoothness_proxy"]>primary["smoothness_proxy"]+.02):
                picks.append(alternate)
        if len(picks)==1:
            remaining=[r for r in matched if r["variant"]!=primary["variant"] and primary["score"]-r["score"]<=.05]
            if remaining:picks.append(max(remaining,key=rank))
    return picks,matched,unmatched

def select(summary,source):
    tier=summary["research_tier"];focused=tier=="focused"
    rust.require(tier in ("focused","quick","screen"),"wrong screening tier")
    validate_summary(summary,source,tier,rust.matrix(tier)["include"])
    groups={}
    for row in summary["results"]:
        j=row["job"]
        if j["kind"]!="screen" or j["scope"]=="OFF" or j["feeds"] not in (1,4,8):continue
        if row["status"]!="PASS" or not active(row):continue
        k=(j["profile_id"],j["fps"],j["feeds"],j["scope"])
        groups.setdefault(k,[]).append(row)
    jobs=[];decisions=[]
    control_name="compose" if focused else "native"
    for base in rust.matrix()["include"]:
        if base["kind"]!="repeat":continue
        if focused and not (
            (base["fps"]==50 and (base["scope"]=="BOTH" or base["feeds"]==8))
            or (base["fps"]==25 and base["feeds"]==8 and base["scope"]=="BOTH")
        ):continue
        k=(base["profile_id"],base["fps"],base["feeds"],base["scope"])
        eligible=groups.get(k,[])
        control=next((r for r in eligible if r["case"]["variant"]==control_name and not r["job"].get("focused_extra")),None)
        if control is None:
            raise ValueError("No active "+control_name+" control for required adaptive group "+str(k))
        picks,matched,unmatched=contenders(eligible,control_name,focused)
        if not picks:
            jobs.append(dict(base,tier="adaptive",control_variant=control_name,selected_variant=None))
            decisions.append(dict(group=k,control=control_name,reason="CONTROL_ONLY_NO_MATCHED_ACTIVE_CANDIDATE",unmatched=unmatched));continue
        for index,pick in enumerate(picks):
            v=pick["variant"]
            j=dict(base,tier="adaptive",control_variant=control_name,selected_variant=v)
            if index:j["id"]+=f"-alternate{index}"
            jobs.append(j)
        decisions.append(dict(group=k,control=control_name,candidate=picks[0]["variant"],
                              candidates=picks,matched=matched,unmatched=unmatched,
                              unresolved=[r["variant"] for r in matched if r not in picks],
                              score=picks[0]["score"],reason="FULL_DURATION_REPEAT_REQUIRED"))
    probes=[]
    if focused:
        # A screen win at SD does not establish a high-resolution win.
        # Existing native/engine quality screens are short, so all selected
        # BOTH contenders at 4/8 feeds get matched full-duration quality probes.
        lookup={(j["profile_id"],j["fps"],j["feeds"],j["scope"]):j for j in rust.matrix("focused")["include"]
                if j["kind"]=="screen" and not j.get("focused_extra")}
        for j in list(jobs):
            name=j.get("selected_variant")
            if not name or j["fps"]!=50 or j["scope"]!="BOTH" or j["feeds"] not in (4,8):continue
            qualities=("hd704","fhd1088") if j["feeds"]==4 else ("hd704",)
            for quality in qualities:
                # Same source/count/scope, different renderer only.
                probe=dict(j,id=j["id"]+"-"+quality,quality=quality,kind="quality")
                probes.append(probe)
            # Native and engine already have every 50fps feed count. For a
            # different experimental winner test the adjacent intermediate load.
            if name not in ("native","engine"):
                n=2 if j["feeds"]==4 else 6
                base=lookup[(j["profile_id"],50,n,"BOTH")]
                probes.append(dict(base,id=j["id"]+f"-bridge{n}",kind="quality",tier="adaptive",
                                   control_variant=control_name,selected_variant=name))
        rust.require(len({j["id"] for j in jobs+probes})==len(jobs+probes)<=256,"invalid adaptive inventory")
        jobs.extend(probes)
    return dict(schema=1,source=source,bundle=summary["bundle"],apks=summary["apks"],jobs=jobs,decisions=decisions,screening_tier=tier,
                expansion_probes=[j["id"] for j in probes])

def select_endurance(summary,repeat_selection,source):
    rust.require(repeat_selection["source"]==source and repeat_selection["bundle"]==summary["bundle"] and repeat_selection["apks"]==summary["apks"],"repeat identity mismatch")
    validate_summary(summary,source,"adaptive",repeat_selection["jobs"])
    focused=repeat_selection.get("screening_tier")=="focused"
    valid={}
    selected={(j["id"],j.get("selected_variant")):j for j in repeat_selection["jobs"]}
    for row in summary["repeat_statistics"]:
        group=row["group"]
        if row["complete_six_blocks"] and row["blocks"]==6:
            if focused:
                j=selected.get((row.get("shard"),row["variant"]))
                rust.require(j is not None and tuple(group)==(j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],j["kind"]),"wrong repeat qualification identity")
                actual=[r for r in summary["results"] if r["job"]["id"]==j["id"]]
                for block in range(1,7):
                    pair=[r for r in actual if r["case"]["block"]==block and active(r)]
                    rust.require(len(pair)==2 and {r["case"]["variant"] for r in pair}=={j["control_variant"],j["selected_variant"]}
                        and pair[0].get("fixtureSha256") and pair[0]["fixtureSha256"]==pair[1].get("fixtureSha256"),
                        "repeat aggregate disagrees with active matched block evidence")
            k=(group[0],group[2],group[3],group[4])
            valid.setdefault(k,[]).append(row["variant"])
    jobs=[];decisions=[]
    for base in rust.matrix()["include"]:
        if base["kind"]!="endurance":continue
        if focused and base["fps"]==25 and base["scope"]!="BOTH":continue
        k=(base["profile_id"],base["fps"],base["feeds"],base["scope"])
        variants=sorted(set(valid.get(k,[]))) or [None]
        control_name="compose" if focused else "native"
        for index,variant in enumerate(variants):
            j=dict(base,tier="adaptive",control_variant=control_name,selected_variant=variant)
            if index:j["id"]+=f"-alternate{index}"
            jobs.append(j)
            decisions.append(dict(group=k,control="off" if base["scope"]=="OFF" else control_name,candidate=variant,reason="VIDEO_ONLY_CONTROL" if base["scope"]=="OFF" else "SIX_ACTIVE_PAIRS" if variant else "CONTROL_ONLY_NO_FULLY_ACTIVE_REPEAT"))
    return dict(schema=1,source=source,bundle=summary["bundle"],apks=summary["apks"],jobs=jobs,decisions=decisions,screening_tier=repeat_selection.get("screening_tier"))

def exact_json(value):
    return json.dumps(value,sort_keys=True,separators=(",",":"))

def decision_evidence(screen,repeats,repeat_plan,endurance,endurance_plan,source):
    """Evidence, not a promotion gate: no automatic hardware winner."""
    rust.require(screen["research_tier"]=="focused","wrong decision tier")
    rust.require(exact_json(select(screen,source))==exact_json(repeat_plan),"adaptive plan mismatch")
    rust.require(exact_json(select_endurance(repeats,repeat_plan,source))==exact_json(endurance_plan),"endurance plan mismatch")
    validate_summary(endurance,source,"adaptive",endurance_plan["jobs"])
    rust.require(all(x["bundle"]==screen["bundle"] and x["apks"]==screen["apks"] for x in (repeats,endurance,repeat_plan,endurance_plan)),"decision APK identity mismatch")
    def group(job):
        return (job["profile_id"],job["quality"],job["fps"],job["feeds"],job["scope"])
    def pairs(summary,job):
        rows=[r for r in summary["results"] if r["job"]["id"]==job["id"]]
        pairs=[]
        for r in rows:
            if r["case"]["variant"]!=job.get("selected_variant") or not active(r):continue
            control=next((c for c in rows if c["case"]["block"]==r["case"]["block"] and c["case"]["variant"]==job["control_variant"]),None)
            if control is not None and active(control) and r.get("fixtureSha256")==control.get("fixtureSha256"):
                pair=relative(r,control)
                for k in ("sampled_pss_growth_mib","retired_pss_delta_mib","bufferingMs","droppedEvents","gcMs"):
                    if k in r["metrics"] and k in control["metrics"]:
                        pair[k+"_delta"]=float(r["metrics"][k])-float(control["metrics"][k])
                pair["block"]=r["case"]["block"]
                pairs.append(pair)
        return pairs
    import statistics
    def review(pairs,required):
        if len(pairs)!=required:return ["INCOMPLETE_ACTIVE_MATCHED_EVIDENCE"]
        flags=[]
        if any(p.get("publication_qualification")==rust.BUFFERED_1X for p in pairs):
            flags.append("BUFFERED_1X_LIVE_STITCHING_NOT_MEASURED")
        # Explicit exploratory tolerances, not user-approved device SLA.
        if statistics.median(x["throughput_ratio"] for x in pairs)<.95:flags.append("PLAYBACK_THROUGHPUT_REGRESSION")
        if statistics.median(x["peak_pss_ratio"] for x in pairs)>1.05:flags.append("PEAK_PSS_REGRESSION")
        gaps=[x["max_gap_ratio"] for x in pairs if x["max_gap_ratio"] is not None]
        if len(gaps)!=required:flags.append("VIDEO_GAP_EVIDENCE_UNAVAILABLE")
        elif statistics.median(gaps)>1.10:flags.append("VIDEO_GAP_REGRESSION")
        for k,limit in (("sampled_pss_growth_mib_delta",10),("retired_pss_delta_mib_delta",10),("bufferingMs_delta",250)):
            vals=[x[k] for x in pairs if k in x]
            if len(vals)!=required or not all(math.isfinite(v) for v in vals):flags.append(k.upper()+"_UNAVAILABLE")
            elif statistics.median(vals)>limit:flags.append(k.upper()+"_REGRESSION")
        if required>1:
            for k in ("throughput_ratio","peak_pss_ratio","smoothness_proxy"):
                values=[x[k] for x in pairs]
                if max(values)-min(values)>.10:flags.append(k.upper()+"_HIGH_VARIABILITY")
        return flags
    candidates=[]
    for j in repeat_plan["jobs"]:
        name=j.get("selected_variant")
        if j["kind"]!="repeat" or name is None:continue
        rp=pairs(repeats,j);flags=review(rp,6)
        probes=[]
        for q in repeat_plan["jobs"]:
            if q["kind"]!="quality" or not q["id"].startswith(j["id"]+"-") or q.get("selected_variant")!=name:continue
            # An alternate's ID starts with the primary's ID: match exact
            # generated suffix and candidate, never conflate their evidence.
            if q["id"].removeprefix(j["id"]+"-") not in ("hd704","fhd1088","bridge2","bridge6"):continue
            qp=pairs(repeats,q);issues=review(qp,1)
            probes.append(dict(workload=group(q),pairs=qp,issues=issues))
            if issues:flags.append("CROSS_WORKLOAD_REVIEW_REQUIRED")
        sustained=[]
        for q in endurance_plan["jobs"]:
            if group(q)[:5]==group(j)[:5] and q.get("selected_variant")==name:
                ep=pairs(endurance,q);issues=review(ep,1)
                sustained.append(dict(workload=group(q),pairs=ep,issues=issues))
                if issues:flags.append("ENDURANCE_REVIEW_REQUIRED")
        if not sustained:flags.append("MATCHED_ENDURANCE_NOT_EXECUTED_FOR_THIS_WORKLOAD")
        candidates.append(dict(workload=group(j),variant=name,repeat_shard=j["id"],repeat_pairs=rp,
                               cross_workload=probes,endurance=sustained,issues=sorted(set(flags)),
                               qualification="INCONCLUSIVE_OR_ESCALATE" if flags else "ELIGIBLE_FOR_PHYSICAL_COMPARISON_NOT_PROMOTED"))
    coverage=[]
    for profile in rust.PROOF_PROFILES:
        for variant in (v["id"] for v in rust.SPEC["variants"]):
            rows=[r for r in screen["results"] if r["job"]["profile_id"]==profile and r["case"]["variant"]==variant]
            rust.require(rows,"missing planned renderer evidence")
            coverage.append(dict(profile=profile,variant=variant,screen_cases=len(rows),
                                 active=sum(active(r) for r in rows),
                                 buffered_1x=sum(rust.publication_label(r)==rust.BUFFERED_1X for r in rows),
                                 activation_issues=sorted({v for r in rows for v in r.get("activation_issues",[])})))
    return dict(source=source,bundle=screen["bundle"],apks=screen["apks"],
                cases=dict(screen=screen["planned_cases"],adaptive=repeats["planned_cases"],endurance=endurance["planned_cases"]),
                status="PHYSICAL_ACCEPTANCE_REQUIRED",coverage=coverage,selection=repeat_plan["decisions"],
                publication_qualification_counts={stage:dict(__import__("collections").Counter(
                    rust.publication_label(r) for r in report["results"])) for stage,report in
                    (("screen",screen),("adaptive",repeats),("endurance",endurance))},
                candidates=candidates,notes=["All 44 configurations screened per profile; not all permutations.",
                "Unselected screen-only candidates, unsupported feature activation, close results and workload reversals require explicit review or targeted escalation before promotion.",
                "Ratios are emulator submissions and process memory, not physical FPS or complete codec/GPU memory.",
                "Buffered 1x measurements are qualified playback evidence only. A proven contiguous Rust-native prefix and positive remaining player buffer do not establish live stitching throughput during that phase. Mixed publication modes are not ranked as matched screen comparisons; buffered paired results are flagged for review. Endurance still requires live publication at both rates.",
                "Exploratory tolerances are 5% throughput/PSS, 10% gaps, 10 MiB growth/retirement, 250 ms buffering and 10 percentage points repeat spread; not device acceptance thresholds.",
                "No production renderer is selected automatically. Actual hardware DRM/live timing, map and tower smoothness, 60/120 Hz, mixed quality, graphics allocations and thermal behavior remain mandatory."])


def verify_decision(evidence,endurance,source):
    rust.require(evidence["source"]==endurance["source"]==source and
        evidence["bundle"]==endurance["bundle"] and evidence["apks"]==endurance["apks"],
        "decision artifact identity mismatch")
    rust.require(evidence["status"]=="PHYSICAL_ACCEPTANCE_REQUIRED" and
        not endurance["errors"] and endurance["counts"].get("PASS")==endurance["planned_cases"]==evidence["cases"]["endurance"],
        "decision artifact incomplete")
    expected={(p,v) for p in rust.PROOF_PROFILES for v in (x["id"] for x in rust.SPEC["variants"])}
    coverage=[(r["profile"],r["variant"]) for r in evidence["coverage"]]
    rust.require(len(coverage)==len(expected) and set(coverage)==expected and
        all(r["screen_cases"]>0 and 0<=r["active"]<=r["screen_cases"] for r in evidence["coverage"]),
        "decision artifact renderer coverage incomplete")
    rust.require(evidence["cases"]["screen"]==sum(len(rust.cases(j)) for j in rust.matrix("focused")["include"]) and
        len(evidence["selection"])==12 and evidence["cases"]["adaptive"]>0 and evidence["cases"]["endurance"]>0,
        "decision artifact stage inventory incomplete")
    return True

def schedule(jobs):
    # Prioritize longest indivisible matched blocks, without changing
    # canonical selection, case order, or reproducible decision evidence.
    def seconds(job):
        return sum(600 if c["runKind"]=="endurance" else rust.phase_ms(job,c)*2/1000 for c in rust.cases(job))
    return sorted(jobs,key=lambda j:(-seconds(j),j["profile_id"],j["id"]))


def main():
    action,*args=sys.argv[1:]
    if action=="select":
        summary,source,out=args
        result=select(json.loads(Path(summary).read_text()),source)
        Path(out).write_text(json.dumps(result,indent=2)+"\n")
        print(json.dumps({"include":schedule(result["jobs"])},separators=(",",":")))
    elif action=="select-endurance":
        summary,selection,source,out=args
        result=select_endurance(json.loads(Path(summary).read_text()),json.loads(Path(selection).read_text()),source)
        Path(out).write_text(json.dumps(result,indent=2)+"\n")
        print(json.dumps({"include":schedule(result["jobs"])},separators=(",",":")))
    elif action=="decision":
        screen,repeat,repeat_plan,endurance,endurance_plan,source,out=args
        docs=[json.loads(Path(p).read_text()) for p in (screen,repeat,repeat_plan,endurance,endurance_plan)]
        evidence=decision_evidence(*docs,source)
        Path(out).write_text(json.dumps(evidence,indent=2)+"\n")
        print(json.dumps(dict(cases=evidence["cases"],status=evidence["status"])))
    elif action=="verify-decision":
        evidence,endurance,source=args
        verify_decision(json.loads(Path(evidence).read_text()),json.loads(Path(endurance).read_text()),source)
        print("Verified complete source-matched consolidated decision artifact")
    elif action=="run":
        selection,jid,out,source,bundle=args
        data=json.loads(Path(selection).read_text())
        rust.require(data["source"]==source and data["bundle"]==rust.digest(bundle),"wrong adaptive bundle")
        job=next(j for j in data["jobs"] if j["id"]==jid)
        sys.exit(0 if rust.run_job(job,out,source,bundle) else 1)
    else:raise ValueError(action)
if __name__=="__main__":main()
