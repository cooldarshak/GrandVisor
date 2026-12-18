#!/usr/bin/env python3
"""Compare matched OFF, MAP, TOWER and BOTH windows in a Perfetto trace.

Input windows are trace-relative seconds from the first `sched` event (not wall
clock or player time). Requires `pip install perfetto` on the analysis computer.
This measures Android app FrameTimeline / CPU and named render work. A frame
deadline miss is NOT proof of a dropped decoded or physically presented picture.
"""

import argparse
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class Window:
    label: str
    start: float
    end: float

    @staticmethod
    def parse(value):
        try:
            name, start, end = value.split(":")
            result = Window(name.upper(), float(start), float(end))
        except (ValueError, TypeError) as error:
            raise ValueError("window must be LABEL:START:END (trace-relative seconds)") from error
        if result.label not in {"OFF", "MAP", "TOWER", "BOTH"} or not 0 <= result.start < result.end:
            raise ValueError("window label must be OFF/MAP/TOWER/BOTH with increasing nonnegative seconds")
        return result


def validate_windows(windows):
    """A/B exposure must be time-comparable before reporting delta misses.

    This cannot prove equal feed counts, thermals or source renditions. Record
    those physical conditions separately in the acceptance evidence.
    """
    if len({window.label for window in windows}) != len(windows):
        raise ValueError("each overlay label may appear once per comparison")
    ordered = sorted(windows, key=lambda window: window.start)
    for left, right in zip(ordered, ordered[1:]):
        if right.start < left.end:
            raise ValueError("overlay windows overlap; use independent steady intervals")
    if len(windows) > 1:
        durations = [window.end - window.start for window in windows]
        if max(durations) - min(durations) > max(1.0, 0.05 * max(durations)):
            raise ValueError("overlay windows have unmatched durations; use matched A/B exposure")


def scalar(processor, sql):
    result = list(processor.query(sql))
    return vars(result[0]) if result else {}


# Clip scheduler/slice intervals to the window. Counting the full length of
# slices that start inside (and omitting those already running) biases A/B.
def overlap_sql(start, duration, low, high):
    return f"MAX(0, MIN({start}+{duration}, {high})-MAX({start}, {low}))"


def cpu_role(name, main=False):
    """Same bounded role labels as PlanAThreadCpuSampler; not stack attribution."""
    if main:
        return "MAIN"
    name = name or ""
    exact = {"GV-gl-map": "HUD_GL_MAP", "GV-gl-tower": "HUD_GL_TOWER", "GV-gl-both": "HUD_GL_COMBINED",
             "GV-raw-map": "HUD_RAW_MAP", "GV-raw-tower": "HUD_RAW_TOWER", "GV-raw-both": "HUD_RAW_COMBINED"}
    if name in exact:
        return exact[name]
    prefixes = [("HUD_GL_OTHER", ("GV-gl-", "PitwallOverlayG")), ("HUD_RAW_OTHER", ("GV-raw-", "PitwallRawHud")),
                ("HWUI_RENDER", ("RenderThread",)), ("MEDIA3_PLAYBACK", ("ExoPlayer:Play",)),
                ("MEDIA_CODEC", ("MediaCodec", "CodecLooper")), ("NETWORK", ("OkHttp", "Cronet", "tokio-runtime", "PitwallPlanRQui")),
                ("ARCHIVE", ("GrandVisorVod", "PitwallCmaf", "pitwall-native")),
                ("RUNTIME_GC_FINALIZER", ("HeapTaskDaemon", "GC Thread", "Finalizer"))]
    return next((role for role, names in prefixes if name.startswith(names)), "OTHER")


def exact_process_owner(processor, names):
    # Fixed caller-owned process names; never interpolate arbitrary trace data.
    valid = {"app.grandvisor", "surfaceflinger", "/system/bin/surfaceflinger"}
    if not names or any(name not in valid for name in names):
        raise ValueError("unsupported process identity")
    name_list = ",".join("'" + name + "'" for name in names)
    rows = list(processor.query(f"SELECT upid, pid FROM process WHERE name IN ({name_list})"))
    if len(rows) != 1:
        return None
    return int(rows[0].upid), int(rows[0].pid)


def collect_cpu_roles(processor, upid, pid, low, high):
    overlap = overlap_sql("s.ts", "s.dur", low, high)
    rows = list(processor.query(f"""
        SELECT t.utid, t.tid, t.name, SUM({overlap}) cpu_ns, COUNT(*) slices
          FROM sched s JOIN thread t USING (utid)
         WHERE t.upid={upid} AND s.ts < {high} AND s.ts+s.dur > {low} AND s.dur > 0
         GROUP BY t.utid,t.tid,t.name
    """))
    if not rows:
        return None
    roles = {}
    for row in rows:
        role = cpu_role(row.name, int(row.tid) == pid)
        total = roles.setdefault(role, {"cpu_ns": 0, "threads": 0, "sched_slices": 0})
        total["cpu_ns"] += int(row.cpu_ns)
        total["threads"] += 1
        total["sched_slices"] += int(row.slices)
    return roles


