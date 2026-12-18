"""Compare actual A3 candidate APK bytes against the immutable Build 1175 control."""
import argparse
import json
import re
from pathlib import Path
from apk_footprint_audit import audit, compare


def report(control, candidate, manifest, source_sha):
    if not re.fullmatch(r"[0-9a-f]{40}", source_sha):
        raise ValueError("Missing exact candidate source SHA")
    if manifest.get("build") != 1175 or manifest.get("runId") != 48545385681:
        raise ValueError("Unexpected A3 control identity")
    old = audit(control)
    if old["sha256"] != manifest.get("apkSha256") or old["apk_bytes"] != manifest.get("apkBytes"):
        raise ValueError("Build 1175 control APK bytes do not match the sealed identity")
    new = audit(candidate)
    delta = compare(new, old)
    abi_libraries = {}
    for abi in sorted(old["native_abis"].keys() | new["native_abis"].keys()):
        before = set(old["native_abis"].get(abi, {}).get("libraries", []))
        after = set(new["native_abis"].get(abi, {}).get("libraries", []))
        abi_libraries[abi] = {"added": sorted(after - before), "removed": sorted(before - after)}
    return {"schema": 1, "sourceSha": source_sha, "controlSourceSha": manifest["source"],
            "controlRunId": manifest["runId"], "controlBuild": manifest["build"],
            "control": old, "candidate": new, "delta": delta, "nativeLibraryDelta": abi_libraries,
            "scope": "APK_ZIP_BYTES_NOT_INSTALLED_FOOTPRINT_OR_PSS", "physicalAcceptance": "PENDING"}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--control", required=True, type=Path)
    p.add_argument("--candidate", required=True, type=Path)
    p.add_argument("--control-manifest", required=True, type=Path)
    p.add_argument("--source-sha", required=True)
    p.add_argument("--output", required=True, type=Path)
    args = p.parse_args()
    result = report(args.control, args.candidate, json.loads(args.control_manifest.read_text()), args.source_sha)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    print(f"A3 exact control 1175 APK delta={result['delta']['apk_bytes_delta']} bytes; physical PSS pending")


if __name__ == "__main__":
    main()
