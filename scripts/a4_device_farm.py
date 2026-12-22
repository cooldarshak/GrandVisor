"""One Samsung hardware fixture run. Default inventory mode never uploads or schedules."""
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
import zipfile

REGION = "us-west-2"
JOB_MINUTES = 10
MIN_REMAINING = 3 * JOB_MINUTES
TESTS = {
    "AvcPhasedTransportAndroidTest": 1,
    "AvcTemporalDecoderAndroidTest": 14,
    "HevcComposedPlaybackInstrumentationTest": 1,
}
APP = Path("app/build/outputs/apk/debug/app-debug.apk")
TEST = Path("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")


class LabError(Exception):
    pass


def call(action, **params):
    # Avoid retrying ScheduleRun if the service accepted it but its reply was lost.
    args = ["aws", "devicefarm", action, "--region", REGION, "--output", "json", "--no-cli-pager"]
    if params:
        args += ["--cli-input-json", json.dumps(params)]
    env = dict(os.environ)
    if action in ("create-upload", "schedule-run"):
        env["AWS_MAX_ATTEMPTS"] = "1"
    result = subprocess.run(args, capture_output=True, env=env, timeout=90)
    if result.returncode:
        # CLI errors can contain principal and resource identifiers.
        raise LabError(f"AWS {action} failed. Check region, project access and stack permissions.")
    return json.loads(result.stdout or b"{}")


def remaining():
    value = (call("get-account-settings")["accountSettings"].get("trialMinutes") or {}).get("remaining")
    return value if type(value) in (int, float) and math.isfinite(value) and value >= 0 else None


def inventory():
    phones = []
    for d in call("list-devices")["devices"]:
        version = str(d.get("os", "")).split(".")[0]
        if (d.get("platform") == "ANDROID" and d.get("type") == "PHYSICAL" and d.get("formFactor") == "PHONE"
                and d.get("fleetType") == "PUBLIC" and d.get("manufacturer", "").lower() == "samsung"
                and version.isdigit() and int(version) >= 12 and d.get("availability") in ("AVAILABLE", "HIGHLY_AVAILABLE")
                and re.fullmatch(r"arn:aws:devicefarm:us-west-2::device:[\w-]+", d.get("arn", ""))):
            phones.append(d)
    return sorted(phones, key=lambda d: ("s22 ultra" not in d["name"].lower(),
                                        "galaxy s" not in d["name"].lower(), d["name"], d["arn"]))


def check_trial(project):
    value = remaining()
    if value is None or value < MIN_REMAINING:
        raise LabError("Trial balance missing or below the safety reserve. No run requested.")
    if any(run.get("status") != "COMPLETED" for run in call("list-runs", arn=project)["runs"]):
        raise LabError("Another run in this project is still active.")


def upload(project, apk, kind, uploads):
    upload = call("create-upload", projectArn=project, name=apk.name, type=kind)["upload"]
    arn = upload["arn"]
    uploads.append(arn)
    url = urlsplit(upload["url"])
    if url.scheme != "https" or not (url.hostname or "").endswith(".amazonaws.com"):
        raise LabError("Unexpected upload destination.")
    with apk.open("rb") as data:
        request = Request(upload["url"], data=data, method="PUT",
                          headers={"Content-Length": str(apk.stat().st_size)})
        with urlopen(request, timeout=120) as response:
            if response.status != 200:
                raise LabError("APK transfer failed.")
    for _ in range(60):
        status = call("get-upload", arn=arn)["upload"]["status"]
        if status == "SUCCEEDED":
            return arn
        if status == "FAILED":
            break
        time.sleep(5)
    raise LabError("Device Farm did not accept the test files.")


def run_args(project, phone, app, test):
    return dict(projectArn=project, name="GrandVisor-A4-" + os.getenv("GITHUB_RUN_ID", "local"),
                appArn=app,
                deviceSelectionConfiguration=dict(maxDevices=1, filters=[
                    dict(attribute="ARN", operator="EQUALS", values=[phone["arn"]])]),
                test=dict(type="INSTRUMENTATION", testPackageArn=test, parameters={
                    "filter": ",".join("app.grandvisor.tiled." + cls for cls in TESTS)}),
                executionConfiguration=dict(jobTimeoutMinutes=JOB_MINUTES, videoCapture=False,
                                            accountsCleanup=True, appPackagesCleanup=True))


def verify(run):
    counters = run.get("counters") or {}
    if (run.get("result") != "PASSED" or run.get("totalJobs") != 1 or run.get("completedJobs") != 1
            or counters.get("passed") != sum(TESTS.values()) or counters.get("total") != sum(TESTS.values())):
        raise LabError("The run did not verify every required test on one device. Inspect the private AWS run.")
    print("All 16 generated media checks passed on one physical phone. F1 playback is unverified.")


def main(mode):
    if mode not in ("inventory", "fixtures"):
        raise LabError("Use inventory or fixtures.")
    project = os.environ["GV_FARM_PROJECT"]
    if not re.fullmatch(r"arn:aws:devicefarm:us-west-2:\d{12}:project:[\w-]+", project):
        raise LabError("Invalid Device Farm project.")
    if call("get-project", arn=project)["project"]["arn"] != project:
        raise LabError("Wrong Device Farm project.")
    print("Remaining trial minutes:", remaining(), flush=True)
    phones = inventory()
    print("Available public Samsung Android 12+ phones:", len(phones))
    for device in phones[:8]:
        print(device["name"], "Android", device["os"])
    if mode == "inventory":
        return
    if not phones or os.environ.get("GITHUB_RUN_ATTEMPT") != "1":
        raise LabError("No available phone or duplicate run attempt. Start a fresh dispatch.")
    with zipfile.ZipFile(APP) as apk:
        if "lib/arm64-v8a/libpitwall_g0.so" not in apk.namelist():
            raise LabError("ARM64 Rust engine missing.")
    with zipfile.ZipFile(TEST) as apk:
        if not {"assets/hevc_tizen_cmaf_grid.mp4", "assets/long-phase-0.m3u8", "assets/long-phase-1.m3u8"}.issubset(apk.namelist()):
            raise LabError("Missing generated media.")
    check_trial(project)
    uploads = []
    try:
        app = upload(project, APP, "ANDROID_APP", uploads)
        test = upload(project, TEST, "INSTRUMENTATION_TEST_PACKAGE", uploads)
        check_trial(project)
        print("Requesting a single device:", phones[0]["name"], flush=True)
        run = call("schedule-run", **run_args(project, phones[0], app, test))["run"]
        arn = run["arn"]
        try:
            deadline = time.monotonic() + 20 * 60
            while run.get("status") != "COMPLETED":
                if time.monotonic() >= deadline:
                    raise LabError("Queue or execution timed out.")
                time.sleep(15)
                run = call("get-run", arn=arn)["run"]
            print("Result:", run.get("result"), "Counters:", run.get("counters"),
                  "Device minutes:", run.get("deviceMinutes"))
            verify(run)
        finally:
            if run.get("status") != "COMPLETED":
                call("stop-run", arn=arn)
    finally:
        for arn in uploads:
            try:
                call("delete-upload", arn=arn)
            except Exception:
                print("Upload cleanup unconfirmed. Check the Device Farm project.")


if __name__ == "__main__":
    try:
        main(sys.argv[1] if len(sys.argv) > 1 else "inventory")
    except LabError as exc:
        sys.exit(str(exc))
    except Exception as exc:
        sys.exit("Device Farm error (" + type(exc).__name__ + "). Check the private console before retrying.")
