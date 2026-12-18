"""Validate in-app Shizuku trace exports against their original log metadata."""
import argparse
import re
from pathlib import Path
from check_pitwall_diagnostic_bundle import count_sql,PACKAGE
from plan_j_archive import verified_trace,open_log
from check_pitwall_memory_trace import inspect_heap_quality,heap_quality_ok

def verify(trace,lines,source,processor=None):
    trace=Path(trace)
    records=set()
    for line in lines:
        if "PLAN_J_SYSTEM_TRACE " not in line:continue
        fields=dict(re.findall(r"(\w+)=([^\s]+)",line.split("PLAN_J_SYSTEM_TRACE ",1)[1]))
        if fields.get("file")==trace.name:records.add(tuple(sorted(fields.items())))
    if len(records)!=1:raise ValueError("missing or conflicting trace export metadata")
    row=dict(next(iter(records)))
    if row.get("sourceSha")!=source or not re.fullmatch(r"[0-9a-f]{40}",source):raise ValueError("wrong source")
    pid=int(row["pid"]);duration=int(row["endUptimeMs"])-int(row["startUptimeMs"])
    mode=row["mode"]
    expected={"SYSTEM":("linux.ftrace",60000),"NATIVE":("android.heapprofd",90000),"JAVA":("android.java_hprof",25000)}
    if mode not in expected or pid<=0 or row.get("producer")!=expected[mode][0] or duration<expected[mode][1]-1000:raise ValueError("wrong trace mode or duration")
    with verified_trace(trace,row) as raw:
        if mode=="NATIVE":
            with raw.open("rb") as stream:counts=inspect_heap_quality(stream,pid)
            if not heap_quality_ok(counts,3):raise ValueError("incomplete native allocation samples")
            return "NATIVE_PACKET_COVERAGE; exact-build symbols still required"
        if processor is None:raise ValueError("trace processor required for actual producer coverage")
        process=f"SELECT upid FROM process WHERE pid={pid} AND name='{PACKAGE}'"
        queries=[f"SELECT count(*) AS n FROM heap_graph_object WHERE upid IN ({process})"] if mode=="JAVA" else [f"SELECT count(*) AS n FROM sched JOIN thread USING(utid) WHERE upid IN ({process})",f"SELECT count(*) AS n FROM actual_frame_timeline_slice WHERE upid IN ({process})"]
        if any(count_sql(processor,raw,q)<=0 for q in queries):raise ValueError("missing target trace data")
        return "TARGET_TABLE_COVERAGE; not physical acceptance"

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("trace",type=Path);p.add_argument("source");p.add_argument("logs",nargs="+",type=Path);p.add_argument("--trace-processor",type=Path);a=p.parse_args()
    def lines():
        for path in a.logs:
            with open_log(path) as stream:yield from stream
    print(verify(a.trace,lines(),a.source,a.trace_processor))
if __name__=="__main__":main()
