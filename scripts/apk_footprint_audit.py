"""APK footprint evidence from real ZIP entries; not a runtime memory measurement."""
import argparse
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile

def audit(path):
    path = Path(path)
    categories = {}
    abis = {}
    with ZipFile(path) as apk:
        entries = [entry for entry in apk.infolist() if not entry.is_dir()]
        names = {entry.filename for entry in entries}
        if len(names) != len(entries) or "AndroidManifest.xml" not in names or "classes.dex" not in names:
            raise ValueError("Not an unambiguous application APK")
        for entry in entries:
            name = entry.filename
            parts = name.split("/")
            if len(parts) == 3 and parts[0] == "lib" and name.endswith(".so"):
                category = "native"
                abi = abis.setdefault(parts[1], {"libraries": [], "compressed_bytes": 0, "raw_bytes": 0})
                abi["libraries"].append(parts[2])
                abi["compressed_bytes"] += entry.compress_size
                abi["raw_bytes"] += entry.file_size
            elif name.startswith("classes") and name.endswith(".dex") and "/" not in name:
                category = "dex"
            elif name.startswith("res/") or name == "resources.arsc":
                category = "resources"
            elif name.startswith("assets/"):
                category = "assets"
            else:
                category = "other"
            item = categories.setdefault(category, {"entries": 0, "compressed_bytes": 0, "raw_bytes": 0})
            item["entries"] += 1
            item["compressed_bytes"] += entry.compress_size
            item["raw_bytes"] += entry.file_size
        for abi in abis.values():
            abi["libraries"].sort()
    with path.open("rb") as file:
        sha256 = hashlib.file_digest(file, "sha256").hexdigest()
    size = path.stat().st_size
    return {"apk_bytes": size, "sha256": sha256, "categories": categories, "native_abis": abis,
            "zip_headers_signatures_alignment_bytes": size - sum(v["compressed_bytes"] for v in categories.values())}

def compare(current, baseline):
    return {
        "apk_bytes_delta": current["apk_bytes"] - baseline["apk_bytes"],
        "category_compressed_bytes_delta": {
            name: current["categories"].get(name, {}).get("compressed_bytes", 0) -
                  baseline["categories"].get(name, {}).get("compressed_bytes", 0)
            for name in sorted(current["categories"].keys() | baseline["categories"].keys())
        },
        "added_abis": sorted(current["native_abis"].keys() - baseline["native_abis"].keys()),
        "removed_abis": sorted(baseline["native_abis"].keys() - current["native_abis"].keys()),
    }

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--debug", required=True, type=Path)
    parser.add_argument("--benchmark", required=True, type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    debug, benchmark = audit(args.debug), audit(args.benchmark)
    result = {"debug": debug, "r8_benchmark": benchmark,
              "benchmark_minus_debug": compare(benchmark, debug),
              "baseline972": None, "debug_minus_baseline972": None,
              "limitations": "Benchmark is release-equivalent but separately configured. ZIP sizes are not installed footprint or process memory. No APK size optimization claim."}
    if args.baseline:
        result["baseline972"] = audit(args.baseline)
        result["debug_minus_baseline972"] = compare(debug, result["baseline972"])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"debug APK bytes={debug['apk_bytes']} R8 benchmark APK bytes={benchmark['apk_bytes']}")
    if args.baseline:
        print(f"Debug vs Build 972 delta={result['debug_minus_baseline972']['apk_bytes_delta']} bytes")

if __name__ == "__main__":
    main()
