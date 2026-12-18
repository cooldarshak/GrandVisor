#!/usr/bin/env python3
"""Attribute a recorded GrandVisor CPU-clock sample window, not scheduler CPU.

Run offline against Android NDK's simpleperf_report_lib.py. Caller supplies exact
monotonic start/end from the same device/process measurement and the actual APK
native build ID. No collection, process attach or device privilege changes.
"""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
import shlex
import sys

from analyze_pitwall_overlay_ab import cpu_role

MAX_SAMPLES = 2_000_000
MAX_FRAMES = 256
MAX_BUCKETS = 8192
APP = "app.grandvisor"
NATIVE = "libpitwall_g0.so"


def normalized_id(value):
    s = value.lower().removeprefix("0x")
    if not re.fullmatch(r"[0-9a-f]{16,128}", s):
        raise ValueError("invalid ELF build ID")
    return s


def hash_file(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def record_scope(report):
    args = shlex.split(report.GetRecordCmd())
    if "record" not in args:
        raise ValueError("missing simpleperf record command")
    # Deliberately support only the fixed measurement profile. Mixed events,
    # kernel-only or off-CPU periods cannot be labelled CPU-clock exposure.
    events = [args[i + 1] for i, a in enumerate(args[:-1]) if a in ("-e", "--event")]
    clocks = [args[i + 1] for i, a in enumerate(args[:-1]) if a == "--clockid"]
    if events != ["cpu-clock"] or clocks != ["monotonic"] or "--trace-offcpu" in args:
        raise ValueError("require record -e cpu-clock --clockid monotonic without off-CPU events")


def summarize(report, pid, start_ns, end_ns, expected_native_id):
    if pid <= 0 or not 0 <= start_ns < end_ns:
        raise ValueError("invalid process or interval")
    expected_native_id = normalized_id(expected_native_id)
    record_scope(report)
    counts = Counter()
    periods = Counter()
    leaves = defaultdict(Counter)
    inclusive = defaultdict(Counter)
    build_ids = {}
    samples = 0
    native_samples = 0
    def symbol_key(symbol):
        dso = symbol.dso_name
        module = dso.rsplit("/", 1)[-1]
        if module == NATIVE:
            if dso not in build_ids:
                build_ids[dso] = normalized_id(report.GetBuildIdForPath(dso))
            if build_ids[dso] != expected_native_id:
                raise ValueError("native sample build ID differs from exact APK/native receipt")
        name = symbol.symbol_name
        if not name or name.startswith("[unknown") or symbol.symbol_len == 0:
            name = "UNRESOLVED"
        return (module, name)

    def bounded_increment(counter, key, period):
        if key not in counter and len(counter) >= MAX_BUCKETS:
            key = ("OTHER", "BUCKET_LIMIT")
        counter[key] += period

    while (sample := report.GetNextSample()) is not None:
        samples += 1
        if samples > MAX_SAMPLES:
            raise ValueError("record too large; use bounded independent windows")
        if not start_ns <= sample.time < end_ns:
            continue
        process = report.GetProcessNameOfCurrentSample()
        if process == APP and sample.pid != pid:
            raise ValueError("multiple GrandVisor process identities in window")
        if sample.pid != pid:
            continue
        if process != APP:
            raise ValueError("process ID/name mismatch in window")
        if report.GetEventOfCurrentSample().name != "cpu-clock" or sample.period <= 0:
            raise ValueError("non CPU-clock or invalid sample period")
        role = cpu_role(sample.thread_comm, sample.tid == pid)
        period = int(sample.period)
        counts[role] += 1
        periods[role] += period
        leaf = symbol_key(report.GetSymbolOfCurrentSample())
        bounded_increment(leaves[role], leaf, period)
        chain = report.GetCallChainOfCurrentSample()
        if chain.nr > MAX_FRAMES:
            raise ValueError("unbounded callchain")
        frames = {leaf}
        for i in range(chain.nr):
            frames.add(symbol_key(chain.entries[i].symbol))
        if any(module == NATIVE for module, _ in frames):
            native_samples += 1
        # Inclusive callchain membership counts once per sample per function;
        # never add inclusive rows together or to the leaf period total.
        for key in frames:
            bounded_increment(inclusive[role], key, period)
    if not counts:
        raise ValueError("no matching app samples; cannot report zero CPU")
    def top(counter):
        return [{"module": module, "symbol": symbol, "samplePeriodNs": period}
                for (module, symbol), period in counter.most_common(30)]
    return {
        "schema": 1, "pid": pid, "process": APP, "windowStartMonotonicNs": start_ns,
        "windowEndMonotonicNs": end_ns, "scope": "CPU_CLOCK_SAMPLE_PERIOD_NOT_SCHEDULER_CPU",
        "nativeBuildId": expected_native_id if native_samples else None,
        "nativeBuildIdentity": "MATCHED_SAMPLED_NATIVE_DSO" if native_samples else "NOT_MEASURED",
        "nativeSamples": native_samples,
        "roles": {role: {"samples": counts[role], "samplePeriodNs": periods[role],
                          "leafTop": top(leaves[role]), "inclusiveTopNonAdditive": top(inclusive[role])}
                  for role in sorted(counts)},
        "physicalPictureWitness": "UNKNOWN",
        "systemGpuCpu": "NOT_MEASURED",
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("record", type=Path)
    parser.add_argument("--ndk-simpleperf", required=True, type=Path)
    parser.add_argument("--pid", required=True, type=int)
    parser.add_argument("--start-ns", required=True, type=int)
    parser.add_argument("--end-ns", required=True, type=int)
    parser.add_argument("--native-build-id", required=True)
    parser.add_argument("--apk-sha256", required=True)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--symfs", type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{64}", args.apk_sha256) or not re.fullmatch(r"[0-9a-f]{40}", args.source_sha):
        parser.error("exact APK/source hashes required")
    sys.path.insert(0, str(args.ndk_simpleperf.resolve()))
    from simpleperf_report_lib import ReportLib
    report = ReportLib()
    try:
        report.SetRecordFile(str(args.record))
        if args.symfs:
            report.SetSymfs(str(args.symfs))
        result = summarize(report, args.pid, args.start_ns, args.end_ns, args.native_build_id)
    finally:
        report.Close()
    result.update({"rawRecordSha256": hash_file(args.record), "apkSha256": args.apk_sha256,
                   "sourceSha": args.source_sha, "sourceIdentityScope": "CALLER_RECEIPT_NOT_EXTRACTED_FROM_RECORD"})
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
