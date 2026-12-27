"""Inspect ONE local HEVC capture for opportunities to keep a camera moving.

This is a diagnostic, never runtime authority to fetch or reveal a camera.
Only numeric aggregates are exported. Do not mix different playback sessions.
"""
import argparse
import collections
import json
from pathlib import Path
import statistics


def _numbers(raw, sep=","):
    return tuple(int(n) for n in raw.split(sep)) if raw else ()


def analyze(paths):
    groups = collections.defaultdict(dict)
    conflicts = set()
    renditions = collections.defaultdict(set)
    initializations = collections.defaultdict(set)
    rates = {}
    incomplete = 0
    for path in paths:
        with path.open(encoding="utf-8", errors="replace") as f:
            for line in f:
                _, found, tail = line.partition("HEVC_ARCHIVE_V1 event=")
                if not found:
                    continue
                evt, _, text = tail.partition(" ")
                if evt not in ("HLS_MASTER", "HLS_INIT", "TILE_MAP", "TILE_PAYLOAD", "SOURCE_FRAGMENT"):
                    continue
                d = dict(t.split("=", 1) for t in text.split() if "=" in t)
                try:
                    if evt == "HLS_MASTER":
                        for fmt in d["formats"].split("|"):
                            fields = fmt.split("/")
                            if len(fields) >= 5 and fields[4].startswith(("hvc1.", "hev1.")):
                                size = _numbers(fields[0], "x")
                                if len(size) == 2 and min(size) > 0:
                                    renditions[size].add(int(d["feed"]))
                        continue
                    if evt == "HLS_INIT":
                        if (d.get("entry") in ("hev1", "hvc1") and d.get("protected") == "false"
                                and d.get("errors") == "0" and d.get("hvcC")):
                            size = _numbers(d["size"], "x")
                            if len(size) == 2 and min(size) > 0:
                                initializations[size].add(int(d["feed"]))
                        continue
                    key = tuple(int(d[k]) for k in ("atlas", "epoch", "group"))
                    if evt == "TILE_MAP":
                        if d.get("gridMatches") != "true":
                            conflicts.add(key)
                            continue
                        value = (_numbers(d["coded"],"x"), _numbers(d["cols"]), _numbers(d["rows"]),
                                 int(d["ctb"]), tuple(_numbers(cell,":") for cell in d["cells"].split("|")))
                    elif evt == "TILE_PAYLOAD":
                        value = (_numbers(d["perCellBytes"]), _numbers(d["fillerIndexes"]), int(d["samples"]))
                    else:
                        if d["timingComplete"] != "true" or d["protected"] != "false":
                            continue
                        lane = int(d["lane"])
                        feed = int(d["feed"])
                        timeline = tuple(int(d[k]) for k in ("startUs","durationUs","scale","baseDts","ticks","samples"))
                        if min(timeline[1], timeline[2], timeline[4], timeline[5], int(d["bytes"])) <= 0:
                            continue
                        value = (feed,timeline,_numbers(d["syncIndexes"]),int(d["bytes"]))
                        evt = ("source", lane)
                        if lane > 0:
                            rates[value] = int(d["bytes"]) * 8 / timeline[1]  # bits/us = Mbit/s
                    if groups[key].setdefault(evt,value) != value:
                        conflicts.add(key)
                except (KeyError,ValueError,OverflowError):
                    incomplete += 1
    shapes = collections.Counter()
    samples = {}
    fillers = total = credited = slots = 0
    for key, rec in groups.items():
        if key in conflicts or "TILE_PAYLOAD" not in rec:
            continue
        try:
            (w,h), cols, rows, ctb, cells = rec["TILE_MAP"]
            sizes, padding, n = rec["TILE_PAYLOAD"]
            if (min(w,h,ctb,n,*cols,*rows) <= 0 or not cells or len(cells) != len(cols)*len(rows)
                    or len(sizes) != len(cells) or min(sizes)<0 or len(set(padding)) != len(padding)
                    or any(k < 0 or k >= len(cells) for k in padding)
                    or (w+ctb-1)//ctb != sum(cols) or (h+ctb-1)//ctb != sum(rows)):
                raise ValueError
            occupied = {}
            base = None
            spare = []
            for i,(source,part,x,y) in enumerate(cells):
                if (x,y) != (i%len(cols),i//len(cols)):
                    raise ValueError
                if i in padding:
                    spare.append((min(cols[x]*ctb,w-sum(cols[:x])*ctb),min(rows[y]*ctb,h-sum(rows[:y])*ctb)))
                    continue
                feed,clock,sync,_ = rec[("source",source)]
                if clock[-1] != n or not sync or (base and (clock,sync) != base):
                    raise ValueError
                base = clock,sync
                occupied[i] = (feed,part,sizes[i])
            if not occupied:
                raise ValueError
        except (KeyError,ValueError):
            incomplete += 1
            continue
        shapes.update(spare)
        total += sum(sizes)
        fillers += sum(sizes[i] for i in padding)
        slots += len(spare)
        credited += bool(spare)
        samples[key] = ((key[1:],w,h,cols,rows,ctb,base),occupied,set(padding))
    # Require the actual alternate output for this same group, not just a
    # count of duplicate tiles. Never infer a hit, authorization or timing.
    matches = []
    for k,(grid,old,holes) in samples.items():
        if not holes:
            continue
        for j,(other,new,remaining) in samples.items():
            if (grid == other and remaining < holes and all(new.get(i)==slot for i,slot in old.items())
                    and {x[0] for x in new.values()} > {x[0] for x in old.values()}):
                matches.append(dict(coded=list(grid[1:3]), existingCells=len(old),
                                    extraCells=len(holes-remaining), unchangedCellPayloadSizes=True))
                break
    return dict(scope="OFFLINE_GEOMETRY_ONLY", mapsWithMatchedPayload=len(samples), mapsWithPadding=credited,
                paddingCells=slots, paddingShapes={f"{w}x{h}":v for (w,h),v in sorted(shapes.items())},
                paddingBytes=fillers, totalTileBytes=total, sameGroupAlternatives=matches,
                secondaryFragments=len(rates), medianSecondaryMbps=statistics.median(rates.values()) if rates else None,
                advertisedHevcFeedCounts={f"{w}x{h}":len(v) for (w,h),v in sorted(renditions.items())},
                observedClearInitFeedCounts={f"{w}x{h}":len(v) for (w,h),v in sorted(initializations.items())},
                conflictingGroups=len(conflicts), incomplete=incomplete)


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs",type=Path,nargs="+",help="Text logs from one run")
    print(json.dumps(analyze(parser.parse_args().logs),indent=2))
