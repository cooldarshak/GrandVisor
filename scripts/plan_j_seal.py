#!/usr/bin/env python3
"""Seal exported app log segments before analysis; never manufacture measurements."""
import argparse
import json
from pathlib import Path
import check_pitwall_diagnostic_bundle as diag
import plan_i_physical as identity
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--root",type=Path,required=True);p.add_argument("--manifest",type=Path,required=True);p.add_argument("--output",type=Path,required=True);a=p.parse_args()
    root=a.root.resolve();data=json.loads(a.manifest.read_text())
    if a.output.resolve()==a.manifest.resolve():raise ValueError("retain original capture manifest")
    for r in data["captures"]:
        paths=[identity.safe_path(root,x) for x in r["logs"]]
        if not paths or len(set(paths))!=len(paths):raise ValueError("missing/duplicate segments")
        observed={str(x.relative_to(root)):diag.digest(x) for x in paths}
        if "logSha256" in r and r["logSha256"]!=observed:raise ValueError("existing seal differs")
        r["logSha256"]=observed
    with a.output.open("x") as stream:json.dump(data,stream,indent=2)
    return 0
if __name__=="__main__":raise SystemExit(main())
