"""Compare all shipped GrandVisor JNI declarations and compiled invoke sites.
This is static coverage only. Invocation and consumption require runtime receipts.
"""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import re
import subprocess
from verify_native_hot_path_symbols import METHOD, application_required, required

CLASS = re.compile(r"^  Class descriptor\s+: 'L([^;]+);'")
NAME = re.compile(r"^\s+name\s+: '([^']+)'")
CALL = re.compile(r"\|[0-9a-f]+: invoke-[^ ]+ \{[^}]*\}, L(app/grandvisor/[\w/$]+);\.(\w+):")
SCALAR = re.compile(r"_(nativeWidth|card_width)$|_A2CardProbe_")


def symbol(owner, method):
    return "Java_" + owner.replace("/", "_") + "_" + method


def audit(lines, expected):
    owner = method = None
    declarations = Counter()
    calls = defaultdict(Counter)
    for line in lines:
        if line.startswith("  Class descriptor"):
            match = CLASS.match(line)
            owner = match[1] if match else None
            method = None
        if not owner or not owner.startswith("app/grandvisor/"):
            continue
        if "name " in line and (name := NAME.match(line)):
            method = name[1]
        elif "NATIVE" in line and line.lstrip().startswith("access") and method:
            declarations[symbol(owner, method)] += 1
        elif "invoke-" in line and (call := CALL.search(line)):
            name = symbol(*call.groups())
            if name in expected or SCALAR.search(name):
                calls[name][owner+"."+str(method)] += 1
    declared = set(declarations)
    return dict(scope="COMPILED_CALL_SITES_ONLY", runtime="UNVERIFIED",
                declared=len(declared), missing=sorted(expected-declared),
                unexpected=sorted(declared-expected),
                duplicated=sorted(k for k,v in declarations.items() if v != 1),
                unused=sorted(declared-calls.keys()),
                retiredScalar=sorted(k for k in declared | calls.keys() if SCALAR.search(k)),
                sites=dict(sorted(calls.items())))


def debug_symbols(src):
    expected = application_required(src/"main/java")
    for path in (src/"debug/java").rglob("*.java"):
        source = path.read_text()
        if not METHOD.search(source):
            continue
        package = re.search(r"^package\s+([.\w]+);", source, re.MULTILINE)[1]
        expected.update(required(source, symbol(package.replace(".", "/")+"/"+path.stem,"")))
    for root in ("main/java", "debug/java"):
        for path in (src/root).rglob("*.kt"):
            source = path.read_text()
            for name in re.findall(r"\bexternal\s+fun\s+(\w+)\s*\(", source):
                package = re.search(r"^package\s+([.\w]+)", source, re.MULTILINE)[1]
                expected.add(symbol(package.replace(".", "/")+"/"+path.stem, name))
    return expected


# These adapters have host or instrumentation callers only. Production AVC
# uses copyI420; the single-plane reference remains in the host comparison.
PROBE_ONLY = {"Java_app_grandvisor_NativePlanRHttp_open",
              "Java_app_grandvisor_NativeSessionShadow_nativeRecoveryAdmission",
              "Java_app_grandvisor_tiled_NativeAvcSequence_copyPlane"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk",type=Path)
    parser.add_argument("--dexdump",default="dexdump")
    args = parser.parse_args()
    expected = debug_symbols(Path(__file__).resolve().parents[1]/"app/src")
    with subprocess.Popen([args.dexdump,"-n","-d",str(args.apk)],stdout=subprocess.PIPE,
                          text=True, errors="replace") as proc:
        report = audit(proc.stdout,expected)
        if proc.wait():
            raise SystemExit("DEX inspection failed")
    report["probeOnlyWithoutAppCallers"] = sorted(set(report["unused"]) & PROBE_ONLY)
    report["unclassifiedUnused"] = sorted(set(report["unused"]) - PROBE_ONLY)
    print(json.dumps(report,indent=2))
    if report["unclassifiedUnused"] or not report["sites"] or any(report[k] for k in ("missing","unexpected","duplicated","retiredScalar")):
        raise SystemExit("Native declaration mismatch or retired scalar detected")


if __name__ == "__main__":
    main()