def collect(processor, window, trace_origin_ns):
    low = trace_origin_ns + int(window.start * 1e9)
    high = trace_origin_ns + int(window.end * 1e9)
    # The process name is a fixed project constant, never an untrusted CLI SQL identifier.
    process = exact_process_owner(processor, ["app.grandvisor"])
    if process is None:
        raise ValueError("app.grandvisor process identity missing or multiple lifetime owners; split trace")
    upid, pid = process
    timeline = scalar(processor, f"""
        SELECT COUNT(*) frames,
               SUM(INSTR(jank_type, 'App Deadline Missed') > 0) missed,
               SUM(present_type = 'Late Present') late,
               SUM(present_type = 'Dropped Frame') dropped,
               ROUND(AVG(dur) / 1e6, 2) mean_duration_ms
          FROM actual_frame_timeline_slice
         WHERE upid={upid} AND ts >= {low} AND ts < {high}
           AND layer_name LIKE '%app.grandvisor.MainActivity%'
    """)
    role_cpu = collect_cpu_roles(processor, upid, pid, low, high)
    cpu = sum(value["cpu_ns"] for value in role_cpu.values()) / 1e9 if role_cpu else None
    rt = role_cpu.get("HWUI_RENDER", {}).get("cpu_ns", 0) / 1e9 if role_cpu else None
    sf = exact_process_owner(processor, ["surfaceflinger", "/system/bin/surfaceflinger"])
    sf_roles = collect_cpu_roles(processor, *sf, low, high) if sf else None
    sf_cpu = sum(value["cpu_ns"] for value in sf_roles.values()) / 1e9 if sf_roles else None
    slice_overlap = overlap_sql("s.ts", "s.dur", low, high)
    slices = list(processor.query(f"""
        SELECT s.name, COUNT(*) calls, ROUND(SUM({slice_overlap}) / 1e6, 2) total_ms,
               ROUND(AVG({slice_overlap}) / 1e6, 3) average_ms
          FROM slice s JOIN thread_track tt ON s.track_id=tt.id
          JOIN thread t USING (utid)
         WHERE t.upid={upid} AND s.ts < {high} AND s.ts+s.dur > {low} AND s.dur > 0
           AND (s.name IN ('PitwallMapCars', 'PitwallEdgeCars', 'PitwallTowerRowDraw',
                        'PitwallTowerSampleBuild', 'PitwallGlDraw', 'PitwallEglSwap',
                        'PitwallOverlayGL.submit', 'PitwallOverlayGL.swap',
                        'flush commands')
                OR s.name GLOB 'PitwallOverlayGL.*.submit'
                OR s.name GLOB 'PitwallOverlayGL.*.swap')
         GROUP BY s.name
    """))
    measures = {entry.name: {"calls": entry.calls, "total_ms": entry.total_ms,
                              "mean_ms": entry.average_ms} for entry in slices}
    return {"label": window.label, "seconds": window.end - window.start,
            "frames": timeline.get("frames") or 0, "missed": timeline.get("missed") or 0,
            "late": timeline.get("late") or 0, "dropped": timeline.get("dropped") or 0,
            "mean_duration_ms": timeline.get("mean_duration_ms"),
            "cpu_seconds": cpu, "render_cpu_seconds": rt, "cpu_roles": role_cpu,
            "surfaceflinger_cpu_seconds": sf_cpu, "process_owner": upid, "slices": measures}


def percentages(record):
    frames = record["frames"]
    return {key: 100 * record[key] / frames if frames else None
            for key in ("missed", "late", "dropped")}


def compare(records):
    off = next((row for row in records if row["label"] == "OFF"), None)
    for item in records:
        pct = percentages(item)
        frame_info = (f"appFrames={item['frames']:4} missed={pct['missed']:.1f}%"
                      if pct["missed"] is not None else "app FrameTimeline NOT_MEASURED")
        print(f"{item['label']:5} {item['seconds']:5.1f}s {frame_info}", end="")
        cpu = item["cpu_seconds"]
        print(f"  totalCpu={cpu/item['seconds']:.2f}core" if cpu is not None else "  totalCpu=NOT_MEASURED", end="")
        print(f" avgAppFrame={item['mean_duration_ms']}ms")
        for role, value in sorted((item.get("cpu_roles") or {}).items()):
            print(f"      CPU {role}: {value['cpu_ns']/1e9/item['seconds']:.3f}core ({value['threads']} trace threads)")
        sf = item["surfaceflinger_cpu_seconds"]
        print(f"      SurfaceFlinger separate: {sf/item['seconds']:.3f}core" if sf is not None else "      SurfaceFlinger separate: NOT_MEASURED")
        for key, value in sorted(item["slices"].items()):
            print(f"      {key}: {value['calls']} calls / {value['total_ms']}ms, "
                  f"mean={value['mean_ms']}ms")
        if off is not None and off is not item and pct["missed"] is not None:
            base = percentages(off)["missed"]
            if base is not None:
                print(f"      Δ app deadline misses vs OFF: {pct['missed']-base:+.1f} percentage points")
    print("LIMIT: role CPU is clipped scheduler running time, not overlapping trace slice wall time or stack attribution.")
    print("LIMIT: app FrameTimeline is not individual 50fps video frame presentation. "
          "Compare decoder timestamps and SurfaceFlinger actual FrameTimeline separately.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("--window", action="append", required=True,
                        metavar="LABEL:START:END", help="e.g. OFF:15:35, repeat per overlay state")
    args = parser.parse_args()
    try:
        windows = [Window.parse(value) for value in args.window]
    except ValueError as error:
        parser.error(str(error))
    try:
        validate_windows(windows)
    except ValueError as error:
        parser.error(str(error))
    try:
        from perfetto.trace_processor import TraceProcessor
    except ImportError as error:
        parser.error(f"Install Perfetto parser: python -m pip install perfetto ({error})")
    with TraceProcessor(trace=str(args.trace)) as processor:
        origin = scalar(processor, "SELECT MIN(ts) origin FROM sched").get("origin")
        if origin is None:
            parser.error("no sched timestamps in trace")
        compare([collect(processor, window, int(origin)) for window in windows])


if __name__ == "__main__":
    main()
