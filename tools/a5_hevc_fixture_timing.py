#!/usr/bin/env python3
"""Compare decode timelines and segment access points in local clear HEVC test fixtures."""
import argparse
from bisect import bisect_right
from fractions import Fraction
import json
from pathlib import Path
import struct
import subprocess


def top_level_boxes(path):
    total = path.stat().st_size
    boxes = []
    with path.open("rb") as source:
        start = 0
        while start < total:
            source.seek(start)
            prefix = source.read(8)
            if len(prefix) != 8:
                raise ValueError("Truncated ISO BMFF box header")
            size, name = struct.unpack(">I4s", prefix)
            header = 8
            if size == 1:
                extended = source.read(8)
                if len(extended) != 8:
                    raise ValueError("Truncated large ISO BMFF box size")
                size, = struct.unpack(">Q", extended)
                header += 8
            elif size == 0:
                size = total - start
            if name == b"uuid":
                header += 16
            end = start + size
            if size < header or end > total:
                raise ValueError(f"Invalid ISO BMFF box interval at {start}")
            boxes.append((name.decode("ascii"), start, start + header, end))
            start = end
    return boxes


def probe(command):
    return json.loads(subprocess.run(command, check=True, capture_output=True, text=True, timeout=60).stdout)


def fixture(path, ffprobe, mp4dump):
    path = path.resolve(strict=True)
    if not path.is_file():
        raise ValueError("Use local synthetic regular files")
    boxes = top_level_boxes(path)
    names = [name for name, *_ in boxes]
    if not names or names[0] != "ftyp" or names.count("moov") != 1 or "moof" not in names:
        raise ValueError("Expected fragmented ISO BMFF with one initialization and media fragments")
    if names.index("moov") > names.index("moof"):
        raise ValueError("Initialization must precede fragmented media")
    if mp4dump:
        oracle_boxes = probe([mp4dump, "--format", "json", str(path)])
        if [box["name"] for box in oracle_boxes] != names:
            raise ValueError("Bento4 and the local box reader disagree on the top-level box layout")

    reference = probe([ffprobe, "-v", "error", "-protocol_whitelist", "file", "-show_packets", "-show_streams",
                       "-show_entries", "stream=codec_name,codec_tag_string,time_base:packet=pts,dts,duration,pos,size,flags",
                       "-of", "json", str(path)])
    streams = reference.get("streams", [])
    if len(streams) != 1 or streams[0].get("codec_name") != "hevc" or streams[0].get("codec_tag_string") not in ("hvc1", "hev1"):
        raise ValueError("Expected one clear HEVC video stream in the fixture")
    packets = reference.get("packets", [])
    if not packets:
        raise ValueError("No sample timing to compare")
    time_base = Fraction(streams[0]["time_base"])
    origin = int(packets[0]["dts"])
    data_intervals = []
    fragment = None
    fragment_count = 0
    for name, start, data_start, end in boxes:
        if name == "moof":
            fragment = start
            fragment_count += 1
        elif name == "mdat" and fragment is not None:
            data_intervals.append((data_start, end, fragment))
    starts = [start for start, _, _ in data_intervals]
    fragment_cuts = {}
    decode = []
    seen_pts = set()
    for row in packets:
        offset, size = int(row["pos"]), int(row["size"])
        interval = bisect_right(starts, offset) - 1
        if size <= 0 or interval < 0 or offset + size > data_intervals[interval][1]:
            raise ValueError("A sample lies outside its media data box")
        dts = (int(row["dts"]) - origin) * time_base
        pts = (int(row["pts"]) - origin) * time_base
        duration = int(row["duration"]) * time_base
        if duration <= 0 or pts in seen_pts or decode and dts <= decode[-1][0]:
            raise ValueError("Repeated or out-of-order decode ticks, repeated presentation ticks or missing duration")
        sync = "K" in row["flags"]
        decode.append((dts, pts, duration, sync))
        seen_pts.add(pts)
        fragment_cuts.setdefault(data_intervals[interval][2], (dts, sync))
    if len(fragment_cuts) != fragment_count:
        raise ValueError("At least one fragment has no sample")
    return {
        "file": path.name,
        "boxes": names,
        "samples": len(decode),
        "timeBase": str(time_base),
        "firstDecodeTick": origin,
        "fragmentStarts": [{"secondsFromFirstDts": str(at), "syncSample": sync}
                           for at, sync in fragment_cuts.values()],
        "bento4LayoutChecked": bool(mp4dump),
    }, decode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixtures", nargs="+", type=Path)
    parser.add_argument("--ffprobe", default="ffprobe")
    parser.add_argument("--mp4dump", help="Bento4 executable for an additional box-layout comparison")
    parser.add_argument("--require-equal-clock", action="store_true", help="Fail unless all relative sample schedules match")
    args = parser.parse_args()
    try:
        results = [fixture(path, args.ffprobe, args.mp4dump) for path in args.fixtures]
    except (OSError, subprocess.SubprocessError, ValueError, KeyError) as error:
        parser.exit(1, f"{error}\n")
    schedules = [items for _, items in results]
    sync_times = set.intersection(*(set(dts for dts, _, _, sync in items if sync) for items in schedules))
    same_clock = all(items == schedules[0] for items in schedules)
    print(json.dumps({"fixtures": [info for info, _ in results],
                      "equalRelativeSampleSchedules": same_clock,
                      "sharedSyncSampleDecodeTimesSeconds": [str(t) for t in sorted(sync_times)]}, indent=2))
    return int(args.require_equal_clock and not same_clock)


if __name__ == "__main__":
    raise SystemExit(main())
