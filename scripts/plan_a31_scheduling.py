"""Account for every scheduled app worker in an exact Perfetto BOOTTIME interval."""
import csv
import io
import subprocess
from collections import Counter

from plan_a2_review_overlay_pairs import artifact

COLUMNS = ("owner","service","upid","pid","utid","tid","cpu_ns","slices","unfinished","loss","covered")


def query(start, end):
    if not all(type(v) is int for v in (start,end)) or not 0 <= start < end < 2**63:
        raise ValueError("Invalid trace window")
    # Perfetto upid and utid are lifetime identities. A new process reusing
    # a numeric PID must not inherit its predecessor's counters.
    return f"""
    WITH targets AS (
      SELECT p.upid,p.pid,t.utid,t.tid,
        CASE WHEN p.name='audioserver' THEN 'AUDIO'
             WHEN p.name='surfaceflinger' THEN 'COMPOSITOR'
             WHEN p.name='media.extractor' THEN 'EXTRACTOR'
             WHEN p.name IN ('media.codec','media.swcodec') OR p.name GLOB '*android.hardware.media.c2*'
                  OR p.name GLOB '*android.hardware.media.omx*' THEN 'CODEC'
             WHEN p.name IN ('mediaserver','media.metrics') THEN 'OTHER_MEDIA'
             ELSE 'APP' END AS service,
        CASE WHEN p.name='app.grandvisor' THEN 'MAIN'
             WHEN p.name GLOB 'app.grandvisor:*' THEN 'WORKER'
             WHEN p.name IN ('audioserver','mediaserver','media.codec','media.swcodec',
                              'media.extractor','media.metrics','surfaceflinger')
                  OR p.name GLOB '*android.hardware.media.c2*'
                  OR p.name GLOB '*android.hardware.media.omx*' THEN 'SHARED'
             ELSE NULL END AS owner
      FROM thread t JOIN process p ON t.upid=p.upid
    )
    SELECT t.owner,t.service,t.upid,t.pid,t.utid,t.tid,
        SUM(CASE WHEN s.dur>0 THEN MIN(s.ts+s.dur,{end})-MAX(s.ts,{start}) ELSE 0 END) AS cpu_ns,
        COUNT(*) AS slices, SUM(CASE WHEN s.dur<0 THEN 1 ELSE 0 END) AS unfinished,
        (SELECT COUNT(*) FROM stats WHERE severity IN ('error','data_loss') AND value>0) AS loss,
        (SELECT COUNT(*) FROM trace_bounds WHERE start_ts<={start} AND end_ts>={end}) AS covered
    FROM sched s JOIN targets t USING(utid)
    WHERE t.owner IS NOT NULL AND s.ts<{end} AND
          ((s.dur>0 AND s.ts+s.dur>{start}) OR s.dur<0)
    GROUP BY t.owner,t.service,t.upid,t.pid,t.utid,t.tid ORDER BY t.upid,t.utid
    """


def summarize(rows, start, end, pid):
    query(start,end)
    totals=Counter()
    services=Counter()
    seen=set()
    main=set()
    detail=[]
    for item in rows:
        if set(item)!=set(COLUMNS) or item["owner"] not in {"MAIN","WORKER","SHARED"}:
            raise ValueError("Invalid trace row")
        service=item["service"]
        if item["owner"]=="SHARED":
            if service not in {"AUDIO","COMPOSITOR","EXTRACTOR","CODEC","OTHER_MEDIA"}:
                raise ValueError("Unclassified shared service")
        elif service!="APP":
            raise ValueError("Service misattributed to app")
        row={k:int(item[k]) for k in COLUMNS[2:]}
        if (any(row[k]<=0 for k in ("upid","pid","utid","tid","slices")) or
                row["unfinished"] or row["loss"] or row["covered"]!=1 or
                row["utid"] in seen or not 0 < row["cpu_ns"] <= end-start):
            raise ValueError("Incomplete trace, repeated thread or invalid CPU")
        if item["owner"]=="MAIN":
            main.add((row["upid"],row["pid"]))
        seen.add(row["utid"])
        totals[item["owner"]]+=row["cpu_ns"]
        if item["owner"]=="SHARED":
            services[service]+=row["cpu_ns"]
        detail.append(dict(owner=item["owner"],service=service,**row))
    if len(main)!=1 or next(iter(main))[1]!=pid:
        raise ValueError("Missing, restarted or mismatched main process")
    app=totals["MAIN"]+totals["WORKER"]
    return dict(threads=detail, wallNs=end-start, appCpuNs=app, appCpuPct=100*app/(end-start),
                workerCpuNs=totals["WORKER"], sharedServiceCpuNs=totals.get("SHARED"),
                sharedCpuNsByService=dict(services), sharedScope="SYSTEM_WIDE_EXCLUDED_FROM_APP_CPU")


