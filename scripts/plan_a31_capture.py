#!/usr/bin/env python3
"""Capture one scheduled steady arm on an explicitly selected Android device.
The private trace is unqualified until bound to a measured BOOTTIME window.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

from plan_a2_physical_campaign import seal
from plan_a2_qualification import digest, require
import plan_a31_scheduling as scheduling

CONFIG = Path(__file__).parent / "fixtures/a31_steady_arm.pbtxt"
PACKAGE = "app.grandvisor"


def tag(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


class Android:
    def __init__(self, adb, serial):
        require(bool(serial and serial.strip()), "Select an explicit adb serial")
        self.command = [adb, "-s", serial, "shell", "-T"]
        self.device_tag = tag("a31-device:" + serial)

    def read(self, *args):
        try:
            return subprocess.run(self.command + list(args), check=True, capture_output=True,
                                  text=True, timeout=15).stdout.strip()
        except (subprocess.SubprocessError, OSError):
            raise ValueError("Device read unavailable for " + args[0]) from None

    def apk_digest(self, package):
        require(package in (PACKAGE, PACKAGE + ".test"), "Unknown test package")
        paths = self.read("pm", "path", package).splitlines()
        require(len(paths) == 1 and re.fullmatch(r"package:/data/app/[-A-Za-z0-9.~_+=/]+/base\.apk", paths[0]),
                "Expected one installed GrandVisor base APK")
        path = paths[0][8:]
        output = self.read("sha256sum", path).split()
        require(len(output) == 2 and output[1] == path and re.fullmatch("[0-9a-f]{64}", output[0]),
                "Installed APK digest unavailable")
        return output[0]

    def boot_epoch(self):
        boot = self.read("cat", "/proc/sys/kernel/random/boot_id")
        require(re.fullmatch("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}", boot), "Boot identity unavailable")
        return tag("a31-boot:" + boot)

    def identity(self):
        apk = self.apk_digest(PACKAGE)
        boot = self.boot_epoch()
        pid = self.read("pidof", PACKAGE)
        require(re.fullmatch("[1-9][0-9]{0,8}", pid), "Open exactly one GrandVisor main process")
        # /proc/<pid>/stat field 22 is the kernel start time. The name may contain spaces.
        stat = self.read("cat", "/proc/" + pid + "/stat")
        fields = stat.rpartition(") ")[2].split()
        require(stat.startswith(pid+" (") and len(fields) > 19 and fields[19].isdigit(),
                "App process lifetime unavailable")
        return dict(physicalDeviceTag=self.device_tag, bootEpochTag=boot,
                    mainPid=int(pid), processStartTicks=int(fields[19]), apkSha256=apk)

    def stream(self, target):
        # Shell v2 without a PTY preserves binary stdout and keeps stderr separate.
        # No root, install, restart or on-device trace destination is used.
        try:
            subprocess.run(self.command + ["perfetto", "--txt", "-c", "-", "-o", "-"],
                           input=CONFIG.read_bytes(), stdout=target, stderr=subprocess.PIPE,
                           check=True, timeout=180)
        except (OSError, subprocess.SubprocessError):
            raise ValueError("Perfetto unavailable, interrupted or timed out") from None


def planned(schedule, ordinal):
    expected = seal(schedule["control"],schedule["candidate"],schedule["seed"],schedule["pairs"])
    require(expected == schedule, "Campaign seal mismatch")
    require(type(ordinal) is int and 0 <= ordinal < len(schedule["schedule"]), "Invalid capture ordinal")
    slot = schedule["schedule"][ordinal]
    cell = next(r for r in schedule["inventory"] if r["id"] == slot["cell"])
    require(cell["kind"] == "STEADY", "This trace duration covers a single steady arm only")
    return dict(**slot, captureOrdinal=ordinal, sealSha256=schedule["sealSha256"],
                **schedule[slot["arm"].lower()])


def collect(device, schedule, ordinal, root):
    scope = planned(schedule, ordinal)
    root.mkdir(mode=0o700, parents=True, exist_ok=False)
    result = dict(**scope, outcome="INCOMPLETE", physicalAcceptance="PENDING",
                  configSha256=digest(CONFIG))
    try:
        before = device.identity()
        require(before["apkSha256"] == scope["apkSha256"], "Installed APK differs from the sealed arm")
        result.update(before)
        pending = root / "scheduler.partial"
        with pending.open("xb") as out:
            device.stream(out)
        require(0 < pending.stat().st_size <= 268435456, "Empty or oversized trace")
        require(before == device.identity(), "APK, boot, device or app lifetime changed")
        final = root / "scheduler.perfetto-trace"
        pending.rename(final)
        result.update(outcome="CAPTURED_UNREVIEWED", traceSha256=digest(final),
                      schedulerTrace=dict(file=final.name, clock="BOOTTIME",mainPid=before["mainPid"]))
        return result
    finally:
        with (root/"capture.json").open("x") as out:
            json.dump(result, out, indent=2)


def inspect(root, arm, processor, schedule):
    result = json.loads((root/"capture.json").read_text())
    require(result["outcome"] == "CAPTURED_UNREVIEWED", "Capture was interrupted")
    scope = planned(schedule, arm["captureOrdinal"])
    require(all(result.get(k) == v for k,v in scope.items()), "Wrong schedule or ordinal")
    require(all(arm[k] == result[k] for k in ("cell","arm","pair","appSourceSha","apkSha256",
                                              "physicalDeviceTag","bootEpochTag")), "Arm identity changed")
    source = result["schedulerTrace"]
    require(source["file"] == "scheduler.perfetto-trace" and source["mainPid"] == result["mainPid"] and
            result["configSha256"] == digest(CONFIG) and digest(root/source["file"]) == result["traceSha256"],
            "Trace, process or configuration changed")
    start, end = arm["startMonotonicNs"], arm["endMonotonicNs"]
    require(type(start) is int and type(end) is int and end-start >= 120_000_000_000, "Short steady interval")
    # Pass the collected digest to the same reader used by physical confirmation.
    observed = scheduling.capture(root,dict(arm,artifacts={source["file"]:result["traceSha256"]}),result,processor)
    return dict(measurement=observed,scope="APP_CPU_WITH_SHARED_SERVICES_SEPARATE",physicalAcceptance="PENDING")


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("schedule",type=Path)
    parser.add_argument("directory",type=Path)
    mode=parser.add_subparsers(dest="mode",required=True)
    record=mode.add_parser("record")
    record.add_argument("--serial",required=True)
    record.add_argument("--adb",default="adb")
    record.add_argument("--ordinal",required=True,type=int)
    check=mode.add_parser("inspect")
    check.add_argument("--arm",type=Path,required=True)
    check.add_argument("--trace-processor",required=True)
    args=parser.parse_args()
    manifest=json.loads(args.schedule.read_text())
    if args.mode=="record":
        output=collect(Android(args.adb,args.serial),manifest,args.ordinal,args.directory)
    else:
        output=inspect(args.directory,json.loads(args.arm.read_text()),args.trace_processor,manifest)
    print(json.dumps(output,indent=2))
