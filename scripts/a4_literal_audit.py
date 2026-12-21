"""Review inventory. Reads every tracked source and candidate file, never emits secret values."""
import collections
import hashlib
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SIGNALS = {
    "eventIdentity":r"(?<![.\w])1(?:_?[0-9]){9}L?\b",
    "modelOrBrand":r"\bBuild\.(?:DEVICE|MODEL|HARDWARE|BRAND|MANUFACTURER)\b|\b(?:SM-[A-Z]\d+|TCL|G09|S22|Pixel [0-9])\b",
    "absolutePath":r"(?:/home/|/workspace/|/Users/|/storage/emulated/|/sdcard/|/tmp/|/data/local/tmp/)",
    "host":r"https?://[a-zA-Z0-9]|\b(?:192\.168|127\.0|10\.\d+)\.\d+\.\d+",
    "season":r"(?<![\w.])(?:19[5-9]|20[0-9])\d\b|\.\.(?:19|20)\d\d\b",
    "timing":r"(?:sleep|delay|timeout|withTimeoutOrNull|postDelayed|waitFor|timeoutMs|debounce)\s*\(\s*[0-9]|\b[A-Za-z_]*(?:Ms|_MS|_NS|_US)\s*(?:=|<=?|>=?)\s*\d",
    "resourceLimit":r"\b\w*(?:MAX_|MIN_|BUDGET|LIMIT|CAPACITY|CACHE|_SIZE|_BYTES)\w*\s*[:=][^\n]*?\d|\b\d+L?\s*\*\s*1024",
    "dimensions":r"\b(?:1920|1080|1280|720|540|3840|2160)[fLp]?\b",
    "credentialAssignment":r'''(?i)\b(?:password|secret|private_key|api_key|access_token)\s*[:=]\s*["'][^"'$]{6,}["']''',
    "numeric":r"(?<![\w.])\d[\d_]*(?:\.\d+)?[fFL]?\b"
}
PATTERNS = {k:re.compile(v) for k,v in SIGNALS.items()}


def scope(path):
    if path.startswith(('app/src/test/', 'app/src/androidTest/', 'macrobenchmark/', 'tools/fixtures/')):
        return 'test'
    if path.startswith(('app/src/main/', 'native/', 'web/')):
        return 'runtime-tree'
    if path.startswith(('docs/', 'branding/')) or path.endswith('.md'):
        return 'docs'
    return 'build-tools-other'


def audit():
    paths = subprocess.check_output(['git','ls-files','-z','--cached','--others','--exclude-standard'],cwd=ROOT).decode().split('\0')
    rows = []
    totals = collections.defaultdict(collections.Counter)
    for name in sorted(set(paths)-{''}):
        path = ROOT / name
        if path.is_symlink() or not path.is_file():
            rows.append(dict(path=name, kind="symlink-or-missing"))
            continue
        data = path.read_bytes()
        row = dict(path=name, scope=scope(name), size=len(data), sha256=hashlib.sha256(data).hexdigest())
        rows.append(row)
        try:
            lines = None if b'\0' in data else data.decode('utf-8').splitlines()
        except UnicodeError:
            lines = None
        if lines is None:
            row.update(kind='binary')
            continue
        findings = collections.defaultdict(list)
        for i,line in enumerate(lines,1):
            if line.lstrip().startswith(('//','/*','# ')):
                continue
            for key,pattern in PATTERNS.items():
                if pattern.search(line):
                    findings[key].append(i)
        row.update(kind='text', lines=len(lines), signals=dict(findings))
        totals[row['scope']].update({k:len(v) for k,v in findings.items()})
    return dict(files=len(rows), kinds=dict(collections.Counter(r['kind'] for r in rows)),
                lines=sum(r.get('lines',0) for r in rows), signals=totals, inventory=rows)


if __name__ == '__main__':
    print(json.dumps(audit(),indent=2))