def limit_query(start, end):
    query(start,end)  # Validate the clock range before interpolation.
    # A frequency limit is a policy ceiling. A change may also be caused
    # by power saving, the kernel governor or a changed performance mode.
    return f"""
    WITH used AS (
      SELECT DISTINCT s.cpu FROM sched s JOIN thread t USING(utid) JOIN process p USING(upid)
      WHERE (p.name='app.grandvisor' OR p.name GLOB 'app.grandvisor:*')
        AND s.dur>0 AND s.ts<{end} AND s.ts+s.dur>{start}
    ), spans AS (
      SELECT t.cpu,c.ts,c.value,
        LEAD(c.ts,1,{end}) OVER (PARTITION BY t.cpu ORDER BY c.ts,c.id) AS stop
      FROM counter c JOIN cpu_counter_track t ON c.track_id=t.id
      WHERE t.type='cpu_max_frequency_limit' AND c.ts<{end}
    )
    SELECT u.cpu AS cpu,MAX(COALESCE(s.ts,{start}),{start}) AS start_ns,
        COALESCE(s.stop,{end}) AS end_ns,COALESCE(s.value,-1) AS ceiling_khz
    FROM used u LEFT JOIN spans s ON u.cpu=s.cpu AND s.stop>{start} AND s.stop>s.ts
    ORDER BY u.cpu,start_ns
    """


def limits(rows,start,end):
    cpus={}
    for item in rows:
        cpu=int(item["cpu"])
        begin,stop=int(item["start_ns"]),int(item["end_ns"])
        khz=float(item["ceiling_khz"])
        if cpu<0 or not start<=begin<stop<=end or not khz.is_integer() or not (khz==-1 or 0<khz<100_000_000):
            raise ValueError("Invalid CPU policy interval")
        state=cpus.setdefault(cpu,dict(last=start, initialKhz=None,minKhz=None,maxKhz=None,loweredNs=0,coveredNs=0))
        if (state["last"]!=begin and state["coveredNs"]!=0) or state["last"]>begin:
            raise ValueError("Broken CPU policy interval")
        state["last"]=stop
        if khz==-1:
            continue
        if begin==start:
            state["initialKhz"]=int(khz)
        state["coveredNs"]+=stop-begin
        state["minKhz"]=min(state["minKhz"] or int(khz),int(khz))
        state["maxKhz"]=max(state["maxKhz"] or 0,int(khz))
        if state["initialKhz"] and khz<state["initialKhz"]:
            state["loweredNs"]+=stop-begin
    complete=bool(cpus)
    for stats in cpus.values():
        complete &= (stats.pop("last")==end and stats["coveredNs"]==end-start and stats["initialKhz"] is not None)
        if stats["initialKhz"] is None:
            stats["loweredNs"]=None
    return dict(complete=complete,usedCpus=cpus,scope="POLICY_CEILING_CAUSE_UNATTRIBUTED")


def comparable_limits(timelines):
    if len(timelines)!=2 or any(not t.get("cpuLimits",{}).get("complete") for t in timelines):
        return "UNOBSERVED_OR_INCOMPLETE"
    a,b=(t["cpuLimits"]["usedCpus"] for t in timelines)
    if not a or a.keys()!=b.keys():
        return "DIFFERENT_CPU_COVERAGE"
    for cpu,entry in a.items():
        other=b[cpu]
        if any(s["minKhz"]!=s["maxKhz"] for s in (entry,other)):
            return "LIMIT_CHANGED_WITHIN_ARM"
        if entry["initialKhz"]!=other["initialKhz"]:
            return "DIFFERENT_LIMITS"
    return "MATCHED_STABLE_CEILINGS"


