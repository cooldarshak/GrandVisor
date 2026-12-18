#!/usr/bin/env python3
"""Decode the one/two/one outputs of the real archive replay test through one FFmpeg stream."""

import argparse
import json
import os
from pathlib import Path
import subprocess


def command(args, data=None):
    result = subprocess.run(args, input=data, capture_output=True, check=True, timeout=60)
    if result.stderr:
        raise ValueError(result.stderr.decode(errors="replace"))
    return result.stdout


def check_slots(frames, width, height, slots, references, counts, replacements=()):
    """The JVM fixture alternates independent A and B feeds in its visible slots."""
    stride = width * slots
    size = width * height
    if (len(frames) != size * slots * len(counts) or len(references) != 2 or
            any(len(r) != size * 50 for r in references) or references[0] == references[1]):
        raise ValueError("Camera references or decoded frame extent invalid")
    checked = 0
    for i, visible in enumerate(counts):
        if not 1 <= visible <= slots:
            raise ValueError("Invalid number of source windows")
        for slot in range(visible):
            source = references[0 if i in replacements and slot==3 else slot % 2]
            for y in range(height):
                expected = (i % 50) * size + y * width
                offset = (i * height + y) * stride + slot * width
                if frames[offset:offset+width] != source[expected:expected+width]:
                    raise ValueError(f"Incorrect camera at frame {i}, slot {slot}, line {y}")
            checked += 1
    return checked


def verify_motion(frames, width, height, slots, counts, replacements):
    """Require motion in every visible fixture lane, including the first cut frame.

    The generated 25 fps test sources have distinct adjacent frames. This check
    is for these moving fixtures only, never a still broadcast or a paused user.
    """
    if not counts or len(frames) != width * height * slots * len(counts):
        raise ValueError("Missing decoded motion samples")
    previous = {}
    streak = {}
    changed = retained = added = removed = replaced = 0
    stride = width * slots
    for i, count in enumerate(counts):
        if type(count) is not int or not 1 <= count <= slots:
            raise ValueError("Invalid motion layout")
        current = {}
        for slot in range(count):
            begin = i*height*stride + slot*width
            plane = b"".join(frames[j:j+width] for j in range(begin,begin+height*stride,stride))
            if slot in previous:
                if previous[slot] == plane:
                    raise ValueError(f"Frozen fixture at frame {i}, slot {slot}")
                changed += 1
                if slot == 3 and ((i in replacements) != (i-1 in replacements)):
                    replaced += 1
                    streak[slot] = 1
                else:
                    streak[slot] += 1
                    if counts[i-1] != count or (i in replacements) != (i-1 in replacements):
                        retained += 1
            else:
                if i:
                    added += 1
                streak[slot] = 1
            current[slot] = plane
        for slot in previous.keys() - current.keys():
            if streak.pop(slot) < 2:
                raise ValueError("Removed before motion confirmation")
            removed += 1
        previous = current
    if any(n < 2 for n in streak.values()):
        raise ValueError("Insufficient motion at end of stream")
    return dict(advancingPairs=changed, retainedAtCuts=retained, added=added,
                removed=removed, replaced=replaced, frozen=0)


def gray(data, filters):
    return command(["ffmpeg", "-v", "error", "-xerror", "-threads", "1", "-filter_threads", "1",
                    "-f", "hevc", "-i", "pipe:0", "-vf", filters + ",format=gray",
                    "-fps_mode", "passthrough", "-f", "rawvideo", "pipe:1"], data)


MATRIX = (1,3,4,3,1,8,4,4,8,1,7,8,5,1)


def changing_cameras(directory, refs, width, height):
    # Each pair is an independent Media3 queue handoff. Decode all pairs on
    # one continuous elementary stream to exercise picture-size transitions.
    groups=[]
    counts=[]
    replacements=set()
    for before,after in zip(MATRIX,MATRIX[1:]):
        for index,count in enumerate((before,after)):
            path=directory / f"a31_switch_{before}_{after}_{index}.mp4"
            packets=json.loads(command(["ffprobe","-v","error","-select_streams","v:0",
                "-show_entries","packet=dts,duration:stream=time_base","-of","json",str(path)]))
            time_base=packets["streams"][0]["time_base"]
            if (time_base!="1/90000" or len(packets["packets"])!=50 or any(
                    int(row["dts"])!=(index*50+i)*3600 or int(row["duration"])!=3600
                    for i,row in enumerate(packets["packets"]))):
                raise ValueError(f"Discontinuous decode timeline in {path.name}")
            groups.append(command(["ffmpeg","-v","error","-i",str(path),"-map","0:v:0",
                 "-c:v","copy","-bsf:v","hevc_mp4toannexb","-f","hevc","pipe:1"]))
            if before==after==4 and index==1:
                replacements.update(range(len(counts),len(counts)+50))
            counts.extend([count]*50)
    stream=b"".join(groups)
    frames=json.loads(command(["ffprobe","-v","error","-threads","1","-f","hevc","-show_frames",
        "-show_entries","frame=width,height,key_frame","-of","json","pipe:0"],stream))["frames"]
    if len(frames)!=len(counts):
        raise ValueError("Missing pictures in the adaptive stream")
    for i,(frame,count) in enumerate(zip(frames,counts)):
        if (frame["width"]!=width*count or frame["height"]!=height or
                (i%50==0 and not frame["key_frame"])):
            raise ValueError(f"Stale or incompatible coded canvas at picture {i}")
    # Keep inspection memory bounded by reading the padded output from disk.
    import tempfile
    import mmap
    with tempfile.TemporaryFile() as output:
        result=subprocess.run(["ffmpeg","-v","error","-xerror","-threads","1","-filter_threads","1",
            "-f","hevc","-i","pipe:0","-vf",f"pad={width*8}:{height}:0:0,format=gray",
            "-fps_mode","passthrough","-f","rawvideo","pipe:1"],input=stream,stdout=output,
            stderr=subprocess.PIPE,timeout=120,check=True)
        if result.stderr:
            raise ValueError(result.stderr.decode(errors="replace"))
        with mmap.mmap(output.fileno(),0,access=mmap.ACCESS_READ) as raw:
            checked=check_slots(raw,width,height,8,refs,counts,replacements)
            motion=verify_motion(raw,width,height,8,counts,replacements)
            if motion["replaced"] != 2 or not all(motion[k] for k in ("retainedAtCuts","added","removed")):
                raise ValueError("Incomplete adaptive motion matrix")
    return dict(path=MATRIX,independentChanges=len(groups)//2,decodedPictures=len(frames),
                cameraFrames=checked,motion=motion,replacementPictures=len(replacements),dts="EXACT_25_FPS",luma="EXACT")


