#!/usr/bin/env python3
"""Prepare the static CAF receiver for HTTPS hosting. Contains no credentials or media."""
import argparse
import pathlib
import re
import shutil

root = pathlib.Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser()
parser.add_argument('--output-dir', type=pathlib.Path, required=True)
args = parser.parse_args()
args.output_dir.mkdir(parents=True, exist_ok=True)
source = root / 'web' / 'cast'
entries = ('index.html', 'receiver.mjs')
static_import = re.compile(r'''(?:\bfrom\s*|\bimport\s*)['"](\.[^'"]+\.mjs)['"]''')
pending = list(entries)
copied = set()
while pending:
    name = pending.pop()
    if name in copied:
        continue
    path = source / name
    if not path.is_file() or path.parent.resolve() != source.resolve():
        raise SystemExit(f"Receiver dependency is missing or outside web/cast: {name}")
    copied.add(name)
    if name.endswith('.mjs'):
        for dependency in static_import.findall(path.read_text(encoding='utf-8')):
            resolved = (pathlib.PurePosixPath(name).parent / dependency).as_posix()
            if resolved.startswith('../'):
                raise SystemExit(f"Receiver dependency escapes package: {name} -> {dependency}")
            pending.append(resolved)
for name in sorted(copied):
    shutil.copyfile(source / name, args.output_dir / name)
(args.output_dir / '.nojekyll').touch()
print(f'CAST_RECEIVER_PACKAGE_READY files={len(copied) + 1} modules={len(copied) - 1} destination={args.output_dir}')
