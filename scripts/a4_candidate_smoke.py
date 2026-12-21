"""Launch the downloaded signed APK on a fresh candidate emulator without signing in."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET


PACKAGE = "app.grandvisor"
TEMP = Path(os.environ["RUNNER_TEMP"])


def adb(*args, timeout=20):
    return subprocess.run(["adb", "-e", *args], check=True, timeout=timeout,
                          stdout=subprocess.PIPE, text=True).stdout.strip()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def ready():
    # Never persist UI contents or logcat with the public receipt.
    path = "/data/local/tmp/grandvisor-smoke.xml"
    adb("shell", "rm", "-f", path)
    adb("shell", "uiautomator", "dump", path)
    tree = ET.fromstring(adb("exec-out", "cat", path))
    return any(node.get("package") == PACKAGE and node.get("enabled") == "true"
               and "Sign in" in (node.get("text"), node.get("content-desc"))
               for node in tree.iter("node"))


def smoke(report):
    report["stage"] = "download"
    folder = TEMP / "signed-candidate"
    apk, = folder.glob("*.apk")
    require(re.fullmatch(r"grandvisor-tv-1\.0\.\d+\.apk", apk.name), "Unexpected APK name")
    report.update(apk=apk.name, downloadedSha256=digest(apk))
    require(report["downloadedSha256"] == report["expectedSha256"] and
            (folder / "SHA256SUMS").read_text() == f"{report['expectedSha256']}  {apk.name}\n",
            "Candidate differs from signing job")

    report["stage"] = "device"
    report.update(api=adb("shell", "getprop", "ro.build.version.sdk"),
                  abi=adb("shell", "getprop", "ro.product.cpu.abi"),
                  build=adb("shell", "getprop", "ro.build.fingerprint"),
                  boot=adb("shell", "cat", "/proc/sys/kernel/random/boot_id"))
    features = adb("shell", "pm", "list", "features").splitlines()
    tv = "feature:android.software.leanback" in features
    require(report["api"] == "31" and report["abi"] == os.environ["SMOKE_ABI"]
            and features and tv == (report["device"] == "tv31-lowram"), "Wrong emulator profile")

    report["stage"] = "install"
    require("Success" in adb("install", str(apk), timeout=120).splitlines(), "Installation failed")
    report["stage"] = "installed-bytes"
    base, = adb("shell", "pm", "path", PACKAGE).splitlines()
    require(base.startswith("package:/data/app/") and base.endswith("/base.apk"), "Missing base APK")
    with tempfile.TemporaryDirectory(dir=TEMP) as tmp:
        installed = Path(tmp) / "installed.apk"
        adb("pull", base.removeprefix("package:"), str(installed), timeout=120)
        report["installedSha256"] = digest(installed)
        require(report["installedSha256"] == report["expectedSha256"], "Installed APK mismatch")

    report["stage"] = "launch"
    category = "LEANBACK_LAUNCHER" if tv else "LAUNCHER"
    launch = adb("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
                 "-c", "android.intent.category." + category, "-p", PACKAGE, timeout=60)
    require("Status: ok" in launch.splitlines(), "Launcher failed")
    pid = adb("shell", "pidof", PACKAGE)
    require(pid.isdecimal(), "Missing application process")
    report.update(stage="signed-out-ui", category=category, pid=int(pid))
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        try:
            if ready():
                break
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass  # A transitioning window can prevent a complete hierarchy dump.
        time.sleep(1)
    else:
        raise RuntimeError("Sign-in screen did not become ready")
    time.sleep(2)
    activities = adb("shell", "dumpsys", "activity", "activities")
    require(re.search(r"(?:mResumedActivity|topResumedActivity)[:=].*app\.grandvisor/"
                      r"(?:app\.grandvisor)?\.MainActivity\b", activities)
            and adb("shell", "pidof", PACKAGE) == pid, "MainActivity did not stay resumed")
    report.update(stage="complete", result="SIGNED_OUT_LAUNCH_OBSERVED")


if __name__ == "__main__":
    report = dict(result="INCOMPLETE", commit=os.environ["GITHUB_SHA"], device=os.environ["SMOKE_DEVICE"],
                  artifactId=os.environ["CANDIDATE_ARTIFACT_ID"], expectedSha256=os.environ["CANDIDATE_SHA256"])
    try:
        smoke(report)
    finally:
        (TEMP / "smoke-result.json").write_text(json.dumps(report, indent=2) + "\n")
