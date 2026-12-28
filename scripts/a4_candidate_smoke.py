"""Open the signed-out token form without entering data, or verify signed candidate receipts offline."""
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
            "tv31-standard": ("x86", True, "LEANBACK_LAUNCHER"),
            "tv31-lowram": ("x86", True, "LEANBACK_LAUNCHER")}
FORM_LINK = "Use a token instead"
MAX_DOWN = 5


def adb(*args, timeout=20):
    return subprocess.run(["adb", "-e", *args], check=True, timeout=timeout,
                          stdout=subprocess.PIPE, text=True).stdout.strip()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def installed_digest(temp):
    """Read the installed file on Android. Retry transport failures only."""
    base, = adb("shell", "pm", "path", PACKAGE).splitlines()
    require(re.fullmatch(r"package:/data/app/(?:[A-Za-z0-9_.=+~-]+/)+base\.apk", base),
            "Missing base APK")
    path = base.removeprefix("package:")
    for attempt in range(2):
        try:
            line = adb("shell", "sha256sum", path, timeout=60)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            if attempt == 0:
                time.sleep(1)
            continue
        fields = line.split()
        require(len(fields) == 2 and fields[1] == path and re.fullmatch(r"[0-9a-f]{64}", fields[0]),
                "Invalid installed APK digest response")
        return fields[0]

    # Older images can lack sha256sum. A failed pull must never leave a
    # partial file that can be mistaken for a successful verification.
    with tempfile.TemporaryDirectory(dir=temp) as tmp:
        installed = Path(tmp) / "installed.apk"
        adb("pull", path, str(installed), timeout=120)
        return digest(installed)


def hierarchy():
    # Never persist UI contents or logcat with the public receipt.
    path = "/data/local/tmp/grandvisor-smoke.xml"
    adb("shell", "rm", "-f", path)
    try:
        adb("shell", "uiautomator", "dump", path)
        return ET.fromstring(adb("exec-out", "cat", path))
    finally:
        adb("shell", "rm", "-f", path)


def labelled(tree, text):
    return [node for node in tree.iter("node") if node.get("package") == PACKAGE
            and text in (node.get("text"), node.get("content-desc"))]


def action(tree, text):
    # Compose can put the accessible label on a child of the clickable button.
    parents = {child: node for node in tree.iter() for child in node}
    buttons = set()
    for node in labelled(tree, text):
        while node is not None and node.get("package") == PACKAGE and node.get("enabled") == "true":
            if node.get("clickable") == "true":
                buttons.add(node)
                break
            node = parents.get(node)
    return next(iter(buttons)) if len(buttons) == 1 else None


def form_visible(tree):
    return (not labelled(tree, FORM_LINK) and action(tree, "Use token") is not None
            and any(node.get("package") == PACKAGE and node.get("password") == "true"
                    and node.get("enabled") == "true" for node in tree.iter("node")))


def has_focus(tree, label):
    target = action(tree, label)
    return target is not None and [n for n in tree.iter("node") if n.get("focused") == "true"] == [target]


