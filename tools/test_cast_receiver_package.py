#!/usr/bin/env python3
"""Verify the exact staged CAF receiver contains its complete local module graph."""
if not __debug__:
    raise RuntimeError("Verification requires Python assertions. Run without -O or PYTHONOPTIMIZE.")

import pathlib
import re
import argparse
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser()
parser.add_argument("--package-dir", type=pathlib.Path)
args = parser.parse_args()

def verify(staged):
    assert (staged / "index.html").is_file()
    assert (staged / "overtake-receiver.mjs").is_file()
    imports = re.compile(r'''(?:\bfrom\s*|\bimport\s*)['"](\.[^'"]+\.mjs)['"]''')
    pending, visited = ["receiver.mjs"], set()
    while pending:
        module = pending.pop()
        if module in visited:
            continue
        visited.add(module)
        path = staged / module
        assert path.is_file(), f"Missing packaged dependency: {module}"
        for specifier in imports.findall(path.read_text(encoding="utf-8")):
            dependency = (pathlib.PurePosixPath(module).parent / specifier).as_posix()
            assert not dependency.startswith("../"), f"Dependency escapes package: {module} -> {specifier}"
            pending.append(dependency)
        subprocess.run(["node", "--check", str(path)], check=True)
    assert visited == {p.name for p in staged.glob("*.mjs")}, "Package contains unreferenced or unvalidated modules"
if args.package_dir:
    verify(args.package_dir)
else:
    with tempfile.TemporaryDirectory() as directory:
        staged = pathlib.Path(directory) / "site"
        result = subprocess.run(
            ["python3", str(ROOT / "tools/package_cast_receiver.py"), "--output-dir", str(staged)],
            check=True, capture_output=True, text=True,
        )
        assert "CAST_RECEIVER_PACKAGE_READY" in result.stdout
        verify(staged)
print("CAST_RECEIVER_PACKAGE_SMOKE_PASS: staged entry and complete local module graph")