def decode(directory, sources=None, matrix=False):
    groups = [
        command(["ffmpeg", "-v", "error", "-i", str(directory / f"a26_resize_{n}.mp4"),
                 "-map", "0:v:0", "-c:v", "copy", "-bsf:v", "hevc_mp4toannexb", "-f", "hevc", "pipe:1"])
        for n in range(3)
    ]
    stream = b"".join(groups)
    frames = json.loads(command(["ffprobe", "-v", "error", "-f", "hevc", "-show_frames",
                                "-show_entries", "frame=width,height,key_frame", "-of", "json", "pipe:0"], stream))["frames"]
    if len(frames) != 150 or any(not frames[i]["key_frame"] for i in (0, 50, 100)):
        raise ValueError("Expected three independent groups of 50 pictures")
    width, height = frames[0]["width"], frames[0]["height"]
    for i, frame in enumerate(frames):
        expected = (width * (2 if 50 <= i < 100 else 1), height)
        if (frame["width"], frame["height"]) != expected:
            raise ValueError(f"Incorrect output size at frame {i}")
    # These test fragments repeat the identical closed GOP for the retained
    # camera. Comparing all pixels detects a switched slot or stale picture.
    def main_plane(data):
        return command(["ffmpeg", "-v", "error", "-xerror", "-threads", "1", "-f", "hevc", "-i", "pipe:0",
                        "-vf", f"crop={width}:{height}:0:0,format=gray", "-fps_mode", "passthrough",
                        "-f", "rawvideo", "pipe:1"], data)
    retained = main_plane(stream)
    reference = main_plane(groups[0])
    if len(reference) != width * height * 50 or retained != reference * 3:
        raise ValueError("Retained main camera pixels differ from the repeated source")
    result = {"frames": len(frames), "widths": [width, 2 * width, width], "height": height,
              "retainedLuma": "EXACT", "scope": "HOST_HEVC_DECODE_ONLY"}
    if matrix and sources is None:
        raise ValueError("Missing independent camera sources")
    if sources is not None:
        refs = [gray((sources / f"source_vod_{prefix}tiled_2x2.hevc").read_bytes(),
                     "trim=end_frame=50") for prefix in ("", "alt_")]
        # Pad only the inspection output so each raw frame has a fixed stride.
        # The bitstream dimensions above are still required to grow and shrink.
        padded = gray(stream, f"pad={2*width}:{height}:0:0")
        result["adaptiveCameraFrames"] = check_slots(
            padded, width, height, 2, refs, [1]*50+[2]*50+[1]*50)
        result["fixedControlCameraFrames"] = {}
        for slots in (2,4,8):
            path = directory / f"a25_fixed_archive_switch_{slots}.mp4"
            fixed = command(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-c:v", "copy",
                             "-bsf:v", "hevc_mp4toannexb", "-f", "hevc", "pipe:1"])
            result["fixedControlCameraFrames"][str(slots)] = check_slots(
                gray(fixed,"null"), width, height, slots, refs, [1]*50+[slots]*50)
        result["cameraReferences"] = "TWO_ALTERNATING_SOURCES"
        if matrix:
            result["adaptiveMatrix"]=changing_cameras(directory,refs,width,height)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR used by the JVM fixture")
    parser.add_argument("--sources", type=Path, default=os.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR"),
                        help="Compare all visible cameras to the independent JVM input streams")
    parser.add_argument("--matrix", action="store_true", help="Check the complete A3.1 camera resize matrix")
    args=parser.parse_args()
    print(json.dumps(decode(args.directory, args.sources, args.matrix)))
