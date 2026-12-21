"""Launch a signed candidate, or review two smoke-result.json receipts offline with --pair."""
import argparse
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
PROFILES = {"phone31": ("x86_64", False, "LAUNCHER"),
            "tv31-lowram": ("x86", True, "LEANBACK_LAUNCHER")}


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


def check_device(report):
    abi, tv, category = PROFILES[report["device"]]
    require(report["api"] == "31" and report["abi"] == abi and report["leanback"] is tv
            and report["category"] == category, "Wrong emulator profile or launcher")


def check_install(report):
    require(report["component"] in (PACKAGE + "/.MainActivity", PACKAGE + "/" + PACKAGE + ".MainActivity"),
            "Unexpected launcher component")
    version = report["versionName"]
    require(re.fullmatch(r"1\.0\.\d+", version) and report["apk"] == f"grandvisor-tv-{version}.apk"
            and report["versionCode"] == 100_000 + int(version.split(".")[-1]), "Installed version mismatch")
    require(re.fullmatch(r"[a-f0-9]{64}", report["expectedSha256"]) and
            report["installedSha256"] == report["downloadedSha256"] == report["expectedSha256"],
            "Installed APK mismatch")


def review_pair(paths):
    rows = [json.loads(path.read_text()) for path in paths]
    require(len(rows) == 2 and {row["device"] for row in rows} == set(PROFILES),
            "One phone and one Android TV receipt required")
    for row in rows:
        require(row["stage"] == "complete" and row["result"] == "SIGNED_OUT_LAUNCH_OBSERVED",
                "Incomplete launch")
        check_device(row)
        check_install(row)
    identity = {}
    for key in ("commit", "run", "attempt", "artifactId", "expectedSha256", "versionName", "versionCode"):
        require(rows[0][key] and rows[0][key] == rows[1][key], "Different or missing " + key)
        identity[key] = rows[0][key]
    return dict(identity, scope="SIGNED_OUT_EMULATOR_LAUNCH_ONLY",
                devices={row["device"]: row["category"] for row in rows})


def smoke(report, temp):
    report["stage"] = "download"
    folder = temp / "signed-candidate"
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
    require(report["abi"] == os.environ["SMOKE_ABI"], "Wrong emulator ABI")
    require(any(line.startswith("feature:") for line in features), "Missing feature inventory")
    report.update(leanback="feature:android.software.leanback" in features,
                  category=PROFILES[report["device"]][2])
    check_device(report)

    report["stage"] = "install"
    require("Success" in adb("install", str(apk), timeout=120).splitlines(), "Installation failed")
    report["stage"] = "installed-bytes"
    base, = adb("shell", "pm", "path", PACKAGE).splitlines()
    require(base.startswith("package:/data/app/") and base.endswith("/base.apk"), "Missing base APK")
    with tempfile.TemporaryDirectory(dir=temp) as tmp:
        installed = Path(tmp) / "installed.apk"
        adb("pull", base.removeprefix("package:"), str(installed), timeout=120)
        report["installedSha256"] = digest(installed)
    package = adb("shell", "dumpsys", "package", PACKAGE)
    intent = ("-a", "android.intent.action.MAIN", "-c", "android.intent.category." + report["category"],
              "-p", PACKAGE)
    resolved = adb("shell", "cmd", "package", "resolve-activity", "--brief", *intent)
    version = re.search(r"(?m)^\s*versionName=(\S+)", package)
    code = re.search(r"(?m)^\s*versionCode=(\d+)", package)
    require(resolved and version and code, "Missing installed version or launcher")
    report.update(component=resolved.splitlines()[-1], versionName=version[1], versionCode=int(code[1]))
    check_install(report)

    report["stage"] = "launch"
    launch = adb("shell", "am", "start", "-W", *intent, timeout=60)
    require("Status: ok" in launch.splitlines(), "Launcher failed")
    pid = adb("shell", "pidof", PACKAGE)
    require(pid.isdecimal(), "Missing application process")
    report.update(stage="signed-out-ui", pid=int(pid))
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
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pair", nargs=2, type=Path, metavar=("PHONE_JSON", "TV_JSON"))
    args = parser.parse_args()
    if args.pair:
        try:
            print(json.dumps(review_pair(args.pair), indent=2))
        except (OSError, KeyError, TypeError, ValueError, RuntimeError) as error:
            parser.error(str(error))
        raise SystemExit(0)
    temp = Path(os.environ["RUNNER_TEMP"])
    report = dict(result="INCOMPLETE", commit=os.environ["GITHUB_SHA"], device=os.environ["SMOKE_DEVICE"],
                  run=os.environ["GITHUB_RUN_ID"], attempt=os.environ["GITHUB_RUN_ATTEMPT"],
                  artifactId=os.environ["CANDIDATE_ARTIFACT_ID"], expectedSha256=os.environ["CANDIDATE_SHA256"])
    try:
        smoke(report, temp)
    finally:
        (temp / "smoke-result.json").write_text(json.dumps(report, indent=2) + "\n")
