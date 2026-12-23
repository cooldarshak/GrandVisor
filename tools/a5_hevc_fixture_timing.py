#!/usr/bin/env python3
"""Compare decode timelines and segment access points in local clear HEVC test fixtures."""
import argparse
from bisect import bisect_right
from fractions import Fraction
import json
from pathlib import Path
import struct
import subprocess
from tempfile import TemporaryDirectory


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


def decoded_frames(path, ffmpeg):
    result = subprocess.run([ffmpeg, "-nostdin", "-v", "error", "-xerror", "-err_detect", "explode",
                             "-protocol_whitelist", "file", "-threads", "1", "-i", str(path),
                             "-map", "0:v:0", "-fps_mode", "passthrough", "-threads", "1",
                             "-c:v", "rawvideo", "-f", "framehash", "-hash", "SHA256", "-"],
                            capture_output=True, text=True, timeout=60)
    if result.returncode:
        raise ValueError(f"Cannot decode {path.name}: {result.stderr.strip()}")
    frames = []
    for line in result.stdout.splitlines():
        if line and not line.startswith("#"):
            _, _, _, _, size, digest = line.split(",")
            frames.append((int(size), digest.strip()))
    return frames


def copy_range(source, destination, start, end):
    source.seek(start)
    while start < end:
        chunk = source.read(min(end - start, 1024 * 1024))
        if not chunk:
            raise ValueError("Fixture changed while reading its fragment")
        destination.write(chunk)
        start += len(chunk)


def verify_fragments(path, boxes, fragment_pts, samples, ffmpeg):
    frames = decoded_frames(path, ffmpeg)
    if len(frames) != len(samples):
        raise ValueError("The whole fixture did not decode one picture per sample")
    pts_to_frame = dict(zip(sorted(pts for _, pts, _, _ in samples), frames))
    offsets = [start for name, start, _, _ in boxes if name == "moof"]
    ends = offsets[1:] + [boxes[-1][-1]]
    with TemporaryDirectory(prefix="a5-hevc-fragment-") as scratch, path.open("rb") as source:
        for index, (start, end) in enumerate(zip(offsets, ends)):
            segment = Path(scratch) / f"fragment-{index + 1}.mp4"
            with segment.open("wb") as output:
                copy_range(source, output, 0, offsets[0])
                copy_range(source, output, start, end)
            picture_order = sorted(fragment_pts[start])
            expected = [pts_to_frame[pts] for pts in picture_order]
            if decoded_frames(segment, ffmpeg) != expected:
                raise ValueError(f"Independently decoded pictures differ in {path.name} fragment {index + 1}")
    return frames


def fixture(path, ffprobe, mp4dump, ffmpeg=None):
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
                       "-show_entries", "stream=codec_name,codec_tag_string,time_base,width,height,pix_fmt:packet=pts,dts,duration,pos,size,flags",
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
    fragment_pts = {}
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
        fragment = data_intervals[interval][2]
        fragment_cuts.setdefault(fragment, (dts, sync))
        fragment_pts.setdefault(fragment, []).append(pts)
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
        "pictureFormat": {key: streams[0][key] for key in ("width", "height", "pix_fmt")},
        "independentlyDecodedFragments": fragment_count if ffmpeg else None,
    }, decode, verify_fragments(path, boxes, fragment_pts, decode, ffmpeg) if ffmpeg else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fixtures", nargs="+", type=Path)
    parser.add_argument("--ffprobe", default="ffprobe")
    parser.add_argument("--mp4dump", help="Bento4 executable for an additional box-layout comparison")
    parser.add_argument("--require-equal-clock", action="store_true", help="Fail unless all relative sample schedules match")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    parser.add_argument("--require-equal-pictures", action="store_true",
                        help="Decode every clear fragment independently and require pixel equality across fixtures")
    args = parser.parse_args()
    try:
        decoder = args.ffmpeg if args.require_equal_pictures else None
        results = [fixture(path, args.ffprobe, args.mp4dump, decoder) for path in args.fixtures]
    except (OSError, subprocess.SubprocessError, ValueError, KeyError) as error:
        parser.exit(1, f"{error}\n")
    schedules = [items for _, items, _ in results]
    sync_times = set.intersection(*(set(dts for dts, _, _, sync in items if sync) for items in schedules))
    same_clock = all(items == schedules[0] for items in schedules)
    infos = [info for info, _, _ in results]
    report = {"fixtures": infos, "equalRelativeSampleSchedules": same_clock,
              "sharedSyncSampleDecodeTimesSeconds": [str(t) for t in sorted(sync_times)]}
    same_pictures = None
    if decoder:
        pictures = [frames for _, _, frames in results]
        same_pictures = all(frames == pictures[0] and info["pictureFormat"] == infos[0]["pictureFormat"]
                            for frames, info in zip(pictures, infos))
        report["equalDecodedPictures"] = same_pictures
    print(json.dumps(report, indent=2))
    return int((args.require_equal_clock and not same_clock) or same_pictures is False)


if __name__ == "__main__":
    raise SystemExit(main())
