#!/usr/bin/env python3
"""Isolated M75 clear-native proof. Requires pinned Kvazaar, Rust 1.91.1, FFmpeg.
No F1 content, APK, Android GPU, Widevine, or device claims.
Use a fresh output directory. Native rejection is a failed proof, not fallback.
"""
import argparse
import hashlib
import json
import pathlib
import shutil
import struct
import subprocess
import tempfile

FRAMES = 24
FPS = 25
TILE = (128, 64)
REPRESENTATIVE_TILE = (960, 512)  # CTB-aligned HD-class synthetic, not an actual F1 SPS.
REPRESENTATIVE_FPS = 50
# Kvazaar tiled-slice PPS uses pic_init_qp_minus26=0; untiled PPS uses QP-26.
# Encode both fixture profiles with an explicit QP of 26. Never change encoded PPS.
FIXTURE_QP = 26
CASES = {
    "four": (4, 2, 4, True), "four_wide": (4, 4, 2, True),
    "eight_reference": (8, 4, 4, True), "eight_compact": (8, 3, 4, True),
    "eight_wide": (8, 4, 3, True),
    "three_reference": (3, 2, 2, False), "three_compact": (3, 1, 3, False),
}
REPO = pathlib.Path(__file__).resolve().parents[2]


def run(args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def ff(*args):
    return ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y", *args]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def boxes(data):
    """Strict fixture root-box split; no assumptions about encoded payload."""
    pos = 0
    while pos < len(data):
        require(len(data) - pos >= 8, "short box header")
        length, kind = struct.unpack_from(">I4s", data, pos)
        header = 8
        if length == 1:
            require(len(data) - pos >= 16, "short extended size")
            length = struct.unpack_from(">Q", data, pos + 8)[0]
            header = 16
        require(header <= length <= len(data) - pos, "invalid box extent")
        yield kind, data[pos:pos + length]
        pos += length


def split_mp4(data):
    init, fragments = [], []
    pending = None
    for kind, payload in boxes(data):
        if kind in (b"ftyp", b"moov") and not fragments and pending is None:
            init.append((kind, payload))
        elif kind == b"moof" and pending is None:
            require([k for k, _ in init] == [b"ftyp", b"moov"], "missing init")
            pending = payload
        elif kind == b"mdat" and pending is not None:
            fragments.append(pending + payload)
            pending = None
        elif kind == b"mfra" and pending is None and fragments:
            pass
        else:
            raise ValueError(f"unexpected box {kind!r}")
    require(pending is None and len(fragments) == 2, "expected exactly two complete GOP fragments")
    return b"".join(b for _, b in init), fragments


def positions(n, cols, rows, mixed, tile=TILE):
    """Independent layout oracle, not HEVC legality proof."""
    require(n > 0 and cols > 0 and rows > 0, "invalid dimensions")
    tw, th = tile
    if mixed:
        require(cols >= 2 and rows >= 2, "primary needs a 2x2 tile rectangle")
        rectangles = [(0, 0, tw*2, th*2)]
    else:
        rectangles = []
    free = [(x * tw, y * th, tw, th) for y in range(rows) for x in range(cols)
            if not (mixed and x < 2 and y < 2)]
    require(len(free) >= n - len(rectangles), "not enough tile slots")
    rectangles.extend(free[:n-len(rectangles)])
    return rectangles


def packet_timeline(path, fps=FPS):
    data = json.loads(run(["ffprobe", "-v", "error", "-select_streams", "v:0",
        "-show_entries", "stream=width,height,time_base,codec_name:packet=pts,dts,duration,flags",
        "-of", "json", path], capture_output=True, text=True).stdout)
    require(len(data["streams"]) == 1, "expected one video track")
    stream = data["streams"][0]
    require(stream["codec_name"] == "hevc" and stream["time_base"] == "1/90000", "wrong HEVC clock")
    packets = data["packets"]
    require(len(packets) == FRAMES, "frame count")
    timeline = [(int(p["pts"]), int(p["dts"]), int(p["duration"]), "K" in p["flags"])
                for p in packets]
    step = 90000 // fps
    require(90000 % fps == 0, "non-integral sample duration")
    require(timeline == [(i*step, i*step, step, i in (0,12)) for i in range(FRAMES)],
            "unexpected PTS/DTS/GOP")
    return (stream["width"], stream["height"]), timeline


def hashes(path, rect=None):
    args = ff("-threads", "1", "-i", path, "-map", "0:v:0")
    if rect is not None:
        x,y,w,h = rect
        args += ["-vf", f"crop={w}:{h}:{x}:{y}:exact=1"]
    result = run(args + ["-an", "-pix_fmt", "yuv420p", "-f", "framemd5", "-"],
                 capture_output=True, text=True)
    return [line.rsplit(",", 1)[-1].strip() for line in result.stdout.splitlines()
            if line and not line.startswith("#")]


def encoder_args(raw, es, w, h, tiled, fps=FPS):
    args = ["kvazaar", "--input", raw, "--input-res", f"{w}x{h}",
            "--input-fps", str(fps), "--input-format", "P420", "--frames", str(FRAMES),
            "--output", es, "--period", "12", "--vps-period", "0", "--gop", "0",
            "--no-open-gop", "--no-wpp", "--mv-constraint", "frametilemargin",
            "--no-tmvp", "--threads", "1", "--no-info", "--no-psnr",
            "--qp", str(FIXTURE_QP)]
    if tiled:
        args += ["--tiles", "2x2", "--slices", "tiles"]
    return args


def generate(directory, n, mixed, tile=TILE, fps=FPS):
    directory.mkdir()
    for i in range(n):
        w,h = (tile[0]*2,tile[1]*2) if mixed and i == 0 else tile
        with tempfile.TemporaryDirectory() as tmp:
            raw = pathlib.Path(tmp) / "source.yuv"
            es = pathlib.Path(tmp) / "source.hevc"
            # Distinct moving patterns: hue phase and a per-feed visible box.
            run(ff("-f", "lavfi", "-i", f"testsrc2=size={w}x{h}:rate={fps}",
                   "-vf", f"hue=h={i*37},drawbox=x={4+i*9}:y=8:w=8:h=12:color=white:t=fill",
                   "-frames:v", str(FRAMES), "-pix_fmt", "yuv420p", "-f", "rawvideo", raw))
            args = encoder_args(raw, es, w, h, mixed and i == 0, fps)
            with (directory / f"feed-{i}-encoder.log").open("w") as log:
                run(args, stdout=log, stderr=subprocess.STDOUT)
            src = directory / f"feed-{i}.mp4"
            run(ff("-r", str(fps), "-f", "hevc", "-i", es, "-map", "0:v:0", "-an",
                   "-c:v", "copy", "-tag:v", "hvc1", "-video_track_timescale", "90000",
                   "-movflags", "+empty_moov+default_base_moof+frag_keyframe", src))
        dims,_ = packet_timeline(src, fps)
        require(dims == (w,h), "source coded/display fixture size")
        init, fragments = split_mp4(src.read_bytes())
        (directory / f"feed-{i}-init.mp4").write_bytes(init)
        for j,fragment in enumerate(fragments):
            (directory / f"feed-{i}-fragment-{j}.m4s").write_bytes(fragment)


def verify(directory, out, cases=CASES, tile=TILE, fps=FPS):
    evidence = {}
    expected = {}
    for name, (n,cols,rows,mixed) in cases.items():
        source_dir = directory / ("mixed" if mixed else "uniform")
        path = out / f"{name}.mp4"
        dims, timeline = packet_timeline(path, fps)
        require(dims == (cols*tile[0],rows*tile[1]), f"{name}: output geometry")
        rects = positions(n,cols,rows,mixed,tile)
        for i, rect in enumerate(rects):
            key = (mixed,i)
            if key not in expected:
                source = source_dir / f"feed-{i}.mp4"
                _,source_timeline = packet_timeline(source, fps)
                require(source_timeline == timeline, "source timing differs")
                expected[key] = hashes(source)
                require(len(expected[key]) == FRAMES, "source decode count")
            require(hashes(path,rect) == expected[key], f"{name}: source {i} pixel mismatch")
            for j in range(2):
                seek = out / f"{name}-seek-{j}.mp4"
                if not seek.exists():
                    seek.write_bytes((out / f"{name}-init.mp4").read_bytes() +
                                     (out / f"{name}-fragment-{j}.m4s").read_bytes())
                require(hashes(seek,rect) == expected[key][j*12:(j+1)*12],
                        f"{name}: source {i} independent GOP {j} mismatch")
        unique = sum(w*h for _,_,w,h in rects)
        evidence[name] = {"feeds":n,"coded_dimensions":dims,"unique_pixels":unique,
                          "filler_pixels":dims[0]*dims[1]-unique,
                          "media_bytes":sum((out / f"{name}-fragment-{j}.m4s").stat().st_size for j in range(2)),
                          "full_crop_checks":n*FRAMES,"independent_seek_crop_checks":n*FRAMES,
                          "sha256":hashlib.sha256(path.read_bytes()).hexdigest()}
    return evidence


def filler_evidence(log, name, spec, media_bytes):
    """Strictly bind the native writer's parsed VCL byte accounting to both GOPs.
    Container overhead is kept separate; repeated VCL includes NAL headers and
    length prefixes. No inference from pixel area or physical memory."""
    n, cols, rows, mixed = spec
    expected_cells = cols*rows - (n + 3 if mixed else n)
    require(expected_cells >= 0, "invalid filler geometry")
    records = {}
    for line in log.splitlines():
        if not line.startswith("M75_FILLER "):
            continue
        fields = {}
        for word in line.split()[1:]:
            key, sep, value = word.partition("=")
            require(sep and key and key not in fields, "invalid filler record")
            fields[key] = value
        require(fields.get("case") == name and
                fields.get("scope") == "EXACT_EMITTED_LENGTH_PREFIXED_VCL", "wrong filler identity/scope")
        values = {}
        for key in ("fragment","frames","filler_cells","unique_vcl_bytes","filler_vcl_bytes","media_bytes"):
            value = fields.get(key, "")
            require(value.isascii() and value.isdigit(), "invalid filler scalar")
            values[key] = int(value)
        fragment = values["fragment"]
        unique = values["unique_vcl_bytes"]
        filler = values["filler_vcl_bytes"]
        media = values["media_bytes"]
        require(fragment in (0,1) and fragment not in records and values["frames"] == 12
                and values["filler_cells"] == expected_cells and unique > 0
                and (filler > 0) == (expected_cells > 0)
                and unique + filler <= media, "inconsistent filler evidence")
        records[fragment] = values
    require(set(records) == {0,1} and sum(x["media_bytes"] for x in records.values()) == media_bytes,
            "missing or unmatched filler fragment evidence")
    unique = sum(x["unique_vcl_bytes"] for x in records.values())
    filler = sum(x["filler_vcl_bytes"] for x in records.values())
    return {"filler_cells":expected_cells,"unique_vcl_bytes":unique,"filler_vcl_bytes":filler,
            "container_overhead_bytes":media_bytes-unique-filler,
            "filler_scope":"EXACT_EMITTED_LENGTH_PREFIXED_VCL"}


def main():
    p = argparse.ArgumentParser()
    p.add_argument("output", type=pathlib.Path)
    p.add_argument("--representative", action="store_true", help="CTB-aligned HD-class 50 fps fixture")
    args = p.parse_args()
    tile = REPRESENTATIVE_TILE if args.representative else TILE
    fps = REPRESENTATIVE_FPS if args.representative else FPS
    for exe in ["ffmpeg","ffprobe","kvazaar","cargo","rustc"]:
        require(shutil.which(exe), f"missing {exe}; proof not executed")
    crate = REPO / "native/architecture-g"
    dirty = run(["git","-C",REPO,"status","--porcelain","--", "native/architecture-g", "tools/synthetic_memory"],
                capture_output=True,text=True).stdout
    require(not dirty.strip(), "fixture/native source changed; commit exact proof source before executing")
    rust_version = run(["rustc","+1.91.1","--version"],capture_output=True,text=True).stdout.strip()
    require(rust_version.startswith("rustc 1.91.1 "), "wrong Rust compiler")
    run(["cargo","+1.91.1","build","--locked","--release","--example","m75_atlas_probe"],cwd=crate)
    binary = crate / "target/release/examples/m75_atlas_probe"
    kvazaar_binary = pathlib.Path(shutil.which("kvazaar")).resolve()
    kvazaar_version = run([kvazaar_binary,"--version"],capture_output=True,text=True)
    out = args.output.resolve()
    out.mkdir(parents=True,exist_ok=False)
    inputs = out / "inputs"
    inputs.mkdir()
    generate(inputs / "mixed",8,True,tile,fps)
    generate(inputs / "uniform",3,False,tile,fps)
    native = out / "native"
    native.mkdir()
    # Keep every shape independent: a valid rejection must not hide other results.
    evidence, failures = {}, {}
    for name, spec in CASES.items():
        result = subprocess.run([str(binary), str(inputs), str(native), name, str(tile[0]), str(tile[1]), str(fps)],
                                capture_output=True, text=True)
        (out / f"{name}-native.log").write_text(result.stdout)
        (out / f"{name}-native.stderr.log").write_text(result.stderr)
        print(result.stdout, end="", flush=True)
        if result.stderr:
            print(result.stderr, end="", flush=True)
        if result.returncode:
            failures[name] = f"native process exit {result.returncode}"
            continue
        try:
            checked = verify(inputs, native, {name: spec}, tile, fps)
            checked[name].update(filler_evidence(result.stdout, name, spec, checked[name]["media_bytes"]))
            evidence.update(checked)
        except (ValueError, subprocess.CalledProcessError, OSError) as exc:
            failures[name] = str(exc)
            print(f"M75_VERIFY_FAILURE case={name} reason={exc}", flush=True)
    report = {"scope":"native clear synthetic; no Android hardware or DRM proof",
              "source_commit":run(["git","-C",REPO,"rev-parse","HEAD"],capture_output=True,text=True).stdout.strip(),
              "rust_version":rust_version,
              "kvazaar_version":(kvazaar_version.stdout+kvazaar_version.stderr).strip(),
              "kvazaar_binary_sha256":hashlib.sha256(kvazaar_binary.read_bytes()).hexdigest(),
              "kvazaar_source_pin":"verify against existing CI source c997f08c805bd7ec82233654e417e06fe7c83cba",
              "native_binary_sha256":hashlib.sha256(binary.read_bytes()).hexdigest(),
              "fixture_qp":FIXTURE_QP, "tile":tile, "fps":fps, "frames":FRAMES, "cases":evidence, "failures":failures,
              "status":"FAIL" if failures else "PASS"}
    (out / "report.json").write_text(json.dumps(report,indent=2)+"\n")
    print(json.dumps(report,indent=2))
    require(not failures, "one or more native cases failed; see report and individual logs")

if __name__ == "__main__":
    main()
