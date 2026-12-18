#!/usr/bin/env python3
"""Exercise the same scheduler query used for physical receipts on synthetic Perfetto traces.

Run with the optional perfetto Python package and matching trace_processor_shell.
No Android app or device measurement is made.
"""
import argparse
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory

from plan_a31_scheduling import capture


def fixture(lost, scale=1):
    from perfetto.protos.perfetto.trace.perfetto_trace_pb2 import Trace
    trace = Trace()
    tree = trace.packet.add(timestamp=1_000_000*scale).process_tree
    for pid, name in [(123, "app.grandvisor"), (234, "app.grandvisor:worker"),
                      (345, "audioserver"), (456, "app.grandvisor.test")]:
        p = tree.processes.add(pid=pid, ppid=1)
        p.cmdline.append(name)
        tree.threads.add(tid=pid, tgid=pid, name=name)
    bundle = trace.packet.add().ftrace_events
    bundle.cpu = 0
    bundle.lost_events = lost
    for ts,limit in [(1_500_000,2_000_000),(3_000_000,1_400_000),(5_000_000,2_000_000)]:
        event=bundle.event.add(timestamp=ts*scale,pid=0).cpu_frequency_limits
        event.cpu_id=0
        event.min_freq=400_000
        event.max_freq=limit
    # The selected interval clips the outer two slices. The unrelated test
    # package and audio service must not appear in the app CPU numerator.
    order = (0, 123, 234, 345, 456, 123, 0, 1)
    for i, (old, new) in enumerate(zip(order, order[1:])):
        switch = bundle.event.add(timestamp=(i+2)*1_000_000*scale, pid=old).sched_switch
        switch.prev_pid, switch.next_pid = old, new
        switch.prev_comm, switch.next_comm = "thread", "worker"
        switch.prev_state, switch.prev_prio, switch.next_prio = 1, 120, 120
    for ts, marker in (
        (2_700_000,"B|123|GV.A31.MapFrame"), (2_720_000,"B|123|GV.A31.MapFusedAccepted"),
        (2_730_000,"E"), (2_750_000,"E"),
        (2_800_000,"B|123|GV.A31.HudFrame"), (2_820_000,"B|123|GV.A31.HudFullDraw"),
        (2_840_000,"E"), (2_850_000,"E"),
    ):
        bundle.event.add(timestamp=ts*scale,pid=123).print.buf=marker
    events=sorted(bundle.event,key=lambda e:e.timestamp)
    del bundle.event[:]
    bundle.event.extend(events)
    return trace.SerializeToString()


def probe(root, processor):
    from google.protobuf import text_format
    from perfetto.protos.perfetto.trace.perfetto_trace_pb2 import TraceConfig
    config=TraceConfig()
    text_format.Parse((Path(__file__).parent/"fixtures"/"a31_steady_arm.pbtxt").read_text(),config)
    sources={s.config.name:s.config for s in config.data_sources}
    if (config.duration_ms<120_000 or not config.write_into_file or not config.max_file_size_bytes
            or not sources["linux.process_stats"].process_stats_config.scan_all_processes_on_start
            or not {"sched/sched_switch","power/cpu_frequency_limits"} <=
                   set(sources["linux.ftrace"].ftrace_config.ftrace_events)
            or "app.grandvisor" not in sources["linux.ftrace"].ftrace_config.atrace_apps):
        raise AssertionError("Incomplete steady-arm trace settings")
    path = root/"synthetic.pftrace"

    def run(lost=False, pid=123, end=6_500_000):
        data = fixture(lost)
        path.write_bytes(data)
        record = dict(schedulerTrace=dict(file=path.name, clock="BOOTTIME", mainPid=pid))
        arm = dict(artifacts={path.name: hashlib.sha256(data).hexdigest()},
                   startMonotonicNs=2_500_000, endMonotonicNs=end)
        return capture(root, arm, record, processor)

    result = run()
    if ((result["wallNs"], result["appCpuNs"], result["workerCpuNs"], result["sharedServiceCpuNs"])
            != (4_000_000, 2_000_000, 1_000_000, 1_000_000)):
        raise AssertionError("Wrong scheduler attribution")
    if result["sharedCpuNsByService"]!={"AUDIO":1_000_000} or not result["cpuLimits"]["complete"] or (
            result["cpuLimits"]["usedCpus"][0]["loweredNs"]!=2_000_000):
        raise AssertionError("Incorrect policy ceiling or shared service attribution")
    render=result["renderPaths"]
    if render["status"]!="NO_DUPLICATE_IN_CAPTURE" or sum(r["frames"] for r in render["threads"])!=2:
        raise AssertionError("Expected one traced map and one traced HUD invocation")
    for args in (dict(lost=True), dict(pid=234), dict(end=12_000_000)):
        try:
            run(**args)
        except ValueError:
            continue
        raise AssertionError("Accepted lost, substituted or incomplete trace")
    return dict(scope="SYNTHETIC_TRACE_ONLY", configurationMs=config.duration_ms, rejectedInvalid=3, **result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("processor", type=Path)
    with TemporaryDirectory() as directory:
        print(json.dumps(probe(Path(directory), parser.parse_args().processor.resolve())))