def wait_ui(predicate, message, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            tree = hierarchy()
            if predicate(tree):
                return tree
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass  # A transitioning window can prevent a complete hierarchy dump.
        time.sleep(.5)
    raise RuntimeError(message)


def check_activity(pid):
    activities = adb("shell", "dumpsys", "activity", "activities")
    require(re.search(r"(?:mResumedActivity|topResumedActivity)[:=].*app\.grandvisor/"
                      r"(?:app\.grandvisor)?\.MainActivity\b", activities)
            and adb("shell", "pidof", PACKAGE) == pid, "MainActivity did not stay resumed")


def open_form(report, pid):
    tv = report["leanback"]
    tree = wait_ui(lambda t: action(t, "Sign in") is not None and
                   (tv or action(t, FORM_LINK) is not None), "Missing signed-out controls", 60)
    report["stage"] = "signed-out-input"
    if tv:
        # Only move focus until the exact local action owns it. Never activate
        # Sign in or Receive from phone, even if the initial focus changes.
        for steps in range(MAX_DOWN + 1):
            if has_focus(tree, FORM_LINK):
                if steps:
                    break
                # Even a restored focus needs an observed navigation step.
                check_activity(pid)
                adb("shell", "input", "keyevent", "KEYCODE_DPAD_UP")
                wait_ui(lambda t: has_focus(t, "Sign in") or has_focus(t, "Receive from phone"),
                        "D-pad did not leave the local form link")
            require(steps < MAX_DOWN, "D-pad did not focus the local form link")
            check_activity(pid)
            adb("shell", "input", "keyevent", "KEYCODE_DPAD_DOWN")
            tree = wait_ui(lambda t: bool(labelled(t, FORM_LINK) or labelled(t, "Sign in")),
                           "Lost signed-out controls")
        check_activity(pid)
        adb("shell", "input", "keyevent", "KEYCODE_DPAD_CENTER")
        report.update(inputMethod="DPAD_CENTER", downPresses=steps, linkFocused=True)
    else:
        target = action(tree, FORM_LINK)
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", target.get("bounds", ""))
        require(bounds, "Missing form link bounds")
        left, top, right, bottom = map(int, bounds.groups())
        require(left < right and top < bottom, "Empty form link bounds")
        check_activity(pid)
        adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
        report.update(inputMethod="TAP")
    report["stage"] = "signed-out-form"
    wait_ui(form_visible, "Local password form did not open")
    time.sleep(2)
    check_activity(pid)
    report.update(formObserved=True, resumedPid=int(pid))


def check_input(row):
    require(row.get("formObserved") is True and type(row.get("pid")) is int and row["pid"] > 0
            and type(row.get("resumedPid")) is int and row["resumedPid"] == row["pid"],
            "Missing form or process continuity")
    if row["leanback"]:
        require(row.get("inputMethod") == "DPAD_CENTER" and row.get("linkFocused") is True
                and type(row.get("downPresses")) is int and 1 <= row["downPresses"] <= MAX_DOWN,
                "Missing D-pad evidence")
    else:
        require(row.get("inputMethod") == "TAP", "Missing phone tap")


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


def review_pair(paths, standard_tv=None):
    rows = [json.loads(path.read_text()) for path in paths]
    require(len(rows) == 2 and {row["device"] for row in rows} == {"phone31", "tv31-lowram"},
            "One phone and one Android TV receipt required")
    if standard_tv is not None:
        standard = json.loads(standard_tv.read_text())
        require(standard["device"] == "tv31-standard", "Missing standard TV launch")
        low = next(row for row in rows if row["device"] == "tv31-lowram")
        require(1_000_000 <= low["memoryKiB"] <= 2_200_000 < standard["memoryKiB"],
                "TV profiles do not have distinct memory budgets")
        rows.append(standard)
    for row in rows:
        require(row["stage"] == "complete" and row["result"] == "SIGNED_OUT_LAUNCH_OBSERVED",
                "Incomplete launch")
        check_device(row)
        check_install(row)
        check_input(row)
    identity = {}
    for key in ("commit", "run", "attempt", "artifactId", "expectedSha256", "versionName", "versionCode"):
        require(rows[0][key] and all(row[key] == rows[0][key] for row in rows[1:]), "Different or missing " + key)
        identity[key] = rows[0][key]
    return dict(identity, scope="SIGNED_OUT_EMULATOR_FORM_ONLY",
                devices={row["device"]: row["category"] for row in rows},
                inputs={row["device"]: row["inputMethod"] for row in rows})


def launch_activity(report):
    # Launcher filters need not declare DEFAULT. Resolve with the device's
    # launcher category, then start that verified component like the launcher.
    activity = report["component"]
    category = report["category"]
    output = adb("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
                 "-c", "android.intent.category." + category, "-n", activity, timeout=60)
    lines = [line.strip() for line in output.splitlines()]
    require("Status: ok" in lines, "Launcher failed: " + " | ".join(lines)[:600])
    pid = adb("shell", "pidof", PACKAGE)
    require(pid.isdecimal(), "Missing application process")
    return pid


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
    memory = re.search(r"^MemTotal:\s+(\d+)\s+kB",adb("shell","cat","/proc/meminfo"),re.M)
    require(memory is not None, "No guest memory receipt")
    report.update(memoryKiB=int(memory.group(1)), api=adb("shell", "getprop", "ro.build.version.sdk"),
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
    report["installedSha256"] = installed_digest(temp)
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
    pid = launch_activity(report)
    report.update(stage="signed-out-ui", pid=int(pid))
    open_form(report, pid)
    check_input(report)
    report.update(stage="complete", result="SIGNED_OUT_LAUNCH_OBSERVED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pair", nargs=2, type=Path, metavar=("PHONE_JSON", "TV_JSON"))
    parser.add_argument("--standard-tv", type=Path)
    args = parser.parse_args()
    if args.pair:
        try:
            print(json.dumps(review_pair(args.pair,args.standard_tv), indent=2))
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
