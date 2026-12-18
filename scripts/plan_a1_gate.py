"""Plan A1 local pre-dispatch gate. No network, APK assembly, or workflow dispatch.

A successful receipt attests only to frozen source and local test evidence.
Physical presentation, CI signature/ABI and performance gates remain separate.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

from verify_minified_native_packaging import ABIS, verify_elf, required_jni_symbols
from plan_v_phone_apk import REQUIRED_CLASSES as FOCUSED_JVM_CLASSES
from plan_t_phone_apk import test_count as focused_test_count

ITEMS = {f"A1-{n:02d}" for n in range(1, 41)}
COMPLETE = {"CODED", "NO_CHANGE_EVIDENCE", "EXPERIMENT_REJECTED"}
BASELINE = {"jvm": 1766, "rust": 143, "host": 580}
CONTROL_APK_SHA256 = "c313cfa68ed98d412f3d4badcabae00c299f69070343bcaf7c72322dfa22da4c"
FIXTURE_LABELS = {"hevc", "tiles", "baked-ts", "control"}
REQUIRED_JVM_CLASSES = {
    "app.grandvisor.SelectionPresentationTraceTest",
    "app.grandvisor.HudPresentationProbeTest",
    "app.grandvisor.PlanVTransportComparisonTest",
    "app.grandvisor.OriginRecoveryDataSourceTest",
    "app.grandvisor.tiled.ProgressiveReuseGateTest",
    "app.grandvisor.cast.CastSidecarMetadataLifecycleTest",
    "app.grandvisor.PlanVTransportSealedAttemptTest",
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def coding_inventory(rows):
    require(isinstance(rows, list), "expected checkpoint list")
    seen = set()
    complete = 0
    remaining = []
    for row in rows:
        key = row["id"]
        require(key in ITEMS and key not in seen, f"unexpected/duplicate checkpoint {key}")
        seen.add(key)
        state = row["coding"]
        require(state in COMPLETE | {"IN_PROGRESS", "BLOCKED", "NOT_STARTED"},
                f"unknown coding status {key}")
        require(isinstance(row.get("evidence"), str) and row["evidence"].strip(),
                f"missing disposition evidence {key}")
        require(isinstance(row.get("physical"), str) and row["physical"].strip(),
                f"missing independent physical status {key}")
        if state in COMPLETE:
            complete += 1
        else:
            remaining.append(key)
    require(seen == ITEMS, "checkpoint inventory incomplete")
    return {"coded": complete, "total": len(ITEMS), "remaining": sorted(remaining)}


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()


def frozen_source(root):
    require(not git(root, "status", "--porcelain", "--untracked-files=normal"), "source checkout is not clean")
    return {"commit": git(root, "rev-parse", "HEAD"), "tree": git(root, "rev-parse", "HEAD^{tree}")}


def read_fresh(path, started_ns):
    path = Path(path)
    require(path.is_file() and path.stat().st_mtime_ns >= started_ns, f"missing/stale evidence: {path}")
    return path.read_bytes()


def hash_bytes(data):
    return hashlib.sha256(data).hexdigest()


def fixture_inventory(specs):
    """Bind test input bytes rather than accepting a stale fixture directory name."""
    fixtures = {}
    for spec in specs:
        label, sep, value = spec.partition("=")
        require(sep and label in FIXTURE_LABELS and label not in fixtures, f"invalid fixture label {label}")
        path = Path(value).resolve()
        if label == "control":
            require(path.is_file(), "Build 1162 control APK missing")
            with path.open("rb") as stream:
                sha = hashlib.file_digest(stream, "sha256").hexdigest()
            require(sha == CONTROL_APK_SHA256, "Build 1162 control APK differs")
            fixtures[label] = {path.name: sha}
        else:
            require(path.is_dir(), f"fixture directory missing: {label}")
            entries = {}
            for file in sorted(path.rglob("*")):
                if file.is_file():
                    with file.open("rb") as stream:
                        entries[str(file.relative_to(path))] = hashlib.file_digest(stream, "sha256").hexdigest()
            require(entries, f"fixture inventory empty: {label}")
            fixtures[label] = entries
    require(set(fixtures) == FIXTURE_LABELS, "fixture inventory incomplete")
    return fixtures


def jvm_report(directory, started_ns, required_classes=None, minimum_count=None):
    required_classes = REQUIRED_JVM_CLASSES if required_classes is None else required_classes
    minimum_count = BASELINE["jvm"] if minimum_count is None else minimum_count
    cases = set()
    classes = set()
    hashes = {}
    count = 0
    for path in sorted(Path(directory).glob("TEST-*.xml")):
        data = read_fresh(path, started_ns)
        suite = ET.fromstring(data)
        require(suite.tag == "testsuite", f"invalid test suite: {path}")
        name = suite.attrib["name"]
        require(name not in classes, f"duplicate test suite: {name}")
        classes.add(name)
        require(all(int(suite.attrib.get(k, "-1")) == 0 for k in ("failures", "errors", "skipped")),
                f"nonpassing suite {name}")
        actual = suite.findall("testcase")
        require(int(suite.attrib["tests"]) == len(actual), f"test count differs: {name}")
        for case in actual:
            key = (case.attrib["classname"], case.attrib["name"])
            require(key not in cases and not any(case.find(k) is not None for k in ("failure", "error", "skipped")),
                    f"nonpassing/duplicate test {key}")
            cases.add(key)
        count += len(actual)
        hashes[path.name] = hash_bytes(data)
    require(required_classes <= classes, f"mandatory JVM test suites missing: {required_classes-classes}")
    require(count >= minimum_count, f"JVM coverage fell below pinned floor: {count}")
    return {"passed": count, "reports": hashes}


def focused_jvm_report(directory, started_ns):
    # Validate the exact CI SDK-filtered case inventory separately from the
    # wider local multi-SDK suite. A class silently excluded by Robolectric
    # must prevent dispatch rather than fail only after the emulator run.
    result = jvm_report(directory, started_ns, FOCUSED_JVM_CLASSES, 401)
    require(result["passed"] == focused_test_count(Path(directory)), "focused JVM count differs")
    return result


def host_report(text):
    matches = re.findall(r"^Ran (\d+) tests? in [\d.]+s\s*\n\s*OK\s*$", text, re.M)
    require(len(matches) == 1, "host suite did not report one clean summary")
    require(not re.search(r"^FAILED\b|^FAIL:|^ERROR:", text, re.M), "host errors reported")
    count = int(matches[0])
    require(count >= BASELINE["host"], "host coverage fell below pinned floor")
    return count


def rust_report(text):
    rows = re.findall(r"^test result: (\w+)\. (\d+) passed; (\d+) failed; (\d+) ignored; (\d+) measured; (\d+) filtered out;", text, re.M)
    require(rows and all(state == "ok" and all(int(x)==0 for x in (failed, ignored, measured, filtered))
                         for state, _, failed, ignored, measured, filtered in rows), "Rust failures/skip/filter")
    count = sum(int(row[1]) for row in rows)
    require(count >= BASELINE["rust"], "Rust coverage fell below pinned floor")
    return count


def gradle_report(text):
    require(re.search(r"^BUILD SUCCESSFUL\b", text, re.M) and not re.search(r"^BUILD FAILED\b", text, re.M),
            "Gradle did not succeed")
    for task in ("testDebugUnitTest", "compileDebugAndroidTestKotlin"):
        require(re.search(rf"^> Task :app:{task}(?: UP-TO-DATE| FROM-CACHE)?\s*$", text, re.M),
                f"Gradle task {task} missing or skipped")
    require(not re.search(r"^> Task :app:assemble\w*", text, re.M), "APK assembly was not a prebuild check")


def android_native_report(directory, text, started_ns):
    """Check the actual fresh Android-linked shared objects, not host-only Rust tests."""
    require(not re.search(r"^error(?:\[|:)|^note: If the build failed", text, re.M), "Android Rust build errors")
    require(len(re.findall(r"^\s*Finished `release` profile", text, re.M)) == len(ABIS),
            "Android Rust build did not finish all four targets")
    directory = Path(directory)
    require({str(p.relative_to(directory)) for p in directory.rglob("libpitwall_g0.so")} ==
            {f"{abi}/libpitwall_g0.so" for abi in ABIS}, "Android Rust ABI inventory incomplete")
    result = {}
    symbols = required_jni_symbols() | {"Java_app_grandvisor_tiled_NativeProgressiveDownload_deliveryUnitOwned"}
    for abi in ABIS:
        path = directory / abi / "libpitwall_g0.so"
        data = read_fresh(path, started_ns)
        verify_elf(data, abi, str(path))
        require(all(symbol.encode()+b"\0" in data for symbol in symbols), f"Android JNI symbols missing for {abi}")
        result[abi] = {"sha256": hash_bytes(data), "bytes": len(data)}
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("status", "start", "seal"))
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--receipt", type=Path)
    parser.add_argument("--jvm", type=Path)
    parser.add_argument("--focused-jvm", type=Path)
    parser.add_argument("--gradle", type=Path)
    parser.add_argument("--host", type=Path)
    parser.add_argument("--rust", type=Path)
    parser.add_argument("--android-native-log", type=Path)
    parser.add_argument("--android-native-abi", type=Path)
    parser.add_argument("--fixture", action="append", default=[], metavar="LABEL=PATH")
    args = parser.parse_args(argv)
    try:
        inventory = args.inventory.read_bytes()
        status = coding_inventory(json.loads(inventory))
        print(json.dumps(status, sort_keys=True))
        if args.action == "status":
            return 0
        require(status["coded"] == len(ITEMS), "not all coding checkpoints are closed")
        require(args.receipt is not None, "receipt path required")
        source = frozen_source(args.root)
        fixtures = fixture_inventory(args.fixture)
        if args.action == "start":
            require(not args.receipt.exists(), "start receipt already exists")
            args.receipt.write_text(json.dumps({"source": source, "inventory_sha256": hash_bytes(inventory),
                                                "started_ns": time.time_ns(), "state": "STARTED", "fixtures": fixtures}, indent=2))
            return 0
        receipt = json.loads(args.receipt.read_text())
        require(receipt["state"] == "STARTED" and receipt["source"] == source and
                receipt["inventory_sha256"] == hash_bytes(inventory) and receipt["fixtures"] == fixtures,
                "source/inventory/fixtures changed after test start")
        require(all(x is not None for x in (args.jvm, args.focused_jvm, args.gradle, args.host, args.rust, args.android_native_log, args.android_native_abi)), "all local test inputs required")
        started = receipt["started_ns"]
        logs = {name: read_fresh(getattr(args, name), started) for name in ("gradle", "host", "rust", "android_native_log")}
        gradle_report(logs["gradle"].decode())
        receipt.update(state="LOCAL_VERIFIED", jvm=jvm_report(args.jvm, started),
                       focused_jvm=focused_jvm_report(args.focused_jvm, started),
                       host=host_report(logs["host"].decode()), rust=rust_report(logs["rust"].decode()),
                       android_native=android_native_report(args.android_native_abi, logs["android_native_log"].decode(), started),
                       log_sha256={name: hash_bytes(value) for name, value in logs.items()},
                       physical="NOT_QUALIFIED", ci="NOT_RUN")
        require(frozen_source(args.root) == source, "source changed during verification")
        args.receipt.write_text(json.dumps(receipt, indent=2, sort_keys=True))
        return 0
    except (ValueError, KeyError, TypeError, OSError, ET.ParseError, subprocess.CalledProcessError) as error:
        print(f"A1 prebuild gate refused: {error}")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
