"""Revalidate exact Android instrumentation gates for requirement evidence."""
from pathlib import Path
import collections
import ci_workers
import ci_resume
import emulator_shards
import plan_i_reuse
import rust_feed_benchmark as rust

def clear_oracles(path,required=False):
    import math
    rows={}
    for line in Path(path).read_text(errors="replace").splitlines():
        if "PLAN_I_CLEAR_ORACLE " not in line:continue
        x=rust.fields(line);host=x["host"]
        rust.require(host not in rows and host in ("CONTROL","RAW","COMBINED_RAW","HWUI","COMBINED_HWUI"),"invalid clear oracle host")
        rust.require(x["settledParity"]=="PASS" and x["qualification"]=="CLEAR_SCREENSHOT_PROXY_NOT_SCANOUT","wrong clear oracle qualification")
        values={k:float(x[k]) for k in ("forwardCorrectUpperMs","backwardCorrectUpperMs")}
        rust.require(all(math.isfinite(v) and v>=0 for v in values.values()),"invalid oracle latency")
        rows[host]=dict(values,qualification=x["qualification"],settledParity=x["settledParity"])
    if required or rows:rust.require(set(rows)=={"CONTROL","RAW","COMBINED_RAW","HWUI","COMBINED_HWUI"},"incomplete clear oracle coverage")
    return rows

def verify(root,source,bundle,apks,kinds):
    root=Path(root);errors=[];records=collections.defaultdict(list)
    expected={}
    for kind in kinds:
        for worker in ci_workers.plan(kind,"parallel",True)["include"]:
            expected[worker["id"]]=kind
    for worker,kind in expected.items():
        name="g0-worker-"+worker;folder=root/name
        try:
            rust.require(plan_i_reuse.g0_worker_ok(folder,kind,worker,source,bundle,apks),"invalid exact gate")
            for p in sorted(folder.glob("*/pitwall-shard-manifest.json")):
                data=ci_resume.read(p)
                for gate in data["gates"]:
                    name,scope,proof,footer=gate.split("|")
                    filename=f"{name}-{scope or 'none'}-{proof or 'none'}.txt"
                    records[name].append(dict(test_class=name,profile=data["profile"],mode=data["mode"],
                        scope=scope,proof=proof,footer=footer,raw_sha256=data["gate_reports"][filename],
                        source=source,bundle=bundle,worker=worker,status="PASS",qualification="EXACT_RAW_TEST_CLASS_PASS_NOT_REQUIREMENT_SIGNOFF",
                        clear_oracles=clear_oracles(p.parent/"pitwall-gate-reports"/filename) if name=="HudPanelParityAndroidTest" else {}))
        except (ValueError,KeyError,OSError,TypeError,StopIteration) as exc:
            errors.append(dict(worker=worker,reason=str(exc)))
    return dict(classes=dict(records),errors=errors,expected_workers=len(expected),
        complete=not errors and bool(expected),physical="NOT_ESTABLISHED")

def unit_classes(root,origin):
    """Use individual JUnit cases, never merely a green Gradle job."""
    import xml.etree.ElementTree as ET
    records=collections.defaultdict(list)
    seen=set()
    for path in sorted(Path(root).rglob("TEST-*.xml")):
        tree=ET.parse(path).getroot()
        if tree.tag!="testsuite":raise ValueError("unexpected JUnit root")
        for case in tree.findall("testcase"):
            full=case.attrib["classname"];name=case.attrib["name"]
            key=(full,name)
            if key in seen:raise ValueError("duplicate JUnit case "+str(key))
            seen.add(key)
            status=next((x.upper() for x in ("failure","error","skipped") if case.find(x) is not None),"PASS")
            records[full.rsplit(".",1)[-1]].append(dict(test_class=full,test_case=name,status=status,
                raw_sha256=rust.digest(path),origin=origin,qualification="EXACT_JUNIT_CASE_NOT_REQUIREMENT_SIGNOFF"))
    if not seen:raise ValueError("no JUnit cases in verified artifact")
    return dict(records)

def recover_units(repo,run,source):
    import tempfile
    from pathlib import Path
    jobs=ci_resume.list_all(repo,run,"jobs")
    job=plan_i_reuse.good_job(jobs,plan_i_reuse.JOB_NAMES["apk"],None)
    if not job or job.get("head_sha")!=source:raise ValueError("no successful exact-source APK build")
    step=[s for s in job.get("steps",[]) if s["name"]=="Run unit tests, including Kotlin analysis of real synthetic feeds"]
    if len(step)!=1 or step[0].get("conclusion")!="success":raise ValueError("unit test step not green")
    art=ci_resume.artifact_catalog(ci_resume.list_all(repo,run,"artifacts"))["grandvisor-unit-test-reports"]
    origin=dict(run=run,job=job["id"],source=source,artifact={k:art[k] for k in ("id","name","digest","size_in_bytes")})
    with tempfile.TemporaryDirectory(prefix="plan-i-units-") as tmp:
        dest=Path(tmp)/"units"
        ci_resume.download(repo,art,dest)
        return unit_classes(dest,origin)

def main():
    import sys
    if len(sys.argv)==3 and sys.argv[1]=="oracle":
        clear_oracles(sys.argv[2],required=True)
        return 0
    root,source,bundle,out,*mode=sys.argv[1:]
    perf=mode[0] if mode else "g0perf"
    if len(mode)>1 or perf not in ("g0perf","g0releaseperf"):raise ValueError("unknown regression inventory")
    soak="g0releasesoak" if perf=="g0releaseperf" else "g0soak"
    result=verify(root,source,bundle,ci_resume.actual_apks(),("g0critical",perf,soak))
    ci_resume.dump(Path(out),result)
    return 0 if result["complete"] else 1
if __name__=="__main__":
    import sys
    sys.exit(main())
