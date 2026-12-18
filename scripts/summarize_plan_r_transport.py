#!/usr/bin/env python3
"""Fail closed on missing samples, protocol fallback, or payload identity mismatch."""
import argparse
import hashlib
import json
import math
from collections import defaultdict
from pathlib import Path

SIZE = 4 * 1024 * 1024
SHA = hashlib.sha256((bytes(range(251)) * (SIZE // 251 + 1))[:SIZE]).hexdigest()

def percentile(values, q):
    return sorted(values)[max(0, math.ceil(len(values) * q) - 1)]

def summarize(rows, samples):
    if not 1 <= samples <= 30:
        raise ValueError("invalid sample count")
    buckets = defaultdict(dict)
    expected = {(p,c,m,r) for p in ("1.1","2","3") for c in ("shared","per-stream")
                for m in ("cold","warm") for r in (1,2,4)}
    for row in rows:
        key = (row["protocol"], row["condition"], row["mode"], row["ranges"])
        i = row["trial"]
        if (key not in expected or i not in range(samples) or i in buckets[key] or
            row["engine"] != "rust-reqwest" or row["bytes"] != SIZE or row["sha256"] != SHA or
            not 0 <= row["firstByteMinMs"] <= row["firstByteMaxMs"] <= row["wallMs"]):
            raise ValueError("invalid or duplicate transport evidence")
        buckets[key][i] = row["wallMs"]
    if set(buckets) != expected or any(len(v) != samples for v in buckets.values()):
        raise ValueError("incomplete protocol/condition/mode/range matrix")
    return {"scope": "SYNTHETIC_HOST_TLS_ONLY", "physicalAndroid": "NOT_MEASURED",
            "samplesPerCell": samples, "p99Qualified": False,
            "cells": [{"protocol": k[0], "condition": k[1], "mode": k[2], "ranges": k[3],
                       "count": len(v), "p50Ms": percentile(list(v.values()), .5),
                       "p95Ms": percentile(list(v.values()), .95),
                       "p99Ms": percentile(list(v.values()), .99)}
                      for k,v in sorted(buckets.items())]}

if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--samples", type=int, required=True)
    args=parser.parse_args()
    print(json.dumps(summarize([json.loads(x) for x in args.jsonl.read_text().splitlines() if x.strip()],
                               args.samples), indent=2))
