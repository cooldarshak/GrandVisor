#!/usr/bin/env python3
"""List remaining product routes alongside the A2 physical campaign. No pass or promotion inference."""
import argparse
from collections import Counter
import json
from pathlib import Path
import subprocess
from plan_a31_capture import Android, PACKAGE
from plan_v_phone_instrumentation import cases, verify
from plan_a2_qualification import digest, hex_id, require

COMMON = (
    "catalogue", "auth-refresh", "entitlement-denial", "live-timing", "replay", "live",
    "direct", "multiple-decoder", "protected-playback", "programme-audio", "captions", "radio",
    "background-return", "bluetooth", "cast", "relay", "network-change", "source-removal",
    "packet-loss", "low-storage", "restart", "long-race", "accessibility", "text-scaling",
    "presets", "backup-restore", "cold-start", "input-latency", "record-replay-clip",
    "hidden-player-retirement", "trim-pressure", "repeat-entry", "upper-feed-limit",
)
DEVICES = {
    "S22_ULTRA": ("touch", "rotation", "pip", "external-display", "cast-sender", "wifi-mobile"),
    "TCL_G09": ("remote-focus", "amlogic-codec-recreation", "cast-receiver", "tv-cadence"),
    "FOLDABLE": ("fold-unfold", "surface-resize"),
}


def inventory():
    return [f"{device}/{case}" for device, specific in DEVICES.items()
            for case in (specific if device == "FOLDABLE" else
                         COMMON + specific + tuple(f"single-{n}" for n in (1,2,3,4,5,7,8)))]


def review(records, root, source, apk):
    require(hex_id(source,40) and hex_id(apk,64), "expected exact source and APK")
    pending = set(inventory())
    history, tags, artifacts = {}, {}, set()
    for r in records:
        case = r["case"]
        require(case in pending or case in history, "unknown case")
        device = case.split("/")[0]
        require(r.get("appSourceSha") == source and r.get("apkSha256") == apk, "stale source or APK")
        tag = r["physicalDeviceTag"]
        require(isinstance(tag,str) and tag.strip() and tags.setdefault(device,tag) == tag
                and list(tags.values()).count(tag) == 1, "device changed or substituted")
        outcome = r["outcome"]
        require(outcome in ("OBSERVED", "FAILED", "UNAVAILABLE", "CANCELLED"), "invalid outcome")
        require(outcome == "OBSERVED" or str(r.get("reason") or "").strip(), "missing reason")
        file = (root/r["artifact"]).resolve()
        require(file.is_relative_to(root.resolve()) and file.is_file() and file.stat().st_size > 0
                and digest(file) == r["sha256"] and r["sha256"] not in artifacts, "missing, changed or reused capture")
        artifacts.add(r["sha256"])
        history.setdefault(case, []).append(outcome)
        if outcome == "OBSERVED":
            pending.discard(case)
        else:
            pending.add(case)
    return dict(cases=len(inventory()), latest=Counter(v[-1] for v in history.values()),
                history=history, remaining=sorted(pending), physicalAcceptance="PENDING",
                scope="RECEIPT_COVERAGE_ONLY", promotion="NONE")


RUNNER = PACKAGE + ".test/app.grandvisor.tiled.MinifiedNativeProofRunner"


def installed_pair(device):
    return dict(apkSha256=device.apk_digest(PACKAGE), testApkSha256=device.apk_digest(PACKAGE+".test"),
                bootEpochTag=device.boot_epoch(), deviceTag=device.device_tag)


def run_fixture(device, candidate, source, directory, invoke=subprocess.run):
    require(hex_id(source,40) and candidate.get("sourceSha")==source and
            candidate.get("testSourceSha",source)==source, "Source differs from verified candidate metadata")
    keys=("apkSha256","testApkSha256")
    require(all(hex_id(candidate.get(k),64) for k in keys), "Missing candidate APK or test APK identity")
    identity=installed_pair(device)
    require(all(candidate[k]==identity[k] for k in keys), "Installed app or tests differ from candidate")
    directory.mkdir(parents=True,exist_ok=False)
    rows=[]
    identity_changed=False
    expected=cases()
    for ordinal,case in enumerate(expected,1):
        path=directory/f"{ordinal:02d}.txt"
        command=device.command+["am","instrument","-w","-r","-e","class",case,RUNNER]
        reason=None
        with path.open("wb") as log:
            try:
                result=invoke(command,stdout=log,stderr=subprocess.STDOUT,timeout=120,check=False)
                if result.returncode:
                    reason="INSTRUMENTATION_EXITED"
            except subprocess.TimeoutExpired:
                reason="INSTRUMENTATION_TIMEOUT"
            except OSError:
                reason="ADB_UNAVAILABLE"
        try:
            identity_changed=installed_pair(device)!=identity
        except ValueError:
            identity_changed=True
        if identity_changed:
            reason="DEVICE_OR_APK_CHANGED"
        if reason is None:
            try:
                verify(path.read_text(errors="replace"),[case])
            except ValueError:
                reason="MISSING_FAILED_OR_SKIPPED_CASE"
        rows.append(dict(case=case,outcome="OBSERVED" if reason is None else "FAILED",reason=reason,
                         artifact=path.name,sha256=digest(path)))
        if identity_changed:
            break
        # Preserve completed rows even if the client itself is interrupted.
        checkpoint=directory/"checkpoint.json"
        temporary=checkpoint.with_suffix(".tmp")
        temporary.write_text(json.dumps(dict(sourceSha=source,installed=identity,cases=rows),indent=2))
        temporary.replace(checkpoint)
    return dict(scope="LOCAL_ANDROID_FIXTURE_ONLY",physicalAcceptance="PENDING",
                sourceSha=source,installed=identity,cases=rows,remaining=expected[len(rows):],
                outcome="OBSERVED" if not identity_changed and all(r["outcome"]=="OBSERVED" for r in rows)
                    else "INCOMPLETE",promotion="NONE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes=parser.add_mutually_exclusive_group()
    modes.add_argument("--receipts", type=Path)
    modes.add_argument("--run-installed-fixtures", type=Path, metavar="CANDIDATE_JSON")
    parser.add_argument("--adb",default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--output",type=Path)
    parser.add_argument("--source")
    parser.add_argument("--apk")
    args = parser.parse_args()
    if args.run_installed_fixtures:
        if not args.serial or not args.output:
            parser.error("--run-installed-fixtures requires --serial and --output")
        result=run_fixture(Android(args.adb,args.serial),json.loads(args.run_installed_fixtures.read_text()),
                           args.source,args.output)
        (args.output/"summary.json").write_text(json.dumps(result,indent=2))
    elif args.receipts:
        result = review(json.loads(args.receipts.read_text()),args.receipts.parent,args.source,args.apk)
    else:
        result = inventory()
    print(json.dumps(result,indent=2))
    if args.run_installed_fixtures and result["outcome"]!="OBSERVED":
        raise SystemExit(1)
