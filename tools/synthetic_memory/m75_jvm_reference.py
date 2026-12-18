#!/usr/bin/env python3
"""Compare production JVM clear reference to actual Rust output on the same synthetic inputs."""
import argparse
import json
import tempfile
import pathlib
import subprocess

from m75_native_fixture import CASES, verify, require, run, REPO

SOURCES = (
    "CmafBoxInspector ExactNumberCompat HevcBitstream HevcParameterSets "
    "HevcAccessUnitInspector HevcClearCmafFragmentWriter HevcClearCmafGridComposer ClearMediaDigest PlanSRapEvidence "
    "HevcClearCmafInitSegmentWriter HevcFeedCompatibility HevcFragmentCompatibility "
    "HevcFragmentSequenceCompatibility HevcFragmentTimelineAlignment HevcFrameRate "
    "HevcOutputParameterSetWriter HevcParameterSetCompatibility HevcPictureIdentityCompatibility "
    "HevcPictureSequenceAligner HevcSliceHeaderParser HevcSliceHeaderRewriter "
    "HevcSourceCellComposerModel HevcStreamAlignmentAnalyzer HevcTileStreamAssembler "
    "HevcTizenGridComposer ProtectedValueFingerprint ProtectedHevcSampleLayout "
    "HevcArchiveAtlasPlan HevcRectangleAreaBound HevcMixedArchiveAtlasPlan HevcUniformArchiveLayout"
).split()


def main():
    p = argparse.ArgumentParser()
    p.add_argument("fixture", type=pathlib.Path)
    p.add_argument("--compile-only", action="store_true", help="compile before expensive native fixture work")
    p.add_argument("jar", type=pathlib.Path)
    p.add_argument("--compile", action="store_true")
    args = p.parse_args()
    root = args.fixture.resolve()
    jar = args.jar.resolve()
    if args.compile or args.compile_only:
        src = REPO / "app/src/main/java/app/grandvisor/tiled"
        tool = REPO / "tools/synthetic_memory"
        # Commit the reference fixture so a shallow checkout can run the comparison.
        previous = (tool / "fixtures/LegacyMixedAtlasPlan.kt").read_bytes()
        with tempfile.TemporaryDirectory(prefix="m75-legacy-") as tmp:
            legacy = pathlib.Path(tmp) / "LegacyMixedAtlasPlan.kt"
            source = previous.decode("utf-8")
            require(source.count("HevcMixedArchiveAtlasPlan") == 1, "unexpected legacy rename sites")
            require(source.startswith("package app.historical.tiled\n"), "unexpected legacy package")
            legacy.write_text(source.replace("package app.historical.tiled\n", "package app.grandvisor.tiled\n", 1)
                              .replace("HevcMixedArchiveAtlasPlan", "LegacyMixedAtlasPlan"))
            run(["kotlinc", *[src / (name + ".kt") for name in SOURCES], legacy,
                 tool / "M75HostDebugShim.kt", tool / "M75HostUnreachableNativeShim.kt",
                 tool / "M75JvmReferenceProbe.kt", "-include-runtime", "-d", jar])
    if args.compile_only:
        return
    report = json.loads((root / "report.json").read_text())
    require(report["status"] == "PASS", "native proof must pass first")
    head = run(["git", "-C", REPO, "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    require(report["source_commit"] == head, "native and JVM checkout must match")
    out = root / "jvm-reference"
    out.mkdir(exist_ok=False)
    run(["java", "-jar", str(jar), "planner", str(root / "inputs" / "mixed")])
    results, failures = {}, {}
    for name, spec in CASES.items():
        count, cols, rows, mixed = spec
        inputs = root / "inputs" / ("mixed" if mixed else "uniform")
        proc = subprocess.run(["java", "-jar", str(jar), str(inputs), str(out), name,
                               str(count), str(cols), str(rows), str(mixed).lower(),
                               str(report["fps"])], capture_output=True, text=True)
        (out / f"{name}.log").write_text(proc.stdout + proc.stderr)
        print(proc.stdout + proc.stderr, end="", flush=True)
        try:
            require(proc.returncode == 0, f"reference process exit {proc.returncode}")
            # Native and reference both compare independently with original source
            # pixels, absolute timestamps, and standalone GOPs, not file-byte identity.
            results.update(verify(root / "inputs", out, {name: spec},
                                  tuple(report["tile"]), report["fps"]))
        except (ValueError, subprocess.CalledProcessError, OSError) as exc:
            failures[name] = str(exc)
    result = {"scope": "clear synthetic native/JVM reference parity; no Android or DRM proof",
              "source_commit": head, "tile": report["tile"], "fps": report["fps"],
              "cases": results, "failures": failures, "status": "FAIL" if failures else "PASS"}
    (out / "report.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, indent=2), flush=True)
    require(not failures, "one or more JVM reference cases failed")


if __name__ == "__main__":
    main()
