"""Verify the complete NativeHotPath ABI against both signed and full ELF exports."""
import pathlib
import re
import sys

METHOD = re.compile(r"\bnative\s+\w+(?:\[\])?\s+(\w+)\s*\(")

PREFIX = "Java_app_grandvisor_tiled_NativeHotPath_"

def required(source, prefix=PREFIX):
    names = METHOD.findall(source)
    if not names or len(set(names)) != len(names):
        raise ValueError("Missing or overloaded JNI declarations")
    return {prefix + name for name in names}


def application_required(root):
    """Check every Java JNI adapter, including the isolated playback process."""
    symbols = set()
    adapters = set()
    for path in root.rglob("*.java"):
        source = path.read_text()
        if not METHOD.search(source):
            continue
        package = re.search(r"^package\s+([.\w]+);", source, re.MULTILINE)
        if not package:
            raise ValueError(f"Missing package in {path}")
        adapters.add(path.stem)
        prefix = "Java_" + package.group(1).replace(".", "_") + "_" + path.stem + "_"
        symbols.update(required(source, prefix))
    expected = {"NativeHotPath", "NativeStitchingEngine", "NativeSessionShadow",
                "PlanA23ReplayProbeActivity", "PlanA25RustStream", "NativePlanRHttp", "NativeProgressiveDownload"}
    if expected - adapters:
        raise ValueError("Missing JNI adapters: " + ", ".join(sorted(expected - adapters)))
    return symbols

def verify(source, exports):
    symbols = {line.split()[-1] for line in exports.splitlines() if line.split()}
    missing = required(source) - symbols
    if missing:
        raise ValueError("Missing JNI exports: " + ", ".join(sorted(missing)))

if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit("Expected a source file or source root and at least one symbol table")
    root = pathlib.Path(sys.argv[1])
    declarations = application_required(root) if root.is_dir() else required(root.read_text())
    for filename in sys.argv[2:]:
        try:
            exports = pathlib.Path(filename).read_text()
            missing = declarations - {line.split()[-1] for line in exports.splitlines() if line.split()}
            if missing:
                raise ValueError("Missing JNI exports: " + ", ".join(sorted(missing)))
        except ValueError as error:
            sys.exit(f"{filename}: {error}")
    print(f"{len(declarations)} declared JNI methods found in each supplied symbol table")
