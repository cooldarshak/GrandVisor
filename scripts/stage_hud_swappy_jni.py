"""Stage one stripped Swappy build and prove both APKs package its exact bytes."""
import hashlib
import json
import pathlib
import re
import sys
import zipfile
from verify_minified_native_packaging import ABIS, verify_elf

LIBS = ("libpitwall_hud_swappy.so", "libc++_shared.so")
EXPECTED = {f"{abi}/{lib}" for abi in ABIS for lib in LIBS}
SYMBOLS = tuple(b"Java_app_grandvisor_HudSwappy_native" + name + b"\0"
                for name in (b"Open", b"Swap", b"Close"))

def fingerprint(data):
    return {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}

def valid_sha(sha):
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected exact Git source SHA")

def stage(root, dest, manifest, sha):
    valid_sha(sha)
    root, dest, manifest = map(pathlib.Path, (root, dest, manifest))
    if dest.exists() or manifest.exists():
        raise ValueError("Refusing to reuse a staged directory or manifest")
    if not root.is_dir():
        raise ValueError(f"Missing stripped native build outputs: {root}")
    found = {}
    for lib in LIBS:
        for path in root.rglob(lib):
            key = path.parent.name + "/" + lib
            if not path.is_file() or key not in EXPECTED or key in found:
                raise ValueError(f"Unexpected or duplicate native input: {path}")
            found[key] = path
    if set(found) != EXPECTED:
        raise ValueError(f"Missing canonical JNI inputs: {sorted(EXPECTED - found.keys())}")
    payloads = {}
    for key, path in sorted(found.items()):
        data = path.read_bytes()
        abi, lib = key.split("/")
        verify_elf(data, abi, str(path))
        if lib == LIBS[0] and not all(symbol in data for symbol in SYMBOLS):
            raise ValueError(f"Missing staged Swappy JNI entry point: {path}")
        payloads[key] = data
    dest.mkdir(parents=True, exist_ok=False)
    for key, data in payloads.items():
        target = dest / key
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    evidence = {"sourceSha": sha, "native": {key: fingerprint(data) for key, data in payloads.items()}}
    manifest.parent.mkdir(parents=True, exist_ok=True)
    manifest.write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n")
    return evidence

def verify(manifest, sha, *apks):
    valid_sha(sha)
    expected = json.loads(pathlib.Path(manifest).read_text())
    if expected.get("sourceSha") != sha or set(expected.get("native", {})) != EXPECTED or len(apks) != 2:
        raise ValueError("Staged source SHA, ABI inventory or APK pair mismatch")
    for path in apks:
        with zipfile.ZipFile(path) as apk:
            names = [n for n in apk.namelist() if any(n.endswith("/" + lib) for lib in LIBS)]
            if set(names) != {"lib/" + key for key in EXPECTED} or len(names) != len(EXPECTED):
                raise ValueError(f"Packaged canonical native inventory mismatch: {path}")
            for key in sorted(EXPECTED):
                actual = fingerprint(apk.read("lib/" + key))
                if actual != expected["native"][key]:
                    raise ValueError(f"Canonical JNI byte mismatch: {path} {key}: {actual} != {expected['native'][key]}")
    return {"sourceSha": sha, "native": expected["native"], "apkCount": len(apks), "exactBytes": True}

if __name__ == "__main__":
    if len(sys.argv) != 6 or sys.argv[1] not in ("stage", "verify"):
        raise SystemExit("usage: stage_hud_swappy_jni.py stage ROOT DEST MANIFEST SHA | verify MANIFEST SHA DEBUG_APK BENCHMARK_APK")
    print(json.dumps(globals()[sys.argv[1]](*sys.argv[2:]), indent=2, sort_keys=True))
