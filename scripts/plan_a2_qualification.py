"""Separate A2 qualification identity; never relabel emulator evidence as physical."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re

SCHEMA = 1
CONTROL_SCOPE = "CLEAR_DECODER_REGRESSION_NOT_PHYSICAL_ACCEPTANCE"
INVENTORY = {(device, n) for device, feeds in (("phone", range(1, 9)), ("tv", (1, 4, 8))) for n in feeds}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(path):
    with Path(path).open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def hex_id(value, size):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{%d}" % size, value) is not None


def freeze_control(run_id, build, report_path, apk_path):
    """Seal the exact published app and distinct instrumentation identity."""
    require(isinstance(run_id, str) and run_id.isdecimal() and int(run_id)>0, "invalid run ID")
    require(type(build) is int and build > 0, "invalid build")
    report = json.loads(Path(report_path).read_text())
    for key in ("sourceSha", "appSourceSha", "testSourceSha"):
        require(hex_id(report.get(key), 40), "missing/invalid " + key)
    for key in ("apkSha256", "testApkSha256", "bundleSha256"):
        require(hex_id(report.get(key), 64), "missing/invalid " + key)
    require(report["sourceSha"] == report["testSourceSha"], "tooling/test source mismatch")
    require(report.get("qualification") == CONTROL_SCOPE and report.get("physical") == "PENDING",
            "unexpected control scope")
    require(digest(apk_path) == report["apkSha256"], "published APK digest differs")
    rows = report.get("feedResults", [])
    keys = [(r["device"], r["feeds"]) for r in rows]
    require(len(keys) == len(set(keys)) and set(keys) == INVENTORY, "incomplete device inventory")
    require(all(hex_id(r.get("fixtureSha256"), 64) and
                r.get("qualification") == "CLEAR_ACTUAL_DECODER_NOT_PHYSICAL" and
                type(r.get("cases")) is int and r["cases"] > 0 and
                type(r.get("overlapCases")) is int and r["overlapCases"] >= 0 for r in rows),
            "unqualified fixture evidence")
    require(sum(r["cases"] for r in rows) == report.get("cases") and
            sum(r["overlapCases"] for r in rows) == report.get("overlapCases"), "coverage count mismatch")
    require(sorted(report.get("a1ComposedRelayoutDevices", [])) == ["phone", "tv"],
            "missing exact relayout proof")
    app_build = report.get("originalAppBuild", build)
    if "independentApkReuse" in report:
        reuse = report["independentApkReuse"]
        require(reuse.get("originalSource") == report["appSourceSha"] and
                reuse.get("testSource") == report["testSourceSha"] and
                reuse.get("originalBuild") == app_build and
                reuse.get("stagedApks", {}).get("app/build/outputs/apk/debug/app-debug.apk") == report["apkSha256"] and
                reuse.get("stagedApks", {}).get("app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk") == report["testApkSha256"],
                "independent APK receipt mismatch")
    else:
        require(report["appSourceSha"] == report["sourceSha"] and app_build == build,
                "unproven separate app identity")
    require(type(app_build) is int and 0 < app_build <= build, "invalid original app build")
    return {"schema": SCHEMA, "kind": "A2_REGRESSION_CONTROL",
            "runId": run_id, "build": build, "originalAppBuild": app_build,
            "applicationId": "app.grandvisor", "versionCode": 100000 + 2 * app_build,
            "appSourceSha": report["appSourceSha"], "testSourceSha": report["testSourceSha"],
            "toolingSourceSha": report["sourceSha"], "apkSha256": report["apkSha256"],
            "testApkSha256": report["testApkSha256"], "bundleSha256": report["bundleSha256"],
            "publicationReportSha256": digest(report_path),
            "fixtures": sorted([{"device": r["device"], "feeds": r["feeds"],
                                 "fixtureSha256": r["fixtureSha256"], "cases": r["cases"],
                                 "overlapCases": r["overlapCases"]} for r in rows],
                               key=lambda r: (r["device"], r["feeds"])),
            "cases": report["cases"], "overlapCases": report["overlapCases"],
            "qualification": CONTROL_SCOPE, "physicalAcceptance": "PENDING",
            "historicalPhysicalReference": {"build": 1166,
                "sourceSha": "12f1647cf0584c3697e6ca98040c2fc26d431e16",
                "qualification": "HISTORICAL_DIFFERENT_APPLICATION_ID_NOT_PAIRED_CONTROL"}}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("run_id")
    p.add_argument("build", type=int)
    p.add_argument("report", type=Path)
    p.add_argument("apk", type=Path)
    p.add_argument("manifest", type=Path)
    p.add_argument("--verify", action="store_true")
    a = p.parse_args()
    actual = freeze_control(a.run_id, a.build, a.report, a.apk)
    if a.verify:
        require(json.loads(a.manifest.read_text()) == actual, "A2 frozen control changed")
    else:
        require(not a.manifest.exists(), "refuse to overwrite frozen control")
        a.manifest.write_text(json.dumps(actual, indent=2, sort_keys=True)+"\n")
    print("A2 exact regression control verified; physical acceptance PENDING")


if __name__ == "__main__":
    main()