def render_query(start,end,pid):
    query(start,end)
    if type(pid) is not int or not 0<pid<2**31:
        raise ValueError("Invalid app process identity")
    return f"""
    WITH frames AS (
      SELECT s.id,s.name,s.track_id,p.upid,t.utid,t.tid,s.ts,s.dur
      FROM slice s JOIN thread_track tt ON tt.id=s.track_id
      JOIN thread t USING(utid) JOIN process p USING(upid)
      WHERE p.name='app.grandvisor' AND p.pid={pid} AND
         s.name IN ('GV.A31.MapFrame','GV.A31.HudFrame','GV.A31.TowerSample') AND
         s.ts>={start} AND s.dur>0 AND s.ts+s.dur<={end}
    ), activity AS (
      SELECT f.name,f.upid,f.utid,f.tid,f.id,
        SUM(CASE WHEN child.name IN ('GV.A31.MapFusedAccepted','GV.A31.MapPacketAccepted',
             'GV.A31.HudPoseAccepted','GV.A31.TowerOrderAccepted') THEN 1 ELSE 0 END) AS accepted,
        SUM(CASE WHEN child.name IN ('GV.A31.MapReference','GV.A31.HudFullDraw',
             'GV.A31.TowerReferenceSort') THEN 1 ELSE 0 END) AS reference,
        SUM(CASE WHEN child.name IN ('GV.A31.MapPacketAttempt','GV.A31.MapSample') THEN 1 ELSE 0 END) AS map_work,
        SUM(CASE WHEN child.name='GV.A31.MapFusedAccepted' THEN 1 ELSE 0 END) AS fused
      FROM frames f LEFT JOIN slice child ON child.parent_id=f.id AND child.track_id=f.track_id
        AND child.ts>=f.ts AND child.dur>=0 AND child.ts+child.dur<=f.ts+f.dur
      GROUP BY f.name,f.upid,f.utid,f.tid,f.id
    )
    SELECT name,upid,utid,tid,COUNT(*) AS frames,SUM(accepted>0) AS accepted_frames,
      SUM(reference>0) AS reference_frames,
      SUM(accepted>1 OR reference>1 OR (accepted>0 AND reference>0) OR
        (fused>0 AND map_work>0)) AS duplicate_frames
    FROM activity GROUP BY name,upid,utid,tid ORDER BY name,utid
    """


def render_paths(rows):
    details=[]
    seen=set()
    for row in rows:
        name=row["name"]
        keys=("upid","utid","tid","frames","accepted_frames","reference_frames","duplicate_frames")
        values={key:int(row[key]) for key in keys}
        identity=(name,values["utid"])
        if (name not in ("GV.A31.MapFrame","GV.A31.HudFrame","GV.A31.TowerSample") or identity in seen
                or any(values[key]<=0 for key in keys[:4])
                or any(not 0<=values[key]<=values["frames"] for key in keys[4:])):
            raise ValueError("Invalid render trace row")
        seen.add(identity)
        details.append(dict(name=name,**values))
    if len({row["upid"] for row in details})>1:
        raise ValueError("App process identity changed during render tracing")
    return dict(scope="COMPLETE_TRACED_RENDER_INVOCATIONS",threads=details,
                duplicateInvocations=sum(row["duplicate_frames"] for row in details),
                status=("DUPLICATE_OBSERVED" if any(row["duplicate_frames"] for row in details) else
                        "NO_DUPLICATE_IN_CAPTURE" if details else "UNOBSERVED"))


def capture(root, arm, record, processor):
    data=record["schedulerTrace"]
    name=data["file"]
    if data["clock"]!="BOOTTIME" or type(data["mainPid"]) is not int:
        raise ValueError("Scheduling trace lacks an exact process clock")
    trace=artifact(root,name,arm["artifacts"][name])
    start,end=arm["startMonotonicNs"],arm["endMonotonicNs"]
    def execute(sql):
        result=subprocess.run([str(processor),"-Q",sql,str(trace)], timeout=120, check=True,
                              text=True,capture_output=True)
        return csv.DictReader(io.StringIO(result.stdout))
    result=summarize(execute(query(start,end)),start,end,data["mainPid"])
    result["cpuLimits"]=limits(execute(limit_query(start,end)),start,end)
    result["renderPaths"]=render_paths(execute(render_query(start,end,data["mainPid"])))
    return result
